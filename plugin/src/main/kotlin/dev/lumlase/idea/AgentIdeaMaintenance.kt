package dev.lumlase.idea

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId

import com.google.gson.GsonBuilder
import com.intellij.configurationStore.saveSettings
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ModuleBasedConfiguration
import com.intellij.execution.ExecutionManager
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.project
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.externalSystem.model.ProjectSystemId
import com.intellij.openapi.externalSystem.settings.ExternalProjectSettings
import com.intellij.openapi.externalSystem.util.ExternalSystemApiUtil
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.DumbService
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** Native model maintenance only. Does not acquire a code lease or open/import/build projects. */
class AgentIdeaMaintenance : McpToolset {
    override fun isExperimental() = false
    override fun alwaysIncluded() = true
    private val gson = GsonBuilder().serializeNulls().create()

    @McpTool @McpDescription("Bootstrap database/schema names for a new LOCAL data source in the selected project. Uses IDEA native read-only namespace introspection; never executes user SQL, changes credentials, or waits for code indexing. Returns immediately; poll list_database_schemas. An unknown connection ID is rejected.")
    suspend fun agent_idea_database_refresh(connectionId: String): String {
        val project = coroutineContext.project
        return try {
            UUID.fromString(connectionId)
            val loader = com.intellij.openapi.extensions.ExtensionPointName.create<McpToolset>("com.intellij.mcpServer.mcpToolset")
                .extensionList.firstOrNull { it.javaClass.name == "com.intellij.database.mcp.toolsets.DatabaseToolset" }?.javaClass?.classLoader
                ?: return gson.toJson(mapOf("ok" to false, "error" to "DATABASE_PLUGIN_UNAVAILABLE"))
            val managerClass = loader.loadClass("com.intellij.database.dataSource.LocalDataSourceManager")
            val manager = managerClass.getMethod("getInstance", Project::class.java).invoke(null, project)
            val sources = managerClass.getMethod("getDataSources").invoke(manager) as List<*>
            val source = sources.filterNotNull().singleOrNull {
                it.javaClass.getMethod("getUniqueId").invoke(it).toString() == connectionId
            } ?: return gson.toJson(mapOf("ok" to false, "error" to "LOCAL_DATABASE_CONNECTION_UNAVAILABLE"))
            val sourceClass = loader.loadClass("com.intellij.database.dataSource.LocalDataSource")
            val contextClass = loader.loadClass("com.intellij.database.util.LoaderContext")
            val context = contextClass.getMethod("selectListNamespacesTask", Project::class.java, sourceClass).invoke(null, project, source)
            val syncClass = loader.loadClass("com.intellij.database.dataSource.DataSourceSyncManager")
            val sync = syncClass.getMethod("getInstance").invoke(null)
            val task = syncClass.getMethod("tryPerformAsync", contextClass, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .invoke(sync, context, true, false)
            val future = task.javaClass.getMethod("toFuture").invoke(task) as java.util.concurrent.CompletableFuture<*>
            future.whenComplete { _, failure ->
                if (failure != null) com.intellij.openapi.diagnostic.Logger.getInstance(AgentIdeaMaintenance::class.java)
                    .warn("Database namespace refresh failed for connectionId=$connectionId: ${failure.javaClass.simpleName}")
            }
            gson.toJson(mapOf("ok" to true, "connectionId" to connectionId, "state" to "NAMESPACE_REFRESH_STARTED"))
        } catch (e: java.util.concurrent.CancellationException) { throw e
        } catch (e: com.intellij.openapi.progress.ProcessCanceledException) { throw e
        } catch (e: Exception) {
            gson.toJson(mapOf("ok" to false, "error" to "DATABASE_REFRESH_UNAVAILABLE", "exceptionType" to e.javaClass.simpleName))
        }
    }

    @McpTool @McpDescription("List live IDEA projects, indexing, lease counts and auto-close blockers. Read-only; never opens projects or renews leases. Native MCP may require an already-open projectPath as routing context.")
    fun agent_idea_projects(): String {
        val snapshot = AgentIdeaToolset.engine.snapshot()
        return gson.toJson(mapOf("ok" to true, "pluginVersion" to (PluginManagerCore.getPlugin(PluginId.getId(AgentIdeaConfig.PLUGIN_ID))?.version ?: "UNKNOWN"), "capacity" to sampleCapacity(), "nativeRoutingRequiresProject" to true,
            "projects" to ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }.map { p ->
                val projectPath = canonicalPathOrNull(p.basePath) ?: p.basePath
                val leases = snapshot.leases.filter { it.projectPath == projectPath && !it.released && it.expiresAt > System.currentTimeMillis() }
                mapOf("projectPath" to projectPath, "name" to p.name, "initialized" to p.isInitialized,
                    "indexing" to DumbService.isDumb(p), "activeLeaseCount" to leases.size,
                    "managed" to (snapshot.projects[projectPath]?.managed ?: false),
                    "closeEligible" to (snapshot.projects[projectPath]?.closeEligible ?: false),
                    "expiredLeaseCount" to snapshot.leases.count { it.projectPath == projectPath && !it.released && it.expiresAt <= System.currentTimeMillis() },
                    "closeBlockedReason" to (when {
                        leases.isNotEmpty() -> "ACTIVE_LEASE"
                        snapshot.projects[projectPath]?.managed != true -> "UNMANAGED_PROJECT"
                        snapshot.projects[projectPath]?.closeEligible != true -> "OWNERSHIP_NOT_PROVEN_AFTER_RESTART"
                        projectPath in ProjectSafety.manual -> "MANUAL_TAKEOVER"
                        !p.isInitialized || DumbService.isDumb(p) -> "PROJECT_INDEXING"
                        FileDocumentManager.getInstance().unsavedDocuments.isNotEmpty() -> "UNSAVED_DOCUMENTS"
                        ExecutionManager.getInstance(p).getRunningProcesses().isNotEmpty() -> "RUNNING_PROJECT_TASK"
                        else -> SessionCloseGuard.reason(p)
                    }))
            }))
    }

    @McpTool @McpDescription("Preview or remove the native Gradle association, modules and module-based run configurations of one MISSING root inside the selected project. Default preview=true. Apply requires exact preview fingerprint; backs up IDEA metadata, saves and returns readback. Never deletes source, runs builds or closes a project. Existing roots are rejected. projectPath must select the actual configuration owner, including aggregate projects.")
    suspend fun agent_idea_config_cleanup(targetRoot: String, preview: Boolean = true, expectedFingerprint: String? = null): String {
        val project = coroutineContext.project
        var mutationStarted = false
        var backupPath: Path? = null
        try {
            val root = Path.of(project.basePath ?: throw RequestFailure("PROJECT_PATH_UNKNOWN", "Project has no base path")).toRealPath()
            val target = Path.of(targetRoot)
            if (!target.isAbsolute || target.normalize() != target || !target.startsWith(root) || target == root)
                throw RequestFailure("TARGET_OUTSIDE_PROJECT", "Use one absolute normalized child path of the selected project")
            // Reject symlink traversal and unavailable paths; only proven absent roots qualify.
            var ancestor = target.parent
            while (!Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS) && ancestor != root) ancestor = ancestor.parent
            if (!ancestor.toRealPath().startsWith(root)) throw RequestFailure("TARGET_OUTSIDE_PROJECT", "Target parent resolves outside project")
            if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw RequestFailure("TARGET_NOT_MISSING", "Existing or inaccessible roots cannot be cleaned")
            if (!preview && !saveSettings(project, true)) throw RequestFailure("SAVE_FAILED", "Could not save current configuration before backup")
            var before: Map<String, Any?>? = null
            var after: Map<String, Any?>? = null
            var backup: Path? = null
            var failure: Throwable? = null
            ApplicationManager.getApplication().invokeAndWait {
                try {
                    val capturedBefore = inspect(project, target)
                    before = capturedBefore
                    if (!preview) {
                        if (expectedFingerprint == null || expectedFingerprint != capturedBefore["fingerprint"])
                            throw RequestFailure("STALE_PREVIEW", "Preview again; native configuration changed or fingerprint is missing")
                        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw RequestFailure("TARGET_NOT_MISSING", "Target now exists")
                        if (DumbService.isDumb(project)) throw RequestFailure("PROJECT_INDEXING", "Wait for indexing to finish", true)
                        if (FileDocumentManager.getInstance().unsavedDocuments.isNotEmpty()) throw RequestFailure("UNSAVED_DOCUMENTS", "Save documents before maintenance")
                        if (ExecutionManager.getInstance(project).getRunningProcesses().isNotEmpty()) throw RequestFailure("RUNNING_PROJECT_TASK", "Project has running tasks")
                        if (AgentIdeaToolset.engine.snapshot().leases.any { !it.released && it.expiresAt > System.currentTimeMillis() && it.projectPath == root.toString() })
                            throw RequestFailure("ACTIVE_LEASE", "Project has an active code lease")
                        backup = backupMetadata(root)
                        backupPath = backup
                        mutationStarted = true
                        ApplicationManager.getApplication().runWriteAction {
                            val modules = selectedModules(project, target)
                            val names = modules.map { it.name }.toSet()
                            val runs = RunManager.getInstance(project)
                            runs.allSettings.filter { (it.configuration as? ModuleBasedConfiguration<*, *>)?.configurationModule?.moduleName in names }.forEach(runs::removeConfiguration)
                            val model = ModuleManager.getInstance(project).getModifiableModel()
                            var committed = false
                            try { modules.forEach(model::disposeModule); model.commit(); committed = true } finally { if (!committed) model.dispose() }
                            ExternalSystemApiUtil.getSettings(project, ProjectSystemId("GRADLE")).unlinkExternalProject(target.toString())
                        }
                        after = inspect(project, target)
                    }
                } catch (e: Throwable) { failure = e }
            }
            failure?.let { throw it }
            if (preview) return gson.toJson(mapOf("ok" to true, "preview" to true, "plan" to before))
            val saved = saveSettings(project, true)
            val afterMap = after ?: emptyMap<String, Any?>()
            val verified = (afterMap["modules"] as? List<*>)?.isEmpty() == true && afterMap["linked"] == false
            return gson.toJson(mapOf("ok" to (saved && verified), "preview" to false, "before" to before, "after" to after,
                "saved" to saved, "verified" to verified, "backupPath" to backup.toString(),
                "error" to if (saved && verified) null else "SAVE_OR_READBACK_FAILED"))
        } catch (e: RequestFailure) {
            return gson.toJson(mapOf("ok" to false, "error" to mapOf("code" to e.code, "message" to e.message, "retryable" to e.retryable)))
        } catch (e: java.util.concurrent.CancellationException) { throw e
        } catch (e: com.intellij.openapi.progress.ProcessCanceledException) { throw e
        } catch (e: Exception) {
            return gson.toJson(mapOf("ok" to false, "error" to mapOf("code" to if (mutationStarted) "PARTIAL_CHANGE_REQUIRES_READBACK" else "CONFIG_INSPECTION_FAILED",
                "message" to "Inspect the native configuration before retrying", "exceptionType" to e.javaClass.simpleName), "backupPath" to backupPath?.toString()))
        }
    }

    private fun selectedModules(project: Project, target: Path) = ModuleManager.getInstance(project).modules.filter {
        ExternalSystemApiUtil.getExternalRootProjectPath(it)?.let { p -> Path.of(p).normalize() == target } == true
    }

    private fun inspect(project: Project, target: Path): Map<String, Any?> {
        val settings = ExternalSystemApiUtil.getSettings(project, ProjectSystemId("GRADLE"))
        val linked = settings.linkedProjectsSettings.filterIsInstance<ExternalProjectSettings>().map { it.externalProjectPath }.sorted()
        val modules = selectedModules(project, target)
        val names = modules.map { it.name }.sorted()
        val runs = RunManager.getInstance(project).allSettings.filter {
            (it.configuration as? ModuleBasedConfiguration<*, *>)?.configurationModule?.moduleName in names
        }.map { mapOf("id" to it.uniqueID, "name" to it.name) }.sortedBy { it["id"] }
        // Include all run configurations so concurrent unrelated changes also invalidate a preview.
        val state = mapOf("target" to target.toString(), "linkedRoots" to linked, "modules" to names,
            "runs" to runs, "allRuns" to RunManager.getInstance(project).allSettings.map {
                val xml = org.jdom.Element("configuration"); it.configuration.writeExternal(xml)
                it.uniqueID + com.intellij.openapi.util.JDOMUtil.writeElement(xml)
            }.sorted())
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(gson.toJson(state).toByteArray()).joinToString("") { "%02x".format(it) }
        return mapOf("targetRoot" to target.toString(), "linked" to (target.toString() in linked), "modules" to names, "runConfigurations" to runs, "fingerprint" to fingerprint)
    }

    private fun backupMetadata(root: Path): Path {
        val dest = Path.of(PathManager.getSystemPath(), "agent-idea", "config-backups", UUID.randomUUID().toString())
        Files.createDirectories(dest, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val idea = root.resolve(".idea")
        if (Files.isDirectory(idea)) Files.walk(idea).use { paths ->
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && (it.toString().endsWith(".xml") || it.toString().endsWith(".iml")) }.forEach { p ->
                val out = dest.resolve(idea.relativize(p)); Files.createDirectories(out.parent); Files.copy(p, out)
            }
        }
        return dest
    }
}
