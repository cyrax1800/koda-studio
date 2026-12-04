package org.kotlinlsp.actions.autocomplete

import com.intellij.psi.PsiElement
import com.intellij.psi.util.parentOfType
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.db.adapters.get
import org.kotlinlsp.index.db.file
import org.kotlinlsp.index.queries.subpackageNames

fun autoCompletionImport(ktFile: KtFile, offset: Int, index: Index, leaf: PsiElement): Sequence<CompletionItem> {
    val (basePackage, prefix) = parseImportPrefix(ktFile, offset, leaf)

    val packageItems = index
        .subpackageNames(basePackage)
        .asSequence()
        .filter { prefix.isEmpty() || it.startsWith(prefix, ignoreCase = true) }
        .map { segment ->
            CompletionItem().apply {
                label = segment
                kind = CompletionItemKind.Module
                insertText = segment
                additionalTextEdits = emptyList()
            }
        }

    val declarationItems = if (basePackage.isEmpty()) {
        emptySequence()
    } else {
        index.query { db ->
            val files = db.filesOfPackage(basePackage)
            files.asSequence()
                .mapNotNull { path -> db.file(path) }
                .flatMap { file -> file.declarationKeys.asSequence() }
                .mapNotNull { key -> db.declarationsDb.get<Declaration>(key) }
                .filter {
                    when (it) {
                        is Declaration.Function -> it.isTopLevel && !it.isPrivate
                        is Declaration.Field -> it.isTopLevel && !it.isPrivate
                        is Declaration.Class -> it.isTopLevel && !it.isPrivate
                        else -> true
                    }
                }
                .filter { prefix.isEmpty() || it.name.startsWith(prefix, ignoreCase = true) }
                .distinctBy { it.name }
                .map { decl ->
                    CompletionItem().apply {
                        label = decl.name
                        labelDetails = decl.details()
                        kind = decl.completionKind()
                        insertText = decl.name
                        additionalTextEdits = emptyList()
                    }
                }
                .toList()
                .asSequence()
        }
    }

    return packageItems + declarationItems
}

private fun parseImportPrefix(ktFile: KtFile, offset: Int, leaf: PsiElement): Pair<String, String> {
    val directive = leaf as? KtImportDirective ?: leaf.parentOfType<KtImportDirective>(withSelf = true)
    val start = directive?.textRange?.startOffset ?: return "" to ""
    val safeEnd = offset.coerceIn(start, ktFile.textLength)
    val before = ktFile.text.substring(start, safeEnd)
    val typed = before
        .substringAfter("import", "")
        .substringBefore(" as")
        .trim()
        .trimEnd('*')
        .trim()
    if (typed.isEmpty()) return "" to ""
    return if (typed.endsWith('.')) {
        typed.removeSuffix(".") to ""
    } else {
        val lastDot = typed.lastIndexOf('.')
        if (lastDot < 0) "" to typed else typed.substring(0, lastDot) to typed.substring(lastDot + 1)
    }
}
