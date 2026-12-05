package org.tabooproject.reflex.index

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.jar.JarFile

/**
 * 编译期产出的不可变通用类索引：
 * 零 ASM / 零反射依赖，按注解（类/字段/方法三级倒排）与继承/接口图提供 O(1) 类发现，
 * 同时原生支持 Multi-Release JAR 版本仲裁与自定义字节码资源条目定位。
 */
class ClassIndex private constructor(entriesMap: Map<String, Entry>) {

    /** 单条已按运行期 JVM 主版本仲裁选定的类索引条目。 */
    data class Entry(
        /** 二进制全限定类名（点分格式，例如 `com.example.MyListener`）。 */
        val className: String,
        /** 最低要求 JVM 主版本号（基础类为 `0`，MR-JAR 条目为 `9`/`17` 等）。 */
        val minJavaVersion: Int,
        /** 自定义资源路径（如打包为 `.bin` 的类字节码）；标准 `.class` 为 `null`。 */
        val resourcePath: String?,
        /** 直接父类二进制类名（`java.lang.Object` 或接口为 `null`）。 */
        val superName: String?,
        /** 直接实现的接口二进制类名集合（不可变）。 */
        val interfaces: Set<String>,
        /** 类级注解二进制类名集合（不可变）。 */
        val classAnnotations: Set<String>,
        /** 字段级注解二进制类名集合（不可变）。 */
        val fieldAnnotations: Set<String>,
        /** 方法级注解二进制类名集合（不可变）。 */
        val methodAnnotations: Set<String>,
    ) {

        /** 返回该类字节码在 JAR 中的精确条目路径（兼容基础 `.class`、MR-JAR 与自定义资源路径）。 */
        fun jarEntryPath(): String {
            if (!resourcePath.isNullOrEmpty()) {
                return resourcePath
            }
            val base = className.replace('.', '/') + ".class"
            return if (minJavaVersion > 0) "META-INF/versions/$minJavaVersion/$base" else base
        }

        /** 是否携带至少一项可索引元数据（非噪声父类/接口、任意位置注解或自定义资源路径）。 */
        fun hasMetadata(): Boolean =
            !resourcePath.isNullOrEmpty() ||
                superName != null ||
                interfaces.isNotEmpty() ||
                classAnnotations.isNotEmpty() ||
                fieldAnnotations.isNotEmpty() ||
                methodAnnotations.isNotEmpty()
    }

    private val entries: Map<String, Entry> = Collections.unmodifiableMap(LinkedHashMap(entriesMap))
    private val classAnnoIndex: Map<String, Set<String>>
    private val fieldAnnoIndex: Map<String, Set<String>>
    private val methodAnnoIndex: Map<String, Set<String>>
    private val anyAnnoIndex: Map<String, Set<String>>
    private val directSubTypeIndex: Map<String, Set<String>>

    init {
        val clsAnnos = HashMap<String, LinkedHashSet<String>>()
        val fldAnnos = HashMap<String, LinkedHashSet<String>>()
        val mtdAnnos = HashMap<String, LinkedHashSet<String>>()
        val anyAnnos = HashMap<String, LinkedHashSet<String>>()
        val subTypes = HashMap<String, LinkedHashSet<String>>()

        for (e in entries.values) {
            for (a in e.classAnnotations) {
                clsAnnos.getOrPut(a) { LinkedHashSet() }.add(e.className)
                anyAnnos.getOrPut(a) { LinkedHashSet() }.add(e.className)
            }
            for (a in e.fieldAnnotations) {
                fldAnnos.getOrPut(a) { LinkedHashSet() }.add(e.className)
                anyAnnos.getOrPut(a) { LinkedHashSet() }.add(e.className)
            }
            for (a in e.methodAnnotations) {
                mtdAnnos.getOrPut(a) { LinkedHashSet() }.add(e.className)
                anyAnnos.getOrPut(a) { LinkedHashSet() }.add(e.className)
            }
            if (e.superName != null) {
                subTypes.getOrPut(e.superName) { LinkedHashSet() }.add(e.className)
            }
            for (itf in e.interfaces) {
                subTypes.getOrPut(itf) { LinkedHashSet() }.add(e.className)
            }
        }
        classAnnoIndex = freezeIndex(clsAnnos)
        fieldAnnoIndex = freezeIndex(fldAnnos)
        methodAnnoIndex = freezeIndex(mtdAnnos)
        anyAnnoIndex = freezeIndex(anyAnnos)
        directSubTypeIndex = freezeIndex(subTypes)
    }

    /** 索引中包含的全部候选类名集合（保持插入顺序，不可变）。 */
    val allClassNames: Set<String>
        get() = entries.keys

    /** 索引内条目总数。 */
    val size: Int
        get() = entries.size

    /** 索引是否为空。 */
    fun isEmpty(): Boolean = entries.isEmpty()

    /** 返回指定类名的索引条目，不存在时返回 `null`。 */
    fun entryOf(className: String): Entry? = entries[className]

    /** 判断指定类名是否在索引中。 */
    operator fun contains(className: String): Boolean = entries.containsKey(className)

    /** 查询带有指定类级注解的全部类名。 */
    fun classesWithClassAnnotation(annotationName: String): Set<String> =
        classAnnoIndex[annotationName] ?: emptySet()

    /** 查询带有指定字段级注解的全部类名。 */
    fun classesWithFieldAnnotation(annotationName: String): Set<String> =
        fieldAnnoIndex[annotationName] ?: emptySet()

    /** 查询带有指定方法级注解的全部类名。 */
    fun classesWithMethodAnnotation(annotationName: String): Set<String> =
        methodAnnoIndex[annotationName] ?: emptySet()

    /** 查询在类、字段或方法任意位置带有指定注解的全部类名。 */
    fun classesWithAnnotation(annotationName: String): Set<String> =
        anyAnnoIndex[annotationName] ?: emptySet()

    /** 查询直接继承或直接实现指定超类型（类或接口）的全部类名。 */
    fun directSubTypesOf(superTypeName: String): Set<String> =
        directSubTypeIndex[superTypeName] ?: emptySet()

    /** 查询直接或间接继承/实现指定超类型的全部类名（BFS 传递闭包）。 */
    fun subTypesOf(superTypeName: String): Set<String> {
        val direct = directSubTypeIndex[superTypeName]
        if (direct.isNullOrEmpty()) {
            return emptySet()
        }
        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque<String>(direct)
        while (queue.isNotEmpty()) {
            val cur = queue.poll()
            if (visited.add(cur)) {
                val children = directSubTypeIndex[cur]
                if (!children.isNullOrEmpty()) {
                    queue.addAll(children)
                }
            }
        }
        return Collections.unmodifiableSet(visited)
    }

    companion object {

        /** 索引二进制魔数（ASCII `"RIDX"`）。 */
        const val MAGIC: Int = 0x52494458

        /** 当前二进制协议版本号。 */
        const val FORMAT_VERSION: Int = 1

        /** 空索引单例。 */
        @JvmField
        val EMPTY: ClassIndex = ClassIndex(emptyMap())

        /** 解析当前运行 JVM 的主版本号（兼容 JDK 8~25）。 */
        @JvmStatic
        fun currentJvmMajorVersion(): Int {
            val spec = System.getProperty("java.specification.version") ?: return 8
            return if (spec.startsWith("1.")) {
                spec.substring(2).substringBefore('.').toIntOrNull() ?: 8
            } else {
                spec.substringBefore('.').toIntOrNull() ?: 8
            }
        }

        /** 从字节数组反序列化索引，并按指定 JVM 主版本仲裁 Multi-Release 条目。 */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun read(bytes: ByteArray, runtimeJvmMajor: Int = currentJvmMajorVersion()): ClassIndex {
            return read(ByteArrayInputStream(bytes), runtimeJvmMajor)
        }

        /** 从输入流反序列化索引，并按指定 JVM 主版本仲裁 Multi-Release 条目。 */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun read(input: InputStream, runtimeJvmMajor: Int = currentJvmMajorVersion()): ClassIndex {
            val dis = if (input is DataInputStream) input else DataInputStream(BufferedInputStream(input))
            val magic = dis.readInt()
            if (magic != MAGIC) {
                throw IOException("Invalid Reflex class index magic: 0x${Integer.toHexString(magic)}")
            }
            val version = dis.readUnsignedShort()
            if (version != FORMAT_VERSION) {
                throw IOException("Unsupported Reflex class index format version: $version")
            }
            val stringCount = dis.readInt()
            if (stringCount < 0) {
                throw IOException("Negative string pool size: $stringCount")
            }
            val pool = Array(stringCount) { dis.readUTF() }
            val entryCount = dis.readInt()
            if (entryCount < 0) {
                throw IOException("Negative entry count: $entryCount")
            }
            if (entryCount == 0) {
                return EMPTY
            }
            val selected = LinkedHashMap<String, Entry>(entryCount)
            for (i in 0 until entryCount) {
                val className = readString(pool, dis.readInt())
                val minJava = dis.readUnsignedShort()
                val resourcePath = readNullableString(pool, dis.readInt())
                val superName = readNullableString(pool, dis.readInt())
                val interfaces = readStringSet(pool, dis)
                val classAnnos = readStringSet(pool, dis)
                val fieldAnnos = readStringSet(pool, dis)
                val methodAnnos = readStringSet(pool, dis)
                if (minJava > runtimeJvmMajor) {
                    continue
                }
                val prev = selected[className]
                if (prev == null || minJava >= prev.minJavaVersion) {
                    selected[className] = Entry(
                        className = className,
                        minJavaVersion = minJava,
                        resourcePath = resourcePath,
                        superName = superName,
                        interfaces = interfaces,
                        classAnnotations = classAnnos,
                        fieldAnnotations = fieldAnnos,
                        methodAnnotations = methodAnnos,
                    )
                }
            }
            return if (selected.isEmpty()) EMPTY else ClassIndex(selected)
        }

        /** 从指定 JAR 读取指定路径的索引条目；不存在时返回 `null`。 */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun readFromJar(jarFile: File?, entryName: String, runtimeJvmMajor: Int = currentJvmMajorVersion()): ClassIndex? {
            if (jarFile == null || !jarFile.isFile) {
                return null
            }
            JarFile(jarFile).use { jf ->
                val entry = jf.getJarEntry(entryName) ?: return null
                jf.getInputStream(entry).use { input ->
                    return read(input, runtimeJvmMajor)
                }
            }
        }

        /** 从指定 ClassLoader 读取并合并全部同名索引资源。 */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun readAllFromClassLoader(
            loader: ClassLoader?,
            entryName: String,
            runtimeJvmMajor: Int = currentJvmMajorVersion(),
        ): ClassIndex {
            if (loader == null) {
                return EMPTY
            }
            val merged = LinkedHashMap<String, Entry>()
            val seenUrls = HashSet<String>()
            val urls = loader.getResources(entryName)
            while (urls.hasMoreElements()) {
                val url = urls.nextElement()
                if (!seenUrls.add(url.toExternalForm())) {
                    continue
                }
                val conn = url.openConnection()
                conn.useCaches = false
                conn.getInputStream().use { input ->
                    val part = read(input, runtimeJvmMajor)
                    mergeInto(merged, part)
                }
            }
            return if (merged.isEmpty()) EMPTY else ClassIndex(merged)
        }

        /** 合并两个索引（同名类保留较高 `minJavaVersion`，版本相同时后者覆盖前者）。 */
        @JvmStatic
        fun merge(first: ClassIndex?, second: ClassIndex?): ClassIndex {
            if (first == null || first.isEmpty()) {
                return second ?: EMPTY
            }
            if (second == null || second.isEmpty()) {
                return first
            }
            val merged = LinkedHashMap<String, Entry>(first.entries.size + second.entries.size)
            mergeInto(merged, first)
            mergeInto(merged, second)
            return ClassIndex(merged)
        }

        /** 合并多个索引。 */
        @JvmStatic
        fun merge(indexes: Collection<ClassIndex>): ClassIndex {
            if (indexes.isEmpty()) {
                return EMPTY
            }
            val merged = LinkedHashMap<String, Entry>()
            for (idx in indexes) {
                if (!idx.isEmpty()) {
                    mergeInto(merged, idx)
                }
            }
            return if (merged.isEmpty()) EMPTY else ClassIndex(merged)
        }

        private fun mergeInto(target: MutableMap<String, Entry>, source: ClassIndex) {
            for (e in source.entries.values) {
                val prev = target[e.className]
                if (prev == null || e.minJavaVersion >= prev.minJavaVersion) {
                    target[e.className] = e
                }
            }
        }

        private fun freezeIndex(raw: Map<String, LinkedHashSet<String>>): Map<String, Set<String>> {
            if (raw.isEmpty()) {
                return emptyMap()
            }
            val frozen = HashMap<String, Set<String>>(raw.size * 2)
            for ((k, v) in raw) {
                frozen[k] = Collections.unmodifiableSet(v)
            }
            return Collections.unmodifiableMap(frozen)
        }

        private fun readString(pool: Array<String>, id: Int): String {
            if (id < 0 || id >= pool.size) {
                throw IOException("Invalid string pool index: $id")
            }
            return pool[id]
        }

        private fun readNullableString(pool: Array<String>, id: Int): String? {
            return if (id == -1) null else readString(pool, id)
        }

        private fun readStringSet(pool: Array<String>, dis: DataInputStream): Set<String> {
            val count = dis.readUnsignedShort()
            if (count == 0) {
                return emptySet()
            }
            val set = LinkedHashSet<String>(count * 2)
            for (i in 0 until count) {
                set.add(readString(pool, dis.readInt()))
            }
            return Collections.unmodifiableSet(set)
        }
    }
}
