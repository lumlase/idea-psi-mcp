package dev.lumlase.idea

import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.lang.LanguageUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.util.PsiModificationTracker
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/**
 * Lease-free read-only PSI outline extractor backed by IDEA's LanguageStructureViewBuilder.
 * Supports both open-project physical files and in-memory shadow content for V4 / unmerged previews.
 */
class FileOutline {
    private data class CacheKey(
        val projectPath: String,
        val filePath: String,
        val fingerprint: String,
        val includeFields: Boolean,
        val maxDepth: Int,
        val maxItems: Int,
        val psiModCount: Long,
    )

    private data class CacheEntry(
        val payload: Map<String, Any?>,
        val expiresAtMs: Long,
    )

    fun outlineMany(
        projectPath: String,
        files: List<Pair<String, String?>>,
        includeFields: Boolean = false,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxItems: Int = DEFAULT_MAX_ITEMS,
    ): Map<String, Any?> {
        val batchStartedNs = System.nanoTime()
        try {
            LeaseFiles.validateOutlineBatch(files, maxDepth, maxItems, MAX_BATCH_FILES, MAX_BATCH_BYTES)
        } catch (e: IllegalArgumentException) {
            return errorResult(e.message ?: "INVALID_ARGUMENT")
        }

        val resolved = resolveProjectAndModCount(projectPath)
        if (resolved.first != null) return resolved.first!!
        val (project, canonicalProject, psiModCount) = resolved.second!!

        val startedNs = batchStartedNs
        val resultsArray = arrayOfNulls<Map<String, Any?>>(files.size)
        val uncached = mutableListOf<Triple<Int, Pair<String, String?>, CacheKey>>()

        for ((idx, item) in files.withIndex()) {
            val (filePath, content) = item
            val normalizedRel = filePath.replace('\\', '/')
            val root = Path.of(canonicalProject)
            val target = root.resolve(normalizedRel).normalize()
            if (!target.startsWith(root)) {
                resultsArray[idx] = errorResult("INVALID_FILE_PATH", extra = mapOf("filePath" to normalizedRel))
                continue
            }
            if (content == null && !Files.isRegularFile(target)) {
                resultsArray[idx] = errorResult("FILE_NOT_FOUND", extra = mapOf("projectPath" to canonicalProject, "filePath" to normalizedRel))
                continue
            }
            val fingerprint = computeFingerprint(target, content)
            val key = CacheKey(canonicalProject, normalizedRel, fingerprint, includeFields, maxDepth, maxItems, psiModCount)
            val cached = getCached(key)
            if (cached != null) {
                cacheHits.incrementAndGet()
                resultsArray[idx] = cached + mapOf("outlineCacheHit" to true, "elapsedMs" to 0L)
            } else {
                uncached.add(Triple(idx, item, key))
            }
        }

        val parallelized = uncached.size >= 2
        if (uncached.size == 1) {
            val (idx, item, key) = uncached[0]
            resultsArray[idx] = outlineWithResolvedProject(
                project = project,
                canonicalProject = canonicalProject,
                filePath = item.first,
                content = item.second,
                includeFields = includeFields,
                maxDepth = maxDepth,
                maxItems = maxItems,
                psiModCount = psiModCount,
                precomputedCacheKey = key,
            )
        } else if (parallelized) {
            val futures = mutableListOf<Pair<Int, Future<Map<String, Any?>>>>()
            for ((idx, item, key) in uncached) {
                val future = batchExecutor.submit(
                    Callable {
                        outlineWithResolvedProject(
                            project = project,
                            canonicalProject = canonicalProject,
                            filePath = item.first,
                            content = item.second,
                            includeFields = includeFields,
                            maxDepth = maxDepth,
                            maxItems = maxItems,
                            psiModCount = psiModCount,
                            precomputedCacheKey = key,
                        )
                    },
                )
                futures.add(idx to future)
            }
            for ((idx, future) in futures) {
                resultsArray[idx] = runCatching { future.get() }.getOrElse { e ->
                    errorResult("OUTLINE_EXECUTION_FAILED", extra = mapOf("detail" to (e.message?.take(200) ?: e.javaClass.simpleName)))
                }
            }
        }

        val results = resultsArray.map { it!! }
        val batchCacheHits = results.count { it["outlineCacheHit"] == true }
        val totalItems = results.sumOf { (it["itemCount"] as? Int) ?: 0 }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return linkedMapOf(
            "ok" to true,
            "mode" to "BATCH_OUTLINE",
            "parallelized" to parallelized,
            "projectPath" to canonicalProject,
            "fileCount" to results.size,
            "cacheHits" to batchCacheHits,
            "totalItems" to totalItems,
            "elapsedMs" to elapsedMs,
            "results" to results,
        )
    }

    fun outline(
        projectPath: String,
        filePath: String,
        content: String? = null,
        includeFields: Boolean = false,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxItems: Int = DEFAULT_MAX_ITEMS,
    ): Map<String, Any?> {
        try {
            LeaseFiles.validateOutlineInput(filePath, content, maxDepth, maxItems)
        } catch (e: IllegalArgumentException) {
            return errorResult(e.message ?: "INVALID_ARGUMENT")
        }

        val resolved = resolveProjectAndModCount(projectPath)
        if (resolved.first != null) return resolved.first!!
        val (project, canonicalProject, psiModCount) = resolved.second!!

        return outlineWithResolvedProject(
            project = project,
            canonicalProject = canonicalProject,
            filePath = filePath,
            content = content,
            includeFields = includeFields,
            maxDepth = maxDepth,
            maxItems = maxItems,
            psiModCount = psiModCount,
        )
    }

    private fun resolveProjectAndModCount(
        projectPath: String,
    ): Pair<Map<String, Any?>?, Triple<com.intellij.openapi.project.Project, String, Long>?> {
        if (ApplicationManager.getApplication().isDispatchThread) {
            return errorResult("BACKGROUND_THREAD_REQUIRED") to null
        }

        val canonicalProject = canonicalPathOrNull(projectPath)
            ?: return errorResult("INVALID_PROJECT_PATH") to null

        val project = ProjectManager.getInstance().openProjects
            .firstOrNull { !it.isDisposed && canonicalPathOrNull(it.basePath) == canonicalProject }
            ?: return errorResult(
                "PROJECT_NOT_OPEN",
                extra = mapOf(
                    "projectPath" to canonicalProject,
                    "openProjects" to ProjectManager.getInstance().openProjects
                        .filterNot { it.isDisposed }
                        .mapNotNull { canonicalPathOrNull(it.basePath) },
                ),
            ) to null

        if (!project.isInitialized || DumbService.isDumb(project)) {
            return errorResult("PROJECT_INDEXING", extra = mapOf("projectPath" to canonicalProject)) to null
        }

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return errorResult("PROJECT_NOT_OPEN") to null
        }

        return null to Triple(project, canonicalProject, psiModCount)
    }

    private fun computeFingerprint(target: Path, content: String?): String = if (content != null) {
        "shadow:${sha256Hex(content)}"
    } else {
        val mtime = runCatching { Files.getLastModifiedTime(target).toMillis() }.getOrDefault(0L)
        val size = runCatching { Files.size(target) }.getOrDefault(-1L)
        "disk:$mtime:$size"
    }

    private fun outlineWithResolvedProject(
        project: com.intellij.openapi.project.Project,
        canonicalProject: String,
        filePath: String,
        content: String?,
        includeFields: Boolean,
        maxDepth: Int,
        maxItems: Int,
        psiModCount: Long,
        precomputedCacheKey: CacheKey? = null,
    ): Map<String, Any?> {
        val startedNs = System.nanoTime()
        val normalizedRel = filePath.replace('\\', '/')
        val root = Path.of(canonicalProject)
        val target = root.resolve(normalizedRel).normalize()
        if (!target.startsWith(root)) {
            return errorResult("INVALID_FILE_PATH", extra = mapOf("filePath" to normalizedRel))
        }

        if (content == null && !Files.isRegularFile(target)) {
            return errorResult("FILE_NOT_FOUND", extra = mapOf("projectPath" to canonicalProject, "filePath" to normalizedRel))
        }

        val cacheKey = precomputedCacheKey ?: CacheKey(
            canonicalProject,
            normalizedRel,
            computeFingerprint(target, content),
            includeFields,
            maxDepth,
            maxItems,
            psiModCount,
        )
        getCached(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("outlineCacheHit" to true, "elapsedMs" to 0L)
        }

        val (outcome, coalesced) = singleFlight.execute(cacheKey) {
            getCached(cacheKey)?.let { return@execute it }
            executions.incrementAndGet()
            val computed = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) {
                return@Computable errorResult("PROJECT_NOT_OPEN")
            }
            val lfs = LocalFileSystem.getInstance()
            val psiManager = PsiManager.getInstance(project)
            val origVf = if (Files.isRegularFile(target)) lfs.findFileByNioFile(target) else null
            val origPsi = origVf?.let { psiManager.findFile(it) }

            val psiFile: PsiFile
            val sourceMode: String
            if (content != null) {
                sourceMode = "IN_MEMORY_SHADOW_PSI"
                val fileName = target.fileName.toString()
                val language = origPsi?.language ?: run {
                    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(fileName)
                    LanguageUtil.getFileTypeLanguage(fileType)
                } ?: return@Computable errorResult("UNSUPPORTED_LANGUAGE_ANALYSIS")
                psiFile = PsiFileFactory.getInstance(project).createFileFromText(fileName, language, content, false, true)
                if (origPsi != null) {
                    (psiFile as? PsiFileImpl)?.setOriginalFile(origPsi)
                }
            } else {
                sourceMode = "OPEN_PROJECT_PSI"
                psiFile = origPsi ?: return@Computable errorResult("FILE_NOT_FOUND")
            }

            val doc: Document? = PsiDocumentManager.getInstance(project).getDocument(psiFile)
                ?: psiFile.viewProvider.document
                ?: if (content != null) EditorFactory.getInstance().createDocument(content) else null

            val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(psiFile) as? TreeBasedStructureViewBuilder
            if (builder == null) {
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                return@Computable mapOf(
                    "ok" to true,
                    "projectPath" to canonicalProject,
                    "filePath" to normalizedRel,
                    "language" to psiFile.language.id,
                    "sourceMode" to sourceMode,
                    "outlineCacheHit" to false,
                    "itemCount" to 0,
                    "truncated" to false,
                    "fallbackReason" to "STRUCTURE_VIEW_UNAVAILABLE",
                    "elapsedMs" to elapsedMs,
                    "items" to emptyList<Map<String, Any?>>(),
                )
            }

            val items = mutableListOf<Map<String, Any?>>()
            var truncated = false
            val model = builder.createStructureViewModel(null)
            try {
                fun visit(element: TreeElement, depth: Int) {
                    if (truncated) return
                    val psi = (element as? StructureViewTreeElement)?.value as? PsiElement
                    if (psi is PsiFile && depth == 0) {
                        for (child in element.children) {
                            visit(child, 1)
                            if (truncated) return
                        }
                        return
                    }

                    val children = if (depth < maxDepth) element.children else TreeElement.EMPTY_ARRAY
                    val kind = psi?.javaClass?.simpleName ?: "StructureNode"
                    val isLeafVar = !includeFields &&
                        children.isEmpty() &&
                        FIELD_LIKE_KINDS.any { kind.contains(it, ignoreCase = false) }

                    if (!isLeafVar) {
                        if (items.size >= maxItems) {
                            truncated = true
                            return
                        }
                        val presentation = element.presentation
                        val presentableText = presentation.presentableText?.trim().orEmpty()
                        val locationString = presentation.locationString?.trim()?.takeIf { it.isNotEmpty() }
                        val symbolName = (psi as? PsiNamedElement)?.name?.takeIf { it.isNotBlank() } ?: presentableText
                        val posOffset = ((psi as? PsiNameIdentifierOwner)?.nameIdentifier?.textOffset ?: psi?.textOffset)
                        val endOffset = psi?.textRange?.endOffset

                        val (line, column) = offsetToLineColumn(doc, posOffset)
                        val (endLine, _) = offsetToLineColumn(doc, endOffset)

                        items.add(
                            linkedMapOf<String, Any?>(
                                "name" to symbolName,
                                "presentableText" to presentableText,
                                "kind" to kind,
                                "depth" to depth,
                                "line" to line,
                                "column" to column,
                                "endLine" to endLine,
                                "location" to locationString,
                            ),
                        )
                    }

                    if (depth < maxDepth) {
                        for (child in children) {
                            visit(child, depth + 1)
                            if (truncated) return
                        }
                    }
                }

                visit(model.root, 0)
            } finally {
                Disposer.dispose(model)
            }

            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            mapOf(
                "ok" to true,
                "projectPath" to canonicalProject,
                "filePath" to normalizedRel,
                "language" to psiFile.language.id,
                "sourceMode" to sourceMode,
                "outlineCacheHit" to false,
                "itemCount" to items.size,
                "truncated" to truncated,
                "elapsedMs" to elapsedMs,
                "items" to items,
            )
        })

            if (computed["ok"] == true) {
                putCached(cacheKey, computed)
            }
            computed
        }
        return if (coalesced && outcome["ok"] == true) {
            outcome + mapOf("outlineCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            outcome
        }
    }

    private fun offsetToLineColumn(doc: Document?, offset: Int?): Pair<Int?, Int?> {
        if (doc == null || offset == null || doc.textLength == 0) return null to null
        val clamped = offset.coerceIn(0, doc.textLength)
        val lineZero = doc.getLineNumber(clamped)
        val colOne = clamped - doc.getLineStartOffset(lineZero) + 1
        return (lineZero + 1) to colOne
    }

    private fun errorResult(code: String, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        mapOf("ok" to false, "error" to code) + extra

    companion object {
        const val DEFAULT_MAX_DEPTH = 2
        const val DEFAULT_MAX_ITEMS = 120
        const val MAX_BATCH_FILES = 8
        const val MAX_BATCH_BYTES = 512 * 1024
        private const val CACHE_LIMIT = 64
        private const val CACHE_TTL_MS = 30_000L
        private val FIELD_LIKE_KINDS = listOf("Field", "Property", "Variable", "Parameter")

        private val cacheLock = Any()
        private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val batchExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "agent-idea-outline-batch").apply { isDaemon = true }
        }
        private val singleFlight = SingleFlight<CacheKey, Map<String, Any?>>()
        private val cacheHits = AtomicLong()
        private val executions = AtomicLong()

        private fun sha256Hex(content: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun getCached(key: CacheKey): Map<String, Any?>? = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            val entry = cache[key] ?: return@synchronized null
            if (entry.expiresAtMs <= now) {
                cache.remove(key)
                return@synchronized null
            }
            entry.payload
        }

        private fun putCached(key: CacheKey, payload: Map<String, Any?>) = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            cache[key] = CacheEntry(payload, now + CACHE_TTL_MS)
        }

        fun clearProjectCache(canonicalProject: String) = synchronized(cacheLock) {
            cache.keys.removeIf { it.projectPath == canonicalProject }
        }

        fun metrics(): Map<String, Any> = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            mapOf(
                "cacheSize" to cache.size,
                "cacheLimit" to CACHE_LIMIT,
                "cacheHits" to cacheHits.get(),
                "coalescedHits" to singleFlight.coalescedHits(),
                "executions" to executions.get(),
            )
        }
    }
}
