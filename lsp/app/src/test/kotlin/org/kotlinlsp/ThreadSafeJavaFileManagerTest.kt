package org.kotlinlsp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kotlinlsp.analysis.services.NullSafeConcurrentMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class ThreadSafeJavaFileManagerTest {
    @Test
    fun `stores null values and nested maps safely under concurrency`() {
        val map = NullSafeConcurrentMap<String?, Any?>()
        map["missing.Class"] = null
        assertTrue(map.containsKey("missing.Class"))
        assertNull(map["missing.Class"])

        val inner = HashMap<String?, String?>()
        inner["a"] = null
        inner["b"] = "ok"
        map["nested"] = inner
        val wrapped = map["nested"] as MutableMap<*, *>
        assertTrue(wrapped is NullSafeConcurrentMap<*, *>)
        assertTrue(wrapped.containsKey("a"))
        assertNull(wrapped["a"])
        assertEquals("ok", wrapped["b"])

        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(8)
        try {
            repeat(8) { t ->
                pool.submit {
                    try {
                        for (i in 0 until 500) {
                            val key = "k-$t-$i"
                            map[key] = if (i % 2 == 0) null else i
                            assertTrue(map.containsKey(key))
                            if (i % 2 == 0) assertNull(map[key]) else assertEquals(i, map[key])
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
        } finally {
            pool.shutdownNow()
        }
    }
}
