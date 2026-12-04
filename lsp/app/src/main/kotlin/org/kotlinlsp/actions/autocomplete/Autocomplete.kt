package org.kotlinlsp.actions.autocomplete

import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.parentOfType
import org.eclipse.lsp4j.CompletionItem
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtImportList
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtUserType
import org.kotlinlsp.index.Index

private val WORD_BEFORE_CURSOR = Regex("[\\p{L}\\p{N}_]*$")

fun autocompleteAction(
    ktFile: KtFile,
    offset: Int,
    index: Index,
    onPartial: () -> Unit = {},
    smart: Boolean = false
): Sequence<CompletionItem> {
    val safeOffset = offset.coerceIn(0, ktFile.textLength)
    val tokenBefore = if (safeOffset > 0) ktFile.findElementAt(safeOffset - 1) else null
    val importDirective = tokenBefore?.parentOfType<KtImportDirective>(withSelf = true)
        ?: ktFile.findElementAt(safeOffset)?.parentOfType<KtImportDirective>(withSelf = true)
    if (importDirective != null) {
        return autoCompletionImport(ktFile, safeOffset, index, importDirective)
    }
    val packageDirective = tokenBefore?.parentOfType<KtPackageDirective>(withSelf = true)
        ?: ktFile.findElementAt(safeOffset)?.parentOfType<KtPackageDirective>(withSelf = true)
    if (packageDirective != null) {
        return autoCompletionPackage(ktFile, safeOffset, index, packageDirective)
    }

    labelCompletion(ktFile, safeOffset)?.let { return it.asSequence() }

    typeCompletionTarget(ktFile, safeOffset)?.let { userType ->
        val prefix = WORD_BEFORE_CURSOR.find(ktFile.text.substring(0, safeOffset))?.value.orEmpty()
        return typeCompletion(ktFile, safeOffset, index, userType, prefix, onPartial)
    }
    qualifiedCompletionTarget(ktFile, safeOffset)?.let { (expression, prefix) ->
        return autoCompletionDotExpression(ktFile, safeOffset, index, expression, prefix, onPartial, smart)
    }

    var leaf = tokenBefore?.takeIf { it.node.elementType == KtTokens.IDENTIFIER && it.textRange.endOffset == safeOffset }
        ?: ktFile.findElementAt(safeOffset)
        ?: return emptySequence()
    while (leaf.text == "" || leaf is PsiWhiteSpace) {
        leaf = leaf.prevSibling ?: break
    }

    if (leaf is KtProperty) {
        leaf = leaf.children.find { it is KtNameReferenceExpression } ?: leaf
    }

    val prefix = WORD_BEFORE_CURSOR.find(ktFile.text.substring(0, safeOffset))?.value.orEmpty()
    val completingElement = leaf.parentOfType<KtElement>() ?: ktFile
    if ((completingElement is KtNamedFunction || completingElement is KtProperty) &&
        (completingElement as KtNamedDeclaration).nameIdentifier == leaf
    ) {
        if (completingElement.parent !is org.jetbrains.kotlin.psi.KtClassBody) return emptySequence()
        return analyze(completingElement) { overrideItems(ktFile, completingElement, prefix, safeOffset) }.asSequence()
    }
    if (completingElement is KtNameReferenceExpression) {
        return if (completingElement.parent is KtQualifiedExpression) {
            autoCompletionDotExpression(ktFile, safeOffset, index, completingElement.parent as KtQualifiedExpression, prefix, onPartial, smart)
        } else {
            autoCompletionGeneric(ktFile, safeOffset, index, completingElement, prefix, onPartial, smart)
        }
    }

    if (completingElement is KtQualifiedExpression) {
        return autoCompletionDotExpression(ktFile, safeOffset, index, completingElement, prefix, onPartial, smart)
    }

    if (completingElement is KtImportList) {
        return autoCompletionImport(ktFile, safeOffset, index, leaf)
    }

    return autoCompletionGeneric(ktFile, safeOffset, index, completingElement, prefix, onPartial, smart)
}

private fun typeCompletionTarget(ktFile: KtFile, offset: Int): KtUserType? {
    if (offset == 0) return null
    val token = ktFile.findElementAt(offset - 1) ?: return null
    return when (token.node.elementType) {
        KtTokens.DOT -> token.parent as? KtUserType
        KtTokens.IDENTIFIER -> ((token.parent as? KtNameReferenceExpression)?.parent as? KtUserType)
            ?.takeIf { token.textRange.endOffset == offset }
        else -> null
    }
}

private fun qualifiedCompletionTarget(ktFile: KtFile, offset: Int): Pair<KtQualifiedExpression, String>? {
    if (offset == 0) return null
    val token = ktFile.findElementAt(offset - 1) ?: return null
    val type = token.node.elementType
    if (type == KtTokens.DOT || type == KtTokens.SAFE_ACCESS) {
        val qualified = token.parent as? KtQualifiedExpression ?: return null
        return qualified to ""
    }
    if (type == KtTokens.IDENTIFIER) {
        val name = token.parent as? KtNameReferenceExpression ?: return null
        val qualified = name.parent as? KtQualifiedExpression ?: return null
        if (qualified.selectorExpression != name) return null
        return qualified to token.text.substring(0, (offset - token.textRange.startOffset).coerceIn(0, token.textLength))
    }
    return null
}
