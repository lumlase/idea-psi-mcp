package dev.lumlase.idea

/** Dependencies absent from the imported model make unloading unsafe. */
fun requiredAnalysisModules(seeds: Set<String>, dependencies: Map<String, Set<String>>): Set<String> {
    require(seeds.isNotEmpty()) { "PROBE_MODULE_UNKNOWN" }
    val required = linkedSetOf<String>()
    val pending = ArrayDeque(seeds)
    while (pending.isNotEmpty()) {
        val name = pending.removeFirst()
        val children = dependencies[name] ?: error("MODULE_DEPENDENCY_UNKNOWN:$name")
        if (required.add(name)) pending.addAll(children)
    }
    return required
}
