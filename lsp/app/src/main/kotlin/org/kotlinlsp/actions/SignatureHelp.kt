package org.kotlinlsp.actions

import com.intellij.psi.util.parentsOfType
import org.eclipse.lsp4j.ParameterInformation
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.Tuple
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.types.Variance
import org.kotlinlsp.actions.autocomplete.parameterNames
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.queries.getCompletions

@OptIn(KaExperimentalApi::class)
fun signatureHelpAction(ktFile: KtFile, offset: Int, index: Index): SignatureHelp? {
    val element = ktFile.findElementAt((offset - 1).coerceAtLeast(0)) ?: return null
    val list = element.parentsOfType<KtValueArgumentList>(withSelf = true).firstOrNull { list ->
        offset > list.textRange.startOffset && (list.rightParenthesis == null || offset <= list.rightParenthesis!!.textRange.startOffset)
    } ?: return null
    val call = list.parent as? KtCallElement ?: return null

    return analyze(call) {
        val candidates = try {
            call.resolveToCallCandidates()
        } catch (e: Throwable) {
            if (isCancellation(e)) throw e
            emptyList()
        }.mapNotNull { info ->
            val function = (info.candidate as? KaFunctionCall<*>)?.symbol as? KaFunctionSymbol
            function?.let { it to info.isInBestCandidates }
        }
            .distinctBy { (function, _) -> function }
            .ifEmpty { byName(call, index).map { it to false } }
        if (candidates.isEmpty()) return@analyze null

        val arguments = list.arguments
        val current = arguments.indexOfFirst { offset <= it.textRange.endOffset }.let { if (it < 0) arguments.size else it }
        val before = list.text.substring(0, (offset - list.textRange.startOffset).coerceIn(0, list.textLength))
        val (typedPosition, lastCommaIdx) = scanTopLevelCommas(before)
        val position = maxOf(current, typedPosition).coerceAtLeast(0)
        val currentSlice = if (lastCommaIdx >= 0) before.substring(lastCommaIdx + 1) else before.removePrefix("(")
        val currentName = arguments.getOrNull(position)?.getArgumentName()?.asName?.asString()
            ?: NAMED.find(currentSlice)?.groupValues?.get(1)

        val signatures = candidates.map { (function, _) -> signatureOf(function) }
        val activeSignature = candidates.indexOfFirst { it.second }.takeIf { it >= 0 }
            ?: candidates.indexOfFirst { (function, _) -> function.valueParameters.size > position }.coerceAtLeast(0)
        val active = candidates[activeSignature].first
        val activeParameter = currentName?.let { name -> parameterNames(active).indexOf(name) }
            ?.takeIf { it >= 0 }
            ?: position.coerceAtMost(active.valueParameters.lastIndex.coerceAtLeast(0))
        SignatureHelp(signatures, activeSignature, activeParameter)
    }
}

internal fun scanTopLevelCommas(argumentListPrefix: String): Pair<Int, Int> {
    var commas = 0
    var lastComma = -1
    var paren = 0
    var bracket = 0
    var brace = 0
    var angle = 0
    var inString = false
    var inChar = false
    var escaped = false
    val startIdx = if (argumentListPrefix.startsWith("(")) 1 else 0

    for (i in startIdx until argumentListPrefix.length) {
        val ch = argumentListPrefix[i]
        if (escaped) {
            escaped = false
            continue
        }
        if (inString) {
            if (ch == '\\') escaped = true
            else if (ch == '"') inString = false
            continue
        }
        if (inChar) {
            if (ch == '\\') escaped = true
            else if (ch == '\'') inChar = false
            continue
        }
        when (ch) {
            '"' -> inString = true
            '\'' -> inChar = true
            '(' -> paren++
            ')' -> if (paren > 0) paren--
            '[' -> bracket++
            ']' -> if (bracket > 0) bracket--
            '{' -> brace++
            '}' -> if (brace > 0) brace--
            '<' -> angle++
            '>' -> if (angle > 0) angle--
            ',' -> if (paren == 0 && bracket == 0 && brace == 0 && angle == 0) {
                commas++
                lastComma = i
            }
        }
    }
    return commas to lastComma
}

private fun KaSession.byName(call: KtCallElement, index: Index): List<KaFunctionSymbol> {
    val name = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return emptyList()
    val declarations = runCatching { index.getCompletions(name).filter { it.name == name }.take(50).toList() }.getOrDefault(emptyList())
    val packages = declarations.mapNotNull { (it as? Declaration.Function)?.takeIf { f -> f.isTopLevel && !f.isPrivate }?.fqName?.substringBeforeLast('.', "") }.distinct()
    val functions = packages.flatMap { findTopLevelCallables(FqName(it), Name.identifier(name)).filterIsInstance<KaNamedFunctionSymbol>() }
    val constructors = declarations.filterIsInstance<Declaration.Class>().filter { it.isTopLevel && !it.isPrivate }
        .mapNotNull { findClass(ClassId.topLevel(FqName(it.fqName))) }
        .flatMap { it.declaredMemberScope.constructors }
    return (functions + constructors).distinct()
}

private val NAMED = Regex("""(\w+)\s*=\s*[^=]*$""")

@OptIn(KaExperimentalApi::class)
private fun KaSession.signatureOf(function: KaFunctionSymbol): SignatureInformation {
    val name = when (function) {
        is KaConstructorSymbol -> function.containingClassId?.shortClassName?.asString() ?: "constructor"
        is KaNamedFunctionSymbol -> function.name.asString()
        else -> "function"
    }
    val typeParameters = (function as? KaNamedFunctionSymbol)?.typeParameters.orEmpty()
        .takeIf { it.isNotEmpty() }
        ?.joinToString(", ", "<", ">") { parameter ->
            val bound = parameter.upperBounds.firstOrNull { !(it.isAnyType && it.isMarkedNullable) }
            parameter.name.asString() + (bound?.let { ": ${render(it)}" } ?: "")
        } ?: ""
    val label = StringBuilder("$name$typeParameters(")
    val names = parameterNames(function)
    val parameters = function.valueParameters.mapIndexed { i, parameter ->
        if (i > 0) label.append(", ")
        val start = label.length
        label.append(parameterText(parameter, names.getOrNull(i)))
        ParameterInformation().apply { this.label = Either.forRight(Tuple.two(start, label.length)) }
    }
    label.append(")")
    if (!function.returnType.isUnitType) label.append(": ").append(render(function.returnType))
    return SignatureInformation(label.toString()).apply { this.parameters = parameters }
}

@OptIn(KaExperimentalApi::class)
private fun KaSession.parameterText(parameter: KaValueParameterSymbol, name: String?): String {
    val vararg = if (parameter.isVararg) "vararg " else ""
    val text = "$vararg${name ?: parameter.name.asString()}: ${render(parameter.returnType)}"
    if (!parameter.hasDefaultValue) return text
    val default = (parameter.psi as? KtParameter)?.defaultValue?.text?.takeIf { it.length <= 40 } ?: "…"
    return "$text = $default"
}

@OptIn(KaExperimentalApi::class)
private fun KaSession.render(type: KaType): String = type.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
