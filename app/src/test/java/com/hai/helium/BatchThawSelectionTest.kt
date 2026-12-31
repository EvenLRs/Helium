package com.hai.helium

import com.hai.helium.action.ActionResult
import com.hai.helium.action.ActionStatus
import com.hai.helium.action.BatchThaw
import com.hai.helium.exec.Capabilities
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.HomeZones
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.SettingsStore
import com.hai.helium.managed.ThawableTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchThawSelectionTest {

    private val rootReady = ChannelStatus(
        ChannelAvailability.READY, Capabilities.fromUid(ChannelId.ROOT, 0),
        ChannelId.ROOT, true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
    )
    private val adbReady = ChannelStatus(
        ChannelAvailability.READY, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000),
        ChannelId.SHIZUKU_ADB, false, false, ChannelAvailability.READY, 2000,
    )
    private val noChannel = ChannelStatus(
        ChannelAvailability.NO_ROOT, null, null, false, false,
        ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
    )

    private fun frozen(
        pkg: String,
        method: FreezeMethod = FreezeMethod.DISABLE,
        appliedBy: ChannelId = ChannelId.ROOT,
        thawed: Boolean = false,
    ): ManagedEntry = ManagedEntry.builder(pkg)
        .frozen(true)
        .frozenBy(method)
        .appliedBy(appliedBy)
        .applied(if (thawed) AppliedState.THAWED else AppliedState.FROZEN)
        .thawed(thawed)
        .build()

    @Test
    fun selectionStateSupportsPreSelectToggleVisibleSelectAllReconcileAndExit() {
        val selectable = setOf("com.a", "com.b", "com.c")
        // 长按可解冻项进入时预选
        var sel = BatchThawSelectionState().enter("com.a", selectable)
        assertTrue(sel.active)
        assertEquals(setOf("com.a"), sel.selected)

        // 长按不可选应用进入时初始为空
        val emptyInitial = BatchThawSelectionState().enter("com.ineligible", selectable)
        assertTrue(emptyInitial.active)
        assertTrue(emptyInitial.selected.isEmpty())

        // 点选不可选项无效，点选可选项正常切换
        sel = sel.toggle("com.ineligible", selectable)
        assertEquals(setOf("com.a"), sel.selected)
        sel = sel.toggle("com.b", selectable)
        assertEquals(setOf("com.a", "com.b"), sel.selected)

        // 搜索过滤后，全选仅作用于当前可见项
        val visible = setOf("com.b", "com.c")
        assertFalse(sel.isAllVisibleSelected(visible))
        sel = sel.toggleSelectAll(visible)
        assertEquals(setOf("com.a", "com.b", "com.c"), sel.selected)
        assertTrue(sel.isAllVisibleSelected(visible))
        // 再次点击取消全选仅取消当前可见项
        sel = sel.toggleSelectAll(visible)
        assertEquals(setOf("com.a"), sel.selected)

        // 后台变化导致 com.a 不可选时，reconcile 自动剔除
        sel = sel.reconcile(setOf("com.b", "com.c"))
        assertTrue(sel.selected.isEmpty())

        sel = sel.exit()
        assertFalse(sel.active)
        assertTrue(sel.selected.isEmpty())
    }

    @Test
    fun thawEntryStateCoversAllMenuAndLongPressConditions() {
        val emptyZones = HomeZones.partition(emptyList())
        val emptyPlan = ThawableTargets.Plan(emptyList(), emptyMap(), emptyList())
        assertEquals(
            ThawEntryState.Disabled(ThawDisabledReason.NO_FROZEN_APPS),
            BatchThawReducers.computeThawEntryState(emptyZones, emptyPlan, false, false, rootReady),
        )

        val allThawed = listOf(frozen("com.a", thawed = true))
        val allThawedZones = HomeZones.partition(allThawed)
        val allThawedPlan = ThawableTargets.classifyEntries(allThawed, emptySet(), rootReady)
        assertEquals(
            ThawEntryState.Disabled(ThawDisabledReason.ALL_ALREADY_THAWED),
            BatchThawReducers.computeThawEntryState(allThawedZones, allThawedPlan, false, false, rootReady),
        )

        val mixed = listOf(
            frozen("com.ok", FreezeMethod.DISABLE, ChannelId.SHIZUKU_ADB),
            frozen("com.hide", FreezeMethod.HIDE, ChannelId.ROOT),
        )
        val mixedZones = HomeZones.partition(mixed)
        val mixedAdbPlan = ThawableTargets.classifyEntries(mixed, emptySet(), adbReady)
        assertEquals(
            ThawEntryState.Enabled(thawableCount = 1, skippedCount = 1),
            BatchThawReducers.computeThawEntryState(mixedZones, mixedAdbPlan, false, false, adbReady),
        )
        assertEquals(
            ThawEntryState.Disabled(ThawDisabledReason.BUSY),
            BatchThawReducers.computeThawEntryState(mixedZones, mixedAdbPlan, true, false, adbReady),
        )
        assertEquals(
            ThawEntryState.Disabled(ThawDisabledReason.READ_ONLY),
            BatchThawReducers.computeThawEntryState(mixedZones, mixedAdbPlan, false, true, adbReady),
        )

        val noChanPlan = ThawableTargets.classifyEntries(mixed, emptySet(), noChannel)
        assertEquals(
            ThawEntryState.ClickableNoChannel,
            BatchThawReducers.computeThawEntryState(mixedZones, noChanPlan, false, false, noChannel),
        )

        val onlyHide = listOf(frozen("com.hide", FreezeMethod.HIDE, ChannelId.ROOT))
        val onlyHideZones = HomeZones.partition(onlyHide)
        val onlyHidePlan = ThawableTargets.classifyEntries(onlyHide, emptySet(), adbReady)
        assertEquals(
            ThawEntryState.Disabled(ThawDisabledReason.CHANNEL_RESTRICTED_OR_UNKNOWN),
            BatchThawReducers.computeThawEntryState(onlyHideZones, onlyHidePlan, false, false, adbReady),
        )
    }

    @Test
    fun buildSummaryDerivesChannelActionTargetAndIgnoresBenignAlreadyThawed() {
        val prefConflict = ChannelManager.UndoRejection(
            ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT,
            ChannelId.ROOT, null, SettingsStore.ChannelPreference.SHIZUKU, ChannelAvailability.READY,
        )
        val unavail = ChannelManager.UndoRejection(
            ChannelManager.UndoRejectionReason.CHANNEL_UNAVAILABLE,
            ChannelId.ROOT, null, SettingsStore.ChannelPreference.AUTO, ChannelAvailability.NO_ROOT,
        )
        val ok = BatchThaw.ItemOutcome.succeeded(
            "com.ok", FreezeMethod.DISABLE, ActionResult.of(ActionStatus.OK, "com.ok", FreezeMethod.DISABLE, null),
        )
        val benign = BatchThaw.ItemOutcome.skipped("com.already", BatchThaw.SkipReason.ALREADY_THAWED)

        val allGood = BatchThawReducers.buildSummary(BatchThaw.BatchOutcome(listOf(ok, benign))) { it }
        assertEquals(1, allGood.succeededCount)
        assertTrue(allGood.issueItems.isEmpty())
        assertEquals(ChannelActionTarget.NONE, allGood.channelActionTarget)

        val prefSummary = BatchThawReducers.buildSummary(
            BatchThaw.BatchOutcome(
                listOf(
                    ok,
                    BatchThaw.ItemOutcome.skipped("com.pref", BatchThaw.SkipReason.CHANNEL_UNSUPPORTED, undoRejection = prefConflict),
                ),
            ),
        ) { "Label:$it" }
        assertEquals(ChannelActionTarget.SETTINGS, prefSummary.channelActionTarget)
        assertEquals("Label:com.pref", prefSummary.issueItems.single().label)

        val authSummary = BatchThawReducers.buildSummary(
            BatchThaw.BatchOutcome(
                listOf(
                    BatchThaw.ItemOutcome.skipped("com.nochan", BatchThaw.SkipReason.CHANNEL_UNAVAILABLE, undoRejection = unavail),
                ),
            ),
        ) { it }
        assertEquals(ChannelActionTarget.AUTH_GUIDE, authSummary.channelActionTarget)

        val genericFail = BatchThawReducers.buildSummary(
            BatchThaw.BatchOutcome(
                listOf(
                    BatchThaw.ItemOutcome.failed(
                        "com.fail", FreezeMethod.DISABLE,
                        ActionResult.of(ActionStatus.FAILED_UNCHANGED, "com.fail", FreezeMethod.DISABLE, "err"),
                    ),
                ),
            ),
        ) { it }
        assertEquals(ChannelActionTarget.NONE, genericFail.channelActionTarget)
    }
}
