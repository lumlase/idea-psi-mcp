package dev.lumlase.idea

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

/** Bounded, literal file operations. A file lease is not a collaboration write capability. */
class LeaseFiles(private val engine: LeaseEngine) {
    internal data class ShadowProblem(
        val startOffset: Int,
        val endOffset: Int,
        val severity: String,
        val description: String,
        val toolId: String?,
    )

    companion object {
        const val MAX_BYTES = 262_144
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        internal fun decodeStrictUtf8(bytes: ByteArray): String {
            require(0.toByte() !in bytes) { "BINARY_FILE" }
            return try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                throw IllegalArgumentException("INVALID_UTF8")
            }
        }

        internal fun validateShadowInput(
            filePath: String,
            content: String?,
            timeoutMs: Int,
            minTimeoutMs: Int = 500,
            maxTimeoutMs: Int = 15_000,
        ) {
            require(timeoutMs in minTimeoutMs..maxTimeoutMs) { "INVALID_TIMEOUT" }
            validateRelativeProjectPath(filePath)
            if (content != null) {
                require(!content.contains('\u0000')) { "BINARY_FILE" }
                val bytes = content.toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_BYTES) { "CONTENT_TOO_LARGE" }
            }
        }

        internal fun validateRelativeProjectPath(filePath: String) {
            require(filePath.isNotBlank()) { "INVALID_FILE_PATH" }
            val normalizedInput = filePath.replace('\\', '/')
            val relative = Path.of(normalizedInput)
            require(!relative.isAbsolute && relative.normalize().toString() == normalizedInput) { "INVALID_FILE_PATH" }
            require(relative.none { it.toString() in setOf("..", ".") }) { "INVALID_FILE_PATH" }
            require(relative.none { it.toString() in setOf(".git", ".idea") }) { "METADATA_NOT_ALLOWED" }
        }

        internal fun validatePathPrefix(pathPrefix: String?): String {
            if (pathPrefix == null || pathPrefix.isBlank()) return ""
            val normalized = pathPrefix.replace('\\', '/').trim('/')
            if (normalized.isEmpty()) return ""
            val rel = Path.of(normalized)
            require(!rel.isAbsolute && !pathPrefix.startsWith("/") && rel.normalize().toString() == normalized) {
                "INVALID_PATH_PREFIX"
            }
            require(rel.none { it.toString() in setOf("..", ".", ".git", ".idea") }) { "INVALID_PATH_PREFIX" }
            return normalized
        }

        internal fun validateSymbolSearchInput(
            query: String,
            kind: String,
            pathPrefix: String?,
            limit: Int,
            timeoutMs: Int = 5000,
        ) {
            val trimmed = query.trim()
            require(trimmed.length in 1..80) { "INVALID_QUERY" }
            require(kind in setOf("all", "class", "method", "field")) { "INVALID_KIND" }
            require(limit in 1..50) { "INVALID_LIMIT" }
            require(timeoutMs in 100..10_000) { "INVALID_TIMEOUT" }
            validatePathPrefix(pathPrefix)
        }

        private fun validateSymbolLocator(
            line: Int?,
            column: Int?,
            symbolName: String?,
            invalidPosCode: String = "INVALID_POSITION",
        ) {
            val hasPos = line != null || column != null
            val hasSym = !symbolName.isNullOrBlank()
            if (hasPos && hasSym) {
                throw IllegalArgumentException("INVALID_SYMBOL_LOCATOR")
            }
            if (hasPos) {
                require(line != null && column != null) { "INVALID_SYMBOL_LOCATOR" }
                require(line > 0 && column > 0) { invalidPosCode }
            } else {
                val trimmed = symbolName?.trim()
                require(!trimmed.isNullOrEmpty() && trimmed.length <= 160) { "INVALID_SYMBOL_LOCATOR" }
            }
        }

        internal fun validateSymbolContextReadOnlyInput(
            filePath: String,
            line: Int?,
            column: Int?,
            symbolName: String?,
            maxResults: Int = 50,
            timeoutMs: Int = 5000,
            pathPrefix: String? = null,
        ) {
            validateRelativeProjectPath(filePath)
            validateSymbolLocator(line, column, symbolName)
            require(maxResults in 1..100 && timeoutMs in 100..10_000) { "INVALID_QUERY_BUDGET" }
            validatePathPrefix(pathPrefix)
        }

        internal fun validateCallHierarchyInput(
            filePath: String,
            line: Int?,
            column: Int?,
            depth: Int,
            maxNodes: Int,
            timeoutMs: Int,
            direction: String = "incoming",
            symbolName: String? = null,
            pathPrefix: String? = null,
        ) {
            validateRelativeProjectPath(filePath)
            validateSymbolLocator(line, column, symbolName)
            require(depth in 1..3) { "INVALID_DEPTH" }
            require(maxNodes in 1..100 && timeoutMs in 100..10_000) { "INVALID_QUERY_BUDGET" }
            require(direction in setOf("incoming", "outgoing", "both")) { "INVALID_DIRECTION" }
            validatePathPrefix(pathPrefix)
        }

        internal fun validateSymbolBodyInput(
            filePath: String,
            line: Int?,
            column: Int?,
            symbolName: String?,
            content: String?,
            maxLines: Int,
        ) {
            validateRelativeProjectPath(filePath)
            require(maxLines in 1..500) { "INVALID_MAX_LINES" }
            validateSymbolLocator(line, column, symbolName, invalidPosCode = "INVALID_SYMBOL_LOCATOR")
            if (content != null) {
                require(!content.contains('\u0000')) { "BINARY_FILE" }
                val bytes = content.toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_BYTES) { "CONTENT_TOO_LARGE" }
            }
        }

        internal fun validateTypeHierarchyInput(
            filePath: String,
            line: Int?,
            column: Int?,
            direction: String = "both",
            depth: Int = 2,
            maxNodes: Int = 40,
            timeoutMs: Int = 5000,
            symbolName: String? = null,
            pathPrefix: String? = null,
        ) {
            validateRelativeProjectPath(filePath)
            validateSymbolLocator(line, column, symbolName)
            require(direction == "both" || direction == "subtypes" || direction == "supertypes") { "INVALID_DIRECTION" }
            require(depth in 1..3) { "INVALID_DEPTH" }
            require(maxNodes in 1..100 && timeoutMs in 100..10_000) { "INVALID_QUERY_BUDGET" }
            validatePathPrefix(pathPrefix)
        }

        internal fun validateJsonRpcBatchSize(size: Int, maxBatch: Int = 16) {
            require(size in 1..maxBatch) { "INVALID_BATCH_SIZE" }
        }

        internal fun compileSearchMatcher(query: String, ignoreCase: Boolean, regex: Boolean): (String) -> Boolean {
            if (!regex) {
                return { line -> line.contains(query, ignoreCase = ignoreCase) }
            }
            require(query.length <= 256) { "INVALID_REGEX" }
            val compiled = try {
                val opts = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                Regex(query, opts)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("INVALID_REGEX")
            }
            return { line -> compiled.containsMatchIn(line) }
        }

        internal fun validateOutlineInput(
            filePath: String,
            content: String?,
            maxDepth: Int,
            maxItems: Int,
        ) {
            validateRelativeProjectPath(filePath)
            require(maxDepth in 1..4 && maxItems in 1..200) { "INVALID_OUTLINE_LIMITS" }
            if (content != null) {
                require(!content.contains('\u0000')) { "BINARY_FILE" }
                val bytes = content.toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_BYTES) { "CONTENT_TOO_LARGE" }
            }
        }

        internal fun validateOutlineBatch(
            items: List<Pair<String, String?>>,
            maxDepth: Int,
            maxItems: Int,
            maxFiles: Int = 8,
            maxTotalBytes: Int = 512 * 1024,
        ) {
            require(items.isNotEmpty() && items.size <= maxFiles) { "INVALID_BATCH_SIZE" }
            var totalBytes = 0
            for ((filePath, content) in items) {
                validateOutlineInput(filePath, content, maxDepth, maxItems)
                if (content != null) {
                    totalBytes += content.toByteArray(Charsets.UTF_8).size
                    require(totalBytes <= maxTotalBytes) { "BATCH_CONTENT_TOO_LARGE" }
                }
            }
        }

        private fun shadowSeverityRank(problem: ShadowProblem): Int = when {
            problem.toolId == "PSI_SYNTAX" -> 0
            problem.severity == "ERROR" -> 1
            problem.severity == "WARNING" -> 2
            else -> 3
        }

        /** Prioritizes PSI_SYNTAX & ERROR above WARNING/WEAK_WARNING before trimming, then restores offset order. */
        internal fun prioritizeShadowProblems(
            items: List<ShadowProblem>,
            maxProblems: Int = 200,
        ): Pair<List<ShadowProblem>, Boolean> {
            val truncated = items.size > maxProblems
            val kept = if (!truncated) {
                items
            } else {
                items.sortedWith(
                    compareBy<ShadowProblem>(
                        { shadowSeverityRank(it) },
                        { it.startOffset },
                        { it.description },
                    ),
                ).take(maxProblems)
            }
            val ordered = kept.sortedWith(
                compareBy<ShadowProblem>(
                    { it.startOffset },
                    { shadowSeverityRank(it) },
                    { it.description },
                ),
            )
            return ordered to truncated
        }

        internal fun validateShadowBatch(
            items: List<Pair<String, String?>>,
            timeoutMs: Int,
            maxFiles: Int = 8,
            maxTotalBytes: Int = 512 * 1024,
            minTimeoutMs: Int = 500,
            maxTimeoutMs: Int = 15_000,
        ) {
            require(timeoutMs in minTimeoutMs..maxTimeoutMs) { "INVALID_TIMEOUT" }
            require(items.isNotEmpty() && items.size <= maxFiles) { "INVALID_BATCH_SIZE" }
            var totalBytes = 0
            for ((filePath, content) in items) {
                validateShadowInput(filePath, content, timeoutMs, minTimeoutMs, maxTimeoutMs)
                if (content != null) {
                    totalBytes += content.toByteArray(Charsets.UTF_8).size
                    require(totalBytes <= maxTotalBytes) { "BATCH_CONTENT_TOO_LARGE" }
                }
            }
        }
    }

    private fun leaseSnapshot(id: String): Pair<Path, Set<String>> = engine.withActiveLease(id) { lease ->
        Path.of(lease.projectPath).toRealPath() to lease.probes.toSet()
    }

    private fun resolveTarget(root: Path, probes: Set<String>, file: String): Path {
        val relative = Path.of(file)
        require(!relative.isAbsolute && relative.normalize().toString() == file && file in probes) { "FILE_NOT_DECLARED" }
        require(relative.none { it.toString() in setOf(".git", ".idea") }) { "METADATA_NOT_ALLOWED" }
        val path = root.resolve(relative)
        var part = root
        for (segment in relative) {
            part = part.resolve(segment)
            require(!Files.isSymbolicLink(part)) { "SYMLINK_NOT_ALLOWED" }
        }
        require(path.toRealPath().startsWith(root) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "INVALID_FILE" }
        require(Files.size(path) <= MAX_BYTES) { "FILE_TOO_LARGE" }
        return path
    }

    private fun target(lease: Lease, file: String): Path =
        resolveTarget(Path.of(lease.projectPath).toRealPath(), lease.probes.toSet(), file)

    private fun bytes(path: Path): ByteArray = Files.newInputStream(path).use { input ->
        input.readNBytes(MAX_BYTES + 1).also { require(it.size <= MAX_BYTES) { "FILE_TOO_LARGE" } }
    }

    fun declaredPath(id: String, file: String): Path {
        val (root, probes) = leaseSnapshot(id)
        return resolveTarget(root, probes, file)
    }

    fun declaredPaths(id: String, selected: List<String>): List<Pair<String, Path>> {
        val (root, probes) = leaseSnapshot(id)
        return selected.map { it to resolveTarget(root, probes, it) }
    }

    internal fun readResolved(
        id: String,
        file: String,
        path: Path,
        startLine: Int? = null,
        endLine: Int? = null,
    ): Map<String, Any> {
        require(startLine == null || startLine >= 1) { "INVALID_LINE_RANGE" }
        require(endLine == null || endLine >= 1) { "INVALID_LINE_RANGE" }
        if (startLine != null && endLine != null) {
            require(endLine >= startLine) { "INVALID_LINE_RANGE" }
        }
        val content = bytes(path)
        val digest = sha256(content)
        val fullText = decodeStrictUtf8(content)
        engine.withActiveLease(id) { }
        val lines = if (fullText.isEmpty()) emptyList() else fullText.split("\n")
        val totalLines = lines.size
        if (startLine == null && endLine == null) {
            return mapOf(
                "filePath" to file,
                "sha256" to digest,
                "text" to fullText,
                "totalLines" to totalLines,
                "semanticReady" to false,
            )
        }
        val from = startLine ?: 1
        val to = endLine ?: maxOf(totalLines, 1)
        require(to >= from) { "INVALID_LINE_RANGE" }
        if (totalLines > 0) {
            require(from <= totalLines) { "INVALID_LINE_RANGE" }
        }
        val effectiveTo = if (totalLines == 0) 0 else minOf(to, totalLines)
        val slice = if (totalLines == 0) "" else lines.subList(from - 1, effectiveTo).joinToString("\n")
        return mapOf(
            "filePath" to file,
            "sha256" to digest,
            "text" to slice,
            "startLine" to from,
            "endLine" to effectiveTo,
            "totalLines" to totalLines,
            "truncated" to (from > 1 || effectiveTo < totalLines),
            "semanticReady" to false,
        )
    }

    fun read(id: String, file: String, startLine: Int? = null, endLine: Int? = null): Map<String, Any> =
        readResolved(id, file, declaredPath(id, file), startLine, endLine)

    internal fun readManyResolved(
        id: String,
        resolved: List<Pair<String, Path>>,
        startLine: Int? = null,
        endLine: Int? = null,
    ): Map<String, Any> {
        require(resolved.isNotEmpty() && resolved.size <= 8) { "BATCH_FILE_LIMIT" }
        val results = resolved.distinctBy { it.first }.map { (file, path) -> readResolved(id, file, path, startLine, endLine) }
        val totalBytes = results.sumOf { (it.getValue("text") as String).toByteArray(Charsets.UTF_8).size }
        require(totalBytes <= 1_048_576) { "BATCH_BYTES_LIMIT" }
        return mapOf("files" to results, "totalBytes" to totalBytes, "semanticReady" to false)
    }

    fun readMany(id: String, paths: List<String>, startLine: Int? = null, endLine: Int? = null): Map<String, Any> {
        require(paths.isNotEmpty() && paths.size <= 8) { "BATCH_FILE_LIMIT" }
        return readManyResolved(id, declaredPaths(id, paths), startLine, endLine)
    }

    private fun buildMatchEntry(
        file: String,
        lines: List<String>,
        lineIndex: Int,
        contextLines: Int,
        queryTag: String? = null,
    ): Map<String, Any> {
        val base = linkedMapOf<String, Any>(
            "filePath" to file,
            "line" to lineIndex + 1,
        )
        if (queryTag != null) base["query"] = queryTag
        base["text"] = lines[lineIndex].take(2000)
        if (contextLines > 0) {
            val beforeStart = maxOf(0, lineIndex - contextLines)
            val afterEnd = minOf(lines.size, lineIndex + 1 + contextLines)
            base["before"] = lines.subList(beforeStart, lineIndex).map { it.take(500) }
            base["after"] = lines.subList(lineIndex + 1, afterEnd).map { it.take(500) }
        }
        return base
    }

    internal fun searchManyResolved(
        id: String,
        queries: List<String>,
        resolved: List<Pair<String, Path>>,
        ignoreCase: Boolean = false,
        regex: Boolean = false,
        contextLines: Int = 0,
    ): Map<String, Any> {
        require(queries.isNotEmpty() && queries.size <= 8) { "QUERY_LIMIT" }
        require(queries.all { it.isNotEmpty() && it.length <= 4096 }) { "INVALID_QUERY" }
        require(resolved.isNotEmpty() && resolved.size <= 32) { "INVALID_PATHS" }
        require(contextLines in 0..3) { "INVALID_CONTEXT_LINES" }
        val distinctQueries = queries.distinct().map { it to compileSearchMatcher(it, ignoreCase, regex) }
        val matches = mutableListOf<Map<String, Any>>()
        for ((file, path) in resolved.distinctBy { it.first }) {
            val text = decodeStrictUtf8(bytes(path))
            val lines = if (text.isEmpty()) emptyList() else text.lines()
            for (idx in lines.indices) {
                val line = lines[idx]
                for ((query, matcher) in distinctQueries) {
                    if (!matcher(line)) continue
                    if (matches.size == 100) {
                        engine.withActiveLease(id) { }
                        return mapOf("matches" to matches, "truncated" to true, "semanticReady" to false)
                    }
                    matches.add(buildMatchEntry(file, lines, idx, contextLines, queryTag = query))
                }
            }
        }
        engine.withActiveLease(id) { }
        return mapOf("matches" to matches, "truncated" to false, "semanticReady" to false)
    }

    fun searchMany(
        id: String,
        queries: List<String>,
        paths: List<String>,
        ignoreCase: Boolean = false,
        regex: Boolean = false,
        contextLines: Int = 0,
    ): Map<String, Any> {
        require(queries.isNotEmpty() && queries.size <= 8) { "QUERY_LIMIT" }
        require(queries.all { it.isNotEmpty() && it.length <= 4096 }) { "INVALID_QUERY" }
        require(paths.isNotEmpty() && paths.size <= 32) { "INVALID_PATHS" }
        require(contextLines in 0..3) { "INVALID_CONTEXT_LINES" }
        return searchManyResolved(id, queries, declaredPaths(id, paths), ignoreCase, regex, contextLines)
    }

    internal fun searchResolved(
        id: String,
        q: String,
        resolved: List<Pair<String, Path>>,
        ignoreCase: Boolean = false,
        regex: Boolean = false,
        contextLines: Int = 0,
    ): Map<String, Any> {
        require(q.isNotEmpty() && q.length <= 4096) { "INVALID_QUERY" }
        require(resolved.size <= 32 && resolved.isNotEmpty()) { "INVALID_PATHS" }
        require(contextLines in 0..3) { "INVALID_CONTEXT_LINES" }
        val matcher = compileSearchMatcher(q, ignoreCase, regex)
        val matches = mutableListOf<Map<String, Any>>()
        var truncated = false
        for ((file, path) in resolved.distinctBy { it.first }) {
            val text = decodeStrictUtf8(bytes(path))
            val lines = if (text.isEmpty()) emptyList() else text.lines()
            for (idx in lines.indices) {
                if (matcher(lines[idx])) {
                    if (matches.size == 100) { truncated = true; break }
                    matches.add(buildMatchEntry(file, lines, idx, contextLines))
                }
            }
            if (truncated) break
        }
        engine.withActiveLease(id) { }
        return mapOf("matches" to matches, "truncated" to truncated, "semanticReady" to false)
    }

    fun search(
        id: String,
        q: String,
        paths: List<String>,
        ignoreCase: Boolean = false,
        regex: Boolean = false,
        contextLines: Int = 0,
    ): Map<String, Any> {
        require(q.isNotEmpty() && q.length <= 4096) { "INVALID_QUERY" }
        require(paths.size <= 32 && paths.isNotEmpty()) { "INVALID_PATHS" }
        require(contextLines in 0..3) { "INVALID_CONTEXT_LINES" }
        return searchResolved(id, q, declaredPaths(id, paths), ignoreCase, regex, contextLines)
    }

    internal fun prepareReplacementResolved(id: String, file: String, path: Path, expectedSha256: String, oldText: String, newText: String): PreparedReplacement {
        require(expectedSha256.matches(Regex("[0-9a-f]{64}")) && oldText.isNotEmpty()) { "INVALID_REPLACEMENT" }
        val before = bytes(path)
        check(sha256(before) == expectedSha256) { "STALE_FILE" }
        val text = decodeStrictUtf8(before)
        val first = text.indexOf(oldText)
        require(first >= 0 && text.indexOf(oldText, first + 1) < 0) { "REPLACEMENT_NOT_UNIQUE" }
        val after = text.replaceRange(first, first + oldText.length, newText).toByteArray(Charsets.UTF_8)
        require(after.size <= MAX_BYTES) { "FILE_TOO_LARGE" }
        engine.withActiveLease(id) { }
        return PreparedReplacement(id, file, path, before, after)
    }

    fun prepareReplacement(id: String, file: String, expectedSha256: String, oldText: String, newText: String): PreparedReplacement =
        prepareReplacementResolved(id, file, declaredPath(id, file), expectedSha256, oldText, newText)

    fun commitReplacement(prepared: PreparedReplacement) = engine.withActiveLease(prepared.leaseId) { lease ->
        check(target(lease, prepared.file) == prepared.path) { "FILE_IDENTITY_CHANGED" }
        check(bytes(prepared.path).contentEquals(prepared.before)) { "STALE_FILE" }
        Files.write(prepared.path, prepared.after)
        Unit
    }

    fun verifyReplacement(prepared: PreparedReplacement): Map<String, Any> {
        check(bytes(prepared.path).contentEquals(prepared.after)) { "WRITE_REQUIRES_READBACK" }
        return mapOf(
            "filePath" to prepared.file,
            "sha256" to sha256(prepared.after),
            "changed" to !prepared.after.contentEquals(prepared.before),
            "semanticReady" to false,
        )
    }

    fun replace(id: String, file: String, expectedSha256: String, oldText: String, newText: String): Map<String, Any> {
        val prepared = prepareReplacement(id, file, expectedSha256, oldText, newText)
        commitReplacement(prepared)
        return verifyReplacement(prepared)
    }
}

class PreparedReplacement internal constructor(
    internal val leaseId: String,
    internal val file: String,
    internal val path: Path,
    internal val before: ByteArray,
    internal val after: ByteArray,
)
