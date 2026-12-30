package dev.lumlase.idea

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path

private val WS = Regex("\\s+")
private val DEFAULT_PROC = Path.of("/proc")
private val DEFAULT_CGROUPS = Path.of("/sys/fs/cgroup")

private fun sampleNonLinuxCapacity(): Capacity {
    val runtime = Runtime.getRuntime()
    val heapHeadroom = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
    val osAvailable = runCatching {
        val bean = ManagementFactory.getOperatingSystemMXBean()
        val method = bean.javaClass.methods.firstOrNull {
            (it.name == "getFreeMemorySize" || it.name == "getFreePhysicalMemorySize") && it.parameterCount == 0
        }
        (method?.invoke(bean) as? Number)?.toLong()?.takeIf { it >= 0L }
    }.getOrNull() ?: heapHeadroom
    val headroom = minOf(osAvailable, heapHeadroom)
    return Capacity(headroom, osAvailable, null, "OS_MXBEAN", 0L)
}

/** Current/recent PSI gates cache credit; the slow avg300 tail is validated but cannot keep a recovered host blocked. */
private fun softLimitCacheCredit(dir: Path, used: Long): Long = runCatching {
    val pressure = Files.readAllLines(dir.resolve("memory.pressure")).associate { line ->
        val columns = line.trim().split(WS)
        columns.first() to columns.drop(1).associate {
            val pair = it.split('=', limit = 2)
            require(pair.size == 2)
            pair[0] to pair[1]
        }
    }
    for ((kind, threshold) in listOf("some" to 5.0, "full" to 1.0)) {
        for (window in listOf("avg10", "avg60", "avg300")) {
            val value = pressure.getValue(kind).getValue(window).toDouble()
            require(value.isFinite() && value in 0.0..100.0)
            if (window != "avg300" && value >= threshold) return 0
        }
    }
    val stats = Files.readAllLines(dir.resolve("memory.stat")).associate { line ->
        val pair = line.trim().split(WS)
        require(pair.size == 2)
        pair[0] to pair[1].toLong().also { require(it >= 0) }
    }
    // tmpfs/shmem, active pages and dirty/writeback pages are never credited.
    val diskFile = (stats.getValue("file") - stats.getValue("shmem")).coerceAtLeast(0)
    val cleanInactive = (minOf(used, diskFile, stats.getValue("inactive_file")) -
        stats.getValue("file_dirty")).coerceAtLeast(0)
    (cleanInactive - stats.getValue("file_writeback")).coerceAtLeast(0) / 2
}.getOrDefault(0)

/** cgroup v2 limits apply at every ancestor, paired with that ancestor's usage (with JVM MXBean fallback on macOS/Windows). */
internal fun sampleCapacity(proc: Path = DEFAULT_PROC, cgroups: Path = DEFAULT_CGROUPS): Capacity {
    val isLinux = System.getProperty("os.name", "").lowercase().contains("linux")
    if (!isLinux && proc == DEFAULT_PROC && cgroups == DEFAULT_CGROUPS) {
        return sampleNonLinuxCapacity()
    }
    val available = runCatching {
        val row = Files.newBufferedReader(proc.resolve("meminfo")).useLines { lines ->
            lines.first { it.startsWith("MemAvailable:") }
        }.trim().split(WS)
        require(row.size == 3 && row[2] == "kB")
        Math.multiplyExact(row[1].toLong().also { require(it >= 0) }, 1024L)
    }.getOrElse { return Capacity(0, 0, "MEMAVAILABLE_READ_FAILED") }
    return runCatching {
        val group = Files.readAllLines(proc.resolve("self/cgroup")).single { it.startsWith("0::") }.removePrefix("0::")
        require(group.startsWith("/") && group.split('/').none { it == ".." })
        val root = cgroups.toAbsolutePath().normalize()
        var dir = root.resolve(group.removePrefix("/")).normalize()
        require(dir.startsWith(root))
        var headroom = available
        var limitingSource = "MemAvailable"
        var maxCacheCredit = 0L
        while (dir != root) {
            val used = Files.readString(dir.resolve("memory.current")).trim().toLong().also { require(it >= 0) }
            for (name in listOf("memory.high", "memory.max")) {
                val raw = Files.readString(dir.resolve(name)).trim()
                if (raw == "max") continue
                val limit = raw.toLong().also { require(it >= 0) }
                // Cache affects only the soft throttle boundary; the hard ceiling stays strict.
                val credit = if (name == "memory.high") softLimitCacheCredit(dir, used) else 0
                if (credit > maxCacheCredit) maxCacheCredit = credit
                val remaining = (limit - (used - credit)).coerceAtLeast(0)
                if (remaining < headroom) {
                    headroom = remaining
                    limitingSource = dir.resolve(name).toString()
                }
            }
            dir = dir.parent
        }
        Capacity(headroom, available, null, limitingSource, maxCacheCredit)
    }.getOrElse { Capacity(0, available, "CGROUP_CAPACITY_READ_FAILED") }
}
