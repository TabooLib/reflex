package org.tabooproject.reflex

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ReflexClassCacheTest {

    class SampleA {
        val a: String = "a"
        fun fa(): Int = 1
    }

    class SampleB {
        val b: Int = 2
        fun fb(): String = "b"
    }

    class SampleC {
        val c: Long = 3L
        fun fc(): Boolean = true
    }

    private fun analyse(cls: Class<*>): ReflexClass {
        return ReflexClass.of(cls, AnalyseMode.ASM_ONLY, saving = false)
    }

    @Test
    fun `hits lazily without loader merges incrementally without deserializing untouched entries and self-heals`() {
        val finder = ClassAnalyser.ClassFinder { Class.forName(it, false, javaClass.classLoader) }

        // 1. 冷启解析 A、B 并刷盘
        val cold = ReflexClassCache(finder)
        assertNull(cold.flushToBytes())
        assertNotNull(cold.getOrLoad(SampleA::class.java.name) { analyse(SampleA::class.java) })
        assertNotNull(cold.getOrLoad(SampleB::class.java.name) { analyse(SampleB::class.java) })
        val v1 = cold.flushToBytes()!!
        assertNull(cold.flushToBytes())

        // 2. 温启只新增 C（不触碰 A、B），验证 flushToBytes 对 A、B 零反序列化直接拷切片
        val warmFinderCalls = AtomicInteger(0)
        val warm = ReflexClassCache(ClassAnalyser.ClassFinder {
            warmFinderCalls.incrementAndGet()
            Class.forName(it, false, javaClass.classLoader)
        })
        assertTrue(warm.load(v1))
        assertNotNull(warm.getOrLoad(SampleC::class.java.name) { analyse(SampleC::class.java) })
        val v2 = warm.flushToBytes()!!
        assertEquals(0, warmFinderCalls.get(), "Untouched A/B must be slice-copied without deserialization")

        // 3. 第三次温启：A、B、C 全部零 loader 命中
        val merged = ReflexClassCache(finder)
        assertTrue(merged.load(v2))
        for (cls in listOf(SampleA::class.java, SampleB::class.java, SampleC::class.java)) {
            val hit = merged.getOrLoad(cls.name) { fail("Expected warm cache hit for ${cls.name}") }
            assertEquals(cls.name, hit?.name)
        }
        assertNull(merged.flushToBytes())

        // 4. 头部损坏自愈
        val corruptEvents = mutableListOf<String?>()
        val headerBroken = ReflexClassCache(finder) { name, _ -> corruptEvents += name }
        assertFalse(headerBroken.load(byteArrayOf(0x00, 0x00, 0x00, 0x7F, 0x01)))
        assertEquals(listOf<String?>(null), corruptEvents)

        // 5. 惰性条目负载损坏自愈
        val badEntryBytes = v2.copyOf().also { buf ->
            val entry = merged.snapshot.index[SampleC::class.java.name]!!
            for (i in entry.offset until (entry.offset + entry.size).coerceAtMost(buf.size)) {
                buf[i] = 0x7F
            }
        }
        corruptEvents.clear()
        val entryBroken = ReflexClassCache(finder) { name, _ -> corruptEvents += name }
        assertTrue(entryBroken.load(badEntryBytes))
        val recovered = entryBroken.getOrLoad(SampleC::class.java.name) { analyse(SampleC::class.java) }
        assertEquals(SampleC::class.java.name, recovered?.name)
        assertEquals(listOf<String?>(SampleC::class.java.name), corruptEvents)
        val healedBytes = entryBroken.flushToBytes()!!
        val healed = ReflexClassCache(finder)
        assertTrue(healed.load(healedBytes))
        assertEquals(SampleC::class.java.name, healed.getOrLoad(SampleC::class.java.name) { fail("Healed must hit") }?.name)

        // 6. 多线程并发读取同一缓存返回一致实例
        val concurrent = ReflexClassCache(finder)
        assertTrue(concurrent.load(v2))
        val pool = Executors.newFixedThreadPool(6)
        try {
            val results = pool.invokeAll((0 until 6).map {
                Callable {
                    listOf(SampleA::class.java, SampleB::class.java, SampleC::class.java).map { cls ->
                        concurrent.getOrLoad(cls.name) { fail("Warm concurrent hit must not invoke loader") }!!
                    }
                }
            }).map { it.get() }
            for (i in 1 until results.size) {
                for (j in results[0].indices) {
                    assertSame(results[0][j], results[i][j])
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
