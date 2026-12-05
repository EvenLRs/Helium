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
import com.hai.helium.managed.ManagedView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FabStateTest {

    private val frozenZone = HomeZones.partition(
        listOf(ManagedEntry.builder("com.a").frozen(true).frozenBy(FreezeMethod.DISABLE).build()),
    )
    private val emptyZones = HomeZones.partition(emptyList())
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
    private val emptyCapReady = ChannelStatus(
        ChannelAvailability.READY, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 99999),
        ChannelId.SHIZUKU_ADB, false, false, ChannelAvailability.READY, 99999,
    )

    @Test
    fun level1_hiddenWhenFrozenZoneEmpty() {
        assertEquals(FabState.Hidden, HomeStateReducer.computeFabState(emptyZones, 1, false, rootReady, FreezeMethod.DISABLE))
    }

    @Test
    fun level2_disabledWhenOperationBusy() {
        assertEquals(FabState.DisabledBusy, HomeStateReducer.computeFabState(frozenZone, 1, true, rootReady, FreezeMethod.DISABLE))
    }

    @Test
    fun level3_disabledWhenPendingZero() {
        assertEquals(FabState.DisabledZero, HomeStateReducer.computeFabState(frozenZone, 0, false, rootReady, FreezeMethod.DISABLE))
    }

    @Test
    fun level4_clickableNoChannelWhenCapabilitiesEmpty() {
        assertEquals(FabState.ClickableNoChannel, HomeStateReducer.computeFabState(frozenZone, 1, false, noChannel, FreezeMethod.DISABLE))
    }

    @Test
    fun level5_disabledMethodUnsupportedForQ23() {
        assertTrue(HomeStateReducer.computeFabState(frozenZone, 1, false, adbReady, FreezeMethod.HIDE) is FabState.DisabledMethodUnsupported)
    }

    @Test
    fun level6_enabledWithPendingCount() {
        assertEquals(FabState.Enabled(3), HomeStateReducer.computeFabState(frozenZone, 3, false, rootReady, FreezeMethod.DISABLE))
    }

    @Test
    fun overlap_busyBeatsZeroAndNoChannelAndQ23() {
        assertEquals(FabState.DisabledBusy, HomeStateReducer.computeFabState(frozenZone, 0, true, noChannel, FreezeMethod.HIDE))
    }

    @Test
    fun overlap_emptyCapabilitiesBeatsQ23Unsupported() {
        assertEquals(FabState.ClickableNoChannel, HomeStateReducer.computeFabState(frozenZone, 1, false, emptyCapReady, FreezeMethod.HIDE))
    }

    @Test
    fun externalThawEnablesFabOnItsOwn() {
        val view = viewOf(external())
        assertEquals(1, HomeStateReducer.pendingCount(view))
        assertEquals(FabState.Enabled(1), fab(view))
    }

    @Test
    fun externalAndTemporaryThawsBothCount() {
        val temporary = ManagedEntry.builder("com.temp").frozen(true).thawed(true).applied(AppliedState.THAWED).build()
        assertEquals(FabState.Enabled(2), fab(viewOf(external(), temporary)))
    }

    @Test
    fun pendingExternalThawStillRequiresMethodSupport() {
        assertTrue(fab(viewOf(external()), adbReady, FreezeMethod.HIDE) is FabState.DisabledMethodUnsupported)
    }

    private fun external() = ManagedEntry.builder("com.ext").frozen(true)
        .applied(AppliedState.EXTERNALLY_THAWED).build()

    private fun viewOf(vararg entries: ManagedEntry): ManagedView = ManagedView.build(
        HiddenSet(),
        ManagedStore.Snapshot(
            1, ManagedStore.StoreState.LOADED, entries.associateBy { it.packageName },
            null, null, null, null, null, null,
        ),
        emptySet(),
    )

    private fun fab(
        view: ManagedView, channel: ChannelStatus = rootReady, method: FreezeMethod = FreezeMethod.DISABLE,
    ) = HomeStateReducer.computeFabState(
        HomeZones.partition(view.activeEntries()), HomeStateReducer.pendingCount(view), false, channel, method,
    )
}
