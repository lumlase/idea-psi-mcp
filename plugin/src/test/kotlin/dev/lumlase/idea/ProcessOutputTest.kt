package dev.lumlase.idea
fun processOutputTests() {
    val result = processOutput(listOf("python3", "-c", "import sys; sys.stdout.write('x'*1048576)"), 3000)
    check(result.length == 1048576) { "Child output must be drained without pipe deadlock" }
    check(processOutput(listOf("python3", "-c", "print('a'+chr(0)+'b', end='')")) == "a" + 0.toChar() + "b")
    fun failure(code: String, command: List<String>, timeout: Long = 3000) {
        val error = runCatching { processOutput(command, timeout) }.exceptionOrNull()
        check(error is RequestFailure && error.code == code) { "$code expected, got $error" }
    }
    failure("GIT_TIMEOUT", listOf("python3", "-c", "import time; time.sleep(5)"), 100)
    failure("NOT_GIT_WORKTREE", listOf("python3", "-c", "raise SystemExit(9)"))
    failure("GIT_OUTPUT_LIMIT", listOf("python3", "-c", "import sys; sys.stdout.write('x'*9437184)"))
    val timed = runCatching { processOutput(listOf("python3", "-c", "import time; print('secret-output', flush=True); time.sleep(5)"), 100) }.exceptionOrNull()
    check(timed is RequestFailure && timed.code == "GIT_TIMEOUT")
    check(timed.message.contains("elapsedMs=") && timed.message.contains("outputBytes=")) { "Timeout must identify elapsed time and byte count: $timed" }
    check(!timed.message.contains("secret-output")) { "Never expose child output or arbitrary command arguments" }
    check(timed.details["operation"] == "process")
    check(timed.details["timeoutMs"] == 100L)
    check((timed.details["elapsedMs"] as Long) >= 100L)
    val nonzero = runCatching { processOutput(listOf("python3", "-c", "print('hidden'); raise SystemExit(9)")) }.exceptionOrNull() as RequestFailure
    check(nonzero.details["exitCode"] == 9 && nonzero.details["outputBytes"] == 7L)
    check(!nonzero.message.contains("hidden"))
    val missing = runCatching { processOutput(listOf("/nonexistent/agent-idea-test-program")) }.exceptionOrNull()
    check(missing is RequestFailure && missing.code == "GIT_START_FAILED")
    println("Process output regression PASS: large output, NUL, timeout, nonzero, output limit")
}
