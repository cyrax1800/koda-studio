package org.kotlinlsp.common

import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.services.LanguageClient
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

private enum class LogLevel {
    Trace,
    Debug,
    Info,
    Warning,
    Error,
    Off
}

private fun LogLevel.asMessageType(): MessageType = when (this) {
    LogLevel.Trace -> MessageType.Log
    LogLevel.Debug -> MessageType.Log
    LogLevel.Info -> MessageType.Info
    LogLevel.Warning -> MessageType.Warning
    LogLevel.Error -> MessageType.Error
    LogLevel.Off -> throw IllegalArgumentException("LogLevel Off cannot be converted to MessageType")
}

private val logLevel = LogLevel.Debug
const val profileEnabled = false

@Volatile
private var logger: LSPLogger? = null
private val julInstalled = AtomicBoolean(false)
private val profileInfo = ConcurrentHashMap<String, Pair<Int, Duration>>()

private class LSPLogger(val client: LanguageClient) {
    fun log(level: LogLevel, message: String) {
        if (level < logLevel) return
        try {
            client.logMessage(MessageParams(level.asMessageType(), message))
        } catch (_: Throwable) {
        }
    }
}

fun setupLogger(client: LanguageClient) {
    logger = LSPLogger(client)
    if (julInstalled.compareAndSet(false, true)) {
        Logger.getLogger("").addHandler(JULRedirector())
    }
}

inline fun <T> profile(tag: String, fn: () -> T): T {
    if (!profileEnabled) return fn()
    val start = System.nanoTime()
    try {
        return fn()
    } finally {
        recordProfile(tag, System.nanoTime() - start)
    }
}

fun recordProfile(tag: String, nanos: Long) {
    profileInfo.merge(tag, Pair(1, nanos.nanoseconds)) { a, b -> Pair(a.first + b.first, a.second + b.second) }
}

fun profileJvmStartup() {
    if (!profileEnabled) return
    val runtimeMXBean = ManagementFactory.getRuntimeMXBean()
    val deltaMillis = System.currentTimeMillis() - runtimeMXBean.startTime
    profileInfo["JVM Startup"] = Pair(1, deltaMillis.milliseconds)
}

fun logProfileInfo() {
    if (!profileEnabled) return

    val sb = StringBuilder()
    sb.appendLine("------------")
    sb.appendLine("PROFILE INFO")
    var totalDuration = Duration.ZERO
    profileInfo.entries.sortedByDescending { it.value.second }.forEach {
        val header = "${it.key} (x${it.value.first}):".padEnd(65)
        val formattedDuration = formatDuration(it.value.second)
        totalDuration += it.value.second
        sb.appendLine("$header $formattedDuration")
    }
    sb.appendLine("------------")
    sb.appendLine("TOTAL: ${formatDuration(totalDuration)}")
    sb.appendLine("------------")
    profileInfo.clear()

    debug(sb.toString())
}

private fun formatDuration(duration: Duration): String =
    "%.3f ms".format(duration.inWholeMicroseconds.toDouble() / 1000)

private fun emit(level: LogLevel, message: String) {
    val active = logger
    if (active != null) {
        active.log(level, message)
    } else if (level >= LogLevel.Warning) {
        System.err.println("[${level.name.uppercase()}] $message")
    }
}

fun debug(message: String) = emit(LogLevel.Debug, message)
fun info(message: String) = emit(LogLevel.Info, message)
fun error(message: String) = emit(LogLevel.Error, message)
fun trace(message: String) = emit(LogLevel.Trace, message)
fun warn(message: String) = emit(LogLevel.Warning, message)

private class JULRedirector : Handler() {
    override fun publish(record: LogRecord?) {
        if (record == null) return
        val message = record.message ?: record.thrown?.message
        when (record.level) {
            Level.SEVERE -> {
                if (!message.isNullOrEmpty()) error(message)
                val stackTrace = record.thrown?.let { thrown ->
                    StringWriter().also { PrintWriter(it).use { pw -> thrown.printStackTrace(pw) } }.toString()
                }
                if (!stackTrace.isNullOrEmpty()) error(stackTrace)
            }
            Level.WARNING -> if (!message.isNullOrEmpty()) warn(message)
            Level.INFO -> if (!message.isNullOrEmpty()) info(message)
            Level.CONFIG -> if (!message.isNullOrEmpty()) debug(message)
            else -> if (!message.isNullOrEmpty()) trace(message)
        }
    }

    override fun flush() {}
    override fun close() {}
}
