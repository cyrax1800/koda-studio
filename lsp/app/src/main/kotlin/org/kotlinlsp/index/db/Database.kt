package org.kotlinlsp.index.db

import org.kotlinlsp.common.getCachePath
import org.kotlinlsp.common.info
import org.kotlinlsp.common.warn
import org.kotlinlsp.index.db.adapters.DatabaseAdapter
import org.kotlinlsp.index.db.adapters.RocksDBStore
import org.kotlinlsp.index.db.adapters.get
import org.kotlinlsp.index.db.adapters.put
import org.rocksdb.RocksDBException
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.absolutePathString

const val CURRENT_SCHEMA_VERSION = 12
const val VERSION_KEY = "__version"
private const val KEY_SEP = '\u0000'
private val EMPTY_BYTES = ByteArray(0)

class Database(rootFolder: String) {
    private val cachePath = getCachePath(rootFolder)
    private val dbPath = cachePath.resolve("index")
    private val removeLock = ReentrantLock()
    private val store: RocksDBStore
    val metadataDb: DatabaseAdapter
    val artifactsDb: DatabaseAdapter
    val filesDb: DatabaseAdapter
    val packagesDb: DatabaseAdapter
    val declarationsDb: DatabaseAdapter
    val sourcesDb: DatabaseAdapter
    val sourceFilesDb: DatabaseAdapter

    init {
        try {
            store = try {
                openStore()
            } catch (e: RocksDBException) {
                if (!isCorruption(e)) throw e
                warn("Index DB is damaged, recreating: ${e.message}")
                deleteAll()
                openStore()
            }
            metadataDb = store.adapter("metadata")
            artifactsDb = store.adapter("artifacts")
            filesDb = store.adapter("files")
            packagesDb = store.adapter("packages")
            declarationsDb = store.adapter("declarations")
            sourcesDb = store.adapter("sources")
            sourceFilesDb = store.adapter("sourceFiles")
        } catch (e: RocksDBException) {
            warn("Failed to initialize database: ${e.message}")
            warn("This might be due to another Kotlin LSP instance running. Please ensure only one instance is active.")
            throw e
        } catch (e: Exception) {
            warn("Unexpected error during database initialization: ${e.message}")
            throw e
        }
    }

    fun close() {
        store.close()
    }

    private val packageFiles: ConcurrentHashMap<String, MutableSet<String>> by lazy {
        ConcurrentHashMap<String, MutableSet<String>>().also { map ->
            packagesDb.prefixSearchRaw("").forEach { (key, _) ->
                val sep = key.indexOf(KEY_SEP)
                if (sep >= 0) {
                    val pkg = key.substring(0, sep)
                    val fileUrl = key.substring(sep + 1)
                    map.computeIfAbsent(pkg) { ConcurrentHashMap.newKeySet() }.add(fileUrl)
                }
            }
        }
    }

    @Volatile
    private var knownPackages: Set<String>? = null

    fun filesOfPackage(packageFqName: String): List<String> =
        packageFiles[packageFqName]?.toList().orEmpty()

    fun packageExists(packageFqName: String): Boolean = packageFqName in packages()

    fun subpackageNames(packageFqName: String): Set<String> {
        val prefix = if (packageFqName.isEmpty()) "" else "$packageFqName."
        return packages().asSequence()
            .filter { it.startsWith(prefix) && it.length > prefix.length }
            .map { it.substring(prefix.length).substringBefore('.') }
            .toSet()
    }

    private fun packages(): Set<String> = knownPackages ?: HashSet<String>().also { all ->
        for (name in packageFiles.keys) {
            var current = name
            while (all.add(current) && current.isNotEmpty()) current = current.substringBeforeLast('.', "")
        }
        knownPackages = all
    }

    fun addSourceFile(packageFqName: String, fileUrl: String): Boolean {
        val key = "$packageFqName$KEY_SEP$fileUrl"
        if (sourcesDb.getRawData(key) != null) return false
        sourcesDb.putRawData(key, EMPTY_BYTES)
        return true
    }

    fun sourcesOfPackage(packageFqName: String): List<String> {
        val prefix = "$packageFqName$KEY_SEP"
        return sourcesDb.prefixSearchRaw(prefix)
            .map { (key, _) -> key.substring(prefix.length) }
            .toList()
    }

    fun updatePackageFiles(filePath: String, previousPackageFqName: String?, packageFqName: String) {
        if (!filePath.startsWith("file://")) return
        if (previousPackageFqName == packageFqName) {
            val currentSet = packageFiles[packageFqName]
            if (currentSet != null && filePath in currentSet) return
        }
        if (previousPackageFqName != null && previousPackageFqName != packageFqName) {
            removeFileFromPackage(previousPackageFqName, filePath)
        }
        val set = packageFiles.computeIfAbsent(packageFqName) { ConcurrentHashMap.newKeySet() }
        if (set.add(filePath)) {
            packagesDb.putRawData("$packageFqName$KEY_SEP$filePath", EMPTY_BYTES)
            knownPackages = null
        }
    }

    private fun removeFileFromPackage(packageFqName: String, filePath: String) {
        packagesDb.remove("$packageFqName$KEY_SEP$filePath")
        packageFiles.computeIfPresent(packageFqName) { _, set ->
            set.remove(filePath)
            if (set.isEmpty()) null else set
        }
        knownPackages = null
    }

    fun removeFile(filePath: String) {
        removeLock.withLock {
            val fileDto = filesDb.get<FileDto>(filePath) ?: return
            if (filePath.startsWith("file://")) {
                removeFileFromPackage(fileDto.packageFqName, filePath)
            }
            if (fileDto.declarationKeys.isNotEmpty()) {
                declarationsDb.remove(fileDto.declarationKeys)
            }
            filesDb.remove(filePath)
        }
    }

    fun getTrackedFilePaths(): Sequence<String> = filesDb.prefixSearchRaw("").map { (key, _) -> key }

    private fun openStore(): RocksDBStore {
        val columnFamilies = listOf("metadata", "artifacts", "files", "packages", "declarations", "sources", "sourceFiles")
        var opened = RocksDBStore(dbPath, columnFamilies)
        try {
            val schemaVersion = opened.adapter("metadata").get<Int>(VERSION_KEY)
            if (schemaVersion != CURRENT_SCHEMA_VERSION) {
                info("Index DB schema version mismatch, recreating!")
                opened.close()
                deleteAll()
                opened = RocksDBStore(dbPath, columnFamilies)
                opened.adapter("metadata").put(VERSION_KEY, CURRENT_SCHEMA_VERSION)
            }
            return opened
        } catch (t: Throwable) {
            runCatching { opened.close() }
            throw t
        }
    }

    private fun isCorruption(e: RocksDBException): Boolean =
        e.status?.code == org.rocksdb.Status.Code.Corruption || e.message?.contains("Corruption") == true

    private fun deleteAll() {
        for (name in listOf("index", "project", "artifacts", "files", "packages", "declarations", "sources", "sourceFiles")) {
            File(cachePath.resolve(name).absolutePathString()).deleteRecursively()
        }
    }
}
