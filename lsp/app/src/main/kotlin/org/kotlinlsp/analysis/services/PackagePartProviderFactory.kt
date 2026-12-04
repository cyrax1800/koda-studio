package org.kotlinlsp.analysis.services

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.analysis.api.platform.packages.KotlinPackagePartProviderFactory
import org.jetbrains.kotlin.cli.jvm.compiler.tryLoadModuleMapping
import org.jetbrains.kotlin.cli.jvm.index.JavaRoot
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartProviderBase
import org.jetbrains.kotlin.load.kotlin.PackagePartProvider
import org.jetbrains.kotlin.metadata.jvm.deserialization.ModuleMapping
import org.jetbrains.kotlin.resolve.CommonCompilerDeserializationConfiguration

class PackagePartProviderFactory : KotlinPackagePartProviderFactory {
    private data class CachedModule(
        val root: VirtualFile,
        val moduleFile: VirtualFile,
        val mapping: ModuleMapping,
        val name: String,
    )

    private val deserializationConfiguration = CommonCompilerDeserializationConfiguration(latestLanguageVersionSettings)
    @Volatile
    private var cachedModules: List<CachedModule> = emptyList()

    fun setup(allLibraryRoots: List<JavaRoot>) {
        val configuration = org.kotlinlsp.analysis.stubReportingConfiguration()
        val parsed = ArrayList<CachedModule>()
        for ((root, type) in allLibraryRoots) {
            if (type != JavaRoot.RootType.BINARY) continue
            val metaInf = root.findChild("META-INF") ?: continue
            val children = metaInf.children ?: continue
            for (child in children) {
                if (!child.name.endsWith(".kotlin_module")) continue
                val mapping = tryLoadModuleMapping(
                    getModuleBytes = { child.contentsToByteArray() },
                    debugName = child.toString(),
                    modulePath = child.path,
                    deserializationConfiguration = deserializationConfiguration,
                    configuration = configuration,
                ) ?: continue
                parsed += CachedModule(
                    root = root,
                    moduleFile = child,
                    mapping = mapping,
                    name = child.nameWithoutExtension,
                )
            }
        }
        cachedModules = parsed
    }

    override fun createPackagePartProvider(scope: GlobalSearchScope): PackagePartProvider {
        val matching = cachedModules.filter { scope.contains(it.root) || scope.contains(it.moduleFile) }
        return object : JvmPackagePartProviderBase<VirtualFile>() {
            override val deserializationConfiguration = this@PackagePartProviderFactory.deserializationConfiguration
            override val loadedModules: MutableList<ModuleMappingInfo<VirtualFile>> =
                matching.mapTo(ArrayList(matching.size)) { ModuleMappingInfo(it.root, it.mapping, it.name) }
        }
    }
}
