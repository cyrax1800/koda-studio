package org.kotlinlsp.index.worker

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiManager
import org.jetbrains.kotlin.psi.KtFile
import org.kotlinlsp.common.ServerStatus
import org.kotlinlsp.common.error
import org.kotlinlsp.common.info
import org.kotlinlsp.common.read
import org.kotlinlsp.index.Command
import org.kotlinlsp.index.IndexNotifier
import org.kotlinlsp.index.db.Database
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

interface WorkerThreadNotifier : IndexNotifier {
    fun onSourceFileScanningFinished()
}

class WorkerThread(
    private val db: Database,
    private val project: Project,
    private val notifier: WorkerThreadNotifier
) : Runnable {
    private val workQueue = WorkQueue<Command>()
    private val indexThreadPool = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
    )
    private val sourceThreadPool = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
    )
    private val isShuttingDown = AtomicBoolean(false)

    fun signalStop() {
        isShuttingDown.set(true)
        workQueue.stop(Command.Stop)
        indexThreadPool.shutdownNow()
        sourceThreadPool.shutdownNow()
    }

    override fun run() {
        val scanCount = AtomicInteger(0)
        val indexCount = AtomicInteger(0)
        val sourceCount = AtomicInteger(0)

        while (!isShuttingDown.get()) {
            val command = try {
                workQueue.take()
            } catch (_: InterruptedException) {
                break
            }

            when (command) {
                is Command.Stop -> {
                    isShuttingDown.set(true)
                    indexThreadPool.shutdownNow()
                    sourceThreadPool.shutdownNow()
                    runCatching {
                        indexThreadPool.awaitTermination(5, TimeUnit.SECONDS)
                        sourceThreadPool.awaitTermination(5, TimeUnit.SECONDS)
                    }
                    break
                }
                is Command.ScanSourceFile -> {
                    if (isShuttingDown.get()) break
                    if (!command.virtualFile.url.startsWith("file://")) continue
                    if (!command.virtualFile.extension.equals("kt", ignoreCase = true)) continue

                    val ktFile = project.read { PsiManager.getInstance(project).findFile(command.virtualFile) } as? KtFile ?: continue
                    scanKtFile(project, ktFile, db)
                    scanCount.incrementAndGet()
                }
                is Command.IndexSource -> {
                    if (isShuttingDown.get() || sourceThreadPool.isShutdown) continue
                    sourceThreadPool.submit {
                        if (isShuttingDown.get()) return@submit
                        try {
                            if (command.virtualFile.extension.equals("kt", true) || command.virtualFile.extension.equals("java", true)) {
                                sourceCount.incrementAndGet()
                                indexSourceFile(project, command.virtualFile, db)
                            }
                        } catch (e: Exception) {
                            if (!isShuttingDown.get()) {
                                error("Failed to index source file ${command.virtualFile.url}: ${e.message}")
                                error(e.stackTraceToString())
                            }
                        }
                    }
                }
                is Command.IndexFile -> {
                    if (isShuttingDown.get() || indexThreadPool.isShutdown) continue
                    ServerStatus.fileQueued()
                    indexThreadPool.submit {
                        if (isShuttingDown.get()) return@submit
                        try {
                            if (command.virtualFile.url.startsWith("file://")) {
                                if (!command.virtualFile.extension.equals("kt", ignoreCase = true)) {
                                    indexCount.incrementAndGet()
                                    return@submit
                                }
                                val ktFile = project.read { PsiManager.getInstance(project).findFile(command.virtualFile) } as? KtFile
                                if (ktFile != null) {
                                    indexKtFile(project, ktFile, db)
                                }
                                indexCount.incrementAndGet()
                            } else {
                                indexClassFile(project, command.virtualFile, db)
                                ServerStatus.libraryFileIndexed()
                                indexCount.incrementAndGet()
                            }
                        } catch (e: Exception) {
                            if (!isShuttingDown.get()) {
                                error("Failed to index file ${command.virtualFile.url}: ${e.message}")
                                error(e.stackTraceToString())
                            }
                        } finally {
                            ServerStatus.fileIndexed()
                        }
                    }
                }
                is Command.IndexModifiedFile -> {
                    if (isShuttingDown.get()) break
                    info("Indexing modified file: ${command.ktFile.virtualFile.name}")
                    indexKtFile(project, command.ktFile, db)
                }
                is Command.IndexingFinished -> {
                    indexThreadPool.shutdown()
                    var finished = false
                    while (!isShuttingDown.get()) {
                        try {
                            if (indexThreadPool.awaitTermination(200, TimeUnit.MILLISECONDS)) {
                                finished = true
                                break
                            }
                        } catch (_: InterruptedException) {
                            indexThreadPool.shutdownNow()
                            break
                        }
                    }
                    if (isShuttingDown.get()) {
                        indexThreadPool.shutdownNow()
                        break
                    }

                    info("Background indexing finished!, ${indexCount.get()} files!")
                    if (finished) command.onComplete()
                    ServerStatus.setPhase(ServerStatus.Phase.READY)
                    notifier.onBackgroundIndexFinished()
                }
                is Command.SourceIndexingFinished -> {
                    sourceThreadPool.shutdown()
                    while (!isShuttingDown.get()) {
                        try {
                            if (sourceThreadPool.awaitTermination(200, TimeUnit.MILLISECONDS)) break
                        } catch (_: InterruptedException) {
                            sourceThreadPool.shutdownNow()
                            break
                        }
                    }
                    if (!isShuttingDown.get()) {
                        info("Source file indexing finished!, ${sourceCount.get()} files!")
                    }
                }
                is Command.SourceScanningFinished -> {
                    info("Source file scanning finished!, ${scanCount.get()} files!")
                    notifier.onSourceFileScanningFinished()
                }
            }
        }
    }

    fun submitCommand(command: Command) {
        if (command is Command.Stop) {
            signalStop()
            return
        }
        if (isShuttingDown.get()) return
        when (command) {
            is Command.ScanSourceFile, Command.SourceScanningFinished -> {
                workQueue.putScanQueue(command)
            }
            is Command.IndexModifiedFile -> {
                workQueue.putEditQueue(command)
            }
            else -> {
                workQueue.putIndexQueue(command)
            }
        }
    }
}
