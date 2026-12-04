package org.kotlinlsp.index

import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.kotlinlsp.common.setupLogger
import org.kotlinlsp.index.db.Database
import org.kotlinlsp.index.db.FileDto
import org.kotlinlsp.index.db.adapters.put
import org.kotlinlsp.index.db.file
import org.mockito.Mockito.mock
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ColumnFamilyOptions
import org.rocksdb.DBOptions
import org.rocksdb.FlushOptions
import org.rocksdb.RocksDB
import java.nio.file.Files

class DatabaseTests {
    @Test
    fun `removeFile should remove stale paths from files and package indexes`() {
        setupLogger(mock(LanguageClient::class.java))
        val tempDir = Files.createTempDirectory("kotlinlsp-db-test")
        val db = Database(tempDir.toAbsolutePath().toString())

        try {
            val filePath = "file:///tmp/sample.kt"
            val packageName = "com.example"
            val fileDto = FileDto(packageFqName = packageName, lastModified = 0, modificationStamp = 0, indexed = true, declarationKeys = listOf("decl1"))

            db.filesDb.put(filePath, fileDto)
            db.updatePackageFiles(filePath, null, packageName)

            db.removeFile(filePath)

            assertNull(db.file(filePath), "Removed file should no longer exist in filesDb")
            assertEquals(emptyList<String>(), db.filesOfPackage(packageName), "Package entry should be removed when no files remain")
        } finally {
            db.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a damaged index is recreated instead of failing the start`() {
        setupLogger(mock(LanguageClient::class.java))
        val tempDir = Files.createTempDirectory("kotlinlsp-db-test")
        try {
            Database(tempDir.toAbsolutePath().toString()).close()
            val indexPath = tempDir.resolve(".kotlin-lsp/index").toString()
            val cfNames = listOf("default", "metadata", "artifacts", "files", "packages", "declarations", "sources", "sourceFiles")
            val cfOptions = ColumnFamilyOptions()
            val dbOptions = DBOptions()
            val descriptors = cfNames.map { ColumnFamilyDescriptor(it.toByteArray(Charsets.UTF_8), cfOptions) }
            val handles = mutableListOf<ColumnFamilyHandle>()
            RocksDB.open(dbOptions, indexPath, descriptors, handles).use { raw ->
                try {
                    raw.put(handles[0], "com.example".toByteArray(), "x".toByteArray())
                    FlushOptions().setWaitForFlush(true).use { raw.flush(it) }
                } finally {
                    handles.forEach { it.close() }
                }
            }
            cfOptions.close()
            dbOptions.close()

            val ssts = java.io.File(indexPath).listFiles { f -> f.name.endsWith(".sst") }!!
            check(ssts.isNotEmpty())
            ssts.forEach { it.delete() }

            val db = Database(tempDir.toAbsolutePath().toString())
            try {
                db.updatePackageFiles("file:///tmp/a.kt", null, "com.example")
                assertEquals(listOf("file:///tmp/a.kt"), db.filesOfPackage("com.example"))
            } finally {
                db.close()
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
