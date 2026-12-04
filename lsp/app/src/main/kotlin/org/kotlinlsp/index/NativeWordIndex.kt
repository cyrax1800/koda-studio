package org.kotlinlsp.index

import org.kotlinlsp.common.info
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object NativeWordIndex {
    @Volatile
    private var loaded = false

    init {
        loaded = tryLoad()
    }

    val isAvailable: Boolean
        get() = loaded

    @JvmStatic
    private external fun scanFilesPacked(paths: Array<String>): ByteArray?

    fun scanFiles(paths: Array<String>): Array<Array<String>?>? {
        if (!loaded || paths.isEmpty()) return null
        val packed = try {
            scanFilesPacked(paths)
        } catch (_: Throwable) {
            return null
        } ?: return null
        return unpack(packed, paths.size)
    }

    private fun unpack(packed: ByteArray, expectedFiles: Int): Array<Array<String>?>? {
        if (packed.size < 8) return null
        val buf = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
        val dictSize = buf.int
        if (dictSize < 0) return null
        val dict = Array(dictSize) {
            val len = buf.short.toInt() and 0xFFFF
            val pos = buf.position()
            buf.position(pos + len)
            String(packed, pos, len, Charsets.UTF_8)
        }
        val fileCount = buf.int
        if (fileCount != expectedFiles) return null
        return Array(fileCount) {
            val count = buf.int
            if (count < 0) {
                null
            } else {
                Array(count) { dict[buf.int] }
            }
        }
    }

    private fun tryLoad(): Boolean {
        val os = System.getProperty("os.name").lowercase()
        val libFileName = when {
            "mac" in os || "darwin" in os -> "libkoda_wordindex.dylib"
            "linux" in os -> "libkoda_wordindex.so"
            else -> return false
        }

        val candidates = ArrayList<File>()
        System.getProperty("koda.native.dir")?.takeIf { it.isNotBlank() }?.let { dir ->
            candidates += File(dir, libFileName)
        }
        runCatching {
            val codeSource = NativeWordIndex::class.java.protectionDomain?.codeSource?.location?.toURI()
            if (codeSource != null) {
                val loc = File(codeSource)
                val baseDir = if (loc.isFile) loc.parentFile else loc
                candidates += File(baseDir, "../native/$libFileName").canonicalFile
                candidates += File(baseDir, "../../native/$libFileName").canonicalFile
                candidates += File(baseDir, "../../../native/$libFileName").canonicalFile
            }
        }
        candidates += File("build/native/$libFileName")
        candidates += File("app/build/native/$libFileName")
        candidates += File("lsp/app/build/native/$libFileName")

        for (candidate in candidates) {
            if (candidate.isFile) {
                try {
                    System.load(candidate.absolutePath)
                    info("Loaded native WordIndex accelerator: ${candidate.absolutePath}")
                    return true
                } catch (_: UnsatisfiedLinkError) {
                }
            }
        }

        return try {
            System.loadLibrary("koda_wordindex")
            info("Loaded native WordIndex accelerator from java.library.path")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }
}
