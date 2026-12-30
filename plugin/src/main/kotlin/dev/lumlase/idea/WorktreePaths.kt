package dev.lumlase.idea

import java.nio.file.Path

internal fun canonicalPathOrNull(raw: String?): String? = raw?.let {
    runCatching { Path.of(it).toRealPath().toString() }
        .getOrElse { Path.of(raw).toAbsolutePath().normalize().toString() }
}

internal fun registeredWorktreePaths(porcelain: String): Set<Path> = porcelain.split('\u0000')
    .filter { it.startsWith("worktree ") }
    .mapNotNull { runCatching { Path.of(it.removePrefix("worktree ")).toRealPath() }.getOrNull() }.toSet()

/** No graph inference: select conventional source roots containing explicit probes. */
internal fun conventionalJavaRoots(root: Path, probes: List<String>): Map<Path, Boolean> {
    val result = linkedMapOf<Path, Boolean>()
    for (probe in probes) {
        val path = root.resolve(probe).normalize()
        if (!path.startsWith(root) || !probe.endsWith(".java")) continue
        var parent = path.parent
        while (parent != null && parent.startsWith(root) && parent != root) {
            val kind = parent.parent?.fileName?.toString()
            if (parent.fileName.toString() == "java" && kind in setOf("main", "test") && parent.parent?.parent?.fileName?.toString() == "src") {
                if (parent.toRealPath().startsWith(root.toRealPath())) result[parent] = kind == "test"
                break
            }
            parent = parent.parent
        }
    }
    return result
}

/** Prepare only new projects or the exact empty scaffold, before IDEA opens it. */
internal fun prepareJavaScaffold(root: Path, probes: List<String>): Boolean {
    val sources = conventionalJavaRoots(root, probes)
    if (sources.isEmpty()) return false
    val idea = root.resolve(".idea")
    val module = idea.resolve(root.fileName.toString() + ".iml")
    val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
    javax.xml.parsers.DocumentBuilderFactory::class.java.getMethod("setFeature", String::class.java, Boolean::class.javaPrimitiveType).invoke(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
    val builder = factory.newDocumentBuilder()
    val existed = java.nio.file.Files.exists(idea)
    if (existed) {
        if (!java.nio.file.Files.isRegularFile(module) || java.nio.file.Files.exists(idea.resolve("gradle.xml"))) return false
        val modules = idea.resolve("modules.xml")
        if (!java.nio.file.Files.isRegularFile(modules)) return false
        if (builder.parse(modules.toFile()).getElementsByTagName("module").length != 1) return false
    }
    val doc = if (existed) builder.parse(module.toFile()) else builder.newDocument().also {
        val m = it.createElement("module"); m.setAttribute("type", "JAVA_MODULE"); m.setAttribute("version", "4"); it.appendChild(m)
        val c = it.createElement("component"); c.setAttribute("name", "NewModuleRootManager"); c.setAttribute("inherit-compiler-output", "true"); m.appendChild(c)
        val content = it.createElement("content"); content.setAttribute("url", "file://" + root.toString()); c.appendChild(content)
        for (type in listOf("inheritedJdk", "sourceFolder")) { val e = it.createElement("orderEntry"); e.setAttribute("type", type); c.appendChild(e) }
    }
    val contents = doc.getElementsByTagName("content")
    if (contents.length != 1 || doc.getElementsByTagName("sourceFolder").length != 0 || doc.getElementsByTagName("excludeFolder").length != 0) return false
    val content = contents.item(0) as org.w3c.dom.Element
    if (content.getAttribute("url") !in setOf("file://\$MODULE_DIR\$", "file://\$PROJECT_DIR\$", "file://" + root.toString())) return false
    content.setAttribute("url", "file://" + root.toString())
    for ((source, test) in sources) {
        val e = doc.createElement("sourceFolder"); e.setAttribute("url", "file://" + source.toString()); e.setAttribute("isTestSource", test.toString()); content.appendChild(e)
    }
    val exclude = doc.createElement("excludeFolder"); exclude.setAttribute("url", "file://" + idea.toString()); content.appendChild(exclude)
    if (!existed) java.nio.file.Files.createDirectory(idea)
    if (existed) java.nio.file.Files.copy(module, module.resolveSibling(module.fileName.toString()+".agent-before"), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
    val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer()
    transformer.transform(javax.xml.transform.dom.DOMSource(doc), javax.xml.transform.stream.StreamResult(module.toFile()))
    if (!existed) {
        val d = builder.newDocument(); val project = d.createElement("project"); project.setAttribute("version", "4"); d.appendChild(project)
        val c = d.createElement("component"); c.setAttribute("name", "ProjectModuleManager"); project.appendChild(c)
        val ms = d.createElement("modules"); c.appendChild(ms); val m = d.createElement("module"); ms.appendChild(m)
        m.setAttribute("fileurl", "file://\$PROJECT_DIR\$/.idea/"+module.fileName); m.setAttribute("filepath", "\$PROJECT_DIR\$/.idea/"+module.fileName)
        transformer.transform(javax.xml.transform.dom.DOMSource(d), javax.xml.transform.stream.StreamResult(idea.resolve("modules.xml").toFile()))
    }
    java.nio.file.Files.writeString(idea.resolve("agent-scaffold.json"), com.google.gson.Gson().toJson(
        ScaffoldOwnership(root.toRealPath().toString(), module.toAbsolutePath().normalize().toString(), sources.mapKeys { it.key.toRealPath().toString() })
    ))
    return true
}

internal data class ScaffoldOwnership(val projectPath: String, val modulePath: String, val sources: Map<String, Boolean>)

/** Add explicit probe roots only while the entire module is still our unchanged scaffold. */
internal fun scaffoldAdditionalRoots(root: Path, modulePath: String, current: Map<String, Boolean>, requested: Map<String, Boolean>): Map<String, Boolean> = runCatching {
    val canonical = root.toRealPath()
    val marker = root.resolve(".idea/agent-scaffold.json")
    if (!java.nio.file.Files.isRegularFile(marker) || java.nio.file.Files.isSymbolicLink(marker)) return@runCatching emptyMap<String, Boolean>()
    val owned = com.google.gson.Gson().fromJson(java.nio.file.Files.readString(marker), ScaffoldOwnership::class.java)
    if (owned.projectPath != canonical.toString() || owned.modulePath != modulePath ||
        Path.of(modulePath).normalize() != root.resolve(".idea/${root.fileName}.iml") || current != owned.sources) return@runCatching emptyMap<String, Boolean>()
    if ((current.keys + requested.keys).any { Path.of(it).toRealPath().let { p -> !p.startsWith(canonical) || p.toString() != it } }) return@runCatching emptyMap<String, Boolean>()
    requested.filterKeys { it !in current }
}.getOrDefault(emptyMap())

/** Remove only roots this extension created, after Gradle owns the same path and source kind. */
internal fun scaffoldHandoffRoots(root: Path, modulePath: String, current: Map<String, Boolean>, imported: Map<String, Boolean>): Set<String> = runCatching {
    val marker = root.resolve(".idea/agent-scaffold.json")
    if (!java.nio.file.Files.isRegularFile(marker) || java.nio.file.Files.isSymbolicLink(marker)) return@runCatching emptySet<String>()
    val owned = com.google.gson.Gson().fromJson(java.nio.file.Files.readString(marker), ScaffoldOwnership::class.java)
    if (owned.projectPath != root.toRealPath().toString() || owned.modulePath != modulePath ||
        Path.of(modulePath).normalize() != root.resolve(".idea/${root.fileName}.iml")) return@runCatching emptySet<String>()
    owned.sources.filter { (path, test) ->
        Path.of(path).toRealPath().startsWith(root.toRealPath()) && current[path] == test && imported[path] == test
    }.keys
}.getOrDefault(emptySet())
