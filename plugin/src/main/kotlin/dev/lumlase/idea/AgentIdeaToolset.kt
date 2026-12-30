package dev.lumlase.idea

import com.google.gson.GsonBuilder
import com.intellij.configurationStore.saveSettings
import com.intellij.openapi.diagnostic.Logger
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.project
import com.intellij.mcpserver.toolsets.general.AnalysisToolset
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.execution.ExecutionManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.PsiManager
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.ProblemHighlightFilter
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.DumbService
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class AgentIdeaToolset : McpToolset {
    override fun isExperimental() = false
    override fun alwaysIncluded() = true

    @McpTool @McpDescription("Bind the exact Git/worktree root. Default files mode never opens a project or changes a window. Semantic mode reuses only an already-open exact target; otherwise retains file IO with BACKGROUND_PROJECT_NOT_OPEN. projectPath routes native MCP through a currently open project. Never runs builds.")
    fun agent_idea_project_acquire(projectRoot: String, ownerId: String, probeFiles: List<String>, accessMode: String = "files"): String {
        try {
        val root = validateRoot(projectRoot)
        val probes = probeFiles.map { relativeProbe(root, it) }
        val lease = engine.acquire(root.toString(), ownerId, probes, accessMode)
        start(lease.id); persist()
        return gson.toJson(engine.status(lease.id))
        } catch (e: RequestFailure) { return requestError(e) }
          catch (e: IllegalArgumentException) { return requestError(RequestFailure("INVALID_ARGUMENT", e.message ?: "Invalid argument")) }
          catch (e: java.nio.file.NoSuchFileException) { return requestError(RequestFailure("PATH_NOT_FOUND", "Project or probe path does not exist")) }
    }
    @McpTool @McpDescription("Query and renew lease immediately. semanticReady requires complete native lint evidence for every probe. Expired leases require acquire again.")
    suspend fun agent_idea_project_status(leaseId: String): String {
        val lease = try { engine.lease(leaseId) } catch (_: IllegalStateException) { return requestError(RequestFailure("UNKNOWN_LEASE", "Unknown lease; acquire the target first")) }
        val initialStatus = engine.status(leaseId)
        if (initialStatus.expired || initialStatus.released) return gson.toJson(initialStatus)
        val startedOpen = start(leaseId)
        if (lease.accessMode == "files" || engine.isConfiguring(lease.projectPath)) {
            persist(force = startedOpen)
            val current = if (startedOpen) engine.status(leaseId, renew = false) else initialStatus
            return gson.toJson(current)
        }
        val project = ProjectManager.getInstance().openProjects.find { !it.isDisposed && canonicalPathOrNull(it.basePath) == lease.projectPath }
        if (project != null && !project.isDisposed) {
            if (project.isInitialized && !DumbService.isDumb(project)) ensureJavaSourceRoots(project, Path.of(lease.projectPath), lease.probes)
            val signature = stamps(lease)
            val readable = lease.probes.all { Files.isReadable(Path.of(lease.projectPath).resolve(it)) }
            val currentFiles = engine.status(leaseId, renew = false).files
            if (DumbService.isDumb(project) || !project.isInitialized) {
                completedStamps.remove(leaseId)
                engine.update(leaseId, readable, false, lease.probes.associateWith { "INDEXING" })
            } else if (coroutineContext.project != project) {
                completedStamps.remove(leaseId)
                engine.update(leaseId, readable, true, lease.probes.associateWith { "PROJECT_PATH_MISMATCH" })
            } else if (shouldRefreshDiagnostics(
                    completedStamps[leaseId] == signature,
                    lease.probes.map { currentFiles[it] },
                    System.currentTimeMillis() - (completedAt[leaseId] ?: 0L),
                ) && pending.add(leaseId)) {
                val requestedLease = lease.copy(probes = lease.probes.toList())
                val priorStamps = completedStamps[leaseId]
                val priorDiagnostics = completedDiagnostics[leaseId]
                val priorReasons = currentFiles
                engine.update(leaseId, readable, true, pendingDiagnosticReasons(
                    priorStamps == signature,
                    requestedLease.probes.associateWith { priorReasons[it] },
                ))
                val context = coroutineContext.minusKey(Job)
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    val barrierKey = "analysis:$leaseId"
                    ProjectSafety.barrier.enter(barrierKey)
                    try {
                        val coordinator = AgentIdeaRuntimeService.getInstance().diagnostics
                        val reusable = mutableMapOf<String, DiagnosticEvidence>()
                        val tickets = mutableMapOf<String, Deferred<DiagnosticEvidence>?>()
                        for (file in requestedLease.probes) {
                            val cachedProblem = priorDiagnostics?.get(file)
                            val canReuse = priorStamps != null &&
                                priorStamps[file] == signature[file] &&
                                priorReasons[file] == null &&
                                cachedProblem != null
                            if (canReuse) {
                                reusable[file] = DiagnosticEvidence(null, cachedProblem)
                            } else {
                                val key = requestedLease.projectPath + "|" + file + "|" + signature[file]
                                tickets[file] = coordinator.request(key, leaseId, context) {
                                    analyzeProbe(project, requestedLease.projectPath, file)
                                }
                            }
                        }
                        val evidence = requestedLease.probes.associateWith { file ->
                            reusable[file]
                                ?: tickets[file]?.await()
                                ?: DiagnosticEvidence("DIAGNOSTIC_QUEUE_FULL", null)
                        }
                        val after = stamps(requestedLease)
                        val reasons = evidence.mapValues { (file, result) ->
                            if (signature[file] != after[file]) "FILE_CHANGED_DURING_ANALYSIS" else result.reason
                        }
                        engine.withActiveLease(leaseId) {
                            completedStamps[leaseId] = after
                            completedAt[leaseId] = System.currentTimeMillis()
                            completedDiagnostics[leaseId] = evidence.mapNotNull { (file, result) ->
                                result.problems?.let { file to it }
                            }.toMap()
                            engine.update(leaseId, readable, true, reasons)
                        }
                    } catch (timeout: TimeoutCancellationException) {
                        runCatching {
                            engine.withActiveLease(leaseId) {
                                completedStamps[leaseId] = signature
                                completedAt[leaseId] = System.currentTimeMillis()
                                engine.update(leaseId, readable, true, requestedLease.probes.associateWith { "TIMED_OUT" })
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        if (!project.isDisposed) {
                            runCatching {
                                engine.withActiveLease(leaseId) {
                                    completedStamps[leaseId] = signature
                                    completedAt[leaseId] = System.currentTimeMillis()
                                    engine.update(leaseId, readable, true, requestedLease.probes.associateWith {
                                        "ANALYSIS_FAILED:${e.javaClass.simpleName}"
                                    })
                                }
                            }
                        }
                    } finally {
                        ProjectSafety.barrier.leave(barrierKey)
                    }
                }
                pendingJobs[leaseId] = job
                job.invokeOnCompletion {
                    pending.remove(leaseId)
                    pendingJobs.remove(leaseId, job)
                    if (!ApplicationManager.getApplication().isDisposed) runCatching { persist() }
                }
                job.start()

            }
        }
        persist(force = false)
        val status = engine.status(leaseId, renew = false)
        return gson.toJson(gson.toJsonTree(status).asJsonObject.apply {
            add("diagnostics", gson.toJsonTree(lease.probes.map { file ->
                val reason = status.files[file]
                val problems = completedDiagnostics[leaseId]?.get(file)
                val complete = status.semanticReady && reason == null && problems != null
                mapOf("filePath" to file, "complete" to complete,
                    "notAnalyzedReason" to (if (complete) null else reason ?: "NOT_ANALYZED"),
                    "problems" to if (complete) problems else null)
            }))
        })
    }
    @McpTool @McpDescription("Release ownership. Source and worktrees are never deleted. Existing/manual projects and projects without a proven idle MCP task barrier remain open.")
    fun agent_idea_project_release(leaseId: String): String {
        try { engine.lease(leaseId) } catch (_: IllegalStateException) { return requestError(RequestFailure("UNKNOWN_LEASE", "Unknown lease")) }
        engine.release(leaseId)
        AgentIdeaRuntimeService.getInstance().diagnostics.cancelLease(leaseId)
        pendingJobs[leaseId]?.cancel()
        completedAt.remove(leaseId)
        completedStamps.remove(leaseId)
        completedDiagnostics.remove(leaseId)
        persist()
        return closeReleasedProject(leaseId)
    }
    private fun closeBlocker(path: String, project: com.intellij.openapi.project.Project?): String? = when {
        path in ProjectSafety.manual -> "MANUAL_TAKEOVER"
        project == null -> null
        !project.isInitialized || DumbService.isDumb(project) -> "PROJECT_INDEXING"
        FileDocumentManager.getInstance().unsavedDocuments.isNotEmpty() -> "UNSAVED_DOCUMENTS"
        ExecutionManager.getInstance(project).getRunningProcesses().isNotEmpty() -> "RUNNING_PROJECT_TASK"
        else -> SessionCloseGuard.reason(project)
    }

    @McpTool @McpDescription("Explicit operator-authorized cleanup of ONE previously managed orphan project, including after restart. Default preview only. Execute requires the exact preview fingerprint; active/recent leases, manual takeover, unsaved documents, indexing, running tasks, MCP/analysis calls and unknown AI sessions veto closure. Never deletes files or impersonates release. Route through another open project.")
    fun agent_idea_project_reclaim(targetRoot: String, preview: Boolean = true, expectedFingerprint: String? = null): String {
        val path = try { Path.of(targetRoot).toRealPath().toString() } catch (_: Exception) {
            return gson.toJson(mapOf("ok" to false, "closed" to false, "reason" to "TARGET_UNAVAILABLE"))
        }
        var result: Map<String, Any?> = mapOf("ok" to false, "closed" to false, "reason" to "NATIVE_CALL_IN_FLIGHT")
        ApplicationManager.getApplication().invokeAndWait {
            ProjectSafety.barrier.ifIdle {
                val project = ProjectManager.getInstance().openProjects.find { !it.isDisposed && canonicalPathOrNull(it.basePath) == path }
                val fingerprint = engine.orphanReclaimFingerprint(path)
                val reason = when {
                    pending.isNotEmpty() -> "ANALYSIS_IN_FLIGHT"
                    fingerprint == null -> "ACTIVE_RECENT_OR_UNMANAGED_PROJECT"
                    else -> closeBlocker(path, project)
                }
                if (preview || reason != null) {
                    result = mapOf("ok" to (reason == null), "preview" to preview, "projectPath" to path,
                        "closed" to false, "reason" to reason, "fingerprint" to if (reason == null) fingerprint else null)
                } else if (expectedFingerprint == null || expectedFingerprint != fingerprint) {
                    result = mapOf("ok" to false, "closed" to false, "projectPath" to path, "reason" to "STALE_PREVIEW")
                } else {
                    val closed = engine.reclaimOrphan(path, expectedFingerprint) {
                        closeBlocker(path, project) == null && (project == null || ProjectManager.getInstance().closeAndDispose(project))
                    }
                    result = mapOf("ok" to closed, "preview" to false, "closed" to closed, "projectPath" to path,
                        "reason" to if (closed) null else "NATIVE_CLOSE_VETO_OR_STALE_PREVIEW")
                }
            }
        }
        if (!preview) persist()
        return gson.toJson(result)
    }

    private fun closeReleasedProject(leaseId: String, retry: Boolean = false, pressure: Boolean = false): String {
        var closed = false
        var reason = "SHARED_OR_UNMANAGED_PROJECT"
        ApplicationManager.getApplication().invokeAndWait({
            val idle = ProjectSafety.barrier.ifIdle {
                if (pending.isNotEmpty()) { reason = "ANALYSIS_IN_FLIGHT"; return@ifIdle }
                val nativeClose = {
                    val path = engine.lease(leaseId).projectPath
                    val project = ProjectManager.getInstance().openProjects.find { !it.isDisposed && canonicalPathOrNull(it.basePath) == path }
                    val blocker = closeBlocker(path, project)
                    if (blocker != null) { reason = blocker; false }
                    else project == null || ProjectManager.getInstance().closeAndDispose(project)
                }
                closed = if (retry) engine.closeIfIdle(leaseId, pressure, nativeClose) else engine.closeIfReleased(leaseId, pressure = pressure, close = nativeClose)
                if (!closed && !pressure && engine.idleReuseRemainingMs(engine.lease(leaseId).projectPath) > 0) reason = "IDLE_REUSE_GRACE"
            }
            if (!idle) reason = "NATIVE_CALL_IN_FLIGHT"
        })
        persist()
        return gson.toJson(gson.toJsonTree(engine.status(leaseId)).asJsonObject.apply {
            addProperty("closed", closed); addProperty("closeBlockedReason", if (closed) null else reason)
            addProperty("idleReuseRemainingMs", engine.idleReuseRemainingMs(engine.lease(leaseId).projectPath))
        })
    }

    companion object {
        private data class DiskStamp(val mtimeNanos: Long, val size: Long, val fileKey: Any?, val sha256: String)
        private val gson = GsonBuilder().serializeNulls().create()
        private val stateFile = Path.of(PathManager.getSystemPath(), "agent-idea", "leases.json")
        private const val GIT_INSPECTION_TIMEOUT_SECONDS = 15L
        private const val PERSIST_THROTTLE_MS = 10_000L
        @Volatile private var lastPersistedAt = 0L
        internal val engine = LeaseEngine(idleRetentionMs = 120_000).also { if (Files.isRegularFile(stateFile)) runCatching { it.restore(gson.fromJson(Files.readString(stateFile), Snapshot::class.java)) } }
        internal fun isBoundProject(path: String?) = canonicalPathOrNull(path)?.let { engine.snapshot().projects.containsKey(it) } == true
        private val scope get() = AgentIdeaRuntimeService.getInstance().scope
        private val pending = ConcurrentHashMap.newKeySet<String>()
        private val pendingJobs = ConcurrentHashMap<String, Job>()
        private val completedAt = ConcurrentHashMap<String, Long>()
        private val completedStamps = ConcurrentHashMap<String, Map<String, String>>()
        private val completedDiagnostics = ConcurrentHashMap<String, Map<String, com.google.gson.JsonElement>>()
        private val diskStampCache = ConcurrentHashMap<String, DiskStamp>()
        private suspend fun stamps(lease: Lease): Map<String, String> {
            val disk = withContext(Dispatchers.IO) {
                lease.probes.associateWith { file ->
                    val target = Path.of(lease.projectPath).resolve(file)
                    val cacheKey = target.toString()
                    runCatching {
                        val attrs = Files.readAttributes(target, BasicFileAttributes::class.java)
                        val mtimeNanos = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)
                        val size = attrs.size()
                        val fileKey = attrs.fileKey()
                        val cached = diskStampCache[cacheKey]
                        if (cached != null && cached.mtimeNanos == mtimeNanos && cached.size == size && cached.fileKey == fileKey) {
                            cached.sha256
                        } else {
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                            Files.newInputStream(target).use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val sizeRead = input.read(buffer)
                                    if (sizeRead < 0) break
                                    digest.update(buffer, 0, sizeRead)
                                }
                            }
                            val sha = digest.digest().joinToString("") { "%02x".format(it) }
                            if (diskStampCache.size >= 2048) diskStampCache.clear()
                            diskStampCache[cacheKey] = DiskStamp(mtimeNanos, size, fileKey, sha)
                            sha
                        }
                    }.getOrElse { failure ->
                        if (failure is CancellationException) throw failure
                        diskStampCache.remove(cacheKey)
                        "MISSING"
                    }
                }
            }
            return readAction {
                val project = ProjectManager.getInstance().openProjects.find { !it.isDisposed && canonicalPathOrNull(it.basePath) == lease.projectPath }
                val model = project?.let { com.intellij.openapi.roots.ProjectRootModificationTracker.getInstance(it).modificationCount }
                val settings = project?.getService(AgentIdeaAnalysisProjectState::class.java)?.settingsRevision?.get()
                val profile = project?.let { com.intellij.profile.codeInspection.InspectionProfileManager.getInstance(it).currentProfile.name }
                lease.probes.associateWith { file ->
                    val vf = LocalFileSystem.getInstance().findFileByNioFile(Path.of(lease.projectPath).resolve(file))
                    val manager = FileDocumentManager.getInstance()
                    val document = vf?.let { manager.getCachedDocument(it) }
                    val unsaved = document?.takeIf { manager.isDocumentUnsaved(it) }?.modificationStamp ?: 0
                    val language = if (project != null && vf != null) PsiManager.getInstance(project).findFile(vf)?.language?.id else null
                    "$model:$settings:$profile:${disk[file]}:$unsaved:$language"
                }
            }
        }

        private suspend fun analyzeProbe(project: com.intellij.openapi.project.Project, root: String, file: String): DiagnosticEvidence {
            val absolute = Path.of(root).resolve(file)
            val precheck = readAction {
                val vf = LocalFileSystem.getInstance().findFileByNioFile(absolute)
                val psi = vf?.let { PsiManager.getInstance(project).findFile(it) }
                when {
                    project.isDisposed || vf == null || psi == null -> "NOT_ANALYZED"
                    !SemanticAnalysisFilter.supported(psi) -> "UNSUPPORTED_LANGUAGE_ANALYSIS"
                    ProjectFileIndex.getInstance(project).isExcluded(vf) || !ProjectFileIndex.getInstance(project).isInContent(vf) -> "UNSUPPORTED_OR_EXCLUDED"
                    !ProblemHighlightFilter.shouldProcessFileInBatch(psi) -> "UNSUPPORTED_OR_EXCLUDED"
                    !DaemonCodeAnalyzer.getInstance(project).isHighlightingAvailable(psi) -> "UNSUPPORTED_OR_EXCLUDED"
                    else -> null
                }
            }
            if (precheck != null) return DiagnosticEvidence(precheck, null)
            val single = AnalysisToolset().get_file_problems(file, false, 10_000)
            if (single.timedOut == true) return DiagnosticEvidence("TIMED_OUT", null)
            val problems = gson.toJsonTree(single).asJsonObject.get("errors")
                ?: return DiagnosticEvidence("INCOMPLETE", null)
            val verified = readAction {
                val vf = LocalFileSystem.getInstance().findFileByNioFile(absolute)
                val psi = vf?.let { PsiManager.getInstance(project).findFile(it) }
                val hasError = problems.takeIf { it.isJsonArray }?.asJsonArray?.any { problem ->
                    val row = problem.asJsonObject
                    (row.get("severity") ?: row.get("level"))?.asString?.contains("ERROR", ignoreCase = true) == true
                } == true
                when {
                    project.isDisposed || vf == null || psi == null -> "NOT_ANALYZED"
                    ProjectFileIndex.getInstance(project).isExcluded(vf) || !ProjectFileIndex.getInstance(project).isInContent(vf) -> "UNSUPPORTED_OR_EXCLUDED"
                    !ProblemHighlightFilter.shouldProcessFileInBatch(psi) -> "UNSUPPORTED_OR_EXCLUDED"
                    PsiTreeUtil.findChildOfType(psi, PsiErrorElement::class.java) != null && !hasError -> "NATIVE_DIAGNOSTIC_MISMATCH"
                    else -> null
                }
            }
            return DiagnosticEvidence(verified, if (verified == null) problems else null)
        }
        @Synchronized private fun persist(force: Boolean = true) {
            val now = System.currentTimeMillis()
            if (!force && now - lastPersistedAt < PERSIST_THROTTLE_MS) return
            val openPaths = ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }
                .mapNotNull { canonicalPathOrNull(it.basePath) }.toSet()
            val removed = engine.pruneHistory(openPaths, pending.toSet())
            removed.forEach { completedAt.remove(it); completedStamps.remove(it); completedDiagnostics.remove(it) }
            Files.createDirectories(stateFile.parent)
            val tmp = Files.createTempFile(stateFile.parent, "leases", ".tmp")
            Files.writeString(tmp, gson.toJson(engine.snapshot()))
            Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            lastPersistedAt = now
        }
        private fun git(root: Path, vararg args: String): String {
            return processOutput(listOf("git", "-C", root.toString()) + args, GIT_INSPECTION_TIMEOUT_SECONDS * 1000)
        }
        private fun requestError(e: RequestFailure): String = gson.toJson(mapOf("ok" to false, "error" to mapOf("code" to e.code, "message" to e.message, "retryable" to e.retryable, "details" to e.details)))
        private fun validateRoot(value: String): Path {
            require(Path.of(value).isAbsolute) { "Absolute projectRoot required" }
            val root = Path.of(value).toRealPath()
            if (AgentIdeaConfig.isBlockedAggregateRoot(root)) throw RequestFailure("AGGREGATE_ROOT", "Use an exact worktree for code; use agent_idea_config_cleanup for IDE configuration")
            val registered = registeredWorktreePaths(git(root, "worktree", "list", "--porcelain", "-z"))
            if (root !in registered) {
                if (registered.any { root.startsWith(it) && root != it }) {
                    throw RequestFailure("EXACT_GIT_ROOT_REQUIRED", "Pass the Git worktree root as projectRoot")
                }
                throw IllegalArgumentException("Unregistered worktree")
            }
            return root
        }
        private fun relativeProbe(root: Path, value: String): String {
            val p = root.resolve(value).normalize()
            require(p.startsWith(root) && Files.isRegularFile(p) && p.toRealPath().startsWith(root)) { "Probe must be an existing file inside project" }
            return root.relativize(p.toRealPath()).toString()
        }
        internal fun controlStatus(leaseId: String): String {
            val lease = engine.lease(leaseId)
            val active = !lease.released && lease.expiresAt > System.currentTimeMillis()
            val changed = if (active) start(leaseId) else false
            if (changed) persist(force = true) else persist(force = false)
            val status = engine.status(leaseId, renew = active)
            return gson.toJson(gson.toJsonTree(status).asJsonObject.apply {
                addProperty("nativeAnalysisRequired", lease.accessMode != "files" && !status.semanticReady)
            })
        }
        internal fun updateScope(leaseId: String, files: List<String>): String {
            val lease = engine.lease(leaseId)
            val root = Path.of(lease.projectPath)
            val additions = files.map { relativeProbe(root, it) }
            engine.extendProbes(leaseId, additions)
            persist()
            return controlStatus(leaseId)
        }

        internal fun requireSemantic(leaseId: String): String {
            engine.requireSemantic(leaseId); start(leaseId); persist()
            return controlStatus(leaseId)
        }
        internal fun reclaimIdleProjects() {
            val now = System.currentTimeMillis()
            for (lease in engine.snapshot().leases.filter { it.released || it.expiresAt <= now }) {
                AgentIdeaRuntimeService.getInstance().diagnostics.cancelLease(lease.id)
                pendingJobs[lease.id]?.cancel()
                completedAt.remove(lease.id)
                completedStamps.remove(lease.id)
                completedDiagnostics.remove(lease.id)
            }
            AgentIdeaRuntimeService.getInstance().diagnostics.metrics()
            val pressure = needsIdleMemoryReclaim(capacity())
            val open = ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }
            val openPaths = open.mapNotNull { canonicalPathOrNull(it.basePath) }.toSet()
            val indexingPaths = open.filter { !it.isInitialized || DumbService.isDumb(it) }.mapNotNull { canonicalPathOrNull(it.basePath) }.toSet()
            for (candidate in engine.observeAndIdleCloseCandidates(openPaths, indexingPaths, pressure)) {
                runCatching { AgentIdeaToolset().closeReleasedProject(candidate, retry = true, pressure = pressure) }
                    .onFailure { Logger.getInstance(AgentIdeaToolset::class.java).warn("Idle project close retry failed", it) }
            }
            for (queued in engine.queuedSemanticLeases()) start(queued)
            persist(force = false)
        }
        private fun capacity(): Capacity = sampleCapacity()
        private fun ensureJavaSourceRoots(project: com.intellij.openapi.project.Project, root: Path, probes: List<String>) {
            if (Files.exists(root.resolve(".idea/gradle.xml"))) {
                handoffJavaScaffold(project, root)
                return
            }
            val modules = ModuleManager.getInstance(project).modules
            if (modules.size != 1) return
            val module = modules.single()
            val current = com.intellij.openapi.roots.ModuleRootManager.getInstance(module)
            if (current.contentEntries.size != 1) return
            val sources = conventionalJavaRoots(root, probes)
            if (sources.isEmpty()) return
            if (current.sourceRoots.isNotEmpty()) {
                val requested = sources.mapKeys { it.key.toString() }
                val existing = current.contentEntries.flatMap { it.sourceFolders.toList() }
                    .mapNotNull { s -> s.file?.path?.let { it to s.isTestSource } }.toMap()
                if (scaffoldAdditionalRoots(root, module.moduleFilePath, existing, requested).isEmpty()) return
                ApplicationManager.getApplication().invokeAndWait {
                    if (project.isDisposed || DumbService.isDumb(project)) return@invokeAndWait
                    ModuleRootModificationUtil.updateModel(module) { model ->
                        val entry = model.contentEntries.singleOrNull() ?: return@updateModel
                        if (entry.url != VfsUtilCore.pathToUrl(root.toString())) return@updateModel
                        val live = entry.sourceFolders.mapNotNull { s -> s.file?.path?.let { it to s.isTestSource } }.toMap()
                        val additions = scaffoldAdditionalRoots(root, module.moduleFilePath, live, requested)
                        if (additions.isEmpty()) return@updateModel
                        val marker = root.resolve(".idea/agent-scaffold.json")
                        val backup = marker.resolveSibling("agent-scaffold.json.before-expand")
                        if (!Files.exists(backup)) Files.copy(marker, backup)
                        val moduleFile = Path.of(module.moduleFilePath)
                        val moduleBackup = moduleFile.resolveSibling(moduleFile.fileName.toString() + ".before-expand")
                        if (Files.isRegularFile(moduleFile) && !Files.exists(moduleBackup)) Files.copy(moduleFile, moduleBackup)
                        for ((path, test) in additions) entry.addSourceFolder(VfsUtilCore.pathToUrl(path), test)
                        Files.writeString(marker, gson.toJson(ScaffoldOwnership(root.toRealPath().toString(), module.moduleFilePath, live + additions)))
                    }
                }
                return
            }
            ApplicationManager.getApplication().invokeAndWait {
                ModuleRootModificationUtil.updateModel(module) { model ->
                    val entry = model.contentEntries.singleOrNull() ?: return@updateModel
                    Logger.getInstance(AgentIdeaToolset::class.java).info("Repair source urls=" + entry.sourceFolders.map { it.url } + " content=" + entry.url)
                    if (entry.url !in setOf(VfsUtilCore.pathToUrl(root.toString()), "file://\$PROJECT_DIR\$", VfsUtilCore.pathToUrl(root.resolve(".idea").toString()))) return@updateModel
                    if (entry.sourceFolders.any { it.file != null }) return@updateModel
                    model.removeContentEntry(entry)
                    val repaired = model.addContentEntry(VfsUtilCore.pathToUrl(root.toString()))
                    repaired.addExcludeFolder(VfsUtilCore.pathToUrl(root.resolve(".idea").toString()))
                    for ((path, test) in sources) repaired.addSourceFolder(VfsUtilCore.pathToUrl(path.toString()), test)
                    Logger.getInstance(AgentIdeaToolset::class.java).info("Registered Java source folders=" + repaired.sourceFolders.map { it.url })
                }
            }
        }
        private fun handoffJavaScaffold(project: com.intellij.openapi.project.Project, root: Path) {
            if (!Files.isRegularFile(root.resolve(".idea/agent-scaffold.json"))) return
            ApplicationManager.getApplication().invokeAndWait {
                if (project.isDisposed || DumbService.isDumb(project)) return@invokeAndWait
                val modules = ModuleManager.getInstance(project).modules
                val scaffold = modules.singleOrNull { it.moduleFilePath == root.resolve(".idea/${root.fileName}.iml").toString() } ?: return@invokeAndWait
                if (com.intellij.openapi.externalSystem.ExternalSystemModulePropertyManager.getInstance(scaffold).getExternalSystemId() != null) return@invokeAndWait
                val imported = modules.filter { it != scaffold && com.intellij.openapi.externalSystem.ExternalSystemModulePropertyManager.getInstance(it).getExternalSystemId() == "GRADLE" }
                    .flatMap { com.intellij.openapi.roots.ModuleRootManager.getInstance(it).contentEntries.toList() }
                    .flatMap { it.sourceFolders.toList() }.mapNotNull { s -> s.file?.path?.let { it to s.isTestSource } }.toMap()
                val current = com.intellij.openapi.roots.ModuleRootManager.getInstance(scaffold).contentEntries.flatMap { it.sourceFolders.toList() }
                    .mapNotNull { s -> s.file?.path?.let { it to s.isTestSource } }.toMap()
                if (scaffoldHandoffRoots(root, scaffold.moduleFilePath, current, imported).isEmpty()) return@invokeAndWait
                val moduleFile = Path.of(scaffold.moduleFilePath)
                val backup = moduleFile.resolveSibling(moduleFile.fileName.toString() + ".agent-before-gradle")
                if (!Files.exists(backup) && Files.isRegularFile(moduleFile)) Files.copy(moduleFile, backup)
                ModuleRootModificationUtil.updateModel(scaffold) { model ->
                    val live = model.contentEntries.flatMap { it.sourceFolders.toList() }.mapNotNull { s -> s.file?.path?.let { it to s.isTestSource } }.toMap()
                    val removable = scaffoldHandoffRoots(root, scaffold.moduleFilePath, live, imported)
                    for (entry in model.contentEntries) for (source in entry.sourceFolders) {
                        if (source.file?.path in removable) entry.removeSourceFolder(source)
                    }
                    Logger.getInstance(AgentIdeaToolset::class.java).info("Gradle scaffold handoff project=$root roots=$removable")
                }
            }
        }
        private fun start(id: String): Boolean {
            val lease = engine.lease(id)
            if (lease.released || lease.expiresAt <= System.currentTimeMillis() || engine.isConfiguring(lease.projectPath)) return false
            val readable = lease.probes.all { Files.isReadable(Path.of(lease.projectPath).resolve(it)) }
            engine.updateFileAccess(id, readable)
            if (lease.accessMode == "files") return false
            val projects = ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }
            val openPaths = projects.mapNotNull { canonicalPathOrNull(it.basePath) }.toSet()
            val indexingPaths = projects.filter { !it.isInitialized || DumbService.isDumb(it) }
                .mapNotNull { canonicalPathOrNull(it.basePath) }.toSet()
            engine.observeOpenProjects(openPaths, indexingPaths)
            if (!engine.admitInBackground(id, capacity(), openPaths)) return false
            // This path never opens, focuses, replaces, or marks a user's project as managed.
            engine.update(id, readable, false, lease.probes.associateWith { "INDEXING" })
            return true
        }
    }
}
