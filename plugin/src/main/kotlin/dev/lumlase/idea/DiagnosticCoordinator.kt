package dev.lumlase.idea

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/** Shares identical analysis while bounding work, cache retention, and owner lifetimes. */
@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticCoordinator<T>(
    private val scope: CoroutineScope,
    private val parallelism: Int = 2,
    private val maximumPending: Int = 64,
    private val cacheLimit: Int = 128,
    private val cacheTtlMs: Long = 30_000,
    private val cacheable: (T) -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Work<T>(val owners: MutableSet<String>, val result: Deferred<T>)
    private data class Cached<T>(val value: T, val expiresAt: Long)

    private val lock = Any()
    private val permits = Semaphore(parallelism)
    private val work = linkedMapOf<String, Work<T>>()
    private val cache = LinkedHashMap<String, Cached<T>>(16, 0.75f, true)
    private val running = AtomicInteger()
    private val executions = AtomicLong()
    private val coalesced = AtomicLong()
    private val cacheHits = AtomicLong()
    private val rejected = AtomicLong()
    private val cancelled = AtomicLong()
    private var disposed = false

    init {
        require(parallelism > 0 && maximumPending >= parallelism && cacheLimit > 0)
    }

    fun request(key: String, owner: String, context: CoroutineContext, producer: suspend () -> T): Deferred<T>? =
        synchronized(lock) {
            check(!disposed) { "DIAGNOSTIC_SERVICE_DISPOSED" }
            pruneCache()
            cache[key]?.let {
                cacheHits.incrementAndGet()
                return@synchronized CompletableDeferred(it.value)
            }
            work[key]?.let {
                it.owners.add(owner)
                coalesced.incrementAndGet()
                return@synchronized it.result
            }
            if (work.size >= maximumPending) {
                rejected.incrementAndGet()
                return@synchronized null
            }
            val result = scope.async(context.minusKey(Job), start = CoroutineStart.LAZY) {
                permits.withPermit {
                    running.incrementAndGet()
                    executions.incrementAndGet()
                    try {
                        withTimeout(45_000) { producer() }
                    } finally {
                        running.decrementAndGet()
                    }
                }
            }
            work[key] = Work(mutableSetOf(owner), result)
            result.invokeOnCompletion { failure ->
                synchronized(lock) {
                    if (work[key]?.result === result) work.remove(key)
                    if (failure == null && !disposed && cacheable(result.getCompleted())) {
                        cache[key] = Cached(result.getCompleted(), clock() + cacheTtlMs)
                        pruneCache()
                    }
                    if (failure is CancellationException) cancelled.incrementAndGet()
                }
            }
            result.start()
            result
        }

    fun cancelLease(owner: String) = synchronized(lock) {
        work.values.toList().forEach { item ->
            if (item.owners.remove(owner) && item.owners.isEmpty()) item.result.cancel()
        }
    }

    fun cancelProject(prefix: String) = synchronized(lock) {
        cache.keys.removeAll { it.startsWith(prefix) }
        work.filterKeys { it.startsWith(prefix) }.values.toList().forEach { it.result.cancel() }
    }

    fun metrics(): Map<String, Any> = synchronized(lock) {
        pruneCache()
        mapOf(
            "running" to running.get(),
            "pending" to work.size,
            "cached" to cache.size,
            "parallelism" to parallelism,
            "maximumPending" to maximumPending,
            "executions" to executions.get(),
            "coalesced" to coalesced.get(),
            "cacheHits" to cacheHits.get(),
            "rejected" to rejected.get(),
            "cancelled" to cancelled.get(),
        )
    }

    fun dispose() = synchronized(lock) {
        disposed = true
        cache.clear()
        work.values.toList().forEach { it.result.cancel() }
    }

    private fun pruneCache() {
        val now = clock()
        cache.entries.removeAll { it.value.expiresAt <= now }
        while (cache.size > cacheLimit) cache.remove(cache.keys.first())
    }
}

data class DiagnosticEvidence(val reason: String?, val problems: com.google.gson.JsonElement?)
