package dev.lumlase.idea

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong

/** Shared result budget across every query phase; duplicate sites consume no additional capacity. */
class BoundedSemanticResults<T>(private val limit: Int, private val timeoutMs: Int,
                                private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    init { require(limit in 1..100 && timeoutMs in 1..10_000) { "INVALID_QUERY_BUDGET" } }
    private val started = clock()
    private val rows = linkedMapOf<String, T>()
    var reason: String? = null
        private set
    val truncated get() = reason != null
    fun offer(key: String, value: T): Boolean {
        if (clock() - started >= timeoutMs) { reason = "TIME_BUDGET"; return false }
        if (key in rows) return true
        if (rows.size >= limit) { reason = "RESULT_LIMIT"; return false }
        rows[key] = value
        return true
    }
    fun values(): List<T> = rows.values.toList()
}

/** Coalesces concurrent identical read-only executions under a single inflight computation. */
class SingleFlight<K : Any, V> {
    private val inflight = ConcurrentHashMap<K, CompletableFuture<V>>()
    private val coalesced = AtomicLong()

    fun execute(key: K, supplier: () -> V): Pair<V, Boolean> {
        val created = CompletableFuture<V>()
        val existing = inflight.putIfAbsent(key, created)
        if (existing != null) {
            coalesced.incrementAndGet()
            val value = try {
                existing.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
            return value to true
        }
        return try {
            val value = supplier()
            created.complete(value)
            value to false
        } catch (t: Throwable) {
            created.completeExceptionally(t)
            throw t
        } finally {
            inflight.remove(key, created)
        }
    }

    fun coalescedHits(): Long = coalesced.get()
}
