package org.kotlinlsp

import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.launch.LSPLauncher
import org.kotlinlsp.common.ServerStatus
import org.kotlinlsp.common.getLspVersion
import org.kotlinlsp.common.profileJvmStartup
import org.kotlinlsp.lsp.KotlinLanguageServer
import org.kotlinlsp.lsp.KotlinLanguageServerNotifier
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.logging.Filter
import java.util.logging.Logger
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    profileJvmStartup()
    if ("-v" in args || "--version" in args) {
        println(getLspVersion())
        return
    }

    val portFlagIndex = args.indexOf("--port")
    val tcpEnabled = "--tcp" in args || portFlagIndex != -1

    if (tcpEnabled) {
        val port = if (portFlagIndex != -1 && portFlagIndex + 1 < args.size) {
            args[portFlagIndex + 1].toIntOrNull() ?: 2090
        } else 2090

        startTcpServer(port)
    } else {
        startStdioServer()
    }
}

private val rpcLogger = Logger.getLogger(RemoteEndpoint::class.java.name).apply {
    filter = Filter { record -> record.message?.startsWith("Unmatched cancel notification") != true }
}

private fun startStdioServer() {
    val notifier = object : KotlinLanguageServerNotifier {
        override fun onExit() {
            exitProcess(0)
        }
    }
    val executor = Executors.newSingleThreadExecutor {
        Thread(it, "KotlinLSP-LSP")
    }
    val server = KotlinLanguageServer(notifier)
    val launcher = LSPLauncher.createServerLauncher(server, System.`in`, System.out, executor, ::guardMessages)

    server.connect(launcher.remoteProxy)
    ServerStatus.connect { status ->
        launcher.remoteEndpoint.notify("koda/status", status)
        server.onStatusChanged(status)
    }
    try {
        launcher.startListening().get()
    } finally {
        try {
            server.exit()
        } catch (_: Throwable) {
        }
        executor.shutdownNow()
    }
    exitProcess(0)
}

private fun startTcpServer(port: Int) {
    println("Kotlin LSP listening on 0.0.0.0:$port (TCP)...")
    ServerSocket(port).use { serverSocket ->
        while (true) {
            val clientSocket: Socket = serverSocket.accept()
            val notifier = object : KotlinLanguageServerNotifier {
                override fun onExit() {
                    try {
                        clientSocket.close()
                    } catch (_: Exception) {
                    }
                }
            }

            val executor = Executors.newSingleThreadExecutor {
                Thread(it, "KotlinLSP-LSP")
            }
            val server = KotlinLanguageServer(notifier)
            try {
                val launcher = LSPLauncher.createServerLauncher(
                    server,
                    clientSocket.getInputStream(),
                    clientSocket.getOutputStream(),
                    executor,
                    ::guardMessages
                )

                server.connect(launcher.remoteProxy)
                ServerStatus.connect { status ->
                    launcher.remoteEndpoint.notify("koda/status", status)
                    server.onStatusChanged(status)
                }

                launcher.startListening().get()
            } catch (t: Throwable) {
                System.err.println("TCP session error: ${t.message}")
            } finally {
                try {
                    server.exit()
                } catch (_: Throwable) {
                }
                executor.shutdownNow()
                try {
                    clientSocket.close()
                } catch (_: Exception) {
                }
            }
        }
    }
}

private fun guardMessages(consumer: MessageConsumer) = MessageConsumer { message ->
    try {
        consumer.consume(message)
    } catch (t: Throwable) {
        System.err.println("Error while handling ${(message as? NotificationMessage)?.method ?: message.javaClass.simpleName}:")
        t.printStackTrace()
    }
}
