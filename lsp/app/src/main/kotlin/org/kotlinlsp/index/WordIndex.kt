package org.kotlinlsp.index

import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import org.kotlinlsp.common.info
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class WordIndex(private val roots: () -> List<Path>, private val saveFile: Path? = null) {
    private val lock = Any()
    private val buildLock = Any()
    @Volatile
    private var built = false
    private val building = AtomicBoolean(false)
    private val pendingUpdates = ConcurrentLinkedQueue<String>()

    private val idByPath = HashMap<String, Int>()
    private val paths = ArrayList<String?>()
    private val wordsOfFile = ArrayList<Array<String>?>()
    private val filesOfWord = HashMap<String, IntOpenHashSet>()
    private val stamps = HashMap<String, Long>()
    private var dirty = false

    fun filesMentioning(word: String): List<String> {
        ensureBuilt()
        synchronized(lock) {
            val ids = filesOfWord[word] ?: return emptyList()
            val result = ArrayList<String>(ids.size)
            val iterator = ids.iterator()
            while (iterator.hasNext()) paths[iterator.nextInt()]?.let(result::add)
            return result
        }
    }

    fun warmUp() {
        ensureBuilt()
    }

    fun update(path: String) {
        if (!built) {
            if (building.get()) pendingUpdates.add(path)
            return
        }
        val file = File(path)
        val newData = if (file.isFile) {
            val stamp = stampOf(file)
            val text = runCatching { file.readText() }.getOrNull()
            if (text != null) stamp to identifiers(text) else null
        } else null

        synchronized(lock) {
            if (!built) return
            if (newData == null) {
                removeLocked(path)
            } else {
                addLocked(path, newData.second, newData.first, markDirty = true)
            }
        }
    }

    private fun ensureBuilt() {
        if (built) return
        synchronized(buildLock) {
            if (built) return
            building.set(true)
            try {
                buildUnlocked()
            } finally {
                building.set(false)
            }
        }
    }

    private fun buildUnlocked() {
        val start = System.currentTimeMillis()
        val stringPool = HashMap<String, String>(8192)
        val saved = load(stringPool)

        val localIdByPath = HashMap<String, Int>()
        val localPaths = ArrayList<String?>()
        val localWordsOfFile = ArrayList<Array<String>?>()
        val localFilesOfWord = HashMap<String, IntOpenHashSet>()
        val localStamps = HashMap<String, Long>()

        fun putLocal(path: String, words: Array<String>, stamp: Long) {
            val id = localIdByPath.getOrPut(path) {
                localPaths.add(path)
                localWordsOfFile.add(null)
                localPaths.size - 1
            }
            localWordsOfFile[id]?.forEach { localFilesOfWord[it]?.remove(id) }
            localWordsOfFile[id] = words
            localStamps[path] = stamp
            for (word in words) {
                localFilesOfWord.getOrPut(word) { IntOpenHashSet(4) }.add(id)
            }
        }

        val toScanFiles = ArrayList<File>()
        val toScanStamps = ArrayList<Long>()

        for (root in roots().distinct()) {
            root.toFile().walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    val path = file.absolutePath
                    val stamp = stampOf(file)
                    val previous = saved[path]
                    if (previous != null && previous.first == stamp) {
                        putLocal(path, previous.second, stamp)
                    } else {
                        toScanFiles += file
                        toScanStamps += stamp
                    }
                }
        }

        var read = 0
        if (toScanFiles.isNotEmpty()) {
            val pathArray = Array(toScanFiles.size) { toScanFiles[it].absolutePath }
            val nativeResults = NativeWordIndex.scanFiles(pathArray)
            for (i in toScanFiles.indices) {
                val words = nativeResults?.get(i)
                    ?: runCatching { identifiers(toScanFiles[i].readText(), stringPool) }.getOrNull()
                    ?: continue
                putLocal(pathArray[i], words, toScanStamps[i])
                read++
            }
        }

        val changed = read > 0 || saved.size != localIdByPath.size

        synchronized(lock) {
            idByPath.clear()
            idByPath.putAll(localIdByPath)
            paths.clear()
            paths.addAll(localPaths)
            wordsOfFile.clear()
            wordsOfFile.addAll(localWordsOfFile)
            filesOfWord.clear()
            filesOfWord.putAll(localFilesOfWord)
            stamps.clear()
            stamps.putAll(localStamps)
            dirty = changed
            built = true

            while (true) {
                val pending = pendingUpdates.poll() ?: break
                val file = File(pending)
                if (!file.isFile) {
                    removeLocked(pending)
                } else {
                    val stamp = stampOf(file)
                    val text = runCatching { file.readText() }.getOrNull()
                    if (text == null) removeLocked(pending)
                    else addLocked(pending, identifiers(text, stringPool), stamp, markDirty = true)
                }
            }
        }

        if (changed) save()
        val backend = if (NativeWordIndex.isAvailable) "native" else "kotlin"
        info("Word index ($backend): ${localIdByPath.size} files ($read read), ${localFilesOfWord.size} identifiers in ${System.currentTimeMillis() - start} ms")
    }

    private fun stampOf(file: File): Long = file.lastModified() * 31 + file.length()

    private fun addLocked(path: String, words: Array<String>, stamp: Long, markDirty: Boolean) {
        val id = idByPath.getOrPut(path) { paths.add(path); wordsOfFile.add(null); paths.size - 1 }
        wordsOfFile[id]?.forEach { filesOfWord[it]?.remove(id) }
        wordsOfFile[id] = words
        stamps[path] = stamp
        if (markDirty) dirty = true
        for (word in words) filesOfWord.getOrPut(word) { IntOpenHashSet(4) }.add(id)
    }

    fun save() {
        val target = saveFile ?: return
        val snapshot: List<Triple<String, Long, Array<String>>> = synchronized(lock) {
            if (!built || !dirty) return
            dirty = false
            idByPath.entries.mapNotNull { (path, id) ->
                val words = wordsOfFile[id] ?: return@mapNotNull null
                Triple(path, stamps[path] ?: 0L, words)
            }
        }
        runCatching {
            val temp = target.resolveSibling("${target.fileName}.tmp").toFile()
            DataOutputStream(BufferedOutputStream(GZIPOutputStream(temp.outputStream()), 1 shl 16)).use { out ->
                out.writeInt(FORMAT)
                out.writeInt(snapshot.size)
                for ((path, stamp, words) in snapshot) {
                    out.writeUTF(path)
                    out.writeLong(stamp)
                    out.writeInt(words.size)
                    for (word in words) out.writeUTF(word)
                }
            }
            Files.move(temp.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure {
            synchronized(lock) { dirty = true }
            info("Word index not saved: ${it.message}")
        }
    }

    private fun load(pool: HashMap<String, String>): Map<String, Pair<Long, Array<String>>> {
        val source = saveFile?.toFile()?.takeIf { it.isFile } ?: return emptyMap()
        return runCatching {
            DataInputStream(BufferedInputStream(GZIPInputStream(source.inputStream()), 1 shl 16)).use { input ->
                if (input.readInt() != FORMAT) return emptyMap()
                val count = input.readInt()
                val result = HashMap<String, Pair<Long, Array<String>>>(count * 2)
                repeat(count) {
                    val path = input.readUTF()
                    val stamp = input.readLong()
                    val wordCount = input.readInt()
                    val words = Array(wordCount) {
                        val raw = input.readUTF()
                        pool.getOrPut(raw) { raw }
                    }
                    result[path] = stamp to words
                }
                result
            }
        }.getOrElse { emptyMap() }
    }

    private fun removeLocked(path: String) {
        val id = idByPath.remove(path) ?: return
        wordsOfFile[id]?.forEach { filesOfWord[it]?.remove(id) }
        wordsOfFile[id] = null
        paths[id] = null
        stamps.remove(path)
        dirty = true
    }

    companion object {
        private const val FORMAT = 1

        fun identifiers(text: String, pool: HashMap<String, String>? = null): Array<String> {
            val words = HashSet<String>()
            var i = 0
            val n = text.length
            while (i < n) {
                val c = text[i]
                if (Character.isLetter(c) || c == '_') {
                    val start = i
                    while (i < n && (Character.isLetterOrDigit(text[i]) || text[i] == '_')) i++
                    val raw = text.substring(start, i)
                    words.add(pool?.getOrPut(raw) { raw } ?: raw)
                } else if (Character.isDigit(c)) {
                    while (i < n && (Character.isLetterOrDigit(text[i]) || text[i] == '_')) i++
                } else {
                    i++
                }
            }
            return words.toTypedArray()
        }
    }
}
