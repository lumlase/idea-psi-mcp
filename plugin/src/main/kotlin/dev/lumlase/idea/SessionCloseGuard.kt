package dev.lumlase.idea

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project

/** No supported API enumerates ACP sessions in this SDK. Never instantiate a service to probe it. */
internal object SessionCloseGuard {
    fun reason(project: Project): String? {
        if (project.isDisposed) return "PROJECT_DISPOSED"
        // Installed descriptors can be marked enabled even when startup disabled the plugin.
        // Only a loaded plugin can host sessions; keep protecting it until fully unloaded.
        if (!PluginManagerCore.isLoaded(PluginId.getId("com.intellij.ml.llm"))) return null
        return "AGENT_SESSION_STATE_UNKNOWN"
    }
}
