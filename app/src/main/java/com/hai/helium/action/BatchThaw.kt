package com.hai.helium.action

import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.exec.UserResolver
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ThawableTargets
import com.hai.helium.platform.AppStateReader
import com.hai.helium.platform.PackageState
import java.util.Collections
import kotlin.coroutines.cancellation.CancellationException

/**
 * 批量解冻 / 全部解冻执行编排器（v1.2.0）：
 * - 逐包在包锁内复查最新台账与系统包状态，委托 FreezeEngine.undo(..., markAsHeliumThawed = true)；
 * - 零强行停止、零自动启动、不回滚已成功项、不因单项失败、异常或受限跳过而中断后续目标；
 * - 仅支持主用户；只有特权读取严格确认仍处于冻结时才发出 UNDO；
 * - 确认开始后沿本次快照执行到底（与 RefreezeAll 一致，不提供中途取消）。
 */
class BatchThaw(
    private val engine: FreezeEngine,
    private val coordinator: OperationCoordinator,
    private val stateReader: AppStateReader,
) {

    enum class SkipReason {
        CHANNEL_UNSUPPORTED,
        CHANNEL_UNAVAILABLE,
        STATE_UNKNOWN,
        IN_FLIGHT_INTENT,
        ALREADY_THAWED,
        TARGET_MISSING,
        NO_LONGER_MANAGED,
    }

    enum class ItemStatus {
        SUCCEEDED,
        SKIPPED,
        FAILED,
    }

    data class ItemOutcome(
        val packageName: String,
        val status: ItemStatus,
        val method: FreezeMethod? = null,
        val actionResult: ActionResult? = null,
        val skipReason: SkipReason? = null,
        val undoRejection: ChannelManager.UndoRejection? = null,
        val message: String? = null,
        /** 解冻已成功，但未能登记到自动冻结队列。 */
        val autoFreezeEnrollFailed: Boolean = false,
    ) {
        val isReportableIssue: Boolean
            get() = when (status) {
                ItemStatus.SUCCEEDED -> false
                ItemStatus.FAILED -> true
                ItemStatus.SKIPPED -> skipReason != SkipReason.ALREADY_THAWED &&
                    skipReason != SkipReason.NO_LONGER_MANAGED
            }

        companion object {
            fun succeeded(pkg: String, method: FreezeMethod, result: ActionResult) =
                ItemOutcome(pkg, ItemStatus.SUCCEEDED, method = method, actionResult = result)

            fun skipped(
                pkg: String,
                reason: SkipReason,
                method: FreezeMethod? = null,
                actionResult: ActionResult? = null,
                undoRejection: ChannelManager.UndoRejection? = null,
                message: String? = null,
            ) = ItemOutcome(
                packageName = pkg,
                status = ItemStatus.SKIPPED,
                method = method,
                actionResult = actionResult,
                skipReason = reason,
                undoRejection = undoRejection,
                message = message,
            )

            fun failed(pkg: String, method: FreezeMethod?, result: ActionResult) =
                ItemOutcome(
                    packageName = pkg,
                    status = ItemStatus.FAILED,
                    method = method,
                    actionResult = result,
                    message = result.message,
                )

            fun fromIneligible(ineligible: ThawableTargets.Eligibility.Ineligible): ItemOutcome {
                val reason = when (ineligible.reason) {
                    ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED -> SkipReason.CHANNEL_UNSUPPORTED
                    ThawableTargets.IneligibleReason.CHANNEL_UNAVAILABLE -> SkipReason.CHANNEL_UNAVAILABLE
                    ThawableTargets.IneligibleReason.STATE_UNKNOWN -> SkipReason.STATE_UNKNOWN
                    ThawableTargets.IneligibleReason.IN_FLIGHT_INTENT -> SkipReason.IN_FLIGHT_INTENT
                    ThawableTargets.IneligibleReason.ALREADY_THAWED,
                    ThawableTargets.IneligibleReason.EXTERNALLY_THAWED,
                    -> SkipReason.ALREADY_THAWED
                    ThawableTargets.IneligibleReason.TARGET_MISSING -> SkipReason.TARGET_MISSING
                }
                return skipped(
                    pkg = ineligible.entry.packageName,
                    reason = reason,
                    method = ineligible.entry.frozenBy,
                    undoRejection = ineligible.undoRejection,
                )
            }
        }
    }

    /** @param batchError 非空表示整批未能正常执行，不能按"已经解冻"解读。 */
    data class BatchOutcome(val items: List<ItemOutcome>, val batchError: String? = null) {
        val succeeded: Int = items.count { it.status == ItemStatus.SUCCEEDED }
        val skipped: Int = items.count { it.status == ItemStatus.SKIPPED }
        val failed: Int = items.count { it.status == ItemStatus.FAILED }
        val reportableIssues: List<ItemOutcome> = items.filter { it.isReportableIssue }
        val hasIssues: Boolean = reportableIssues.isNotEmpty()
        val autoFreezeWarnings: List<ItemOutcome> = items.filter { it.autoFreezeEnrollFailed }
    }

    class UndoLease(
        val acquired: Boolean,
        val executor: PrivilegedExecutor? = null,
        val undoRejection: ChannelManager.UndoRejection? = null,
        private val onClose: () -> Unit = {},
    ) : AutoCloseable {
        override fun close() {
            onClose()
        }

        companion object {
            fun ok(executor: PrivilegedExecutor, onClose: () -> Unit = {}) =
                UndoLease(acquired = true, executor = executor, undoRejection = null, onClose = onClose)

            fun rejected(undoRejection: ChannelManager.UndoRejection? = null, onClose: () -> Unit = {}) =
                UndoLease(acquired = false, executor = null, undoRejection = undoRejection, onClose = onClose)
        }
    }

    fun interface UndoLeaseProvider {
        fun acquireUndo(
            pkg: String,
            userId: Int,
            method: FreezeMethod,
            appliedBy: ChannelId?,
            origEnabledRaw: Int?,
        ): UndoLease
    }

    /** 仅用于读取状态的特权租约（用于台账未记录冻结方式的条目）。 */
    fun interface ProbeLeaseProvider {
        fun acquireProbe(): UndoLease
    }

    interface ProgressListener {
        fun onBatchStarting(targetPackages: List<String>) {}

        fun onPackageStarting(pkg: String) {}

        /** outcome 为 null 表示批次异常中止，该目标未完成。 */
        fun onPackageFinished(pkg: String, outcome: ItemOutcome?) {}
    }

    fun execute(
        targetPackages: List<String>,
        preSkipped: List<ItemOutcome> = emptyList(),
        userId: Int,
        leaseProvider: UndoLeaseProvider,
        listener: ProgressListener? = null,
        onPackageThawed: ((String) -> Unit)? = null,
        onPackageMissing: ((String) -> Unit)? = null,
        probeLeaseProvider: ProbeLeaseProvider? = null,
        /** 解冻成功后登记自动冻结；返回 false 表示应向用户告警。 */
        enrollAutoFreeze: ((String) -> Boolean)? = null,
    ): BatchOutcome {
        if (!UserResolver.isOwnerUser(userId)) {
            return BatchOutcome(emptyList(), batchError = "Unsupported user $userId")
        }
        val progress = listener ?: object : ProgressListener {}
        val packages = targetPackages.distinct()
        if (packages.isEmpty()) {
            return BatchOutcome(preSkipped.toList())
        }
        progress.onBatchStarting(Collections.unmodifiableList(packages))
        val results = ArrayList<ItemOutcome>(packages.size + preSkipped.size)
        var finished = 0
        try {
            for (pkg in packages) {
                progress.onPackageStarting(pkg)
                var method: FreezeMethod? = null
                var outcome = try {
                    executeOne(pkg, userId, leaseProvider, probeLeaseProvider, onPackageMissing) { method = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    val message = e.message ?: "Unexpected error"
                    ItemOutcome.failed(
                        pkg,
                        method,
                        ActionResult.of(ActionStatus.FAILED_UNCHANGED, pkg, method, message),
                    )
                }
                if (outcome.status == ItemStatus.SUCCEEDED) {
                    outcome = afterThawed(outcome, onPackageThawed, enrollAutoFreeze)
                }
                results.add(outcome)
                finished++
                progress.onPackageFinished(pkg, outcome)
            }
        } finally {
            for (i in finished until packages.size) {
                progress.onPackageFinished(packages[i], null)
            }
        }
        results.addAll(preSkipped)
        return BatchOutcome(Collections.unmodifiableList(results))
    }

    /** 解冻已经生效：回调异常只能降级为告警，不得把结果改成失败。 */
    private fun afterThawed(
        outcome: ItemOutcome,
        onPackageThawed: ((String) -> Unit)?,
        enrollAutoFreeze: ((String) -> Boolean)?,
    ): ItemOutcome {
        runCatching { onPackageThawed?.invoke(outcome.packageName) }
        if (enrollAutoFreeze == null) return outcome
        val enrolled = runCatching { enrollAutoFreeze(outcome.packageName) }.getOrDefault(false)
        return if (enrolled) outcome else outcome.copy(autoFreezeEnrollFailed = true)
    }

    private fun executeOne(
        pkg: String,
        userId: Int,
        leaseProvider: UndoLeaseProvider,
        probeLeaseProvider: ProbeLeaseProvider?,
        onPackageMissing: ((String) -> Unit)?,
        onMethod: (FreezeMethod) -> Unit,
    ): ItemOutcome {
        synchronized(coordinator.lockForPackage(pkg)) {
            val snap = coordinator.loadStore()
            if (snap.isReadOnly) {
                return ItemOutcome.failed(
                    pkg,
                    null,
                    ActionResult.of(ActionStatus.READ_ONLY_STORE, pkg, null, "Store is read-only"),
                )
            }
            if (OperationCoordinator.unresolvedIntentPackages(snap).contains(pkg)) {
                return ItemOutcome.skipped(pkg, SkipReason.IN_FLIGHT_INTENT, message = "Unresolved in-flight operation")
            }
            val latest = snap.entries[pkg]
            if (latest == null || !latest.frozen) {
                return ItemOutcome.skipped(pkg, SkipReason.NO_LONGER_MANAGED, message = "No longer managed")
            }
            if (latest.applied == AppliedState.UNKNOWN) {
                return ItemOutcome.skipped(pkg, SkipReason.STATE_UNKNOWN, message = "State unconfirmed")
            }
            if (latest.thawed || latest.applied == AppliedState.EXTERNALLY_THAWED) {
                return ItemOutcome.skipped(pkg, SkipReason.ALREADY_THAWED, message = "Already thawed")
            }

            var method = latest.frozenBy
            if (method == null) {
                val probe = probeLeaseProvider?.acquireProbe()
                    ?: return ItemOutcome.skipped(pkg, SkipReason.CHANNEL_UNAVAILABLE)
                probe.use { activeProbe ->
                    val probeExec = (if (activeProbe.acquired) activeProbe.executor else null)
                        ?: return ItemOutcome.skipped(pkg, SkipReason.CHANNEL_UNAVAILABLE)
                    val real = stateReader.read(pkg, userId, probeExec)
                    if (real.exists == PackageState.Exists.MISSING) {
                        onPackageMissing?.invoke(pkg)
                        return ItemOutcome.skipped(pkg, SkipReason.TARGET_MISSING, message = "Package missing")
                    }
                    if (OperationCoordinator.isConfirmedAllUnfrozen(real)) {
                        return ItemOutcome.skipped(pkg, SkipReason.ALREADY_THAWED, message = "Already unfrozen")
                    }
                    val single = real.activeFreezeKinds.singleOrNull()
                    if (real.readFailed || real.exists != PackageState.Exists.PRESENT || single == null ||
                        !OperationCoordinator.isConfirmedRefrozen(single, real)
                    ) {
                        return ItemOutcome.skipped(pkg, SkipReason.STATE_UNKNOWN, message = "Freeze method unknown")
                    }
                    method = single
                }
            }
            return undoFrozen(pkg, userId, method!!.also(onMethod), latest, leaseProvider, onPackageMissing)
        }
    }

    private fun undoFrozen(
        pkg: String,
        userId: Int,
        method: FreezeMethod,
        latest: ManagedEntry,
        leaseProvider: UndoLeaseProvider,
        onPackageMissing: ((String) -> Unit)?,
    ): ItemOutcome {
        leaseProvider.acquireUndo(pkg, userId, method, latest.appliedBy, latest.origEnabledRaw).use { lease ->
            val executor = if (lease.acquired) lease.executor else null
            if (executor == null) {
                val rejection = lease.undoRejection
                val reason = if (isChannelUnsupported(rejection)) {
                    SkipReason.CHANNEL_UNSUPPORTED
                } else {
                    SkipReason.CHANNEL_UNAVAILABLE
                }
                return ItemOutcome.skipped(pkg, reason, method = method, undoRejection = rejection)
            }
            if (!executor.capabilities().supports(method)) {
                return ItemOutcome.skipped(pkg, SkipReason.CHANNEL_UNSUPPORTED, method = method)
            }

            val preState = stateReader.read(pkg, userId, executor)
            if (preState.exists == PackageState.Exists.MISSING) {
                onPackageMissing?.invoke(pkg)
                return ItemOutcome.skipped(pkg, SkipReason.TARGET_MISSING, method = method, message = "Package missing")
            }
            if (OperationCoordinator.isConfirmedExternallyThawed(method, preState)) {
                return if (OperationCoordinator.isConfirmedAllUnfrozen(preState)) {
                    ItemOutcome.skipped(pkg, SkipReason.ALREADY_THAWED, method = method, message = "Already unfrozen")
                } else {
                    ItemOutcome.skipped(pkg, SkipReason.STATE_UNKNOWN, method = method, message = "Freeze method drifted")
                }
            }
            if (!OperationCoordinator.isConfirmedRefrozen(method, preState)) {
                return ItemOutcome.skipped(pkg, SkipReason.STATE_UNKNOWN, method = method, message = "State unconfirmed")
            }

            val res = engine.undo(pkg, userId, method, latest, executor, true)
            return when {
                res.isSuccess -> ItemOutcome.succeeded(pkg, method, res)
                res.status == ActionStatus.TARGET_MISSING -> {
                    onPackageMissing?.invoke(pkg)
                    ItemOutcome.skipped(pkg, SkipReason.TARGET_MISSING, method = method, actionResult = res)
                }
                res.status == ActionStatus.UNSUPPORTED -> {
                    ItemOutcome.skipped(pkg, SkipReason.CHANNEL_UNSUPPORTED, method = method, actionResult = res)
                }
                else -> ItemOutcome.failed(pkg, method, res)
            }
        }
    }

    private fun isChannelUnsupported(rejection: ChannelManager.UndoRejection?): Boolean {
        if (rejection == null) return false
        return rejection.reason() == ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT ||
            rejection.alternative() != null ||
            rejection.availability() == ChannelAvailability.READY
    }
}

/**
 * 解冻成功后登记自动冻结，失败重试一次。
 * @return false 表示自动冻结仍开启但未能入队，需要告警；开关已关闭视为无需登记。
 */
fun enrollWithRetry(isEnabled: () -> Boolean, register: () -> Boolean): Boolean {
    repeat(2) {
        if (!isEnabled()) return true
        val registered = try {
            register()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (registered) return true
    }
    return !isEnabled()
}
