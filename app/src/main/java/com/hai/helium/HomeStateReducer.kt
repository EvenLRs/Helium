package com.hai.helium

import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.HomeZones
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.ManagedView
import com.hai.helium.managed.PendingFreeze

internal enum class CellBadge {
    NONE,
    FROZEN,
    MISMATCH,
    THAWING,
    THAWED,
    AUTO_FREEZE_PENDING,
    UNKNOWN,
    EXTERNALLY_THAWED,
    CHANNEL_UNAVAILABLE,
    FREEZING,
    FREEZE_FAILED,
}

internal sealed class FabState {
    data object Hidden : FabState()
    data object DisabledBusy : FabState()
    data object DisabledZero : FabState()
    data object ClickableNoChannel : FabState()
    data class DisabledMethodUnsupported(val method: FreezeMethod) : FabState()
    data class Enabled(val count: Int) : FabState()
}

/**
 * 提示卡优先级（design §8.2 整数 1–9）。
 */
internal enum class HomeAlert(val priority: Int) {
    UNCONFIRMED(1),
    APP_STATE_UNKNOWN(2),
    CANNOT_THAW(3),
    METHOD_UNAVAILABLE(4),
    DISCONNECTED(5),
    READ_FAILURE(6),
    SCOPE(7),
    INJECTION(8),
    AUTO_FREEZE_FAILED(9),
}

internal object HomeStateReducer {

    /**
     * R09 六级优先级计算一键冻结 FAB 状态：
     * 1. 冻结区为空 → Hidden
     * 2. 正在执行操作 → DisabledBusy
     * 3. 待冻结数 = 0 → DisabledZero
     * 4. 无有效通道（按偏好计算能力集为空）→ ClickableNoChannel
     * 5. 全局冻结方式超出当前有效通道能力（Q23）→ DisabledMethodUnsupported
     * 6. 否则 → Enabled(count)
     */
    fun computeFabState(
        zones: HomeZones,
        pendingCount: Int,
        busy: Boolean,
        channel: ChannelStatus,
        globalMethod: FreezeMethod?,
    ): FabState {
        if (zones.frozen.isEmpty()) return FabState.Hidden
        if (busy) return FabState.DisabledBusy
        if (pendingCount <= 0) return FabState.DisabledZero
        if (!channel.isReady() || channel.capabilities == null || channel.capabilities.methods.isEmpty()) {
            return FabState.ClickableNoChannel
        }
        if (globalMethod == null || !channel.capabilities.supports(globalMethod)) {
            return if (globalMethod != null) FabState.DisabledMethodUnsupported(globalMethod)
            else FabState.ClickableNoChannel
        }
        return FabState.Enabled(pendingCount)
    }

    fun selectCellBadge(
        entry: ManagedEntry,
        globalMethod: FreezeMethod?,
        thawingPkg: String?,
        channelReady: Boolean,
        autoFreeze: Boolean = false,
        freezingPkgs: Set<String> = emptySet(),
        freezeFailedPkgs: Set<String> = emptySet(),
        thawingPkgs: Set<String> = emptySet(),
    ): CellBadge {
        if (entry.packageName == thawingPkg || entry.packageName in thawingPkgs) return CellBadge.THAWING
        if (!entry.frozen) return CellBadge.NONE
        return when {
            entry.packageName in freezingPkgs -> CellBadge.FREEZING
            entry.applied == AppliedState.UNKNOWN -> CellBadge.UNKNOWN
            entry.packageName in freezeFailedPkgs -> CellBadge.FREEZE_FAILED
            entry.applied == AppliedState.EXTERNALLY_THAWED -> CellBadge.EXTERNALLY_THAWED
            entry.thawed -> when {
                !channelReady -> CellBadge.CHANNEL_UNAVAILABLE
                autoFreeze -> CellBadge.AUTO_FREEZE_PENDING
                else -> CellBadge.THAWED
            }
            entry.methodMismatch(globalMethod) -> CellBadge.MISMATCH
            else -> CellBadge.FROZEN
        }
    }

    fun selectHighestAlert(
        loading: Boolean,
        unconfirmed: Boolean,
        unknownCount: Int,
        cannotThawCount: Int,
        methodUnavailable: Boolean,
        frameworkConnected: Boolean,
        synced: Boolean,
        systemScopeMissing: Boolean,
        injectedEmpty: Boolean,
        autoFreezeFailedCount: Int = 0,
        frameworkConnecting: Boolean = false,
    ): HomeAlert? {
        if (loading) return null
        val connecting = !frameworkConnected && frameworkConnecting
        return when {
            unconfirmed -> HomeAlert.UNCONFIRMED
            unknownCount > 0 -> HomeAlert.APP_STATE_UNKNOWN
            cannotThawCount > 0 -> HomeAlert.CANNOT_THAW
            methodUnavailable -> HomeAlert.METHOD_UNAVAILABLE
            !frameworkConnected && !connecting -> HomeAlert.DISCONNECTED
            !synced && !connecting -> HomeAlert.READ_FAILURE
            systemScopeMissing -> HomeAlert.SCOPE
            injectedEmpty && !connecting -> HomeAlert.INJECTION
            autoFreezeFailedCount > 0 -> HomeAlert.AUTO_FREEZE_FAILED
            else -> null
        }
    }

    /**
     * 可据以显示"正在冻结"的未完结 APPLY 意图。结果不明（UNKNOWN）的意图会长期保留，
     * 不计入，否则图标会一直转且无法点击。
     */
    fun inFlightApplyPkgs(
        store: ManagedStore.Snapshot,
        abandonedIntentIds: Set<String> = emptySet(),
    ): Set<String> =
        // 只读存储或对账失败遗留的意图无法结清，不能让图标一直转。
        if (store.isReadOnly) emptySet() else store.intents.filter {
            it.step == "APPLY" && it.id !in abandonedIntentIds &&
                (it.phase == ManagedStore.IntentPhase.INTENT || it.phase == ManagedStore.IntentPhase.ISSUED) &&
                store.entries[it.pkg]?.applied != AppliedState.UNKNOWN
        }.mapTo(LinkedHashSet()) { it.pkg }

    fun countUnknown(view: ManagedView?): Int =
        view?.activeEntries()?.count { it.applied == AppliedState.UNKNOWN } ?: 0

    fun countExternallyThawed(view: ManagedView?): Int =
        view?.activeEntries()?.count { it.applied == AppliedState.EXTERNALLY_THAWED } ?: 0

    fun countCannotThaw(view: ManagedView?, channel: ChannelStatus): Int {
        if (view == null) return 0
        return countCannotThaw(view.activeEntries(), channel)
    }

    fun countCannotThaw(activeEntries: Collection<ManagedEntry>, channel: ChannelStatus): Int {
        return activeEntries.count { e ->
            e.frozen && e.frozenBy != null && !e.thawed &&
                (!channel.isReady() || channel.capabilities?.supports(e.frozenBy) != true)
        }
    }

    fun pendingCount(view: ManagedView?): Int = PendingFreeze.compute(view).size

    fun isMethodUnavailable(globalMethod: FreezeMethod?, channel: ChannelStatus): Boolean {
        if (globalMethod == null) return false
        if (!channel.isReady() || channel.capabilities == null) return false
        if (channel.availability != ChannelAvailability.READY) return false
        return !channel.capabilities.supports(globalMethod)
    }
}
