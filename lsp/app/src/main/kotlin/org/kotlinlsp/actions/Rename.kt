package org.kotlinlsp.actions

import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.util.parentOfType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.platform.declarations.KotlinDirectInheritorsProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.symbols.pointers.KaSymbolPointer
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.kotlinlsp.analysis.services.DirectInheritorsProvider
import org.kotlinlsp.common.CustomDispatcher
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.toLspRange
import org.kotlinlsp.common.toOffset
import org.kotlinlsp.index.Index
import java.util.concurrent.ConcurrentHashMap

fun renameAction(ktFile: KtFile, position: Position, newName: String, index: Index): WorkspaceEdit? {
    val offset = position.toOffset(ktFile)
    val ktElement = ktFile.findElementAt(offset)?.parentOfType<KtElement>() ?: return null

    val targetData = analyze(ktElement) {
        val symbol = when (ktElement) {
            is KtDeclaration -> ktElement.symbol
            else -> ktElement.mainReference?.resolveToSymbol() as? KaDeclarationSymbol
        } ?: return@analyze null

        val symbolPointer = symbol.createPointer()
        val symbolName = symbol.name?.asString() ?: when (ktElement) {
            is KtDeclaration -> ktElement.name
            else -> ktElement.text
        } ?: return@analyze null

        Pair(symbolPointer, symbolName)
    } ?: return null

    val (targetSymbolPointer, targetSymbolName) = targetData

    val filesToSearch = (index.sourceFilesMentioning(targetSymbolName) + ktFile)
        .distinctBy { it.virtualFile.url.normalizeUri() }
    val documentChanges = ConcurrentHashMap<String, MutableList<TextEdit>>()

    runBlocking {
        filesToSearch.map { file ->
            async(CustomDispatcher.cpu) {
                try {
                    val fileEdits = findRenameOccurrencesInFile(file, targetSymbolPointer, targetSymbolName, newName)
                    if (fileEdits.isNotEmpty()) {
                        documentChanges[file.virtualFile.url.normalizeUri()] = fileEdits.toMutableList()
                    }
                } catch (e: Throwable) {
                    if (isCancellation(e)) throw e
                }
            }
        }.awaitAll()
    }

    try {
        val implementations = findImplementations(ktFile, ktElement, targetSymbolPointer, newName)
        implementations.forEach { (fileUrl, edits) ->
            val normalizedFileUrl = fileUrl.normalizeUri()
            val list = documentChanges.computeIfAbsent(normalizedFileUrl) { mutableListOf() }
            for (edit in edits) {
                if (list.none { it.range == edit.range }) list.add(edit)
            }
        }
    } catch (e: Throwable) {
        if (isCancellation(e)) throw e
    }

    if (documentChanges.isEmpty()) {
        return null
    }

    return WorkspaceEdit().apply {
        changes = documentChanges
    }
}

private fun findImplementations(
    ktFile: KtFile,
    ktElement: KtElement,
    targetSymbolPointer: KaSymbolPointer<KaDeclarationSymbol>,
    newName: String
): Map<String, List<TextEdit>> {
    val directInheritorsProvider = ktFile.project.getService(KotlinDirectInheritorsProvider::class.java) as DirectInheritorsProvider
    val module = KotlinProjectStructureProvider.getModule(ktFile.project, ktElement, useSiteModule = null)
    val scope = ProjectScope.getContentScope(ktFile.project)
    val documentChanges = mutableMapOf<String, MutableList<TextEdit>>()

    val callableData = analyze(ktElement) {
        val symbol = targetSymbolPointer.restoreSymbol() as? KaCallableSymbol ?: return@analyze null
        val classSymbol = symbol.containingSymbol as? KaClassSymbol ?: return@analyze null
        val containingClassId = classSymbol.classId ?: return@analyze null
        val callableId = symbol.callableId ?: return@analyze null

        Pair(callableId, containingClassId)
    } ?: return emptyMap()

    val (baseCallableId, containingClassId) = callableData
    val baseShortName = baseCallableId.callableName

    val distinctInheritors = directInheritorsProvider
        .getTransitiveKotlinInheritorsByClassId(containingClassId, module, scope, true)

    distinctInheritors.forEach { ktClass ->
        try {
            analyze(ktClass) {
                val matchingDeclarations = ktClass.declarations.filter { declaration ->
                    declaration.name == baseShortName.asString()
                }
                matchingDeclarations.forEach { declaration ->
                    val declarationSymbol = declaration.symbol as? KaCallableSymbol ?: return@forEach
                    val isOverride = declarationSymbol.allOverriddenSymbols.any { overriddenSymbol ->
                        overriddenSymbol.callableId == baseCallableId
                    }
                    if (isOverride) {
                        val nameRange = (declaration as? PsiNameIdentifierOwner)?.nameIdentifier?.textRange
                            ?: return@forEach
                        val edit = TextEdit().apply {
                            range = nameRange.toLspRange(declaration.containingFile)
                            this.newText = newName
                        }
                        val fileUrl = declaration.containingFile.virtualFile.url.normalizeUri()
                        documentChanges.computeIfAbsent(fileUrl) { mutableListOf() }.add(edit)
                    }
                }
            }
        } catch (e: Throwable) {
            if (isCancellation(e)) throw e
        }
    }

    return documentChanges
}

private fun findRenameOccurrencesInFile(
    ktFile: KtFile,
    targetSymbolPointer: KaSymbolPointer<KaDeclarationSymbol>,
    targetName: String,
    newName: String
): List<TextEdit> {
    val edits = mutableListOf<TextEdit>()

    analyze(ktFile) {
        val targetSymbol = targetSymbolPointer.restoreSymbol() ?: return@analyze
        val referenceExpressions = ktFile.collectDescendantsOfType<KtReferenceExpression>()
            .filter { expr -> expr !is KtSimpleNameExpression || expr.getReferencedName() == targetName }

        for (refExpr in referenceExpressions) {
            try {
                val resolvedSymbol = refExpr.mainReference.resolveToSymbol() as? KaDeclarationSymbol
                if (resolvedSymbol != null && resolvedSymbol == targetSymbol) {
                    edits.add(TextEdit().apply {
                        range = refExpr.textRange.toLspRange(ktFile)
                        this.newText = newName
                    })
                }
            } catch (e: Throwable) {
                if (isCancellation(e)) throw e
            }
        }

        val declarations = ktFile.collectDescendantsOfType<KtDeclaration>()
            .filter { it.name == targetName }
        for (decl in declarations) {
            try {
                val declSymbol = decl.symbol
                if (declSymbol == targetSymbol) {
                    val nameRange = (decl as? PsiNameIdentifierOwner)?.nameIdentifier?.textRange ?: continue
                    edits.add(TextEdit().apply {
                        range = nameRange.toLspRange(ktFile)
                        this.newText = newName
                    })
                }
            } catch (e: Throwable) {
                if (isCancellation(e)) throw e
            }
        }
    }

    return edits
}
