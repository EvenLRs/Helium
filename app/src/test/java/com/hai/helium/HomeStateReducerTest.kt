package com.hai.helium

import com.hai.helium.exec.Capabilities
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.HomeZones
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeStateReducerTest {

    @Test
    fun fabStateFollowsR09SixLevelPriority() {
        val emptyZones = HomeZones.partition(emptyList())
        val frozenEntry = ManagedEntry.builder("com.a").frozen(true).frozenBy(FreezeMethod.DISABLE).build()
        val withFrozen = HomeZones.partition(listOf(frozenEntry))

        val rootReady = ChannelStatus(
            ChannelAvailability.READY, Capabilities.fromUid(ChannelId.ROOT, 0),
            ChannelId.ROOT, true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )
        val adbReady = ChannelStatus(
            ChannelAvailability.READY, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000),
            ChannelId.SHIZUKU_ADB, false, false, ChannelAvailability.READY, 2000,
        )
        val noChannel = ChannelStatus(
            ChannelAvailability.NO_ROOT, null, null, false, false,
            ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )

        // 1. Frozen zone empty -> Hidden
        assertEquals(FabState.Hidden, HomeStateReducer.computeFabState(emptyZones, 1, false, rootReady, FreezeMethod.DISABLE))
        // 2. Busy -> DisabledBusy
        assertEquals(FabState.DisabledBusy, HomeStateReducer.computeFabState(withFrozen, 1, true, rootReady, FreezeMethod.DISABLE))
        // 3. Pending = 0 -> DisabledZero
        assertEquals(FabState.DisabledZero, HomeStateReducer.computeFabState(withFrozen, 0, false, rootReady, FreezeMethod.DISABLE))
        // 4. No effective channel -> ClickableNoChannel
        assertEquals(FabState.ClickableNoChannel, HomeStateReducer.computeFabState(withFrozen, 1, false, noChannel, FreezeMethod.DISABLE))
        // 5. Method unsupported by active channel (HIDE on adb, Q23) -> DisabledMethodUnsupported
        assertTrue(HomeStateReducer.computeFabState(withFrozen, 1, false, adbReady, FreezeMethod.HIDE) is FabState.DisabledMethodUnsupported)
        // 6. Enabled
        assertEquals(FabState.Enabled(2), HomeStateReducer.computeFabState(withFrozen, 2, false, rootReady, FreezeMethod.DISABLE))
    }

    @Test
    fun alertPriorityMatchesDesignIntegerOrder() {
        assertEquals(
            HomeAlert.UNCONFIRMED,
            HomeStateReducer.selectHighestAlert(
                loading = false, unconfirmed = true, unknownCount = 1, cannotThawCount = 1,
                methodUnavailable = true, frameworkConnected = false, synced = false,
                systemScopeMissing = true, injectedEmpty = true,
            ),
        )
        assertEquals(
            HomeAlert.APP_STATE_UNKNOWN,
            HomeStateReducer.selectHighestAlert(
                loading = false, unconfirmed = false, unknownCount = 1, cannotThawCount = 1,
                methodUnavailable = true, frameworkConnected = false, synced = false,
                systemScopeMissing = true, injectedEmpty = true,
            ),
        )
        assertEquals(
            HomeAlert.CANNOT_THAW,
            HomeStateReducer.selectHighestAlert(
                loading = false, unconfirmed = false, unknownCount = 0, cannotThawCount = 1,
                methodUnavailable = true, frameworkConnected = false, synced = false,
                systemScopeMissing = true, injectedEmpty = true,
            ),
        )
    }

    @Test
    fun cellBadgeReflectsEntryAndChannelState() {
        val thawed = ManagedEntry.builder("com.a").frozen(true).thawed(true).applied(AppliedState.THAWED).build()
        assertEquals(CellBadge.THAWING, HomeStateReducer.selectCellBadge(thawed, FreezeMethod.DISABLE, "com.a", true))
        assertEquals(CellBadge.THAWED, HomeStateReducer.selectCellBadge(thawed, FreezeMethod.DISABLE, null, true))
        assertEquals(CellBadge.CHANNEL_UNAVAILABLE, HomeStateReducer.selectCellBadge(thawed, FreezeMethod.DISABLE, null, false))

        val mismatch = ManagedEntry.builder("com.b").frozen(true).frozenBy(FreezeMethod.SUSPEND).build()
        assertEquals(CellBadge.MISMATCH, HomeStateReducer.selectCellBadge(mismatch, FreezeMethod.DISABLE, null, true))
        assertEquals(
            CellBadge.THAWING,
            HomeStateReducer.selectCellBadge(
                mismatch, FreezeMethod.DISABLE, thawingPkg = null, channelReady = true,
                thawingPkgs = setOf("com.b"),
            ),
        )
    }

    @Test
    fun freezingAndFailureBadgesFollowPriority() {
        fun badge(
            entry: ManagedEntry,
            thawing: String? = null,
            freezing: Boolean = false,
            failed: Boolean = false,
        ) = HomeStateReducer.selectCellBadge(
            entry, FreezeMethod.DISABLE, thawing, channelReady = true,
            freezingPkgs = if (freezing) setOf("a") else emptySet(),
            freezeFailedPkgs = if (failed) setOf("a") else emptySet(),
        )
        fun frozen(applied: AppliedState) = ManagedEntry.builder("a").frozen(true)
            .frozenBy(FreezeMethod.DISABLE).applied(applied).build()

        val unknown = frozen(AppliedState.UNKNOWN)
        assertEquals(CellBadge.THAWING, badge(unknown, thawing = "a", freezing = true, failed = true))
        assertEquals(CellBadge.FREEZING, badge(unknown, freezing = true, failed = true))
        assertEquals(CellBadge.UNKNOWN, badge(unknown, failed = true))
        assertEquals(CellBadge.FREEZE_FAILED, badge(frozen(AppliedState.EXTERNALLY_THAWED), failed = true))
        assertEquals(CellBadge.FREEZE_FAILED, badge(frozen(AppliedState.FROZEN), failed = true))

        val notFrozen = ManagedEntry.builder("a").iconHidden(true).build()
        assertEquals(CellBadge.NONE, badge(notFrozen, freezing = true, failed = true))
    }

    @Test
    fun inFlightApplyIgnoresUnknownAndUndoIntents() {
        fun intent(pkg: String, step: String, phase: ManagedStore.IntentPhase) = ManagedStore.IntentRecord(
            "id-$pkg", null, null, step, pkg, 0, "DISABLE", null, FreezeMethod.DISABLE, "NORMAL",
            ChannelId.ROOT, 0, 0L, 0L, phase,
        )
        val store = ManagedStore.Snapshot(
            1, ManagedStore.StoreState.LOADED,
            mapOf("unknown" to ManagedEntry.builder("unknown").frozen(true).applied(AppliedState.UNKNOWN).build()),
            null,
            listOf(
                intent("intent", "APPLY", ManagedStore.IntentPhase.INTENT),
                intent("issued", "APPLY", ManagedStore.IntentPhase.ISSUED),
                intent("recheck", "APPLY", ManagedStore.IntentPhase.PENDING_RECHECK),
                intent("done", "APPLY", ManagedStore.IntentPhase.COMMITTED),
                intent("undo", "UNDO", ManagedStore.IntentPhase.ISSUED),
                intent("unknown", "APPLY", ManagedStore.IntentPhase.ISSUED),
            ),
            null, null, null, null,
        )
        assertEquals(setOf("intent", "issued"), HomeStateReducer.inFlightApplyPkgs(store))
    }
}
