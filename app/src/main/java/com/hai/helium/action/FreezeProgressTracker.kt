package com.hai.helium.action

import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程内"正在冻结"的包跟踪。按包计数，多个来源重叠时不会提前清除。
 * 回调在内部锁内按发生顺序触发，监听方只应入队，不得阻塞。
 */
class FreezeProgressTracker {

    /** 某一时刻的不可变快照。 */
    class Event(
        @JvmField val seq: Long,
        @JvmField val activePackages: Set<String>,
        /** 非空表示该包刚结束一次冻结。 */
        @JvmField val finishedPackage: String?,
        @JvmField val finishedResult: ActionResult?,
    )

    fun interface Listener {
        fun onFreezeProgress(event: Event)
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

    fun markFinished(pkg: String, result: ActionResult?) {
        synchronized(activeCounts) {
            decrement(pkg)
            publish(pkg, result)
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
            listener.onFreezeProgress(Event(seq, snapshot(), null, null))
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

    private fun publish(finishedPackage: String?, result: ActionResult?) {
        val event = Event(++seq, snapshot(), finishedPackage, result)
        for (listener in listeners) {
            listener.onFreezeProgress(event)
        }
    }

    companion object {
        /** 是否属于需要显示"冻结失败"徽记的明确终态失败。 */
        @JvmStatic
        fun isExplicitFreezeFailure(result: ActionResult?): Boolean =
            result != null &&
                !result.isSuccess &&
                result.status != ActionStatus.UNKNOWN &&
                result.status != ActionStatus.TIMEOUT &&
                result.status != ActionStatus.CHANNEL_LOST &&
                result.status != ActionStatus.TARGET_MISSING
    }
}
