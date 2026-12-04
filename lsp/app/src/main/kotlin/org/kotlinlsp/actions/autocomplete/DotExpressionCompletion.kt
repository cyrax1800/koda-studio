package org.kotlinlsp.actions.autocomplete

import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemLabelDetails
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaScopeKind
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.queries.getCompletions

@OptIn(KaExperimentalApi::class)
fun autoCompletionDotExpression(
    ktFile: KtFile,
    offset: Int,
    index: Index,
    completingElement: KtQualifiedExpression,
    prefix: String,
    onPartial: () -> Unit = {},
    smart: Boolean = false,
): Sequence<CompletionItem> {
    var expectation: Expectation? = null
    val matches = { name: Name -> name.asString().startsWith(prefix, ignoreCase = true) }
    val (receiverNames, members) = analyze(completingElement) {
        val receiver = completingElement.receiverExpression

        val receiverName = when (receiver) {
            is KtNameReferenceExpression -> receiver
            is KtDotQualifiedExpression -> receiver.selectorExpression as? KtNameReferenceExpression
            else -> null
        }
        val resolved = receiverName?.mainReference?.resolveToSymbol()

        if (resolved == null) {
            val chain = qualifiedUpperChain(receiver)
            if (chain != null) {
                val items = unimportedClassMembers(ktFile, chain, index, matches)
                if (items.isNotEmpty()) return@analyze emptySet<String>() to items
            }
        }
        val classSymbol = resolved as? KaClassSymbol

        val isObjectOrCompanion = classSymbol?.classKind == KaClassKind.OBJECT ||
            classSymbol?.classKind == KaClassKind.COMPANION_OBJECT
        val namesType = classSymbol != null && !isObjectOrCompanion
        val type = when {
            namesType -> (classSymbol as? KaNamedClassSymbol)?.companionObject?.defaultType
            isObjectOrCompanion -> receiver.expressionType ?: classSymbol?.defaultType
            else -> receiver.expressionType
        }
        val items = LinkedHashMap<String, CompletionItem>()
        val add = { item: CompletionItem? -> if (item != null) items.putIfAbsent(item.label + (item.labelDetails?.detail ?: ""), item) }

        expectation = expectationAt(completingElement, offset)
        if (type != null) {
            type.scope?.getCallableSignatures(matches)?.forEach { add(callableItem(it, expectation)) }
            type.syntheticJavaPropertiesScope?.getCallableSignatures(matches)?.forEach { add(callableItem(it, expectation)) }
        }
        if (classSymbol != null) {
            val ownerForNested = if (classSymbol.classKind == KaClassKind.COMPANION_OBJECT) {
                classSymbol.containingDeclaration as? KaClassSymbol ?: classSymbol
            } else {
                classSymbol
            }
            ownerForNested.staticMemberScope.classifiers(matches).filter { isVisibleNested(it) }.forEach {
                add(
                    classifierItem(it)?.apply { sortText = "0$label" }
                        .let { item -> rank(item, (it as? KaClassSymbol)?.takeIf { s -> s.classKind == KaClassKind.OBJECT }?.defaultType, expectation) }
                )
            }
            ownerForNested.staticMemberScope.callables(matches).forEach { add(callableItem(it.asSignature(), expectation)) }
            (ownerForNested as? KaNamedClassSymbol)?.companionObject?.let { companion ->
                companion.memberScope.callables(matches).forEach { add(callableItem(it.asSignature(), expectation)) }
            }
        }
        if (type != null) {
            val receiverClasses = ReceiverClasses(this, type)
            for (scopeWithKind in ktFile.scopeContext(completingElement).scopes) {
                if (scopeWithKind.kind is KaScopeKind.TypeScope) continue

                val defaultImport = scopeWithKind.kind is KaScopeKind.DefaultSimpleImportingScope ||
                    scopeWithKind.kind is KaScopeKind.DefaultStarImportingScope
                if (prefix.isEmpty() && defaultImport) {
                    onPartial()
                    for (name in COMMON_EXTENSIONS) {
                        for (symbol in scopeWithKind.scope.callables(name)) {
                            if (symbol.isExtension && acceptsReceiver(symbol, receiverClasses)) add(callableItem(symbol.asSignature(), expectation))
                        }
                    }
                    continue
                }
                for (symbol in scopeWithKind.scope.callables(matches)) {
                    if (symbol.isExtension && acceptsReceiver(symbol, receiverClasses)) add(callableItem(symbol.asSignature(), expectation))
                }
                if (items.size >= MAX_COMPLETION_ITEMS) break
            }
        }
        (type?.let { receiverClassNames(it) } ?: emptySet()) to items.values.toList()
    }

    val fitting = expectation
    if (smart && fitting != null) return members.filter { it in fitting.matched }.asSequence()
    if (prefix.isEmpty() || receiverNames.isEmpty()) return members.asSequence()

    val known = members.mapTo(HashSet()) { it.label }
    val imports = ImportInserter(ktFile)
    val external = indexPrefixCandidates(index, prefix)
        .filter { it.name !in known && it.extensionReceiver?.let(::shortTypeName) in receiverNames }
        .distinctBy { declarationFqName(it) + overloadKey(it) }
        .mapNotNull { decl ->
            val fqName = declarationFqName(decl)
            val edit = imports.editFor(fqName) ?: return@mapNotNull null
            val (inserted, insertionType) = decl.insertInfo()
            CompletionItem().apply {
                label = decl.name
                labelDetails = CompletionItemLabelDetails().apply {
                    detail = when (decl) {
                        is Declaration.Function -> "(${decl.parameters.joinToString(", ") { "${it.name}: ${it.type}" }})"
                        is Declaration.Field -> ": ${decl.type}"
                        else -> null
                    }
                    description = fqName.substringBeforeLast('.', "")
                }
                kind = decl.completionKind()
                insertText = inserted
                insertTextFormat = insertionType
                additionalTextEdits = listOf(edit)
                sortText = "4${decl.name}"
            }
        }
        .take(MAX_COMPLETION_ITEMS)
    return members.asSequence() + external
}

private fun qualifiedUpperChain(expr: org.jetbrains.kotlin.psi.KtExpression): List<String>? {
    val parts = mutableListOf<String>()
    var cur: org.jetbrains.kotlin.psi.KtExpression? = expr
    while (cur != null) {
        when (cur) {
            is KtNameReferenceExpression -> {
                parts += cur.getReferencedName()
                cur = null
            }
            is KtDotQualifiedExpression -> {
                val sel = cur.selectorExpression as? KtNameReferenceExpression ?: return null
                parts += sel.getReferencedName()
                cur = cur.receiverExpression
            }
            else -> return null
        }
    }
    if (parts.isEmpty()) return null
    parts.reverse()
    return if (parts.first().firstOrNull()?.isUpperCase() == true) parts else null
}

private fun KaSession.unimportedClassMembers(
    ktFile: KtFile,
    chain: List<String>,
    index: Index,
    matches: (Name) -> Boolean,
): List<CompletionItem> {
    val topName = chain.first()
    val classes = runCatching { index.getCompletions(topName).filter { it.name == topName }.take(50).toList() }.getOrDefault(emptyList())
        .filterIsInstance<Declaration.Class>()
        .filter { it.isTopLevel && !it.isPrivate }
        .map { it.fqName }
        .filterNot(::isJdkInternal)
        .distinct()
        .sortedWith(compareBy({ importPreference(it) }, { it.length }, { it }))
    val imports = ImportInserter(ktFile)
    val items = LinkedHashMap<String, CompletionItem>()
    val nestedRelative = chain.joinToString(".")
    for (fqName in classes) {
        val pkg = FqName(fqName.substringBeforeLast('.', ""))
        val targetId = if (chain.size == 1) ClassId.topLevel(FqName(fqName)) else ClassId(pkg, FqName(nestedRelative), false)
        val symbol = findClass(targetId) as? KaNamedClassSymbol ?: continue
        val edit = imports.editFor(fqName)
        val nested = symbol.staticMemberScope.classifiers(matches).filter { isVisibleNested(it) }
        for (classifier in nested) {
            val item = classifierItem(classifier) ?: continue
            item.labelDetails = (item.labelDetails ?: CompletionItemLabelDetails()).apply { description = fqName }
            item.additionalTextEdits = listOfNotNull(edit)
            item.sortText = "0${item.label}"
            items.putIfAbsent(fqName + item.label, item)
        }
        val callables = when (symbol.classKind) {
            KaClassKind.OBJECT, KaClassKind.COMPANION_OBJECT -> symbol.memberScope.callables(matches)
            else -> symbol.staticMemberScope.callables(matches) + symbol.companionObject?.memberScope?.callables(matches).orEmpty()
        }
        for (callable in callables) {
            if (callable.visibility != KaSymbolVisibility.PUBLIC) continue
            val item = callableItem(callable.asSignature(), null) ?: continue
            item.labelDetails = (item.labelDetails ?: CompletionItemLabelDetails()).apply { description = fqName }
            item.additionalTextEdits = listOfNotNull(edit)
            items.putIfAbsent(fqName + item.label + (item.labelDetails?.detail ?: ""), item)
        }
    }
    return items.values.take(MAX_COMPLETION_ITEMS)
}

private val COMMON_EXTENSIONS = listOf(
    "let", "also", "apply", "run", "takeIf", "takeUnless", "to", "runCatching",
    "map", "mapNotNull", "filter", "filterNot", "filterIsInstance", "forEach", "forEachIndexed", "first", "firstOrNull",
    "last", "lastOrNull", "find", "any", "all", "none", "count", "sumOf", "groupBy", "associateBy", "associate",
    "sortedBy", "sortedByDescending", "distinct", "distinctBy", "flatMap", "joinToString", "toList", "toMutableList",
    "toSet", "toMap", "getOrNull", "getOrElse", "orEmpty", "isNullOrEmpty", "isNullOrBlank", "isNotEmpty", "isEmpty",
    "isNotBlank", "isBlank", "lowercase", "uppercase", "trim", "split", "replace", "contains", "startsWith", "endsWith",
    "substringBefore", "substringAfter", "toInt", "toIntOrNull", "toLong", "toDouble", "toBoolean", "format",
    "removeLastOrNull", "removeFirstOrNull", "plus", "minus", "zip", "chunked", "windowed", "take", "drop",
    "collect", "onEach", "catch", "launchIn", "stateIn", "first", "combine", "flowOn",
).distinct().map { Name.identifier(it) }
