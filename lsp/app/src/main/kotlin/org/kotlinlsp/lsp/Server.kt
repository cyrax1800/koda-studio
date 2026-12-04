package org.kotlinlsp.lsp

import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionOptions
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionOptions
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.SemanticTokensRangeParams
import org.eclipse.lsp4j.SemanticTokensWithRegistrationOptions
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.ServerInfo
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpOptions
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressCreateParams
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.WorkDoneProgressKind
import org.eclipse.lsp4j.WorkDoneProgressReport
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.CompletableFutures
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import org.kotlinlsp.actions.autocomplete.MAX_COMPLETION_ITEMS
import org.kotlinlsp.actions.autocomplete.SmartCompletion
import org.kotlinlsp.analysis.AnalysisSession
import org.kotlinlsp.analysis.AnalysisSessionNotifier
import org.kotlinlsp.common.LaunchOptions
import org.kotlinlsp.common.ServerStatus
import org.kotlinlsp.common.error
import org.kotlinlsp.common.getLspVersion
import org.kotlinlsp.common.info
import org.kotlinlsp.common.isCancellation
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.setupLogger
import org.kotlinlsp.common.uriToPath
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TYPING_PAUSE_MS = 300L
private const val SLOW_REQUEST_MS = 1000L
private const val STATUS_PROGRESS_TOKEN = "koda-status"

interface KotlinLanguageServerNotifier {
    fun onExit() {}
    fun onBackgroundIndexingFinished() {}
}

class KotlinLanguageServer(
    private val notifier: KotlinLanguageServerNotifier
) : LanguageServer, TextDocumentService, WorkspaceService, LanguageClientAware {
    private lateinit var client: LanguageClient
    private lateinit var loadedSession: AnalysisSession
    private val analysisSession: AnalysisSession
        get() = if (::loadedSession.isInitialized) loadedSession
        else throw ResponseErrorException(ResponseError(ResponseErrorCode.ServerNotInitialized, "The Kotlin project isn't loaded", null))
    private lateinit var rootPath: String
    private val searchExecutor = Executors.newFixedThreadPool(2) { Thread(it, "KotlinLSP-search").apply { isDaemon = true } }
    private val lintExecutor = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "KotlinLSP-Lint")
    }
    private val lintFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val interactiveExecutor = Executors.newFixedThreadPool(2) { Thread(it, "KotlinLSP-interactive").apply { isDaemon = true } }
    private val backgroundExecutor = Executors.newFixedThreadPool(3) { Thread(it, "KotlinLSP-background").apply { isDaemon = true } }

    private val editsByDocument = ConcurrentHashMap<String, Long>()
    private val interactiveEpochs = ConcurrentHashMap<String, AtomicLong>()
    private val activeInteractive = ConcurrentHashMap<String, CompletableFuture<*>>()
    @Volatile private var lastEditAt = 0L
    @Volatile private var supportsWorkDoneProgress = false
    private val statusProgressActive = AtomicBoolean(false)

    private fun <T> interactive(name: String, cancellableKey: String? = null, compute: () -> T): CompletableFuture<T> {
        val received = System.nanoTime()
        val epoch = cancellableKey?.let { key ->
            interactiveEpochs.computeIfAbsent(key) { AtomicLong(0) }.incrementAndGet()
        }
        val future = CompletableFutures.computeAsync(interactiveExecutor) { cancel ->
            val stale = {
                cancel.isCanceled || (cancellableKey != null && interactiveEpochs[cancellableKey]?.get() != epoch)
            }
            if (stale()) {
                throw ResponseErrorException(ResponseError(ResponseErrorCode.RequestCancelled, "Superseded $name request", null))
            }
            compute().also {
                val ms = (System.nanoTime() - received) / 1_000_000
                if (ms > SLOW_REQUEST_MS) info("Slow $name: $ms ms")
            }
        }
        if (cancellableKey != null) {
            activeInteractive.put(cancellableKey, future)?.cancel(false)
        }
        return future
    }

    private fun <T> background(uri: String, compute: (isCanceled: () -> Boolean) -> T): CompletableFuture<T> {
        val document = uri.normalizeUri()
        val editsBefore = editsOf(document)
        val changed = { editsOf(document) != editsBefore }
        return CompletableFutures.computeAsync(backgroundExecutor) { cancel ->
            val contentModified = { ResponseErrorException(ResponseError(ResponseErrorCode.ContentModified, "Content modified", null)) }
            while (true) {
                while (true) {
                    if (cancel.isCanceled || changed()) throw contentModified()
                    val quiet = lastEditAt + TYPING_PAUSE_MS - System.currentTimeMillis()
                    if (quiet <= 0) break
                    try {
                        Thread.sleep(quiet)
                    } catch (_: InterruptedException) {
                        throw contentModified()
                    }
                }
                try {
                    return@computeAsync compute { cancel.isCanceled || changed() }
                } catch (e: Throwable) {
                    if (!isCancellation(e)) throw e
                    if (cancel.isCanceled || changed()) throw contentModified()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException()
        }
    }

    private fun editsOf(uri: String): Long = editsByDocument[uri] ?: 0L

    fun onStatusChanged(status: ServerStatus.Status) {
        if (!supportsWorkDoneProgress || !::client.isInitialized) return
        val token = Either.forLeft<String, Int>(STATUS_PROGRESS_TOKEN)
        when (status.state) {
            "loading", "indexing" -> {
                val pct = if (status.toIndex > 0) ((status.indexed * 100) / status.toIndex).coerceIn(0, 100) else null
                val msg = when {
                    status.state == "indexing" && status.toIndex > 0 -> "Indexing (${status.indexed}/${status.toIndex})"
                    status.preparing != null -> "Preparing ${status.preparing}"
                    status.state == "indexing" -> "Indexing project"
                    else -> "Loading Kotlin project"
                }
                if (statusProgressActive.compareAndSet(false, true)) {
                    try {
                        client.createProgress(WorkDoneProgressCreateParams(token))
                    } catch (_: Throwable) {
                    }
                    val begin = WorkDoneProgressBegin().apply {
                        title = "Koda Kotlin"
                        message = msg
                        percentage = pct
                    }
                    client.notifyProgress(ProgressParams(token, Either.forLeft(begin)))
                } else {
                    val report = WorkDoneProgressReport().apply {
                        message = msg
                        percentage = pct
                    }
                    client.notifyProgress(ProgressParams(token, Either.forLeft(report)))
                }
            }
            "ready", "failed" -> {
                if (statusProgressActive.compareAndSet(true, false)) {
                    val end = WorkDoneProgressEnd().apply {
                        message = if (status.state == "ready") "Ready" else (status.message ?: "Failed")
                    }
                    client.notifyProgress(ProgressParams(token, Either.forLeft(end)))
                }
            }
        }
    }

    private val analysisSessionNotifier = object : AnalysisSessionNotifier {
        override fun onBackgroundIndexFinished() {
            notifier.onBackgroundIndexingFinished()
        }

        override fun onDiagnostics(params: PublishDiagnosticsParams) {
            client.publishDiagnostics(params)
        }

        override fun onReportProgress(phase: WorkDoneProgressKind, progressToken: String, text: String) {
            val notification = when (phase) {
                WorkDoneProgressKind.begin -> WorkDoneProgressBegin().apply { title = text }
                WorkDoneProgressKind.report -> WorkDoneProgressReport().apply { message = text }
                WorkDoneProgressKind.end -> WorkDoneProgressEnd().apply { message = text }
            }
            val params = ProgressParams().apply {
                token = Either.forLeft(progressToken)
                value = Either.forLeft(notification)
            }
            client.notifyProgress(params)
        }
    }

    private var canWatchFiles = false

    private fun watchSourceFiles() {
        val options = DidChangeWatchedFilesRegistrationOptions(listOf(FileSystemWatcher(Either.forLeft("**/*.{kt,java}"))))
        val registration = Registration("koda-source-watcher", "workspace/didChangeWatchedFiles", options)
        client.registerCapability(RegistrationParams(listOf(registration))).exceptionally {
            info("Couldn't register file watchers: ${it.message}")
            null
        }
    }

    @Suppress("DEPRECATION")
    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        val capabilities = ServerCapabilities().apply {
            textDocumentSync = Either.forLeft(TextDocumentSyncKind.Incremental)
            hoverProvider = Either.forLeft(true)
            definitionProvider = Either.forLeft(true)
            completionProvider = CompletionOptions(false, listOf(".", "@"))
            implementationProvider = Either.forLeft(true)
            codeActionProvider = Either.forRight(CodeActionOptions(listOf(CodeActionKind.QuickFix, CodeActionKind.SourceOrganizeImports)))
            documentFormattingProvider = Either.forLeft(true)
            referencesProvider = Either.forLeft(true)
            documentSymbolProvider = Either.forLeft(true)
            renameProvider = Either.forLeft(true)
            inlayHintProvider = Either.forLeft(true)
            signatureHelpProvider = SignatureHelpOptions(listOf("(", ","), listOf(",", "="))
            semanticTokensProvider = SemanticTokensWithRegistrationOptions().apply {
                legend = SemanticTokensLegend().apply {
                    tokenTypes = listOf(
                        "namespace", "class", "enum", "interface", "struct", "typeParameter", "type",
                        "parameter", "variable", "property", "enumMember", "decorator", "event",
                        "function", "method", "macro", "label", "comment", "string", "keyword",
                        "number", "regexp", "operator"
                    )
                    tokenModifiers = listOf(
                        "declaration", "definition", "readonly", "static", "deprecated", "abstract",
                        "async", "modification", "documentation", "defaultLibrary"
                    )
                }
                full = Either.forLeft(true)
                range = Either.forLeft(true)
            }
        }
        val serverInfo = ServerInfo().apply {
            name = "kotlin-lsp"
            version = getLspVersion()
        }

        LaunchOptions.read(params.initializationOptions)
        canWatchFiles = params.capabilities?.workspace?.didChangeWatchedFiles?.dynamicRegistration == true
        supportsWorkDoneProgress = params.capabilities?.window?.workDoneProgress == true
        val rootUri = params.workspaceFolders?.firstOrNull()?.uri ?: params.rootUri
            ?: throw ResponseErrorException(ResponseError(ResponseErrorCode.InvalidParams, "No workspaceFolders or rootUri provided", null))
        rootPath = rootUri.uriToPath()

        return completedFuture(InitializeResult(capabilities, serverInfo))
    }

    override fun initialized(params: InitializedParams) {
        setupLogger(client)
        info(rootPath)
        if (LaunchOptions.watchFiles && canWatchFiles) watchSourceFiles()

        try {
            loadedSession = AnalysisSession(analysisSessionNotifier, rootPath)
        } catch (t: Throwable) {
            val message = "The Kotlin server couldn't load the project: ${t.message ?: t.javaClass.simpleName}"
            error("$message\n${t.stackTraceToString()}")
            ServerStatus.failed(message)
            client.showMessage(MessageParams(MessageType.Error, message))
        }
    }

    private val stopped = AtomicBoolean(false)

    private fun stopSession() {
        if (!stopped.compareAndSet(false, true)) return
        lintFutures.values.forEach { it.cancel(true) }
        lintFutures.clear()
        val executors = listOf(searchExecutor, lintExecutor, interactiveExecutor, backgroundExecutor)
        executors.forEach { it.shutdownNow() }
        executors.forEach {
            try {
                it.awaitTermination(300, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
        if (::loadedSession.isInitialized) loadedSession.dispose()
    }

    override fun shutdown(): CompletableFuture<Any> {
        stopSession()
        Thread({
            Thread.sleep(2000)
            exit()
        }, "KotlinLSP-Shutdown").apply { isDaemon = true }.start()
        return completedFuture(null)
    }

    private val exited = AtomicBoolean(false)

    override fun exit() {
        if (!exited.compareAndSet(false, true)) return
        stopSession()
        notifier.onExit()
    }

    override fun getTextDocumentService(): TextDocumentService = this
    override fun getWorkspaceService(): WorkspaceService = this

    override fun didOpen(params: DidOpenTextDocumentParams) {
        val uri = params.textDocument.uri.normalizeUri()
        analysisSession.onOpenFile(uri)
        lintExecutor.execute { analysisSession.lintFile(uri, edited = false) }
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        val uri = params.textDocument.uri.normalizeUri()
        editsByDocument.merge(uri, 1L, Long::plus)
        lastEditAt = System.currentTimeMillis()
        analysisSession.editFile(uri, params.textDocument.version, params.contentChanges)

        val scheduled = lintExecutor.schedule({
            analysisSession.lintFile(uri)
        }, TYPING_PAUSE_MS, TimeUnit.MILLISECONDS)
        lintFutures.put(uri, scheduled)?.cancel(false)
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        val uri = params.textDocument.uri.normalizeUri()
        lintFutures.remove(uri)?.cancel(false)
        analysisSession.onCloseFile(uri)
    }

    override fun didSave(params: DidSaveTextDocumentParams) {}

    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {}

    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        if (analysisSession.onFilesChanged(params.changes)) lintExecutor.execute { analysisSession.lintOpenFiles() }
    }

    override fun completion(params: CompletionParams): CompletableFuture<Either<MutableList<CompletionItem>, CompletionList>> {
        val smart = SmartCompletion.consume()
        val uri = params.textDocument.uri.normalizeUri()
        return interactive("completion", cancellableKey = "completion:$uri") {
            var partial = false
            val completions = analysisSession.autocomplete(uri, params.position, smart) { partial = true }
            val incomplete = partial || completions.size >= MAX_COMPLETION_ITEMS
            Either.forRight(CompletionList(incomplete, completions))
        }
    }

    @JsonNotification("koda/smartCompletion")
    fun smartCompletion() = SmartCompletion.request()

    override fun connect(params: LanguageClient) {
        client = params
    }

    override fun hover(params: HoverParams): CompletableFuture<Hover?> {
        val uri = params.textDocument.uri.normalizeUri()
        return interactive("hover", cancellableKey = "hover:$uri") { hoverAt(uri, params.position) }
    }

    private fun hoverAt(uri: String, position: org.eclipse.lsp4j.Position): Hover? {
        val (markdown, range) = analysisSession.hover(uri, position) ?: return null
        val content = MarkupContent().apply {
            kind = "markdown"
            value = markdown
        }
        return Hover().apply {
            contents = Either.forRight(content)
            this.range = range
        }
    }

    override fun definition(params: DefinitionParams): CompletableFuture<Either<MutableList<out Location>, MutableList<out LocationLink>>?> {
        val uri = params.textDocument.uri.normalizeUri()
        return interactive("go to definition") {
            val locations = analysisSession.goToDefinition(uri, params.position)?.filterNotNull()?.toMutableList()
            if (locations.isNullOrEmpty()) null else Either.forLeft(locations)
        }
    }

    override fun implementation(params: ImplementationParams): CompletableFuture<Either<List<Location>, List<LocationLink>>?> {
        val uri = params.textDocument.uri.normalizeUri()
        return CompletableFutures.computeAsync(searchExecutor) { cancel ->
            val locations = analysisSession.goToImplementation(uri, params.position) { cancel.isCanceled }?.filterNotNull()
            if (locations.isNullOrEmpty()) null else Either.forLeft<List<Location>, List<LocationLink>>(locations)
        }
    }

    override fun codeAction(params: CodeActionParams): CompletableFuture<List<Either<Command, CodeAction>>> =
        background(params.textDocument.uri) { isCanceled -> codeActionsFor(params, isCanceled) }

    private fun codeActionsFor(params: CodeActionParams, isCanceled: () -> Boolean): List<Either<Command, CodeAction>> {
        val uri = params.textDocument.uri.normalizeUri()
        val only = params.context.only
        val wantsOrganize = only != null && only.any { CodeActionKind.SourceOrganizeImports.startsWith(it) }
        val wantsOthers = only == null || only.any { !it.startsWith(CodeActionKind.Source) }
        val actions = mutableListOf<CodeAction>()
        if (wantsOthers) actions += analysisSession.getCodeActions(uri, params.range, params.context.diagnostics, isCanceled)
        if (wantsOrganize) {
            val importEdits = analysisSession.organizeImports(uri, isCanceled)
            actions += CodeAction("Optimize imports").apply {
                kind = CodeActionKind.SourceOrganizeImports
                edit = WorkspaceEdit(mapOf(params.textDocument.uri to importEdits))
            }
        }
        return actions.map { Either.forRight(it) }
    }

    override fun formatting(params: DocumentFormattingParams): CompletableFuture<List<TextEdit>> {
        val uri = params.textDocument.uri.normalizeUri()
        return interactive("formatting") { analysisSession.format(uri) }
    }

    override fun signatureHelp(params: SignatureHelpParams): CompletableFuture<SignatureHelp?> {
        val uri = params.textDocument.uri.normalizeUri()
        return interactive("signature help", cancellableKey = "signatureHelp:$uri") {
            analysisSession.signatureHelp(uri, params.position)
        }
    }

    override fun inlayHint(params: InlayHintParams): CompletableFuture<List<InlayHint>> {
        val uri = params.textDocument.uri.normalizeUri()
        return background(uri) { isCanceled -> analysisSession.inlayHints(uri, params.range, isCanceled) }
    }

    override fun references(params: ReferenceParams): CompletableFuture<List<Location>?> {
        val uri = params.textDocument.uri.normalizeUri()
        return CompletableFutures.computeAsync(searchExecutor) { cancel ->
            analysisSession.findReferences(uri, params.position, params.context?.isIncludeDeclaration ?: true) {
                cancel.checkCanceled()
            }
        }
    }

    override fun documentSymbol(params: DocumentSymbolParams): CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> {
        val uri = params.textDocument.uri.normalizeUri()
        return background(uri) { isCanceled -> analysisSession.documentSymbols(uri, isCanceled).map { Either.forRight(it) } }
    }

    override fun rename(params: RenameParams): CompletableFuture<WorkspaceEdit?> {
        val uri = params.textDocument.uri.normalizeUri()
        return interactive("rename") { analysisSession.rename(uri, params.position, params.newName) }
    }

    override fun semanticTokensFull(params: SemanticTokensParams): CompletableFuture<SemanticTokens?> {
        val uri = params.textDocument.uri.normalizeUri()
        return background(uri) { isCanceled -> analysisSession.semanticTokens(uri, isCanceled) }
    }

    override fun semanticTokensRange(params: SemanticTokensRangeParams): CompletableFuture<SemanticTokens?> {
        val uri = params.textDocument.uri.normalizeUri()
        return background(uri) { isCanceled -> analysisSession.semanticTokensRange(uri, params.range, isCanceled) }
    }
}
