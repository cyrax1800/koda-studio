package org.kotlinlsp.analysis.services

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProviderBase
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaNotUnderContentRootModule
import org.kotlinlsp.analysis.modules.Module
import org.kotlinlsp.analysis.modules.NotUnderContentRootModule
import org.kotlinlsp.common.profile
import org.kotlinlsp.common.trace
import java.util.concurrent.ConcurrentHashMap

class ProjectStructureProvider : KotlinProjectStructureProviderBase() {
    private lateinit var modules: List<Module>
    private lateinit var project: Project

    private val notUnderContentRootModuleWithoutPsiFile by lazy {
        NotUnderContentRootModule(
            name = "unnamed-outside-content-root",
            moduleDescription = "not-under-content-root module without a PSI file.",
            project = project,
        )
    }

    fun setup(modules: List<Module>, project: Project) {
        this.modules = modules
        this.project = project
    }

    override fun getImplementingModules(module: KaModule): List<KaModule> = profile("getImplementingModules") {
        emptyList()
    }

    private val moduleByFile = ConcurrentHashMap<Pair<VirtualFile, KaModule?>, KaModule>()

    private fun containerOf(file: VirtualFile): VirtualFile =
        if (file.isInLocalFileSystem) file.parent ?: file
        else VfsUtilCore.getRootFile(file)

    fun clearModuleCache() = moduleByFile.clear()

    override fun getModule(element: PsiElement, useSiteModule: KaModule?): KaModule = profile("getModule") {
        val virtualFile = element.containingFile.virtualFile
        val key = virtualFile?.let { containerOf(it) to useSiteModule }
        if (key != null && virtualFile != null) {
            val cached = moduleByFile[key]
            if (cached != null && cached.contentScope.contains(virtualFile)) {
                return@profile cached
            }
        }
        val visited = mutableSetOf<KaModule>()

        if (virtualFile != null) {
            for (module in modules) {
                val moduleFound = searchVirtualFileInModule(virtualFile, useSiteModule ?: module.kaModule, visited)
                if (moduleFound != null) {
                    if (key != null) moduleByFile[key] = moduleFound
                    return@profile moduleFound
                }
            }
        }

        return@profile NotUnderContentRootModule(
            file = element.containingFile,
            name = "unnamed-outside-content-root",
            moduleDescription = "Standalone not-under-content-root module with a PSI file.",
            project = project,
        )
    }

    private fun searchVirtualFileInModule(virtualFile: VirtualFile, module: KaModule, visited: MutableSet<KaModule>): KaModule? {
        if (visited.contains(module)) return null
        if (module.contentScope.contains(virtualFile)) return module

        for (it in module.directRegularDependencies) {
            val submodule = searchVirtualFileInModule(virtualFile, it, visited)
            if (submodule != null) return submodule
        }

        visited.add(module)
        return null
    }

    @OptIn(KaPlatformInterface::class)
    override fun getNotUnderContentRootModule(project: Project): KaNotUnderContentRootModule {
        trace("getNotUnderContentRootModule")
        return notUnderContentRootModuleWithoutPsiFile
    }
}
