package org.kotlinlsp.analysis.services

import com.intellij.util.containers.ContainerUtil.createConcurrentSoftMap
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinModuleDependentsProviderBase
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.analysis.api.projectStructure.allDirectDependencies
import org.kotlinlsp.analysis.modules.Module
import org.kotlinlsp.analysis.modules.asFlatSequence
import org.kotlinlsp.common.profile

class ModuleDependentsProvider: KotlinModuleDependentsProviderBase() {
    private lateinit var modules: List<Module>

    fun setup(modules: List<Module>) {
        this.modules = modules
    }

    private val allModules: List<KaModule> by lazy { modules.asFlatSequence().map { it.kaModule }.toList() }

    private val directDependentsByKtModule: Map<KaModule, Set<KaModule>> by lazy {
        buildDependentsMap(allModules) { it.allDirectDependencies() }
    }

    private val transitiveDependentsByKtModule = createConcurrentSoftMap<KaModule, Set<KaModule>>()

    private val refinementDependentsByKtModule: Map<KaModule, Set<KaModule>> by lazy {
        buildDependentsMap(allModules) { it.transitiveDependsOnDependencies.asSequence() }
    }

    override fun getDirectDependents(module: KaModule): Set<KaModule> = profile("getDirectDependents") {
        directDependentsByKtModule[module].orEmpty()
    }

    override fun getRefinementDependents(module: KaModule): Set<KaModule> =
        profile("getRefinementDependents") {
            refinementDependentsByKtModule[module].orEmpty()
        }

    override fun getTransitiveDependents(module: KaModule): Set<KaModule> =
        profile("getTransitiveDependents") {
            transitiveDependentsByKtModule.computeIfAbsent(module) { computeTransitiveDependents(it) }
        }
}

private inline fun buildDependentsMap(
    modules: List<KaModule>,
    getDependencies: (KaModule) -> Sequence<KaModule>,
): Map<KaModule, MutableSet<KaModule>> = buildMap {
    for (module in modules) {
        for (dependency in getDependencies(module)) {
            if (dependency == module) continue

            val dependents = computeIfAbsent(dependency) { mutableSetOf() }
            dependents.add(module)
        }
    }
}
