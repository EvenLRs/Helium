package com.hai.helium

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import com.hai.helium.managed.MethodPolicy.Availability.*
import org.junit.Assert.assertEquals
import org.junit.Test

class ManageDensityTest {
    private val available = StashAvailability.AVAILABLE
    private val disconnected = StashAvailability.DISCONNECTED
    private val off = AppToggleState(false, false)
    private val stash = AppToggleState(true, false)
    private val freeze = AppToggleState(false, true)
    private val both = AppToggleState(true, true)

    @Test
    fun whitespaceQueryCanCollapseWhenUnfocusedAndScrollable() {
        assertEquals(true, manageControlsCanCollapse(" \t", searchFocused = false, canScroll = true))
    }

    @Test
    fun activeSearchOrShortListKeepsControlsExpanded() {
        assertEquals(false, manageControlsCanCollapse("Termux", searchFocused = false, canScroll = true))
        assertEquals(false, manageControlsCanCollapse("", searchFocused = true, canScroll = true))
        assertEquals(false, manageControlsCanCollapse("", searchFocused = false, canScroll = false))
    }

    @Test fun availablePoliciesShowNothing() = assertEquals(emptyList<Int>(), manageGlobalBlockedReasons(AVAILABLE, available))
    @Test fun missingChannel() = assertEquals(listOf(R.string.fab_no_channel_body), manageGlobalBlockedReasons(NO_CHANNEL, available))
    @Test fun absentMethod() = assertEquals(listOf(R.string.app_settings_freeze_unselected), manageGlobalBlockedReasons(NO_GLOBAL_METHOD, available))
    @Test fun unsupportedMethod() = assertEquals(listOf(R.string.channel_cap_adb_note), manageGlobalBlockedReasons(UNSUPPORTED_BY_CHANNEL, available))
    @Test fun protectionQueryFailure() = assertEquals(listOf(R.string.fab_no_channel_body), manageGlobalBlockedReasons(PROTECTION_QUERY_FAILED, available))
    @Test fun disconnectedFramework() = assertEquals(listOf(R.string.app_settings_lsposed_needed), manageGlobalBlockedReasons(AVAILABLE, disconnected))
    @Test fun missingScope() = assertEquals(listOf(R.string.app_settings_stash_scope_missing), manageGlobalBlockedReasons(AVAILABLE, StashAvailability.SCOPE_MISSING))
    @Test fun missingInjection() = assertEquals(listOf(R.string.app_settings_stash_not_injected), manageGlobalBlockedReasons(AVAILABLE, StashAvailability.NOT_INJECTED))
    @Test fun bothReasonsShowFreezeFirst() = assertEquals(listOf(R.string.channel_cap_adb_note, R.string.app_settings_lsposed_needed), manageGlobalBlockedReasons(UNSUPPORTED_BY_CHANNEL, disconnected))

    @Test fun stashAdds() = assertEquals(R.string.manage_mark_add, manageRowDraftMark(null, stash))
    @Test fun freezeAdds() = assertEquals(R.string.manage_mark_add, manageRowDraftMark(off, freeze))
    @Test fun bothOffRemoves() = assertEquals(R.string.manage_mark_remove, manageRowDraftMark(both, null))
    @Test fun oneOffModifies() = assertEquals(R.string.manage_mark_modify, manageRowDraftMark(both, stash))
    @Test fun switchingDimensionsModifies() = assertEquals(R.string.manage_mark_modify, manageRowDraftMark(stash, freeze))
    @Test fun unchangedHasNoMark() = assertEquals(null, manageRowDraftMark(stash, stash))
    @Test fun offAndAbsentAreEquivalent() = assertEquals(null, manageRowDraftMark(null, off))
    @Test fun refreezeMarkTakesPriorityOverModify() = assertEquals(R.string.badge_will_refreeze, manageRowDraftMark(freeze, both, markedRefreeze = true))
    @Test fun clearMarkForMissingEntry() = assertEquals(R.string.manage_mark_clear, manageRowDraftMark(freeze, null, markedClear = true))

    @Test fun onlyItemHasAllOuterCorners() = assertEquals(RoundedCornerShape(20.dp), groupedItemShape(0, 1, 1))
    @Test fun firstInColumnRoundsTop() = assertEquals(RoundedCornerShape(20.dp, 20.dp, 4.dp, 4.dp), groupedItemShape(0, 3, 1))
    @Test fun middleHasAllInnerCorners() = assertEquals(RoundedCornerShape(4.dp), groupedItemShape(1, 3, 1))
    @Test fun lastInColumnRoundsBottom() = assertEquals(RoundedCornerShape(4.dp, 4.dp, 20.dp, 20.dp), groupedItemShape(2, 3, 1))
    @Test fun rightColumnHasIndependentTop() = assertEquals(RoundedCornerShape(20.dp, 20.dp, 4.dp, 4.dp), groupedItemShape(1, 5, 2))
    @Test fun rightColumnHasIndependentBottom() = assertEquals(RoundedCornerShape(4.dp, 4.dp, 20.dp, 20.dp), groupedItemShape(3, 5, 2))
    @Test fun sparseSecondColumnCanHaveOneItem() = assertEquals(RoundedCornerShape(20.dp), groupedItemShape(1, 3, 2))
}
