package org.kotlinlsp.actions.autocomplete

import com.github.benmanes.caffeine.cache.Caffeine
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemLabelDetails
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaScopeKind
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.analysis.api.scopes.KaScope
import org.jetbrains.kotlin.analysis.api.symbols.KaClassifierSymbol
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.queries.getCompletions

@OptIn(KaExperimentalApi::class)
fun autoCompletionGeneric(
    ktFile: KtFile,
    offset: Int,
    index: Index,
    completingElement: KtElement,
    prefix: String,
    onPartial: () -> Unit = {},
    smart: Boolean = false,
    typesOnly: Boolean = false,
): Sequence<CompletionItem> {
    val matches = { name: Name -> name.asString().startsWith(prefix, ignoreCase = true) }
    var expectation: Expectation? = null
    val (receiverNames, inScope) = analyze(ktFile) {
        val items = LinkedHashMap<String, CompletionItem>()
        val add = { item: CompletionItem? -> if (item != null) items.putIfAbsent(item.label + (item.labelDetails?.detail ?: ""), item) }
        if (!typesOnly) {
            expectation = expectationAt(completingElement, offset)
            expectation?.let { smartItems(it, ktFile).forEach(add) }
            namedArgumentItems(completingElement, prefix).forEach(add)
            if (completionPosition(completingElement) == CompletionPosition.CLASS_BODY || completingElement is KtClassBody) {
                overrideItems(ktFile, completingElement, prefix, offset).forEach(add)
            }
            keywordItems(completionPosition(completingElement), prefix).forEach(add)
        }
        val context = ktFile.scopeContext(completingElement)
        val receiverTypes = context.implicitReceivers.map { it.type }
        val receiverClassesList = receiverTypes.map { ReceiverClasses(this, it) }
        for (scopeWithKind in context.scopes) {
            val local = scopeWithKind.kind is KaScopeKind.LocalScope
            if (!typesOnly) for (symbol in scopeWithKind.scope.callables(matches)) {
                if (symbol.isExtension && receiverClassesList.none { acceptsReceiver(symbol, it) }) continue
                val psi = symbol.psi
                if (local && psi != null && psi.containingFile == ktFile && psi.textRange.startOffset >= offset) continue
                add(callableItem(symbol.asSignature(), expectation))
                if (items.size >= MAX_COMPLETION_ITEMS) break
            }
            if (prefix.isNotEmpty() || typesOnly) {
                val classifiers = if (scopeWithKind.kind is KaScopeKind.DefaultStarImportingScope) {
                    defaultImportClassifiers(scopeWithKind.scope, matches)
                } else {
                    scopeWithKind.scope.classifiers(matches).toList()
                }
                for (symbol in classifiers) add(classifierItem(symbol, expectation))
            }
            if (items.size >= MAX_COMPLETION_ITEMS) break
        }
        receiverTypes.flatMapTo(HashSet()) { receiverClassNames(it) } to items.values.take(MAX_COMPLETION_ITEMS)
    }

    val fitting = expectation
    val inScopeShown = if (smart && fitting != null) inScope.filter { it in fitting.matched } else inScope
    if (prefix.length < 2) {
        onPartial()
        return inScopeShown.asSequence()
    }

    val known = inScope.mapTo(HashSet()) { it.label }
    val imports = ImportInserter(ktFile)
    val candidates = indexPrefixCandidates(index, prefix)
    val external = candidates
        .filter { decl ->
            when (decl) {
                is Declaration.Class -> decl.isTopLevel && !decl.isPrivate
                is Declaration.Function -> !typesOnly && decl.isTopLevel && !decl.isPrivate &&
                    (!decl.isExtension || decl.extensionReceiver?.let(::shortTypeName) in receiverNames)
                is Declaration.Field -> !typesOnly && decl.extensionReceiver?.let(::shortTypeName) in receiverNames
                else -> false
            }
        }
        .filter { it.name !in known && !isJdkInternal(declarationFqName(it)) }
        .distinctBy { declarationFqName(it) + overloadKey(it) }
        .mapNotNull { decl ->
            val fqName = declarationFqName(decl)
            val (inserted, insertionType) = decl.insertInfo()
            CompletionItem().apply {
                label = decl.name
                labelDetails = CompletionItemLabelDetails().apply {
                    detail = (decl.details().detail ?: "").substringBefore(" (")
                    description = fqName.substringBeforeLast('.', "")
                }
                kind = decl.completionKind()
                insertText = inserted
                insertTextFormat = insertionType
                additionalTextEdits = listOfNotNull(imports.editFor(fqName))
                val returns = when (decl) {
                    is Declaration.Function -> decl.returnType
                    is Declaration.Field -> decl.type
                    is Declaration.Class -> decl.name
                    else -> null
                }
                val rank = "4${decl.name}\u0000${importPreference(fqName)}"
                sortText = if (fitsByName(returns, fitting)) "!$rank" else rank
            }.takeIf { !smart || fitting == null || it.sortText.startsWith("!") }
        }
        .take((MAX_COMPLETION_ITEMS - inScopeShown.size).coerceAtLeast(0))
    return inScopeShown.asSequence() + external
}

internal fun indexPrefixCandidates(index: Index, prefix: String): Sequence<Declaration> {
    val prefixes = linkedSetOf(prefix)
    if (prefix.isNotEmpty()) {
        prefixes.add(prefix.replaceFirstChar { it.uppercaseChar() })
        prefixes.add(prefix.replaceFirstChar { it.lowercaseChar() })
    }
    return prefixes.asSequence().flatMap { p -> index.getCompletions(p) }
        .filter { it.name.startsWith(prefix, ignoreCase = true) }
}

private val defaultImportClassifierNames = Caffeine.newBuilder()
    .weakKeys()
    .maximumSize(256)
    .build<KaModule, Set<Name>>()

private fun KaSession.defaultImportNames(scope: KaScope): Set<Name> =
    defaultImportClassifierNames.get(useSiteModule) { scope.getPossibleClassifierNames() } ?: emptySet()

private fun KaSession.defaultImportClassifiers(scope: KaScope, matches: (Name) -> Boolean): List<KaClassifierSymbol> =
    defaultImportNames(scope).filter(matches).flatMap { name ->
        DEFAULT_IMPORT_PACKAGES.mapNotNull { pkg ->
            val classId = ClassId(pkg, name)
            findClass(classId) ?: findTypeAlias(classId)
        }
    }

private val DEFAULT_IMPORT_PACKAGES = listOf(
    "kotlin", "kotlin.annotation", "kotlin.collections", "kotlin.comparisons", "kotlin.io", "kotlin.ranges",
    "kotlin.sequences", "kotlin.text", "kotlin.jvm", "java.lang",
).map { FqName(it) }

fun KaSession.warmUpDefaultImports(ktFile: KtFile, at: KtElement) {
    ktFile.scopeContext(at).scopes.firstOrNull { it.kind is KaScopeKind.DefaultStarImportingScope }?.let { defaultImportNames(it.scope) }
}

fun overloadKey(declaration: Declaration): String =
    (declaration as? Declaration.Function)?.parameters?.joinToString(",", "(", ")") { "${it.name}:${it.type}" } ?: ""

fun declarationFqName(declaration: Declaration): String = when (declaration) {
    is Declaration.Class -> declaration.fqName
    is Declaration.Function -> declaration.fqName
    is Declaration.Field -> declaration.fqName
    is Declaration.EnumEntry -> "${declaration.enumFqName}.${declaration.name}"
}
