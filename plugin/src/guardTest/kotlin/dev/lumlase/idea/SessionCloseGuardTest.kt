package dev.lumlase.idea
import com.intellij.ide.plugins.Descriptor
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.project.Project
fun main() {
    val project = object : Project { override val isDisposed = false }
    fun expect(name: String, installed: Boolean?, loaded: Boolean, expected: String?) {
        PluginManagerCore.installed = installed?.let { Descriptor(it) }
        PluginManagerCore.loaded = loaded
        val actual = SessionCloseGuard.reason(project)
        check(actual == expected) { "$name: expected=$expected actual=$actual" }
        println("PASS $name")
    }
    expect("installed descriptor marked enabled but plugin not loaded", true, false, null)
    expect("loaded plugin protects unknown sessions", true, true, "AGENT_SESSION_STATE_UNKNOWN")
    expect("disabled descriptor but still loaded protects sessions", false, true, "AGENT_SESSION_STATE_UNKNOWN")
    expect("disabled and unloaded", false, false, null)
    expect("not installed", null, false, null)
    check(SessionCloseGuard.reason(object : Project { override val isDisposed = true }) == "PROJECT_DISPOSED")
    println("SESSION_CLOSE_GUARD_TEST_PASS 6 cases")
}
