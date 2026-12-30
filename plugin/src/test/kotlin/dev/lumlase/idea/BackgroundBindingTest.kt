package dev.lumlase.idea

/** Public admission result must forbid new UI projects while retaining file IO. */
fun backgroundBindingTests() {
    var now = 100L
    val e = LeaseEngine(clock = { now })
    val budget = Capacity(16L shl 30, 32L shl 30)
    val l = e.acquire("/new", "owner", listOf("A.java"), "semantic")
    e.updateFileAccess(l.id, true)
    check(!e.admitInBackground(l.id, budget, setOf("/human")))
    check(e.status(l.id).let { it.fileReadReady && !it.semanticReady && it.accessMode == "files" && it.fallbackReason == "BACKGROUND_PROJECT_NOT_OPEN" })
    check(e.snapshot().projects.values.none { it.managed }) { "Blocked project must not consume a managed seat" }
    e.withActiveLease(l.id) { check(it.fileAccessReady) }
    e.requireSemantic(l.id)
    check(e.admitInBackground(l.id, budget, setOf("/human", "/new")))
    e.update(l.id, true, true, mapOf("A.java" to null))
    check(e.status(l.id).semanticReady && e.status(l.id).fallbackReason == null)
    check(!e.snapshot().projects.getValue("/new").managed) { "Human-opened project cannot become managed" }
    // Releasing an agent lease never closes the user's project.
    e.release(l.id)
    check(!e.closeIfReleased(l.id) { error("Must not close a human project") })
    val expired = e.acquire("/expired", "old", listOf("X.java"), "semantic")
    now += 1_800_001
    check(runCatching { e.admitInBackground(expired.id, budget, emptySet()) }.isFailure)
    println("BACKGROUND_BINDING_PASS")
}
