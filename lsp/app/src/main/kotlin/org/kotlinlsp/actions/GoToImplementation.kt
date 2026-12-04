package org.kotlinlsp.actions

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.util.parentOfType
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.platform.declarations.KotlinDirectInheritorsProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.kotlinlsp.analysis.services.DirectInheritorsProvider
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.toLspRange
import org.kotlinlsp.common.toOffset

fun goToImplementationAction(
    ktFile: KtFile,
    position: Position,
    isCanceled: () -> Boolean = { false }
): List<Location>? {
    val directInheritorsProvider = ktFile.project.getService(KotlinDirectInheritorsProvider::class.java) as DirectInheritorsProvider
    val offset = position.toOffset(ktFile)
    val ktElement = ktFile.findElementAt(offset)?.parentOfType<KtElement>() ?: return null
    val module = KotlinProjectStructureProvider.getModule(ktFile.project, ktElement, useSiteModule = null)
    val scope = ProjectScope.getContentScope(ktFile.project)
    val checkCanceled = { if (isCanceled()) throw ProcessCanceledException() }

    val classId = analyze(ktElement) {
        val symbol =
            if (ktElement is KtClass) ktElement.classSymbol ?: return@analyze null
            else ktElement.mainReference?.resolveToSymbol() as? KaClassSymbol ?: return@analyze null
        symbol.classId
    }

    val inheritors = if (classId != null) {
        directInheritorsProvider.getTransitiveKotlinInheritorsByClassId(classId, module, scope, true, checkCanceled)
    } else {
        val callableInfo = analyze(ktElement) {
            val symbol = when (ktElement) {
                is KtDeclaration -> ktElement.symbol as? KaCallableSymbol
                else -> ktElement.mainReference?.resolveToSymbol() as? KaCallableSymbol
            } ?: return@analyze null

            val classSymbol = symbol.containingSymbol as? KaClassSymbol ?: return@analyze null
            val containingClassId = classSymbol.classId ?: return@analyze null
            val callableId = symbol.callableId ?: return@analyze null

            Pair(callableId, containingClassId)
        } ?: return null

        val (baseCallableId, containingClassId) = callableInfo
        val baseShortName = baseCallableId.callableName

        directInheritorsProvider
            .getTransitiveKotlinInheritorsByClassId(containingClassId, module, scope, true, checkCanceled)
            .mapNotNull { ktClass ->
                checkCanceled()
                val matchingDeclarations = ktClass.declarations.filter { it.name == baseShortName.asString() }
                if (matchingDeclarations.isEmpty()) return@mapNotNull null

                try {
                    analyze(ktClass) {
                        matchingDeclarations.firstOrNull { declaration ->
                            val declSymbol = declaration.symbol as? KaCallableSymbol ?: return@firstOrNull false
                            declSymbol.allOverriddenSymbols.any { it.callableId == baseCallableId }
                        }
                    }
                } catch (e: Throwable) {
                    if (isCancellation(e)) throw e
                    null
                }
            }
    }

    return inheritors.map {
        Location().apply {
            uri = it.containingFile.virtualFile.url.normalizeUri()
            range = it.textRange.toLspRange(it.containingFile)
        }
    }
}
