package org.tabooproject.reflex

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tabooproject.reflex.Reflex.Companion.getProperty
import org.tabooproject.reflex.Reflex.Companion.invokeMethod
import org.tabooproject.reflex.asm.AsmSignature
import java.io.File
import java.lang.ref.WeakReference
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import javax.tools.ToolProvider

class MultiClassLoaderIsolationTest {

    @TempDir
    lateinit var tempDir: Path

    private fun compileIsolatedLoader(tag: String): URLClassLoader {
        val src = tempDir.resolve("src-$tag")
        val out = tempDir.resolve("out-$tag")
        val pkg = src.resolve("demo")
        Files.createDirectories(pkg)
        Files.createDirectories(out)

        val helperJava = pkg.resolve("Helper.java")
        Files.write(helperJava, "package demo; public class Helper { public String id() { return \"$tag\"; } }".toByteArray(StandardCharsets.UTF_8))

        val targetJava = pkg.resolve("SameTarget.java")
        Files.write(
            targetJava,
            """
            package demo;
            public class SameTarget {
                public Helper helper = new Helper();
                private final String label = "$tag";
                public String greet() { return "hello-$tag"; }
            }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        )

        val enumJava = pkg.resolve("SameEnum.java")
        Files.write(enumJava, "package demo; public enum SameEnum { A, B }".toByteArray(StandardCharsets.UTF_8))

        val compiler = ToolProvider.getSystemJavaCompiler()
        val rc = compiler.run(null, null, null, "-d", out.toString(), helperJava.toString(), targetJava.toString(), enumJava.toString())
        assertEquals(0, rc, "Compilation failed for $tag")
        return URLClassLoader(arrayOf(out.toUri().toURL()), ClassLoader.getSystemClassLoader().parent)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun testSameClassNameIsolationAsmAnalysisAndAutoGcOnUnload() {
        val loaderB = compileIsolatedLoader("beta")
        try {
            val clsB = loaderB.loadClass("demo.SameTarget")
            val rcB = ReflexClass.of(clsB)
            val instB = clsB.getDeclaredConstructor().newInstance()
            val enumB = loaderB.loadClass("demo.SameEnum") as Class<Enum<*>>
            val finderB = ClassAnalyser.ClassFinder { Class.forName(it, false, loaderB) }
            val lazyB = LazyClass.of("demo.SameTarget", classFinder = finderB)
            val sigB = AsmSignature.signatureToClass("Ldemo/SameTarget;", finderB)

            // 在独立栈帧中运行插件 A 全部反射路径，避免局部强引用 slot 钉死 loaderA
            val weakLoaderA = runPluginALifecycleAndUnload(clsB, rcB, instB, enumB, finderB, lazyB, sigB)

            // 6. 释放强引用并关闭 loaderA 后，无需 clearCaches 即可被 GC 回收（ClassValue 零强引用）
            var collected = false
            for (i in 0 until 25) {
                System.gc()
                Thread.sleep(30)
                if (weakLoaderA.get() == null) {
                    collected = true
                    break
                }
            }
            assertTrue(collected, "Unloaded ClassLoader must be GC-collected without clearCaches()")
            assertEquals("hello-beta", instB.invokeMethod<String>("greet"))
            assertSame(rcB, ReflexClass.of(clsB))
            assertSame(lazyB, LazyClass.of("demo.SameTarget", classFinder = finderB))
            assertSame(sigB, AsmSignature.signatureToClass("Ldemo/SameTarget;", finderB))
        } finally {
            loaderB.close()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun runPluginALifecycleAndUnload(
        clsB: Class<*>,
        rcB: ReflexClass,
        instB: Any,
        enumB: Class<Enum<*>>,
        finderB: ClassAnalyser.ClassFinder,
        lazyB: LazyClass,
        sigB: List<LazyClass>,
    ): WeakReference<ClassLoader> {
        val loaderA = compileIsolatedLoader("alpha")
        try {
            val clsA = loaderA.loadClass("demo.SameTarget")

            // 1. 同名类并发共存：ReflexClass 与 LazyClass 严格按 Class 身份隔离
            val rcA = ReflexClass.of(clsA)
            assertNotSame(rcA, rcB)
            assertSame(rcA, ReflexClass.of(clsA))
            assertNotSame(LazyClass.of(clsA), LazyClass.of(clsB))

            // 2. 方法调用与字段读写互不串染
            val instA = clsA.getDeclaredConstructor().newInstance()
            assertEquals("hello-alpha", instA.invokeMethod<String>("greet"))
            assertEquals("hello-beta", instB.invokeMethod<String>("greet"))
            assertEquals("alpha", instA.getProperty<String>("label"))
            assertEquals("beta", instB.getProperty<String>("label"))

            // 3. ClassAnalyser.analyseByASM(Class) 默认用目标类自身 ClassLoader 解析依赖类 demo.Helper
            val asmStructure = ClassAnalyser.analyseByASM(clsA)
            val helperField = asmStructure.fields.first { it.name == "helper" }
            assertSame(loaderA.loadClass("demo.Helper"), helperField.fieldType)

            // 4. 同名枚举严格按 Class 身份隔离
            val enumA = loaderA.loadClass("demo.SameEnum") as Class<Enum<*>>
            assertNotSame(LazyEnum.allOf(enumA)["A"], LazyEnum.allOf(enumB)["A"])

            // 5. Reflex.evict 精确驱逐 loaderA 的 finder/signature 缓存并保留 loaderB
            val finderA = ClassAnalyser.ClassFinder { Class.forName(it, false, loaderA) }
            val lazyA = LazyClass.of("demo.SameTarget", classFinder = finderA)
            val sigA = AsmSignature.signatureToClass("Ldemo/SameTarget;", finderA)

            Reflex.evict(loaderA)
            assertNotSame(lazyA, LazyClass.of("demo.SameTarget", classFinder = finderA))
            assertSame(lazyB, LazyClass.of("demo.SameTarget", classFinder = finderB))
            assertNotSame(sigA, AsmSignature.signatureToClass("Ldemo/SameTarget;", finderA))
            assertSame(sigB, AsmSignature.signatureToClass("Ldemo/SameTarget;", finderB))

            // 再次驱逐（清理断言阶段新写入的 finderA 条目）
            Reflex.evict(loaderA)
            return WeakReference(loaderA)
        } finally {
            loaderA.close()
        }
    }

    private class CyclicWrapper(
        val ref: WeakReference<ClassLoader>?,
        val atomicRef: AtomicReference<ClassLoader>?,
        val jdkBag: ConcurrentHashMap<String, StringBuilder>,
        var self: CyclicWrapper? = null,
    )

    @Test
    fun testEvictPrecisionWithWeakRefCycleAndJdkFields() {
        val loaderA = URLClassLoader(emptyArray(), null)
        val loaderB = URLClassLoader(emptyArray(), null)
        try {
            val jdkBagA = ConcurrentHashMap<String, StringBuilder>().apply { put("k", StringBuilder("a")) }
            val jdkBagB = ConcurrentHashMap<String, StringBuilder>().apply { put("k", StringBuilder("b")) }

            val wrapA1 = CyclicWrapper(WeakReference(loaderA), null, jdkBagA).apply { self = this }
            val wrapA2 = CyclicWrapper(null, AtomicReference(loaderA), jdkBagA).apply { self = this }
            val wrapB = CyclicWrapper(WeakReference(loaderB), AtomicReference(loaderB), jdkBagB).apply { self = this }

            val finderA1 = ClassAnalyser.ClassFinder {
                val cl = wrapA1.ref?.get() ?: throw ClassNotFoundException(it)
                Class.forName(it, false, cl)
            }
            val finderA2 = ClassAnalyser.ClassFinder {
                val cl = wrapA2.atomicRef?.get() ?: throw ClassNotFoundException(it)
                Class.forName(it, false, cl)
            }
            val finderB = ClassAnalyser.ClassFinder {
                val cl = wrapB.ref?.get() ?: throw ClassNotFoundException(it)
                Class.forName(it, false, cl)
            }
            val boundA = ClassAnalyser.ClassFinder.of(loaderA)
            assertSame(boundA, ClassAnalyser.ClassFinder.of(loaderA))
            val boundB = ClassAnalyser.ClassFinder.of(loaderB)

            val lazyA1 = LazyClass.of("demo.A1", classFinder = finderA1)
            val lazyA2 = LazyClass.of("demo.A2", classFinder = finderA2)
            val lazyBoundA = LazyClass.of("demo.BoundA", classFinder = boundA)
            val lazyB = LazyClass.of("demo.B", classFinder = finderB)
            val lazyBoundB = LazyClass.of("demo.BoundB", classFinder = boundB)
            val supplierA = Supplier<Class<*>?> { wrapA1.self?.ref?.get()?.loadClass("demo.SupA") }
            val supplierB = Supplier<Class<*>?> { wrapB.self?.ref?.get()?.loadClass("demo.SupB") }
            val lazySupA = LazyClass.of("demo.SupA", getter = supplierA)
            val lazySupB = LazyClass.of("demo.SupB", getter = supplierB)

            Reflex.evict(loaderA)

            assertNotSame(lazyA1, LazyClass.of("demo.A1", classFinder = finderA1))
            assertNotSame(lazyA2, LazyClass.of("demo.A2", classFinder = finderA2))
            assertNotSame(lazyBoundA, LazyClass.of("demo.BoundA", classFinder = boundA))
            assertNotSame(lazySupA, LazyClass.of("demo.SupA", getter = supplierA))

            assertSame(lazyB, LazyClass.of("demo.B", classFinder = finderB))
            assertSame(lazyBoundB, LazyClass.of("demo.BoundB", classFinder = boundB))
            assertSame(lazySupB, LazyClass.of("demo.SupB", getter = supplierB))

            Reflex.evict(loaderA, loaderB)
        } finally {
            loaderA.close()
            loaderB.close()
        }
    }

    @Test
    fun testPrimitiveSignatureReusedWithoutPollutingSupplierCache() {
        val loader = URLClassLoader(emptyArray(), null)
        try {
            val finder = ClassAnalyser.ClassFinder.of(loader)
            val supplierCacheField = LazyClass::class.java.getDeclaredField("supplierCache")
            supplierCacheField.isAccessible = true
            val supplierCache = supplierCacheField.get(null) as WeakCache<*, *>
            val beforeSize = supplierCache.size()

            val parsed = AsmSignature.signatureToClass("(IZJDFSB[I)V", finder)
            assertEquals(8, parsed.size)
            assertEquals("I", parsed[0].name)
            assertTrue(parsed[0].isPrimitive)
            assertSame(Integer.TYPE, parsed[0].instance)
            assertEquals("I", parsed[7].name)
            assertEquals(1, parsed[7].dimensions)
            assertSame(IntArray::class.java, parsed[7].instance)

            // 多次解析含基本类型的不同签名，复用同一静态实例且 supplierCache 应零增长
            for (i in 0 until 200) {
                val next = AsmSignature.signatureToClass("(IZJLjava/lang/String;Ldemo/T$i;)V", finder)
                assertSame(parsed[0], next[0])
            }
            assertEquals(beforeSize, supplierCache.size(), "基本类型签名不应污染 LazyClass.supplierCache")

            Reflex.evict(loader)
        } finally {
            loader.close()
        }
    }

    @Test
    fun testEvictPerformanceUnderHeavyJdkNestedCache() {
        val loaderA = URLClassLoader(emptyArray(), null)
        val loaderB = URLClassLoader(emptyArray(), null)
        try {
            val jdkHeavyA = CyclicWrapper(WeakReference(loaderA), null, ConcurrentHashMap<String, StringBuilder>().apply {
                put("sb", StringBuilder("heavy-a"))
            })
            val jdkHeavyB = CyclicWrapper(WeakReference(loaderB), null, ConcurrentHashMap<String, StringBuilder>().apply {
                put("sb", StringBuilder("heavy-b"))
            })
            val finderA = ClassAnalyser.ClassFinder {
                val cl = jdkHeavyA.ref?.get() ?: throw ClassNotFoundException(it)
                Class.forName(it, false, cl)
            }
            val finderB = ClassAnalyser.ClassFinder {
                val cl = jdkHeavyB.ref?.get() ?: throw ClassNotFoundException(it)
                Class.forName(it, false, cl)
            }

            // 模拟多插件共享运行时下的万级缓存条目（含大量携带 JDK 内部对象的独立 Supplier）
            val keepRefs = ArrayList<Any>(10200)
            for (i in 0 until 5000) {
                keepRefs.add(LazyClass.of("demo.Keep$i", classFinder = finderB))
                keepRefs.add(AsmSignature.signatureToClass("(IZLdemo/Keep$i;)V", finderB))
            }
            for (i in 0 until 200) {
                val perEntryBag = StringBuilder("entry-$i")
                keepRefs.add(LazyClass.of("demo.SupKeep$i", getter = Supplier {
                    if (perEntryBag.isEmpty()) null else jdkHeavyB.ref?.get()?.loadClass("demo.SupKeep$i")
                }))
            }
            val victimLazy = LazyClass.of("demo.Victim", classFinder = finderA)
            val victimSig = AsmSignature.signatureToClass("(ILdemo/Victim;)V", finderA)
            val survivorLazy = LazyClass.of("demo.Keep0", classFinder = finderB)

            // 预热一次无关 evict 后测量正式驱逐耗时
            val dummyLoader = URLClassLoader(emptyArray(), null)
            Reflex.evict(dummyLoader)
            dummyLoader.close()

            val startNs = System.nanoTime()
            Reflex.evict(loaderA)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            println("Reflex.evict(loaderA) over 10k+ entries elapsed: ${"%.3f".format(elapsedMs)} ms")

            assertNotSame(victimLazy, LazyClass.of("demo.Victim", classFinder = finderA))
            assertNotSame(victimSig, AsmSignature.signatureToClass("(ILdemo/Victim;)V", finderA))
            assertSame(survivorLazy, LazyClass.of("demo.Keep0", classFinder = finderB))
            assertTrue(elapsedMs < 200.0, "Reflex.evict 耗时异常偏高: ${elapsedMs}ms")

            Reflex.evict(loaderA, loaderB)
            keepRefs.clear()
        } finally {
            loaderA.close()
            loaderB.close()
        }
    }
}
