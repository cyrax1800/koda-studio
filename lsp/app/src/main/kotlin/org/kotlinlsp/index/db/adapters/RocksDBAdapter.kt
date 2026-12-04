package org.kotlinlsp.index.db.adapters

import org.kotlinlsp.common.warn
import org.rocksdb.BlockBasedTableConfig
import org.rocksdb.BloomFilter
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ColumnFamilyOptions
import org.rocksdb.DBOptions
import org.rocksdb.InfoLogLevel
import org.rocksdb.LRUCache
import org.rocksdb.ReadOptions
import org.rocksdb.RocksDB
import org.rocksdb.RocksDBException
import org.rocksdb.RocksIterator
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.io.File
import java.lang.ref.Cleaner
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.absolutePathString

class RocksDBStore(
    private val path: Path,
    columnFamilyNames: List<String>
) : AutoCloseable {
    companion object {
        init {
            RocksDB.loadLibrary()
        }

        private const val BLOCK_CACHE_BYTES = 64L * 1024L * 1024L
        private const val BLOOM_BITS_PER_KEY = 10.0
        internal const val PREFIX_LENGTH = 3
        private const val MAX_OPEN_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 500L
        internal val cleaner: Cleaner = Cleaner.create()
    }

    private val blockCache = LRUCache(BLOCK_CACHE_BYTES)
    private val bloomFilter = BloomFilter(BLOOM_BITS_PER_KEY, false)
    private val tableConfig = BlockBasedTableConfig()
        .setBlockCache(blockCache)
        .setFilterPolicy(bloomFilter)
        .setCacheIndexAndFilterBlocks(true)
        .setPinL0FilterAndIndexBlocksInCache(true)
    private val cfOptions = ColumnFamilyOptions()
        .setTableFormatConfig(tableConfig)
        .useFixedLengthPrefixExtractor(PREFIX_LENGTH)
    private val dbOptions = DBOptions()
        .setCreateIfMissing(true)
        .setCreateMissingColumnFamilies(true)
        .setKeepLogFileNum(1)
        .setInfoLogLevel(InfoLogLevel.FATAL_LEVEL)
    private val writeOptions = WriteOptions().setDisableWAL(true)
    private val closed = AtomicBoolean(false)
    private val closeLock = ReentrantReadWriteLock()
    private val activeIterators = ConcurrentHashMap.newKeySet<IteratorResources>()

    private val db: RocksDB
    private val handlesByName: Map<String, ColumnFamilyHandle>

    init {
        val allNames = (listOf(String(RocksDB.DEFAULT_COLUMN_FAMILY, Charsets.UTF_8)) + columnFamilyNames).distinct()
        val descriptors = allNames.map { name ->
            ColumnFamilyDescriptor(name.toByteArray(Charsets.UTF_8), cfOptions)
        }
        val handles = ArrayList<ColumnFamilyHandle>(descriptors.size)
        try {
            db = openWithRetry(descriptors, handles)
            handlesByName = allNames.zip(handles).toMap()
        } catch (t: Throwable) {
            handles.forEach { runCatching { it.close() } }
            releaseOptions()
            throw t
        }
    }

    private fun openWithRetry(
        descriptors: List<ColumnFamilyDescriptor>,
        handles: MutableList<ColumnFamilyHandle>
    ): RocksDB {
        var attempts = 0
        while (true) {
            handles.clear()
            try {
                return RocksDB.open(dbOptions, path.absolutePathString(), descriptors, handles)
            } catch (e: RocksDBException) {
                attempts++
                val isLock = e.message?.contains("Resource temporarily unavailable") == true ||
                    e.message?.contains("LOCK") == true
                if (!isLock || attempts >= MAX_OPEN_ATTEMPTS) {
                    throw e
                }
                warn("RocksDB lock conflict (attempt $attempts/$MAX_OPEN_ATTEMPTS): ${e.message}")
                Thread.sleep(RETRY_DELAY_MS * attempts)
            }
        }
    }

    fun adapter(columnFamily: String): DatabaseAdapter {
        val handle = requireNotNull(handlesByName[columnFamily]) { "Unknown column family: $columnFamily" }
        return ColumnFamilyAdapter(db, handle, writeOptions, closed, closeLock, activeIterators, path)
    }

    override fun close() {
        closeLock.write {
            if (!closed.compareAndSet(false, true)) return
            activeIterators.toList().forEach { it.releaseUnderLock() }
            activeIterators.clear()
            handlesByName.values.forEach { runCatching { it.close() } }
            runCatching { db.close() }
            releaseOptions()
        }
    }

    private fun releaseOptions() {
        runCatching { writeOptions.close() }
        runCatching { cfOptions.close() }
        runCatching { dbOptions.close() }
        runCatching { bloomFilter.close() }
        runCatching { blockCache.close() }
    }
}

private class ColumnFamilyAdapter(
    private val db: RocksDB,
    private val handle: ColumnFamilyHandle,
    private val writeOptions: WriteOptions,
    private val storeClosed: AtomicBoolean,
    private val closeLock: ReentrantReadWriteLock,
    private val activeIterators: MutableSet<IteratorResources>,
    private val storePath: Path
) : DatabaseAdapter {

    override fun putRawData(key: String, value: ByteArray) {
        closeLock.read {
            if (storeClosed.get()) return
            db.put(handle, writeOptions, key.toByteArray(Charsets.UTF_8), value)
        }
    }

    override fun putRawData(values: Iterable<Pair<String, ByteArray>>) {
        closeLock.read {
            if (storeClosed.get()) return
            WriteBatch().use { batch ->
                for ((key, value) in values) {
                    batch.put(handle, key.toByteArray(Charsets.UTF_8), value)
                }
                if (batch.count() > 0) {
                    db.write(writeOptions, batch)
                }
            }
        }
    }

    override fun getRawData(key: String): ByteArray? = closeLock.read {
        if (storeClosed.get()) return null
        db.get(handle, key.toByteArray(Charsets.UTF_8))
    }

    override fun prefixSearchRaw(prefix: String): Sequence<Pair<String, ByteArray>> = Sequence {
        if (storeClosed.get()) {
            emptyList<Pair<String, ByteArray>>().iterator()
        } else {
            PersistentPrefixIterator(db, handle, prefix.toByteArray(Charsets.UTF_8), storeClosed, closeLock, activeIterators)
        }
    }

    override fun prefixSearchRaw(prefix: String, limit: Int): List<Pair<String, ByteArray>> {
        if (limit <= 0) return emptyList()
        return closeLock.read {
            if (storeClosed.get()) return emptyList()
            val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
            val result = ArrayList<Pair<String, ByteArray>>(limit.coerceAtMost(256))
            createPrefixReadOptions(prefixBytes).use { readOptions ->
                db.newIterator(handle, readOptions).use { iter ->
                    if (prefixBytes.isEmpty()) iter.seekToFirst() else iter.seek(prefixBytes)
                    while (iter.isValid && result.size < limit) {
                        val key = iter.key()
                        if (!key.startsWith(prefixBytes)) break
                        result += String(key, Charsets.UTF_8) to iter.value()
                        iter.next()
                    }
                }
            }
            result
        }
    }

    override fun remove(key: String) {
        closeLock.read {
            if (storeClosed.get()) return
            db.delete(handle, writeOptions, key.toByteArray(Charsets.UTF_8))
        }
    }

    override fun remove(keys: Iterable<String>) {
        closeLock.read {
            if (storeClosed.get()) return
            WriteBatch().use { batch ->
                for (key in keys) {
                    batch.delete(handle, key.toByteArray(Charsets.UTF_8))
                }
                if (batch.count() > 0) {
                    db.write(writeOptions, batch)
                }
            }
        }
    }

    override fun close() {}

    override fun deleteDb() {
        File(storePath.absolutePathString()).deleteRecursively()
    }
}

private fun createPrefixReadOptions(prefixBytes: ByteArray): ReadOptions {
    val opts = ReadOptions()
    if (prefixBytes.size >= RocksDBStore.PREFIX_LENGTH) {
        opts.setPrefixSameAsStart(true)
    } else {
        opts.setTotalOrderSeek(true)
    }
    return opts
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
    if (size < prefix.size) return false
    for (i in prefix.indices) {
        if (this[i] != prefix[i]) return false
    }
    return true
}

internal class IteratorResources(
    private val readOptions: ReadOptions,
    private val iterator: RocksIterator,
    private val closeLock: ReentrantReadWriteLock,
    private val activeIterators: MutableSet<IteratorResources>
) : Runnable {
    private val released = AtomicBoolean(false)

    override fun run() {
        closeLock.read {
            releaseUnderLock()
        }
    }

    fun releaseUnderLock() {
        if (released.compareAndSet(false, true)) {
            activeIterators.remove(this)
            runCatching { iterator.close() }
            runCatching { readOptions.close() }
        }
    }

    fun isReleased(): Boolean = released.get()
}

private class PersistentPrefixIterator(
    db: RocksDB,
    handle: ColumnFamilyHandle,
    private val prefixBytes: ByteArray,
    private val storeClosed: AtomicBoolean,
    private val closeLock: ReentrantReadWriteLock,
    activeIterators: MutableSet<IteratorResources>
) : Iterator<Pair<String, ByteArray>> {
    private var iterator: RocksIterator? = null
    private var resources: IteratorResources? = null
    private var cleanable: Cleaner.Cleanable? = null
    private var nextEntry: Pair<String, ByteArray>? = null
    private var done = false

    init {
        closeLock.read {
            if (storeClosed.get()) {
                done = true
            } else {
                val readOptions = createPrefixReadOptions(prefixBytes)
                val iter = db.newIterator(handle, readOptions)
                val res = IteratorResources(readOptions, iter, closeLock, activeIterators)
                activeIterators.add(res)
                iterator = iter
                resources = res
                cleanable = RocksDBStore.cleaner.register(this, res)
                if (prefixBytes.isEmpty()) iter.seekToFirst() else iter.seek(prefixBytes)
                advanceLocked()
            }
        }
    }

    private fun advanceLocked() {
        if (done) return
        val iter = iterator
        val res = resources
        if (storeClosed.get() || iter == null || res == null || res.isReleased() || !iter.isValid) {
            finishLocked()
            return
        }
        val key = iter.key()
        if (!key.startsWith(prefixBytes)) {
            finishLocked()
            return
        }
        nextEntry = String(key, Charsets.UTF_8) to iter.value()
        iter.next()
    }

    private fun finishLocked() {
        done = true
        nextEntry = null
        resources?.releaseUnderLock()
        cleanable?.clean()
    }

    override fun hasNext(): Boolean = nextEntry != null

    override fun next(): Pair<String, ByteArray> {
        val current = nextEntry ?: throw NoSuchElementException()
        nextEntry = null
        closeLock.read {
            advanceLocked()
        }
        return current
    }
}
