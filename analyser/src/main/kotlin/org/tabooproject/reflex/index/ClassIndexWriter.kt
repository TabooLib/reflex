package org.tabooproject.reflex.index

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.TreeSet
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * 编译期/打包期通用类索引写入器（产出可供 [ClassIndex] 读取的紧凑二进制索引）：
 * 仅解析类头、父类/接口与类/字段/方法注解（`SKIP_CODE | SKIP_DEBUG | SKIP_FRAMES`），
 * 字典序确定输出，保证可复现构建产物。
 */
class ClassIndexWriter @JvmOverloads constructor(
    /** 类收录过滤器；默认收录除 `module-info` / `package-info` 外的全部类。 */
    val filter: ClassFilter = ClassFilter { true },
    /** 额外忽略的注解名前缀（例如经重定位后的 Kotlin 元数据前缀）。 */
    val extraNoiseAnnotationPrefixes: Set<String> = emptySet(),
    /** 额外忽略的超类型/接口名前缀。 */
    val extraNoiseSuperTypePrefixes: Set<String> = emptySet(),
) {

    /** 类条目过滤器（Java/Kotlin 双端可用函数式接口）。 */
    fun interface ClassFilter {
        fun accept(entry: ClassIndex.Entry): Boolean
    }

    /** 自定义字节码资源路径过滤器（用于将非 `.class` 资源如 `.bin` 纳入索引）。 */
    fun interface ResourceFilter {
        fun accept(entryPath: String): Boolean
    }

    private val records = LinkedHashMap<String, ClassIndex.Entry>()

    /** 已收集的索引条目数。 */
    val size: Int
        get() = records.size

    /** 添加一个类字节码到索引构建器中。 */
    @JvmOverloads
    fun addClass(bytecode: ByteArray, minJavaVersion: Int = 0, resourcePath: String? = null) {
        val entry = inspectClass(
            bytecode = bytecode,
            minJavaVersion = minJavaVersion,
            resourcePath = resourcePath,
            extraNoiseAnnotationPrefixes = extraNoiseAnnotationPrefixes,
            extraNoiseSuperTypePrefixes = extraNoiseSuperTypePrefixes,
        ) ?: return
        addEntry(entry)
    }

    /** 将已解析的索引条目提交至构建器（经 [filter] 过滤）。 */
    fun addEntry(entry: ClassIndex.Entry) {
        if (!filter.accept(entry)) {
            return
        }
        records["${entry.className}#${entry.minJavaVersion}"] = entry
    }

    /** 递归扫描编译输出目录中的全部 `.class`（含 Multi-Release 目录及可选自定义字节码资源）。 */
    @JvmOverloads
    @Throws(IOException::class)
    fun addDirectory(classDir: File?, customResources: ResourceFilter? = null) {
        if (classDir == null || !classDir.isDirectory) {
            return
        }
        scanDirectory(classDir, classDir, customResources)
    }

    /** 扫描指定 JAR 中的全部 `.class`（含 Multi-Release 版本条目及可选自定义字节码资源）。 */
    @JvmOverloads
    @Throws(IOException::class)
    fun addJar(jarFile: File?, customResources: ResourceFilter? = null) {
        if (jarFile == null || !jarFile.isFile) {
            return
        }
        JarFile(jarFile).use { jf ->
            val isMultiRelease = jf.manifest?.mainAttributes?.getValue("Multi-Release")?.equals("true", ignoreCase = true) == true
            val entries = jf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) {
                    continue
                }
                val name = entry.name
                if (name.endsWith(".class")) {
                    val mrVersion = extractMultiReleaseVersion(name)
                    if (mrVersion > 0) {
                        if (!isMultiRelease) continue
                        jf.getInputStream(entry).use { addClass(readAllBytes(it), mrVersion, null) }
                    } else if (!name.startsWith("META-INF/")) {
                        jf.getInputStream(entry).use { addClass(readAllBytes(it), 0, null) }
                    }
                } else if (customResources != null && customResources.accept(name)) {
                    jf.getInputStream(entry).use { addClass(readAllBytes(it), 0, name) }
                }
            }
        }
    }

    /** 序列化为可复现（字典序确定）的二进制索引字节数组。 */
    @Throws(IOException::class)
    fun toByteArray(): ByteArray {
        val sorted = records.values.sortedWith(compareBy<ClassIndex.Entry> { it.className }.thenBy { it.minJavaVersion })
        val stringSet = TreeSet<String>()
        for (r in sorted) {
            stringSet.add(r.className)
            r.resourcePath?.let { stringSet.add(it) }
            r.superName?.let { stringSet.add(it) }
            stringSet.addAll(r.interfaces)
            stringSet.addAll(r.classAnnotations)
            stringSet.addAll(r.fieldAnnotations)
            stringSet.addAll(r.methodAnnotations)
        }
        val pool = ArrayList(stringSet)
        val poolIndex = HashMap<String, Int>(pool.size * 2)
        for (i in pool.indices) {
            poolIndex[pool[i]] = i
        }

        val baos = ByteArrayOutputStream(maxOf(64, sorted.size * 32))
        val dos = DataOutputStream(baos)
        dos.writeInt(ClassIndex.MAGIC)
        dos.writeShort(ClassIndex.FORMAT_VERSION)
        dos.writeInt(pool.size)
        for (s in pool) {
            dos.writeUTF(s)
        }
        dos.writeInt(sorted.size)
        for (r in sorted) {
            dos.writeInt(poolIndex.getValue(r.className))
            dos.writeShort(r.minJavaVersion)
            dos.writeInt(r.resourcePath?.let { poolIndex.getValue(it) } ?: -1)
            dos.writeInt(r.superName?.let { poolIndex.getValue(it) } ?: -1)
            writeStringSet(dos, r.interfaces, poolIndex)
            writeStringSet(dos, r.classAnnotations, poolIndex)
            writeStringSet(dos, r.fieldAnnotations, poolIndex)
            writeStringSet(dos, r.methodAnnotations, poolIndex)
        }
        dos.flush()
        return baos.toByteArray()
    }

    /** 将索引写入目标文件（自动创建父目录）。 */
    @Throws(IOException::class)
    fun writeTo(outputFile: File) {
        outputFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val bytes = toByteArray()
        FileOutputStream(outputFile).use { it.write(bytes) }
    }

    private fun scanDirectory(root: File, current: File, customResources: ResourceFilter?) {
        val children = current.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                scanDirectory(root, child, customResources)
                continue
            }
            val rel = root.toURI().relativize(child.toURI()).path
            if (rel.endsWith(".class")) {
                val mrVersion = extractMultiReleaseVersion(rel)
                if (mrVersion > 0) {
                    FileInputStream(child).use { addClass(readAllBytes(it), mrVersion, null) }
                } else if (!rel.startsWith("META-INF/")) {
                    FileInputStream(child).use { addClass(readAllBytes(it), 0, null) }
                }
            } else if (customResources != null && customResources.accept(rel)) {
                FileInputStream(child).use { addClass(readAllBytes(it), 0, rel) }
            }
        }
    }

    private class Collector(
        private val extraNoiseAnnoPrefixes: Set<String>,
        private val extraNoiseSuperPrefixes: Set<String>,
    ) : ClassVisitor(Opcodes.ASM9) {

        var className: String? = null
        var superName: String? = null
        val interfaces = TreeSet<String>()
        val classAnnotations = TreeSet<String>()
        val fieldAnnotations = TreeSet<String>()
        val methodAnnotations = TreeSet<String>()

        override fun visit(
            version: Int,
            access: Int,
            name: String,
            signature: String?,
            superName: String?,
            interfaces: Array<out String>?,
        ) {
            className = name.replace('/', '.')
            if (!superName.isNullOrEmpty()) {
                val sup = superName.replace('/', '.')
                if (!isNoiseSuperType(sup, extraNoiseSuperPrefixes)) {
                    this.superName = sup
                }
            }
            if (interfaces != null) {
                for (itf in interfaces) {
                    if (itf.isNotEmpty()) {
                        val dot = itf.replace('/', '.')
                        if (!isNoiseSuperType(dot, extraNoiseSuperPrefixes)) {
                            this.interfaces.add(dot)
                        }
                    }
                }
            }
        }

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
            val anno = descriptorToClassName(descriptor)
            if (anno != null && !isNoiseAnnotation(anno, extraNoiseAnnoPrefixes)) {
                classAnnotations.add(anno)
            }
            return null
        }

        override fun visitField(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            value: Any?,
        ): FieldVisitor {
            return object : FieldVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(desc: String, visible: Boolean): AnnotationVisitor? {
                    val anno = descriptorToClassName(desc)
                    if (anno != null && !isNoiseAnnotation(anno, extraNoiseAnnoPrefixes)) {
                        fieldAnnotations.add(anno)
                    }
                    return null
                }
            }
        }

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor {
            return object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(desc: String, visible: Boolean): AnnotationVisitor? {
                    val anno = descriptorToClassName(desc)
                    if (anno != null && !isNoiseAnnotation(anno, extraNoiseAnnoPrefixes)) {
                        methodAnnotations.add(anno)
                    }
                    return null
                }
            }
        }
    }

    companion object {

        /** 仅解析单个类字节码的头部元数据并构造 [ClassIndex.Entry]（忽略 `module-info` / `package-info`）。 */
        @JvmStatic
        @JvmOverloads
        fun inspectClass(
            bytecode: ByteArray,
            minJavaVersion: Int = 0,
            resourcePath: String? = null,
            extraNoiseAnnotationPrefixes: Set<String> = emptySet(),
            extraNoiseSuperTypePrefixes: Set<String> = emptySet(),
        ): ClassIndex.Entry? {
            if (bytecode.isEmpty()) {
                return null
            }
            val collector = Collector(extraNoiseAnnotationPrefixes, extraNoiseSuperTypePrefixes)
            ClassReader(bytecode).accept(collector, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            val className = collector.className ?: return null
            if (className == "module-info" || className == "package-info" || className.endsWith(".package-info")) {
                return null
            }
            return ClassIndex.Entry(
                className = className,
                minJavaVersion = minJavaVersion.coerceAtLeast(0),
                resourcePath = resourcePath?.takeIf { it.isNotEmpty() },
                superName = collector.superName,
                interfaces = Collections.unmodifiableSet(LinkedHashSet(collector.interfaces)),
                classAnnotations = Collections.unmodifiableSet(LinkedHashSet(collector.classAnnotations)),
                fieldAnnotations = Collections.unmodifiableSet(LinkedHashSet(collector.fieldAnnotations)),
                methodAnnotations = Collections.unmodifiableSet(LinkedHashSet(collector.methodAnnotations)),
            )
        }

        /** 便捷工具：扫描现有 JAR 并原地写入或更新指定路径的索引条目。 */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun appendToJar(
            jarFile: File,
            entryName: String,
            filter: ClassFilter = ClassFilter { true },
            extraNoiseAnnotationPrefixes: Set<String> = emptySet(),
            extraNoiseSuperTypePrefixes: Set<String> = emptySet(),
            customResources: ResourceFilter? = null,
        ) {
            val writer = ClassIndexWriter(filter, extraNoiseAnnotationPrefixes, extraNoiseSuperTypePrefixes)
            writer.addJar(jarFile, customResources)
            val indexBytes = writer.toByteArray()

            val tmp = File(jarFile.parentFile, "${jarFile.name}.idx.tmp")
            try {
                JarFile(jarFile).use { inJar ->
                    JarOutputStream(FileOutputStream(tmp)).use { jos ->
                        val entries = inJar.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (e.name == entryName) continue
                            val copy = JarEntry(e.name)
                            if (e.time != -1L) copy.time = e.time
                            jos.putNextEntry(copy)
                            if (!e.isDirectory) {
                                inJar.getInputStream(e).use { copyStream(it, jos) }
                            }
                            jos.closeEntry()
                        }
                        val idxEntry = JarEntry(entryName)
                        idxEntry.time = 0L
                        jos.putNextEntry(idxEntry)
                        jos.write(indexBytes)
                        jos.closeEntry()
                    }
                }
            } catch (ex: IOException) {
                tmp.delete()
                throw ex
            }
            Files.move(tmp.toPath(), jarFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        /** 解析 Multi-Release 条目路径（如 `META-INF/versions/17/foo/Bar.class`）的版本号，非 MR 返回 `0`。 */
        @JvmStatic
        fun extractMultiReleaseVersion(entryName: String): Int {
            if (!entryName.startsWith("META-INF/versions/")) return 0
            val start = "META-INF/versions/".length
            val slash = entryName.indexOf('/', start)
            if (slash <= start) return 0
            return entryName.substring(start, slash).toIntOrNull()?.takeIf { it > 0 } ?: 0
        }

        private fun isNoiseAnnotation(name: String, extraPrefixes: Set<String>): Boolean {
            if (name.startsWith("kotlin.") ||
                name.startsWith("org.jetbrains.annotations.") ||
                name.startsWith("org.intellij.lang.annotations.")
            ) {
                return true
            }
            for (prefix in extraPrefixes) {
                if (name.startsWith(prefix)) return true
            }
            return name == "java.lang.Deprecated" ||
                name == "java.lang.SuppressWarnings" ||
                name == "java.lang.Override" ||
                name == "java.lang.FunctionalInterface" ||
                name == "java.lang.SafeVarargs"
        }

        private fun isNoiseSuperType(name: String, extraPrefixes: Set<String>): Boolean {
            if (name == "java.lang.Object" ||
                name == "java.lang.Enum" ||
                name == "java.lang.Record" ||
                name.startsWith("kotlin.jvm.internal.") ||
                name.startsWith("kotlin.coroutines.jvm.internal.")
            ) {
                return true
            }
            for (prefix in extraPrefixes) {
                if (name.startsWith(prefix)) return true
            }
            return false
        }

        private fun descriptorToClassName(descriptor: String): String? {
            if (descriptor.isEmpty()) return null
            return try {
                Type.getType(descriptor).className
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun writeStringSet(dos: DataOutputStream, values: Set<String>, poolIndex: Map<String, Int>) {
            dos.writeShort(values.size)
            for (v in values) {
                dos.writeInt(poolIndex.getValue(v))
            }
        }

        private fun readAllBytes(input: InputStream): ByteArray {
            val baos = ByteArrayOutputStream(4096)
            copyStream(input, baos)
            return baos.toByteArray()
        }

        private fun copyStream(input: InputStream, out: OutputStream) {
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                out.write(buf, 0, n)
            }
        }
    }
}
