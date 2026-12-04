package org.kotlinlsp.actions

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.parentOfType
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.uriToPath
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.queries.sourcesForPackage
import java.io.File

fun kotlinSourceDefinition(project: Project, uri: String, position: Position, index: Index, useSiteModule: KaModule?): List<Location>? {
    val file = File(uri.uriToPath()).takeIf { it.isFile } ?: return null
    val text = file.readText()
    val ktFile = PsiFileFactory.getInstance(project).createFileFromText(file.name, KotlinLanguage.INSTANCE, text, false, false) as? KtFile
        ?: return null
    val offset = offsetIn(text, position)
    val reference = ktFile.findElementAt(offset)?.parentOfType<KtSimpleNameExpression>(withSelf = true) ?: return null
    val name = reference.getReferencedName()
    val inThisFile = { declaration: KtNamedDeclaration ->
        val start = positionIn(text, declaration.nameIdentifier?.textRange?.startOffset ?: declaration.textRange.startOffset)
        listOf(Location(uri.normalizeUri(), Range(start, start)))
    }
    val javaFacade = JavaPsiFacade.getInstance(project)
    val everywhere = GlobalSearchScope.allScope(project)

    val qualifiers = qualifiersOf(reference)
    if (qualifiers != null) {
        val owner = (listOf(qualifiers.joinToString(".")) + candidateNames(ktFile, qualifiers.first()).map { fqName ->
            (listOf(fqName.asString()) + qualifiers.drop(1)).joinToString(".")
        }).firstNotNullOfOrNull { javaFacade.findClass(it, everywhere) }
        val member = owner?.let { memberNamed(it, name) ?: it.findInnerClassByName("Companion", false)?.let { companion -> memberNamed(companion, name) } }
        if (member != null) return listOfNotNull(locationOf(member, index))

        (localDeclaration(reference, name) ?: sameFileDeclaration(ktFile, reference, name))?.let { return inThisFile(it) }
        return owner?.let { listOfNotNull(locationOf(it, index)) }
    }

    (localDeclaration(reference, name) ?: sameFileDeclaration(ktFile, reference, name))?.let { return inThisFile(it) }

    val module = useSiteModule ?: return null
    val candidates = candidateNames(ktFile, name)

    val targets: List<PsiElement> = candidates.firstNotNullOfOrNull { fqName -> javaFacade.findClass(fqName.asString(), everywhere) }
        ?.let { listOf(it) }
        ?: candidates.firstNotNullOfOrNull { fqName -> topLevelInSources(project, index, fqName).takeIf { it.isNotEmpty() } }
            ?.let { found -> return found.map { sourcesJarLocation(it, index) }.distinctBy { it.uri + it.range.start } }
        ?: analyze(module) {
            candidates.firstNotNullOfOrNull { fqName ->
                findTopLevelCallables(fqName.parent(), fqName.shortName()).mapNotNull { it.psi }.toList().takeIf { it.isNotEmpty() }
            }
        }
        ?: return null
    return targets.mapNotNull { locationOf(it, index) }.distinctBy { it.uri + it.range.start }
}

private fun candidateNames(ktFile: KtFile, name: String): List<FqName> = buildList {
    ktFile.importDirectives.filter { !it.isAllUnder && (it.aliasName ?: it.importedName?.asString()) == name }
        .mapNotNullTo(this) { it.importedFqName }
    add(ktFile.packageFqName.child(Name.identifier(name)))
    ktFile.importDirectives.filter { it.isAllUnder }.mapNotNullTo(this) { it.importedFqName?.child(Name.identifier(name)) }
    DEFAULT_PACKAGES.forEach { add(FqName(it).child(Name.identifier(name))) }
}.distinct()

private fun locationOf(target: PsiElement, index: Index): Location? =
    libraryLocation(target, index) ?: target.containingFile?.virtualFile?.takeIf { it.isInLocalFileSystem }?.let { source ->
        val start = positionIn(target.containingFile.text, (target as? KtNamedDeclaration)?.nameIdentifier?.textRange?.startOffset ?: target.textRange.startOffset)
        Location(source.url.normalizeUri(), Range(start, start))
    }

private fun memberNamed(owner: PsiClass, name: String): PsiElement? =
    owner.findInnerClassByName(name, false)
        ?: owner.findFieldByName(name, false)
        ?: owner.findMethodsByName(name, false).firstOrNull()
        ?: owner.findMethodsByName("get" + name.replaceFirstChar { it.uppercase() }, false).firstOrNull()

private fun topLevelInSources(project: Project, index: Index, fqName: FqName): List<KtNamedDeclaration> {
    val name = fqName.shortName().asString()
    val manager = PsiManager.getInstance(project)
    return index.sourcesForPackage(fqName.parent())
        .mapNotNull { url -> VirtualFileManager.getInstance().findFileByUrl(url)?.let { manager.findFile(it) as? KtFile } }
        .flatMap { file -> file.declarations.filterIsInstance<KtNamedDeclaration>().filter { (it is KtNamedFunction || it is KtProperty) && it.name == name } }
}

private fun sourcesJarLocation(declaration: KtNamedDeclaration, index: Index): Location {
    val file = cacheSourcesJarFile(declaration.containingFile, index)
    val start = positionIn(declaration.containingFile.text, declaration.nameIdentifier?.textRange?.startOffset ?: declaration.textRange.startOffset)
    return Location(file.toURI().toString().normalizeUri(), Range(start, start))
}

private fun qualifiersOf(reference: KtSimpleNameExpression): List<String>? {
    (reference.parent as? KtUserType)?.takeIf { it.referenceExpression == reference }?.let { type ->
        val qualifiers = generateSequence(type.qualifier) { it.qualifier }.map { it.referencedName }.toList()
        return qualifiers.reversed().takeIf { it.isNotEmpty() && null !in it }?.filterNotNull()
    }
    val selector = (reference.parent as? KtCallExpression)?.takeIf { it.calleeExpression == reference } ?: reference
    val qualified = (selector.parent as? KtDotQualifiedExpression)?.takeIf { it.selectorExpression == selector } ?: return null
    return namesOf(qualified.receiverExpression)
}

private fun namesOf(expression: KtExpression?): List<String>? = when (expression) {
    is KtNameReferenceExpression -> listOf(expression.getReferencedName())
    is KtDotQualifiedExpression -> {
        val selector = expression.selectorExpression as? KtNameReferenceExpression
        if (selector == null) null else namesOf(expression.receiverExpression)?.plus(selector.getReferencedName())
    }
    else -> null
}

private fun localDeclaration(reference: KtSimpleNameExpression, name: String): KtNamedDeclaration? {
    for (scope in generateSequence(reference.parent) { it.parent }) {
        when (scope) {
            is KtBlockExpression -> scope.statements.filterIsInstance<KtNamedDeclaration>()
                .lastOrNull { it.name == name && it.textRange.endOffset <= reference.textRange.startOffset }?.let { return it }

            is KtFunction -> scope.valueParameters.firstOrNull { it.name == name }?.let { return it }

            is KtClass -> scope.primaryConstructorParameters.firstOrNull { it.name == name }?.let { return it }
            is KtFile -> return null
        }
    }
    return null
}

private val DEFAULT_PACKAGES = listOf("kotlin", "kotlin.collections", "kotlin.coroutines", "kotlin.ranges", "kotlin.text", "kotlin.jvm")

private fun sameFileDeclaration(ktFile: KtFile, reference: KtSimpleNameExpression, name: String): KtNamedDeclaration? {
    val declarations = ktFile.collectDescendantsOfType<KtNamedDeclaration> { it.name == name && it !is KtParameter }
    if (declarations.isEmpty()) return null
    val enclosing = generateSequence(reference.parentOfType<KtClassOrObject>()) { it.parentOfType<KtClassOrObject>() }.toList()
    for (owner in enclosing) {
        declarations.firstOrNull { it.parentOfType<KtClassOrObject>() == owner || it == owner }?.let { return it }
    }

    return declarations.firstOrNull { it.parentOfType<KtClassOrObject>() == null } ?: declarations.first()
}

private fun offsetIn(text: String, position: Position): Int {
    var offset = 0
    repeat(position.line) { offset = text.indexOf('\n', offset).let { if (it < 0) text.length else it + 1 } }
    return (offset + position.character).coerceAtMost(text.length)
}

private fun positionIn(text: String, offset: Int): Position {
    val line = text.substring(0, offset).count { it == '\n' }
    return Position(line, offset - (text.lastIndexOf('\n', offset - 1) + 1))
}
