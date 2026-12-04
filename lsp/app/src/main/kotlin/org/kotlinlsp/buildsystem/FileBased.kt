package org.kotlinlsp.buildsystem

import com.intellij.openapi.project.Project
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironment
import org.kotlinlsp.analysis.modules.deserializeModules
import java.io.File

class FileBasedBuildSystem(
    private val project: Project,
    private val appEnvironment: KotlinCoreApplicationEnvironment,
    private val rootFolder: String,
    private val modulesFile: String = "$rootFolder/.kotlinlsp-modules.json",
): BuildSystem {
    override val markerFiles: List<String>
        get() = listOf(modulesFile)

    override fun resolveModulesIfNeeded(cachedMetadata: String?): BuildSystem.Result? {
        val file = File(modulesFile)
        val contents = file.readText()

        val currentVersion = "${file.absolutePath}:${sha256(contents)}"
        if (cachedMetadata == currentVersion) return null

        val rootModule = deserializeModules(
            contents,
            project = project,
            appEnvironment = appEnvironment
        )
        return BuildSystem.Result(rootModule, currentVersion)
    }

    private fun sha256(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
