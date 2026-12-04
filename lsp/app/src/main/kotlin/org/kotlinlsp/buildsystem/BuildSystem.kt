package org.kotlinlsp.buildsystem

import org.kotlinlsp.analysis.modules.Module

interface BuildSystem {

    val markerFiles: List<String>

    data class Result(val modules: List<Module>, val metadata: String?)

    fun resolveModulesIfNeeded(cachedMetadata: String?): Result?
}
