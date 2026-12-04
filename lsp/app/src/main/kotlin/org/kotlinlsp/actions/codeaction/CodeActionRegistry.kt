package org.kotlinlsp.actions.codeaction

import org.eclipse.lsp4j.CodeAction

class CodeActionRegistry {
    private val providers = mutableListOf<CodeActionProvider>()

    fun registerProvider(provider: CodeActionProvider) {
        providers.add(provider)
    }

    fun getCodeActions(context: CodeActionContext): List<CodeAction> {
        return providers
            .filter { it.isApplicable(context) }
            .flatMap { it.createCodeActions(context) }
            .distinctBy { it.title }
    }

    fun getProviderCount(): Int = providers.size

    companion object {
        fun createDefault(): CodeActionRegistry {
            val registry = CodeActionRegistry()
            registry.registerProvider(org.kotlinlsp.actions.codeaction.providers.AddImportFactory())
            registry.registerProvider(org.kotlinlsp.actions.codeaction.providers.ImplementMembersFactory())
            return registry
        }
    }
}
