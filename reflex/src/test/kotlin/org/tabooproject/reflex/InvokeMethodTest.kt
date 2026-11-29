package org.tabooproject.reflex

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.ExperimentalTime
import kotlin.time.measureTime

class InvokeMethodTest {

    object Obj {

        fun func(): String {
            return "ok"
        }
    }

    class Counter(private var n: Int) {
        fun add(delta: Int, label: String?): String = "${label}:${(n + delta).also { n = it }}"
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