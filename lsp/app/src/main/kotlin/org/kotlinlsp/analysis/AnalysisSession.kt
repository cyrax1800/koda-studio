package org.kotlinlsp.analysis

import com.intellij.core.CorePackageIndex
import com.intellij.mock.MockApplication
import com.intellij.mock.MockProject
import com.intellij.openapi.Disposable
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.PackageIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.PsiModificationTrackerImpl
import com.intellij.psi.impl.file.impl.JavaFileManager
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.messages.impl.PluginListenerDescriptor
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkDoneProgressKind
import org.eclipse.lsp4j.WorkspaceEdit
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.platform.analysisMessageBus
import org.jetbrains.kotlin.analysis.api.platform.declarations.KotlinAnnotationsResolverFactory
import org.jetbrains.kotlin.analysis.api.platform.declarations.KotlinDeclarationProviderFactory
import org.jetbrains.kotlin.analysis.api.platform.declarations.KotlinDirectInheritorsProvider
import org.jetbrains.kotlin.analysis.api.platform.modification.KaElementModificationType
import org.jetbrains.kotlin.analysis.api.platform.modification.KaSourceModificationService
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinGlobalSourceModuleStateModificationEvent
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinModificationEvent
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinModuleOutOfBlockModificationEvent
import org.jetbrains.kotlin.analysis.api.platform.modification.handleElementModification
import org.jetbrains.kotlin.analysis.api.platform.packages.KotlinPackagePartProviderFactory
import org.jetbrains.kotlin.analysis.api.platform.packages.KotlinPackageProviderFactory
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinModuleDependentsProvider
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.CliVirtualFileFinderFactory
import org.jetbrains.kotlin.cli.jvm.compiler.JvmPackagePartProvider
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCliJavaFileManagerImpl
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironmentMode
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreProjectEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.setupHighestLanguageLevel
import org.jetbrains.kotlin.cli.jvm.compiler.setupIdeaStandaloneExecution
import org.jetbrains.kotlin.cli.jvm.index.JavaRoot
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesDynamicCompoundIndex
import org.jetbrains.kotlin.cli.jvm.index.SingleJavaFileRootsIndex
import org.jetbrains.kotlin.cli.jvm.modules.CliJavaModuleFinder
import org.jetbrains.kotlin.cli.jvm.modules.CliJavaModuleResolver
import org.jetbrains.kotlin.cli.jvm.modules.JavaModuleGraph
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.diagnostics.impl.BaseDiagnosticsCollector
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.kotlinlsp.actions.Formatting
import org.kotlinlsp.actions.autocomplete.autocompleteAction
import org.kotlinlsp.actions.autocomplete.warmUpDefaultImports
import org.kotlinlsp.actions.codeaction.CodeActionContext
import org.kotlinlsp.actions.codeaction.CodeActionRegistry
import org.kotlinlsp.actions.compose.stabilityInlayHints
import org.kotlinlsp.actions.compose.unstableParameterWarnings
import org.kotlinlsp.actions.documentSymbolsAction
import org.kotlinlsp.actions.findReferencesAction
import org.kotlinlsp.actions.goToDefinitionAction
import org.kotlinlsp.actions.goToImplementationAction
import org.kotlinlsp.actions.hover.hoverAction
import org.kotlinlsp.actions.javaSourceDefinition
import org.kotlinlsp.actions.kotlinSourceDefinition
import org.kotlinlsp.actions.organizeImportsEdits
import org.kotlinlsp.actions.parameterNameHints
import org.kotlinlsp.actions.renameAction
import org.kotlinlsp.actions.semanticHighlightingAction
import org.kotlinlsp.actions.semanticHighlightingRangeAction
import org.kotlinlsp.actions.signatureHelpAction
import org.kotlinlsp.analysis.modules.LibraryModule
import org.kotlinlsp.analysis.modules.NotUnderContentRootModule
import org.kotlinlsp.analysis.modules.asFlatSequence
import org.kotlinlsp.analysis.registration.Registrar
import org.kotlinlsp.analysis.registration.lspPlatform
import org.kotlinlsp.analysis.registration.lspPlatformPostInit
import org.kotlinlsp.analysis.services.AllMatchesJvmDependenciesIndex
import org.kotlinlsp.analysis.services.AnnotationsResolverFactory
import org.kotlinlsp.analysis.services.CompilerPluginsProvider
import org.kotlinlsp.analysis.services.DeclarationProviderFactory
import org.kotlinlsp.analysis.services.DirectInheritorsProvider
import org.kotlinlsp.analysis.services.LibraryParameterNames
import org.kotlinlsp.analysis.services.ModuleDependentsProvider
import org.kotlinlsp.analysis.services.PackagePartProviderFactory
import org.kotlinlsp.analysis.services.PackageProviderFactory
import org.kotlinlsp.analysis.services.ProjectStructureProvider
import org.kotlinlsp.analysis.services.clearCaches
import org.kotlinlsp.analysis.services.latestLanguageVersionSettings
import org.kotlinlsp.analysis.services.makeThreadSafe
import org.kotlinlsp.buildsystem.BuildSystemResolver
import org.kotlinlsp.common.LaunchOptions
import org.kotlinlsp.common.ServerStatus
import org.kotlinlsp.common.cancellableRead
import org.kotlinlsp.common.getCachePath
import org.kotlinlsp.common.info
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.common.logProfileInfo
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.read
import org.kotlinlsp.common.registerRWLock
import org.kotlinlsp.common.toLspRange
import org.kotlinlsp.common.toLspSeverity
import org.kotlinlsp.common.toOffset
import org.kotlinlsp.common.uriToPath
import org.kotlinlsp.common.warn
import org.kotlinlsp.common.write
import org.kotlinlsp.index.Index
import org.kotlinlsp.index.IndexNotifier
import org.picocontainer.PicoContainer
import java.io.File

interface DiagnosticsNotifier {
    fun onDiagnostics(params: PublishDiagnosticsParams)
}

interface ProgressNotifier {
    fun onReportProgress(phase: WorkDoneProgressKind, progressToken: String, text: String)
}

interface AnalysisSessionNotifier : IndexNotifier, DiagnosticsNotifier, ProgressNotifier

@OptIn(KaImplementationDetail::class)
class AnalysisSession(private val notifier: AnalysisSessionNotifier, rootPath: String) {
    private val projectDisposable: Disposable
    private val app: MockApplication
    private val project: MockProject
    private val commandProcessor: CommandProcessor
    private val psiDocumentManager: PsiDocumentManager
    private val buildSystemResolver: BuildSystemResolver
    private val index: Index
    private val broadestModule: Lazy<KaModule?>
    private val codeActionRegistry: CodeActionRegistry
    private var projectStructureProvider: ProjectStructureProvider
    private val javaFileManager: KotlinCliJavaFileManagerImpl
    private val javaClassIndex: AllMatchesJvmDependenciesIndex
    private val directInheritors: DirectInheritorsProvider
    private val disposed = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        System.setProperty("java.awt.headless", "true")
        setupIdeaStandaloneExecution()

        projectDisposable = Disposer.newDisposable("LSPAnalysisAPISession.project")
        val compilerConfiguration = CompilerConfiguration()
        val appEnvironment = KotlinCoreEnvironment.getOrCreateApplicationEnvironment(
            appDisposable,
            compilerConfiguration,
            KotlinCoreApplicationEnvironmentMode.Production
        )
        val coreEnvironment = object : KotlinCoreProjectEnvironment(projectDisposable, appEnvironment) {
            override fun createProject(parent: PicoContainer, parentDisposable: Disposable): MockProject =
                object : MockProject(parent, parentDisposable) {
                    @Suppress("UnstableApiUsage")
                    override fun createListener(descriptor: PluginListenerDescriptor): Any {
                        val listenerClass = loadClass<Any>(descriptor.descriptor.listenerClassName, descriptor.pluginDescriptor)
                        return listenerClass.getDeclaredConstructor(Project::class.java).newInstance(this)
                    }
                }
        }
        project = coreEnvironment.project
        project.registerRWLock()
        app = appEnvironment.application

        val registrar = Registrar(project, app, projectDisposable)
        registrar.lspPlatform()

        buildSystemResolver = BuildSystemResolver(project, appEnvironment, notifier, rootPath)
        val modules = buildSystemResolver.resolveModules()
        broadestModule = lazy {
            modules.asFlatSequence().filter { it.isSourceModule }
                .maxByOrNull { listOf(it).asFlatSequence().count() }?.kaModule
        }

        index = Index(modules, project, rootPath, notifier)
        LibraryParameterNames.setup(
            project,
            modules.asFlatSequence().filterIsInstance<LibraryModule>()
                .filter { !it.sourceRoots.isNullOrEmpty() }
                .flatMap { library -> library.contentRoots.map { it.toString() to library.sourceRoots.orEmpty() } }
                .toMap()
        )

        codeActionRegistry = CodeActionRegistry.createDefault()

        project.setupHighestLanguageLevel()
        val librariesScope = ProjectScope.getLibrariesScope(project)
        val libraryRoots = modules
            .asFlatSequence()
            .filter { !it.isSourceModule }
            .map { it.computeFiles(extended = false).map { JavaRoot(it, JavaRoot.RootType.BINARY) } }
            .flatten()
            .toList()
        val sourceJavaRoots = modules
            .asFlatSequence()
            .filter { it.isSourceModule }
            .flatMap { it.contentRoots.asSequence() }
            .distinct()
            .mapNotNull { root -> project.read { VirtualFileManager.getInstance().findFileByNioPath(root) }?.takeIf { it.isDirectory } }
            .map { JavaRoot(it, JavaRoot.RootType.SOURCE) }
            .toList()

        javaFileManager = project.getService(JavaFileManager::class.java) as KotlinCliJavaFileManagerImpl
        makeThreadSafe(javaFileManager)
        val javaModuleFinder = CliJavaModuleFinder(null, stubReportingConfiguration(), javaFileManager, project, null)
        val javaModuleGraph = JavaModuleGraph(javaModuleFinder)
        val delegateJavaModuleResolver = CliJavaModuleResolver(
            javaModuleGraph,
            emptyList(),
            emptyList(),
            project,
        )

        val corePackageIndex = project.getService(PackageIndex::class.java) as CorePackageIndex

        val packagePartProvider = JvmPackagePartProvider(latestLanguageVersionSettings, librariesScope).apply {
            addRoots(libraryRoots, stubReportingConfiguration())
        }
        val classIndex = AllMatchesJvmDependenciesIndex(libraryRoots + sourceJavaRoots)
        javaClassIndex = classIndex
        val rootsIndex = JvmDependenciesDynamicCompoundIndex(shouldOnlyFindFirstClass = false).apply {
            addIndex(classIndex)
            indexedRoots.forEach { javaRoot ->
                if (javaRoot.file.isDirectory) {
                    if (javaRoot.type == JavaRoot.RootType.SOURCE) {
                        javaFileManager.addToClasspath(javaRoot.file)
                        corePackageIndex.addToClasspath(javaRoot.file)
                    } else {
                        coreEnvironment.addSourcesToClasspath(javaRoot.file)
                    }
                }
            }
        }

        javaFileManager.initialize(
            index = rootsIndex,
            packagePartProviders = listOf(packagePartProvider),
            singleJavaFileRootsIndex = SingleJavaFileRootsIndex(emptyList()),
            usePsiClassFilesReading = true,
            javaModuleFinder = javaModuleFinder,
            perfManager = null,
        )
        val fileFinderFactory = CliVirtualFileFinderFactory(rootsIndex, false, perfManager = null)

        registrar.lspPlatformPostInit(
            cliJavaModuleResolver = delegateJavaModuleResolver,
            cliVirtualFileFinderFactory = fileFinderFactory
        )

        (project.getService(KotlinModuleDependentsProvider::class.java) as ModuleDependentsProvider).setup(modules)
        (project.getService(KotlinCompilerPluginsProvider::class.java) as CompilerPluginsProvider).setup(modules)
        projectStructureProvider = project.getService(KotlinProjectStructureProvider::class.java) as ProjectStructureProvider
        projectStructureProvider.setup(modules, project)
        (project.getService(KotlinPackageProviderFactory::class.java) as PackageProviderFactory).setup(project, index)
        (project.getService(KotlinDeclarationProviderFactory::class.java) as DeclarationProviderFactory).setup(project, index)
        (project.getService(KotlinPackagePartProviderFactory::class.java) as PackagePartProviderFactory).setup(libraryRoots)
        (project.getService(KotlinAnnotationsResolverFactory::class.java) as AnnotationsResolverFactory).setup(project, index)
        directInheritors = project.getService(KotlinDirectInheritorsProvider::class.java) as DirectInheritorsProvider
        directInheritors.setup(project, index, modules)

        commandProcessor = requireNotNull(app.getService(CommandProcessor::class.java))
        psiDocumentManager = PsiDocumentManager.getInstance(project)

        index.syncIndexInBackground()
        index.warmUpWordIndex()
    }

    private fun isLibrarySourceCopy(path: String): Boolean =
        path.uriToPath().startsWith(getCachePath(index.rootFolder).resolve("decompiled").toString())

    fun onOpenFile(rawPath: String) {
        val path = rawPath.normalizeUri()
        if (isLibrarySourceCopy(path)) return
        val ktFile = loadKtFile(path) ?: return
        index.openKtFile(path, ktFile)
        var kaModule = project.read { projectStructureProvider.getModule(ktFile, null) }
        val inScope = kaModule !is NotUnderContentRootModule &&
            project.read { kaModule.contentScope.contains(ktFile.virtualFile) }
        if (inScope) return

        index.addVirtualFileToModuleScope(ktFile.virtualFile)
        projectStructureProvider.clearModuleCache()
        kaModule = project.read { projectStructureProvider.getModule(ktFile, null) }

        project.write {
            val bus = project.analysisMessageBus.syncPublisher(KotlinModificationEvent.TOPIC)
            bus.onModification(KotlinModuleOutOfBlockModificationEvent(kaModule))
        }
    }

    @Suppress("DEPRECATION")
    fun onFilesChanged(changes: List<FileEvent>): Boolean {
        val sourceChanges = changes
            .map { it.uri.normalizeUri() to it.type }
            .filter { (uri, _) -> uri.endsWith(".kt") || uri.endsWith(".java") }
            .filterNot { (uri, _) -> isLibrarySourceCopy(uri) }
            .filter { (uri, type) -> type == FileChangeType.Deleted || index.getOpenedKtFile(uri) == null }
        if (sourceChanges.isEmpty()) return false
        val psiManager = PsiManager.getInstance(project)
        val reindex = mutableListOf<KtFile>()
        project.write {
            for ((uri, type) in sourceChanges) {
                index.sourceFileChangedOnDisk(uri)
                if (type == FileChangeType.Deleted) {
                    index.removeFile(uri)
                    directInheritors.fileChanged(uri, null)
                    continue
                }
                val virtualFile = VirtualFileManager.getInstance().findFileByUrl(uri) ?: continue
                index.addVirtualFileToModuleScope(virtualFile)
                index.forgetCachedFile(uri)
                val psiFile = psiManager.findFile(virtualFile) ?: continue
                psiManager.reloadFromDisk(psiFile)
                (psiManager.findFile(virtualFile) as? KtFile)?.let {
                    reindex += it
                    directInheritors.fileChanged(uri, it)
                }
            }
            projectStructureProvider.clearModuleCache()
            if (sourceChanges.any { (uri, _) -> uri.endsWith(".java") }) {
                javaClassIndex.invalidate()
                clearCaches(javaFileManager)
            }
            (PsiModificationTracker.getInstance(project) as? PsiModificationTrackerImpl)?.incCounter()
        }
        reindex.forEach { index.indexNow(it) }
        project.write {
            project.analysisMessageBus.syncPublisher(KotlinModificationEvent.TOPIC)
                .onModification(KotlinGlobalSourceModuleStateModificationEvent)
        }
        info("Applied ${sourceChanges.size} file changes from disk")
        return true
    }

    fun lintOpenFiles() {
        try {
            index.openedKtFiles.forEach { (_, file) -> updateDiagnostics(file) }
        } catch (e: Throwable) {
            if (!isCancellation(e)) throw e
        }
    }

    fun onCloseFile(rawPath: String) {
        val path = rawPath.normalizeUri()
        index.closeKtFile(path)
        index.sourceFileChangedOnDisk(path)
    }

    private fun loadKtFile(path: String): KtFile? {
        val virtualFile = project.read {
            VirtualFileManager.getInstance().findFileByUrl(path)
        } ?: return null
        return project.read { PsiManager.getInstance(project).findFile(virtualFile) as? KtFile }
    }

    private fun updateDiagnostics(ktFile: KtFile) = ServerStatus.analyzing(ktFile.name) {
        val allDiagnostics = project.cancellableRead {
            val syntaxDiagnostics = PsiTreeUtil.collectElementsOfType(ktFile, PsiErrorElement::class.java).map {
                Diagnostic(
                    it.textRange.toLspRange(ktFile),
                    it.errorDescription,
                    DiagnosticSeverity.Error,
                    "Kotlin LSP",
                    "SYNTAX"
                )
            }
            val (analysisDiagnostics, stabilityDiagnostics) = analyze(ktFile) {
                val diagnostics = ktFile.collectDiagnostics(KaDiagnosticCheckerFilter.EXTENDED_AND_COMMON_CHECKERS)
                val lspDiagnostics = diagnostics.map {
                    Diagnostic(
                        it.textRanges.first().toLspRange(ktFile),
                        it.defaultMessage,
                        it.severity.toLspSeverity(),
                        "Kotlin LSP",
                        it.factoryName
                    )
                }
                val stability = if (LaunchOptions.composeStability) unstableParameterWarnings(ktFile) else emptyList()
                lspDiagnostics to stability
            }
            syntaxDiagnostics + analysisDiagnostics + stabilityDiagnostics
        }
        notifier.onDiagnostics(PublishDiagnosticsParams(ktFile.virtualFile.url.normalizeUri(), allDiagnostics))
        logProfileInfo()
    }

    @Suppress("DEPRECATION")
    fun editFile(rawPath: String, version: Int, changes: List<TextDocumentContentChangeEvent>) {
        if (changes.isEmpty()) return
        val path = rawPath.normalizeUri()
        val ktFile = index.getOpenedKtFile(path) ?: return
        val doc = project.read { psiDocumentManager.getDocument(ktFile) } ?: return

        project.write {
            disableDocumentThreadingAssertion(doc)
            try {
                for (change in changes) {
                    val normalizedText = change.text.replace("\r\n", "\n")
                    val range = change.range
                    if (range == null) {
                        doc.setText(normalizedText)
                    } else {
                        val startOffset = positionToDocOffset(doc, range.start)
                        val endOffset = positionToDocOffset(doc, range.end)
                        doc.replaceString(startOffset, endOffset, normalizedText)
                    }
                }
                psiDocumentManager.commitDocument(doc)
                ktFile.onContentReload()
            } catch (t: Throwable) {
                warn("Applying an edit to $path failed: $t")
                throw t
            }

            ktFile.node
            (PsiModificationTracker.getInstance(project) as? PsiModificationTrackerImpl)?.incCounter()
            KaSourceModificationService.getInstance(project)
                .handleElementModification(ktFile, KaElementModificationType.Unknown)
            directInheritors.fileChanged(ktFile.virtualFile.url, ktFile)
        }
    }

    private fun positionToDocOffset(doc: com.intellij.openapi.editor.Document, pos: Position): Int {
        val textLength = doc.textLength
        if (textLength == 0 || pos.line < 0) return 0
        if (pos.line >= doc.lineCount) return textLength
        val lineStart = doc.getLineStartOffset(pos.line)
        val lineEnd = doc.getLineEndOffset(pos.line)
        val safeChar = pos.character.coerceIn(0, (lineEnd - lineStart).coerceAtLeast(0))
        return (lineStart + safeChar).coerceIn(0, textLength)
    }

    fun lintFile(rawPath: String, edited: Boolean = true) {
        val path = rawPath.normalizeUri()
        val ktFile = index.getOpenedKtFile(path) ?: return
        if (edited) index.queueOnFileChanged(ktFile)

        try {
            if (!edited) warmUpCompletion(ktFile)
            updateDiagnostics(ktFile)
            if (edited) {
                index.openedKtFiles.forEach { (key, file) ->
                    if (key != path) updateDiagnostics(file)
                }
            }
        } catch (e: Throwable) {
            if (!isCancellation(e)) throw e
        }
    }

    private fun warmUpCompletion(ktFile: KtFile) {
        val body = project.cancellableRead {
            PsiTreeUtil.findChildrenOfType(ktFile, KtNamedFunction::class.java)
                .firstNotNullOfOrNull { it.bodyBlockExpression }
        } ?: return
        project.cancellableRead {
            analyze(ktFile) {
                val context = ktFile.scopeContext(body)
                for (scope in context.scopes) {
                    scope.scope.callables { true }.forEach { _ -> }
                }
                warmUpDefaultImports(ktFile, body)
            }
        }
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        index.close()
        try {
            project.write {
                if (!project.isDisposed) Disposer.dispose(projectDisposable)
            }
        } catch (_: Throwable) {
        }
    }

    private fun getKtFile(rawPath: String): KtFile? {
        val path = rawPath.normalizeUri()
        if (isLibrarySourceCopy(path)) return null
        index.getOpenedKtFile(path)?.let { return it }

        val virtualFile = project.read {
            VirtualFileManager.getInstance().findFileByUrl(path)
        } ?: return null

        return index.getKtFile(virtualFile)
    }

    fun organizeImports(path: String, isCanceled: () -> Boolean = { false }): List<TextEdit> {
        val ktFile = getKtFile(path) ?: return emptyList()
        return project.cancellableRead(isCanceled) { organizeImportsEdits(ktFile) }
    }

    fun format(path: String): List<TextEdit> {
        val ktFile = getKtFile(path) ?: return emptyList()
        val text = project.read { ktFile.text }
        return Formatting.formatEdits(text, path.uriToPath())
    }

    fun signatureHelp(path: String, position: Position): SignatureHelp? {
        val ktFile = getKtFile(path) ?: return null
        return project.read { signatureHelpAction(ktFile, position.toOffset(ktFile), index) }
    }

    fun inlayHints(path: String, range: Range, isCanceled: () -> Boolean = { false }): List<InlayHint> {
        val ktFile = getKtFile(path) ?: return emptyList()
        return project.cancellableRead(isCanceled) {
            analyze(ktFile) {
                val visible = TextRange(range.start.toOffset(ktFile), range.end.toOffset(ktFile))
                parameterNameHints(ktFile, visible, LaunchOptions.parameterNameHints) +
                    if (LaunchOptions.composeStability) stabilityInlayHints(ktFile, range) else emptyList()
            }
        }
    }

    fun hover(path: String, position: Position): Pair<String, Range>? {
        val normalized = path.normalizeUri()
        if (isLibrarySourceCopy(normalized)) return null
        val ktFile = getKtFile(normalized) ?: return null
        return project.read { hoverAction(ktFile, position, index) }
    }

    fun goToDefinition(rawPath: String, position: Position): List<Location?>? {
        val path = rawPath.normalizeUri()
        if (path.endsWith(".java")) return project.read { javaSourceDefinition(project, path, position, index) }
        if (isLibrarySourceCopy(path)) return project.read { kotlinSourceDefinition(project, path, position, index, broadestModule.value) }
        val ktFile = getKtFile(path) ?: return null
        return goToDefinitionAction(project, ktFile, position, index)
    }

    fun goToImplementation(path: String, position: Position, isCanceled: () -> Boolean = { false }): List<Location?>? {
        val ktFile = getKtFile(path) ?: return null
        return project.cancellableRead(isCanceled) { goToImplementationAction(ktFile, position, isCanceled) }
    }

    fun autocomplete(path: String, position: Position, smart: Boolean = false, onPartial: () -> Unit = {}): List<CompletionItem> {
        val ktFile = getKtFile(path) ?: return emptyList()
        return project.read {
            val offset = position.toOffset(ktFile)
            autocompleteAction(ktFile, offset, index, onPartial, smart).toList()
        }
    }

    fun getCodeActions(path: String, range: Range, diagnostics: List<Diagnostic>, isCanceled: () -> Boolean = { false }): List<CodeAction> {
        val normalized = path.normalizeUri()
        val ktFile = getKtFile(normalized) ?: return emptyList()

        return project.cancellableRead(isCanceled) {
            val context = CodeActionContext(ktFile, range, diagnostics, normalized, index)
            codeActionRegistry.getCodeActions(context)
        }
    }

    fun findReferences(path: String, position: Position, includeDeclaration: Boolean = true, checkCanceled: () -> Unit = {}): List<Location>? {
        val ktFile = getKtFile(path) ?: return null
        return findReferencesAction(project, ktFile, position, index, includeDeclaration, checkCanceled)
    }

    fun documentSymbols(path: String, isCanceled: () -> Boolean = { false }): List<DocumentSymbol> {
        val ktFile = getKtFile(path) ?: return emptyList()
        return project.cancellableRead(isCanceled) { documentSymbolsAction(ktFile) }
    }

    fun rename(path: String, position: Position, newName: String): WorkspaceEdit? {
        val ktFile = getKtFile(path) ?: return null
        return project.read { renameAction(ktFile, position, newName, index) }
    }

    fun semanticTokens(rawPath: String, isCanceled: () -> Boolean = { false }): SemanticTokens? {
        val path = rawPath.normalizeUri()
        librarySourceCopy(path)?.let { return project.read { semanticHighlightingAction(it, resolve = false) } }
        val ktFile = getKtFile(path) ?: return null
        return project.cancellableRead(isCanceled) { semanticHighlightingAction(ktFile) }
    }

    fun semanticTokensRange(rawPath: String, range: Range, isCanceled: () -> Boolean = { false }): SemanticTokens? {
        val path = rawPath.normalizeUri()
        librarySourceCopy(path)?.let { return project.read { semanticHighlightingRangeAction(it, range, resolve = false) } }
        val ktFile = getKtFile(path) ?: return null
        return project.cancellableRead(isCanceled) { semanticHighlightingRangeAction(ktFile, range) }
    }

    private fun librarySourceCopy(path: String): KtFile? {
        if (!isLibrarySourceCopy(path) || !path.endsWith(".kt")) return null
        val file = File(path.uriToPath()).takeIf { it.isFile } ?: return null
        return project.read {
            PsiFileFactory.getInstance(project)
                .createFileFromText(file.name, KotlinLanguage.INSTANCE, file.readText(), false, false) as? KtFile
        }
    }
}

internal fun stubReportingConfiguration(): CompilerConfiguration =
    CompilerConfiguration.create(BaseDiagnosticsCollector.DoNothing, MessageCollector.NONE)

private val appDisposable: Disposable = Disposer.newDisposable("LSPAnalysisAPISession.application")

private val docAssertThreadingField: java.lang.reflect.Field? = runCatching {
    com.intellij.openapi.editor.impl.DocumentImpl::class.java.getDeclaredField("myAssertThreading").apply {
        isAccessible = true
    }
}.getOrNull()

private fun disableDocumentThreadingAssertion(doc: com.intellij.openapi.editor.Document) {
    if (doc is com.intellij.openapi.editor.impl.DocumentImpl) {
        runCatching { docAssertThreadingField?.setBoolean(doc, false) }
    }
}
