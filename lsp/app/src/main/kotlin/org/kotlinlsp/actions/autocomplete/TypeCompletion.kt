package org.kotlinlsp.actions.autocomplete

import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionItemLabelDetails
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassifierSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.KaPackageSymbol
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtUserType
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.queries.getCompletions

fun typeCompletion(
    ktFile: KtFile,
    offset: Int,
    index: Index,
    userType: KtUserType,
    prefix: String,
    onPartial: () -> Unit,
): Sequence<CompletionItem> {
    val matches = { name: Name -> name.asString().startsWith(prefix, ignoreCase = true) }
    val qualifier = userType.qualifier
        ?: return autoCompletionGeneric(ktFile, offset, index, userType, prefix, onPartial, typesOnly = true)

    val packageName = analyze(userType) {
        when (val target = qualifier.referenceExpression?.mainReference?.resolveToSymbol()) {

            is KaClassSymbol -> return target.staticMemberScope.classifiers(matches)
                .filter { isVisibleNested(it) }
                .mapNotNull { classifierItem(it)?.apply { sortText = "0$label" } }
                .toList().asSequence()
            is KaPackageSymbol -> target.fqName.asString()
            else -> null
        }
    } ?: return emptySequence()

    if (prefix.isEmpty()) {
        onPartial()
        return emptySequence()
    }
    return indexPrefixCandidates(index, prefix)
        .filterIsInstance<Declaration.Class>()
        .filter { it.isTopLevel && !it.isPrivate && it.fqName == "$packageName.${it.name}" }
        .distinctBy { it.fqName }
        .take(MAX_COMPLETION_ITEMS)
        .map { declaration ->
            CompletionItem(declaration.name).apply {
                kind = declaration.completionKind()
                labelDetails = CompletionItemLabelDetails().apply { description = packageName }
                insertText = declaration.name
                sortText = "0${declaration.name}"
            }
        }
}

fun isVisibleNested(symbol: KaClassifierSymbol): Boolean {
    val visibility = (symbol as? KaClassSymbol)?.visibility ?: return true
    return visibility == KaSymbolVisibility.PUBLIC || visibility == KaSymbolVisibility.PROTECTED
}
