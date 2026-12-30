package com.intellij.openapi.extensions
class PluginId private constructor(val idString: String) {
    companion object { fun getId(id: String) = PluginId(id) }
}
