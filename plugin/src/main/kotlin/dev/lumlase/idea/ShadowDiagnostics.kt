package dev.lumlase.idea

import com.intellij.codeInsight.daemon.impl.DaemonProgressIndicator
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightVisitorBasedInspection
import com.intellij.lang.LanguageUtil
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory, non-physical shadow PSI diagnostics against an already-open IDEA project.
 * Never writes to disk, never marks physical editor documents dirty, and never accesses V4 FUSE mounts.
 */
class ShadowDiagnostics {
    private data class PreparedShadow(
        val project: Project,
        val canonicalProject: String,
        val shadowPsi: PsiFile,
        val shadowDoc: Document,
        val sourceMode: String,
        val isNewFile: Boolean,
        val languageId: String,
        val contentRootMatched: Boolean,
        val moduleBound: Boolean,
        val moduleName: String?,
    )

    private data class CacheKey(
        val projectPath: String,
        val filePath: String,
        val fingerprint: String,
        val errorsOnly: Boolean,
        val psiModCount: Long,
    )

    private data class CacheEntry(
        val payload: Map<String, Any?>,
        val expiresAtMs: Long,
    )

    fun analyze(
        projectPath: String,
        filePath: String,
        content: String? = null,
        errorsOnly: Boolean = false,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): Map<String, Any?> {
        val startedNs = System.nanoTime()
        try {
            LeaseFiles.validateShadowInput(filePath, content, timeoutMs, MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        } catch (e: IllegalArgumentException) {
            return errorResult(e.message ?: "INVALID_ARGUMENT", retryable = false)
        }

        val resolved = resolveProjectAndModCount(projectPath)
        if (resolved.first != null) return resolved.first!!
        val (project, canonicalProject, psiModCount) = resolved.second!!

        return analyzeWithResolvedProject(
            project = project,
            canonicalProject = canonicalProject,
            psiModCount = psiModCount,
            filePath = filePath,
            content = content,
            errorsOnly = errorsOnly,
            timeoutMs = timeoutMs,
            startedNs = startedNs,
        )
    }

    private data class ResolvedProjectState(
        val project: Project,
        val canonicalProject: String,
        val psiModCount: Long,
    )

    private fun resolveProjectAndModCount(projectPath: String): Pair<Map<String, Any?>?, ResolvedProjectState?> {
        if (ApplicationManager.getApplication().isDispatchThread) {
            return errorResult("BACKGROUND_THREAD_REQUIRED", retryable = false) to null
        }

        val canonicalProject = canonicalPathOrNull(projectPath)
            ?: return errorResult("INVALID_PROJECT_PATH", retryable = false) to null

        val project = ProjectManager.getInstance().openProjects
            .firstOrNull { !it.isDisposed && canonicalPathOrNull(it.basePath) == canonicalProject }
            ?: return errorResult(
                "PROJECT_NOT_OPEN",
                retryable = false,
                extra = mapOf(
                    "projectPath" to canonicalProject,
                    "openProjects" to ProjectManager.getInstance().openProjects
                        .filterNot { it.isDisposed }
                        .mapNotNull { canonicalPathOrNull(it.basePath) },
                ),
            ) to null

        if (!project.isInitialized || DumbService.isDumb(project)) {
            return errorResult("PROJECT_INDEXING", retryable = true, extra = mapOf("projectPath" to canonicalProject)) to null
        }

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return errorResult("PROJECT_NOT_OPEN", retryable = false) to null
        }

        return null to ResolvedProjectState(project, canonicalProject, psiModCount)
    }

    private fun computeFingerprint(canonicalProject: String, normalizedRel: String, content: String?): String =
        if (content != null) {
            "shadow:${sha256Hex(content)}"
        } else {
            val target = Path.of(canonicalProject).resolve(normalizedRel).normalize()
            val mtime = runCatching { Files.getLastModifiedTime(target).toMillis() }.getOrDefault(0L)
            val size = runCatching { Files.size(target) }.getOrDefault(-1L)
            "disk:$mtime:$size"
        }

    private fun analyzeWithResolvedProject(
        project: Project,
        canonicalProject: String,
        psiModCount: Long,
        filePath: String,
        content: String?,
        errorsOnly: Boolean,
        timeoutMs: Int,
        startedNs: Long = System.nanoTime(),
        precomputedCacheKey: CacheKey? = null,
    ): Map<String, Any?> {
        val normalizedRel = filePath.replace('\\', '/')
        val cacheKey = precomputedCacheKey ?: CacheKey(
            canonicalProject,
            normalizedRel,
            computeFingerprint(canonicalProject, normalizedRel, content),
            errorsOnly,
            psiModCount,
        )
        getCachedResult(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("shadowCacheHit" to true, "elapsedMs" to 0L)
        }

        val (finalPayload, coalesced) = singleFlight.execute(cacheKey) {
            getCachedResult(cacheKey)?.let { return@execute it }
            if (!slots.tryAcquire()) {
                busyRejections.incrementAndGet()
                return@execute errorResult("SHADOW_DIAGNOSTICS_BUSY", retryable = true)
            }

            executions.incrementAndGet()
            var timedOut = false
            try {
                val preparedOutcome = ApplicationManager.getApplication().runReadAction(Computable {
                    prepareShadow(project, canonicalProject, normalizedRel, content)
                })
                if (preparedOutcome.first != null) {
                    return@execute preparedOutcome.first!!
                }
                val prepared = preparedOutcome.second!!

                val minSeverity = if (errorsOnly) HighlightSeverity.ERROR else HighlightSeverity.WARNING
                val rawProblems = mutableListOf<LeaseFiles.ShadowProblem>()
                val indicator = DaemonProgressIndicator()
                val timeoutHandle = timeoutScheduler.schedule(
                    {
                        timedOut = true
                        indicator.cancel("Shadow diagnostics timeout after ${timeoutMs}ms")
                    },
                    timeoutMs.toLong(),
                    TimeUnit.MILLISECONDS,
                )

                var indexingBlocked = false
                try {
                    if (!indicator.isRunning) indicator.start()
                    ProgressManager.getInstance().executeProcessUnderProgress(
                        {
                            ApplicationManager.getApplication().runReadAction {
                                if (DumbService.isDumb(project)) {
                                    indexingBlocked = true
                                    return@runReadAction
                                }
                                indicator.checkCanceled()
                                val infos: List<HighlightInfo> = HighlightVisitorBasedInspection.runAnnotatorsInGeneralHighlighting(
                                    prepared.shadowPsi,
                                    true,
                                    true,
                                    true,
                                )
                                for (info in infos) {
                                    if (info.severity.myVal >= minSeverity.myVal) {
                                        val desc = info.description?.trim()
                                        if (!desc.isNullOrEmpty()) {
                                            rawProblems.add(
                                                LeaseFiles.ShadowProblem(
                                                    startOffset = info.actualStartOffset,
                                                    endOffset = info.actualEndOffset,
                                                    severity = normalizeSeverity(info.severity),
                                                    description = desc.take(500),
                                                    toolId = info.inspectionToolId,
                                                ),
                                            )
                                        }
                                    }
                                }
                                // Ensure PSI syntax errors are always surfaced even if a pass skipped or canceled early.
                                val syntaxErrors = PsiTreeUtil.findChildrenOfType(prepared.shadowPsi, PsiErrorElement::class.java)
                                for (err in syntaxErrors) {
                                    val off = err.textRange?.startOffset ?: err.textOffset
                                    val alreadyReported = rawProblems.any {
                                        it.severity == "ERROR" && kotlin.math.abs(it.startOffset - off) <= 8
                                    }
                                    if (!alreadyReported) {
                                        val endOff = err.textRange?.endOffset ?: off
                                        rawProblems.add(
                                            LeaseFiles.ShadowProblem(
                                                startOffset = off,
                                                endOffset = endOff,
                                                severity = "ERROR",
                                                description = err.errorDescription.ifBlank { "Syntax error" }.take(500),
                                                toolId = "PSI_SYNTAX",
                                            ),
                                        )
                                    }
                                }
                            }
                        },
                        indicator,
                    )
                } catch (pce: ProcessCanceledException) {
                    if (!timedOut) {
                        throw pce
                    }
                } finally {
                    timeoutHandle.cancel(false)
                    if (indicator.isRunning) indicator.stop()
                }

                if (indexingBlocked) {
                    return@execute errorResult("PROJECT_INDEXING", retryable = true, extra = mapOf("projectPath" to canonicalProject))
                }

                val (boundedProblems, truncated) = formatProblems(prepared.shadowDoc, rawProblems)
                val errorCount = boundedProblems.count { it["severity"] == "ERROR" }
                val warningCount = boundedProblems.count { it["severity"] != "ERROR" }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

                val result = mapOf(
                    "ok" to !timedOut,
                    "mode" to "IN_MEMORY_SHADOW",
                    "sourceMode" to prepared.sourceMode,
                    "physicalFileModified" to false,
                    "crossFileOverlaySupported" to false,
                    "shadowCacheHit" to false,
                    "isNewFile" to prepared.isNewFile,
                    "contentRootMatched" to prepared.contentRootMatched,
                    "moduleBound" to prepared.moduleBound,
                    "moduleName" to prepared.moduleName,
                    "projectPath" to prepared.canonicalProject,
                    "filePath" to normalizedRel,
                    "language" to prepared.languageId,
                    "timedOut" to timedOut,
                    "errorCount" to errorCount,
                    "warningCount" to warningCount,
                    "truncated" to truncated,
                    "problems" to boundedProblems,
                    "elapsedMs" to elapsedMs,
                )
                if (!timedOut) {
                    putCachedResult(cacheKey, result)
                }
                result
            } catch (e: ProcessCanceledException) {
                errorResult("ANALYSIS_CANCELED", retryable = true)
            } catch (t: Throwable) {
                if (t is VirtualMachineError) throw t
                errorResult(
                    "SHADOW_ANALYSIS_FAILED:${t.javaClass.simpleName}",
                    retryable = false,
                    extra = mapOf("detail" to (t.message?.take(200) ?: t.javaClass.simpleName)),
                )
            } finally {
                slots.release()
            }
        }
        return if (coalesced && finalPayload["ok"] == true) {
            finalPayload + mapOf("shadowCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            finalPayload
        }
    }

    fun analyzeMany(
        projectPath: String,
        items: List<Pair<String, String?>>,
        errorsOnly: Boolean = false,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): Map<String, Any?> {
        val startedNs = System.nanoTime()
        try {
            LeaseFiles.validateShadowBatch(
                items = items,
                timeoutMs = timeoutMs,
                maxFiles = MAX_BATCH_FILES,
                maxTotalBytes = MAX_BATCH_BYTES,
                minTimeoutMs = MIN_TIMEOUT_MS,
                maxTimeoutMs = MAX_TIMEOUT_MS,
            )
        } catch (e: IllegalArgumentException) {
            return mapOf(
                "ok" to false,
                "mode" to "IN_MEMORY_SHADOW_BATCH",
                "physicalFileModified" to false,
                "error" to mapOf("code" to (e.message ?: "INVALID_ARGUMENT"), "retryable" to false),
            )
        }

        val resolved = resolveProjectAndModCount(projectPath)
        if (resolved.first != null) {
            val errPayload = resolved.first!!
            return mapOf(
                "ok" to false,
                "mode" to "IN_MEMORY_SHADOW_BATCH",
                "physicalFileModified" to false,
                "error" to errPayload["error"],
            ) + errPayload.filterKeys { it in setOf("projectPath", "openProjects") }
        }
        val (project, canonicalProject, psiModCount) = resolved.second!!

        val deadlineNs = startedNs + timeoutMs.toLong() * 1_000_000L
        val resultsArray = arrayOfNulls<Map<String, Any?>>(items.size)
        val uncached = mutableListOf<Triple<Int, Pair<String, String?>, CacheKey>>()

        for ((idx, item) in items.withIndex()) {
            val normalizedRel = item.first.replace('\\', '/')
            val key = CacheKey(
                canonicalProject,
                normalizedRel,
                computeFingerprint(canonicalProject, normalizedRel, item.second),
                errorsOnly,
                psiModCount,
            )
            val cached = getCachedResult(key)
            if (cached != null) {
                cacheHits.incrementAndGet()
                resultsArray[idx] = cached + mapOf("shadowCacheHit" to true, "elapsedMs" to 0L)
            } else {
                uncached.add(Triple(idx, item, key))
            }
        }

        val parallelized = uncached.size >= 2
        if (uncached.size == 1) {
            val (idx, item, key) = uncached[0]
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
            resultsArray[idx] = if (remainingMs < MIN_TIMEOUT_MS) {
                errorResult(
                    "BATCH_TIMEOUT",
                    retryable = true,
                    extra = mapOf("filePath" to item.first.replace('\\', '/'), "timedOut" to true),
                )
            } else {
                analyzeWithResolvedProject(
                    project = project,
                    canonicalProject = canonicalProject,
                    psiModCount = psiModCount,
                    filePath = item.first,
                    content = item.second,
                    errorsOnly = errorsOnly,
                    timeoutMs = remainingMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS),
                    precomputedCacheKey = key,
                )
            }
        } else if (parallelized) {
            val futures = mutableListOf<Pair<Int, Future<Map<String, Any?>>>>()
            for ((idx, item, key) in uncached) {
                val future = batchExecutor.submit(
                    Callable {
                        val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                        if (remainingMs < MIN_TIMEOUT_MS) {
                            errorResult(
                                "BATCH_TIMEOUT",
                                retryable = true,
                                extra = mapOf("filePath" to item.first.replace('\\', '/'), "timedOut" to true),
                            )
                        } else {
                            analyzeWithResolvedProject(
                                project = project,
                                canonicalProject = canonicalProject,
                                psiModCount = psiModCount,
                                filePath = item.first,
                                content = item.second,
                                errorsOnly = errorsOnly,
                                timeoutMs = remainingMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS),
                                precomputedCacheKey = key,
                            )
                        }
                    },
                )
                futures.add(idx to future)
            }
            for ((idx, future) in futures) {
                val waitMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L) + 100L
                resultsArray[idx] = try {
                    future.get(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    errorResult(
                        "BATCH_TIMEOUT",
                        retryable = true,
                        extra = mapOf("filePath" to items[idx].first.replace('\\', '/'), "timedOut" to true),
                    )
                } catch (e: Throwable) {
                    errorResult(
                        "BATCH_EXECUTION_FAILED",
                        retryable = true,
                        extra = mapOf("filePath" to items[idx].first.replace('\\', '/'), "detail" to (e.message?.take(200) ?: e.javaClass.simpleName)),
                    )
                }
            }
        }

        val results = resultsArray.map { it!! }
        var anyTimedOut = false
        var allOk = true
        var totalErrors = 0
        var totalWarnings = 0
        for (single in results) {
            if (single["ok"] != true) {
                allOk = false
                if (single["timedOut"] == true) anyTimedOut = true
            } else {
                totalErrors += (single["errorCount"] as? Number)?.toInt() ?: 0
                totalWarnings += (single["warningCount"] as? Number)?.toInt() ?: 0
                if (single["timedOut"] == true) anyTimedOut = true
            }
        }

        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return mapOf(
            "ok" to allOk,
            "mode" to "IN_MEMORY_SHADOW_BATCH",
            "physicalFileModified" to false,
            "crossFileOverlaySupported" to false,
            "parallelized" to parallelized,
            "projectPath" to canonicalProject,
            "fileCount" to items.size,
            "totalErrors" to totalErrors,
            "totalWarnings" to totalWarnings,
            "timedOut" to anyTimedOut,
            "results" to results,
            "elapsedMs" to elapsedMs,
        )
    }

    private fun prepareShadow(
        project: Project,
        canonicalProject: String,
        relPath: String,
        content: String?,
    ): Pair<Map<String, Any?>?, PreparedShadow?> {
        val root = Path.of(canonicalProject)
        val target = root.resolve(relPath).normalize()
        if (!target.startsWith(root)) {
            return errorResult("INVALID_FILE_PATH", retryable = false) to null
        }

        val lfs = LocalFileSystem.getInstance()
        val psiManager = PsiManager.getInstance(project)
        val factory = PsiFileFactory.getInstance(project)
        val fileIndex = ProjectFileIndex.getInstance(project)

        val origVf = if (Files.isRegularFile(target)) lfs.findFileByNioFile(target) else null
        val origPsi = origVf?.let { psiManager.findFile(it) }

        if (content == null) {
            if (origVf == null || origPsi == null) {
                return errorResult("FILE_NOT_FOUND", retryable = false, extra = mapOf("projectPath" to canonicalProject, "filePath" to relPath)) to null
            }
            if (!SemanticAnalysisFilter.supported(origPsi)) {
                return errorResult("UNSUPPORTED_LANGUAGE_ANALYSIS", retryable = false) to null
            }
            val doc = PsiDocumentManager.getInstance(project).getDocument(origPsi)
                ?: origPsi.viewProvider.document
                ?: FileDocumentManager.getInstance().getDocument(origVf)
                ?: return errorResult("DOCUMENT_UNAVAILABLE", retryable = false) to null
            val contentRootMatched = fileIndex.isInContent(origVf) && !fileIndex.isExcluded(origVf)
            val module = ModuleUtilCore.findModuleForPsiElement(origPsi) ?: fileIndex.getModuleForFile(origVf)
            return null to PreparedShadow(
                project = project,
                canonicalProject = canonicalProject,
                shadowPsi = origPsi,
                shadowDoc = doc,
                sourceMode = "OPEN_PROJECT_PSI",
                isNewFile = false,
                languageId = origPsi.language.id,
                contentRootMatched = contentRootMatched,
                moduleBound = module != null,
                moduleName = module?.name,
            )
        }

        val shadowPsi: PsiFile
        val isNewFile: Boolean
        val contentRootMatched: Boolean
        val module: Module?

        if (origPsi != null) {
            if (!SemanticAnalysisFilter.supported(origPsi)) {
                return errorResult("UNSUPPORTED_LANGUAGE_ANALYSIS", retryable = false) to null
            }
            // eventSystemEnabled=true is required so PsiDocumentManager.getDocument(shadowPsi) returns a valid Document
            // for HighlightVisitorBasedInspection.runAnnotatorsInGeneralHighlighting without modifying physical files.
            shadowPsi = factory.createFileFromText(origPsi.name, origPsi.language, content, true, true)
            (shadowPsi as? PsiFileImpl)?.setOriginalFile(origPsi)
            contentRootMatched = fileIndex.isInContent(origVf) && !fileIndex.isExcluded(origVf)
            module = ModuleUtilCore.findModuleForPsiElement(origPsi)
                ?: fileIndex.getModuleForFile(origVf)
            if (module != null) {
                shadowPsi.putUserData(ModuleUtilCore.KEY_MODULE, module)
                shadowPsi.virtualFile?.putUserData(ModuleUtilCore.KEY_MODULE, module)
            }
            isNewFile = false
        } else {
            val fileName = target.fileName.toString()
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(fileName)
            val language = LanguageUtil.getFileTypeLanguage(fileType)
                ?: return errorResult("UNSUPPORTED_LANGUAGE_ANALYSIS", retryable = false) to null

            val nearestVf = findNearestExistingVf(root, target.parent, lfs)
            contentRootMatched = nearestVf != null && fileIndex.isInContent(nearestVf) && !fileIndex.isExcluded(nearestVf)
            module = nearestVf?.let { ModuleUtilCore.findModuleForFile(it, project) ?: fileIndex.getModuleForFile(it) }
            shadowPsi = factory.createFileFromText(fileName, language, content, true, true)
            if (!SemanticAnalysisFilter.supported(shadowPsi)) {
                return errorResult("UNSUPPORTED_LANGUAGE_ANALYSIS", retryable = false) to null
            }
            if (module != null) {
                shadowPsi.putUserData(ModuleUtilCore.KEY_MODULE, module)
                shadowPsi.virtualFile?.putUserData(ModuleUtilCore.KEY_MODULE, module)
            }
            isNewFile = true
        }

        val doc = PsiDocumentManager.getInstance(project).getDocument(shadowPsi)
            ?: shadowPsi.viewProvider.document
            ?: EditorFactory.getInstance().createDocument(content)

        return null to PreparedShadow(
            project = project,
            canonicalProject = canonicalProject,
            shadowPsi = shadowPsi,
            shadowDoc = doc,
            sourceMode = "IN_MEMORY_SHADOW_PSI",
            isNewFile = isNewFile,
            languageId = shadowPsi.language.id,
            contentRootMatched = contentRootMatched,
            moduleBound = module != null,
            moduleName = module?.name,
        )
    }

    private fun findNearestExistingVf(
        root: Path,
        startDir: Path?,
        lfs: LocalFileSystem,
    ): VirtualFile? {
        var cursor = startDir
        while (cursor != null && cursor.startsWith(root)) {
            if (Files.isDirectory(cursor)) {
                val vf = lfs.findFileByNioFile(cursor)
                if (vf != null) return vf
            }
            if (cursor == root) break
            cursor = cursor.parent
        }
        return null
    }

    private fun normalizeSeverity(severity: HighlightSeverity): String = when {
        severity.myVal >= HighlightSeverity.ERROR.myVal -> "ERROR"
        severity.myVal >= HighlightSeverity.WARNING.myVal -> "WARNING"
        else -> "WEAK_WARNING"
    }

    private fun formatProblems(doc: Document, raw: List<LeaseFiles.ShadowProblem>): Pair<List<Map<String, Any?>>, Boolean> {
        val len = doc.textLength
        val dedup = linkedMapOf<String, Pair<LeaseFiles.ShadowProblem, Map<String, Any?>>>()
        for (item in raw) {
            val s = item.startOffset.coerceIn(0, len)
            val e = item.endOffset.coerceIn(s, len)
            val startLine = doc.getLineNumber(s)
            val endLine = doc.getLineNumber(e)
            val line1 = startLine + 1
            val col1 = s - doc.getLineStartOffset(startLine) + 1
            val endLine1 = endLine + 1
            val endCol1 = e - doc.getLineStartOffset(endLine) + 1
            val key = "$line1:$col1:${item.severity}:${item.description}"
            dedup.putIfAbsent(
                key,
                item.copy(startOffset = s, endOffset = e) to mapOf(
                    "line" to line1,
                    "column" to col1,
                    "endLine" to endLine1,
                    "endColumn" to endCol1,
                    "severity" to item.severity,
                    "description" to item.description,
                    "toolId" to item.toolId,
                ),
            )
        }
        val uniqueRaw = dedup.values.map { it.first }
        val (kept, truncated) = LeaseFiles.prioritizeShadowProblems(uniqueRaw, MAX_PROBLEMS)
        val byProblem = IdentityHashMap<LeaseFiles.ShadowProblem, Map<String, Any?>>(dedup.size)
        for ((problem, payload) in dedup.values) {
            byProblem[problem] = payload
        }
        return kept.mapNotNull { byProblem[it] } to truncated
    }

    private fun errorResult(
        code: String,
        retryable: Boolean,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = mapOf(
        "ok" to false,
        "mode" to "IN_MEMORY_SHADOW",
        "physicalFileModified" to false,
        "crossFileOverlaySupported" to false,
        "error" to mapOf("code" to code, "retryable" to retryable),
    ) + extra

    companion object {
        const val MIN_TIMEOUT_MS = 500
        const val MAX_TIMEOUT_MS = 15_000
        const val DEFAULT_TIMEOUT_MS = 8_000
        const val MAX_PROBLEMS = 200
        const val MAX_BATCH_FILES = 8
        const val MAX_BATCH_BYTES = 512 * 1024
        private const val CACHE_LIMIT = 64
        private const val CACHE_TTL_MS = 30_000L

        private val slots = Semaphore(2)
        private val batchExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "agent-idea-shadow-batch").apply { isDaemon = true }
        }
        private val cacheLock = Any()
        private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val singleFlight = SingleFlight<CacheKey, Map<String, Any?>>()
        private val cacheHits = AtomicLong()
        private val executions = AtomicLong()
        private val busyRejections = AtomicLong()

        private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "agent-idea-shadow-timeout").apply { isDaemon = true }
        }

        private fun sha256Hex(content: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun getCachedResult(key: CacheKey): Map<String, Any?>? = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            val entry = cache[key] ?: return@synchronized null
            if (entry.expiresAtMs <= now) {
                cache.remove(key)
                return@synchronized null
            }
            entry.payload
        }

        private fun putCachedResult(key: CacheKey, payload: Map<String, Any?>) = synchronized(cacheLock) {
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
                "busyRejections" to busyRejections.get(),
            )
        }
    }
}
