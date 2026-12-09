package org.tabooproject.reflex

import org.tabooproject.reflex.serializer.BinaryReader
import org.tabooproject.reflex.serializer.BinarySerializable
import org.tabooproject.reflex.serializer.BinaryWriter
import java.io.DataOutputStream
import java.io.File
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.ref.Reference
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.net.URI
import java.net.URL
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import java.util.regex.Pattern

/**
 * 一个懒加载的类
 *
 * @property source 类地址，可能是 "." 也可能是 "/"，不确定
 * @property dimensions 数组维度
 * @property isPrimitive 是否为基本类型
 * @property isInstant 是否已经实例化（是否已经加载，此时 classFinder 必定为空，getter 直接返回类本身）
 * @property classGetter 获取 Class 对象，通常是 forName 的包装
 */
open class LazyClass internal constructor(
    source: String,
    val dimensions: Int,
    val isInstant: Boolean,
    val isPrimitive: Boolean,
    val classGetter: Supplier<Class<*>?>,
    val name: String = source.replace('/', '.'),
    val simpleName: String = name.substringAfterLast('.'),
) : BinarySerializable {

    /**
     * 是否为数组类型
     * dimensions > 0 时为 true
     */
    val isArray: Boolean
        get() = dimensions > 0

    private val instanceLazy = lazy {
        if (isArray) {
            // 递归创建多维数组
            fun createArray(componentType: Class<*>, dim: Int): Class<*> {
                return if (dim <= 0) {
                    componentType
                } else {
                    createArray(java.lang.reflect.Array.newInstance(componentType, 0).javaClass, dim - 1)
                }
            }
            createArray(classGetter.get()!!, dimensions)
        } else {
            classGetter.get()
        }
    }

    /**
     * 类的实例
     * 如果是数组类型，则创建一个多维数组实例
     * 例如：
     * dimensions = 1 时创建 new Type[0]
     * dimensions = 2 时创建 new Type[0][0]
     * dimensions = 3 时创建 new Type[0][0][0]
     */
    val instance: Class<*>?
        get() = instanceLazy.value

    /**
     * 构造期绑定的 [ClassAnalyser.ClassFinder]（存在时驱逐无需再反射扫描匿名 [classGetter] lambda）。
     */
    @Volatile
    internal var ownerFinder: ClassAnalyser.ClassFinder? = null

    /**
     * 判断当前 LazyClass 是否引用或捕获了目标类加载器（绝不触发未初始化的类加载）。
     */
    fun referencesAnyLoader(targetLoaders: Set<ClassLoader>): Boolean {
        if (targetLoaders.isEmpty()) return false
        return referencesAnyLoader(EvictContext(targetLoaders))
    }

    /**
     * 使用共享 [EvictContext] 判断当前 LazyClass 是否引用或捕获了目标类加载器。
     */
    fun referencesAnyLoader(ctx: EvictContext): Boolean {
        if (isPrimitive) return false
        if (resolvedInstanceReferencesAnyLoader(ctx.targetLoaders)) {
            return true
        }
        if (isInstant) {
            val cls = classGetter.get()
            return cls != null && cls.classLoader in ctx.targetLoaders
        }
        val finder = ownerFinder
        if (finder != null) {
            return ctx.matches(finder)
        }
        return ctx.matches(classGetter)
    }

    internal fun resolvedInstanceReferencesAnyLoader(targetLoaders: Set<ClassLoader>): Boolean {
        if (!instanceLazy.isInitialized()) return false
        val cls = instanceLazy.value ?: return false
        return cls.classLoader in targetLoaders
    }

    /**
     * 此类是否存在
     * 此方法会尝试加载类，如果加载失败，则返回 false
     */
    val isExist by lazy {
        try {
            instance
            true
        } catch (e: ClassNotFoundException) {
            false
        }
    }

    /**
     * 抛出一个找不到类的异常
     */
    fun notfound(): Nothing = throw ClassNotFoundException("Class not found: $name")

    override fun toString(): String {
        return "LazyClass($name,dim=$dimensions)"
    }

    override fun writeTo(writer: BinaryWriter) {
        writer.writeInt(1) // 1：表示 LazyClass
        writer.writeNullableString(name)
        writer.writeNullableString(simpleName)
        writer.writeInt(dimensions)
        writer.writeBoolean(isInstant)
        writer.writeBoolean(isPrimitive)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LazyClass) return false
        if (dimensions != other.dimensions) return false
        if (name != other.name) return false
        return true
    }

    override fun hashCode(): Int {
        var result = dimensions
        result = 31 * result + name.hashCode()
        return result
    }

    companion object {

        private data class StringCacheKey(val source: String, val dimensions: Int, val isPrimitive: Boolean, val finder: IdentityKey<ClassAnalyser.ClassFinder>)
        private data class SupplierCacheKey(val source: String, val dimensions: Int, val isPrimitive: Boolean, val getter: IdentityKey<Supplier<Class<*>?>>)

        /**
         * 反序列化缓存 key。
         * 包含 classFinder 身份，避免不同类加载器下同名类串用（跨插件场景）。
         * finder 通常为长生命周期单例（每个插件的类加载器对应一个），不会被回收。
         */
        private data class DeserializeCacheKey(
            val name: String,
            val simpleName: String,
            val dimensions: Int,
            val isInstant: Boolean,
            val isPrimitive: Boolean,
            val finder: IdentityKey<ClassAnalyser.ClassFinder>,
        )

        /** 按 Class 身份由 JVM ClassValue 持有，卸载 ClassLoader 时零强引用自动 GC。 */
        @Volatile
        private var classCache = newClassCache()

        private fun newClassCache() = object : ClassValue<ConcurrentHashMap<Int, LazyClass>>() {
            override fun computeValue(type: Class<*>): ConcurrentHashMap<Int, LazyClass> = ConcurrentHashMap()
        }

        private val stringCache = WeakCache<StringCacheKey, LazyClass>()
        private val supplierCache = WeakCache<SupplierCacheKey, LazyClass>()

        /** 基本类型签名专用缓存（按 descriptor + dimensions 复用，绝不污染 supplierCache，且属于引导类加载器无需 evict）。 */
        private val primitiveSuppliers: Map<Char, Supplier<Class<*>?>> = mapOf(
            'B' to Supplier { java.lang.Byte.TYPE },
            'C' to Supplier { Character.TYPE },
            'D' to Supplier { java.lang.Double.TYPE },
            'F' to Supplier { java.lang.Float.TYPE },
            'I' to Supplier { Integer.TYPE },
            'J' to Supplier { java.lang.Long.TYPE },
            'S' to Supplier { java.lang.Short.TYPE },
            'V' to Supplier { Void.TYPE },
            'Z' to Supplier { java.lang.Boolean.TYPE },
        )
        private val primitiveCache = ConcurrentHashMap<Long, LazyClass>()

        /**
         * 反序列化专用缓存（type 1，无注解的 LazyClass）
         * 同一个类名在反序列化时只创建一个实例，避免大量重复对象。
         * 使用弱引用 + 惰性清理：反序列化去重仅在缓存存活期内生效，
         * 失效条目会被自动清理，避免类名/类型对象无限累积。
         */
        private val deserializeCache = WeakCache<DeserializeCacheKey, LazyClass>()

        /**
         * 反序列化专用缓存（type 2，注解为空的 LazyAnnotatedClass）
         * 大多数方法参数没有注解，annotations 为空时与 LazyClass 行为一致，可安全去重。
         * 使用弱引用 + 惰性清理，理由同上。
         */
        private val deserializeAnnotatedCache = WeakCache<DeserializeCacheKey, LazyAnnotatedClass>()

        /**
         * 创建一个 LazyClass 实例
         *
         * @param clazz 类对象
         * @return LazyClass 实例
         */
        fun of(clazz: Class<*>, dimensions: Int = clazz.getArrayDimensions()): LazyClass {
            return classCache.get(clazz).computeIfAbsent(dimensions) {
                LazyClass(clazz.name, dimensions, isInstant = true, clazz.isPrimitive, { clazz })
            }
        }

        /**
         * 创建一个 LazyClass 实例
         *
         * @param source 类名
         * @param classFinder 类查找器
         * @return LazyClass 实例
         */
        fun of(source: String, dimensions: Int = 0, isPrimitive: Boolean = false, classFinder: ClassAnalyser.ClassFinder?): LazyClass {
            val finder = classFinder ?: ClassAnalyser.ClassFinder.default
            val key = StringCacheKey(source, dimensions, isPrimitive, IdentityKey(finder))
            return stringCache.computeIfAbsent(key) {
                LazyClass(source, dimensions, isInstant = false, isPrimitive, { finder.findClass(source.replace('/', '.')) }).apply {
                    ownerFinder = finder
                }
            }
        }

        /**
         * 返回基本类型描述符（B/C/D/F/I/J/S/V/Z）对应的静态复用 [LazyClass]。
         * 避免签名解析时为每个基本类型分配新匿名 lambda 并污染 [supplierCache]。
         */
        internal fun ofPrimitive(descriptor: Char, dimensions: Int = 0): LazyClass {
            val key = (descriptor.code.toLong() shl 32) or (dimensions.toLong() and 0xFFFFFFFFL)
            return primitiveCache.computeIfAbsent(key) {
                val supplier: Supplier<Class<*>?> = primitiveSuppliers[descriptor] ?: Supplier { Reflection.getPrimitiveType(descriptor) }
                LazyClass(descriptor.toString(), dimensions, isInstant = false, isPrimitive = true, classGetter = supplier)
            }
        }

        /**
         * 创建一个 LazyClass 实例
         *
         * @param source 类名
         * @param getter 类获取器
         * @return LazyClass 实例
         */
        fun of(source: String, dimensions: Int = 0, isPrimitive: Boolean = false, getter: Supplier<Class<*>?>): LazyClass {
            val key = SupplierCacheKey(source, dimensions, isPrimitive, IdentityKey(getter))
            return supplierCache.computeIfAbsent(key) {
                LazyClass(source, dimensions, isInstant = false, isPrimitive, classGetter = getter)
            }
        }

        /**
         * 从 BinaryReader 中读取一个 LazyClass 实例
         *
         * type 1（LazyClass，无注解）走反序列化缓存，同一类名只创建一个实例
         * type 2（LazyAnnotatedClass，有注解）不走缓存，因为同一类名在不同参数位置可能有不同注解
         */
        fun of(reader: BinaryReader, classFinder: ClassAnalyser.ClassFinder?): LazyClass {
            val type = reader.readInt()
            val name = reader.readNullableString()!!
            val simpleName = reader.readNullableString()!!
            val dimensions = reader.readInt()
            val isInstant = reader.readBoolean()
            val isPrimitive = reader.readBoolean()
            val finder = classFinder ?: ClassAnalyser.ClassFinder.default
            val classGetter = Supplier { if (isPrimitive) Reflection.getPrimitiveType(name[0]) else finder.findClass(name) }
            when (type) {
                1 -> {
                    // type 1 无额外数据，缓存命中时 reader 位置已正确，零跳过开销
                    val key = DeserializeCacheKey(name, simpleName, dimensions, isInstant, isPrimitive, IdentityKey(finder))
                    return deserializeCache.computeIfAbsent(key) {
                        LazyClass(name, dimensions, isInstant, isPrimitive, classGetter, name, simpleName).apply {
                            ownerFinder = finder
                        }
                    }
                }
                2 -> {
                    // type 2 有额外的 annotations 列表，需要读取以推进 reader
                    val annotations = reader.readAnnotationList(classFinder)
                    // 注解为空时与 LazyClass 行为一致，可安全按类名去重
                    if (annotations.isEmpty()) {
                        val key = DeserializeCacheKey(name, simpleName, dimensions, isInstant, isPrimitive, IdentityKey(finder))
                        return deserializeAnnotatedCache.computeIfAbsent(key) {
                            LazyAnnotatedClass(name, dimensions, isInstant, isPrimitive, classGetter, emptyList(), name, simpleName).apply {
                                ownerFinder = finder
                            }
                        }
                    }
                    // 注解非空时不去重，因为同一类名在不同参数位置可能有不同注解
                    return LazyAnnotatedClass(name, dimensions, isInstant, isPrimitive, classGetter, annotations, name, simpleName).apply {
                        ownerFinder = finder
                    }
                }
                else -> {
                    error("Unknown type: $type")
                }
            }
        }

        fun writeTo(clazz: Class<*>, output: DataOutputStream) {
            // 名字
            val name = clazz.name
            output.writeInt(name.length)
            output.write(name.toByteArray(), 0, name.length)
            // 简单名
            val simpleName = clazz.simpleName
            output.writeInt(simpleName.length)
            output.write(simpleName.toByteArray(), 0, simpleName.length)
            // 类信息
            output.writeInt(clazz.getArrayDimensions())
            output.writeBoolean(true)
            output.writeBoolean(clazz.isPrimitive)
        }

        /**
         * 清空反序列化去重缓存。
         * 供 [Reflex.clearCaches] 调用，释放不再被引用的 LazyClass/LazyAnnotatedClass。
         */
        fun clearDeserializeCaches() {
            deserializeCache.clear()
            deserializeAnnotatedCache.clear()
        }

        fun clearCaches() {
            classCache = newClassCache()
            stringCache.clear()
            supplierCache.clear()
            clearDeserializeCaches()
        }

        /**
         * 精确驱逐引用或捕获了指定类加载器的 LazyClass 缓存条目。
         */
        fun evict(classLoaders: Set<ClassLoader>) {
            if (classLoaders.isEmpty()) return
            evict(EvictContext(classLoaders))
        }

        /**
         * 使用共享 [EvictContext] 精确驱逐缓存条目，避免对共享 [ClassAnalyser.ClassFinder] 重复扫描。
         */
        fun evict(ctx: EvictContext) {
            if (ctx.targetLoaders.isEmpty()) return
            ClassAnalyser.ClassFinder.evict(ctx.targetLoaders)
            stringCache.removeIf { k, v ->
                ctx.matches(k.finder.value) || v?.resolvedInstanceReferencesAnyLoader(ctx.targetLoaders) == true
            }
            supplierCache.removeIf { k, v ->
                ctx.matches(k.getter.value) || v?.resolvedInstanceReferencesAnyLoader(ctx.targetLoaders) == true
            }
            deserializeCache.removeIf { k, v ->
                ctx.matches(k.finder.value) || v?.resolvedInstanceReferencesAnyLoader(ctx.targetLoaders) == true
            }
            deserializeAnnotatedCache.removeIf { k, v ->
                ctx.matches(k.finder.value) || v?.resolvedInstanceReferencesAnyLoader(ctx.targetLoaders) == true
            }
        }

        internal fun objectReferencesAnyLoader(obj: Any?, targetLoaders: Set<ClassLoader>, depth: Int = 0): Boolean {
            if (targetLoaders.isEmpty()) return false
            return EvictContext(targetLoaders).matches(obj, depth)
        }

        /** JDK 9+ 无异常授权句柄；JDK 8 回退 setAccessible(true)。 */
        private val trySetAccessibleHandle: MethodHandle? = try {
            MethodHandles.publicLookup().findVirtual(
                AccessibleObject::class.java,
                "trySetAccessible",
                MethodType.methodType(Boolean::class.javaPrimitiveType)
            )
        } catch (_: Throwable) {
            null
        }

        private fun tryMakeAccessible(field: Field): Boolean {
            val handle = trySetAccessibleHandle
            if (handle != null) {
                return try {
                    handle.invoke(field) as Boolean
                } catch (_: Throwable) {
                    false
                }
            }
            return try {
                field.isAccessible = true
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun isImmutableLeafType(type: Class<*>): Boolean {
            return type == String::class.java ||
                type == java.lang.Boolean::class.java ||
                type == java.lang.Character::class.java ||
                Number::class.java.isAssignableFrom(type) ||
                type.isEnum ||
                type == File::class.java ||
                type == URL::class.java ||
                type == URI::class.java ||
                type == UUID::class.java ||
                type == Pattern::class.java
        }

        /**
         * 每个类仅收集并授权一次可扫描实例字段（随 ClassLoader 卸载自动 GC）：
         * - 遇 Bootstrap ClassLoader 加载的 JDK 内部类立即停止向上遍历，避免无意义探测 JDK 私有字段；
         * - 预过滤 static / primitive / 不可变值类型字段；
         * - 经 [trySetAccessibleHandle] 零异常授权，杜绝 JDK 17/21 模块隔离下 InaccessibleObjectException 堆栈风暴。
         */
        internal val inspectableFieldsCache = object : ClassValue<Array<Field>>() {
            override fun computeValue(type: Class<*>): Array<Field> {
                val result = ArrayList<Field>()
                var c: Class<*>? = type
                while (c != null && c != Any::class.java && c.classLoader != null) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive || isImmutableLeafType(f.type)) continue
                        if (tryMakeAccessible(f)) {
                            result.add(f)
                        }
                    }
                    c = c.superclass
                }
                return result.toTypedArray()
            }
        }

        private class IdentityKey<T : Any>(val value: T) {

            override fun equals(other: Any?): Boolean {
                return other is IdentityKey<*> && value === other.value
            }

            override fun hashCode(): Int {
                return System.identityHashCode(value)
            }
        }
    }

    /**
     * 单次驱逐会话上下文：在全部缓存表之间共享深度感知记忆化结果，
     * 确保共享的 [ClassAnalyser.ClassFinder] / lambda / 包装对象最多扫描一次。
     */
    @Internal
    class EvictContext(val targetLoaders: Set<ClassLoader>) {

        // -1: 已确认命中；-2: 当前调用栈正在访问（防环路）；>=0: 已确认未命中时的最小扫描深度
        private val memo = IdentityHashMap<Any, Byte>()

        fun matches(obj: Any?, depth: Int = 0): Boolean {
            if (obj == null || depth > MAX_DEPTH) return false
            if (obj is ClassLoader) return obj in targetLoaders
            if (obj is Class<*>) return obj.classLoader in targetLoaders
            if (obj is ClassAnalyser.ClassLoaderBound) {
                val cl = obj.boundClassLoader
                return cl != null && cl in targetLoaders
            }
            if (obj is String || obj is Number || obj is Boolean || obj is Char || obj is Enum<*>) return false
            val clazz = obj.javaClass
            if (clazz.classLoader in targetLoaders) return true

            val cached = memo[obj]
            if (cached != null) {
                if (cached == STATE_TRUE) return true
                if (cached == STATE_VISITING) return false
                if (depth >= cached.toInt()) return false
            }

            // 常见 JDK 包装容器走公开 API 直读，避免反射触碰 JDK 私有字段
            if (obj is Reference<*>) {
                memo[obj] = STATE_VISITING
                val hit = matches(obj.get(), depth + 1)
                memo[obj] = if (hit) STATE_TRUE else depth.toByte()
                return hit
            }
            if (obj is AtomicReference<*>) {
                memo[obj] = STATE_VISITING
                val hit = matches(obj.get(), depth + 1)
                memo[obj] = if (hit) STATE_TRUE else depth.toByte()
                return hit
            }
            if (obj is Array<*>) {
                memo[obj] = STATE_VISITING
                var hit = false
                for (el in obj) {
                    if (el != null && matches(el, depth + 1)) {
                        hit = true
                        break
                    }
                }
                memo[obj] = if (hit) STATE_TRUE else depth.toByte()
                return hit
            }
            // Bootstrap ClassLoader 加载的 JDK 内部类不递归反射私有字段
            if (clazz.classLoader == null) {
                memo[obj] = 0
                return false
            }

            memo[obj] = STATE_VISITING
            var hit = false
            val fields = inspectableFieldsCache.get(clazz)
            for (f in fields) {
                val fv = try {
                    f.get(obj)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (fv !== obj && matches(fv, depth + 1)) {
                    hit = true
                    break
                }
            }
            memo[obj] = if (hit) STATE_TRUE else depth.toByte()
            return hit
        }

        companion object {
            private const val MAX_DEPTH = 3
            private const val STATE_TRUE: Byte = -1
            private const val STATE_VISITING: Byte = -2
        }
    }
}
