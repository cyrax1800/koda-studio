package org.kotlinlsp.common

import com.google.gson.JsonObject

object LaunchOptions {
    @Volatile var modulesFile: String? = null
        private set
    @Volatile var indexDir: String? = null
        private set
    @Volatile var composeStability: Boolean = true
        private set
    @Volatile var namedArguments: Boolean = true
        private set
    @Volatile var parameterNameHints: String = "literals"
        private set

    @Volatile var watchFiles: Boolean = false
        private set

    fun read(initializationOptions: Any?) {
        val json = initializationOptions as? JsonObject ?: return
        modulesFile = json.get("modulesFile")?.takeIf { it.isJsonPrimitive }?.asString
        indexDir = json.get("indexDir")?.takeIf { it.isJsonPrimitive }?.asString
        composeStability = json.get("composeStability")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        namedArguments = json.get("namedArguments")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        parameterNameHints = json.get("parameterNameHints")?.takeIf { it.isJsonPrimitive }?.asString ?: "literals"
        watchFiles = json.get("watchFiles")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
    }
}
