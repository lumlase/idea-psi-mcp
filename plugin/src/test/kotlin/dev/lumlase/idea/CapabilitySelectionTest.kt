package dev.lumlase.idea

fun capabilitySelectionTests() {
    val names = listOf("read_file", "xdebug_get_stack", "jvm_debug_get_thread_dump", "read_file")
    check(selectCapabilityNames(names, null, "DEBUG") == listOf("jvm_debug_get_thread_dump", "xdebug_get_stack"))
    check(selectCapabilityNames(names, "read_file", null) == listOf("read_file"))
    check(selectCapabilityNames(names, null, "missing").isEmpty())
    check(runCatching { selectCapabilityNames(names, "read_file", "read") }.isFailure)
    check(runCatching { selectCapabilityNames(names, null, " ") }.isFailure)
    check(runCatching { selectCapabilityNames(names, null, "a".repeat(81)) }.isFailure)
    check(runCatching { selectCapabilityNames(names, "missing", null) }.isFailure)
    println("CAPABILITY_SELECTION_PASS")
}
