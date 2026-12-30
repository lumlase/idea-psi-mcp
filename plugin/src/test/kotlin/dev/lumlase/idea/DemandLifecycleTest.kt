package dev.lumlase.idea

/** Public lifecycle contract: a file-only lease must never consume a project slot. */
fun demandLifecycleTests() {
    var now = 100L
    val engine = LeaseEngine(maxManagedProjects = 1, clock = { now })
    val capacity = Capacity(16L shl 30, 32L shl 30)
    val a = engine.acquire("/a", "owner", listOf("A.java"), "files")
    check(!engine.admit(a.id, capacity)) { "File-only access must not open a project" }
    engine.updateFileAccess(a.id, true)
    check(engine.status(a.id).state == "FILES_READY")
    check(engine.status(a.id).fileReadReady && !engine.status(a.id).semanticReady)
    val b = engine.acquire("/b", "other", listOf("B.java"))
    check(engine.admit(b.id, capacity)) { "File leases cannot consume semantic capacity" }
    engine.update(b.id, true, true, mapOf("B.java" to null))
    engine.requireSemantic(a.id)
    check(!engine.admit(a.id, capacity))
    check(engine.status(a.id).queueReason == "MANAGED_PROJECT_LIMIT")
    engine.release(b.id)
    check(engine.closeIfReleased(b.id) { true })
    check(engine.admit(a.id, capacity))
    engine.update(a.id, true, true, mapOf("A.java" to null))
    check(engine.status(a.id).semanticReady)
    val same = engine.acquire("/a", "reader", listOf("A.java"), "files")
    engine.updateFileAccess(same.id, true)
    check(!engine.status(same.id).semanticReady) { "An open project cannot turn file access into semantic proof" }
    engine.release(a.id)
    check(!engine.closeIfReleased(a.id) { error("Active reader must veto closure") })
    engine.release(same.id)
    check(engine.closeIfReleased(same.id) { true })
    check(runCatching { engine.requireSemantic(same.id) }.isFailure)
    val expired = engine.acquire("/expired", "reader", listOf("x"), "files")
    now += 1_800_001
    check(runCatching { engine.requireSemantic(expired.id) }.isFailure)
    check(runCatching { engine.withActiveLease(expired.id) { error("Expired lease must reject IO") } }.isFailure)
    val invalid = runCatching { engine.acquire("/bad", "owner", listOf("x"), "unknown") }
    check(invalid.isFailure)
    val restored = LeaseEngine(clock = { now })
    restored.restore(engine.snapshot())
    check(restored.status(expired.id).expired)
    // A rolling upgrade must accept persisted 0.1.32 leases without the new fields.
    val historical = com.google.gson.Gson().fromJson("""{"leases":[{"id":"old","projectPath":"/old","ownerId":"old-owner","probes":["Old.java"],"createdAt":1,"expiresAt":999999999,"released":false}],"projects":{}}""", Snapshot::class.java)
    val legacy = LeaseEngine(clock = { now })
    legacy.restore(historical)
    check(legacy.lease("old").accessMode == "semantic")
    println("DEMAND_LIFECYCLE_PASS")
}
