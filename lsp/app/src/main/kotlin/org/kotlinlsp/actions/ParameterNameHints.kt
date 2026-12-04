package org.kotlinlsp.actions

import com.intellij.openapi.util.TextRange
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.common.toLspRange

fun KaSession.parameterNameHints(ktFile: KtFile, visible: TextRange, mode: String): List<InlayHint> {
    if (mode != "literals" && mode != "all") return emptyList()
    val hints = mutableListOf<InlayHint>()
    for (call in ktFile.collectDescendantsOfType<KtCallElement>()) {
        if (call is KtAnnotationEntry || !call.textRange.intersects(visible)) continue
        val positional = call.valueArguments.filter { it !is KtLambdaArgument && it.getArgumentName() == null }
            .mapNotNull { it.getArgumentExpression() }
            .filter { mode == "all" || isLiteral(it) }
        if (positional.isEmpty()) continue
        val resolved = try {
            call.resolveToCall()?.successfulFunctionCallOrNull()
        } catch (e: Throwable) {
            if (isCancellation(e)) throw e
            null
        } ?: continue
        if (!resolved.symbol.hasStableParameterNames) continue
        val mapping = resolved.valueArgumentMapping
        for (argument in positional) {
            val name = mapping[argument]?.name?.asString() ?: continue
            if ((argument as? KtNameReferenceExpression)?.getReferencedName() == name) continue
            val start = argument.textRange.startOffset
            hints += InlayHint(TextRange(start, start).toLspRange(ktFile).start, Either.forLeft("$name:")).apply {
                kind = InlayHintKind.Parameter
                paddingRight = true
            }
        }
    }
    return hints
}

private fun isLiteral(expression: KtExpression): Boolean = when (expression) {
    is KtConstantExpression, is KtStringTemplateExpression -> true
    is KtPrefixExpression -> expression.baseExpression is KtConstantExpression
    else -> false
}
