package org.kotlinlsp.actions.codeaction

import com.intellij.openapi.progress.ProcessCanceledException
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit

abstract class CodeActionFactory : CodeActionProvider {

    protected fun createWorkspaceEdit(uri: String, edits: List<TextEdit>): WorkspaceEdit {
        return WorkspaceEdit(mapOf(uri to edits))
    }

    protected fun createCodeAction(
        title: String,
        kind: String = CodeActionKind.QuickFix,
        edit: WorkspaceEdit,
        isPreferred: Boolean = false
    ): CodeAction {
        return CodeAction().apply {
            this.title = title
            this.kind = kind
            this.edit = edit
            this.isPreferred = isPreferred
        }
    }

    final override fun createCodeActions(context: CodeActionContext): List<CodeAction> {
        if (!isApplicable(context)) return emptyList()

        return try {
            doCreateCodeActions(context)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    protected abstract fun doCreateCodeActions(context: CodeActionContext): List<CodeAction>
}
