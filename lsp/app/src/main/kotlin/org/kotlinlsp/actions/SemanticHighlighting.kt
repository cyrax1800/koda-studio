package org.kotlinlsp.actions

import com.intellij.psi.util.PsiTreeUtil
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SemanticTokens
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaLocalVariableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.kotlinlsp.common.toLspRange

data class SemanticToken(
    val deltaLine: Int,
    val deltaStart: Int,
    val length: Int,
    val tokenType: Int,
    val tokenModifiers: Int
)

enum class TokenType(val value: Int) {
    NAMESPACE(0), CLASS(1), ENUM(2), INTERFACE(3), STRUCT(4), TYPE_PARAMETER(5), TYPE(6),
    PARAMETER(7), VARIABLE(8), PROPERTY(9), ENUM_MEMBER(10), DECORATOR(11), EVENT(12),
    FUNCTION(13), METHOD(14), MACRO(15), LABEL(16), COMMENT(17), STRING(18), KEYWORD(19),
    NUMBER(20), REGEXP(21), OPERATOR(22)
}

enum class TokenModifier(val value: Int) {
    DECLARATION(0), DEFINITION(1), READONLY(2), STATIC(3), DEPRECATED(4), ABSTRACT(5),
    ASYNC(6), MODIFICATION(7), DOCUMENTATION(8), DEFAULT_LIBRARY(9)
}

fun semanticHighlightingAction(ktFile: KtFile, resolve: Boolean = true): SemanticTokens {
    val tokens = mutableListOf<SemanticToken>()
    collectSemanticTokens(ktFile, tokens, resolve, range = null)
    return encodeTokens(tokens)
}

fun semanticHighlightingRangeAction(ktFile: KtFile, range: Range, resolve: Boolean = true): SemanticTokens {
    val tokens = mutableListOf<SemanticToken>()
    collectSemanticTokens(ktFile, tokens, resolve, range = range)
    return encodeTokens(tokens)
}

private fun encodeTokens(tokens: MutableList<SemanticToken>): SemanticTokens {
    val data = ArrayList<Int>(tokens.size * 5)
    var lastLine = 0
    var lastChar = 0

    for (token in tokens.sortedWith(compareBy({ it.deltaLine }, { it.deltaStart }))) {
        if (token.deltaLine == lastLine && token.deltaStart < lastChar) continue
        data.add(token.deltaLine - lastLine)
        if (token.deltaLine == lastLine) {
            data.add(token.deltaStart - lastChar)
        } else {
            data.add(token.deltaStart)
        }
        data.add(token.length)
        data.add(token.tokenType)
        data.add(token.tokenModifiers)

        lastLine = token.deltaLine
        lastChar = token.deltaStart
    }

    return SemanticTokens(data)
}

private fun isInRange(line: Int, char: Int, range: Range?): Boolean {
    if (range == null) return true
    val afterStart = line > range.start.line || (line == range.start.line && char >= range.start.character)
    val beforeEnd = line < range.end.line || (line == range.end.line && char <= range.end.character)
    return afterStart && beforeEnd
}

private fun collectSemanticTokens(
    ktFile: KtFile,
    tokens: MutableList<SemanticToken>,
    resolve: Boolean,
    range: Range?
) {
    if (resolve) {
        analyze(ktFile) {
            PsiTreeUtil.processElements(ktFile) { element ->
                when (element) {
                    is KtClass -> addClassToken(element, tokens, range)
                    is KtFunction -> addFunctionToken(element, tokens, range)
                    is KtProperty -> addPropertyToken(element, tokens, range)
                    is KtParameter -> addParameterToken(element, tokens, range)
                    is KtNameReferenceExpression -> addReferenceToken(element, tokens, range)
                }
                true
            }
        }
    } else {
        val declared = declaredKinds(ktFile)
        PsiTreeUtil.processElements(ktFile) { element ->
            when (element) {
                is KtClass -> addClassToken(element, tokens, range)
                is KtFunction -> addFunctionToken(element, tokens, range)
                is KtProperty -> addPropertyToken(element, tokens, range)
                is KtParameter -> addParameterToken(element, tokens, range)
                is KtTypeReference -> addTypeToken(element, tokens, range)
                is KtNameReferenceExpression -> addSyntacticReferenceToken(element, tokens, declared, range)
            }
            true
        }
    }
}

private fun addClassToken(element: KtClass, tokens: MutableList<SemanticToken>, filterRange: Range?) {
    val nameIdentifier = element.nameIdentifier ?: return
    val range = nameIdentifier.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    val tokenType = when {
        element.isInterface() -> TokenType.INTERFACE
        element.isEnum() -> TokenType.ENUM
        else -> TokenType.CLASS
    }

    var modifiers = 1 shl TokenModifier.DECLARATION.value
    if (element.hasModifier(KtTokens.ABSTRACT_KEYWORD)) {
        modifiers = modifiers or (1 shl TokenModifier.ABSTRACT.value)
    }

    tokens.add(SemanticToken(range.start.line, range.start.character, nameIdentifier.textLength, tokenType.value, modifiers))
}

private fun addFunctionToken(element: KtFunction, tokens: MutableList<SemanticToken>, filterRange: Range?) {
    val nameIdentifier = element.nameIdentifier ?: return
    val range = nameIdentifier.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    val tokenType = if (element.parent is KtFile) TokenType.FUNCTION else TokenType.METHOD
    var modifiers = 1 shl TokenModifier.DECLARATION.value
    if (element.hasModifier(KtTokens.ABSTRACT_KEYWORD)) {
        modifiers = modifiers or (1 shl TokenModifier.ABSTRACT.value)
    }

    tokens.add(SemanticToken(range.start.line, range.start.character, nameIdentifier.textLength, tokenType.value, modifiers))
}

private fun addPropertyToken(element: KtProperty, tokens: MutableList<SemanticToken>, filterRange: Range?) {
    val nameIdentifier = element.nameIdentifier ?: return
    val range = nameIdentifier.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    val tokenType = if (element.parent is KtFile) TokenType.VARIABLE else TokenType.PROPERTY
    var modifiers = 1 shl TokenModifier.DECLARATION.value
    if (!element.isVar) {
        modifiers = modifiers or (1 shl TokenModifier.READONLY.value)
    }

    tokens.add(SemanticToken(range.start.line, range.start.character, nameIdentifier.textLength, tokenType.value, modifiers))
}

private fun addParameterToken(element: KtParameter, tokens: MutableList<SemanticToken>, filterRange: Range?) {
    val nameIdentifier = element.nameIdentifier ?: return
    val range = nameIdentifier.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    val tokenType = if (element.hasValOrVar()) TokenType.PROPERTY else TokenType.PARAMETER
    var modifiers = 1 shl TokenModifier.DECLARATION.value
    if (element.hasValOrVar() && !element.isMutable) {
        modifiers = modifiers or (1 shl TokenModifier.READONLY.value)
    }

    tokens.add(SemanticToken(range.start.line, range.start.character, nameIdentifier.textLength, tokenType.value, modifiers))
}

private fun addTypeToken(element: KtTypeReference, tokens: MutableList<SemanticToken>, filterRange: Range?) {
    val typeElement = element.typeElement as? KtUserType ?: return
    val referenceExpression = typeElement.referenceExpression ?: return
    val range = referenceExpression.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    tokens.add(SemanticToken(range.start.line, range.start.character, referenceExpression.textLength, TokenType.TYPE.value, 0))
}

private fun KaSession.addReferenceToken(
    element: KtNameReferenceExpression,
    tokens: MutableList<SemanticToken>,
    filterRange: Range?
) {
    val range = element.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    val symbol = element.mainReference.resolveToSymbol()
    val (tokenType, modifiers) = when (symbol) {
        is KaClassLikeSymbol -> {
            val type = when (symbol) {
                is KaClassSymbol -> when (symbol.classKind) {
                    KaClassKind.CLASS -> TokenType.CLASS
                    KaClassKind.INTERFACE -> TokenType.INTERFACE
                    KaClassKind.ENUM_CLASS -> TokenType.ENUM
                    KaClassKind.OBJECT -> TokenType.CLASS
                    KaClassKind.ANNOTATION_CLASS -> TokenType.CLASS
                    else -> TokenType.CLASS
                }
                is KaTypeAliasSymbol -> TokenType.TYPE
                else -> TokenType.TYPE
            }
            type to 0
        }
        is KaFunctionSymbol -> {
            val type = if (symbol.containingSymbol == null) TokenType.FUNCTION else TokenType.METHOD
            type to 0
        }
        is KaPropertySymbol -> {
            val mods = if (!symbol.isVal) 0 else (1 shl TokenModifier.READONLY.value)
            TokenType.PROPERTY to mods
        }
        is KaLocalVariableSymbol -> TokenType.VARIABLE to 0
        is KaValueParameterSymbol -> TokenType.PARAMETER to 0
        else -> {
            if (element.parent is KtUserType) TokenType.TYPE to 0 else return
        }
    }

    tokens.add(SemanticToken(range.start.line, range.start.character, element.textLength, tokenType.value, modifiers))
}

private fun declaredKinds(ktFile: KtFile): Map<String, TokenType> {
    val kinds = HashMap<String, TokenType>()
    PsiTreeUtil.processElements(ktFile) { element ->
        val kind = when (element) {
            is KtClass -> when {
                element.isInterface() -> TokenType.INTERFACE
                element.isEnum() -> TokenType.ENUM
                else -> TokenType.CLASS
            }
            is KtObjectDeclaration -> TokenType.CLASS
            is KtTypeAlias -> TokenType.TYPE
            is KtNamedFunction -> if (element.parent is KtFile) TokenType.FUNCTION else TokenType.METHOD
            is KtProperty -> if (element.isLocal) TokenType.VARIABLE else TokenType.PROPERTY
            is KtParameter -> if (element.hasValOrVar()) TokenType.PROPERTY else TokenType.PARAMETER
            else -> null
        }
        if (kind != null) (element as KtNamedDeclaration).name?.let { kinds.putIfAbsent(it, kind) }
        true
    }
    return kinds
}

private fun addSyntacticReferenceToken(
    element: KtNameReferenceExpression,
    tokens: MutableList<SemanticToken>,
    declared: Map<String, TokenType>,
    filterRange: Range?
) {
    if (element.parent is KtUserType) return
    val name = element.getReferencedName()
    val range = element.textRange.toLspRange(element.containingFile)
    if (!isInRange(range.start.line, range.start.character, filterRange)) return

    if (PsiTreeUtil.getParentOfType(element, KtImportDirective::class.java, KtPackageDirective::class.java) != null) {
        if (name.firstOrNull()?.isUpperCase() != true) return
        tokens.add(SemanticToken(range.start.line, range.start.character, element.textLength, TokenType.CLASS.value, 0))
        return
    }
    val isCallee = (element.parent as? KtCallExpression)?.calleeExpression == element
    val ownKind = declared[name]
    val type = when {
        isCallee -> if (ownKind == TokenType.CLASS || ownKind == TokenType.ENUM) ownKind else if (ownKind == TokenType.METHOD) TokenType.METHOD else TokenType.FUNCTION
        ownKind != null -> ownKind
        name.firstOrNull()?.isUpperCase() == true -> TokenType.CLASS
        (element.parent as? KtQualifiedExpression)?.selectorExpression == element -> TokenType.PROPERTY
        else -> return
    }
    tokens.add(SemanticToken(range.start.line, range.start.character, element.textLength, type.value, 0))
}
