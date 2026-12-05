package org.tabooproject.reflex.index

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class ClassIndexTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `round trip annotations supertypes filter and noise stripping`() {
        val writer = ClassIndexWriter(
            filter = { !it.className.contains("\$1") && !it.className.contains(".library.") },
            extraNoiseAnnotationPrefixes = setOf("shaded.kotlin."),
            extraNoiseSuperTypePrefixes = setOf("shaded.kotlin.jvm.internal."),
        )

        writer.addClass(makeClass(
            internalName = "com/demo/DemoPlugin",
            superName = "com/framework/BasePlugin",
            interfaces = arrayOf("com/demo/Marker"),
            classAnnos = arrayOf("Lcom/framework/Awake;", "Lcom/demo/CustomTag;", "Lkotlin/Metadata;", "Lshaded/kotlin/Metadata;"),
            fieldAnnos = arrayOf("Lcom/demo/CustomField;", "Lorg/jetbrains/annotations/NotNull;"),
            methodAnnos = arrayOf("Lcom/demo/CustomMethod;"),
        ))
        writer.addClass(makeClass("com/demo/SubMarker", "java/lang/Object", arrayOf("com/demo/Marker")))
        writer.addClass(makeClass("com/demo/LeafImpl", "com/demo/SubMarker"))
        writer.addClass(makeClass("com/demo/DemoPlugin\$1", "java/lang/Object"))
        writer.addClass(makeClass("com/demo/library/Lib", "java/lang/Object", classAnnos = arrayOf("Lcom/demo/CustomTag;")))

        val bytes = writer.toByteArray()
        assertArrayEquals(bytes, writer.toByteArray(), "Serialized bytes must be deterministic")

        val index = ClassIndex.read(bytes, 21)
        assertEquals(3, index.size)
        assertTrue("com.demo.DemoPlugin" in index)
        assertFalse("com.demo.DemoPlugin\$1" in index)
        assertFalse("com.demo.library.Lib" in index)

        assertEquals(setOf("com.demo.DemoPlugin"), index.classesWithClassAnnotation("com.demo.CustomTag"))
        assertEquals(setOf("com.demo.DemoPlugin"), index.classesWithFieldAnnotation("com.demo.CustomField"))
        assertEquals(setOf("com.demo.DemoPlugin"), index.classesWithMethodAnnotation("com.demo.CustomMethod"))
        assertEquals(setOf("com.demo.DemoPlugin"), index.classesWithAnnotation("com.demo.CustomMethod"))
        assertTrue(index.classesWithAnnotation("kotlin.Metadata").isEmpty())
        assertTrue(index.classesWithAnnotation("shaded.kotlin.Metadata").isEmpty())
        assertTrue(index.classesWithAnnotation("org.jetbrains.annotations.NotNull").isEmpty())

        assertEquals(setOf("com.demo.DemoPlugin"), index.directSubTypesOf("com.framework.BasePlugin"))
        assertEquals(setOf("com.demo.DemoPlugin", "com.demo.SubMarker", "com.demo.LeafImpl"), index.subTypesOf("com.demo.Marker"))
    }

    @Test
    fun `multi-release jar arbitration and custom resource entry`() {
        val jarFile = File(tempDir, "mr-demo.jar")
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jos.write("Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()

            jos.putNextEntry(JarEntry("com/mr/Versioned.class"))
            jos.write(makeClass("com/mr/Versioned", "java/lang/Object"))
            jos.closeEntry()

            jos.putNextEntry(JarEntry("META-INF/versions/9/com/mr/Versioned.class"))
            jos.write(makeClass("com/mr/Versioned", "java/lang/Object", methodAnnos = arrayOf("Lcom/demo/Awake;")))
            jos.closeEntry()

            jos.putNextEntry(JarEntry("META-INF/custom/com/mr/Extra.bin"))
            jos.write(makeClass("com/mr/Extra", "java/lang/Object", classAnnos = arrayOf("Lcom/demo/Awake;")))
            jos.closeEntry()
        }

        ClassIndexWriter.appendToJar(
            jarFile = jarFile,
            entryName = "META-INF/test/index",
            customResources = { it.startsWith("META-INF/custom/") && it.endsWith(".bin") },
        )

        val java8 = ClassIndex.readFromJar(jarFile, "META-INF/test/index", 8)!!
        assertTrue(java8.classesWithMethodAnnotation("com.demo.Awake").isEmpty())
        assertEquals("com/mr/Versioned.class", java8.entryOf("com.mr.Versioned")!!.jarEntryPath())

        val java21 = ClassIndex.readFromJar(jarFile, "META-INF/test/index", 21)!!
        assertEquals(setOf("com.mr.Versioned"), java21.classesWithMethodAnnotation("com.demo.Awake"))
        assertEquals("META-INF/versions/9/com/mr/Versioned.class", java21.entryOf("com.mr.Versioned")!!.jarEntryPath())
        assertEquals("META-INF/custom/com/mr/Extra.bin", java21.entryOf("com.mr.Extra")!!.jarEntryPath())
    }

    @Test
    fun `invalid magic throws IOException`() {
        assertThrows(IOException::class.java) {
            ClassIndex.read(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 0, 1)), 21)
        }
    }

    @Test
    fun `hasMetadata and inspectClass distinguish bare classes from metadata-bearing classes`() {
        val bare = ClassIndexWriter.inspectClass(
            makeClass("com/demo/PlainData", "java/lang/Object", classAnnos = arrayOf("Lkotlin/Metadata;"))
        )!!
        assertFalse(bare.hasMetadata())

        val annotated = ClassIndexWriter.inspectClass(
            makeClass("com/demo/Tagged", "java/lang/Object", methodAnnos = arrayOf("Lcom/demo/Hook;"))
        )!!
        assertTrue(annotated.hasMetadata())

        val subType = ClassIndexWriter.inspectClass(
            makeClass("com/demo/Child", "com/demo/Base")
        )!!
        assertTrue(subType.hasMetadata())

        val resource = ClassIndexWriter.inspectClass(
            makeClass("com/demo/ProxyBin", "java/lang/Object"),
            resourcePath = "META-INF/taboolib/nms-proxy/com/demo/ProxyBin.bin",
        )!!
        assertTrue(resource.hasMetadata())

        val writer = ClassIndexWriter(filter = { it.hasMetadata() })
        writer.addEntry(bare)
        writer.addEntry(annotated)
        writer.addEntry(subType)
        writer.addEntry(resource)
        val index = ClassIndex.read(writer.toByteArray(), 21)
        assertEquals(setOf("com.demo.Tagged", "com.demo.Child", "com.demo.ProxyBin"), index.allClassNames)
    }

    private fun makeClass(
        internalName: String,
        superName: String,
        interfaces: Array<String>? = null,
        classAnnos: Array<String>? = null,
        fieldAnnos: Array<String>? = null,
        methodAnnos: Array<String>? = null,
    ): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, superName, interfaces)
        classAnnos?.forEach { cw.visitAnnotation(it, true).visitEnd() }
        if (fieldAnnos != null) {
            val fv = cw.visitField(Opcodes.ACC_PUBLIC, "f", "Ljava/lang/String;", null, null)
            fieldAnnos.forEach { fv.visitAnnotation(it, true).visitEnd() }
            fv.visitEnd()
        }
        if (methodAnnos != null) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "m", "()V", null, null)
            methodAnnos.forEach { mv.visitAnnotation(it, true).visitEnd() }
            mv.visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }
}
