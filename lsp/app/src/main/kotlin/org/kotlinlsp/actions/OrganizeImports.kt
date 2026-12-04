package org.kotlinlsp.actions

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import org.eclipse.lsp4j.TextEdit
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.resolution.KaCallableMemberCall
import org.jetbrains.kotlin.analysis.api.resolution.calls
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSamConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.idea.references.KtSimpleNameReference
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtImportList
import org.jetbrains.kotlin.psi.KtOperationExpression
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.kotlinlsp.common.isCancellation

fun organizeImportsEdits(ktFile: KtFile): List<TextEdit> {
    val importList = ktFile.importList ?: return emptyList()
    val directives = importList.imports
    if (directives.isEmpty()) return emptyList()
    if (importList.children.any { it is PsiComment }) return emptyList()

    val (used, unresolved) = analyze(ktFile) { usedNames(ktFile) }
    val keepOperators = unresolved.isNotEmpty()
    val packageName = ktFile.packageFqName
    val kept = directives
        .filter { directive -> isUsed(directive, used, unresolved, packageName, keepOperators) }
        .distinctBy { it.text.replace(WHITESPACE_REGEX, " ") }
        .sortedWith(compareBy({ group(it) }, { it.importPath?.pathStr ?: "" }))
    val text = kept.joinToString("\n") { it.text.trim() }

    val original = ktFile.text
    val start = importList.textRange.startOffset
    var end = importList.textRange.endOffset
    if (text.isEmpty()) while (end < original.length && original[end].isWhitespace()) end++
    val updated = original.substring(0, start) + text + original.substring(end)
    return minimalEdit(original, updated)
}

private val WHITESPACE_REGEX = Regex("\\s+")

private fun isUsed(directive: KtImportDirective, used: Set<FqName>, unresolved: Set<String>, packageName: FqName, keepOperators: Boolean): Boolean {
    val fqName = directive.importedFqName ?: return true
    if (directive.isAllUnder) return true
    val name = directive.aliasName ?: fqName.shortName().asString()
    if (keepOperators && (name in OPERATOR_NAMES || name.startsWith("component"))) return true
    if (directive.aliasName == null && fqName.parent() == packageName) return false
    return fqName in used || name in unresolved
}

fun importGroup(path: String, isAlias: Boolean): Int = when {
    isAlias -> 4
    path.startsWith("java.") -> 1
    path.startsWith("javax.") -> 2
    path.startsWith("kotlin.") -> 3
    else -> 0
}

private fun group(directive: KtImportDirective): Int =
    importGroup(directive.importedFqName?.asString() ?: "", directive.aliasName != null)

private fun KaSession.usedNames(ktFile: KtFile): Pair<Set<FqName>, Set<String>> {
    val used = HashSet<FqName>()
    val unresolved = HashSet<String>()
    ktFile.accept(object : PsiRecursiveElementWalkingVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element is KtImportList || element is KtPackageDirective) return
            for (reference in element.references) {
                if (reference !is KtReference) continue
                val symbols = try {
                    reference.resolveToSymbols()
                } catch (e: Throwable) {
                    if (isCancellation(e)) throw e
                    emptyList()
                }
                if (symbols.isEmpty()) {
                    if (reference is KtSimpleNameReference) unresolved += reference.expression.getReferencedName()
                    continue
                }
                for (symbol in symbols) {
                    var name = importableName(symbol)
                    while (name != null && !name.isRoot) {
                        used += name
                        name = if (symbol is KaClassLikeSymbol || symbol is KaConstructorSymbol) name.parent() else null
                    }
                }
            }
            if (element is KtOperationExpression || element is KtArrayAccessExpression || element is KtForExpression ||
                element is KtDestructuringDeclaration
            ) {
                val calls = try {
                    (element as KtElement).resolveToCall()?.calls.orEmpty()
                } catch (e: Throwable) {
                    if (isCancellation(e)) throw e
                    emptyList()
                }
                calls.filterIsInstance<KaCallableMemberCall<*, *>>()
                    .forEach { importableName(it.symbol)?.let(used::add) }
                if (element is KtDestructuringDeclaration) {
                    element.entries.forEach { entry ->
                        val entryCalls = try {
                            entry.resolveToCall()?.calls.orEmpty()
                        } catch (e: Throwable) {
                            if (isCancellation(e)) throw e
                            emptyList()
                        }
                        entryCalls.filterIsInstance<KaCallableMemberCall<*, *>>()
                            .forEach { importableName(it.symbol)?.let(used::add) }
                    }
                }
            }
            super.visitElement(element)
        }
    })
    return used to unresolved
}

private val OPERATOR_NAMES = setOf(
    "assign", "getValue", "setValue", "provideDelegate", "plus", "minus", "times", "div", "rem", "unaryPlus", "unaryMinus",
    "not", "inc", "dec", "contains", "get", "set", "invoke", "iterator", "next", "hasNext", "compareTo", "rangeTo",
    "rangeUntil", "plusAssign", "minusAssign", "timesAssign", "divAssign", "remAssign",
)

private fun importableName(symbol: KaSymbol): FqName? = when (symbol) {
    is KaConstructorSymbol -> symbol.containingClassId?.asSingleFqName()
    is KaSamConstructorSymbol -> symbol.callableId?.asSingleFqName()
    is KaClassLikeSymbol -> symbol.classId?.asSingleFqName()
    is KaCallableSymbol -> symbol.callableId?.asSingleFqName()
    else -> null
}
