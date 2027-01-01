package org.tabooproject.reflex

import org.tabooproject.reflex.serializer.BinaryReader
import org.tabooproject.reflex.serializer.BinaryWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 可增量写入的延迟反序列化 [ReflexClass] 缓存：
 * - 命中已装载二进制切片时按需反序列化单个类并写入 [memory]；
 * - 未命中时通过 `loader` 解析并标记 [dirty]；
 * - [flushToBytes] 对未触碰的旧条目直接复用原始字节切片（零反序列化），只编码新增/覆盖条目；
 * - 头部或惰性条目损坏时清空底层快照并触发 [onCorrupt] 回调，不阻塞回退解析。
 */
class ReflexClassCache @JvmOverloads constructor(
    val classFinder: ClassAnalyser.ClassFinder? = null,
    val memory: ConcurrentHashMap<String, ReflexClass> = ConcurrentHashMap(),
    val onCorrupt: ((name: String?, cause: Throwable) -> Unit)? = null,
) {
    val dirty = AtomicBoolean(false)

    @Volatile
    var snapshot: Snapshot = EMPTY_SNAPSHOT

    class Snapshot(
        val bytes: ByteArray,
        val index: Map<String, IndexEntry>,
    )

    class IndexEntry(
        val name: String,
        val offset: Int,
        val size: Int,
    )

    /** 装载 `ReflexClassMap` 二进制字节（支持 V0 与 V1 惰性格式；损坏时清空快照并通知 [onCorrupt]）。 */
    fun load(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return try {
            val reader = BinaryReader(bytes)
            when (val version = reader.readInt()) {
                ReflexClassMap.VERSION_LEGACY -> {
                    repeat(reader.readInt()) {
                        val name = reader.readNullableString()!!
                        memory.putIfAbsent(name, ReflexClass.of(reader, classFinder))
                    }
                    true
                }
                ReflexClassMap.VERSION_LAZY -> {
                    val count = reader.readInt()
                    val map = LinkedHashMap<String, IndexEntry>(count)
                    repeat(count) {
                        val name = reader.readNullableString()!!
                        val offset = reader.readInt()
                        val size = reader.readInt()
                        if (offset < 0 || size < 0 || offset + size > bytes.size) {
                            throw IllegalArgumentException("Corrupt index entry '$name': offset=$offset, size=$size, total=${bytes.size}")
                        }
                        map[name] = IndexEntry(name, offset, size)
                    }
                    snapshot = Snapshot(bytes, map)
                    true
                }
                else -> throw IllegalArgumentException("Unsupported version: $version")
            }
        } catch (ex: Throwable) {
            snapshot = EMPTY_SNAPSHOT
            onCorrupt?.invoke(null, ex)
            false
        }
    }

    /** 按需读取或加载单个 [ReflexClass]：内存 → 惰性二进制切片 → [loader]。 */
    fun getOrLoad(name: String, loader: () -> ReflexClass?): ReflexClass? {
        memory[name]?.let { return it }
        readSnapshot(name)?.let { return memory.putIfAbsent(name, it) ?: it }
        val parsed = loader() ?: return null
        val prev = memory.putIfAbsent(name, parsed) ?: parsed
        if (prev === parsed) dirty.set(true)
        return prev
    }

    /** 若存在新增条目则增量编码为 V1 字节数组（未触碰的旧条目零反序列化直接拷原切片）并清除 [dirty]；否则返回 `null`。 */
    @Synchronized
    fun flushToBytes(): ByteArray? {
        if (!dirty.compareAndSet(true, false)) return null
        val current = snapshot
        val slices = LinkedHashMap<String, ByteArray>()
        for ((name, rc) in memory) {
            val w = BinaryWriter()
            w.writeObj(rc)
            slices[name] = w.toByteArray()
        }
        for ((name, entry) in current.index) {
            if (name !in slices) {
                slices[name] = current.bytes.copyOfRange(entry.offset, entry.offset + entry.size)
            }
        }
        if (slices.isEmpty()) return null
        val encoded = ReflexClassMap.encodeSlices(slices)
        load(encoded)
        return encoded
    }

    fun readSnapshot(name: String): ReflexClass? {
        val current = snapshot
        val entry = current.index[name] ?: return null
        return try {
            ReflexClass.of(BinaryReader(current.bytes, entry.offset), classFinder)
        } catch (ex: Throwable) {
            if (snapshot === current) snapshot = EMPTY_SNAPSHOT
            onCorrupt?.invoke(name, ex)
            null
        }
    }

    companion object {
        val EMPTY_SNAPSHOT = Snapshot(ByteArray(0), emptyMap())
    }
}
