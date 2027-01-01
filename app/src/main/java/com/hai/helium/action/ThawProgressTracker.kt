package com.hai.helium.action

import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程内"正在解冻"的包跟踪。按包引用计数，多个来源重叠时不会提前清除。
 * 回调在内部锁内按发生顺序触发，监听方只应入队，不得阻塞。
 */
class ThawProgressTracker {

    /** 某一时刻的不可变快照。 */
    class Event(
        val seq: Long,
        val activePackages: Set<String>,
        /** 非空表示该包刚结束一次解冻。 */
        val finishedPackage: String?,
        val finishedOutcome: BatchThaw.ItemOutcome?,
    )

    fun interface Listener {
        fun onThawProgress(event: Event)
    }

    private val activeCounts = LinkedHashMap<String, Int>()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var seq = 0L

    fun markStarting(packages: Collection<String>?) {
        if (packages.isNullOrEmpty()) return
        synchronized(activeCounts) {
            for (pkg in packages) {
                activeCounts[pkg] = (activeCounts[pkg] ?: 0) + 1
            }
            publish(null, null)
        }
    }

    fun markStarting(pkg: String) {
        markStarting(listOf(pkg))
    }

    fun markFinished(pkg: String, outcome: BatchThaw.ItemOutcome?) {
        synchronized(activeCounts) {
            decrement(pkg)
            publish(pkg, outcome)
        }
    }

    /** 批次提前中止时，为尚未完成的目标各撤销一次计数。 */
    fun clearPackages(packages: Collection<String>?) {
        if (packages.isNullOrEmpty()) return
        synchronized(activeCounts) {
            for (pkg in packages) {
                decrement(pkg)
            }
            publish(null, null)
        }
    }

    fun activePackages(): Set<String> = synchronized(activeCounts) { snapshot() }

    /** 订阅时立即收到一次当前状态。 */
    fun observe(listener: Listener): AutoCloseable {
        synchronized(activeCounts) {
            listeners.add(listener)
            listener.onThawProgress(Event(seq, snapshot(), null, null))
        }
        return AutoCloseable { listeners.remove(listener) }
    }

    private fun snapshot(): Set<String> =
        Collections.unmodifiableSet(LinkedHashSet(activeCounts.keys))

    private fun decrement(pkg: String) {
        val current = activeCounts[pkg] ?: return
        if (current > 1) {
            activeCounts[pkg] = current - 1
        } else {
            activeCounts.remove(pkg)
        }
    }

    private fun publish(finishedPackage: String?, outcome: BatchThaw.ItemOutcome?) {
        val event = Event(++seq, snapshot(), finishedPackage, outcome)
        for (listener in listeners) {
            listener.onThawProgress(event)
        }
    }
}
