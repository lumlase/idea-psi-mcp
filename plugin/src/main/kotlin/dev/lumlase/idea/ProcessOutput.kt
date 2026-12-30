package dev.lumlase.idea

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong

internal class RequestFailure(val code: String, override val message: String, val retryable: Boolean = false,
                              val details: Map<String, Any?> = emptyMap()) : RuntimeException(message)

/** Drain while waiting. Diagnostics contain counts and approved Git metadata, never child output. */
internal fun processOutput(command: List<String>, timeoutMillis: Long = 15000): String {
    require(timeoutMillis > 0)
    val started = System.nanoTime()
    val bytes = AtomicLong()
    val git = command.size >= 4 && command[0] == "git" && command[1] == "-C"
    val operation = if (git && command.drop(3) in listOf(listOf("rev-parse", "--show-toplevel"),
            listOf("worktree", "list", "--porcelain", "-z"))) command.drop(3).joinToString(" ") else "process"
    fun failure(code: String, message: String, exitCode: Int? = null, retryable: Boolean = false): RequestFailure {
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val details = mapOf("projectRoot" to if (git) command[2] else null, "operation" to operation,
            "elapsedMs" to elapsed, "timeoutMs" to timeoutMillis, "exitCode" to exitCode, "outputBytes" to bytes.get())
        return RequestFailure(code, "$message (operation=$operation, elapsedMs=$elapsed, timeoutMs=$timeoutMillis, exitCode=$exitCode, outputBytes=${bytes.get()})", retryable, details)
    }
    val process = try { ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start() }
        catch (_: java.io.IOException) { throw failure("GIT_START_FAILED", "Could not start Git inspection") }
    val reader = FutureTask {
        val out = ByteArrayOutputStream()
        process.inputStream.use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                bytes.addAndGet(n.toLong())
                if (out.size() + n > 8 * 1024 * 1024) throw failure("GIT_OUTPUT_LIMIT", "Git output exceeded 8 MiB")
                out.write(buf, 0, n)
            }
        }
        out.toString(Charsets.UTF_8)
    }
    val thread = Thread(reader, "agent-idea-git-output").apply { isDaemon = true; start() }
    val deadline = started + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    try {
        while (!process.waitFor(25, TimeUnit.MILLISECONDS)) {
            if (reader.isDone) reader.get()
            if (System.nanoTime() >= deadline) throw failure("GIT_TIMEOUT", "Git inspection timed out", retryable = true)
        }
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw failure("GIT_TIMEOUT", "Git inspection timed out", process.exitValue(), true)
        val output = reader.get(remaining, TimeUnit.NANOSECONDS)
        if (process.exitValue() != 0) throw failure("NOT_GIT_WORKTREE", "Git inspection exited unsuccessfully", process.exitValue())
        return output.trim()
    } catch (e: java.util.concurrent.ExecutionException) {
        val cause = e.cause
        if (cause is RequestFailure) throw cause
        throw failure("GIT_READ_FAILED", "Could not read Git inspection output")
    } catch (_: java.util.concurrent.TimeoutException) {
        throw failure("GIT_TIMEOUT", "Git output timed out", retryable = true)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw failure("GIT_INTERRUPTED", "Git inspection interrupted", retryable = true)
    } finally {
        if (process.isAlive) process.destroyForcibly()
        runCatching { process.inputStream.close() }
        reader.cancel(true)
        try { thread.join(200) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }
}
