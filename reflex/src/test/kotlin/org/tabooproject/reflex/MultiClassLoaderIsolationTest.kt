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
}
