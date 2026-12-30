package dev.lumlase.idea

fun worktreeReuseTests() {
    val engine = LeaseEngine()
    val low = Capacity(6L shl 30, 32L shl 30)
    check(!needsIdleMemoryReclaim(low)) { "Reduced startup concurrency alone must not discard warm projects" }
    check(needsIdleMemoryReclaim(Capacity((4L shl 30) - 1, 32L shl 30)))
    check(needsIdleMemoryReclaim(Capacity(16L shl 30, (8L shl 30) - 1)))
    check(!needsIdleMemoryReclaim(Capacity(0, 0, "SAMPLING_FAILED")))
    val first = engine.acquire("/first", "first", listOf("Probe.java"))
    val second = engine.acquire("/second", "second", listOf("Probe.java"))
    check(engine.admit(first.id, low))
    check(!engine.admit(second.id, low)) { "Low headroom must serialize cold project indexing" }
    check(engine.status(second.id).queueReason == "PROJECT_STARTUP_IN_PROGRESS")
    engine.update(first.id, true, true, mapOf("Probe.java" to null))
    check(engine.admit(second.id, low))
    var now = 100L
    val warm = LeaseEngine(idleRetentionMs = 120_000, clock = { now })
    val ready = warm.acquire("/warm", "owner", listOf("Probe.java"))
    check(warm.admit(ready.id, Capacity(16L shl 30, 32L shl 30)))
    warm.update(ready.id, true, true, mapOf("Probe.java" to null))
    warm.release(ready.id)
    var closes = 0
    check(!warm.closeIfReleased(ready.id) { closes++; true }) { "Release must retain a reusable project" }
    check(closes == 0)
    check(warm.idleCloseCandidates().isEmpty())
    now += 119_999
    warm.release(ready.id) // Repeated release cannot restart the retention clock.
    check(warm.idleCloseCandidates().isEmpty())
    val reader = warm.acquire("/warm", "reader", listOf("Probe.java"), "files")
    now += 2
    check(!warm.closeIfIdle(ready.id) { error("New file lease must protect a warm project") })
    warm.release(reader.id)
    now += 120_000
    check(warm.idleCloseCandidates() == listOf(reader.id))
    check(warm.closeIfIdle(reader.id) { true })
    val pressure = warm.acquire("/pressure", "owner", listOf("Probe.java"))
    check(warm.admit(pressure.id, Capacity(16L shl 30, 32L shl 30)))
    warm.update(pressure.id, true, true, mapOf("Probe.java" to null))
    check(warm.queuedSemanticLeases().isEmpty())
    warm.release(pressure.id)
    check(warm.idleReuseRemainingMs("/pressure") == 120_000L)
    check(warm.idleCloseCandidates(pressure = true) == listOf(pressure.id))
    check(!warm.closeIfIdle(pressure.id, pressure = true) { false }) // Native veto still wins.
    val hot = warm.acquire("/pressure", "returned", listOf("Probe.java"))
    check(warm.status(hot.id).semanticReady) // Same project state, no new open or index.
    check(!warm.admit(hot.id, low))
    check(!warm.closeIfIdle(pressure.id, pressure = true) { error("Pressure cannot evict an active owner") })
    warm.release(hot.id)
    check(warm.closeIfIdle(hot.id, pressure = true) { true })
    val expired = warm.acquire("/expired", "owner", listOf("Probe.java"))
    check(warm.admit(expired.id, Capacity(16L shl 30, 32L shl 30)))
    warm.update(expired.id, true, true, mapOf("Probe.java" to null))
    now = expired.expiresAt + 59_999
    check(!warm.closeIfIdle(expired.id, pressure = true) { error("Expiry grace still applies") })
    now++
    check(warm.idleCloseCandidates().isEmpty())
    check(warm.closeIfIdle(expired.id, pressure = true) { true })
    val manual = warm.acquire("/manual", "owner", listOf("Probe.java"))
    check(warm.admit(manual.id, low, alreadyOpen = true))
    warm.update(manual.id, true, true, mapOf("Probe.java" to null))
    warm.release(manual.id)
    check(!warm.closeIfIdle(manual.id, pressure = true) { error("Manual projects stay protected") })
    val queued = warm.acquire("/queued", "owner", listOf("Probe.java"))
    check(warm.queuedSemanticLeases() == listOf(queued.id))
    warm.release(queued.id)
    check(warm.queuedSemanticLeases().isEmpty())
    check(engine.startupLimit(Capacity(16L shl 30, 32L shl 30)) == 2)
    check(engine.startupLimit(Capacity(16L shl 30, 12L shl 30)) == 1)
    val abandoned = warm.acquire("/indexing-release", "owner", listOf("Probe.java"))
    check(warm.admit(abandoned.id, Capacity(16L shl 30, 32L shl 30)))
    warm.update(abandoned.id, true, false, mapOf("Probe.java" to "INDEXING"))
    warm.release(abandoned.id)
    now += 120_000
    check(warm.observeAndIdleCloseCandidates(setOf("/indexing-release"), emptySet()) == listOf(abandoned.id)) {
        "Maintenance must observe indexing completion even when no lease is polling"
    }
    check(warm.closeIfIdle(abandoned.id) { true })
    println("WORKTREE_REUSE_PASS")
}
