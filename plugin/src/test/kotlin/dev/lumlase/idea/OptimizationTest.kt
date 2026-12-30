package dev.lumlase.idea

import java.nio.file.Files
import kotlinx.coroutines.*

fun optimizationTests() = runBlocking {
    val graph = mapOf("app" to setOf("common"), "common" to setOf("base"), "base" to emptySet(), "unused" to emptySet())
    check(requiredAnalysisModules(setOf("app"), graph) == setOf("app", "common", "base"))
    check(requiredAnalysisModules(setOf("cycle"), mapOf("cycle" to setOf("cycle"))) == setOf("cycle"))
    check(runCatching { requiredAnalysisModules(setOf("missing"), graph) }.isFailure)

    val mutationEngine = LeaseEngine()
    val mutationLease = mutationEngine.acquire("/managed", "owner", listOf("Probe.java"))
    check(mutationEngine.admit(mutationLease.id, Capacity(16L shl 30, 32L shl 30)))
    mutationEngine.update(mutationLease.id, true, true, mapOf("Probe.java" to null))
    mutationEngine.beginConfiguration(mutationLease.id)
    check(!mutationEngine.status(mutationLease.id).semanticReady)
    check(mutationEngine.status(mutationLease.id).state == "CONFIGURING")
    check(runCatching { mutationEngine.acquire("/managed", "other", listOf("Probe.java")) }.isFailure)
    mutationEngine.release(mutationLease.id)
    check(!mutationEngine.closeIfReleased(mutationLease.id) { error("Cannot close during configuration") })
    mutationEngine.endConfiguration(mutationLease.id)
    check(mutationEngine.closeIfReleased(mutationLease.id) { true })
    var observedTime = 100L
    val observationEngine = LeaseEngine(clock = { observedTime })
    val observedLease = observationEngine.acquire("/observed", "observer", listOf("file"), "files")
    val expiry = observedLease.expiresAt
    observedTime += 10_000
    observationEngine.status(observedLease.id, renew = false)
    check(observationEngine.lease(observedLease.id).expiresAt == expiry)
    val directory = Files.createTempDirectory("idea-optimization")
    try {
        Files.writeString(directory.resolve("a.txt"), "alpha beta\n")
        Files.writeString(directory.resolve("b.txt"), "beta gamma\n")
        val engine = LeaseEngine()
        val lease = engine.acquire(directory.toString(), "owner", listOf("a.txt"), "files")
        engine.extendProbes(lease.id, listOf("b.txt"))
        check(engine.lease(lease.id).probes == listOf("a.txt", "b.txt"))
        val files = LeaseFiles(engine)
        val batch = files.readMany(lease.id, listOf("a.txt", "b.txt"))
        check((batch["files"] as List<*>).size == 2)
        val found = files.searchMany(lease.id, listOf("alpha", "gamma"), listOf("a.txt", "b.txt"))
        check((found["matches"] as List<*>).size == 2)
        check(runCatching { files.readMany(lease.id, listOf("undeclared.txt")) }.isFailure)
        engine.release(lease.id)
        check(runCatching { engine.extendProbes(lease.id, listOf("new.txt")) }.isFailure)
    } finally {
        directory.toFile().deleteRecursively()
    }
    val ownerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val transient = DiagnosticCoordinator<String>(ownerScope, cacheable = { it == "complete" })
    var transientExecutions = 0
    repeat(2) {
        check(transient.request("transient", "owner", coroutineContext) {
            transientExecutions++
            "pending"
        }!!.await() == "pending")
    }
    check(transientExecutions == 2)
    check(transient.metrics()["cached"] == 0)
    transient.dispose()
    val coordinator = DiagnosticCoordinator<String>(ownerScope, parallelism = 1, maximumPending = 2, cacheLimit = 2)
    try {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var executions = 0
        val first = coordinator.request("project/file/stamp1", "lease-1", coroutineContext) {
            executions++
            started.complete(Unit)
            finish.await()
            "complete"
        }!!
        started.await()
        val follower = coordinator.request("project/file/stamp1", "lease-2", coroutineContext) { error("Duplicate analysis") }!!
        coordinator.cancelLease("lease-1")
        finish.complete(Unit)
        check(follower.await() == "complete")
        check(executions == 1)
        check(first.await() == "complete")
        val cached = coordinator.request("project/file/stamp1", "lease-3", coroutineContext) { error("Cache missed") }!!
        check(cached.await() == "complete")
        check(coordinator.metrics()["cacheHits"] == 1L)
        val blocked = CompletableDeferred<Unit>()
        val running = coordinator.request("project/file/stamp2", "lease-4", coroutineContext) { blocked.await(); "new" }!!
        val waiting = coordinator.request("project/other/stamp1", "lease-5", coroutineContext) { "other" }!!
        check(coordinator.request("project/third/stamp1", "lease-6", coroutineContext) { "rejected" } == null)
        coordinator.cancelLease("lease-4")
        check(runCatching { running.await() }.isFailure)
        check(waiting.await() == "other")
        coordinator.cancelProject("project/")
        check(coordinator.metrics()["running"] == 0)
        println("OPTIMIZATION_BEHAVIOR_PASS")
    } finally {
        coordinator.dispose()
        ownerScope.cancel()
    }
}
