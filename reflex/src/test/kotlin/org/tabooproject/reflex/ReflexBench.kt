package org.tabooproject.reflex

import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import java.util.Locale

private class BenchTarget {
    var state = 0
    fun step(n: Int): Int {
        state += n
        return state
    }
}

private inline fun BenchTarget.measure(name: String, count: Int, expected: Long, operation: () -> Int) {
    val samples = ArrayList<Double>()
    val warmupStart = System.nanoTime()
    while (samples.size < 7) {
        state = 0
        var sum = 0L
        val start = System.nanoTime()
        repeat(count) { sum += operation() }
        val elapsed = System.nanoTime() - start
        check(sum == expected) { "$name: $sum != $expected" }
        if (start - warmupStart >= 1_000_000_000L) samples += elapsed.toDouble() / count
    }
    println(String.format(Locale.ROOT, "%s %.2f ns/op", name, samples.sorted()[3]))
}

fun main() = with(BenchTarget()) {
    val target = this
    val type = target.javaClass
    val method = type.getDeclaredMethod("step", Int::class.javaPrimitiveType).apply { isAccessible = true }
    val asm = AnalyseMode.ASM_ONLY
    val wrapper = ReflexClass.of(type, asm)
    val step = wrapper.getMethod("step", parameter = arrayOf(1))
    for (mode in listOf(asm, AnalyseMode.REFLECTION_ONLY)) {
        measure("analyse.$mode", 300, 300) {
            if (ReflexClass.of(type, mode, false).structure.name == type.name) 1 else 0
        }
    }
    measure("of.cached", 200_000, 200_000) { if (ReflexClass.of(type, asm) === wrapper) 1 else 0 }
    val n = 200_000
    val expected = n.toLong() * (n + 1) / 2
    measure("direct", n, expected) { target.step(1) }
    measure("java.cached", n, expected) { method.invoke(target, 1) as Int }
    measure("reflex.cached", n, expected) { step.invoke(target, 1) as Int }
    measure("reflex.byName", n, expected) { target.invokeMethod<Int>("step", 1, mode = asm)!! }
}
