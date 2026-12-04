package org.kotlinlsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kotlinlsp.lsp.KotlinLanguageServer
import org.kotlinlsp.lsp.KotlinLanguageServerNotifier
import org.mockito.Mockito.mock
import java.io.File
import java.nio.file.Files

class DotCompletionTest {
    private val stdlibJar: File? = File(System.getProperty("user.home"), ".gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib")
        .walkTopDown().firstOrNull { it.name.matches(Regex("kotlin-stdlib-2\\.[0-9.]+\\.jar")) }

    private fun runCompletionCase(useSiteCode: String, line: Int, col: Int, extraLib: String = ""): List<String> {
        val stdlib = stdlibJar ?: return emptyList()
        val root = Files.createTempDirectory("dotcomp").toFile()
        fun source(path: String, text: String) = File(root, path).apply {
            parentFile.mkdirs()
            writeText(text)
        }
        source(
            "lib/tokens/TDSCTypography.kt",
            """
            package tokens

            object TDSCTypography {
                class Size private constructor(val px: Int) {
                    companion object {
                        val Heading1 = Size(32)
                        val Heading2 = Size(22)
                        val Body1 = Size(16)
                    }
                }
                sealed class Tone {
                    data object Primary : Tone()
                    data object Secondary : Tone()
                }
            }
            fun TDSCText(text: String, size: TDSCTypography.Size = TDSCTypography.Size.Body1, color: Int = 0) {}
            $extraLib
            """.trimIndent(),
        )
        val mainFile = source("app/demo/Main.kt", useSiteCode)
        fun module(id: String, vararg deps: String) =
            """{"id": "$id", "dependencies": [${(deps.toList() + listOf("stdlib", "jdk")).joinToString { "\"$it\"" }}], "javaVersion": "21", "contentRoots": ["${File(root, id)}"], "isSource": true, "kotlinVersion": "2.5"}"""
        val modules = File(root, "modules.json").apply {
            writeText(
                """
                [
                  ${module("app", "lib")},
                  ${module("lib")},
                  {"id": "stdlib", "dependencies": ["jdk"], "javaVersion": "21", "contentRoots": ["${stdlib.absolutePath}"], "isSource": false, "isJdk": false},
                  {"id": "jdk", "dependencies": [], "javaVersion": "25", "isJdk": true, "isSource": false, "contentRoots": ["${System.getProperty("java.home")}"]}
                ]
                """.trimIndent(),
            )
        }
        val server = KotlinLanguageServer(mock(KotlinLanguageServerNotifier::class.java))
        server.connect(mock(LanguageClient::class.java))
        server.initialize(InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder("file://${root.absolutePath}", "root"))
            initializationOptions = com.google.gson.JsonObject().apply {
                addProperty("modulesFile", modules.absolutePath)
                addProperty("indexDir", File(root, "index").absolutePath)
            }
        }).join()
        server.initialized(InitializedParams())
        try {
            val uri = "file://${mainFile.absolutePath}"
            server.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "kotlin", 1, useSiteCode)))
            val result = server.completion(CompletionParams(TextDocumentIdentifier(uri), Position(line, col))).join()
            val items = if (result.isLeft) result.left else result.right.items
            return items.map { it.label }
        } finally {
            server.shutdown().join()
            root.deleteRecursively()
        }
    }

    @Test
    fun `completes nested companion properties after dot in named argument`() {
        val code1 = """
            package demo
            import tokens.TDSCText
            import tokens.TDSCTypography
            fun screen() {
                TDSCText(
                    text = "Hi",
                    size = TDSCTypography.Size.
                )
            }
        """.trimIndent()
        val labels1 = runCompletionCase(code1, 6, "        size = TDSCTypography.Size.".length)

        val code2 = """
            package demo
            import tokens.TDSCText
            import tokens.TDSCTypography
            fun screen() {
                TDSCText(
                    text = "Hi",
                    size = TDSCTypography.Size.,
                    color = 1
                )
            }
        """.trimIndent()
        val labels2 = runCompletionCase(code2, 6, "        size = TDSCTypography.Size.".length)

        val code3 = """
            package demo
            import tokens.TDSCText
            import tokens.TDSCTypography
            fun screen() {
                TDSCText(
                    text = "Hi",
                    size = TDSCTypography.Size.
                    color = 1
                )
            }
        """.trimIndent()
        val labels3 = runCompletionCase(code3, 6, "        size = TDSCTypography.Size.".length)

        val code4 = """
            package demo
            import tokens.TDSCText
            import tokens.TDSCTypography
            fun screen() {
                val t = TDSCTypography.Tone.
            }
        """.trimIndent()
        val labels4 = runCompletionCase(code4, 4, "    val t = TDSCTypography.Tone.".length)

        val code5 = """
            package demo
            import tokens.TDSCText
            fun screen() {
                TDSCText(
                    text = "Hi",
                    size = TDSCTypography.Size.
                )
            }
        """.trimIndent()
        val labels5 = runCompletionCase(code5, 5, "        size = TDSCTypography.Size.".length)

        assertTrue("Heading1" in labels1, "CASE1 missing Heading1: $labels1")
        assertTrue("Heading1" in labels2, "CASE2 missing Heading1: $labels2")
        assertTrue("Heading1" in labels3, "CASE3 missing Heading1: $labels3")
        assertTrue("Primary" in labels4, "CASE4 missing Primary: $labels4")
        assertTrue("Heading1" in labels5, "CASE5 missing Heading1: $labels5")
    }
}
