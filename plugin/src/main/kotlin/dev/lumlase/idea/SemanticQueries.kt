package dev.lumlase.idea

import com.google.gson.GsonBuilder
import com.intellij.codeInsight.daemon.impl.DaemonProgressIndicator
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** Bounded, read-only PSI queries with per-query metadata caching and bounded LRU result caching. */
class SemanticQueries : McpToolset {
    private val gson = GsonBuilder().serializeNulls().create()

    private data class CachedFileMeta(
        val document: Document?,
        val filePath: String,
        val external: Boolean,
        val testSource: Boolean,
    )

    private data class QueryCacheKey(
        val projectPath: String,
        val filePath: String,
        val line: Int?,
        val column: Int?,
        val symbolName: String,
        val pathPrefix: String,
        val excludeTests: Boolean,
        val limit: Int,
        val impact: Boolean,
        val scopeLabel: String,
        val psiModCount: Long,
    )

    private data class QueryCacheEntry(
        val payload: Map<String, Any?>,
        val expiresAtMs: Long,
    )

    private data class HierarchyCacheKey(
        val projectPath: String,
        val filePath: String,
        val line: Int?,
        val column: Int?,
        val symbolName: String,
        val pathPrefix: String,
        val excludeTests: Boolean,
        val depth: Int,
        val maxNodes: Int,
        val direction: String,
        val psiModCount: Long,
    )

    private data class TypeHierarchyCacheKey(
        val projectPath: String,
        val filePath: String,
        val line: Int?,
        val column: Int?,
        val symbolName: String,
        val pathPrefix: String,
        val excludeTests: Boolean,
        val direction: String,
        val depth: Int,
        val maxNodes: Int,
        val psiModCount: Long,
    )

    @McpTool @McpDescription("Read one symbol's declaration, real PSI references and implementations. Requires an active semantic lease, exact projectPath and declared file_path. line/column are 1-based UTF-16 positions. Bounded, read-only; incomplete/truncated results are explicit. Use native analyze_calls separately for actual call hierarchy.")
    suspend fun agent_idea_symbol_context(leaseId: String, file_path: String, line: Int, column: Int,
                                         @McpDescription("Maximum unique results across all phases, 1-100; default 50.") maxResults: Int = 50,
                                         @McpDescription("Query budget in milliseconds, 100-10000; default 5000.") timeoutMs: Int = 5000): String =
        gson.toJson(query(coroutineContext.project, leaseId, file_path, line, column, maxResults, timeoutMs, false))

    @McpTool @McpDescription("Preview direct change impact using PSI references and implementations, grouped by file with related test-source files. Requires active semantic lease and declared file_path; line/column are 1-based UTF-16. No edits. Does not infer transitive calls, reflection, runtime coverage or test success. Inspect complete/truncated before relying on absence.")
    suspend fun agent_idea_change_impact(leaseId: String, file_path: String, line: Int, column: Int,
                                        @McpDescription("Maximum unique results across all phases, 1-100; default 50.") maxResults: Int = 50,
                                        @McpDescription("Query budget in milliseconds, 100-10000; default 5000.") timeoutMs: Int = 5000): String =
        gson.toJson(query(coroutineContext.project, leaseId, file_path, line, column, maxResults, timeoutMs, true))

    /** Lease-free bounded read-only PSI query against an already-open IDEA project (safe for V4 Plan B). */
    fun queryReadOnly(
        projectPath: String,
        filePath: String,
        line: Int? = null,
        column: Int? = null,
        impact: Boolean = false,
        maxResults: Int = 50,
        timeoutMs: Int = 5000,
        symbolName: String? = null,
        pathPrefix: String? = null,
        excludeTests: Boolean = false,
    ): Map<String, Any?> {
        val normalizedFile = filePath.replace('\\', '/')
        try {
            LeaseFiles.validateSymbolContextReadOnlyInput(normalizedFile, line, column, symbolName, maxResults, timeoutMs, pathPrefix)
        } catch (e: IllegalArgumentException) {
            return mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_ARGUMENT"))
        }
        if (ApplicationManager.getApplication().isDispatchThread) {
            return mapOf("ok" to false, "complete" to false, "reason" to "BACKGROUND_THREAD_REQUIRED")
        }

        val canonicalProject = canonicalPathOrNull(projectPath)
            ?: return mapOf("ok" to false, "complete" to false, "reason" to "INVALID_PROJECT_PATH")

        val project = ProjectManager.getInstance().openProjects
            .firstOrNull { !it.isDisposed && canonicalPathOrNull(it.basePath) == canonicalProject }
            ?: return mapOf(
                "ok" to false,
                "complete" to false,
                "reason" to "PROJECT_NOT_OPEN",
                "projectPath" to canonicalProject,
            )

        if (!project.isInitialized || DumbService.isDumb(project)) {
            return mapOf("ok" to false, "complete" to false, "reason" to "INDEXING", "retryAfterMs" to 2000)
        }

        val root = Path.of(canonicalProject)
        val path = try {
            resolveWorktreeSourceFile(root, normalizedFile)
        } catch (e: IllegalArgumentException) {
            return mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_FILE"))
        }

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return mapOf("ok" to false, "complete" to false, "reason" to "PROJECT_CLOSED")
        }

        val normalizedSymbol = symbolName?.trim().orEmpty()
        val normalizedPrefix = LeaseFiles.validatePathPrefix(pathPrefix)
        val cacheKey = QueryCacheKey(canonicalProject, normalizedFile, line, column, normalizedSymbol, normalizedPrefix, excludeTests, maxResults, impact, "READONLY_OPEN_PROJECT", psiModCount)
        getCachedResult(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("semanticCacheHit" to true, "elapsedMs" to 0L)
        }

        val (outcome, coalesced) = queryFlight.execute(cacheKey) {
            getCachedResult(cacheKey)?.let { return@execute it }
            if (!slots.tryAcquire()) {
                busyRejections.incrementAndGet()
                return@execute mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_BUSY", "retryAfterMs" to 2000)
            }

            executions.incrementAndGet()
            val started = System.nanoTime()
            var timedOut = false
            val indicator = DaemonProgressIndicator()
            val timeoutHandle = timeoutScheduler.schedule(
                {
                    timedOut = true
                    indicator.cancel("Semantic readonly query timeout after ${timeoutMs}ms")
                },
                timeoutMs.toLong(),
                TimeUnit.MILLISECONDS,
            )
            try {
                var output: Map<String, Any?> = mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
                try {
                    if (!indicator.isRunning) indicator.start()
                    ProgressManager.getInstance().executeProcessUnderProgress(
                        {
                            ApplicationManager.getApplication().runReadAction {
                                output = runReadQuery(
                                    project = project,
                                    root = root,
                                    path = path,
                                    line = line,
                                    column = column,
                                    symbolName = symbolName,
                                    limit = maxResults,
                                    timeoutMs = timeoutMs,
                                    impact = impact,
                                    scopeLabel = "READONLY_OPEN_PROJECT",
                                    requireCommittedDoc = false,
                                    pathPrefix = normalizedPrefix,
                                    excludeTests = excludeTests,
                                )
                            }
                        },
                        indicator,
                    )
                } catch (pce: ProcessCanceledException) {
                    if (!timedOut) throw pce
                    output = mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
                } catch (e: IllegalArgumentException) {
                    output = mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_ARGUMENT"))
                } catch (e: IllegalStateException) {
                    output = mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_STATE"))
                } finally {
                    timeoutHandle.cancel(false)
                    if (indicator.isRunning) indicator.stop()
                }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                val finalPayload = output + mapOf("semanticCacheHit" to false, "elapsedMs" to elapsedMs)
                if (finalPayload["ok"] == true) {
                    putCachedResult(cacheKey, finalPayload)
                }
                finalPayload
            } finally {
                slots.release()
            }
        }
        return if (coalesced && outcome["ok"] == true) {
            outcome + mapOf("semanticCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            outcome
        }
    }

    /** Lease-free bounded multi-hop incoming/outgoing/both call hierarchy BFS against an already-open IDEA project. */
    fun callHierarchyReadOnly(
        projectPath: String,
        filePath: String,
        line: Int? = null,
        column: Int? = null,
        depth: Int = 2,
        maxNodes: Int = 40,
        timeoutMs: Int = 5000,
        direction: String = "incoming",
        symbolName: String? = null,
        pathPrefix: String? = null,
        excludeTests: Boolean = false,
    ): Map<String, Any?> {
        val normalizedFile = filePath.replace('\\', '/')
        try {
            LeaseFiles.validateCallHierarchyInput(normalizedFile, line, column, depth, maxNodes, timeoutMs, direction, symbolName, pathPrefix)
        } catch (e: IllegalArgumentException) {
            return mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_ARGUMENT"))
        }
        if (ApplicationManager.getApplication().isDispatchThread) {
            return mapOf("ok" to false, "complete" to false, "reason" to "BACKGROUND_THREAD_REQUIRED")
        }

        val canonicalProject = canonicalPathOrNull(projectPath)
            ?: return mapOf("ok" to false, "complete" to false, "reason" to "INVALID_PROJECT_PATH")

        val project = ProjectManager.getInstance().openProjects
            .firstOrNull { !it.isDisposed && canonicalPathOrNull(it.basePath) == canonicalProject }
            ?: return mapOf(
                "ok" to false,
                "complete" to false,
                "reason" to "PROJECT_NOT_OPEN",
                "projectPath" to canonicalProject,
            )

        if (!project.isInitialized || DumbService.isDumb(project)) {
            return mapOf("ok" to false, "complete" to false, "reason" to "INDEXING", "retryAfterMs" to 2000)
        }

        val root = Path.of(canonicalProject)
        val path = try {
            resolveWorktreeSourceFile(root, normalizedFile)
        } catch (e: IllegalArgumentException) {
            return mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_FILE"))
        }

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return mapOf("ok" to false, "complete" to false, "reason" to "PROJECT_CLOSED")
        }

        val normalizedSymbol = symbolName?.trim().orEmpty()
        val normalizedPrefix = LeaseFiles.validatePathPrefix(pathPrefix)
        val cacheKey = HierarchyCacheKey(canonicalProject, normalizedFile, line, column, normalizedSymbol, normalizedPrefix, excludeTests, depth, maxNodes, direction, psiModCount)
        getCachedHierarchy(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("hierarchyCacheHit" to true, "elapsedMs" to 0L)
        }

        val (outcome, coalesced) = hierarchyFlight.execute(cacheKey) {
            getCachedHierarchy(cacheKey)?.let { return@execute it }
            if (!slots.tryAcquire()) {
                busyRejections.incrementAndGet()
                return@execute mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_BUSY", "retryAfterMs" to 2000)
            }

            executions.incrementAndGet()
            val started = System.nanoTime()
            var timedOut = false
            val indicator = DaemonProgressIndicator()
            val timeoutHandle = timeoutScheduler.schedule(
                {
                    timedOut = true
                    indicator.cancel("Call hierarchy readonly timeout after ${timeoutMs}ms")
                },
                timeoutMs.toLong(),
                TimeUnit.MILLISECONDS,
            )
            try {
                var output: Map<String, Any?> = mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
                try {
                    if (!indicator.isRunning) indicator.start()
                    ProgressManager.getInstance().executeProcessUnderProgress(
                        {
                            ApplicationManager.getApplication().runReadAction {
                                output = runCallHierarchyQuery(project, root, path, line, column, symbolName, depth, maxNodes, timeoutMs, direction, normalizedPrefix, excludeTests)
                            }
                        },
                        indicator,
                    )
                } catch (pce: ProcessCanceledException) {
                    if (!timedOut) throw pce
                    output = mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
                } catch (e: IllegalArgumentException) {
                    output = mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_ARGUMENT"))
                } catch (e: IllegalStateException) {
                    output = mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_STATE"))
                } finally {
                    timeoutHandle.cancel(false)
                    if (indicator.isRunning) indicator.stop()
                }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                val finalPayload = output + mapOf("hierarchyCacheHit" to false, "elapsedMs" to elapsedMs)
                if (finalPayload["ok"] == true) {
                    putCachedHierarchy(cacheKey, finalPayload)
                }
                finalPayload
            } finally {
                slots.release()
            }
        }
        return if (coalesced && outcome["ok"] == true) {
            outcome + mapOf("hierarchyCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            outcome
        }
    }

    private fun runCallHierarchyQuery(
        project: Project,
        root: Path,
        path: Path,
        line: Int?,
        column: Int?,
        symbolName: String?,
        maxDepth: Int,
        maxNodes: Int,
        timeoutMs: Int,
        direction: String,
        pathPrefix: String = "",
        excludeTests: Boolean = false,
    ): Map<String, Any?> {
        check(!project.isDisposed) { "PROJECT_CLOSED" }
        if (DumbService.isDumb(project)) {
            return mapOf("ok" to false, "complete" to false, "reason" to "INDEXING", "retryAfterMs" to 2000)
        }
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path) ?: error("FILE_NOT_VISIBLE")
        val index = ProjectFileIndex.getInstance(project)
        check(index.isInContent(vf) && !index.isExcluded(vf)) { "UNSUPPORTED_OR_EXCLUDED" }
        val docManager = FileDocumentManager.getInstance()
        val document = docManager.getDocument(vf) ?: error("DOCUMENT_UNAVAILABLE")
        val psi = PsiManager.getInstance(project).findFile(vf) ?: error("PSI_UNAVAILABLE")
        check(SemanticAnalysisFilter.supported(psi)) { "UNSUPPORTED_LANGUAGE_ANALYSIS" }

        val (resolvedTarget, targetErr) = resolveTargetByLocator(psi, document, line, column, symbolName)
        if (targetErr != null) return targetErr
        val target = resolvedTarget!!

        val metaCache = HashMap<VirtualFile, CachedFileMeta>(32)
        val rootLoc = location(target, root, docManager, index, metaCache)
            ?: return mapOf("ok" to false, "complete" to false, "reason" to "UNSUPPORTED_SYMBOL_TARGET", "targetKind" to target.javaClass.simpleName)

        val rootFile = LocalFileSystem.getInstance().findFileByNioFile(root) ?: error("PROJECT_ROOT_UNAVAILABLE")
        val (scope, scopeMode) = resolveDirectoryScope(project, root, rootFile, pathPrefix)
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L

        fun dedupNodeKey(el: PsiElement, loc: Map<String, Any?>): String =
            "${loc["filePath"]}:${loc["line"]}:${loc["column"]}:${(el as? PsiNamedElement)?.name ?: el.javaClass.simpleName}"
        val keyToNodeId = HashMap<String, String>()
        var nextNodeSeq = 0
        fun getOrAssignNodeId(dedupKey: String): String =
            keyToNodeId.getOrPut(dedupKey) { "n${nextNodeSeq++}" }

        val rootId = getOrAssignNodeId(dedupNodeKey(target, rootLoc))
        val nodeMap = linkedMapOf<String, MutableMap<String, Any?>>()
        nodeMap[rootId] = linkedMapOf(
            "id" to rootId,
            "name" to (target as? PsiNamedElement)?.name,
            "kind" to target.javaClass.simpleName,
            "depth" to 0,
            "filePath" to rootLoc["filePath"],
            "line" to rootLoc["line"],
            "column" to rootLoc["column"],
            "testSource" to rootLoc["testSource"],
            "hasCallers" to false,
            "hasCallees" to false,
        )

        val edges = mutableListOf<Map<String, Any?>>()
        val edgeKeys = HashSet<String>()
        val inNodeIds = HashSet<String>()
        val outNodeIds = HashSet<String>()
        var truncated = false
        var reason: String? = null

        val traverseIncoming = direction == "incoming" || direction == "both"
        val traverseOutgoing = direction == "outgoing" || direction == "both"

        if (traverseIncoming && scope != null) {
            val inVisited = HashSet<String>().apply { add(rootId) }
            val inQueue = ArrayDeque<Triple<PsiElement, String, Int>>()
            inQueue.add(Triple(target, rootId, 0))
            while (inQueue.isNotEmpty() && !truncated) {
                if (System.nanoTime() >= deadlineNs) {
                    truncated = true
                    reason = "BUDGET_TIMEOUT"
                    break
                }
                ProgressManager.checkCanceled()
                val (curr, currId, currDepth) = inQueue.removeFirst()
                if (currDepth >= maxDepth) continue

                ReferencesSearch.search(curr, scope).forEach(Processor { reference ->
                    ProgressManager.checkCanceled()
                    if (System.nanoTime() >= deadlineNs) {
                        truncated = true
                        reason = "BUDGET_TIMEOUT"
                        return@Processor false
                    }
                    val refLoc = location(reference.element, root, docManager, index, metaCache) ?: return@Processor true
                    if (!acceptsScopedLocation(refLoc, pathPrefix, excludeTests)) return@Processor true
                    val caller = findEnclosingCallable(reference.element, curr) ?: return@Processor true
                    val callerLoc = location(caller, root, docManager, index, metaCache) ?: return@Processor true
                    if (!acceptsScopedLocation(callerLoc, pathPrefix, excludeTests)) return@Processor true

                    val callerId = getOrAssignNodeId(dedupNodeKey(caller, callerLoc))
                    nodeMap[currId]?.set("hasCallers", true)

                    val edgeKey = "in:$callerId->$currId:${refLoc["line"]}:${refLoc["column"]}"
                    if (edgeKeys.add(edgeKey)) {
                        edges.add(
                            linkedMapOf(
                                "from" to callerId,
                                "to" to currId,
                                "edgeDirection" to "incoming",
                                "line" to refLoc["line"],
                                "column" to refLoc["column"],
                                "lineText" to refLoc["lineText"],
                            ),
                        )
                    }

                    if (!nodeMap.containsKey(callerId)) {
                        if (nodeMap.size >= maxNodes) {
                            truncated = true
                            reason = "NODE_LIMIT"
                            return@Processor false
                        }
                        nodeMap[callerId] = linkedMapOf(
                            "id" to callerId,
                            "name" to (caller as? PsiNamedElement)?.name,
                            "kind" to caller.javaClass.simpleName,
                            "depth" to currDepth + 1,
                            "filePath" to callerLoc["filePath"],
                            "line" to callerLoc["line"],
                            "column" to callerLoc["column"],
                            "testSource" to callerLoc["testSource"],
                            "hasCallers" to false,
                            "hasCallees" to true,
                        )
                    } else {
                        nodeMap[callerId]?.set("hasCallees", true)
                    }
                    inNodeIds.add(callerId)
                    if (currDepth + 1 < maxDepth && inVisited.add(callerId)) {
                        inQueue.add(Triple(caller, callerId, currDepth + 1))
                    }
                    true
                })
            }
        }

        if (traverseOutgoing && !truncated && scope != null) {
            val outVisited = HashSet<String>().apply { add(rootId) }
            val outQueue = ArrayDeque<Triple<PsiElement, String, Int>>()
            outQueue.add(Triple(target, rootId, 0))
            while (outQueue.isNotEmpty() && !truncated) {
                if (System.nanoTime() >= deadlineNs) {
                    truncated = true
                    reason = "BUDGET_TIMEOUT"
                    break
                }
                ProgressManager.checkCanceled()
                val (curr, currId, currDepth) = outQueue.removeFirst()
                if (currDepth >= maxDepth) continue

                val currNameId = (curr as? PsiNameIdentifierOwner)?.nameIdentifier
                PsiTreeUtil.processElements(curr) { el ->
                    ProgressManager.checkCanceled()
                    if (System.nanoTime() >= deadlineNs) {
                        truncated = true
                        reason = "BUDGET_TIMEOUT"
                        return@processElements false
                    }
                    if (el == curr || el == currNameId || el is PsiWhiteSpace || el is PsiComment) return@processElements true
                    for (ref in el.references) {
                        val resolved = runCatching { ref.resolve()?.navigationElement }.getOrNull() ?: continue
                        if (resolved == curr || !isNamedCallable(resolved)) continue

                        val calleeLoc = location(resolved, root, docManager, index, metaCache) ?: continue
                        if (!acceptsScopedLocation(calleeLoc, pathPrefix, excludeTests)) continue
                        val siteLoc = location(el, root, docManager, index, metaCache) ?: continue
                        if (siteLoc["external"] == true) continue

                        val calleeId = getOrAssignNodeId(dedupNodeKey(resolved, calleeLoc))
                        nodeMap[currId]?.set("hasCallees", true)

                        val edgeKey = "out:$currId->$calleeId:${siteLoc["line"]}:${siteLoc["column"]}"
                        if (edgeKeys.add(edgeKey)) {
                            edges.add(
                                linkedMapOf(
                                    "from" to currId,
                                    "to" to calleeId,
                                    "edgeDirection" to "outgoing",
                                    "line" to siteLoc["line"],
                                    "column" to siteLoc["column"],
                                    "lineText" to siteLoc["lineText"],
                                ),
                            )
                        }

                        if (!nodeMap.containsKey(calleeId)) {
                            if (nodeMap.size >= maxNodes) {
                                truncated = true
                                reason = "NODE_LIMIT"
                                return@processElements false
                            }
                            val calleeNamed = resolved as? PsiNamedElement
                            nodeMap[calleeId] = linkedMapOf(
                                "id" to calleeId,
                                "name" to calleeNamed?.name,
                                "kind" to resolved.javaClass.simpleName,
                                "depth" to currDepth + 1,
                                "filePath" to calleeLoc["filePath"],
                                "line" to calleeLoc["line"],
                                "column" to calleeLoc["column"],
                                "testSource" to calleeLoc["testSource"],
                                "hasCallers" to true,
                                "hasCallees" to false,
                            )
                        } else {
                            nodeMap[calleeId]?.set("hasCallers", true)
                        }
                        outNodeIds.add(calleeId)
                        if (currDepth + 1 < maxDepth && outVisited.add(calleeId)) {
                            outQueue.add(Triple(resolved, calleeId, currDepth + 1))
                        }
                    }
                    !truncated
                }
            }
        }

        val entryPoints = mutableListOf<Map<String, Any?>>()
        val leafCallees = mutableListOf<Map<String, Any?>>()
        for (node in nodeMap.values) {
            val id = node["id"] as? String ?: continue
            val d = (node["depth"] as? Int) ?: 0
            if (traverseOutgoing) {
                val isLeaf = d >= 1 && id in outNodeIds && node["hasCallees"] != true
                node["isLeafCallee"] = isLeaf
                if (isLeaf) {
                    leafCallees.add(
                        mapOf(
                            "id" to id,
                            "name" to node["name"],
                            "filePath" to node["filePath"],
                            "line" to node["line"],
                            "column" to node["column"],
                            "testSource" to node["testSource"],
                        ),
                    )
                }
            }
            if (traverseIncoming) {
                val hasCallers = node["hasCallers"] == true
                val isEntry = d >= 1 && id in inNodeIds && !hasCallers
                node["isEntryPoint"] = isEntry
                if (isEntry) {
                    entryPoints.add(
                        mapOf(
                            "id" to id,
                            "name" to node["name"],
                            "filePath" to node["filePath"],
                            "line" to node["line"],
                            "column" to node["column"],
                            "testSource" to node["testSource"],
                        ),
                    )
                }
            }
        }
        val relatedTests = nodeMap.values
            .filter { it["testSource"] == true }
            .mapNotNull { it["filePath"] }
            .distinct()

        val payload = linkedMapOf<String, Any?>(
            "ok" to true,
            "complete" to !truncated,
            "truncated" to truncated,
            "reason" to reason,
            "direction" to direction,
            "depth" to maxDepth,
            "scope" to "READONLY_OPEN_PROJECT",
            "scopeMode" to scopeMode,
            "root" to mapOf(
                "name" to (target as? PsiNamedElement)?.name,
                "kind" to target.javaClass.simpleName,
                "language" to target.language.id,
                "declaration" to rootLoc,
            ),
            "nodeCount" to nodeMap.size,
            "edgeCount" to edges.size,
            "nodes" to nodeMap.values.toList(),
            "edges" to edges,
            "entryPoints" to entryPoints,
            "leafCallees" to leafCallees,
            "relatedTests" to relatedTests,
        )
        if (pathPrefix.isNotEmpty()) payload["pathPrefix"] = pathPrefix
        if (excludeTests) payload["excludeTests"] = true
        return payload
    }

    /** Lease-free bounded multi-hop supertypes/subtypes BFS against an already-open IDEA project. */
    fun typeHierarchyReadOnly(
        projectPath: String,
        filePath: String,
        line: Int? = null,
        column: Int? = null,
        direction: String = "both",
        depth: Int = 2,
        maxNodes: Int = 40,
        timeoutMs: Int = 5000,
        symbolName: String? = null,
        pathPrefix: String? = null,
        excludeTests: Boolean = false,
    ): Map<String, Any?> {
        val normalizedFile = filePath.replace('\\', '/')
        try {
            LeaseFiles.validateTypeHierarchyInput(normalizedFile, line, column, direction, depth, maxNodes, timeoutMs, symbolName, pathPrefix)
        } catch (e: IllegalArgumentException) {
            return mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_ARGUMENT"))
        }
        if (ApplicationManager.getApplication().isDispatchThread) {
            return mapOf("ok" to false, "complete" to false, "reason" to "BACKGROUND_THREAD_REQUIRED")
        }

        val canonicalProject = canonicalPathOrNull(projectPath)
            ?: return mapOf("ok" to false, "complete" to false, "reason" to "INVALID_PROJECT_PATH")

        val project = ProjectManager.getInstance().openProjects
            .firstOrNull { !it.isDisposed && canonicalPathOrNull(it.basePath) == canonicalProject }
            ?: return mapOf(
                "ok" to false,
                "complete" to false,
                "reason" to "PROJECT_NOT_OPEN",
                "projectPath" to canonicalProject,
            )

        if (!project.isInitialized || DumbService.isDumb(project)) {
            return mapOf("ok" to false, "complete" to false, "reason" to "INDEXING", "retryAfterMs" to 2000)
        }

        val root = Path.of(canonicalProject)
        val path = try {
            resolveWorktreeSourceFile(root, normalizedFile)
        } catch (e: IllegalArgumentException) {
            return mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_FILE"))
        }

        val psiModCount = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        })
        if (psiModCount < 0L) {
            return mapOf("ok" to false, "complete" to false, "reason" to "PROJECT_CLOSED")
        }

        val normalizedSymbol = symbolName?.trim().orEmpty()
        val normalizedPrefix = LeaseFiles.validatePathPrefix(pathPrefix)
        val cacheKey = TypeHierarchyCacheKey(canonicalProject, normalizedFile, line, column, normalizedSymbol, normalizedPrefix, excludeTests, direction, depth, maxNodes, psiModCount)
        getCachedTypeHierarchy(cacheKey)?.let { cached ->
            cacheHits.incrementAndGet()
            return cached + mapOf("typeHierarchyCacheHit" to true, "elapsedMs" to 0L)
        }

        val (outcome, coalesced) = typeHierarchyFlight.execute(cacheKey) {
            getCachedTypeHierarchy(cacheKey)?.let { return@execute it }
            if (!slots.tryAcquire()) {
                busyRejections.incrementAndGet()
                return@execute mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_BUSY", "retryAfterMs" to 2000)
            }

            executions.incrementAndGet()
            val started = System.nanoTime()
            var timedOut = false
            val indicator = DaemonProgressIndicator()
            val timeoutHandle = timeoutScheduler.schedule(
                {
                    timedOut = true
                    indicator.cancel("Type hierarchy readonly timeout after ${timeoutMs}ms")
                },
                timeoutMs.toLong(),
                TimeUnit.MILLISECONDS,
            )
            try {
                var output: Map<String, Any?> = mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
                try {
                    if (!indicator.isRunning) indicator.start()
                    ProgressManager.getInstance().executeProcessUnderProgress(
                        {
                            ApplicationManager.getApplication().runReadAction {
                                output = runTypeHierarchyQuery(project, root, path, line, column, symbolName, direction, depth, maxNodes, timeoutMs, normalizedPrefix, excludeTests)
                            }
                        },
                        indicator,
                    )
                } catch (pce: ProcessCanceledException) {
                    if (!timedOut) throw pce
                    output = mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
                } catch (e: IllegalArgumentException) {
                    output = mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_ARGUMENT"))
                } catch (e: IllegalStateException) {
                    output = mapOf("ok" to false, "complete" to false, "reason" to (e.message ?: "INVALID_STATE"))
                } finally {
                    timeoutHandle.cancel(false)
                    if (indicator.isRunning) indicator.stop()
                }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                val finalPayload = output + mapOf("typeHierarchyCacheHit" to false, "elapsedMs" to elapsedMs)
                if (finalPayload["ok"] == true) {
                    putCachedTypeHierarchy(cacheKey, finalPayload)
                }
                finalPayload
            } finally {
                slots.release()
            }
        }
        return if (coalesced && outcome["ok"] == true) {
            outcome + mapOf("typeHierarchyCacheHit" to true, "coalesced" to true, "elapsedMs" to 0L)
        } else {
            outcome
        }
    }

    private fun runTypeHierarchyQuery(
        project: Project,
        root: Path,
        path: Path,
        line: Int?,
        column: Int?,
        symbolName: String?,
        direction: String,
        maxDepth: Int,
        maxNodes: Int,
        timeoutMs: Int,
        pathPrefix: String = "",
        excludeTests: Boolean = false,
    ): Map<String, Any?> {
        check(!project.isDisposed) { "PROJECT_CLOSED" }
        if (DumbService.isDumb(project)) {
            return mapOf("ok" to false, "complete" to false, "reason" to "INDEXING", "retryAfterMs" to 2000)
        }
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path) ?: error("FILE_NOT_VISIBLE")
        val index = ProjectFileIndex.getInstance(project)
        check(index.isInContent(vf) && !index.isExcluded(vf)) { "UNSUPPORTED_OR_EXCLUDED" }
        val docManager = FileDocumentManager.getInstance()
        val document = docManager.getDocument(vf) ?: error("DOCUMENT_UNAVAILABLE")
        val psi = PsiManager.getInstance(project).findFile(vf) ?: error("PSI_UNAVAILABLE")
        check(SemanticAnalysisFilter.supported(psi)) { "UNSUPPORTED_LANGUAGE_ANALYSIS" }

        val target = if (line != null && column != null) {
            require(line <= document.lineCount) { "INVALID_POSITION" }
            val start = document.getLineStartOffset(line - 1)
            val end = document.getLineEndOffset(line - 1)
            require(column.toLong() <= end.toLong() - start + 1) { "INVALID_POSITION" }
            val offset = start + column - 1
            resolveEnclosingOrTargetType(psi.findElementAt(offset))
                ?: (if (offset > start) resolveEnclosingOrTargetType(psi.findElementAt(offset - 1)) else null)
                ?: error("TYPE_SYMBOL_UNRESOLVED")
        } else {
            val trimmedName = symbolName?.trim().orEmpty()
            when (val lookup = SymbolBody.resolveDeclarationByName(psi, document, trimmedName)) {
                is SymbolBody.SymbolLookupResult.NotFound -> {
                    return mapOf("ok" to false, "complete" to false, "reason" to "SYMBOL_NOT_FOUND", "symbolName" to trimmedName)
                }
                is SymbolBody.SymbolLookupResult.Ambiguous -> {
                    return mapOf("ok" to false, "complete" to false, "reason" to "AMBIGUOUS_SYMBOL_NAME", "symbolName" to trimmedName, "candidates" to lookup.candidates)
                }
                is SymbolBody.SymbolLookupResult.Found -> {
                    unwrapTypeContainer(lookup.element) ?: error("TYPE_SYMBOL_UNRESOLVED")
                }
            }
        }

        val metaCache = HashMap<VirtualFile, CachedFileMeta>(32)
        val rootLoc = location(target, root, docManager, index, metaCache)
            ?: return mapOf("ok" to false, "complete" to false, "reason" to "UNSUPPORTED_SYMBOL_TARGET", "targetKind" to target.javaClass.simpleName)

        val rootFile = LocalFileSystem.getInstance().findFileByNioFile(root) ?: error("PROJECT_ROOT_UNAVAILABLE")
        val (scope, scopeMode) = resolveDirectoryScope(project, root, rootFile, pathPrefix)
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L

        fun dedupTypeKey(el: PsiElement, loc: Map<String, Any?>): String =
            "${loc["filePath"]}:${loc["line"]}:${loc["column"]}:${(el as? PsiNamedElement)?.name ?: el.javaClass.simpleName}"
        val keyToNodeId = HashMap<String, String>()
        var nextNodeSeq = 0
        fun getOrAssignNodeId(key: String): String = keyToNodeId.getOrPut(key) { "n${nextNodeSeq++}" }

        val rootId = getOrAssignNodeId(dedupTypeKey(target, rootLoc))
        val nodeMap = linkedMapOf<String, MutableMap<String, Any?>>()
        nodeMap[rootId] = linkedMapOf(
            "id" to rootId,
            "name" to (target as? PsiNamedElement)?.name,
            "kind" to target.javaClass.simpleName,
            "relation" to "root",
            "depth" to 0,
            "filePath" to rootLoc["filePath"],
            "line" to rootLoc["line"],
            "column" to rootLoc["column"],
            "external" to rootLoc["external"],
            "testSource" to rootLoc["testSource"],
        )

        val edges = mutableListOf<Map<String, Any?>>()
        val edgeKeys = HashSet<String>()
        var truncated = false
        var reason: String? = null

        if ((direction == "supertypes" || direction == "both") && scope != null) {
            val superVisited = HashSet<String>().apply { add(rootId) }
            val superQueue = ArrayDeque<Triple<PsiElement, String, Int>>()
            superQueue.add(Triple(target, rootId, 0))
            while (superQueue.isNotEmpty() && !truncated) {
                if (System.nanoTime() >= deadlineNs) {
                    truncated = true
                    reason = "BUDGET_TIMEOUT"
                    break
                }
                ProgressManager.checkCanceled()
                val (curr, currId, currDepth) = superQueue.removeFirst()
                if (currDepth >= maxDepth) continue

                for ((siteEl, superType) in collectDirectSupertypes(curr)) {
                    ProgressManager.checkCanceled()
                    if (System.nanoTime() >= deadlineNs) {
                        truncated = true
                        reason = "BUDGET_TIMEOUT"
                        break
                    }
                    val superLoc = location(superType, root, docManager, index, metaCache) ?: continue
                    if (excludeTests && superLoc["testSource"] == true) continue
                    if (pathPrefix.isNotEmpty() && superLoc["external"] != true && !matchesPathPrefix(superLoc, pathPrefix)) continue
                    val siteLoc = location(siteEl, root, docManager, index, metaCache) ?: superLoc
                    val superId = getOrAssignNodeId(dedupTypeKey(superType, superLoc))

                    val edgeKey = "$currId->super:$superId"
                    if (edgeKeys.add(edgeKey)) {
                        edges.add(
                            linkedMapOf(
                                "from" to currId,
                                "to" to superId,
                                "relation" to "supertype",
                                "line" to siteLoc["line"],
                                "column" to siteLoc["column"],
                                "lineText" to siteLoc["lineText"],
                            ),
                        )
                    }

                    if (!nodeMap.containsKey(superId)) {
                        if (nodeMap.size >= maxNodes) {
                            truncated = true
                            reason = "NODE_LIMIT"
                            break
                        }
                        nodeMap[superId] = linkedMapOf(
                            "id" to superId,
                            "name" to (superType as? PsiNamedElement)?.name,
                            "kind" to superType.javaClass.simpleName,
                            "relation" to "supertype",
                            "depth" to currDepth + 1,
                            "filePath" to superLoc["filePath"],
                            "line" to superLoc["line"],
                            "column" to superLoc["column"],
                            "external" to superLoc["external"],
                            "testSource" to superLoc["testSource"],
                        )
                    }
                    if (superLoc["external"] != true && currDepth + 1 < maxDepth && superVisited.add(superId)) {
                        superQueue.add(Triple(superType, superId, currDepth + 1))
                    }
                }
            }
        }

        if ((direction == "subtypes" || direction == "both") && !truncated && scope != null) {
            val subVisited = HashSet<String>().apply { add(rootId) }
            val subQueue = ArrayDeque<Triple<PsiElement, String, Int>>()
            subQueue.add(Triple(target, rootId, 0))
            while (subQueue.isNotEmpty() && !truncated) {
                if (System.nanoTime() >= deadlineNs) {
                    truncated = true
                    reason = "BUDGET_TIMEOUT"
                    break
                }
                ProgressManager.checkCanceled()
                val (curr, currId, currDepth) = subQueue.removeFirst()
                if (currDepth >= maxDepth) continue

                DefinitionsScopedSearch.search(curr, scope).forEach(Processor { def ->
                    ProgressManager.checkCanceled()
                    if (System.nanoTime() >= deadlineNs) {
                        truncated = true
                        reason = "BUDGET_TIMEOUT"
                        return@Processor false
                    }
                    val subType = unwrapTypeContainer(def) ?: return@Processor true
                    if (subType == curr) return@Processor true
                    val subLoc = location(subType, root, docManager, index, metaCache) ?: return@Processor true
                    if (!acceptsScopedLocation(subLoc, pathPrefix, excludeTests)) return@Processor true
                    val subId = getOrAssignNodeId(dedupTypeKey(subType, subLoc))

                    val edgeKey = "$currId->sub:$subId"
                    if (edgeKeys.add(edgeKey)) {
                        edges.add(
                            linkedMapOf(
                                "from" to currId,
                                "to" to subId,
                                "relation" to "subtype",
                                "line" to subLoc["line"],
                                "column" to subLoc["column"],
                                "lineText" to subLoc["lineText"],
                            ),
                        )
                    }

                    if (!nodeMap.containsKey(subId)) {
                        if (nodeMap.size >= maxNodes) {
                            truncated = true
                            reason = "NODE_LIMIT"
                            return@Processor false
                        }
                        nodeMap[subId] = linkedMapOf(
                            "id" to subId,
                            "name" to (subType as? PsiNamedElement)?.name,
                            "kind" to subType.javaClass.simpleName,
                            "relation" to "subtype",
                            "depth" to currDepth + 1,
                            "filePath" to subLoc["filePath"],
                            "line" to subLoc["line"],
                            "column" to subLoc["column"],
                            "external" to false,
                            "testSource" to subLoc["testSource"],
                        )
                    }
                    if (currDepth + 1 < maxDepth && subVisited.add(subId)) {
                        subQueue.add(Triple(subType, subId, currDepth + 1))
                    }
                    true
                })
            }
        }

        val supertypes = nodeMap.values.filter { it["relation"] == "supertype" }.map {
            mapOf(
                "id" to it["id"],
                "name" to it["name"],
                "kind" to it["kind"],
                "depth" to it["depth"],
                "filePath" to it["filePath"],
                "line" to it["line"],
                "column" to it["column"],
                "external" to it["external"],
                "testSource" to it["testSource"],
            )
        }
        val subtypes = nodeMap.values.filter { it["relation"] == "subtype" }.map {
            mapOf(
                "id" to it["id"],
                "name" to it["name"],
                "kind" to it["kind"],
                "depth" to it["depth"],
                "filePath" to it["filePath"],
                "line" to it["line"],
                "column" to it["column"],
                "external" to it["external"],
                "testSource" to it["testSource"],
            )
        }
        val relatedTests = nodeMap.values
            .filter { it["testSource"] == true }
            .mapNotNull { it["filePath"] }
            .distinct()

        val payload = linkedMapOf<String, Any?>(
            "ok" to true,
            "complete" to !truncated,
            "truncated" to truncated,
            "reason" to reason,
            "direction" to direction,
            "depth" to maxDepth,
            "scope" to "READONLY_OPEN_PROJECT",
            "scopeMode" to scopeMode,
            "root" to mapOf(
                "name" to (target as? PsiNamedElement)?.name,
                "kind" to target.javaClass.simpleName,
                "language" to target.language.id,
                "declaration" to rootLoc,
            ),
            "nodeCount" to nodeMap.size,
            "edgeCount" to edges.size,
            "nodes" to nodeMap.values.toList(),
            "edges" to edges,
            "supertypes" to supertypes,
            "subtypes" to subtypes,
            "relatedTests" to relatedTests,
        )
        if (pathPrefix.isNotEmpty()) payload["pathPrefix"] = pathPrefix
        if (excludeTests) payload["excludeTests"] = true
        return payload
    }

    private fun matchesPathPrefix(loc: Map<String, Any?>, pathPrefix: String): Boolean {
        if (pathPrefix.isEmpty()) return true
        val fp = (loc["filePath"] as? String)?.replace('\\', '/') ?: ""
        return fp == pathPrefix || fp.startsWith("$pathPrefix/")
    }

    private fun acceptsScopedLocation(
        loc: Map<String, Any?>,
        pathPrefix: String,
        excludeTests: Boolean,
    ): Boolean {
        if (loc["external"] == true) return false
        if (excludeTests && loc["testSource"] == true) return false
        return matchesPathPrefix(loc, pathPrefix)
    }

    private fun resolveDirectoryScope(
        project: Project,
        root: Path,
        rootFile: VirtualFile,
        pathPrefix: String,
    ): Pair<GlobalSearchScope?, String> {
        val baseScope = GlobalSearchScope.projectScope(project).intersectWith(GlobalSearchScopesCore.directoryScope(project, rootFile, true))
        if (pathPrefix.isEmpty()) return baseScope to "PROJECT"
        val prefixPath = root.resolve(pathPrefix).normalize()
        val prefixVf = if (Files.isDirectory(prefixPath)) LocalFileSystem.getInstance().findFileByNioFile(prefixPath) else null
        return if (prefixVf != null) {
            baseScope.intersectWith(GlobalSearchScopesCore.directoryScope(project, prefixVf, true)) to "DIRECTORY_SCOPED"
        } else {
            null to "PREFIX_EMPTY"
        }
    }

    private fun isNamedTypeContainer(el: PsiElement): Boolean {
        if (el !is PsiNamedElement) return false
        val name = el.name ?: return false
        if (name.isBlank() || name.startsWith("<")) return false
        val cls = el.javaClass.simpleName
        return TYPE_CONTAINER_KIND_HINTS.any { cls.contains(it) } &&
            IGNORED_CALLABLE_KIND_HINTS.none { cls.contains(it) }
    }

    private fun unwrapTypeContainer(candidate: PsiElement): PsiElement? {
        val nav = candidate.navigationElement
        if (isNamedTypeContainer(nav)) return nav
        val cls = nav.javaClass.simpleName
        if (cls.contains("Constructor")) {
            var p: PsiElement? = nav.parent
            while (p != null && p !is PsiFile) {
                val pNav = p.navigationElement
                if (isNamedTypeContainer(pNav)) return pNav
                p = p.parent
            }
        }
        return null
    }

    private fun resolveEnclosingOrTargetType(at: PsiElement?): PsiElement? {
        val direct = symbol(at)
        if (direct != null) {
            unwrapTypeContainer(direct)?.let { return it }
        }
        var node = at
        while (node != null && node !is PsiFile) {
            val nav = node.navigationElement
            if (isNamedTypeContainer(nav)) return nav
            node = node.parent
        }
        return null
    }

    private fun collectDirectSupertypes(typeEl: PsiElement): List<Pair<PsiElement, PsiElement>> {
        val out = mutableListOf<Pair<PsiElement, PsiElement>>()
        val seen = HashSet<PsiElement>()
        val clauses = mutableListOf<PsiElement>()
        for (child in typeEl.children) {
            val cls = child.javaClass.simpleName
            if (SUPERTYPE_CLAUSE_HINTS.any { cls.contains(it) }) {
                clauses.add(child)
            } else {
                for (grand in child.children) {
                    if (SUPERTYPE_CLAUSE_HINTS.any { grand.javaClass.simpleName.contains(it) }) {
                        clauses.add(grand)
                    }
                }
            }
        }
        for (clause in clauses) {
            PsiTreeUtil.processElements(clause) { el ->
                for (ref in el.references) {
                    val resolved = runCatching { ref.resolve() }.getOrNull() ?: continue
                    val targetType = unwrapTypeContainer(resolved) ?: continue
                    if (targetType != typeEl && seen.add(targetType)) {
                        out.add(el to targetType)
                    }
                }
                true
            }
        }
        return out
    }

    private fun isNamedCallable(el: PsiElement): Boolean {
        if (el !is PsiNamedElement) return false
        val name = el.name ?: return false
        if (name.isBlank() || name.startsWith("<")) return false
        val cls = el.javaClass.simpleName
        return CALLABLE_KIND_HINTS.any { cls.contains(it) } &&
            IGNORED_CALLABLE_KIND_HINTS.none { cls.contains(it) }
    }

    private fun findEnclosingCallable(refEl: PsiElement, callee: PsiElement): PsiElement? {
        var node: PsiElement? = refEl.parent
        var fallbackContainer: PsiElement? = null
        while (node != null && node !is PsiFile) {
            val nav = node.navigationElement
            if (nav != callee && node != callee) {
                if (isNamedCallable(nav)) {
                    return nav
                }
                if (fallbackContainer == null && nav is PsiNamedElement) {
                    val name = nav.name
                    val cls = nav.javaClass.simpleName
                    if (!name.isNullOrBlank() && !name.startsWith("<") && CONTAINER_KIND_HINTS.any { cls.contains(it) }) {
                        fallbackContainer = nav
                    }
                }
            }
            node = node.parent
        }
        return fallbackContainer
    }

    private fun resolveWorktreeSourceFile(root: Path, file: String): Path {
        val canonicalRoot = root.toRealPath()
        val relative = Path.of(file)
        require(file.isNotBlank() && !relative.isAbsolute && relative.normalize().toString() == file) { "FILE_OUTSIDE_WORKTREE" }
        require(relative.none { it.toString() in setOf("..", ".") }) { "FILE_OUTSIDE_WORKTREE" }
        require(relative.none { it.toString() in setOf(".git", ".idea") }) { "METADATA_NOT_ALLOWED" }
        val path = canonicalRoot.resolve(relative)
        var part = canonicalRoot
        for (segment in relative) {
            part = part.resolve(segment)
            require(!Files.isSymbolicLink(part)) { "SYMLINK_NOT_ALLOWED" }
        }
        require(path.toRealPath().startsWith(canonicalRoot) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "INVALID_FILE" }
        return path
    }

    private suspend fun query(project: Project, id: String, file: String, line: Int, column: Int,
                              limit: Int, timeoutMs: Int, impact: Boolean): Map<String, Any?> {
        require(limit in 1..100 && timeoutMs in 100..10_000) { "INVALID_QUERY_BUDGET" }
        require(line > 0 && column > 0) { "INVALID_POSITION" }
        val engine = AgentIdeaToolset.engine
        val lease = engine.withActiveLease(id) { it.copy() }
        check(lease.accessMode == "semantic") { "SEMANTIC_LEASE_REQUIRED" }
        val root = Path.of(lease.projectPath)
        check(canonicalPathOrNull(project.basePath) == lease.projectPath) { "PROJECT_PATH_MISMATCH" }
        val path = resolveWorktreeSourceFile(root, file)

        val psiModCount = readAction {
            if (project.isDisposed) -1L else PsiModificationTracker.getInstance(project).modificationCount
        }
        if (psiModCount >= 0L) {
            val cacheKey = QueryCacheKey(lease.projectPath, file.replace('\\', '/'), line, column, "", "", false, limit, impact, "EXACT_WORKTREE", psiModCount)
            getCachedResult(cacheKey)?.let { cached ->
                cacheHits.incrementAndGet()
                return cached + mapOf("semanticCacheHit" to true, "elapsedMs" to 0L)
            }
        }

        if (!slots.tryAcquire()) {
            busyRejections.incrementAndGet()
            return mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_BUSY", "retryAfterMs" to 2000)
        }
        executions.incrementAndGet()
        val key = "semantic-query:" + UUID.randomUUID()
        ProjectSafety.barrier.enter(key)
        try {
            val started = System.nanoTime()
            val output = withTimeoutOrNull(timeoutMs.toLong()) {
                readAction {
                    runReadQuery(
                        project = project,
                        root = root,
                        path = path,
                        line = line,
                        column = column,
                        symbolName = null,
                        limit = limit,
                        timeoutMs = timeoutMs,
                        impact = impact,
                        scopeLabel = "EXACT_WORKTREE",
                        requireCommittedDoc = true,
                    )
                }
            } ?: mapOf("ok" to false, "complete" to false, "reason" to "SEMANTIC_QUERY_TIMEOUT")
            engine.withActiveLease(id) { check(it.projectPath == lease.projectPath && it.accessMode == "semantic") }
            val result = output + mapOf("semanticCacheHit" to false, "elapsedMs" to (System.nanoTime() - started) / 1_000_000)
            if (psiModCount >= 0L && result["ok"] == true) {
                val cacheKey = QueryCacheKey(lease.projectPath, file.replace('\\', '/'), line, column, "", "", false, limit, impact, "EXACT_WORKTREE", psiModCount)
                putCachedResult(cacheKey, result)
            }
            return result
        } finally {
            ProjectSafety.barrier.leave(key)
            slots.release()
        }
    }

    private fun resolveTargetByLocator(
        psi: PsiFile,
        document: Document,
        line: Int?,
        column: Int?,
        symbolName: String?,
    ): Pair<PsiElement?, Map<String, Any?>?> {
        if (line != null && column != null) {
            require(line <= document.lineCount) { "INVALID_POSITION" }
            val start = document.getLineStartOffset(line - 1)
            val end = document.getLineEndOffset(line - 1)
            require(column.toLong() <= end.toLong() - start + 1) { "INVALID_POSITION" }
            val offset = start + column - 1
            val target = symbol(psi.findElementAt(offset))
                ?: (if (offset > start) symbol(psi.findElementAt(offset - 1)) else null)
                ?: error("SYMBOL_UNRESOLVED")
            return target to null
        }
        val trimmedName = symbolName?.trim().orEmpty()
        return when (val lookup = SymbolBody.resolveDeclarationByName(psi, document, trimmedName)) {
            is SymbolBody.SymbolLookupResult.NotFound -> {
                null to mapOf("ok" to false, "complete" to false, "reason" to "SYMBOL_NOT_FOUND", "symbolName" to trimmedName)
            }
            is SymbolBody.SymbolLookupResult.Ambiguous -> {
                null to mapOf("ok" to false, "complete" to false, "reason" to "AMBIGUOUS_SYMBOL_NAME", "symbolName" to trimmedName, "candidates" to lookup.candidates)
            }
            is SymbolBody.SymbolLookupResult.Found -> lookup.element.navigationElement to null
        }
    }

    private fun runReadQuery(
        project: Project,
        root: Path,
        path: Path,
        line: Int?,
        column: Int?,
        symbolName: String?,
        limit: Int,
        timeoutMs: Int,
        impact: Boolean,
        scopeLabel: String,
        requireCommittedDoc: Boolean,
        pathPrefix: String = "",
        excludeTests: Boolean = false,
    ): Map<String, Any?> {
        check(!project.isDisposed) { "PROJECT_CLOSED" }
        if (DumbService.isDumb(project)) {
            return mapOf("ok" to false, "complete" to false, "reason" to "INDEXING", "retryAfterMs" to 2000)
        }
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path) ?: error("FILE_NOT_VISIBLE")
        val index = ProjectFileIndex.getInstance(project)
        check(index.isInContent(vf) && !index.isExcluded(vf)) { "UNSUPPORTED_OR_EXCLUDED" }
        val docManager = FileDocumentManager.getInstance()
        val document = docManager.getDocument(vf) ?: error("DOCUMENT_UNAVAILABLE")
        if (requireCommittedDoc) {
            check(PsiDocumentManager.getInstance(project).isCommitted(document)) { "DOCUMENT_NOT_COMMITTED" }
        }
        val psi = PsiManager.getInstance(project).findFile(vf) ?: error("PSI_UNAVAILABLE")
        check(SemanticAnalysisFilter.supported(psi)) { "UNSUPPORTED_LANGUAGE_ANALYSIS" }
        val (resolvedTarget, targetErr) = resolveTargetByLocator(psi, document, line, column, symbolName)
        if (targetErr != null) return targetErr
        val target = resolvedTarget!!

        val metaCache = HashMap<VirtualFile, CachedFileMeta>(32)
        val declaration = location(target, root, docManager, index, metaCache)
            ?: return mapOf(
                "ok" to false,
                "complete" to false,
                "reason" to "UNSUPPORTED_SYMBOL_TARGET",
                "targetKind" to target.javaClass.simpleName,
            )

        val rootFile = LocalFileSystem.getInstance().findFileByNioFile(root) ?: error("PROJECT_ROOT_UNAVAILABLE")
        val baseScope = GlobalSearchScope.projectScope(project).intersectWith(GlobalSearchScopesCore.directoryScope(project, rootFile, true))
        var scopeMode = "PROJECT"
        val scope = if (pathPrefix.isNotEmpty()) {
            val prefixPath = root.resolve(pathPrefix).normalize()
            val prefixVf = if (Files.isDirectory(prefixPath)) LocalFileSystem.getInstance().findFileByNioFile(prefixPath) else null
            if (prefixVf != null) {
                scopeMode = "DIRECTORY_SCOPED"
                baseScope.intersectWith(GlobalSearchScopesCore.directoryScope(project, prefixVf, true))
            } else {
                scopeMode = "PREFIX_EMPTY"
                null
            }
        } else {
            baseScope
        }

        val budget = BoundedSemanticResults<Map<String, Any?>>(limit, timeoutMs)
        val definitions = linkedMapOf<String, PsiElement>()
        fun acceptsLoc(loc: Map<String, Any?>): Boolean {
            if (loc["external"] == true) return false
            if (excludeTests && loc["testSource"] == true) return false
            if (pathPrefix.isNotEmpty()) {
                val fp = (loc["filePath"] as? String)?.replace('\\', '/') ?: ""
                if (fp != pathPrefix && !fp.startsWith("$pathPrefix/")) return false
            }
            return true
        }
        if (scope != null) {
            DefinitionsScopedSearch.search(target, scope).forEach(Processor { definition ->
                ProgressManager.checkCanceled()
                val loc = location(definition, root, docManager, index, metaCache) ?: return@Processor true
                if (!acceptsLoc(loc)) return@Processor true
                val definitionKey = "definition:${loc["filePath"]}:${loc["offset"]}"
                val accepted = budget.offer(definitionKey, loc + ("kind" to "definition"))
                if (accepted) definitions.putIfAbsent(definitionKey, definition)
                accepted
            })
            for (element in listOf(target) + if (impact) definitions.values else emptyList()) {
                if (budget.truncated) break
                ReferencesSearch.search(element, scope).forEach(Processor { reference ->
                    ProgressManager.checkCanceled()
                    val loc = location(reference.element, root, docManager, index, metaCache) ?: return@Processor true
                    if (!acceptsLoc(loc)) return@Processor true
                    budget.offer("reference:${loc["filePath"]}:${loc["offset"]}", loc + ("kind" to "reference"))
                })
            }
        }
        val rows = budget.values()
        val result = linkedMapOf<String, Any?>(
            "ok" to true,
            "complete" to !budget.truncated,
            "truncated" to budget.truncated,
            "reason" to budget.reason,
            "symbol" to mapOf(
                "name" to (target as? PsiNamedElement)?.name,
                "kind" to target.javaClass.simpleName,
                "language" to target.language.id,
                "declaration" to declaration,
                "displaySnippet" to target.text?.lineSequence()?.firstOrNull()?.take(300),
            ),
            "sourceDocumentStamp" to document.modificationStamp,
            "references" to rows.filter { it["kind"] == "reference" },
            "implementations" to rows.filter { it["kind"] == "definition" },
            "scope" to scopeLabel,
            "scopeMode" to scopeMode,
            "transitiveCallsIncluded" to false,
            "dynamicReferencesCovered" to false,
        )
        if (pathPrefix.isNotEmpty()) {
            result["pathPrefix"] = pathPrefix
        }
        if (excludeTests) {
            result["excludeTests"] = true
        }
        if (impact) {
            result["affectedFiles"] = rows.groupBy { it["filePath"] }.map { (name, sites) -> mapOf("filePath" to name, "sites" to sites.size) }
            result["relatedTests"] = rows.filter { it["testSource"] == true }.mapNotNull { it["filePath"] }.distinct()
            result["testExecutionVerified"] = false
        }
        return result
    }

    private fun symbol(at: PsiElement?): PsiElement? {
        var node = at
        while (node != null && node !is PsiFile) {
            val resolved = node.references.firstNotNullOfOrNull { it.resolve() }
            if (resolved != null) return resolved.navigationElement
            if (node is PsiNamedElement && node.name != null) return node.navigationElement
            node = node.parent
        }
        return null
    }

    private fun location(
        element: PsiElement,
        root: Path,
        docManager: FileDocumentManager,
        fileIndex: ProjectFileIndex,
        metaCache: MutableMap<VirtualFile, CachedFileMeta>,
    ): Map<String, Any?>? {
        val file = element.containingFile ?: return null
        val vf = file.virtualFile ?: return null
        val meta = metaCache.getOrPut(vf) {
            val document = docManager.getDocument(vf)
            val local = if (vf.fileSystem.protocol == "file") vf.canonicalPath?.let { Path.of(it).normalize() } else null
            val internal = local?.startsWith(root) == true
            val filePath = if (internal) root.relativize(local).toString() else vf.url
            val testSource = internal && fileIndex.isInTestSourceContent(vf)
            CachedFileMeta(document = document, filePath = filePath, external = !internal, testSource = testSource)
        }
        val document = meta.document
        val offset = element.textOffset.coerceIn(0, document?.textLength ?: 0)
        val line = document?.getLineNumber(offset)
        val lineText = if (!meta.external && document != null && line != null && line in 0 until document.lineCount) {
            document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line))
                .toString().trim().take(200)
        } else null
        return mapOf(
            "filePath" to meta.filePath,
            "external" to meta.external,
            "line" to line?.plus(1),
            "column" to line?.let { offset - document.getLineStartOffset(it) + 1 },
            "offset" to offset,
            "testSource" to meta.testSource,
            "lineText" to lineText,
        )
    }

    companion object {
        private const val CACHE_LIMIT = 64
        private const val CACHE_TTL_MS = 30_000L
        private val CALLABLE_KIND_HINTS = listOf("Method", "Function", "Constructor", "Initializer")
        private val IGNORED_CALLABLE_KIND_HINTS = listOf("Lambda", "FunctionLiteral", "Anonymous")
        private val CONTAINER_KIND_HINTS = listOf("Class", "Object")
        private val TYPE_CONTAINER_KIND_HINTS = listOf("Class", "Interface", "Trait", "Object", "Enum", "Struct", "TypeAlias")
        private val SUPERTYPE_CLAUSE_HINTS = listOf("ReferenceList", "SuperTypeList", "Extends", "Implements", "Heritage", "SuperClass", "BaseClass")

        private val slots = Semaphore(2)
        private val queryFlight = SingleFlight<QueryCacheKey, Map<String, Any?>>()
        private val hierarchyFlight = SingleFlight<HierarchyCacheKey, Map<String, Any?>>()
        private val typeHierarchyFlight = SingleFlight<TypeHierarchyCacheKey, Map<String, Any?>>()
        private val cacheLock = Any()
        private val cache = object : LinkedHashMap<QueryCacheKey, QueryCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<QueryCacheKey, QueryCacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val hierarchyCache = object : LinkedHashMap<HierarchyCacheKey, QueryCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<HierarchyCacheKey, QueryCacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val typeHierarchyCache = object : LinkedHashMap<TypeHierarchyCacheKey, QueryCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TypeHierarchyCacheKey, QueryCacheEntry>?): Boolean =
                size > CACHE_LIMIT
        }
        private val cacheHits = AtomicLong()
        private val executions = AtomicLong()
        private val busyRejections = AtomicLong()
        private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "agent-idea-semantic-timeout").apply { isDaemon = true }
        }

        private fun getCachedResult(key: QueryCacheKey): Map<String, Any?>? = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            val entry = cache[key] ?: return@synchronized null
            if (entry.expiresAtMs <= now) {
                cache.remove(key)
                return@synchronized null
            }
            entry.payload
        }

        private fun putCachedResult(key: QueryCacheKey, payload: Map<String, Any?>) = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            cache[key] = QueryCacheEntry(payload, now + CACHE_TTL_MS)
        }

        private fun getCachedHierarchy(key: HierarchyCacheKey): Map<String, Any?>? = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            val entry = hierarchyCache[key] ?: return@synchronized null
            if (entry.expiresAtMs <= now) {
                hierarchyCache.remove(key)
                return@synchronized null
            }
            entry.payload
        }

        private fun putCachedHierarchy(key: HierarchyCacheKey, payload: Map<String, Any?>) = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            hierarchyCache.entries.removeIf { it.value.expiresAtMs <= now }
            hierarchyCache[key] = QueryCacheEntry(payload, now + CACHE_TTL_MS)
        }

        private fun getCachedTypeHierarchy(key: TypeHierarchyCacheKey): Map<String, Any?>? = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            val entry = typeHierarchyCache[key] ?: return@synchronized null
            if (entry.expiresAtMs <= now) {
                typeHierarchyCache.remove(key)
                return@synchronized null
            }
            entry.payload
        }

        private fun putCachedTypeHierarchy(key: TypeHierarchyCacheKey, payload: Map<String, Any?>) = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            typeHierarchyCache.entries.removeIf { it.value.expiresAtMs <= now }
            typeHierarchyCache[key] = QueryCacheEntry(payload, now + CACHE_TTL_MS)
        }

        fun clearProjectCache(canonicalProject: String) = synchronized(cacheLock) {
            cache.keys.removeIf { it.projectPath == canonicalProject }
            hierarchyCache.keys.removeIf { it.projectPath == canonicalProject }
            typeHierarchyCache.keys.removeIf { it.projectPath == canonicalProject }
        }

        fun metrics(): Map<String, Any> = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            hierarchyCache.entries.removeIf { it.value.expiresAtMs <= now }
            typeHierarchyCache.entries.removeIf { it.value.expiresAtMs <= now }
            mapOf(
                "cacheSize" to cache.size,
                "hierarchyCacheSize" to hierarchyCache.size,
                "typeHierarchyCacheSize" to typeHierarchyCache.size,
                "cacheLimit" to CACHE_LIMIT,
                "cacheHits" to cacheHits.get(),
                "coalescedHits" to (queryFlight.coalescedHits() + hierarchyFlight.coalescedHits() + typeHierarchyFlight.coalescedHits()),
                "executions" to executions.get(),
                "busyRejections" to busyRejections.get(),
            )
        }
    }
}
