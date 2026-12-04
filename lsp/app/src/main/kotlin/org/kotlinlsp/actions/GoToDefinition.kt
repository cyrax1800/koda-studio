package org.kotlinlsp.actions

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.ClassFileViewProvider
import com.intellij.psi.FileViewProvider
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.ResolveResult
import com.intellij.psi.impl.compiled.ClsFileImpl
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.jetbrains.java.decompiler.main.Fernflower
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences
import org.jetbrains.java.decompiler.main.extern.IResultSaver
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSyntheticJavaPropertySymbol
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.psiUtil.textRangeWithoutComments
import org.kotlinlsp.analysis.services.LibraryParameterNames
import org.kotlinlsp.common.findSourceSymbols
import org.kotlinlsp.common.getCachePath
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.read
import org.kotlinlsp.common.toLspRange
import org.kotlinlsp.common.toOffset
import org.kotlinlsp.common.warn
import org.kotlinlsp.index.Index
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Manifest
import java.util.zip.ZipFile

fun KtReference.multipleResolve(): List<PsiElement?> {
    val resolveResults: Array<ResolveResult> = this.multiResolve(false)
    val psiResults = mutableListOf<PsiElement?>()
    resolveResults.forEach { resolveResult -> resolveResult.element?.let { psiResults.add(it) } }
    return psiResults
}

private data class DecompileTarget(
    val classFile: VirtualFile,
    val clsMirrorFallback: String?,
    val elementName: String?,
    val isClassElement: Boolean,
    val isMethodElement: Boolean,
    val enclosingClassNames: List<String>,
)

private sealed interface ResolvedTarget {
    data class Ready(val location: Location) : ResolvedTarget
    data class Library(val target: DecompileTarget) : ResolvedTarget
}

fun goToDefinitionAction(project: Project, ktFile: KtFile, position: Position, index: Index): List<Location?>? {
    val targets = project.read {
        resolveDefinitionTargets(ktFile, position, index)
    } ?: return null

    return targets.mapNotNull { target ->
        when (target) {
            is ResolvedTarget.Ready -> target.location
            is ResolvedTarget.Library -> materializeLibraryLocation(target.target, index)
        }
    }
}

private fun resolveDefinitionTargets(ktFile: KtFile, position: Position, index: Index): List<ResolvedTarget>? = analyze(ktFile) {
    val offset = position.toOffset(ktFile)
    val ref = ktFile.findReferenceAt(offset) as? KtReference ?: return null
    val elements = ref.multipleResolve()

    val isFromSource = elements.map { it?.containingFile }.distinct().any { ele -> ele?.viewProvider?.document != null }

    if (!isFromSource) {
        val possibleLocations = getFromSourcesJar(ktFile, ref, index)
        if (possibleLocations.isNotEmpty()) return possibleLocations.map { ResolvedTarget.Ready(it) }
    }

    if (elements.isEmpty()) {
        val libElement = compiledLibraryElement(ktFile, ref) ?: return emptyList()
        val decompileTarget = captureDecompileTarget(libElement) ?: return emptyList()
        return listOf(ResolvedTarget.Library(decompileTarget))
    }

    val resolved = mutableListOf<ResolvedTarget>()
    for (element in elements) {
        val file = element?.containingFile ?: continue
        if (file.virtualFile?.extension == "class") {
            captureDecompileTarget(element)?.let { resolved += ResolvedTarget.Library(it) }
            continue
        }
        val range = runCatching { element.textRange.toLspRange(file) }.getOrNull() ?: continue
        resolved += ResolvedTarget.Ready(Location().apply {
            uri = file.virtualFile.url.normalizeUri()
            setRange(range)
        })
    }

    resolved
}

private fun captureDecompileTarget(element: PsiElement): DecompileTarget? {
    val classFile = element.containingFile?.virtualFile?.takeIf { it.extension == "class" } ?: return null
    val classes = generateSequence(element as? PsiClass ?: (element as? PsiMember)?.containingClass) { it.containingClass }
        .mapNotNull { it.name }
        .toList()
        .reversed()
    val fallback = (element.containingFile as? ClsFileImpl)?.let { cls ->
        runCatching { decompile(cls) }.getOrNull()
    }
    return DecompileTarget(
        classFile = classFile,
        clsMirrorFallback = fallback,
        elementName = (element as? PsiNamedElement)?.name,
        isClassElement = element is PsiClass,
        isMethodElement = element is PsiMethod,
        enclosingClassNames = classes,
    )
}

private fun KaSession.getFromSourcesJar(ktFile: KtFile, ref: KtReference, index: Index): List<Location> {
    val possibleVal = findSourceSymbols(ktFile, ref, index)
    if (possibleVal.isEmpty()) return emptyList()

    val targetElement = possibleVal.first()
    val cachedFile = cacheSourcesJarFile(targetElement.containingFile, index)

    return listOf(Location().apply {
        uri = cachedFile.toURI().toString().normalizeUri()
        range = targetElement.textRangeWithoutComments.toLspRange(targetElement.containingFile)
    })
}

private fun multifileParts(facadeClass: PsiClass): List<String> {
    val path = facadeClass.containingFile?.virtualFile?.path ?: return emptyList()
    val jar = path.substringBefore("!/", "").takeIf { it.isNotEmpty() } ?: return emptyList()
    val prefix = path.substringAfter("!/").removeSuffix(".class") + "__"
    return runCatching {
        ZipFile(jar).use { zip ->
            zip.entries().asSequence().map { it.name }
                .filter { it.startsWith(prefix) && it.endsWith(".class") && '$' !in it }
                .map { it.removeSuffix(".class").replace('/', '.') }
                .toList()
        }
    }.getOrDefault(emptyList())
}

@OptIn(KaExperimentalApi::class)
private fun KaSession.compiledLibraryElement(ktFile: KtFile, ref: KtReference): PsiElement? {
    val symbol = ref.resolveToSymbols().firstOrNull() ?: return null
    val facade = JavaPsiFacade.getInstance(ktFile.project)
    val scope = ktFile.resolveScope
    fun findClass(classId: ClassId?): PsiClass? = classId?.let { facade.findClass(it.asSingleFqName().asString(), scope) }
    return when (symbol) {
        is KaConstructorSymbol -> findClass(symbol.containingClassId)
        is KaClassSymbol -> findClass(symbol.classId)
        is KaCallableSymbol -> {
            val target = ((symbol as? KaSyntheticJavaPropertySymbol)?.javaGetterSymbol ?: symbol).fakeOverrideOriginal
            val callableId = target.callableId ?: return null
            val owner = findClass(callableId.classId)
                ?: target.containingJvmClassName?.let { facade.findClass(it, scope) }
                ?: return null
            val name = callableId.callableName.asString()
            val capitalized = name.replaceFirstChar(Char::uppercaseChar)
            fun member(cls: PsiClass): PsiElement? = listOf(name, "get$capitalized", "is$capitalized")
                .firstNotNullOfOrNull { cls.findMethodsByName(it, false).firstOrNull() }
                ?: cls.findFieldByName(name, false)
            multifileParts(owner).mapNotNull { facade.findClass(it, scope) }.firstNotNullOfOrNull(::member)
                ?: member(owner)
                ?: owner
        }
        else -> null
    }
}

fun libraryLocation(element: PsiElement, index: Index): Location? {
    val target = captureDecompileTarget(element) ?: return null
    return materializeLibraryLocation(target, index)
}

private fun materializeLibraryLocation(target: DecompileTarget, index: Index): Location? {
    val classFile = target.classFile
    val packagePath = classFile.path.substringAfter("!/").substringBeforeLast('/', "")
    val dir = getCachePath(index.rootFolder).resolve("decompiled")
        .let { if (packagePath.isEmpty()) it else it.resolve(packagePath) }
    val outerName = classFile.nameWithoutExtension.substringBefore('$')

    val (cachedTarget, text) = resolveOrDecompile(classFile, dir, outerName, target.clsMirrorFallback) ?: return null

    val offset = declarationOffset(text, target.enclosingClassNames, target.elementName, target.isClassElement, target.isMethodElement)
    val line = text.substring(0, offset).count { it == '\n' }
    val column = offset - (text.lastIndexOf('\n', offset - 1) + 1)
    return Location().apply {
        uri = cachedTarget.toURI().toString().normalizeUri()
        range = Range(Position(line, column), Position(line, column))
    }
}

private fun resolveOrDecompile(
    classFile: VirtualFile,
    dir: Path,
    outerName: String,
    clsMirrorFallback: String?
): Pair<File, String>? {
    val fromSource = LibraryParameterNames.sourceTextFor(classFile)
        ?: LibraryParameterNames.sdkSourceFile(classFile)?.let { it.name to it.readText() }
    if (fromSource != null) {
        val (fileName, text) = fromSource
        Files.createDirectories(dir)
        val out = dir.resolve(fileName).toFile()
        if (!out.exists() || out.readText() != text) out.writeText(text)
        return out to text
    }

    for (suffix in listOf(".decompiled.kt", ".decompiled.java")) {
        val existing = dir.resolve(outerName + suffix).toFile()
        if (existing.isFile && existing.length() > 0) {
            return existing to existing.readText()
        }
    }

    val decompiled = runCatching { decompileWithBodies(classFile) ?: clsMirrorFallback }
        .onFailure { warn("Decompiling ${classFile.url} failed: $it") }
        .getOrNull() ?: return null

    val isKotlin = KOTLIN_PACKAGE_HEADER.containsMatchIn(decompiled)
    val fileName = outerName + if (isKotlin) ".decompiled.kt" else ".decompiled.java"
    Files.createDirectories(dir)
    val out = dir.resolve(fileName).toFile()
    if (!out.exists() || out.readText() != decompiled) out.writeText(decompiled)
    return out to decompiled
}

private val KOTLIN_PACKAGE_HEADER = Regex("^package\\s+[\\w.]+\\s*$", RegexOption.MULTILINE)

private fun declarationOffset(
    text: String,
    enclosingClassNames: List<String>,
    name: String?,
    isClassElement: Boolean,
    isMethodElement: Boolean
): Int {
    val classStart = enclosingClassNames.fold(0) { from, clsName ->
        val declaration = Regex("\\b(class|interface|enum|record|@interface|object)\\s+${Regex.escape(clsName)}\\b")
        declaration.find(text, from)?.range?.first ?: from
    }
    if (name == null || isClassElement) return classStart
    val n = Regex.escape(name)
    val property = if (isMethodElement) {
        Regex("^(?:get|is)([A-Z]\\w*)$").find(name)?.groupValues?.get(1)
            ?.let { listOf(it, it.replaceFirstChar(Char::lowercase), name) }
    } else null
    val declarations = if (isMethodElement) {
        listOf(Regex("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.]+\\.)?$n\\s*\\("), Regex("[\\w>\\]?]\\s+$n\\s*\\(")) +
            property.orEmpty().map { Regex("\\b(?:val|var)\\s+(?:[\\w.]+\\.)?${Regex.escape(it)}\\b") }
    } else {
        listOf(Regex("\\b(?:val|var)\\s+$n\\b"), Regex("[\\w>\\]?]\\s+$n\\s*[=;]"))
    }
    return declarations.firstNotNullOfOrNull { it.find(text, classStart)?.range }?.let { range ->
        val matched = text.substring(range.first, range.last + 1)
        range.first + (listOf(name) + property.orEmpty()).map { matched.lastIndexOf(it) }.firstOrNull { it >= 0 }.let { it ?: 0 }
    } ?: Regex("\\b$n\\b").find(text, classStart)?.range?.first ?: classStart
}

private fun decompileWithBodies(classFile: VirtualFile): String? {
    val jarPath = classFile.path.substringBefore("!/", "").takeIf { it.isNotEmpty() } ?: return null
    val entry = classFile.path.substringAfter("!/")
    val outer = entry.removeSuffix(".class").substringBefore('$')
    val work = Files.createTempDirectory("koda-decompile")
    try {
        val inputs = mutableListOf<File>()
        ZipFile(jarPath).use { zip ->
            for (zipEntry in zip.entries()) {
                val name = zipEntry.name
                if (name == "$outer.class" || (name.startsWith("$outer$") && name.endsWith(".class"))) {
                    val out = work.resolve(name).toFile()
                    out.parentFile.mkdirs()
                    zip.getInputStream(zipEntry).use { input -> out.outputStream().use { input.copyTo(it) } }
                    inputs += out
                }
            }
        }
        if (inputs.isEmpty()) return null
        var result: String? = null
        val saver = object : IResultSaver {
            override fun saveFolder(path: String) {}
            override fun copyFile(source: String, path: String, entryName: String) {}
            override fun saveClassFile(path: String, qualifiedName: String, entryName: String, content: String?, mapping: IntArray?) {
                if (qualifiedName == outer && content != null) result = content
            }
            override fun createArchive(path: String, archiveName: String, manifest: Manifest?) {}
            override fun saveDirEntry(path: String, archiveName: String, entryName: String) {}
            override fun copyEntry(source: String, path: String, archiveName: String, entry: String) {}
            override fun saveClassEntry(path: String, archiveName: String, qualifiedName: String, entryName: String, content: String?) {}
            override fun closeArchive(path: String, archiveName: String) {}
        }
        val logger = object : IFernflowerLogger() {
            override fun writeMessage(message: String, severity: Severity) {}
            override fun writeMessage(message: String, severity: Severity, t: Throwable) {}
        }
        val options = mapOf<String, Any>(
            IFernflowerPreferences.INDENT_STRING to "    ",
            IFernflowerPreferences.REMOVE_SYNTHETIC to "1",
            IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES to "1",
        )
        val fernflower = Fernflower(saver, options, logger)
        inputs.forEach(fernflower::addSource)
        fernflower.addLibrary(File(jarPath))
        try {
            fernflower.decompileContext()
        } finally {
            fernflower.clearContext()
        }
        return result
    } catch (t: Throwable) {
        warn("Decompiling ${classFile.url} failed: $t")
        return null
    } finally {
        work.toFile().deleteRecursively()
    }
}

private fun decompile(file: ClsFileImpl): String {
    val constructor = ClsFileImpl::class.java.getDeclaredConstructor(FileViewProvider::class.java, Boolean::class.javaPrimitiveType)
    constructor.isAccessible = true
    val decompiling = constructor.newInstance(ClassFileViewProvider(file.manager, file.virtualFile), true)
    val append = ClsFileImpl::class.java.getDeclaredMethod("appendMirrorText", StringBuilder::class.java)
    append.isAccessible = true
    val text = StringBuilder()
    append.invoke(decompiling, text)
    return text.toString()
}

internal fun cacheSourcesJarFile(referenceFile: PsiFile, index: Index): File {
    val packagePath = sourcePackagePath(referenceFile)
    val cacheDir = getCachePath(index.rootFolder)
        .resolve("decompiled")
        .let { baseDir -> if (packagePath == Path.of("")) baseDir else baseDir.resolve(packagePath) }

    Files.createDirectories(cacheDir)

    val cachedFile = cacheDir.resolve(referenceFile.name).toFile()
    if (!cachedFile.exists()) {
        cachedFile.writeBytes(referenceFile.virtualFile.contentsToByteArray())
    }

    return cachedFile
}

private fun sourcePackagePath(referenceFile: PsiFile): Path {
    val packageName = when (referenceFile) {
        is KtFile -> referenceFile.packageFqName.asString()
        is PsiJavaFile -> referenceFile.packageName
        else -> ""
    }

    if (packageName.isBlank()) return Path.of("")

    val packageSegments = packageName.split('.').filter { it.isNotBlank() }.toTypedArray()
    return Path.of("", *packageSegments)
}
