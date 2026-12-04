package org.kotlinlsp.actions

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.parentOfType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.symbols.pointers.KaSymbolPointer
import org.jetbrains.kotlin.asJava.elements.KtLightElement
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.kdoc.psi.impl.KDocName
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.kotlinlsp.common.CustomDispatcher
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.read
import org.kotlinlsp.common.toLspRange
import org.kotlinlsp.common.toOffset
import org.kotlinlsp.index.Index
import java.util.concurrent.ConcurrentLinkedQueue

private data class SymbolData(
    val pointer: KaSymbolPointer<KaDeclarationSymbol>,
    val name: String,
    val psi: PsiElement?,
)

fun findReferencesAction(
    project: Project,
    ktFile: KtFile,
    position: Position,
    index: Index,
    includeDeclaration: Boolean = true,
    checkCanceled: () -> Unit = {},
): List<Location>? {
    val targetData = project.read {
        val offset = position.toOffset(ktFile)
        val ktElement = ktFile.findElementAt(offset)?.parentOfType<KtElement>() ?: return@read null
        analyze(ktElement) {
            val symbol = when (ktElement) {
                is KtDeclaration -> ktElement.symbol
                else -> ktElement.mainReference?.resolveToSymbol() as? KaDeclarationSymbol
            } ?: return@analyze null

            val symbolPointer = symbol.createPointer()
            val symbolName = symbol.name?.asString() ?: when (ktElement) {
                is KtDeclaration -> ktElement.name
                else -> ktElement.text
            } ?: return@analyze null

            SymbolData(symbolPointer, symbolName, symbol.psi)
        }
    } ?: return null

    val targetSymbolPointer = targetData.pointer
    val targetSymbolName = targetData.name
    val references = ConcurrentLinkedQueue<Location>()

    val filesToSearch = project.read { index.sourceFilesMentioning(targetSymbolName) }

    runBlocking {
        filesToSearch.map { file ->
            async(CustomDispatcher.cpu) {
                try {
                    checkCanceled()
                    val fileReferences = project.read {
                        findReferencesInFile(file, targetSymbolPointer, targetSymbolName, includeDeclaration)
                    }
                    references.addAll(fileReferences)
                } catch (e: Throwable) {
                    if (isCancellation(e)) throw e
                }
            }
        }.awaitAll()
    }

    targetData.psi?.let { target ->
        for (javaFile in project.read { index.javaFilesMentioning(targetSymbolName) }) {
            checkCanceled()
            try {
                references.addAll(project.read { findJavaReferences(javaFile, target, targetSymbolName) })
            } catch (e: Throwable) {
                if (isCancellation(e)) throw e
            }
        }
    }

    return references.toList().ifEmpty { null }
}

private fun findReferencesInFile(
    ktFile: KtFile,
    targetSymbolPointer: KaSymbolPointer<KaDeclarationSymbol>,
    targetName: String,
    includeDeclaration: Boolean,
): List<Location> {
    val references = mutableListOf<Location>()

    analyze(ktFile) {
        val targetSymbol = targetSymbolPointer.restoreSymbol() ?: return@analyze
        val names = setOf(targetName) + ktFile.importDirectives
            .filter { it.importedFqName?.shortName()?.asString() == targetName }
            .mapNotNull { it.aliasName }
        val operator = targetName in OPERATOR_NAMES || COMPONENT_REGEX.matches(targetName)
        val referenceExpressions: List<KtElement> =
            (ktFile.collectDescendantsOfType<KtReferenceExpression>() + ktFile.collectDescendantsOfType<KDocName>())
                .filter { element ->
                    operator || when (element) {
                        is KtSimpleNameExpression -> element.getReferencedName() in names
                        is KDocName -> element.getNameText() in names
                        else -> false
                    }
                }

        for (refExpr in referenceExpressions) {
            try {
                val reference = when (refExpr) {
                    is KtReferenceExpression -> refExpr.mainReference
                    is KDocName -> refExpr.mainReference
                    else -> null
                } ?: continue
                val resolvedSymbol = reference.resolveToSymbol() as? KaDeclarationSymbol
                val matches = resolvedSymbol != null && (resolvedSymbol == targetSymbol ||
                    (resolvedSymbol is KaConstructorSymbol && resolvedSymbol.containingSymbol == targetSymbol))
                if (matches) {
                    references.add(Location().apply {
                        uri = ktFile.virtualFile.url.normalizeUri()
                        range = refExpr.textRange.toLspRange(ktFile)
                    })
                }
            } catch (e: Throwable) {
                if (isCancellation(e)) throw e
            }
        }

        if (includeDeclaration) {
            val declarations = ktFile.collectDescendantsOfType<KtDeclaration>()
                .filter { it.name == targetName }
            for (decl in declarations) {
                try {
                    val declSymbol = decl.symbol
                    if (declSymbol == targetSymbol) {
                        val name = (decl as? PsiNameIdentifierOwner)?.nameIdentifier ?: decl
                        references.add(Location().apply {
                            uri = ktFile.virtualFile.url.normalizeUri()
                            range = name.textRange.toLspRange(ktFile)
                        })
                    }
                } catch (e: Throwable) {
                    if (isCancellation(e)) throw e
                }
            }
        }
    }

    return references
}

private fun findJavaReferences(javaFile: PsiJavaFile, target: PsiElement, name: String): List<Location> {
    return PsiTreeUtil.collectElementsOfType(javaFile, PsiJavaCodeReferenceElement::class.java)
        .filter { it.referenceName == name }
        .filter { reference ->
            val resolved = reference.resolve() ?: return@filter false
            val origin = kotlinOrigin(resolved) ?: (resolved as? PsiMethod)?.takeIf { it.isConstructor }?.containingClass?.let(::kotlinOrigin)
            origin == target
        }
        .map { reference ->
            val range = reference.referenceNameElement?.textRange ?: reference.textRange
            Location(javaFile.virtualFile.url.normalizeUri(), range.toLspRange(javaFile))
        }
}

private fun kotlinOrigin(element: PsiElement): PsiElement? =
    (element as? KtLightElement<*, *>)?.kotlinOrigin ?: element.navigationElement.takeIf { it is KtElement }

private val COMPONENT_REGEX = Regex("component[0-9]+")

private val OPERATOR_NAMES = setOf(
    "plus", "minus", "times", "div", "rem", "mod", "rangeTo", "rangeUntil", "contains", "get", "set", "invoke",
    "compareTo", "equals", "inc", "dec", "unaryPlus", "unaryMinus", "not", "plusAssign", "minusAssign", "timesAssign",
    "divAssign", "remAssign", "getValue", "setValue", "provideDelegate", "iterator", "next", "hasNext",
)
