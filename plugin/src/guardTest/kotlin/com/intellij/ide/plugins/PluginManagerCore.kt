package com.intellij.ide.plugins
import com.intellij.openapi.extensions.PluginId
class Descriptor(val isEnabled: Boolean)
object PluginManagerCore {
    var installed: Descriptor? = null
    var loaded = false
    fun getPlugin(id: PluginId): Descriptor? { check(id.idString == "com.intellij.ml.llm"); return installed }
    fun isLoaded(id: PluginId): Boolean { check(id.idString == "com.intellij.ml.llm"); return loaded }
}
