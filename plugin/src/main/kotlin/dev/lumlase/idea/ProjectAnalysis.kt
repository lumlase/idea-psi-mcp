package dev.lumlase.idea

import com.google.gson.GsonBuilder
import com.intellij.configurationStore.saveSettings
import com.intellij.execution.ExecutionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VfsUtilCore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID

/** Explicit, fingerprinted IDE-model changes for one exclusively leased managed project. */
class ProjectAnalysis {
    private data class ModuleRow(
        val name: String,
        val dependencies: List<String>,
        val roots: List<String>,
        val sourceRoots: List<String>,
        val exclusions: List<String>,
        val loaded: Boolean,
    )

    private data class Plan(
        val project: Project,
        val lease: Lease,
        val view: Map<String, Any>,
        val unloaded: List<String>,
        val exclusions: Map<String, List<String>>,
    )

    private val gson = GsonBuilder().serializeNulls().create()
    private val generatedNames = listOf("build", "target", "node_modules", "dist", "coverage", ".gradle", ".nuxt", ".output", ".artifacts")

    fun configure(leaseId: String, preview: Boolean, expectedFingerprint: String?): Map<String, Any?> {
        val before = inspect(leaseId)
        if (preview) return mapOf("ok" to true, "preview" to true, "plan" to before.view)
        check(before.view["canApply"] == true) { "ANALYSIS_CONFIGURATION_BLOCKED" }
        check(expectedFingerprint == before.view["fingerprint"]) { "STALE_ANALYSIS_PLAN" }
        var backup: Path? = null
        var mutationStarted = false
        var result: Map<String, Any?>? = null
        val idle = ProjectSafety.barrier.ifIdle {
            AgentIdeaToolset.engine.beginConfiguration(leaseId)
            try {
                val checked = inspect(leaseId)
                check(checked.view["fingerprint"] == expectedFingerprint) { "STALE_ANALYSIS_PLAN" }
                assertWritable(checked.lease, checked.project)
                val manager = ModuleManager.getInstance(checked.project)
                val currentUnloaded = manager.unloadedModuleDescriptions.map { it.name }.sorted()
                val changes = currentUnloaded != checked.unloaded || checked.exclusions.isNotEmpty()
                if (!changes) {
                    result = mapOf("ok" to true, "changed" to false, "plan" to checked.view)
                } else {
                    backup = backupMetadata(Path.of(checked.lease.projectPath))
                    mutationStarted = true
                    if (currentUnloaded != checked.unloaded) {
                        runBlocking { manager.setUnloadedModules(checked.unloaded) }
                    }
                    for ((moduleName, directories) in checked.exclusions) {
                        assertWritable(checked.lease, checked.project)
                        ApplicationManager.getApplication().invokeAndWait {
                            val module = manager.findModuleByName(moduleName) ?: error("MODULE_MODEL_CHANGED")
                            ModuleRootModificationUtil.updateModel(module) { model ->
                                for (directory in directories) {
                                    val path = Path.of(directory)
                                    val entry = model.contentEntries.singleOrNull { content ->
                                        path.startsWith(Path.of(VfsUtilCore.urlToPath(content.url)))
                                    } ?: error("CONTENT_MODEL_CHANGED")
                                    check(entry.sourceFolders.none { source ->
                                        val root = Path.of(VfsUtilCore.urlToPath(source.url))
                                        root.startsWith(path) || path.startsWith(root)
                                    }) { "GENERATED_DIRECTORY_IS_SOURCE" }
                                    check(checked.lease.probes.none { Path.of(checked.lease.projectPath).resolve(it).startsWith(path) }) {
                                        "GENERATED_DIRECTORY_CONTAINS_PROBE"
                                    }
                                    entry.addExcludeFolder(VfsUtilCore.pathToUrl(directory))
                                }
                            }
                        }
                    }
                    val saved = runBlocking { saveSettings(checked.project, true) }
                    val after = inspect(leaseId)
                    val actualUnloaded = ModuleManager.getInstance(checked.project).unloadedModuleDescriptions.map { it.name }.sorted()
                    check(saved && actualUnloaded == checked.unloaded) { "MODEL_SAVE_REQUIRES_READBACK" }
                    val exclusionsVerified = ApplicationManager.getApplication().runReadAction(Computable {
                        checked.exclusions.all { (name, directories) ->
                            val module = manager.findModuleByName(name)
                            val actual = module?.let { ModuleRootManager.getInstance(it).excludeRootUrls.map(VfsUtilCore::urlToPath) }
                            actual != null && directories.all { path -> actual.any { Path.of(path).startsWith(Path.of(it)) } }
                        }
                    })
                    check(exclusionsVerified) { "EXCLUSION_REQUIRES_READBACK" }
                    result = mapOf("ok" to true, "changed" to true, "state" to "APPLIED",
                        "before" to checked.view, "after" to after.view, "metadataBackup" to backup.toString())
                }
            } catch (failure: Exception) {
                if (!mutationStarted) throw failure
                result = mapOf("ok" to false, "state" to "PARTIAL_CHANGE_REQUIRES_READBACK",
                    "exceptionType" to failure.javaClass.simpleName, "metadataBackup" to backup?.toString())
            } finally {
                AgentIdeaToolset.engine.endConfiguration(leaseId)
            }
        }
        check(idle) { "NATIVE_CALL_IN_FLIGHT" }
        return result ?: error("CONFIGURATION_RESULT_UNAVAILABLE")
    }

    private fun assertWritable(lease: Lease, project: Project) {
        AgentIdeaToolset.engine.withActiveLease(lease.id) { }
        check(lease.projectPath !in ProjectSafety.manual) { "MANUAL_TAKEOVER" }
        check(!project.isDisposed) { "PROJECT_CLOSED" }
        check(FileDocumentManager.getInstance().unsavedDocuments.isEmpty()) { "UNSAVED_DOCUMENTS" }
        check(ExecutionManager.getInstance(project).getRunningProcesses().isEmpty()) { "RUNNING_PROJECT_TASK" }
        check(SessionCloseGuard.reason(project) == null) { "AI_SESSION_OWNERSHIP_UNKNOWN" }
    }

    private fun inspect(leaseId: String): Plan {
        val lease = AgentIdeaToolset.engine.withActiveLease(leaseId) { it.copy(probes = it.probes.toList()) }
        check(lease.accessMode != "files") { "SEMANTIC_PROJECT_REQUIRED" }
        val project = ProjectManager.getInstance().openProjects.singleOrNull { !it.isDisposed && canonicalPathOrNull(it.basePath) == lease.projectPath }
            ?: error("SEMANTIC_PROJECT_REQUIRED")
        val manager = ModuleManager.getInstance(project)
        val rows = ApplicationManager.getApplication().runReadAction(Computable {
            val loaded = manager.modules.associateBy { it.name }
            manager.allModuleDescriptions.map { description ->
                val module = loaded[description.name]
                if (module == null) {
                    val unloaded = manager.getUnloadedModuleDescription(description.name)
                    ModuleRow(description.name, description.dependencyModuleNames.sorted(),
                        unloaded?.contentRoots?.map { VfsUtilCore.urlToPath(it.url) }?.sorted() ?: emptyList(),
                        emptyList(), emptyList(), false)
                } else {
                    val model = ModuleRootManager.getInstance(module)
                    ModuleRow(module.name, description.dependencyModuleNames.sorted(),
                        model.contentRootUrls.map(VfsUtilCore::urlToPath).sorted(),
                        model.sourceRootUrls.map(VfsUtilCore::urlToPath).sorted(),
                        model.excludeRootUrls.map(VfsUtilCore::urlToPath).sorted(), true)
                }
            }.sortedBy { it.name }
        })
        val blockers = mutableListOf<String>()
        if (!project.isInitialized || DumbService.isDumb(project)) blockers.add("PROJECT_INDEXING")
        val snapshot = AgentIdeaToolset.engine.snapshot()
        val ownership = snapshot.projects[lease.projectPath]
        if (ownership?.managed != true || !ownership.closeEligible) blockers.add("MANAGED_OWNERSHIP_REQUIRED")
        if (snapshot.leases.any { it.id != leaseId && it.projectPath == lease.projectPath && !it.released && it.expiresAt > System.currentTimeMillis() }) {
            blockers.add("OTHER_ACTIVE_LEASE")
        }
        val root = Path.of(lease.projectPath)
        val owners = lease.probes.map { file ->
            val path = root.resolve(file)
            rows.flatMap { row -> row.roots.filter { path.startsWith(Path.of(it)) }.map { row.name to Path.of(it).nameCount } }
                .maxByOrNull { it.second }?.first
        }
        val seeds = owners.filterNotNull().toSet()
        if (owners.any { it == null }) blockers.add("PROBE_MODULE_UNKNOWN")
        runCatching { assertWritable(lease, project) }.exceptionOrNull()?.let { blockers.add(it.message ?: "PROJECT_SAFETY_VETO") }
        val required = runCatching { requiredAnalysisModules(seeds, rows.associate { it.name to it.dependencies.toSet() }) }
            .getOrElse { failure -> blockers.add(failure.message ?: "MODULE_DEPENDENCY_UNKNOWN"); emptySet() }
        val unload = if (required.isEmpty()) emptyList() else rows.filter { it.loaded && it.name !in required }.map { it.name }
        val load = rows.filter { !it.loaded && it.name in required }.map { it.name }
        val exclusions = rows.filter { it.loaded && it.name in required }.mapNotNull { row ->
            val candidates = row.roots.flatMap { content -> generatedNames.map { Path.of(content).resolve(it).normalize() } }
                .filter { path ->
                    path.startsWith(root) && Files.isDirectory(path) && !Files.isSymbolicLink(path) &&
                        row.exclusions.none { path.startsWith(Path.of(it)) } &&
                        row.sourceRoots.none { Path.of(it).startsWith(path) || path.startsWith(Path.of(it)) } &&
                        lease.probes.none { root.resolve(it).startsWith(path) }
                }.map { it.toString() }.distinct().sorted()
            if (candidates.isEmpty()) null else row.name to candidates
        }.toMap()
        val view = linkedMapOf<String, Any>(
            "projectPath" to lease.projectPath, "probeFiles" to lease.probes,
            "retainedModules" to required.sorted(), "unloadModules" to unload, "loadModules" to load,
            "excludeDirectories" to exclusions,
            "modelRevision" to ProjectRootModificationTracker.getInstance(project).modificationCount,
            "canApply" to blockers.isEmpty(), "blockers" to blockers,
        )
        val input = gson.toJson(listOf(lease.id, view, rows)).toByteArray()
        view["fingerprint"] = MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
        val unloaded = (rows.filter { !it.loaded }.map { it.name } - load.toSet() + unload).distinct().sorted()
        return Plan(project, lease, view, unloaded, exclusions)
    }

    private fun backupMetadata(root: Path): Path {
        val backupRoot = Path.of(PathManager.getSystemPath(), "agent-idea", "analysis-backups")
        val directory = backupRoot.resolve(UUID.randomUUID().toString())
        Files.createDirectories(directory)
        Files.setPosixFilePermissions(backupRoot, PosixFilePermissions.fromString("rwx------"))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        val metadata = root.resolve(".idea")
        if (Files.isDirectory(metadata)) {
            val realMetadata = metadata.toRealPath()
            Files.walk(metadata).use { files ->
                files.filter { Files.isRegularFile(it) }
                    .filter { it.fileName.toString().endsWith(".iml") || it.fileName.toString() in setOf("modules.xml", "workspace.xml") }
                    .forEach { source ->
                        check(!Files.isSymbolicLink(source) && source.toRealPath().startsWith(realMetadata)) { "METADATA_PATH_CHANGED" }
                        val target = directory.resolve(metadata.relativize(source))
                        Files.createDirectories(target.parent)
                        Files.copy(source, target)
                    }
            }
        }
        return directory
    }
}
