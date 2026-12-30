package dev.lumlase.idea

import java.util.UUID

private fun transientDiagnosticReason(reason: String?): Boolean =
    reason in setOf("TIMED_OUT", "INCOMPLETE", "NOT_ANALYZED", "FILE_CHANGED_DURING_ANALYSIS", "DIAGNOSTIC_QUEUE_FULL") ||
        reason?.startsWith("ANALYSIS_FAILED:") == true

fun shouldRefreshDiagnostics(signatureCurrent: Boolean, reasons: Collection<String?>, ageMs: Long): Boolean =
    !signatureCurrent || (ageMs >= 30_000 && reasons.any(::transientDiagnosticReason))

fun pendingDiagnosticReasons(signatureCurrent: Boolean, reasons: Map<String, String?>): Map<String, String?> =
    reasons.mapValues { (_, reason) ->
        if (!signatureCurrent || transientDiagnosticReason(reason)) "ANALYSIS_PENDING" else reason
    }

data class Capacity(val ideaHeadroom: Long, val available: Long, val samplingError: String? = null, val limitingSource: String? = null, val cacheCreditBytes: Long? = null)
fun needsIdleMemoryReclaim(capacity: Capacity): Boolean = capacity.samplingError == null &&
    (capacity.ideaHeadroom < (4L shl 30) || capacity.available < (8L shl 30))
data class Lease(val id: String, val projectPath: String, val ownerId: String, var probes: List<String>,
                 val createdAt: Long, var expiresAt: Long, var released: Boolean = false, var accessMode: String = "semantic", var fileAccessReady: Boolean = false, var semanticBlockReason: String? = null)
data class ProjectState(var state: String = "QUEUED", var fileReadReady: Boolean = false,
                        var indexed: Boolean = false, var startedAt: Long = 0,
                        var files: Map<String, String?> = emptyMap(), var managed: Boolean = false, var closeEligible: Boolean = false,
                        var idleSince: Long? = null)
data class Status(val leaseId: String, val projectPath: String, val state: String,
                  val fileReadReady: Boolean, val semanticReady: Boolean,
                  val files: Map<String, String?>, val retryAfterMs: Long,
                  val expired: Boolean, val released: Boolean, val fallbackReason: String?,
                  val queueReason: String?, val blockingProjects: List<String>, val capacity: Capacity? = null, val accessMode: String = "semantic")
data class Snapshot(val leases: List<Lease>, val projects: Map<String, ProjectState>)

/** Lifecycle only. Expiry alone never closes projects; closing requires an atomic native safety proof. */
class LeaseEngine(private val maxManagedProjects: Int = 12, private val maxStartingProjects: Int = 2,
                  private val idleRetentionMs: Long = 0,
                  private val clock: () -> Long = System::currentTimeMillis) {
    fun startupLimit(capacity: Capacity): Int = if (capacity.ideaHeadroom < (12L shl 30) || capacity.available < (16L shl 30))
        minOf(maxStartingProjects, 1) else maxStartingProjects
    private val configuring = mutableSetOf<String>()
    private val leases = linkedMapOf<String, Lease>()
    private val projects = linkedMapOf<String, ProjectState>()
    private val capacities = mutableMapOf<String, Capacity>()
    private val queueBlocks = mutableMapOf<String, Pair<String, List<String>>>()
    private fun normalizeAccessMode(raw: String?): String =
        if (raw.isNullOrBlank()) "semantic" else raw

    @Synchronized fun acquire(path: String, owner: String, probes: List<String>, accessMode: String = "semantic"): Lease {
        check(path !in configuring) { "PROJECT_CONFIGURATION_IN_PROGRESS" }
        require(accessMode in setOf("files", "semantic"))
        require(owner.isNotBlank() && owner.length <= 200)
        require(probes.isNotEmpty() && probes.size <= 32)
        val prior = leases.values.find {
            it.projectPath == path && it.ownerId == owner && !it.released && it.expiresAt > clock() &&
                it.probes == probes && normalizeAccessMode(it.accessMode as String?) == accessMode
        }
        if (prior != null) { prior.expiresAt = clock() + 1_800_000; return prior }
        val lease = Lease(UUID.randomUUID().toString(), path, owner, probes, clock(), clock() + 1_800_000, accessMode = accessMode)
        leases[lease.id] = lease
        projects.getOrPut(path) { ProjectState() }.idleSince = null
        return lease
    }
    @Synchronized fun <T> withActiveLease(id: String, operation: (Lease) -> T): T {
        val l = lease(id)
        check(!l.released && l.expiresAt > clock()) { "LEASE_RELEASED_OR_EXPIRED" }
        return operation(l)
    }
    @Synchronized fun updateFileAccess(id: String, readable: Boolean) = withActiveLease(id) { it.fileAccessReady = readable }
    @Synchronized fun isConfiguring(path: String): Boolean = path in configuring
    @Synchronized fun beginConfiguration(id: String) = withActiveLease(id) { lease ->
        val project = projects.getValue(lease.projectPath)
        check(project.managed && project.closeEligible) { "MANAGED_OWNERSHIP_REQUIRED" }
        check(leases.values.none { it.projectPath == lease.projectPath && it.id != id && !it.released && it.expiresAt > clock() }) {
            "OTHER_ACTIVE_LEASE"
        }
        check(configuring.add(lease.projectPath)) { "PROJECT_CONFIGURATION_IN_PROGRESS" }
    }
    @Synchronized fun endConfiguration(id: String) {
        val lease = lease(id)
        configuring.remove(lease.projectPath)
        val project = projects.getValue(lease.projectPath)
        project.files = project.files.mapValues { "NOT_ANALYZED" }
    }
    @Synchronized fun requireSemantic(id: String) = withActiveLease(id) {
        it.accessMode = "semantic"
        it.semanticBlockReason = null
    }
    /** No project opener is authorized by an Agent lease. Reuse only an already-open exact target. */
    @Synchronized fun admitInBackground(id: String, capacity: Capacity, openPaths: Set<String>): Boolean = withActiveLease(id) { lease ->
        if (lease.accessMode == "files") return@withActiveLease false
        if (lease.projectPath !in openPaths) {
            lease.accessMode = "files"
            lease.semanticBlockReason = "BACKGROUND_PROJECT_NOT_OPEN"
            return@withActiveLease false
        }
        admit(id, capacity, alreadyOpen = true)
    }
    @Synchronized fun extendProbes(id: String, additions: List<String>): Lease = withActiveLease(id) { lease ->
        check(lease.projectPath !in configuring) { "PROJECT_CONFIGURATION_IN_PROGRESS" }
        val probes = (lease.probes + additions).distinct()
        require(probes.isNotEmpty() && probes.size <= 32) { "PROBE_LIMIT" }
        lease.probes = probes
        lease.copy()
    }

    @Synchronized fun lease(id: String): Lease = leases[id] ?: error("Unknown lease")
    @Synchronized fun admit(id: String, capacity: Capacity, alreadyOpen: Boolean = false): Boolean {
        val l = lease(id); val p = projects.getValue(l.projectPath)
        if (l.projectPath in configuring || l.accessMode == "files" || l.released || l.expiresAt <= clock() || p.state != "QUEUED") return false
        capacities[l.projectPath] = capacity
        if (!alreadyOpen) {
            fun blocked(reason: String, paths: List<String> = emptyList()): Boolean {
                queueBlocks[l.projectPath] = reason to paths
                return false
            }
            if (capacity.samplingError != null) return blocked(capacity.samplingError)
            if (capacity.ideaHeadroom < (4L shl 30)) return blocked("IDEA_MEMORY_HEADROOM")
            if (capacity.available < (8L shl 30)) return blocked("SYSTEM_MEMORY_LOW")
            val managed = projects.filterValues { it.managed }.keys.toList()
            if (managed.size >= maxManagedProjects && !p.managed) return blocked("MANAGED_PROJECT_LIMIT", managed)
            val starting = projects.filterValues { it.state in setOf("OPENING", "INDEXING") }.keys.toList()
            if (starting.size >= startupLimit(capacity)) return blocked("PROJECT_STARTUP_IN_PROGRESS", starting)
        }
        queueBlocks.remove(l.projectPath)
        p.managed = p.managed || !alreadyOpen; p.closeEligible = p.closeEligible || !alreadyOpen; p.state = "OPENING"; p.startedAt = clock()
        return true
    }
    @Synchronized fun update(id: String, readable: Boolean, indexed: Boolean, files: Map<String, String?>) {
        val p = projects.getValue(lease(id).projectPath)
        p.fileReadReady = readable; p.indexed = indexed; p.files = p.files + files
        p.state = if (!indexed) "INDEXING" else if (files.isNotEmpty() && files.values.all { it == null }) "READY" else "PARTIAL"
    }
    @Synchronized fun fail(id: String, reason: String) {
        val p = projects.getValue(lease(id).projectPath); p.state = "FAILED"; p.indexed = false
        p.files = lease(id).probes.associateWith { reason }
    }
    @Synchronized fun status(id: String, renew: Boolean = true): Status {
        val l = lease(id); val p = projects.getValue(l.projectPath)
        val expired = l.expiresAt <= clock()
        if (l.accessMode == "files") {
            if (renew && !expired && !l.released) l.expiresAt = clock() + 1_800_000
            return Status(id, l.projectPath, if (expired || l.released) "PARTIAL" else "FILES_READY",
                !expired && !l.released && l.fileAccessReady, false, l.probes.associateWith { l.semanticBlockReason ?: "SEMANTIC_NOT_REQUESTED" },
                0, expired, l.released, if (expired) "LEASE_EXPIRED" else if (l.released) "LEASE_RELEASED" else l.semanticBlockReason,
                null, emptyList(), accessMode = "files")
        }
        if (renew && !expired && !l.released) l.expiresAt = clock() + 1_800_000
        val files = l.probes.associateWith { if (l.projectPath in configuring) "PROJECT_CONFIGURATION_IN_PROGRESS" else if (p.files.containsKey(it)) p.files[it] else "NOT_ANALYZED" }
        val semantic = l.projectPath !in configuring && !expired && !l.released && p.fileReadReady && p.indexed && files.values.all { it == null }
        val unavailable = files.values.any { it != null && it !in setOf("INDEXING", "NOT_ANALYZED", "ANALYSIS_PENDING", "FILE_CHANGED_DURING_ANALYSIS", "DIAGNOSTIC_QUEUE_FULL", "PROJECT_CONFIGURATION_IN_PROGRESS") }
        val reason = when {
            expired -> "LEASE_EXPIRED"
            l.released -> "LEASE_RELEASED"
            p.state == "QUEUED" && clock() - l.createdAt > 60_000 -> "QUEUE_TIMEOUT"
            p.state in setOf("OPENING", "INDEXING") && clock() - p.startedAt > 600_000 -> "INDEX_TIMEOUT"
            unavailable -> "SEMANTIC_UNAVAILABLE"
            else -> null
        }
        val block = if (!expired && !l.released && p.state == "QUEUED") queueBlocks[l.projectPath] else null
        return Status(id, l.projectPath, if (expired || l.released) "PARTIAL" else if (l.projectPath in configuring) "CONFIGURING" else p.state,
                      p.fileReadReady, semantic, files, if (semantic || expired || l.released) 0 else if (unavailable || reason != null) 60_000 else 2_000, expired, l.released, reason, block?.first, block?.second ?: emptyList(), capacities[l.projectPath])
    }
    @Synchronized fun release(id: String): Boolean {
        val l = lease(id); l.released = true
        val idle = leases.values.none { it.projectPath == l.projectPath && !it.released && it.expiresAt > clock() }
        if (idle && projects.getValue(l.projectPath).idleSince == null) projects.getValue(l.projectPath).idleSince = clock()
        return idle
    }
    @Synchronized fun closeIfReleased(id: String, requireAllReleased: Boolean = false, pressure: Boolean = false, close: () -> Boolean): Boolean {
        val l = lease(id); val p = projects.getValue(l.projectPath)
        if (l.projectPath in configuring || !l.released || !p.managed || !p.closeEligible || p.state in setOf("OPENING", "INDEXING")) return false
        if (leases.values.any { it.projectPath == l.projectPath && !it.released && it.expiresAt > clock() }) return false
        if (requireAllReleased && leases.values.any { it.projectPath == l.projectPath && !it.released }) return false
        if (!pressure && idleReuseRemainingMs(l.projectPath) > 0) return false
        if (!close()) return false
        projects[l.projectPath] = ProjectState()
        return true
    }
    @Synchronized fun observeOpenProjects(openPaths: Set<String>, indexingPaths: Set<String> = openPaths) {
        projects.forEach { (path, state) ->
            // OPENING can be an in-flight open which is not visible to ProjectManager yet.
            if (path !in openPaths && state.state != "OPENING") {
                state.state = "QUEUED"; state.managed = false; state.closeEligible = false
                state.fileReadReady = false; state.indexed = false; state.files = emptyMap()
            } else if (path in openPaths && state.state != "OPENING") {
                if (path in indexingPaths) {
                    // Restored/already-open projects can enter indexing without admit().
                    // Start a fresh deadline on the transition; polling must not renew it.
                    if (state.state != "INDEXING") state.startedAt = clock()
                    state.state = "INDEXING"; state.indexed = false
                    state.files = state.files.mapValues { "INDEXING" }
                } else if (state.state == "INDEXING") {
                    // Smart mode releases admission only; it is not semantic evidence.
                    state.state = "PARTIAL"; state.indexed = true
                    state.files = state.files.mapValues { "NOT_ANALYZED" }
                }
            }
        }
    }
    /** Retry only explicit releases that could not close immediately. Never infer consent from expiry. */
    @Synchronized fun releasedCloseCandidates(): List<String> = projects.filter { (path, p) ->
        path !in configuring && p.managed && p.closeEligible && p.state !in setOf("OPENING", "INDEXING") &&
            leases.values.any { it.projectPath == path && it.released } &&
            leases.values.none { it.projectPath == path && !it.released }
    }.keys.map { path -> leases.values.last { it.projectPath == path && it.released }.id }
    private fun idleOwnership(path: String, now: Long): Boolean {
        val owners = leases.values.filter { it.projectPath == path }
        return owners.isNotEmpty() && owners.all { it.released || (it.expiresAt <= now && now - it.expiresAt >= 60_000L) }
    }
    /** This is a reuse delay, never evidence of permission to close a project. */
    @Synchronized fun idleReuseRemainingMs(path: String): Long {
        val p = projects[path] ?: return 0
        if (!p.managed || !p.closeEligible || !idleOwnership(path, clock())) return 0
        val since = p.idleSince ?: clock().also { p.idleSince = it }
        return (idleRetentionMs - (clock() - since).coerceAtLeast(0)).coerceAtLeast(0)
    }
    @Synchronized fun queuedSemanticLeases(): List<String> = leases.values.filter {
        !it.released && it.expiresAt > clock() && it.accessMode != "files" && projects[it.projectPath]?.state == "QUEUED"
    }.sortedBy { it.createdAt }.distinctBy { it.projectPath }.map { it.id }
    /** Same-process managed ownership only; restarted/manual projects retain their safety veto. */
    @Synchronized fun observeAndIdleCloseCandidates(openPaths: Set<String>, indexingPaths: Set<String>, pressure: Boolean = false): List<String> {
        observeOpenProjects(openPaths, indexingPaths)
        return idleCloseCandidates(pressure)
    }
    @Synchronized fun idleCloseCandidates(pressure: Boolean = false): List<String> {
        val now = clock()
        return projects.filter { (path, p) ->
            path !in configuring && p.managed && p.closeEligible && p.state !in setOf("OPENING", "INDEXING") && idleOwnership(path, now) &&
                (pressure || idleReuseRemainingMs(path) == 0L)
        }.keys.map { path -> leases.values.last { it.projectPath == path }.id }
    }
    @Synchronized fun closeIfIdle(id: String, pressure: Boolean = false, close: () -> Boolean): Boolean {
        val l = lease(id); val p = projects.getValue(l.projectPath)
        if (l.projectPath in configuring || !p.managed || !p.closeEligible || p.state in setOf("OPENING", "INDEXING") || !idleOwnership(l.projectPath, clock())) return false
        if (!pressure && idleReuseRemainingMs(l.projectPath) > 0) return false
        if (!close()) return false
        projects[l.projectPath] = ProjectState()
        return true
    }
    /** Explicit maintenance preview, separate from automatic ownership and expiry. */
    @Synchronized fun orphanReclaimFingerprint(path: String): String? {
        val p = projects[path] ?: return null
        if (path in configuring || !p.managed || p.state in setOf("OPENING", "INDEXING") || !idleOwnership(path, clock())) return null
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeUTF(path); out.writeUTF(p.state); out.writeBoolean(p.managed); out.writeBoolean(p.closeEligible)
            for (l in leases.values.filter { it.projectPath == path }.sortedBy { it.id }) {
                out.writeUTF(l.id); out.writeLong(l.createdAt); out.writeLong(l.expiresAt); out.writeBoolean(l.released)
            }
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    @Synchronized fun reclaimOrphan(path: String, fingerprint: String, close: () -> Boolean): Boolean {
        if (orphanReclaimFingerprint(path) != fingerprint) return false
        if (!close()) return false
        projects[path] = ProjectState()
        return true
    }
    @Synchronized fun projectsToClose(): List<String> = emptyList() // native IDE safety proof required
    /** Only forget old records of closed, unmanaged projects; never closes an IDE project. */
    @Synchronized fun pruneHistory(openPaths: Set<String>, pendingIds: Set<String>): Set<String> {
        val now = clock()
        val removable = leases.values.filter { l ->
            val p = projects[l.projectPath]
            val ttl = if (l.released && l.accessMode == "files") 1_800_000L else 86_400_000L
            l.id !in pendingIds && l.projectPath !in openPaths && p?.managed != true &&
                p?.state !in setOf("OPENING", "INDEXING") && (l.released || l.expiresAt <= now) &&
                now - maxOf(l.createdAt, l.expiresAt) > ttl
        }.map { it.id }.toSet()
        removable.forEach { leases.remove(it) }
        val retainedPaths = leases.values.map { it.projectPath }.toSet()
        val forget = projects.filter { (path, p) -> path !in retainedPaths && path !in openPaths &&
            !p.managed && p.state !in setOf("OPENING", "INDEXING") }.keys.toList()
        forget.forEach { projects.remove(it); queueBlocks.remove(it); capacities.remove(it) }
        return removable
    }
    @Synchronized fun snapshot() = Snapshot(leases.values.map { it.copy() }, projects.mapValues { it.value.copy() })
    @Synchronized fun restore(s: Snapshot) {
        leases.clear(); projects.clear(); queueBlocks.clear(); capacities.clear(); configuring.clear()
        s.leases.forEach { leases[it.id] = it.copy(expiresAt = 0, accessMode = normalizeAccessMode(it.accessMode as String?), fileAccessReady = false) }
        s.projects.forEach { (path, prior) -> projects[path] = ProjectState(state = "QUEUED", managed = prior.managed) }
    }
}
