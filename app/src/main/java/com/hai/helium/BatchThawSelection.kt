package com.hai.helium

import com.hai.helium.action.ActionStatus
import com.hai.helium.action.BatchThaw
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.HomeZones
import com.hai.helium.managed.ThawableTargets

internal enum class ThawDisabledReason {
    BUSY,
    READ_ONLY,
    NO_FROZEN_APPS,
    ALL_ALREADY_THAWED,
    CHANNEL_RESTRICTED_OR_UNKNOWN,
}

internal sealed interface ThawEntryState {
    data class Enabled(val thawableCount: Int, val skippedCount: Int) : ThawEntryState
    data object ClickableNoChannel : ThawEntryState
    data class Disabled(val reason: ThawDisabledReason) : ThawEntryState
}

internal enum class ChannelActionTarget {
    NONE,
    SETTINGS,
    AUTH_GUIDE,
}

internal data class BatchThawSummaryItem(
    val packageName: String,
    val label: String,
    val status: BatchThaw.ItemStatus,
    val skipReason: BatchThaw.SkipReason?,
    val actionStatus: ActionStatus?,
    val undoRejection: ChannelManager.UndoRejection?,
)

internal data class BatchThawSummary(
    val succeededCount: Int,
    val issueItems: List<BatchThawSummaryItem>,
    val channelActionTarget: ChannelActionTarget,
    val warningItems: List<BatchThawSummaryItem> = emptyList(),
    val batchError: String? = null,
    val itemCount: Int = 0,
) {
    val feedback: BatchThawFeedback
        get() = when {
            batchError != null -> BatchThawFeedback.BATCH_ERROR
            issueItems.isNotEmpty() ->
                if (succeededCount > 0) BatchThawFeedback.PARTIAL else BatchThawFeedback.NONE_SUCCEEDED
            warningItems.isNotEmpty() -> BatchThawFeedback.ENROLL_WARNING
            succeededCount > 0 -> BatchThawFeedback.SUCCESS
            itemCount > 0 -> BatchThawFeedback.ALREADY_THAWED
            else -> BatchThawFeedback.NONE
        }
}

internal enum class BatchThawFeedback {
    BATCH_ERROR,
    PARTIAL,
    NONE_SUCCEEDED,
    ENROLL_WARNING,
    SUCCESS,
    ALREADY_THAWED,
    NONE,
}

internal data class BatchThawSelectionState(
    val active: Boolean = false,
    val selected: Set<String> = emptySet(),
) {
    fun enter(initialPkg: String?, selectablePkgs: Set<String>): BatchThawSelectionState {
        val initial = if (initialPkg != null && initialPkg in selectablePkgs) {
            setOf(initialPkg)
        } else {
            emptySet()
        }
        return BatchThawSelectionState(active = true, selected = initial)
    }

    fun toggle(pkg: String, selectablePkgs: Set<String>): BatchThawSelectionState {
        if (!active || pkg !in selectablePkgs) return this
        val next = if (pkg in selected) selected - pkg else selected + pkg
        return copy(selected = next)
    }

    fun isAllVisibleSelected(visibleSelectablePkgs: Set<String>): Boolean =
        visibleSelectablePkgs.isNotEmpty() && visibleSelectablePkgs.all { it in selected }

    fun toggleSelectAll(visibleSelectablePkgs: Set<String>): BatchThawSelectionState {
        if (!active || visibleSelectablePkgs.isEmpty()) return this
        val next = if (isAllVisibleSelected(visibleSelectablePkgs)) {
            selected - visibleSelectablePkgs
        } else {
            selected + visibleSelectablePkgs
        }
        return copy(selected = next)
    }

    fun reconcile(selectablePkgs: Set<String>): BatchThawSelectionState {
        if (!active) return this
        val filtered = selected.filterTo(LinkedHashSet()) { it in selectablePkgs }
        return if (filtered.size == selected.size) this else copy(selected = filtered)
    }

    fun exit(): BatchThawSelectionState = BatchThawSelectionState(active = false, selected = emptySet())
}

internal object BatchThawReducers {

    /**
     * 计算“全部解冻”菜单与冻结区长按“批量解冻”入口的统一可用状态。
     */
    fun computeThawEntryState(
        zones: HomeZones,
        plan: ThawableTargets.Plan,
        busy: Boolean,
        storeReadOnly: Boolean,
        channel: ChannelStatus,
    ): ThawEntryState {
        if (storeReadOnly) return ThawEntryState.Disabled(ThawDisabledReason.READ_ONLY)
        if (busy || channel.availability == ChannelAvailability.UNKNOWN_PROBING) {
            return ThawEntryState.Disabled(ThawDisabledReason.BUSY)
        }
        if (zones.frozen.isEmpty()) {
            return ThawEntryState.Disabled(ThawDisabledReason.NO_FROZEN_APPS)
        }
        if (plan.frozenNeedingThawCount == 0) {
            return ThawEntryState.Disabled(ThawDisabledReason.ALL_ALREADY_THAWED)
        }
        if (!channel.isReady()) {
            return ThawEntryState.ClickableNoChannel
        }
        if (plan.selectable.isEmpty()) {
            return ThawEntryState.Disabled(ThawDisabledReason.CHANNEL_RESTRICTED_OR_UNKNOWN)
        }
        return ThawEntryState.Enabled(
            thawableCount = plan.selectable.size,
            skippedCount = plan.restrictedForThawAll.size,
        )
    }

    /**
     * 汇总批次执行结果，供 Snackbar 与“查看详情”弹窗展示。
     * 路由规则：存在通道偏好冲突走 SETTINGS；否则存在通道受限/不可用走 AUTH_GUIDE；否则 NONE。
     */
    fun buildSummary(
        outcome: BatchThaw.BatchOutcome,
        labelResolver: (String) -> String,
    ): BatchThawSummary {
        fun toSummaryItem(item: BatchThaw.ItemOutcome) =
            BatchThawSummaryItem(
                packageName = item.packageName,
                label = labelResolver(item.packageName),
                status = item.status,
                skipReason = item.skipReason,
                actionStatus = item.actionResult?.status,
                undoRejection = item.undoRejection,
            )
        val issues = outcome.reportableIssues.map(::toSummaryItem)
        val target = when {
            issues.any { it.undoRejection?.reason() == ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT } ->
                ChannelActionTarget.SETTINGS
            issues.any {
                it.skipReason == BatchThaw.SkipReason.CHANNEL_UNSUPPORTED ||
                    it.skipReason == BatchThaw.SkipReason.CHANNEL_UNAVAILABLE ||
                    it.actionStatus == ActionStatus.UNSUPPORTED ||
                    it.actionStatus == ActionStatus.CHANNEL_LOST
            } -> ChannelActionTarget.AUTH_GUIDE
            else -> ChannelActionTarget.NONE
        }
        return BatchThawSummary(
            succeededCount = outcome.succeeded,
            issueItems = issues,
            channelActionTarget = target,
            warningItems = outcome.autoFreezeWarnings.map(::toSummaryItem),
            batchError = outcome.batchError,
            itemCount = outcome.items.size,
        )
    }
}
