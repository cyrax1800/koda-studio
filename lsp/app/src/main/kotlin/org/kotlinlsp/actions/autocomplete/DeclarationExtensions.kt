package org.kotlinlsp.actions.autocomplete

import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionItemLabelDetails
import org.eclipse.lsp4j.InsertTextFormat
import org.kotlinlsp.common.LaunchOptions
import org.kotlinlsp.index.db.Declaration

fun Declaration.completionKind(): CompletionItemKind =
    when (this) {
        is Declaration.EnumEntry -> CompletionItemKind.EnumMember
        is Declaration.Class -> when (type) {
            Declaration.Class.Type.CLASS -> CompletionItemKind.Class
            Declaration.Class.Type.ABSTRACT_CLASS -> CompletionItemKind.Class
            Declaration.Class.Type.INTERFACE -> CompletionItemKind.Interface
            Declaration.Class.Type.ENUM_CLASS -> CompletionItemKind.Enum
            Declaration.Class.Type.OBJECT -> CompletionItemKind.Module
            Declaration.Class.Type.ANNOTATION_CLASS -> CompletionItemKind.Interface
            Declaration.Class.Type.TYPE_ALIAS -> CompletionItemKind.Interface
        }
        is Declaration.Function -> CompletionItemKind.Function
        is Declaration.Field -> CompletionItemKind.Field
    }

fun Declaration.details(): CompletionItemLabelDetails = when (this) {
    is Declaration.Class -> CompletionItemLabelDetails().apply {
        detail = " ($fqName)"
    }
    is Declaration.EnumEntry -> CompletionItemLabelDetails().apply {
        detail = ": $enumFqName"
    }
    is Declaration.Function -> CompletionItemLabelDetails().apply {
        detail = "(${parameters.joinToString(", ") { param -> "${param.name}: ${param.type}" }}): $returnType ($fqName)"
    }
    is Declaration.Field -> CompletionItemLabelDetails().apply {
        detail = ": $type ($fqName)"
    }
}

val Declaration.extensionReceiver: String?
    get() = when (this) {
        is Declaration.Function -> receiverFqName.takeIf { isExtension && isTopLevel && !isPrivate }
        is Declaration.Field -> receiverFqName.takeIf { isExtension && isTopLevel && !isPrivate }
        else -> null
    }?.takeIf { it.isNotEmpty() }

fun Declaration.insertInfo(): Pair<String, InsertTextFormat> = when (this) {
    is Declaration.Class -> name to InsertTextFormat.PlainText
    is Declaration.EnumEntry -> "${enumFqName.substringAfterLast('.')}.$name" to InsertTextFormat.PlainText
    is Declaration.Function ->
        callSnippet(name, parameters.map { SnippetParameter(it.name, isRequired = !it.hasDefault, isFunctional = "->" in it.type) }, LaunchOptions.namedArguments) to
            InsertTextFormat.Snippet
    is Declaration.Field -> name to InsertTextFormat.PlainText
}
