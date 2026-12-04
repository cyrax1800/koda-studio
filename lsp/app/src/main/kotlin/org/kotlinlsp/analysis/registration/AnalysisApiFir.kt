package org.kotlinlsp.analysis.registration

import com.intellij.openapi.util.Key
import com.intellij.psi.PsiTreeChangeListener
import com.intellij.openapi.util.registry.Registry
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.FirStandaloneServiceRegistrar
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment

private val applicationServicesRegistered = Key.create<Boolean>("org.kotlinlsp.applicationServicesRegistered")

fun Registrar.analysisApiFir() {

    KotlinCoreEnvironment.registerProjectExtensionPoints(project.extensionArea)

    if (!project.extensionArea.hasExtensionPoint("com.intellij.psi.treeChangeListener")) {
        projectExtensionPoint("com.intellij.psi.treeChangeListener", PsiTreeChangeListener::class.java)
    }
    with(FirStandaloneServiceRegistrar) {

        if (app.getUserData(applicationServicesRegistered) != true) {
            registerApplicationServices(app, disposable)
            app.putUserData(applicationServicesRegistered, true)
        }
        registerProjectExtensionPoints(project)
        registerProjectServices(project)
        registerProjectModelServices(project, disposable)
    }
    Registry.get("kotlin.analysis.lowMemoryCacheCleanup").setValue(true)
}
