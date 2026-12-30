package dev.lumlase.idea

import com.intellij.codeInsight.daemon.impl.DaemonProgressIndicator
import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Lease-free read-only symbol index search against an already-open IDEA project.
 * Backed by ChooseByNameContributor / FindSymbolParameters with a bounded 64-slot 30s LRU cache.
 */
class SymbolSearch {
    private data class CacheKey(
        val projectPath: String,
        val query: String,
        val kind: String,
        val pathPrefix: String,
        val includeLibraries: Boolean,
        val limit: Int,
        val psiModCount: Long,
    )

    private data class CacheEntry(
        val payload: Map<String, Any?>,
        val expiresAtMs: Long,
    )

    private data class CachedFileMeta(
        val document: Document?,
        val relPath: String,
        val external: Boolean,
        val testSource: Boolean,
    )

    fun search(
        projectPath: String,
        query: String,
        kind: String = "all",
        pathPrefix: String? = null,
        includeLibraries: Boolean = false,
        limit: Int = DEFAULT_LIMIT,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): Map<String, Any?> {
        val startedNs = System.nanoTime()
        try {
            LeaseFiles.validateSymbolSearchInput(query, kind, pathPrefix, limit, timeoutMs)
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

        val normalizedQuery = query.trim()
        val normalizedPrefix = pathPrefix?.replace('\\', '/')?.trim('/')?.takeIf { it.isNotEmpty() }.orEmpty()

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return errorResult("PROJECT_NOT_OPEN")
        }

        val cacheKey = CacheKey(
            projectPath = canonicalProject,
            query = normalizedQuery,
            kind = kind,
            pathPrefix = normalizedPrefix,
            includeLibraries = includeLibraries,
            limit = limit,
            psiModCount = psiModCount,
        )
        getCached(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("searchCacheHit" to true, "elapsedMs" to 0L)
        }

        val (outcome, coalesced) = singleFlight.execute(cacheKey) {
            getCached(cacheKey)?.let { return@execute it }
            executions.incrementAndGet()

            val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
            data class CandidateItem(
                val langPriority: Int,
                val matchRank: Int,
                val nameLen: Int,
                val payload: Map<String, Any?>,
            )

            val candidates = mutableListOf<CandidateItem>()
            var truncated = false
            var timedOut = false
            var scopeMode = if (includeLibraries) "ALL" else "PROJECT"
            var abortPayload: Map<String, Any?>? = null

            val indicator = DaemonProgressIndicator()
            val timeoutHandle = timeoutScheduler.schedule(
                {
                    timedOut = true
                    indicator.cancel("Symbol search timeout after ${timeoutMs}ms")
                },
                timeoutMs.toLong(),
                TimeUnit.MILLISECONDS,
            )

            try {
                if (!indicator.isRunning) indicator.start()
                ProgressManager.getInstance().executeProcessUnderProgress(
                    {
                        ApplicationManager.getApplication().runReadAction {
                            if (project.isDisposed) {
                                abortPayload = errorResult("PROJECT_NOT_OPEN")
                                return@runReadAction
                            }
                            if (DumbService.isDumb(project)) {
                                abortPayload = errorResult("PROJECT_INDEXING", extra = mapOf("projectPath" to canonicalProject))
                                return@runReadAction
                            }

                            val root = Path.of(canonicalProject)
                            val baseProjectScope = GlobalSearchScope.projectScope(project)
                            var scope = if (includeLibraries) GlobalSearchScope.allScope(project) else baseProjectScope
                            if (!includeLibraries && normalizedPrefix.isNotEmpty()) {
                                val prefixPath = root.resolve(normalizedPrefix).normalize()
                                if (!Files.isDirectory(prefixPath)) {
                                    scopeMode = "PREFIX_EMPTY"
                                    return@runReadAction
                                }
                                val prefixVf = LocalFileSystem.getInstance().findFileByNioFile(prefixPath)
                                if (prefixVf != null) {
                                    scope = baseProjectScope.intersectWith(GlobalSearchScopesCore.directoryScope(project, prefixVf, true))
                                    scopeMode = "DIRECTORY_SCOPED"
                                }
                            }

                            val contributors = if (kind == "class") {
                                ChooseByNameContributor.CLASS_EP_NAME.extensionList
                            } else {
                                ChooseByNameContributor.SYMBOL_EP_NAME.extensionList
                            }

                            val matchedByContributor = linkedMapOf<String, MutableList<ChooseByNameContributor>>()
                            val perContributorCap = maxOf(limit * 4, 80)
                            val globalCap = maxOf(limit * 24, 600)
                            for (contributor in contributors) {
                                if (matchedByContributor.size >= globalCap) break
                                if (System.nanoTime() >= deadlineNs) {
                                    timedOut = true
                                    truncated = true
                                    break
                                }
                                ProgressManager.checkCanceled()
                                try {
                                    if (!contributor.isAvailableNow(project)) continue
                                    var perContributorCount = 0
                                    if (contributor is ChooseByNameContributorEx) {
                                        contributor.processNames(
                                            Processor { name ->
                                                if (System.nanoTime() >= deadlineNs) {
                                                    timedOut = true
                                                    truncated = true
                                                    return@Processor false
                                                }
                                                if (name.contains(normalizedQuery, ignoreCase = true) || matchesCamelHumps(name, normalizedQuery)) {
                                                    val list = matchedByContributor.getOrPut(name) { ArrayList(2) }
                                                    if (!list.contains(contributor)) {
                                                        list.add(contributor)
                                                        perContributorCount += 1
                                                    }
                                                }
                                                perContributorCount < perContributorCap && matchedByContributor.size < globalCap
                                            },
                                            scope,
                                            null,
                                        )
                                    } else {
                                        for (name in contributor.getNames(project, includeLibraries)) {
                                            if (System.nanoTime() >= deadlineNs) {
                                                timedOut = true
                                                truncated = true
                                                break
                                            }
                                            if (name.contains(normalizedQuery, ignoreCase = true) || matchesCamelHumps(name, normalizedQuery)) {
                                                val list = matchedByContributor.getOrPut(name) { ArrayList(2) }
                                                if (!list.contains(contributor)) {
                                                    list.add(contributor)
                                                    perContributorCount += 1
                                                }
                                                if (perContributorCount >= perContributorCap || matchedByContributor.size >= globalCap) break
                                            }
                                        }
                                    }
                                } catch (pce: ProcessCanceledException) {
                                    throw pce
                                } catch (e: VirtualMachineError) {
                                    throw e
                                } catch (_: Throwable) {
                                    // Isolate third-party/language contributor failures during headless index lookup.
                                }
                            }

                            fun nameMatchRank(name: String): Int = when {
                                name.equals(normalizedQuery, ignoreCase = true) -> 0
                                name.startsWith(normalizedQuery, ignoreCase = true) -> 1
                                name.contains(normalizedQuery, ignoreCase = true) -> 2
                                else -> 3
                            }

                            val rankedNames = matchedByContributor.keys
                                .sortedWith(
                                    compareBy<String>(
                                        { nameMatchRank(it) },
                                        { it.length },
                                        { it },
                                    ),
                                )
                                .take(maxOf(limit * 6, 120))

                            val fileIndex = ProjectFileIndex.getInstance(project)
                            val docManager = FileDocumentManager.getInstance()
                            val findParams = FindSymbolParameters.wrap(normalizedQuery, scope)
                            val metaCache = HashMap<VirtualFile, CachedFileMeta?>(32)
                            val collectCap = maxOf(limit * 3, 60)
                            val seen = HashSet<String>()

                            nameLoop@ for (candidateName in rankedNames) {
                                if (candidates.size >= collectCap) {
                                    truncated = true
                                    break
                                }
                                if (System.nanoTime() >= deadlineNs) {
                                    timedOut = true
                                    truncated = true
                                    break
                                }
                                ProgressManager.checkCanceled()
                                val matchRank = nameMatchRank(candidateName)
                                val candidateContributors = matchedByContributor[candidateName].orEmpty()
                                for (contributor in candidateContributors) {
                                    if (System.nanoTime() >= deadlineNs) {
                                        timedOut = true
                                        truncated = true
                                        break@nameLoop
                                    }
                                    val collected = mutableListOf<NavigationItem>()
                                    try {
                                        if (!contributor.isAvailableNow(project)) continue
                                        if (contributor is ChooseByNameContributorEx) {
                                            contributor.processElementsWithName(
                                                candidateName,
                                                Processor { item ->
                                                    collected.add(item)
                                                    candidates.size + collected.size <= collectCap + 16 && System.nanoTime() < deadlineNs
                                                },
                                                findParams,
                                            )
                                        } else {
                                            for (item in contributor.getItemsByName(candidateName, normalizedQuery, project, includeLibraries)) {
                                                collected.add(item)
                                                if (candidates.size + collected.size > collectCap + 16 || System.nanoTime() >= deadlineNs) break
                                            }
                                        }
                                    } catch (pce: ProcessCanceledException) {
                                        throw pce
                                    } catch (e: VirtualMachineError) {
                                        throw e
                                    } catch (_: Throwable) {
                                        continue
                                    }

                                    for (item in collected) {
                                        val psi = item as? PsiElement ?: continue
                                        val psiFile = psi.containingFile ?: continue
                                        val vFile = psiFile.virtualFile ?: continue

                                        val simpleKind = psi.javaClass.simpleName
                                        if (!matchesKindFilter(kind, simpleKind)) continue

                                        val meta = metaCache.getOrPut(vFile) {
                                            val rawFilePath = vFile.path
                                            val (rel, isExternal) = if (vFile.isInLocalFileSystem) {
                                                val nio = runCatching { Path.of(rawFilePath).normalize() }.getOrNull() ?: return@getOrPut null
                                                if (nio.startsWith(root)) {
                                                    val r = root.relativize(nio).toString().replace('\\', '/')
                                                    if (r.startsWith(".git/") || r.startsWith(".idea/")) return@getOrPut null
                                                    if (normalizedPrefix.isNotEmpty() && r != normalizedPrefix && !r.startsWith("$normalizedPrefix/")) {
                                                        return@getOrPut null
                                                    }
                                                    r to false
                                                } else {
                                                    if (!includeLibraries) return@getOrPut null
                                                    rawFilePath to true
                                                }
                                            } else {
                                                if (!includeLibraries) return@getOrPut null
                                                rawFilePath to true
                                            }
                                            CachedFileMeta(
                                                document = docManager.getDocument(vFile),
                                                relPath = rel,
                                                external = isExternal,
                                                testSource = !isExternal && fileIndex.isInTestSourceContent(vFile),
                                            )
                                        } ?: continue

                                        val relPath = meta.relPath
                                        val external = meta.external

                                        val offset = (psi as? PsiNameIdentifierOwner)?.nameIdentifier?.textOffset ?: psi.textOffset
                                        val doc = meta.document
                                        val (line, column) = if (doc != null && doc.textLength > 0) {
                                            val clamped = offset.coerceIn(0, doc.textLength)
                                            val lineZero = doc.getLineNumber(clamped)
                                            (lineZero + 1) to (clamped - doc.getLineStartOffset(lineZero) + 1)
                                        } else {
                                            null to null
                                        }

                                        val symbolName = item.name?.takeIf { it.isNotBlank() } ?: candidateName
                                        val dedupKey = "$relPath:${line ?: 0}:${column ?: 0}:$symbolName"
                                        if (!seen.add(dedupKey)) continue

                                        if (candidates.size >= collectCap) {
                                            truncated = true
                                            break@nameLoop
                                        }

                                        val langId = psi.language.id
                                        val container = item.presentation?.locationString?.trim()?.takeIf { it.isNotEmpty() }
                                        candidates.add(
                                            CandidateItem(
                                                langPriority = languagePriority(langId, external),
                                                matchRank = matchRank,
                                                nameLen = symbolName.length,
                                                payload = linkedMapOf<String, Any?>(
                                                    "name" to symbolName,
                                                    "kind" to simpleKind,
                                                    "language" to langId,
                                                    "filePath" to relPath,
                                                    "line" to line,
                                                    "column" to column,
                                                    "external" to external,
                                                    "testSource" to meta.testSource,
                                                    "container" to container,
                                                ),
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    },
                    indicator,
                )
            } catch (pce: ProcessCanceledException) {
                if (!timedOut) throw pce
                truncated = true
            } finally {
                timeoutHandle.cancel(false)
                if (indicator.isRunning) indicator.stop()
            }

            if (abortPayload != null) {
                return@execute abortPayload!!
            }
            if (timedOut) {
                timeouts.incrementAndGet()
                truncated = true
            }
            if (candidates.size > limit) {
                truncated = true
            }
            val items = candidates
                .sortedWith(compareBy<CandidateItem>({ it.langPriority }, { it.matchRank }, { it.nameLen }))
                .take(limit)
                .map { it.payload }

            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            val computed = linkedMapOf<String, Any?>(
                "ok" to true,
                "projectPath" to canonicalProject,
                "query" to normalizedQuery,
                "kind" to kind,
                "scopeMode" to scopeMode,
                "includeLibraries" to includeLibraries,
                "searchCacheHit" to false,
                "count" to items.size,
                "truncated" to truncated,
                "timedOut" to timedOut,
                "elapsedMs" to elapsedMs,
                "items" to items,
            )

            if (!timedOut) {
                putCached(cacheKey, computed)
            }
            computed
        }
        return if (coalesced && outcome["ok"] == true) {
            outcome + mapOf("searchCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            outcome
        }
    }

    private fun matchesCamelHumps(name: String, query: String): Boolean {
        if (query.length < 2 || query.length > name.length || !query.all { it.isLetterOrDigit() }) return false
        var qi = 0
        for (i in name.indices) {
            val ch = name[i]
            val prev = if (i > 0) name[i - 1] else '\u0000'
            val isWordStart = i == 0 ||
                !prev.isLetterOrDigit() ||
                (ch.isUpperCase() && !prev.isUpperCase())
            if (isWordStart && ch.equals(query[qi], ignoreCase = true)) {
                qi += 1
                if (qi == query.length) return true
            }
        }
        return false
    }

    private fun languagePriority(languageId: String, external: Boolean): Int {
        val norm = languageId.lowercase()
        val isCoreCode = norm in CORE_CODE_LANGUAGES
        val isStyleOrData = norm in LOW_PRIORITY_LANGUAGES
        return when {
            isCoreCode && !external -> 0
            isCoreCode -> 1
            !isStyleOrData && !external -> 2
            !isStyleOrData -> 3
            !external -> 4
            else -> 5
        }
    }

    private fun matchesKindFilter(kind: String, simpleClassName: String): Boolean = when (kind) {
        "class" -> true
        "method" -> simpleClassName.contains("Method") || simpleClassName.contains("Function") || simpleClassName.contains("Constructor")
        "field" -> simpleClassName.contains("Field") || simpleClassName.contains("Property") || simpleClassName.contains("Variable") || simpleClassName.contains("EnumConstant")
        else -> true
    }

    private fun errorResult(code: String, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        mapOf("ok" to false, "error" to code) + extra

    companion object {
        const val DEFAULT_LIMIT = 20
        const val DEFAULT_TIMEOUT_MS = 5000
        private const val CACHE_LIMIT = 64
        private const val CACHE_TTL_MS = 30_000L
        private val CORE_CODE_LANGUAGES = setOf(
            "java", "kotlin", "typescript", "javascript", "ecmascript 6",
            "rust", "python", "go", "groovy", "scala",
        )
        private val LOW_PRIORITY_LANGUAGES = setOf(
            "css", "scss", "less", "html", "xml", "sql", "json", "yaml",
        )

        private val cacheLock = Any()
        private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "agent-idea-symbol-search-timeout").apply { isDaemon = true }
        }
        private val singleFlight = SingleFlight<CacheKey, Map<String, Any?>>()
        private val cacheHits = AtomicLong()
        private val executions = AtomicLong()
        private val timeouts = AtomicLong()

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
                "timeouts" to timeouts.get(),
            )
        }
    }
}
