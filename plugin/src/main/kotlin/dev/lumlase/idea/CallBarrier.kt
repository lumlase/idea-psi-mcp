package dev.lumlase.idea
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.StampedLock

/** Stamps, unlike thread-owned locks, survive coroutine thread switches. */
class CallBarrier {
    private val lock = StampedLock()
    private val calls = ConcurrentHashMap<String, Long>()
    fun enter(key: String) { val stamp = lock.readLock(); check(calls.putIfAbsent(key, stamp) == null) }
    fun leave(key: String) { calls.remove(key)?.let { lock.unlockRead(it) } }
    fun ifIdle(action: () -> Unit): Boolean {
        val stamp = lock.tryWriteLock()
        if (stamp == 0L) return false
        try { action(); return true } finally { lock.unlockWrite(stamp) }
    }
}
