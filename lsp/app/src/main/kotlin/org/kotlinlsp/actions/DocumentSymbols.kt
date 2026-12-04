package org.kotlinlsp.actions

import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.SymbolKind
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.renderer.declarations.impl.KaDeclarationRendererForSource
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassInitializer
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.psiUtil.getChildOfType
import org.kotlinlsp.common.toLspRange

fun documentSymbolsAction(ktFile: KtFile): List<DocumentSymbol> = analyze(ktFile) {
    ktFile.declarations.mapNotNull { declaration ->
        toDocumentSymbol(declaration)
    }
}

private fun KaSession.toDocumentSymbol(declaration: KtDeclaration): DocumentSymbol? {
    val name = getDeclarationNameWithSignature(declaration) ?: return null
    val kind = getSymbolKind(declaration)
    val range = declaration.textRange.toLspRange(declaration.containingFile)

    val selectionRange = try {
        when (declaration) {
            is KtObjectDeclaration -> declaration.getObjectKeyword()?.textRange?.toLspRange(declaration.containingFile) ?: range
            is KtNamedDeclaration -> declaration.nameIdentifier?.textRange?.toLspRange(declaration.containingFile) ?: range
            else -> range
        }
    } catch (_: Exception) {
        range
    }

    return DocumentSymbol().apply {
        this.name = name
        this.kind = kind
        this.range = range
        this.selectionRange = selectionRange
        this.children = getChildSymbols(declaration)
    }
}

@OptIn(KaExperimentalApi::class)
private fun KaSession.getDeclarationNameWithSignature(declaration: KtDeclaration): String? {
    val originalName = declaration.name ?: "<anonymous>"
    return when (declaration) {
        is KtNamedFunction -> {
            val receiver = declaration.receiverTypeReference?.text?.let { "$it." } ?: ""
            val params = declaration.valueParameters.joinToString(", ") { param ->
                param.typeReference?.text ?: (param.name ?: "")
            }
            val returnType = declaration.typeReference?.text?.let { ": $it" } ?: run {
                val referenceText = declaration.symbol.render(KaDeclarationRendererForSource.WITH_SHORT_NAMES)
                val afterColon = referenceText.substringAfter("): ", "")
                if (afterColon.isNotEmpty()) ": $afterColon" else ": Unit"
            }
            "$receiver$originalName($params)$returnType"
        }
        is KtProperty -> {
            val type = declaration.typeReference?.text?.let { ": $it" } ?: ""
            "$originalName$type"
        }
        is KtParameter -> {
            if (declaration.hasValOrVar()) {
                val type = declaration.typeReference?.text?.let { ": $it" } ?: ""
                "$originalName$type"
            } else {
                originalName
            }
        }
        is KtObjectDeclaration -> if (declaration.isCompanion()) "companion object" else "object $originalName"
        is KtClassInitializer -> "init"
        else -> originalName
    }
}

private fun KaSession.getChildSymbols(declaration: KtDeclaration): List<DocumentSymbol> {
    val children = mutableListOf<DocumentSymbol>()

    when (declaration) {
        is KtClassOrObject -> {
            declaration.declarations.mapNotNullTo(children) { toDocumentSymbol(it) }
            if (declaration is KtClass) {
                declaration.primaryConstructor?.valueParameters?.forEach { param ->
                    if (param.hasValOrVar()) {
                        toDocumentSymbol(param)?.let { children.add(it) }
                    }
                }
            }
        }
        is KtFunction -> {
            declaration.bodyBlockExpression?.statements?.forEach { statement ->
                if (statement is KtClassOrObject) {
                    toDocumentSymbol(statement)?.let { children.add(it) }
                }
            }
        }
        is KtProperty -> {
            declaration.children.forEach { child ->
                if (child is KtPropertyDelegate) {
                    child.getChildOfType<KtCallExpression>()
                        ?.getChildOfType<KtLambdaArgument>()
                        ?.getChildOfType<KtLambdaExpression>()
                        ?.getChildOfType<KtFunctionLiteral>()
                        ?.bodyExpression?.statements?.forEach { statement ->
                            val decl = statement.getChildOfType<KtObjectDeclaration>() ?: return@forEach
                            toDocumentSymbol(decl)?.let { children.add(it) }
                        }
                }
            }
        }
    }

    return children
}

private fun getSymbolKind(declaration: KtDeclaration): SymbolKind = when (declaration) {
    is KtClass -> when {
        declaration.isInterface() -> SymbolKind.Interface
        declaration.isEnum() -> SymbolKind.Enum
        declaration.isData() -> SymbolKind.Struct
        else -> SymbolKind.Class
    }
    is KtObjectDeclaration -> SymbolKind.Object
    is KtNamedFunction -> if (declaration.isTopLevel) SymbolKind.Function else SymbolKind.Method
    is KtPrimaryConstructor, is KtSecondaryConstructor -> SymbolKind.Constructor
    is KtProperty -> when {
        declaration.isTopLevel -> SymbolKind.Variable
        declaration.isVar -> SymbolKind.Field
        else -> SymbolKind.Property
    }
    is KtPropertyAccessor -> SymbolKind.Method
    is KtParameter -> if (declaration.hasValOrVar()) SymbolKind.Property else SymbolKind.Variable
    is KtTypeAlias -> SymbolKind.Class
    is KtTypeParameter -> SymbolKind.TypeParameter
    else -> SymbolKind.Variable
}
