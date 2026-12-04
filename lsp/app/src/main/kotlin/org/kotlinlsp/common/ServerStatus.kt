package org.kotlinlsp.common

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object ServerStatus {
    enum class Phase { LOADING, INDEXING, READY, FAILED }

    data class Status(
        val state: String,
        val indexed: Int,
        val toIndex: Int,
        val analyzing: String?,
        val message: String? = null,
        val restartRecommended: Boolean = false,
        val preparing: String? = null,
        val modulesPrepared: Int = 0,
    )

    @Volatile private var send: ((Status) -> Unit)? = null
    @Volatile private var phase = Phase.LOADING
    private val indexed = AtomicInteger()
    private val toIndex = AtomicInteger()
    private val libraryFilesIndexed = AtomicInteger()
    private val analyzing = ConcurrentHashMap<String, Int>()
    @Volatile private var lastSent: Status? = null
    @Volatile private var failure: String? = null

    private val publisher = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "KotlinLSP-Status").apply { isDaemon = true }
    }

    @Synchronized
    fun connect(sender: (Status) -> Unit) {
        val first = send == null
        send = sender
        lastSent = null
        if (first) publisher.scheduleWithFixedDelay(::publish, 0, 500, TimeUnit.MILLISECONDS)
    }

    fun setPhase(value: Phase) {
        phase = value
        if (value == Phase.READY) publish()
    }

    fun failed(message: String) {
        failure = message
        setPhase(Phase.FAILED)
        publish()
    }

    fun fileQueued() = toIndex.incrementAndGet()

    fun fileIndexed() = indexed.incrementAndGet()

    fun libraryFileIndexed() = libraryFilesIndexed.incrementAndGet()

    private val preparing = ConcurrentHashMap<String, Int>()
    private val modulesPrepared = AtomicInteger()
    @Volatile private var lastPrepared: String? = null
    @Volatile private var lastPreparedAt = 0L

    fun <T> preparingModule(id: String, block: () -> T): T {
        preparing.merge(id, 1, Int::plus)
        try {
            return block()
        } finally {
            preparing.computeIfPresent(id) { _, count -> if (count > 1) count - 1 else null }
            modulesPrepared.incrementAndGet()
            lastPrepared = id
            lastPreparedAt = System.currentTimeMillis()
        }
    }

    fun <T> analyzing(fileName: String, block: () -> T): T {
        analyzing.merge(fileName, 1, Int::plus)
        try {
            return block()
        } finally {
            analyzing.computeIfPresent(fileName) { _, count -> if (count > 1) count - 1 else null }
        }
    }

    @Synchronized
    private fun publish() {
        val sender = send ?: return
        val status = Status(
            state = phase.name.lowercase(),
            indexed = indexed.get(),
            toIndex = toIndex.get(),
            analyzing = analyzing.keys.firstOrNull(),
            message = failure,
            restartRecommended = phase == Phase.READY && libraryFilesIndexed.get() > 0,
            preparing = preparing.keys.firstOrNull() ?: lastPrepared?.takeIf { System.currentTimeMillis() - lastPreparedAt < 1500 },
            modulesPrepared = modulesPrepared.get(),
        )
        if (status == lastSent) return
        lastSent = status
        try {
            sender(status)
        } catch (_: Throwable) {
        }
    }
}
