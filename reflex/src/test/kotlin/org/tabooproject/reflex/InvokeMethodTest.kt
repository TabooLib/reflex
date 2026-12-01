package org.tabooproject.reflex

import org.junit.jupiter.api.Test
import org.tabooproject.reflex.Reflex.Companion.getPropertyOrNull
import org.tabooproject.reflex.Reflex.Companion.invokeMethodOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.ExperimentalTime
import kotlin.time.measureTime

class InvokeMethodTest {

    object Obj {

        @JvmStatic
        private val staticSecret = "top-secret"

        @JvmStatic
        fun staticEcho(v: String): String = "echo:$v"

        fun func(): String {
            return "ok"
        }
    }

    class Box(val inner: Counter?)

    class Counter(private var n: Int) {
        fun add(delta: Int, label: String?): String = "${label}:${(n + delta).also { n = it }}"
    }

    @Test
    fun testOrNullExtensions() {
        val box = Box(Counter(5))
        assertEquals(5, box.getPropertyOrNull<Int>("inner/n", remap = false))
        assertNull(box.getPropertyOrNull<Any>("missing", remap = false))
        assertNull(box.getPropertyOrNull<Any>("inner/missing", remap = false))
        assertNull(Box(null).getPropertyOrNull<Any>("inner/n", remap = false))
        assertEquals("top-secret", Obj::class.java.getPropertyOrNull<String>("staticSecret", isStatic = true, remap = false))
        assertNull(Obj::class.java.getPropertyOrNull<String>("noSuchStatic", isStatic = true, remap = false))

        assertEquals("hit:8", Counter(5).invokeMethodOrNull<String>("add", 3, "hit", remap = false))
        assertNull(Counter(5).invokeMethodOrNull<String>("noSuchMethod", 3, "hit", remap = false))
        assertEquals("echo:hi", Obj::class.java.invokeMethodOrNull<String>("staticEcho", "hi", isStatic = true, remap = false))
        assertNull(Obj::class.java.invokeMethodOrNull<String>("noSuchStatic", "hi", isStatic = true, remap = false))
    }

    @Test
    fun testCachedMethodAcrossReceivers() {
        for (mode in listOf(AnalyseMode.ASM_ONLY, AnalyseMode.REFLECTION_ONLY)) {
            val method = ReflexClass.of(Counter::class.java, mode).getMethod("add", parameter = arrayOf(1, ""))
            val first = Counter(1)
            assertEquals("a:3", method.invoke(first, 2, "a"))
            assertEquals("null:14", method.invoke(Counter(10), 4, null))
            assertEquals("b:8", method.invoke(first, 5, "b"))
            assertFailsWith<IllegalStateException> { method.invoke(Obj, 1, "") }
        }
    }

    @OptIn(ExperimentalTime::class)
    @Test
    fun testInvokeMethod() {
        val reflexClass = ReflexClass.of(Obj::class.java, AnalyseMode.REFLECTION_ONLY)
        val func = reflexClass.getMethod("func")
        println(func)
        println(func.invoke(Obj))

        val time = measureTime {
            repeat(1000000) {
                func.invoke(Obj)
            }
        }
        println(time)
    }
}