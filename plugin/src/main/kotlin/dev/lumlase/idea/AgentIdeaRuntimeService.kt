package dev.lumlase.idea

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ProjectManagerListener
import com.intellij.codeInspection.InspectionProfile
import com.intellij.profile.ProfileChangeAdapter
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.atomic.AtomicLong

/** The container owns this service and its injected plugin coroutine scope. */
class AgentIdeaRuntimeService(val scope: CoroutineScope) : Disposable {
    val diagnostics = DiagnosticCoordinator<DiagnosticEvidence>(scope, parallelism = 3, cacheable = { it.reason == null })
    private var control: AgentIdeaControl? = null

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ProjectManager.TOPIC,
            object : ProjectManagerListener {
                override fun projectClosed(project: Project) {
                    project.basePath?.let { diagnostics.cancelProject(it + "|") }
                    canonicalPathOrNull(project.basePath)?.let { path ->
                        ShadowDiagnostics.clearProjectCache(path)
                        SemanticQueries.clearProjectCache(path)
                        FileOutline.clearProjectCache(path)
                        SymbolSearch.clearProjectCache(path)
                        SymbolBody.clearProjectCache(path)
                    }
                }
            },
        )
    }

    @Synchronized
    fun startControl() {
        val port = AgentIdeaConfig.controlPort()
        if (port != 0 && control == null) control = AgentIdeaControl(port, scope)
    }

    override fun dispose() {
        control?.dispose()
        diagnostics.dispose()
    }

    companion object {
        fun getInstance(): AgentIdeaRuntimeService =
            ApplicationManager.getApplication().getService(AgentIdeaRuntimeService::class.java)
    }
}

class AgentIdeaAnalysisProjectState(project: Project) : Disposable {
    val settingsRevision = AtomicLong()

    init {
        project.messageBus.connect(this).subscribe(
            ProfileChangeAdapter.TOPIC,
            object : ProfileChangeAdapter {
                override fun profileChanged(profile: InspectionProfile) {
                    settingsRevision.incrementAndGet()
                }

                override fun profileActivated(oldProfile: InspectionProfile?, profile: InspectionProfile?) {
                    settingsRevision.incrementAndGet()
                }
            },
        )
    }

    override fun dispose() = Unit
}
