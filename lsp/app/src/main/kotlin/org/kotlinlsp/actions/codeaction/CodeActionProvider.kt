package org.kotlinlsp.actions.codeaction

import org.eclipse.lsp4j.CodeAction

interface CodeActionProvider {

    fun isApplicable(context: CodeActionContext): Boolean

    fun createCodeActions(context: CodeActionContext): List<CodeAction>
}
