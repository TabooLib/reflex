package org.tabooproject.reflex

import java.util.concurrent.ConcurrentHashMap

/**
 * @author 坏黑
 * @since 2022/1/24 9:27 PM
 */
@Suppress("UNCHECKED_CAST")
class LazyEnum(val source: LazyClass, val name: String) {

    val instance by lazy {
        allOf(source.instance as Class<Enum<*>>)[name]!!
    }

    override fun toString(): String {
        return "LazyEnum(source=$source, name='$name')"
    }

    companion object {

        /** 保留公开字段以维持 1.2.x 二进制兼容；实际缓存由 ClassValue 承载，避免跨加载器串染与卸载泄漏。 */
        val map = ConcurrentHashMap<String, Map<String, Enum<*>>>()

        @Volatile
        private var cache = newCache()

        private fun newCache() = object : ClassValue<Map<String, Enum<*>>>() {
            override fun computeValue(type: Class<*>): Map<String, Enum<*>> {
                val constants = type.enumConstants ?: return emptyMap()
                return constants.associateBy { (it as Enum<*>).name } as Map<String, Enum<*>>
            }
        }

        fun allOf(enumClass: Class<Enum<*>>): Map<String, Enum<*>> {
            return cache.get(enumClass)
        }

        fun clearCache() {
            cache = newCache()
            map.clear()
        }
    }
}