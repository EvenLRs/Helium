package com.hai.helium

import com.hai.helium.managed.MethodPolicy.Availability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageRowActionsTest {
    private val off = AppToggleState(false, false)
    private val stashed = AppToggleState(true, false)
    private val frozen = AppToggleState(false, true)
    private val both = AppToggleState(true, true)

    @Test
    fun availableStashCanBeEnabled() {
        val actions = actions(off)
        assertFalse(actions.stashOn)
        assertTrue(actions.stashEnabled)
        assertEquals(stashed, ManageDraft.toggleStash(off, actions))
    }

    @Test
    fun unavailableStashShowsPolicyReasonAndRejectsEnable() {
        for (availability in listOf(
            StashAvailability.DISCONNECTED, StashAvailability.SCOPE_MISSING, StashAvailability.NOT_INJECTED,
        )) {
            val actions = actions(off, stash = availability)
            assertFalse(actions.stashEnabled)
            assertEquals(availability, actions.stashBlocked)
            assertEquals(off, ManageDraft.toggleStash(off, actions))
        }
    }

    @Test
    fun stashedAppCanBeUnstashedWhenFrameworkDisconnects() {
        val actions = actions(both, stash = StashAvailability.DISCONNECTED)
        assertTrue(actions.stashOn)
        assertTrue(actions.stashEnabled)
        assertNull(actions.stashBlocked)
        assertEquals(frozen, ManageDraft.toggleStash(both, actions))
    }

    @Test
    fun unavailableChannelPreventsNewFreeze() {
        val actions = actions(stashed, freeze = Availability.NO_CHANNEL)
        assertFalse(actions.freezeOn)
        assertFalse(actions.freezeEnabled)
        assertEquals(Availability.NO_CHANNEL, actions.freezeBlocked)
        assertEquals(stashed, ManageDraft.toggleFreeze(stashed, actions))
    }

    @Test
    fun frozenAppCanBeUnfrozenWithoutAChannel() {
        val actions = actions(both, freeze = Availability.NO_CHANNEL)
        assertTrue(actions.freezeOn)
        assertTrue(actions.freezeEnabled)
        assertNull(actions.freezeBlocked)
        assertEquals(stashed, ManageDraft.toggleFreeze(both, actions))
    }

    @Test
    fun blockedFreezeShowsTheSpecificPolicyReason() {
        for (availability in listOf(
            Availability.HARD_PROTECTED, Availability.NO_GLOBAL_METHOD,
            Availability.UNSUPPORTED_BY_CHANNEL, Availability.PROTECTION_QUERY_FAILED,
        )) {
            val actions = actions(off, freeze = availability)
            assertFalse(actions.freezeEnabled)
            assertEquals(availability, actions.freezeBlocked)
            assertEquals(off, ManageDraft.toggleFreeze(off, actions))
        }
    }

    @Test
    fun turningOffOnlyStashRemovesAppFromDraft() {
        assertNull(ManageDraft.toggleStash(stashed, actions(stashed)))
    }

    @Test
    fun turningOffOnlyFreezeRemovesAppFromDraft() {
        assertNull(ManageDraft.toggleFreeze(frozen, actions(frozen)))
    }

    @Test
    fun turningOffStashPreservesFreeze() {
        assertEquals(frozen, ManageDraft.toggleStash(both, actions(both)))
    }

    @Test
    fun stashCanBeRestoredAfterBothTogglesAreTurnedOff() {
        assertEquals(stashed, ManageDraft.toggleStash(null, actions(null)))
    }

    @Test
    fun editingDisabledDoesNotCreateFalsePolicyReasons() {
        val actions = actions(off, canEdit = false)
        assertFalse(actions.stashEnabled)
        assertFalse(actions.freezeEnabled)
        assertNull(actions.stashBlocked)
        assertNull(actions.freezeBlocked)
    }

    @Test
    fun refreezeSelectionIsRemovedOnlyIfNextStateIsNotFrozen() {
        val selected = setOf("com.example.app", "com.example.other")
        val remaining = setOf("com.example.other")
        assertEquals(remaining, ManageDraft.refreezeAfterToggle("com.example.app", null, selected))
        assertEquals(remaining, ManageDraft.refreezeAfterToggle("com.example.app", stashed, selected))
        assertEquals(selected, ManageDraft.refreezeAfterToggle("com.example.app", both, selected))
        assertEquals(selected, ManageDraft.refreezeAfterToggle("com.example.app", frozen, selected))
    }

    @Test
    fun existingFreezeCanBeCancelledAfterAppBecomesHardProtected() {
        val actions = actions(both, freeze = Availability.HARD_PROTECTED)
        assertTrue(actions.freezeEnabled)
        assertNull(actions.freezeBlocked)
        assertEquals(stashed, ManageDraft.toggleFreeze(both, actions))
    }

    @Test
    fun editingDisabledStillReportsActualPolicyFailures() {
        val actions = actions(off, StashAvailability.SCOPE_MISSING, Availability.NO_CHANNEL, canEdit = false)
        assertEquals(StashAvailability.SCOPE_MISSING, actions.stashBlocked)
        assertEquals(Availability.NO_CHANNEL, actions.freezeBlocked)
    }

    @Test
    fun hardProtectionAlreadyShownInHeaderIsNotRepeated() {
        val actions = actions(off, freeze = Availability.HARD_PROTECTED)
        assertEquals(Availability.HARD_PROTECTED, actions.freezeBlocked)
        assertNull(manageActionBlockedReasonRes(actions, isProtectedHard = true))
    }

    @Test
    fun stashReasonIsShownWhenHeaderAlreadyExplainsHardProtection() {
        val actions = actions(off, StashAvailability.SCOPE_MISSING, Availability.HARD_PROTECTED)
        assertEquals(
            R.string.app_settings_stash_scope_missing,
            manageActionBlockedReasonRes(actions, isProtectedHard = true),
        )
    }

    @Test
    fun hardProtectionReasonTakesPriorityIfHeaderDoesNotShowIt() {
        val actions = actions(off, StashAvailability.DISCONNECTED, Availability.HARD_PROTECTED)
        assertEquals(
            R.string.app_settings_protected,
            manageActionBlockedReasonRes(actions, isProtectedHard = false),
        )
    }

    @Test
    fun headerProtectionDoesNotHideOtherFreezeFailures() {
        val actions = actions(off, StashAvailability.NOT_INJECTED, Availability.PROTECTION_QUERY_FAILED)
        assertEquals(
            R.string.fab_no_channel_body,
            manageActionBlockedReasonRes(actions, isProtectedHard = true),
        )
    }

    private fun actions(
        toggle: AppToggleState?,
        stash: StashAvailability = StashAvailability.AVAILABLE,
        freeze: Availability = Availability.AVAILABLE,
        canEdit: Boolean = true,
    ) = ManageDraft.rowActions(toggle, stash, freeze, canEdit)
}
