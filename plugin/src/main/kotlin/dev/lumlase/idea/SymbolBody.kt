package dev.lumlase.idea

import com.intellij.lang.LanguageUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Lease-free exact symbol source-body extractor backed by IDEA PSI.
 * Supports both open-project physical files and in-memory shadow content for V4 previews.
 */
class SymbolBody {
    internal sealed class SymbolLookupResult {
        class Found(val element: PsiNameIdentifierOwner) : SymbolLookupResult()
        object NotFound : SymbolLookupResult()
        class Ambiguous(val candidates: List<Map<String, Any?>>) : SymbolLookupResult()
    }

    private data class CacheKey(
        val projectPath: String,
        val filePath: String,
        val fingerprint: String,
        val line: Int?,
        val column: Int?,
        val symbolName: String,
        val includeDoc: Boolean,
        val maxLines: Int,
        val psiModCount: Long,
    )

    private data class CacheEntry(
        val payload: Map<String, Any?>,
        val expiresAtMs: Long,
    )

    internal data class CandidateDecl(
        val element: PsiNameIdentifierOwner,
        val name: String,
        val qualifiedName: String,
        val kind: String,
        val declStartOffset: Int,
        val declEndOffset: Int,
        val signature: String,
    )

    fun readBody(
        projectPath: String,
        filePath: String,
        line: Int? = null,
        column: Int? = null,
        symbolName: String? = null,
        content: String? = null,
        includeDoc: Boolean = true,
        maxLines: Int = DEFAULT_MAX_LINES,
    ): Map<String, Any?> {
        val startedNs = System.nanoTime()
        val normalizedRel = filePath.replace('\\', '/')
        try {
            LeaseFiles.validateSymbolBodyInput(normalizedRel, line, column, symbolName, content, maxLines)
        } catch (e: IllegalArgumentException) {
            return errorResult(e.message ?: "INVALID_ARGUMENT")
        }

        if (ApplicationManager.getApplication().isDispatchThread) {
            return errorResult("BACKGROUND_THREAD_REQUIRED")
        }

        val canonicalProject = canonicalPathOrNull(projectPath)
            ?: return errorResult("INVALID_PROJECT_PATH")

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
            )

        if (!project.isInitialized || DumbService.isDumb(project)) {
            return errorResult("PROJECT_INDEXING", extra = mapOf("projectPath" to canonicalProject))
        }

        val root = Path.of(canonicalProject)
        val target = root.resolve(normalizedRel).normalize()
        if (!target.startsWith(root)) {
            return errorResult("INVALID_FILE_PATH", extra = mapOf("filePath" to normalizedRel))
        }
        if (content == null && !Files.isRegularFile(target)) {
            return errorResult("FILE_NOT_FOUND", extra = mapOf("projectPath" to canonicalProject, "filePath" to normalizedRel))
        }

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return errorResult("PROJECT_NOT_OPEN")
        }

        val normalizedSymbol = symbolName?.trim().orEmpty()
        val fingerprint = if (content != null) {
            "shadow:${sha256Hex(content)}"
        } else {
            val mtime = runCatching { Files.getLastModifiedTime(target).toMillis() }.getOrDefault(0L)
            val size = runCatching { Files.size(target) }.getOrDefault(-1L)
            "disk:$mtime:$size"
        }

        val cacheKey = CacheKey(
            projectPath = canonicalProject,
            filePath = normalizedRel,
            fingerprint = fingerprint,
            line = line,
            column = column,
            symbolName = normalizedSymbol,
            includeDoc = includeDoc,
            maxLines = maxLines,
            psiModCount = psiModCount,
        )
        getCached(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("bodyCacheHit" to true, "elapsedMs" to 0L)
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

                val doc: Document = PsiDocumentManager.getInstance(project).getDocument(psiFile)
                    ?: psiFile.viewProvider.document
                    ?: EditorFactory.getInstance().createDocument(psiFile.text)

                val decl: PsiNameIdentifierOwner = if (line != null && column != null) {
                    if (line > doc.lineCount) {
                        return@Computable errorResult("INVALID_POSITION")
                    }
                    val lineStart = doc.getLineStartOffset(line - 1)
                    val lineEnd = doc.getLineEndOffset(line - 1)
                    if (column.toLong() > lineEnd.toLong() - lineStart + 1) {
                        return@Computable errorResult("INVALID_POSITION")
                    }
                    val offset = (lineStart + column - 1).coerceIn(0, doc.textLength)
                    val leaf = psiFile.findElementAt(offset)
                        ?: if (offset > lineStart) psiFile.findElementAt(offset - 1) else null
                    findEnclosingDeclaration(leaf)
                        ?: return@Computable errorResult("SYMBOL_NOT_FOUND")
                } else {
                    when (val lookup = resolveDeclarationByName(psiFile, doc, normalizedSymbol)) {
                        is SymbolLookupResult.NotFound -> {
                            return@Computable errorResult(
                                "SYMBOL_NOT_FOUND",
                                extra = mapOf("symbolName" to normalizedSymbol),
                            )
                        }
                        is SymbolLookupResult.Ambiguous -> {
                            return@Computable errorResult(
                                "AMBIGUOUS_SYMBOL_NAME",
                                extra = mapOf(
                                    "symbolName" to normalizedSymbol,
                                    "candidates" to lookup.candidates,
                                ),
                            )
                        }
                        is SymbolLookupResult.Found -> lookup.element
                    }
                }

                buildBodyPayload(
                    canonicalProject = canonicalProject,
                    relPath = normalizedRel,
                    sourceMode = sourceMode,
                    psiFile = psiFile,
                    doc = doc,
                    decl = decl,
                    includeDoc = includeDoc,
                    maxLines = maxLines,
                    startedNs = startedNs,
                )
            })
            if (computed["ok"] == true) {
                putCached(cacheKey, computed)
            }
            computed
        }
        return if (coalesced && outcome["ok"] == true) {
            outcome + mapOf("bodyCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            outcome
        }
    }

    private fun findEnclosingDeclaration(leaf: PsiElement?): PsiNameIdentifierOwner? {
        var fallback: PsiNameIdentifierOwner? = null
        var cursor: PsiElement? = leaf
        while (cursor != null && cursor !is PsiFile) {
            val nav = cursor.navigationElement
            if (nav is PsiNameIdentifierOwner && !nav.name.isNullOrBlank()) {
                val cls = nav.javaClass.simpleName
                if (!isExcludedDeclKind(cls)) {
                    return nav
                }
                if (fallback == null) {
                    fallback = nav
                }
            }
            cursor = cursor.parent
        }
        return fallback
    }

    private fun resolveEffectiveStartOffset(decl: PsiNameIdentifierOwner, includeDoc: Boolean): Int {
        val rawRange = decl.textRange ?: return decl.textOffset
        val rawStart = rawRange.startOffset
        if (includeDoc) {
            var start = rawStart
            var sibling: PsiElement? = decl.prevSibling
            while (sibling != null) {
                if (sibling is PsiWhiteSpace) {
                    if (sibling.text.count { it == '\n' } > 2) break
                    sibling = sibling.prevSibling
                } else if (sibling is PsiComment) {
                    start = sibling.textRange?.startOffset ?: start
                    sibling = sibling.prevSibling
                } else {
                    break
                }
            }
            if (start != rawStart) return start
            return rawStart
        }
        var child: PsiElement? = decl.firstChild
        while (child != null && (child is PsiComment || child is PsiWhiteSpace)) {
            child = child.nextSibling
        }
        return child?.textRange?.startOffset ?: rawStart
    }

    private fun buildBodyPayload(
        canonicalProject: String,
        relPath: String,
        sourceMode: String,
        psiFile: PsiFile,
        doc: Document,
        decl: PsiNameIdentifierOwner,
        includeDoc: Boolean,
        maxLines: Int,
        startedNs: Long,
    ): Map<String, Any?> {
        val textLen = doc.textLength
        val range = decl.textRange
        val rawEndOffset = (range?.endOffset ?: decl.textOffset).coerceIn(0, textLen)
        val effStartOffset = resolveEffectiveStartOffset(decl, includeDoc).coerceIn(0, rawEndOffset)

        val startLine = if (textLen == 0) 1 else doc.getLineNumber(effStartOffset) + 1
        val endOffsetForLine = if (rawEndOffset > effStartOffset && rawEndOffset > 0 && doc.charsSequence[rawEndOffset - 1] == '\n') {
            rawEndOffset - 1
        } else {
            rawEndOffset
        }
        val declEndLine = if (textLen == 0) 1 else maxOf(startLine, doc.getLineNumber(endOffsetForLine.coerceIn(0, textLen)) + 1)
        val cappedEndLine = minOf(declEndLine, startLine + maxLines - 1)
        var truncated = cappedEndLine < declEndLine

        val lines = ArrayList<String>(cappedEndLine - startLine + 1)
        var byteSum = 0
        var actualEndLine = startLine - 1
        for (lineOne in startLine..cappedEndLine) {
            val lineZero = lineOne - 1
            if (lineZero !in 0 until doc.lineCount) break
            val lineText = doc.charsSequence
                .subSequence(doc.getLineStartOffset(lineZero), doc.getLineEndOffset(lineZero))
                .toString()
            val added = lineText.toByteArray(Charsets.UTF_8).size + if (lines.isEmpty()) 0 else 1
            if (lines.isNotEmpty() && byteSum + added > MAX_BODY_BYTES) {
                truncated = true
                break
            }
            lines.add(lineText)
            byteSum += added
            actualEndLine = lineOne
        }

        val nameOffset = decl.nameIdentifier?.textOffset ?: effStartOffset
        val (declLine, declCol) = offsetToLineCol(doc, nameOffset)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return linkedMapOf(
            "ok" to true,
            "projectPath" to canonicalProject,
            "filePath" to relPath,
            "language" to psiFile.language.id,
            "sourceMode" to sourceMode,
            "bodyCacheHit" to false,
            "symbol" to mapOf(
                "name" to decl.name,
                "qualifiedName" to buildQualifiedName(decl),
                "kind" to decl.javaClass.simpleName,
                "declarationLine" to declLine,
                "declarationColumn" to declCol,
            ),
            "includeDoc" to includeDoc,
            "startLine" to startLine,
            "endLine" to maxOf(startLine, actualEndLine),
            "totalSymbolLines" to (declEndLine - startLine + 1),
            "returnedLines" to lines.size,
            "truncated" to truncated,
            "elapsedMs" to elapsedMs,
            "text" to lines.joinToString("\n"),
        )
    }

    private fun offsetToLineCol(doc: Document, offset: Int): Pair<Int, Int> {
        if (doc.textLength == 0) return 1 to 1
        val clamped = offset.coerceIn(0, doc.textLength)
        val lineZero = doc.getLineNumber(clamped)
        return (lineZero + 1) to (clamped - doc.getLineStartOffset(lineZero) + 1)
    }

    private fun errorResult(code: String, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        mapOf("ok" to false, "error" to code) + extra

    companion object {
        const val DEFAULT_MAX_LINES = 200
        const val MAX_BODY_BYTES = 64 * 1024
        private const val CACHE_LIMIT = 64
        private const val CACHE_TTL_MS = 30_000L
        private val EXCLUDED_DECL_KINDS = listOf("Parameter", "LocalVariable", "Lambda", "Anonymous")

        private val cacheLock = Any()
        private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val singleFlight = SingleFlight<CacheKey, Map<String, Any?>>()
        private val cacheHits = AtomicLong()
        private val executions = AtomicLong()

        private fun offsetToLineCol(doc: Document, offset: Int): Pair<Int, Int> {
            if (doc.textLength == 0) return 1 to 1
            val clamped = offset.coerceIn(0, doc.textLength)
            val lineZero = doc.getLineNumber(clamped)
            return (lineZero + 1) to (clamped - doc.getLineStartOffset(lineZero) + 1)
        }

        private fun buildQualifiedName(el: PsiNameIdentifierOwner): String {
            val parts = ArrayDeque<String>()
            var cur: PsiElement? = el
            while (cur != null && cur !is PsiFile) {
                if (cur is PsiNamedElement) {
                    val n = cur.name?.trim()
                    if (!n.isNullOrEmpty() && !n.startsWith("<")) {
                        parts.addFirst(n)
                    }
                }
                cur = cur.parent
            }
            return parts.joinToString(".")
        }

        private fun isExcludedDeclKind(simpleClassName: String): Boolean =
            EXCLUDED_DECL_KINDS.any { simpleClassName.contains(it) }

        internal fun resolveDeclarationByName(
            psiFile: PsiFile,
            doc: Document,
            symbolName: String,
        ): SymbolLookupResult {
            val query = symbolName.trim()
            if (query.isEmpty()) return SymbolLookupResult.NotFound
            val all = PsiTreeUtil.findChildrenOfType(psiFile, PsiNameIdentifierOwner::class.java)
            val candidates = ArrayList<CandidateDecl>(all.size)
            for (el in all) {
                val name = el.name?.trim() ?: continue
                if (name.isEmpty() || name.startsWith("<")) continue
                val cls = el.javaClass.simpleName
                if (isExcludedDeclKind(cls)) continue
                val range = el.textRange ?: continue
                val declOffset = el.nameIdentifier?.textOffset ?: range.startOffset
                val lineZero = doc.getLineNumber(range.startOffset.coerceIn(0, doc.textLength))
                val sig = if (lineZero in 0 until doc.lineCount) {
                    doc.charsSequence.subSequence(doc.getLineStartOffset(lineZero), doc.getLineEndOffset(lineZero))
                        .toString().trim().take(200)
                } else {
                    ""
                }
                candidates.add(
                    CandidateDecl(
                        element = el,
                        name = name,
                        qualifiedName = buildQualifiedName(el),
                        kind = cls,
                        declStartOffset = declOffset,
                        declEndOffset = range.endOffset,
                        signature = sig,
                    ),
                )
            }
            val exactQ = candidates.filter { it.qualifiedName == query }
            val matches = when {
                exactQ.isNotEmpty() -> exactQ
                else -> {
                    val suffixQ = candidates.filter { it.qualifiedName.endsWith(".$query") }
                    if (suffixQ.isNotEmpty()) suffixQ else candidates.filter { it.name == query }
                }
            }
            return when {
                matches.isEmpty() -> SymbolLookupResult.NotFound
                matches.size > 1 -> SymbolLookupResult.Ambiguous(
                    matches.take(20).map { cand ->
                        val (sLine, sCol) = offsetToLineCol(doc, cand.declStartOffset)
                        val (eLine, _) = offsetToLineCol(doc, cand.declEndOffset)
                        mapOf(
                            "name" to cand.name,
                            "qualifiedName" to cand.qualifiedName,
                            "kind" to cand.kind,
                            "line" to sLine,
                            "column" to sCol,
                            "endLine" to eLine,
                            "signature" to cand.signature,
                        )
                    },
                )
                else -> SymbolLookupResult.Found(matches[0].element)
            }
        }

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
