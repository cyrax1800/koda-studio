package org.kotlinlsp.analysis.services

import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCliJavaFileManagerImpl
import org.kotlinlsp.common.warn
import java.util.concurrent.ConcurrentHashMap

internal class NullSafeConcurrentMap<K, V>(initialCapacity: Int = 16) : AbstractMutableMap<K, V>() {
    private val backing = ConcurrentHashMap<Any, Any>(initialCapacity)

    private fun encodeKey(key: Any?): Any = key ?: NULL_KEY
    private fun encodeVal(value: Any?): Any = value ?: NULL_VAL

    @Suppress("UNCHECKED_CAST")
    private fun decodeKey(key: Any): K = (if (key === NULL_KEY) null else key) as K

    @Suppress("UNCHECKED_CAST")
    private fun decodeVal(value: Any?): V? = (if (value === NULL_VAL) null else value) as V?

    override val size: Int
        get() = backing.size

    override fun containsKey(key: K): Boolean = backing.containsKey(encodeKey(key))

    override fun containsValue(value: V): Boolean = backing.containsValue(encodeVal(value))

    override fun get(key: K): V? = decodeVal(backing[encodeKey(key)])

    override fun put(key: K, value: V): V? {
        val safeValue: Any? = if (value is Map<*, *> && value !is NullSafeConcurrentMap<*, *>) {
            NullSafeConcurrentMap<Any?, Any?>(value.size.coerceAtLeast(4)).apply {
                for ((k, v) in value) put(k, v)
            }
        } else {
            value
        }
        return decodeVal(backing.put(encodeKey(key), encodeVal(safeValue)))
    }

    override fun remove(key: K): V? = decodeVal(backing.remove(encodeKey(key)))

    override fun clear() {
        backing.clear()
    }

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = object : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
            override val size: Int get() = backing.size
            override fun add(element: MutableMap.MutableEntry<K, V>): Boolean = throw UnsupportedOperationException()
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
                val it = backing.entries.iterator()
                return object : MutableIterator<MutableMap.MutableEntry<K, V>> {
                    override fun hasNext(): Boolean = it.hasNext()
                    override fun remove() = it.remove()
                    override fun next(): MutableMap.MutableEntry<K, V> {
                        val entry = it.next()
                        return object : MutableMap.MutableEntry<K, V> {
                            override val key: K get() = decodeKey(entry.key)
                            @Suppress("UNCHECKED_CAST")
                            override val value: V get() = decodeVal(entry.value) as V
                            @Suppress("UNCHECKED_CAST")
                            override fun setValue(newValue: V): V =
                                decodeVal(entry.setValue(encodeVal(newValue))) as V
                        }
                    }
                }
            }
        }

    companion object {
        private val NULL_KEY = Any()
        private val NULL_VAL = Any()
    }
}

fun clearCaches(manager: KotlinCliJavaFileManagerImpl) {
    try {
        val field = KotlinCliJavaFileManagerImpl::class.java.getDeclaredField("topLevelClassesCache")
        field.isAccessible = true
        (field.get(manager) as? MutableMap<*, *>)?.clear()
    } catch (e: ReflectiveOperationException) {
        warn("Could not clear KotlinCliJavaFileManagerImpl.topLevelClassesCache: $e")
    }
    try {
        val binaryField = KotlinCliJavaFileManagerImpl::class.java.getDeclaredField("binaryCache")
        binaryField.isAccessible = true
        val binaryCache = binaryField.get(manager)
        if (binaryCache is MutableMap<*, *>) {
            binaryCache.clear()
        } else if (binaryCache != null) {
            val nestedField = binaryCache.javaClass.getDeclaredField("classesByFile")
            nestedField.isAccessible = true
            (nestedField.get(binaryCache) as? MutableMap<*, *>)?.clear()
        }
    } catch (e: ReflectiveOperationException) {
        warn("Could not clear KotlinCliJavaFileManagerImpl.binaryCache: $e")
    }
}

fun makeThreadSafe(manager: KotlinCliJavaFileManagerImpl) {
    try {
        val field = KotlinCliJavaFileManagerImpl::class.java.getDeclaredField("topLevelClassesCache")
        field.isAccessible = true
        val current = field.get(manager) as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val safe = NullSafeConcurrentMap<Any?, Any?>(current.size.coerceAtLeast(16))
        for ((k, v) in current) {
            safe[k] = v
        }
        field.set(manager, safe)
    } catch (e: ReflectiveOperationException) {
        warn("Could not make KotlinCliJavaFileManagerImpl.topLevelClassesCache thread-safe: $e")
    }
    try {
        val binaryField = KotlinCliJavaFileManagerImpl::class.java.getDeclaredField("binaryCache")
        binaryField.isAccessible = true
        val binaryCache = binaryField.get(manager)
        if (binaryCache is Map<*, *>) {
            val safe = NullSafeConcurrentMap<Any?, Any?>(binaryCache.size.coerceAtLeast(16))
            for ((k, v) in binaryCache) {
                safe[k] = v
            }
            binaryField.set(manager, safe)
        } else if (binaryCache != null) {
            val nestedField = binaryCache.javaClass.getDeclaredField("classesByFile")
            nestedField.isAccessible = true
            val current = nestedField.get(binaryCache) as? Map<*, *> ?: emptyMap<Any?, Any?>()
            val safe = NullSafeConcurrentMap<Any?, Any?>(current.size.coerceAtLeast(16))
            for ((k, v) in current) {
                safe[k] = v
            }
            nestedField.set(binaryCache, safe)
        }
    } catch (e: ReflectiveOperationException) {
        warn("Could not make KotlinCliJavaFileManagerImpl.binaryCache thread-safe: $e")
    }
}
