package com.hai.helium

import com.hai.helium.action.BatchThaw
import com.hai.helium.action.FreezeProgressTracker
import com.hai.helium.action.OperationCoordinator
import com.hai.helium.action.RefreezeAll
import com.hai.helium.action.ThawProgressTracker
import com.hai.helium.action.ActionResult
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.HomeZones
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.ManagedView
import com.hai.helium.managed.PendingFreeze
import com.hai.helium.restore.PendingFreezeLedger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex

/** 首页状态的纯计算部分，不依赖 Android，可单测。 */

/**
 * 读取期间 [stamp] 变化（框架服务换代、存储有新写入）就重读，最多 [maxAttempts] 次。
 * 返回后与调用方的提交之间没有挂起点。
 */
internal suspend fun <S, T> readStable(stamp: () -> S, maxAttempts: Int = 4, read: suspend () -> T): T {
    var attempt = 0
    while (true) {
        val before = stamp()
        val value = read()
        if (stamp() == before || ++attempt >= maxAttempts) return value
    }
}

/** 框架服务实际存在时，不能发布"既未连接也不在连接中"。 */
internal fun FrameworkStatus.guardAgainstStaleDisconnect(serviceAvailable: Boolean): FrameworkStatus =
    if (!connected && !connecting && serviceAvailable) copy(connecting = true) else this

private fun cannotThawCount(state: HeliumState, channel: ChannelStatus): Int {
    // 通道仍在探测时不能断言"无法解冻"。
    if (channel.availability == ChannelAvailability.UNKNOWN_PROBING) return 0
    val missing = state.missingEntries.mapTo(HashSet()) { it.packageName }
    return HomeStateReducer.countCannotThaw(state.managed.values.filter { it.packageName !in missing }, channel)
}

/** 通道与依赖通道的计数一起更新。 */
internal fun HeliumState.withChannel(channel: ChannelStatus): HeliumState =
    copy(channel = channel, cannotThawCount = cannotThawCount(this, channel))

/** 由存储视图重算受管列表、分区和计数。 */
internal fun HeliumState.withStore(
    view: ManagedView,
    store: ManagedStore.Snapshot,
    method: FreezeMethod?,
    channel: ChannelStatus,
): HeliumState {
    val zones = HomeZones.partition(view)
    val frozenZone = zones.frozen.mapTo(HashSet()) { it.packageName }
    val managed = view.allEntries()
    return copy(
        managed = managed,
        zones = zones,
        missingEntries = view.missingEntries(),
        pendingCount = PendingFreeze.compute(view).size,
        unknownCount = HomeStateReducer.countUnknown(view),
        externallyThawedCount = HomeStateReducer.countExternallyThawed(view),
        mismatchCount = view.activeEntries().count { it.methodMismatch(method) },
        storeReadOnly = store.isReadOnly,
        autoFreezeFailedCount = store.pending.count { PendingFreezeLedger.isOverdue(it) },
        pendingRecords = store.pending,
        unresolvedIntentPkgs = OperationCoordinator.unresolvedIntentPackages(store),
        freezeFailedPkgs = freezeFailedPkgs.filterTo(LinkedHashSet()) { pkg ->
            val entry = managed[pkg]
            pkg in frozenZone && entry != null && !(entry.applied == AppliedState.FROZEN && !entry.thawed)
        },
    ).withChannel(channel)
}

/**
 * 按序应用一个冻结进度事件。spinner、条目与失败标记在同一次状态提交里更新；
 * 活动集合只取事件里的快照，避免提前清掉结果尚未投影的后续应用。
 *
 * @param store 该事件对应的存储读取结果；null 表示只更新进行中集合
 * @param inFlight 由存储意图推导的进行中集合
 */
internal fun HeliumState.applyFreezeEvent(
    event: FreezeProgressTracker.Event,
    store: ManagedStore.Snapshot?,
    inFlight: Set<String>,
): HeliumState {
    val active = event.activePackages
    var failed = freezeFailedPkgs - active
    val finished = event.finishedPackage
    if (finished != null) {
        val result = event.finishedResult
        if (result != null && result.isSuccess) {
            failed = failed - finished
        } else if (FreezeProgressTracker.isExplicitFreezeFailure(result) && finished !in active) {
            failed = failed + finished
        }
    }
    var next = copy(freezeFailedPkgs = failed, freezingPkgs = active + inFlight)
    if (store != null) {
        val view = ManagedView.build(HiddenSet(hidden), store, missingEntries.map { it.packageName }.toSet())
        next = next.withStore(view, store, freezeMethod, channel)
    }
    return next
}

internal class RefreezeLease(val executor: PrivilegedExecutor?, val close: () -> Unit)

/**
 * 持有租约执行一键冻结。拿不到执行器时不标记任何应用、不产生失败结果；
 * 无论如何退出都撤销本批次遗留的计数并关闭租约。
 */
internal fun refreezeWithLease(
    tracker: FreezeProgressTracker,
    lease: RefreezeLease,
    execute: (PrivilegedExecutor, RefreezeAll.ProgressListener) -> RefreezeAll.BatchOutcome,
): RefreezeAll.BatchOutcome {
    val outstanding = LinkedHashSet<String>()
    try {
        val executor = lease.executor ?: return RefreezeAll.BatchOutcome(emptyList())
        return execute(executor, object : RefreezeAll.ProgressListener {
            override fun onBatchStarting(targetPackages: List<String>) {
                outstanding.addAll(targetPackages)
                tracker.markStarting(targetPackages)
            }

            override fun onPackageFinished(pkg: String, result: ActionResult?) {
                if (outstanding.remove(pkg)) tracker.markFinished(pkg, result)
            }
        })
    } finally {
        try {
            tracker.clearPackages(outstanding)
        } finally {
            lease.close()
        }
    }
}

/**
 * 批次外层：普通异常转为空结果后照常收尾；取消原样抛出；忙碌状态总是复位。
 */
internal suspend fun guardedBatch(
    run: suspend () -> RefreezeAll.BatchOutcome,
    onError: (Throwable) -> Unit,
    reset: () -> Unit,
    finish: (RefreezeAll.BatchOutcome) -> Unit,
) {
    val outcome = try {
        run()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        onError(e)
        RefreezeAll.BatchOutcome(emptyList())
    } finally {
        reset()
    }
    finish(outcome)
}

/**
 * 按序应用一个解冻进度事件。spinner 与条目在同一次状态提交里更新；
 * 活动集合只取事件里的快照，避免提前清掉结果尚未投影的后续应用。
 */
internal fun HeliumState.applyThawEvent(
    event: ThawProgressTracker.Event,
    store: ManagedStore.Snapshot?,
): HeliumState {
    var next = copy(
        thawingPkgs = event.activePackages,
        freezeFailedPkgs = freezeFailedPkgs - event.activePackages - setOfNotNull(event.finishedPackage),
    )
    if (store != null) {
        val view = ManagedView.build(HiddenSet(hidden), store, missingEntries.map { it.packageName }.toSet())
        next = next.withStore(view, store, freezeMethod, channel)
    }
    return next
}

/**
 * 带进度追踪执行批量/全部解冻；无论如何退出都撤销本批次遗留的计数。
 */
internal fun thawWithTracker(
    tracker: ThawProgressTracker,
    execute: (BatchThaw.ProgressListener) -> BatchThaw.BatchOutcome,
): BatchThaw.BatchOutcome {
    val outstanding = LinkedHashSet<String>()
    return try {
        execute(object : BatchThaw.ProgressListener {
            override fun onBatchStarting(targetPackages: List<String>) {
                outstanding.addAll(targetPackages)
                tracker.markStarting(targetPackages)
            }

            override fun onPackageFinished(pkg: String, outcome: BatchThaw.ItemOutcome?) {
                if (outstanding.remove(pkg)) tracker.markFinished(pkg, outcome)
            }
        })
    } finally {
        tracker.clearPackages(outstanding)
    }
}

/**
 * 批量/全部解冻外层：普通异常转为空结果后照常收尾；取消原样抛出；忙碌状态总是复位。
 */
internal suspend fun guardedBatchThaw(
    run: suspend () -> BatchThaw.BatchOutcome,
    onError: (Throwable) -> Unit,
    reset: () -> Unit,
    finish: (BatchThaw.BatchOutcome) -> Unit,
) {
    val outcome = try {
        run()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        onError(e)
        BatchThaw.BatchOutcome(emptyList(), batchError = e.message ?: e.javaClass.simpleName)
    } finally {
        reset()
    }
    finish(outcome)
}

/**
 * 持有 [operations] 执行对账/刷新；批量解冻进行中则让出锁并推迟到其结束。
 * 批量解冻在同一把锁内执行，两者因此双向串行。
 */
internal suspend fun <T> withLockOutsideBatchThaw(
    operations: Mutex,
    state: StateFlow<HeliumState>,
    block: suspend () -> T,
): T {
    while (true) {
        state.first { !it.batchThawing }
        operations.lock()
        try {
            if (!state.value.batchThawing) return block()
        } finally {
            operations.unlock()
        }
    }
}
