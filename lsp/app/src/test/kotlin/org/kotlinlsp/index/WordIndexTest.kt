package org.kotlinlsp.index

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class WordIndexTest {
    private fun lspKotlinFiles(): List<File> {
        val root = File("src").takeIf { it.isDirectory } ?: File("app/src")
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.absolutePath }
            .toList()
    }

    @Test
    fun `native scanner matches pure Kotlin identifier sets across all lsp sources`() {
        val files = lspKotlinFiles()
        assertTrue(files.size > 50, "Expected at least 50 Kotlin files, found ${files.size}")
        assertTrue(NativeWordIndex.isAvailable, "NativeWordIndex should be loaded")

        val paths = files.map { it.absolutePath }.toTypedArray()
        val nativeResult = NativeWordIndex.scanFiles(paths)
        assertTrue(nativeResult != null && nativeResult.size == files.size)

        for (i in files.indices) {
            val expected = WordIndex.identifiers(files[i].readText()).toSet()
            val actual = nativeResult!![i]?.toSet()
            assertEquals(expected, actual, "Identifier mismatch in ${files[i].name}")
        }
    }

    @Test
    fun `unchanged warmUp does not rewrite cache file`() {
        val tempDir = Files.createTempDirectory("wordindex-test")
        try {
            val srcDir = tempDir.resolve("src").toFile().apply { mkdirs() }
            File(srcDir, "Sample.kt").writeText("package demo\nclass AlphaBeta { fun gamma() = 42 }\n")
            val saveFile = tempDir.resolve("word-index.bin")

            val first = WordIndex(roots = { listOf(srcDir.toPath()) }, saveFile = saveFile)
            first.warmUp()
            assertTrue(saveFile.toFile().isFile)
            assertEquals(1, first.filesMentioning("AlphaBeta").size)
            val mtimeAfterFirst = Files.getLastModifiedTime(saveFile)

            Thread.sleep(50)
            val second = WordIndex(roots = { listOf(srcDir.toPath()) }, saveFile = saveFile)
            second.warmUp()
            assertEquals(1, second.filesMentioning("AlphaBeta").size)
            assertEquals(mtimeAfterFirst, Files.getLastModifiedTime(saveFile), "Cache file should not be rewritten when unchanged")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `benchmark native C++20 WordIndex vs pure Kotlin`() {
        val files = lspKotlinFiles()
        assertTrue(NativeWordIndex.isAvailable, "NativeWordIndex must be loaded for benchmark")
        val paths = files.map { it.absolutePath }.toTypedArray()
        val totalBytes = files.sumOf { it.length() }

        repeat(5) {
            NativeWordIndex.scanFiles(paths)
            val pool = HashMap<String, String>(8192)
            for (f in files) WordIndex.identifiers(f.readText(), pool)
        }

        val runs = 25
        val nativeTimesMs = DoubleArray(runs)
        val kotlinTimesMs = DoubleArray(runs)
        var nativeWords = 0
        var kotlinWords = 0

        for (r in 0 until runs) {
            val t0 = System.nanoTime()
            val res = NativeWordIndex.scanFiles(paths)!!
            nativeTimesMs[r] = (System.nanoTime() - t0) / 1_000_000.0
            nativeWords = res.sumOf { it?.size ?: 0 }

            val t1 = System.nanoTime()
            val pool = HashMap<String, String>(8192)
            var count = 0
            for (f in files) count += WordIndex.identifiers(f.readText(), pool).size
            kotlinTimesMs[r] = (System.nanoTime() - t1) / 1_000_000.0
            kotlinWords = count
        }

        assertEquals(kotlinWords, nativeWords)
        nativeTimesMs.sort()
        kotlinTimesMs.sort()
        val nativeMed = nativeTimesMs[runs / 2]
        val kotlinMed = kotlinTimesMs[runs / 2]
        val speedup = kotlinMed / nativeMed
        println(
            "WORDINDEX_BENCH files=${files.size} bytes=$totalBytes words=$nativeWords runs=$runs " +
                "native_median_ms=${"%.2f".format(nativeMed)} (min=${"%.2f".format(nativeTimesMs.first())}, max=${"%.2f".format(nativeTimesMs.last())}) " +
                "kotlin_median_ms=${"%.2f".format(kotlinMed)} (min=${"%.2f".format(kotlinTimesMs.first())}, max=${"%.2f".format(kotlinTimesMs.last())}) " +
                "speedup=${"%.2fx".format(speedup)}"
        )
    }
}
