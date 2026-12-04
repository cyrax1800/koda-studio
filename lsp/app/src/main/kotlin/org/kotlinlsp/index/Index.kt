package org.kotlinlsp.index

import com.github.benmanes.caffeine.cache.Caffeine
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import org.jetbrains.kotlin.psi.KtFile
import org.kotlinlsp.analysis.modules.Module
import org.kotlinlsp.analysis.modules.SourceModule
import org.kotlinlsp.analysis.modules.asFlatSequence
import org.kotlinlsp.common.ServerStatus
import org.kotlinlsp.common.getCachePath
import org.kotlinlsp.common.normalizeUri
import org.kotlinlsp.common.read
import org.kotlinlsp.common.readHeldWhileWriteWaits
import org.kotlinlsp.common.uriToPath
import org.kotlinlsp.common.warn
import org.kotlinlsp.index.db.Database
import org.kotlinlsp.index.worker.WorkerThread
import org.kotlinlsp.index.worker.WorkerThreadNotifier
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

interface IndexNotifier {
    fun onBackgroundIndexFinished()
}

class Index(
    private val modules: List<Module>,
    private val project: Project,
    val rootFolder: String,
    notifier: IndexNotifier
) {
    private val sourceFileScanningFinishedSignal = CountDownLatch(1)
    private val workerThreadNotifier = object : WorkerThreadNotifier {
        override fun onSourceFileScanningFinished() {
            sourceFileScanningFinishedSignal.countDown()
        }

        override fun onBackgroundIndexFinished() = notifier.onBackgroundIndexFinished()
    }
    private val db = Database(rootFolder)
    private val workerThreadRunner = WorkerThread(db, project, workerThreadNotifier)
    private val workerThread = Thread(workerThreadRunner, "KotlinLSP-Worker")
    private val scanFilesThreadRunner = ScanFilesThread(workerThreadRunner, modules, db)
    private val scanFilesThread = Thread(scanFilesThreadRunner, "KotlinLSP-ScanFiles")
    private val openedFiles: MutableMap<String, KtFile> = ConcurrentHashMap()

    private val ktFileCache = Caffeine.newBuilder()
        .maximumSize(100)
        .build<String, KtFile>()

    fun syncIndexInBackground() {
        ServerStatus.setPhase(ServerStatus.Phase.INDEXING)
        workerThread.start()
        scanFilesThread.start()
    }

    fun removeFile(url: String) {
        val normalized = url.normalizeUri()
        ktFileCache.invalidate(normalized)
        ktFileCache.invalidate(url)
        db.removeFile(url)
        if (normalized != url) db.removeFile(normalized)
    }

    fun forgetCachedFile(url: String) {
        ktFileCache.invalidate(url.normalizeUri())
        ktFileCache.invalidate(url)
    }

    fun indexNow(ktFile: KtFile) = org.kotlinlsp.index.worker.indexKtFile(project, ktFile, db)

    fun queueOnFileChanged(ktFile: KtFile) {
        workerThreadRunner.submitCommand(Command.IndexModifiedFile(ktFile))
    }

    fun close() {
        scanFilesThreadRunner.signalToStop()
        workerThreadRunner.signalStop()
        sourceFileScanningFinishedSignal.countDown()
        scanFilesThread.interrupt()
        workerThread.interrupt()
        runCatching { scanFilesThread.join(5_000) }
        runCatching { workerThread.join(5_000) }

        wordIndex.save()
        db.close()
    }

    fun <T> query(block: (connection: Database) -> T): T {
        awaitSourceScan()
        return block(db)
    }

    private fun awaitSourceScan() {
        while (!sourceFileScanningFinishedSignal.await(50, TimeUnit.MILLISECONDS)) {
            ProgressManager.checkCanceled()
            if (project.readHeldWhileWriteWaits()) throw ProcessCanceledException()
        }
    }

    fun openKtFile(path: String, ktFile: KtFile) {
        openedFiles[path.normalizeUri()] = ktFile
    }

    fun closeKtFile(path: String) {
        openedFiles.remove(path.normalizeUri())
    }

    fun getOpenedKtFile(path: String): KtFile? = openedFiles[path.normalizeUri()]

    val openedKtFiles: Sequence<Map.Entry<String, KtFile>>
        get() = openedFiles.asSequence()

    fun getKtFile(virtualFile: VirtualFile): KtFile? {
        val key = virtualFile.url.normalizeUri()
        openedFiles[key]?.let { return it }
        ktFileCache.getIfPresent(key)?.let { return it }

        val ktFile = project.read { PsiManager.getInstance(project).findFile(virtualFile) as? KtFile } ?: return null
        ktFileCache.put(key, ktFile)
        return ktFile
    }

    fun sourceFilesMentioning(word: String): List<KtFile> {
        if (word.isEmpty()) return emptyList()
        val pattern = wordPattern(word)
        val opened = openedFiles.filter { (_, file) -> pattern.containsMatchIn(file.text) }.values
        val onDisk = wordIndex.filesMentioning(word)
            .filter { it.endsWith(".kt") && Paths.get(it).toUri().toString().normalizeUri() !in openedFiles }
            .mapNotNull { path ->
                val url = Paths.get(path).toUri().toString().normalizeUri()
                project.read { VirtualFileManager.getInstance().findFileByUrl(url) }?.let(::getKtFile)
            }
        return opened + onDisk
    }

    fun javaFilesMentioning(word: String): List<PsiJavaFile> {
        if (word.isEmpty()) return emptyList()
        return wordIndex.filesMentioning(word)
            .filter { it.endsWith(".java") }
            .mapNotNull { path ->
                val url = Paths.get(path).toUri().toString().normalizeUri()
                project.read {
                    val virtualFile = VirtualFileManager.getInstance().findFileByUrl(url) ?: return@read null
                    PsiManager.getInstance(project).findFile(virtualFile) as? PsiJavaFile
                }
            }
    }

    private val wordIndex = WordIndex(
        roots = { modules.asFlatSequence().filterIsInstance<SourceModule>().flatMap { it.contentRoots.asSequence() }.toList() },
        saveFile = getCachePath(rootFolder).resolve("word-index.bin"),
    )

    fun warmUpWordIndex() {
        Thread({
            runCatching { wordIndex.warmUp() }.onFailure { warn("Word index failed: $it") }
        }, "KotlinLSP-word-index").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    fun sourceFileChangedOnDisk(url: String) = wordIndex.update(url.uriToPath())

    private fun wordPattern(word: String) = Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(word)}(?![\\p{L}\\p{N}_])")

    fun addVirtualFileToModuleScope(virtualFile: VirtualFile) {
        val filePath = Paths.get(virtualFile.path).toAbsolutePath().normalize()
        modules.asFlatSequence()
            .filterIsInstance<SourceModule>()
            .firstOrNull { module ->
                module.contentRoots.any { root -> filePath.startsWith(root.toAbsolutePath().normalize()) }
            }
            ?.addFileToContentScope(virtualFile)
    }
}
