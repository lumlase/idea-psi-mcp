package dev.lumlase.idea

fun main() {
    backgroundBindingTests()
    capabilitySelectionTests()
    semanticBudgetTests()
    worktreeReuseTests()
    demandLifecycleTests()
    optimizationTests()
    leaseFilesTests()
    // Stable scope/language failures must not turn into pending again on every poll.
    check(!shouldRefreshDiagnostics(true, listOf("File is outside project content roots or in an excluded directory"), 60_000))
    check(!shouldRefreshDiagnostics(true, listOf("UNSUPPORTED_LANGUAGE_ANALYSIS"), 60_000))
    check(!shouldRefreshDiagnostics(true, listOf(null), 60_000))
    check(shouldRefreshDiagnostics(false, listOf("UNSUPPORTED_LANGUAGE_ANALYSIS"), 0))
    check(shouldRefreshDiagnostics(true, listOf("TIMED_OUT"), 30_000))
    check(!shouldRefreshDiagnostics(true, listOf("TIMED_OUT"), 29_999))
    val mixed = mapOf("scope.java" to "UNSUPPORTED_OR_EXCLUDED", "slow.ts" to "TIMED_OUT", "ready.ts" to null)
    check(pendingDiagnosticReasons(true, mixed) == mixed + ("slow.ts" to "ANALYSIS_PENDING"))
    check(pendingDiagnosticReasons(false, mixed).values.all { it == "ANALYSIS_PENDING" })
    val fixture = java.nio.file.Files.createTempDirectory("capacity-cgroup-test")
    try {
        val proc = fixture.resolve("proc")
        val groups = fixture.resolve("cgroup")
        java.nio.file.Files.createDirectories(proc.resolve("self"))
        java.nio.file.Files.createDirectories(groups.resolve("user/session"))
        java.nio.file.Files.writeString(proc.resolve("self/cgroup"), "0::/user/session\n")
        java.nio.file.Files.writeString(proc.resolve("meminfo"), "MemAvailable: 67108864 kB\n")
        fun layer(path: String, high: String, max: String, used: Long) {
            val p = groups.resolve(path)
            java.nio.file.Files.writeString(p.resolve("memory.high"), high)
            java.nio.file.Files.writeString(p.resolve("memory.max"), max)
            java.nio.file.Files.writeString(p.resolve("memory.current"), used.toString())
        }
        // Linux cgroup root has no memory.current/high/max files.
        layer("user", (96L shl 30).toString(), (112L shl 30).toString(), 72L shl 30)
        layer("user/session", "max", "max", 10L shl 30)
        val capacity = sampleCapacity(proc, groups)
        check(capacity.available == 64L shl 30) { "cgroup max must not erase MemAvailable: $capacity" }
        check(capacity.ideaHeadroom == 24L shl 30) { "Parent budget must use parent usage: $capacity" }
        check(capacity.samplingError == null)
        check(capacity.limitingSource == groups.toAbsolutePath().resolve("user/memory.high").toString())
        layer("user/session", "max", (12L shl 30).toString(), 10L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 2L shl 30) // child hard limit wins
        layer("user/session", "max", "max", 10L shl 30)
        layer("user", "max", "max", 72L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 64L shl 30) // all unlimited
        layer("user", (70L shl 30).toString(), "max", 72L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) // over high is real pressure
        fun cache(inactive: Long, file: Long = inactive, shmem: Long = 0, dirty: Long = 0) {
            java.nio.file.Files.writeString(groups.resolve("user/memory.stat"), "inactive_file $inactive\nfile $file\nshmem $shmem\nfile_dirty $dirty\nfile_writeback 0\n")
            java.nio.file.Files.writeString(groups.resolve("user/memory.pressure"), "some avg10=0.00 avg60=0.00 avg300=0.00 total=100\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=90\n")
        }
        layer("user", (96L shl 30).toString(), (112L shl 30).toString(), 96L shl 30)
        cache(40L shl 30)
        val healthyCap = sampleCapacity(proc, groups)
        check(healthyCap.ideaHeadroom == 16L shl 30) { "Healthy page cache must not exhaust the soft budget" }
        check(healthyCap.cacheCreditBytes == 20L shl 30) { "Healthy cache credit must be reported: $healthyCap" }
        // Replay the incident: current/recent pressure is gone, but avg300 still remembers it.
        java.nio.file.Files.writeString(groups.resolve("user/memory.pressure"), "some avg10=0.00 avg60=0.00 avg300=1.59 total=100\nfull avg10=0.00 avg60=0.00 avg300=1.40 total=90\n")
        layer("user", (96L shl 30).toString(), (112L shl 30).toString(), 94L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 18L shl 30) {
            "Old pressure must not block healthy cache credit below memory.high"
        }
        java.nio.file.Files.writeString(groups.resolve("user/memory.pressure"), "some avg10=0.00 avg60=0.00 avg300=1.59 total=100\nfull avg10=0.00 avg60=1.01 avg300=1.40 total=90\n")
        check(sampleCapacity(proc, groups).ideaHeadroom == 2L shl 30) { "Recent real pressure must retain the soft gate" }
        java.nio.file.Files.writeString(groups.resolve("user/memory.pressure"), "some avg10=0.00 avg60=0.00 avg300=NaN total=100\nfull avg10=0.00 avg60=0.00 avg300=1.40 total=90\n")
        check(sampleCapacity(proc, groups).ideaHeadroom == 2L shl 30) { "Malformed long-window readings must stay conservative" }
        layer("user", (96L shl 30).toString(), (112L shl 30).toString(), 96L shl 30)
        cache(40L shl 30)
        layer("user/session", "max", (12L shl 30).toString(), 10L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 2L shl 30) { "Ancestor cache must not bypass a child hard limit" }
        layer("user/session", "max", "max", 10L shl 30)
        layer("user", (96L shl 30).toString(), (96L shl 30).toString(), 96L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) { "Hard limit must never receive cache credit" }
        layer("user", (96L shl 30).toString(), (112L shl 30).toString(), 96L shl 30)
        cache(40L shl 30, 40L shl 30, 40L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) { "tmpfs is not reclaimable file cache" }
        cache(40L shl 30, dirty = 40L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) { "Dirty pages cannot receive credit" }
        cache(8L shl 30)
        check(sampleCapacity(proc, groups).ideaHeadroom == 4L shl 30) { "Credit is capped at half the clean inactive cache" }
        java.nio.file.Files.writeString(groups.resolve("user/memory.pressure"), "some avg10=0.00 avg60=0.00 avg300=0.00 total=100\nfull avg10=2.00 avg60=0.00 avg300=0.00 total=90\n")
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) { "Real PSI stalls disable cache credit" }
        java.nio.file.Files.writeString(groups.resolve("user/memory.pressure"), "broken")
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) { "Malformed PSI remains conservative" }
        java.nio.file.Files.delete(groups.resolve("user/memory.pressure"))
        check(sampleCapacity(proc, groups).ideaHeadroom == 0L) { "Missing PSI remains conservative" }
        layer("user", "invalid", "max", 72L shl 30)
        val unreadable = sampleCapacity(proc, groups)
        check(unreadable.available == 64L shl 30)
        check(unreadable.samplingError == "CGROUP_CAPACITY_READ_FAILED")
        val guarded = LeaseEngine { 0L }
        val queued = guarded.acquire("/capacity", "test", listOf("x"))
        check(!guarded.admit(queued.id, unreadable))
        check(guarded.status(queued.id).queueReason == "CGROUP_CAPACITY_READ_FAILED")
        check(guarded.status(queued.id).capacity == unreadable)
        java.nio.file.Files.writeString(proc.resolve("meminfo"), "MemAvailable: invalid kB\n")
        check(sampleCapacity(proc, groups).samplingError == "MEMAVAILABLE_READ_FAILED")
    } finally { fixture.toFile().deleteRecursively() }

    processOutputTests()
    val dir = java.nio.file.Files.createTempDirectory("worktree-registry-test")
    try {
        val records = "worktree ${dir.resolve("gone")}\u0000prunable stale\u0000\u0000worktree $dir\u0000"
        check(registeredWorktreePaths(records) == setOf(dir.toRealPath()))
    } finally { java.nio.file.Files.delete(dir) }
    val sources = java.nio.file.Files.createTempDirectory("probe-source-roots")
    try {
        java.nio.file.Files.createDirectories(sources.resolve("service/src/main/java"))
        java.nio.file.Files.createDirectories(sources.resolve("service/src/test/java"))
        val selected = conventionalJavaRoots(sources, listOf("service/src/main/java/A.java", "service/src/test/java/ATest.java", "other/Foo.java", "../escape.java"))
        check(selected == mapOf(sources.resolve("service/src/main/java") to false, sources.resolve("service/src/test/java") to true))
        check(prepareJavaScaffold(sources, listOf("service/src/main/java/A.java")))
        check(java.nio.file.Files.isRegularFile(sources.resolve(".idea/agent-scaffold.json"))) { "Scaffold must persist ownership for safe Gradle handoff" }
        val ownedRoot = sources.resolve("service/src/main/java").toRealPath().toString()
        val manualRoot = sources.resolve("service/src/test/java").toRealPath().toString()
        val modulePath = sources.resolve(".idea/${sources.fileName}.iml").toString()
        check(scaffoldAdditionalRoots(sources, modulePath, mapOf(ownedRoot to false), mapOf(manualRoot to true)) == mapOf(manualRoot to true))
        check(scaffoldAdditionalRoots(sources, modulePath + "other", mapOf(ownedRoot to false), mapOf(manualRoot to true)).isEmpty())
        check(scaffoldAdditionalRoots(sources, modulePath, mapOf(ownedRoot to true), mapOf(manualRoot to true)).isEmpty())
        check(scaffoldAdditionalRoots(sources, modulePath, mapOf(ownedRoot to false, manualRoot to true), emptyMap()).isEmpty())
        val currentRoots = mapOf(ownedRoot to false, manualRoot to true)
        check(scaffoldHandoffRoots(sources, modulePath, currentRoots, emptyMap()).isEmpty()) // import not finished
        check(scaffoldHandoffRoots(sources, modulePath, currentRoots, mapOf(ownedRoot to true)).isEmpty()) // source kind changed
        check(scaffoldHandoffRoots(sources, modulePath, currentRoots, currentRoots) == setOf(ownedRoot)) // preserve manual root
        check(scaffoldHandoffRoots(sources, modulePath + "other", currentRoots, currentRoots).isEmpty())
        check(scaffoldHandoffRoots(sources, modulePath, mapOf(manualRoot to true), currentRoots).isEmpty()) // idempotent after handoff
        val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(sources.resolve(".idea/"+sources.fileName+".iml").toFile())
        check(xml.getElementsByTagName("sourceFolder").length == 1)
        check((xml.getElementsByTagName("content").item(0) as org.w3c.dom.Element).getAttribute("url") == "file://" + sources.toString())
        check(!prepareJavaScaffold(sources, listOf("service/src/test/java/ATest.java"))) // preserve configured projects
    } finally { sources.toFile().deleteRecursively() }
    var now = 0L
    val engine = LeaseEngine(2, 1) { now }
    val enough = Capacity(4L shl 30, 8L shl 30)
    val low = Capacity((4L shl 30) - 1, 8L shl 30)
    val a = engine.acquire("/repo/a", "alice", listOf("src/同名.kt"))
    check(engine.admit(a.id, low) == false)
    check(engine.status(a.id).state == "QUEUED")
    check(engine.admit(a.id, enough))
    val b = engine.acquire("/repo/b", "bob", listOf("src/同名.kt"))
    check(!engine.admit(b.id, enough))
    engine.update(a.id, true, false, mapOf("src/同名.kt" to "INDEXING"))
    check(!engine.status(a.id).semanticReady)
    engine.update(a.id, true, true, mapOf("src/同名.kt" to "EXCLUDED"))
    check(engine.status(a.id).state == "PARTIAL")
    check(engine.status(a.id).fallbackReason == "SEMANTIC_UNAVAILABLE")
    check(!engine.status(a.id).semanticReady)
    check(engine.admit(b.id, enough))
    engine.update(a.id, true, true, mapOf("src/同名.kt" to null))
    check(engine.status(a.id).semanticReady)
    val shared = engine.acquire("/repo/a", "carol", listOf("src/同名.kt"))
    check(engine.release(a.id) == false) // another owner keeps project
    check(!engine.admit(engine.acquire("/repo/c", "d", listOf("x")).id, enough))
    check(!engine.closeIfReleased(a.id) { error("Must not close another owner") })
    now = 31 * 60_000L
    check(!engine.status(shared.id).semanticReady) // expiration never claims readiness
    check(engine.projectsToClose().isEmpty()) // no implicit closing on expiry
    check(!engine.closeIfReleased(a.id) { false }) // native safety veto
    val restarted = LeaseEngine(2, 1) { now }
    restarted.restore(engine.snapshot())
    check(!restarted.status(shared.id).semanticReady)
    check(restarted.projectsToClose().isEmpty())
    check(!restarted.admit(restarted.acquire("/repo/d", "new", listOf("x")).id, enough))
    check(!restarted.closeIfReleased(a.id) { error("restart must preserve unknown ownership") })
    restarted.observeOpenProjects(emptySet())
    check(restarted.admit(restarted.acquire("/repo/e", "after-observation", listOf("x")).id, enough))
    // A project closed by the platform must not hold an indexing slot forever.
    val stale = LeaseEngine(2, 1) { now }
    val old = stale.acquire("/old", "old-agent", listOf("x"))
    check(stale.admit(old.id, enough))
    stale.update(old.id, true, false, mapOf("x" to "INDEXING"))
    stale.observeOpenProjects(emptySet())
    val next = stale.acquire("/next", "new-agent", listOf("x"))
    check(stale.admit(next.id, enough)) { "Closed indexing project blocks new worktree" }
    check(!stale.status(old.id).fileReadReady)
    check(!stale.status(old.id).semanticReady)
    val smart = LeaseEngine(2, 1) { now }
    val first = smart.acquire("/first", "agent", listOf("x"))
    check(smart.admit(first.id, enough))
    smart.observeOpenProjects(emptySet(), emptySet())
    check(smart.status(first.id).state == "OPENING") // don't lose in-flight reservations
    smart.update(first.id, true, false, mapOf("x" to "INDEXING"))
    smart.observeOpenProjects(setOf("/first"), emptySet())
    check(!smart.status(first.id).semanticReady)
    check(smart.admit(smart.acquire("/second", "agent", listOf("x")).id, enough))
    check(!smart.admit(smart.acquire("/third", "agent", listOf("x")).id, enough))
    // Deadlines must remain bounded even when clients renew the lease by polling.
    var deadlineClock = 0L
    val deadlines = LeaseEngine(2, 1) { deadlineClock }
    val queued = deadlines.acquire("/queue", "polling-client", listOf("A.java"))
    check(!deadlines.admit(queued.id, Capacity(8L shl 30, (8L shl 30) - 1)))
    deadlineClock = 60_000L
    check(deadlines.status(queued.id).fallbackReason == null)
    deadlineClock++
    check(deadlines.status(queued.id).fallbackReason == "QUEUE_TIMEOUT")
    check(deadlines.status(queued.id).retryAfterMs == 60_000L)
    check(!deadlines.status(queued.id).fileReadReady)
    check(deadlines.admit(queued.id, enough)) // recover with the same lease
    deadlineClock += 600_001L
    check(deadlines.status(queued.id).fallbackReason == "INDEX_TIMEOUT")
    deadlines.update(queued.id, true, true, mapOf("A.java" to null))
    check(deadlines.status(queued.id).semanticReady)
    deadlines.update(queued.id, true, true, mapOf("A.java" to "NATIVE_DIAGNOSTIC_INCOMPLETE"))
    check(!deadlines.status(queued.id).semanticReady)
    deadlines.update(queued.id, true, true, mapOf("A.java" to null))
    deadlineClock += 1_800_001L // exited client no longer renews its lease
    check(deadlines.status(queued.id).expired)
    check(deadlines.projectsToClose().isEmpty())
    check(!deadlines.closeIfReleased(queued.id) { error("Expiry is not release") })
    deadlines.release(queued.id)
    check(!deadlines.closeIfReleased(queued.id) { false }) // unsaved/manual/active-task veto
    check(deadlines.closeIfReleased(queued.id) { true })
    var restartClock = 10_000_000L
    val resumedIndex = LeaseEngine(2, 1) { restartClock }
    resumedIndex.restore(engine.snapshot())
    resumedIndex.observeOpenProjects(setOf("/repo/a"), setOf("/repo/a"))
    val resumedLease = resumedIndex.acquire("/repo/a", "restart-probe", listOf("A.java"))
    check(resumedIndex.status(resumedLease.id).fallbackReason != "INDEX_TIMEOUT") {
        "Fresh indexing after restart must not use epoch zero as its start time"
    }
    restartClock += 600_001L
    check(resumedIndex.status(resumedLease.id).fallbackReason == "INDEX_TIMEOUT")
    // A failed immediate close after explicit release must be safely retryable.
    val reclaim = LeaseEngine(2, 1) { 100L }
    val released = reclaim.acquire("/released", "done", listOf("x"))
    check(reclaim.admit(released.id, enough))
    reclaim.update(released.id, true, true, mapOf("x" to null))
    reclaim.release(released.id)
    check(!reclaim.closeIfReleased(released.id) { false })
    check(reclaim.releasedCloseCandidates() == listOf(released.id))
    val otherOwner = reclaim.acquire("/released", "new-owner", listOf("x"))
    check(reclaim.releasedCloseCandidates().isEmpty())
    reclaim.release(otherOwner.id)
    check(reclaim.releasedCloseCandidates().size == 1)
    check(reclaim.closeIfReleased(reclaim.releasedCloseCandidates().single()) { true })
    check(reclaim.releasedCloseCandidates().isEmpty())
    val retained = LeaseEngine(2, 1) { 100L }
    retained.restore(Snapshot(listOf(Lease("expired", "/retained", "gone", listOf("x"), 0, 0)),
        mapOf("/retained" to ProjectState(managed = true, closeEligible = true))))
    check(retained.releasedCloseCandidates().isEmpty()) { "Expiry/restart is not close authorization" }
    val blocked = retained.acquire("/waiting", "new", listOf("x"))
    check(!retained.admit(blocked.id, low))
    check(retained.status(blocked.id).queueReason == "IDEA_MEMORY_HEADROOM")
    check(!retained.admit(blocked.id, Capacity(8L shl 30, 1)))
    check(retained.status(blocked.id).queueReason == "SYSTEM_MEMORY_LOW")
    check(retained.admit(blocked.id, enough))
    check(retained.status(blocked.id).queueReason == null)
    val third = retained.acquire("/third", "new", listOf("x"))
    check(!retained.admit(third.id, enough))
    check(retained.status(third.id).queueReason == "MANAGED_PROJECT_LIMIT")
    check(retained.status(third.id).blockingProjects.toSet() == setOf("/retained", "/waiting"))
    val startup = LeaseEngine(2, 1) { 100L }
    val opening = startup.acquire("/opening", "first", listOf("x"))
    check(startup.admit(opening.id, enough))
    val waiting = startup.acquire("/waiting", "second", listOf("x"))
    check(!startup.admit(waiting.id, enough))
    check(startup.status(waiting.id).queueReason == "PROJECT_STARTUP_IN_PROGRESS")
    check(startup.status(waiting.id).blockingProjects == listOf("/opening"))
    // Current production defaults: twelve managed projects, two concurrent startups with sufficient memory.
    val parallelCapacity = Capacity(16L shl 30, 32L shl 30)
    val parallel = LeaseEngine { 100L }
    val slots = (1..13).map { parallel.acquire("/parallel/$it", "agent-$it", listOf("x")) }
    check(parallel.admit(slots[0].id, parallelCapacity))
    check(parallel.admit(slots[1].id, parallelCapacity)) { "Second startup should be admitted" }
    check(!parallel.admit(slots[2].id, parallelCapacity)) { "Third simultaneous startup must wait" }
    check(parallel.status(slots[2].id).queueReason == "PROJECT_STARTUP_IN_PROGRESS")
    parallel.update(slots[0].id, true, true, mapOf("x" to null))
    check(parallel.admit(slots[2].id, parallelCapacity))
    parallel.update(slots[1].id, true, true, mapOf("x" to null))
    parallel.update(slots[2].id, true, true, mapOf("x" to null))
    for (i in 3..11) {
        check(!parallel.admit(slots[i].id, low)) { "Higher concurrency must not bypass memory gate" }
        check(parallel.admit(slots[i].id, parallelCapacity))
        parallel.update(slots[i].id, true, true, mapOf("x" to null))
    }
    check(!parallel.admit(slots[12].id, parallelCapacity)) { "Thirteenth managed project must wait" }
    check(parallel.status(slots[12].id).queueReason == "MANAGED_PROJECT_LIMIT")
    check(parallel.status(slots[12].id).blockingProjects.size == 12)
    var historyClock = 0L
    val history = LeaseEngine { historyClock }
    val oldQueued = history.acquire("/closed-history", "old", listOf("x"))
    val managedHistory = history.acquire("/managed-history", "old", listOf("x"))
    check(history.admit(managedHistory.id, enough))
    history.update(managedHistory.id, true, true, mapOf("x" to null))
    val openHistory = history.acquire("/manual-history", "old", listOf("x"))
    val pendingHistory = history.acquire("/pending-history", "old", listOf("x"))
    historyClock = 2 * 86_400_000L
    val activeHistory = history.acquire("/active-history", "active", listOf("x"))
    check(history.pruneHistory(setOf("/manual-history"), setOf(pendingHistory.id)) == setOf(oldQueued.id))
    check(history.snapshot().leases.map { it.id }.toSet() == setOf(managedHistory.id, openHistory.id, pendingHistory.id, activeHistory.id))
    check("/closed-history" !in history.snapshot().projects)
    check(history.projectsToClose().isEmpty())
    check(history.pruneHistory(setOf("/manual-history"), setOf(pendingHistory.id)).isEmpty())
    var fileTtlClock = 0L
    val fileTtl = LeaseEngine { fileTtlClock }
    val releasedFileLease = fileTtl.acquire("/closed-file-history", "reader", listOf("x"), "files")
    fileTtl.release(releasedFileLease.id)
    val unreleasedFileLease = fileTtl.acquire("/unreleased-file-history", "reader", listOf("x"), "files")
    fileTtlClock = 3_600_001L
    check(fileTtl.pruneHistory(emptySet(), emptySet()) == setOf(releasedFileLease.id))
    check(unreleasedFileLease.id in fileTtl.snapshot().leases.map { it.id })
    // Expired ownership becomes a reclaim candidate only after a grace period and native proof.
    var idleClock = 100L
    val idle = LeaseEngine(1, 1) { idleClock }
    val abandoned = idle.acquire("/abandoned", "exited", listOf("x"))
    check(idle.admit(abandoned.id, enough))
    idle.update(abandoned.id, true, true, mapOf("x" to null))
    val replacement = idle.acquire("/replacement", "waiting", listOf("x"))
    check(!idle.admit(replacement.id, enough))
    idleClock = abandoned.expiresAt + 59_999L
    check(idle.idleCloseCandidates().isEmpty())
    idleClock++
    check(idle.idleCloseCandidates() == listOf(abandoned.id)) { "Expired idle project permanently holds capacity" }
    check(!idle.closeIfIdle(abandoned.id) { false }) // native safety veto preserves ownership
    check(idle.snapshot().projects.getValue("/abandoned").managed)
    val renewed = idle.acquire("/abandoned", "returned", listOf("x"))
    check(idle.idleCloseCandidates().isEmpty())
    check(!idle.closeIfIdle(abandoned.id) { error("A new lease must veto a previously selected candidate") })
    idle.release(renewed.id)
    check(idle.idleCloseCandidates().size == 1) // mixed explicit release and old expiry
    check(idle.closeIfIdle(abandoned.id) { true })
    check(idle.snapshot().leases.single { it.id == abandoned.id }.released == false) // expiry never impersonates release
    val freshReplacement = idle.acquire("/replacement", "waiting", listOf("x"))
    check(idle.admit(freshReplacement.id, enough)) { "Successful idle close must free the project slot" }
    check(idle.idleCloseCandidates().isEmpty())
    val uncertain = LeaseEngine { idleClock }
    uncertain.restore(Snapshot(listOf(abandoned.copy()), mapOf("/abandoned" to ProjectState(managed = true, closeEligible = true))))
    check(uncertain.idleCloseCandidates().isEmpty())
    check(!uncertain.closeIfIdle(abandoned.id) { error("Restart loses proof of automatic ownership") })
    val manualIdle = LeaseEngine { idleClock }
    val manualLease = manualIdle.acquire("/manual", "old", listOf("x"))
    check(manualIdle.admit(manualLease.id, enough, alreadyOpen = true))
    manualIdle.update(manualLease.id, true, true, mapOf("x" to null))
    idleClock = manualLease.expiresAt + 60_000L
    check(manualIdle.idleCloseCandidates().isEmpty())
    check(!manualIdle.closeIfIdle(manualLease.id) { error("Manual projects must remain open") })
    val indexingIdle = LeaseEngine { idleClock }
    val indexingLease = indexingIdle.acquire("/indexing", "old", listOf("x"))
    check(indexingIdle.admit(indexingLease.id, enough))
    idleClock = indexingLease.expiresAt + 60_000L
    check(indexingIdle.idleCloseCandidates().isEmpty())
    check(!indexingIdle.closeIfIdle(indexingLease.id) { error("Opening is in flight") })
    indexingIdle.update(indexingLease.id, true, false, mapOf("x" to "INDEXING"))
    check(indexingIdle.idleCloseCandidates().isEmpty())
    // Explicit maintenance can reclaim a restored managed project, never by expiry alone.
    val orphan = LeaseEngine { 10_000_000L }
    orphan.restore(Snapshot(listOf(Lease("orphan", "/orphan", "gone", listOf("x"), 100, 0)),
        mapOf("/orphan" to ProjectState(managed = true, closeEligible = true))))
    val fingerprint = orphan.orphanReclaimFingerprint("/orphan")
    check(fingerprint != null) { "Explicit orphan maintenance cannot preview a restored managed project" }
    check(orphan.orphanReclaimFingerprint("/unknown") == null)
    check(!orphan.reclaimOrphan("/orphan", "stale") { error("Unknown fingerprint must not close") })
    check(!orphan.reclaimOrphan("/orphan", fingerprint) { false }) // native veto
    check(orphan.snapshot().projects.getValue("/orphan").managed)
    val claimant = orphan.acquire("/orphan", "returned", listOf("x"))
    check(orphan.orphanReclaimFingerprint("/orphan") == null)
    check(!orphan.reclaimOrphan("/orphan", fingerprint) { error("New owner invalidates old preview") })
    orphan.release(claimant.id)
    val changed = orphan.orphanReclaimFingerprint("/orphan")
    check(changed != null && changed != fingerprint)
    check(!orphan.reclaimOrphan("/orphan", fingerprint) { error("Released new owner still invalidates old preview") })
    check(orphan.reclaimOrphan("/orphan", changed) { true })
    check(!orphan.snapshot().projects.getValue("/orphan").managed)
    check(!orphan.snapshot().leases.single { it.id == "orphan" }.released)
    check(orphan.orphanReclaimFingerprint("/orphan") == null)
    check(manualIdle.orphanReclaimFingerprint("/manual") == null)
    check(indexingIdle.orphanReclaimFingerprint("/indexing") == null)
    val barrier = CallBarrier()
    var closed = false
    barrier.enter("native-write")
    check(!barrier.ifIdle { closed = true })
    val finisher = Thread { barrier.leave("native-write") }; finisher.start(); finisher.join()
    check(barrier.ifIdle { closed = true }); check(closed)
    println("LeaseEngine lifecycle assertions PASS")
}
