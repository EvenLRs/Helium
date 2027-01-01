package com.hai.helium.action

import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedView
import com.hai.helium.managed.PendingFreeze
import com.hai.helium.managed.ProtectedPackages
import java.util.Collections

/**
 * 一键冻结纳入氦临时解冻和被外部解冻的应用（005），使用当前全局方式。
 * 冻结前在包锁内重读待办状态。HARD 保护不依赖系统应用分类。
 */
class RefreezeAll(private val engine: FreezeEngine) {

    class BatchOutcome(results: List<ActionResult>) {
        @JvmField
        val results: List<ActionResult> = Collections.unmodifiableList(ArrayList(results))

        @JvmField
        val succeeded: Int

        @JvmField
        val failed: Int

        init {
            var ok = 0
            var fail = 0
            for (r in this.results) {
                if (r.isSuccess) ok++ else fail++
            }
            succeeded = ok
            failed = fail
        }
    }

    /** 逐包进度回调，均在执行线程触发。 */
    interface ProgressListener {
        fun onBatchStarting(targetPackages: List<String>) {}

        fun onPackageStarting(pkg: String) {}

        /** result 为 null 表示批次异常中止，该目标未完成。 */
        fun onPackageFinished(pkg: String, result: ActionResult?) {}
    }

    @JvmOverloads
    fun execute(
        view: ManagedView?,
        userId: Int,
        globalMethod: FreezeMethod?,
        forceStopOnFreeze: Boolean,
        protection: ProtectedPackages.ProtectionSnapshot?,
        executor: PrivilegedExecutor?,
        listener: ProgressListener? = null,
    ): BatchOutcome {
        val progress = listener ?: object : ProgressListener {}
        val targets = PendingFreeze.compute(view)
        // 没有执行器时不派发，也不伪造逐包失败。
        if (targets.isEmpty() || globalMethod == null || executor == null) {
            return BatchOutcome(emptyList())
        }
        val packages = targets.map { it.packageName }
        progress.onBatchStarting(Collections.unmodifiableList(packages))
        val results = ArrayList<ActionResult>(targets.size)
        var finished = 0
        try {
            for (pkg in packages) {
                progress.onPackageStarting(pkg)
                val res = engine.applyPending(
                    pkg,
                    userId,
                    globalMethod,
                    forceStopOnFreeze,
                    protection,
                    executor,
                )
                results.add(res)
                finished++
                progress.onPackageFinished(pkg, res)
            }
        } finally {
            for (i in finished until packages.size) {
                progress.onPackageFinished(packages[i], null)
            }
        }
        return BatchOutcome(results)
    }
}
