package dev.lumlase.idea

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

fun semanticBudgetTests() {
    var now = 0L
    val results = BoundedSemanticResults<String>(2, 100) { now }
    check(results.offer("one", "first"))
    check(results.offer("one", "duplicate"))
    check(results.values() == listOf("first"))
    check(results.offer("two", "second"))
    check(!results.truncated)
    check(!results.offer("three", "third"))
    check(results.reason == "RESULT_LIMIT")
    check(results.values() == listOf("first", "second"))
    val timed = BoundedSemanticResults<String>(2, 100) { now }
    now = 100
    check(!timed.offer("late", "late"))
    check(timed.reason == "TIME_BUDGET")
    check(runCatching { BoundedSemanticResults<String>(101, 100) }.isFailure)
    check(runCatching { BoundedSemanticResults<String>(1, 0) }.isFailure)

    // SingleFlight deduplicates concurrent identical calls and recovers cleanly on errors
    val flight = SingleFlight<String, String>()
    val pool = Executors.newFixedThreadPool(4)
    try {
        val runs = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val futures = (1..4).map {
            pool.submit(Callable {
                flight.execute("shared-key") {
                    if (runs.incrementAndGet() == 1) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    "shared-result"
                }
            })
        }
        check(entered.await(5, TimeUnit.SECONDS))
        Thread.sleep(30)
        release.countDown()
        val outcomes = futures.map { it.get(5, TimeUnit.SECONDS) }
        check(runs.get() == 1)
        check(outcomes.all { it.first == "shared-result" })
        check(outcomes.count { !it.second } == 1)
        check(outcomes.count { it.second } == 3)
        check(flight.coalescedHits() == 3L)

        // Independent key does not block and failed execution allows immediate retry
        val err = runCatching {
            flight.execute("err-key") { throw IllegalStateException("boom") }
        }.exceptionOrNull()
        check(err is IllegalStateException && err.message == "boom")
        val retry = flight.execute("err-key") { "recovered" }
        check(retry == ("recovered" to false))
    } finally {
        pool.shutdownNow()
    }
    println("SEMANTIC_BUDGET_PASS")
}
