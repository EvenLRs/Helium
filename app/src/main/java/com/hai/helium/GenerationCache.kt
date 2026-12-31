package com.hai.helium

/**
 * 带失效代次的 LRU。代次校验与写入在同一把锁内，
 * 失效之后完成的旧任务无法把结果写回缓存。
 */
internal class GenerationCache<V : Any>(private val capacity: Int) {
    private val entries = object : LinkedHashMap<String, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>): Boolean = size > capacity
    }
    private var epoch = 0L

    @Synchronized
    fun epoch(): Long = epoch

    @Synchronized
    fun get(key: String): V? = entries[key]

    @Synchronized
    fun putIfCurrent(key: String, value: V, startedEpoch: Long): Boolean {
        if (startedEpoch != epoch) return false
        entries[key] = value
        return true
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)
        epoch++
    }

    @Synchronized
    fun clear() {
        entries.clear()
        epoch++
    }

    @Synchronized
    fun size(): Int = entries.size
}
