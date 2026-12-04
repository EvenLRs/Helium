package com.hai.helium

import com.hai.helium.action.TransitionPlanner
import com.hai.helium.managed.FreezeMethod
import org.junit.Assert.assertEquals
import org.junit.Test

class ManageSummaryCountsTest {
    private val added = change("added", newStash = true)
    private val removed = change("removed", oldStash = true)
    private val modified = change("modified", oldStash = true, newStash = true, newFreeze = true)
    private val refrozen = change("refrozen", oldFreeze = true, newFreeze = true, refreeze = true)
    private val cleared = change("missing", oldStash = true, oldFreeze = true, clear = true)

    @Test
    fun newListEntryCountsAsAdded() {
        assertEquals(CountSummary(1, 0, 0, 0), ManageDraft.summarizeCounts(listOf(added)))
    }

    @Test
    fun existingEntryWithBothTogglesOffCountsAsRemoved() {
        assertEquals(CountSummary(0, 1, 0, 0), ManageDraft.summarizeCounts(listOf(removed)))
    }

    @Test
    fun changingOneToggleWhileKeepingEntryCountsAsModified() {
        assertEquals(CountSummary(0, 0, 1, 0), ManageDraft.summarizeCounts(listOf(modified)))
    }

    @Test
    fun explicitRefreezeCountsAsModifiedEvenWithUnchangedToggles() {
        assertEquals(CountSummary(0, 0, 1, 0), ManageDraft.summarizeCounts(listOf(refrozen)))
    }

    @Test
    fun clearingMissingEntryCountsOnlyAsCleared() {
        assertEquals(CountSummary(0, 0, 0, 1), ManageDraft.summarizeCounts(listOf(cleared)))
    }

    @Test
    fun mixedBatchCountsEachChangeOnce() {
        val changes = listOf(modified, cleared, added, refrozen, removed)
        assertEquals(CountSummary(1, 1, 2, 1), ManageDraft.summarizeCounts(changes))
    }

    private fun change(
        pkg: String,
        oldStash: Boolean = false,
        oldFreeze: Boolean = false,
        newStash: Boolean = false,
        newFreeze: Boolean = false,
        clear: Boolean = false,
        refreeze: Boolean = false,
    ) = TransitionPlanner.AppChange(
        "com.example.$pkg", oldStash, oldFreeze, if (oldFreeze) FreezeMethod.DISABLE else null,
        newStash, newFreeze, false, clear, clear, null, refreeze,
    )
}
