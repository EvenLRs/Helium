package com.hai.helium

import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.MethodPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageInlineToggleChangesTest {
    private val pkg = "com.example.app"
    private val stashed = AppToggleState(true, false)
    private val both = AppToggleState(true, true)

    @Test
    fun togglingFreezeBuildsOnlyAFreezeChange() {
        val next = ManageDraft.toggleFreeze(both, actions(both))
        val change = changes(entry(), next).single()
        assertTrue(change.oldFrozen)
        assertFalse(change.newFrozen)
        assertTrue(change.oldIconHidden)
        assertTrue(change.newIconHidden)
    }

    @Test
    fun togglingFreezeBackToOriginalClearsChanges() {
        val next = ManageDraft.toggleFreeze(both, actions(both))
        val restored = ManageDraft.toggleFreeze(next, actions(next))
        assertTrue(changes(entry(), restored).isEmpty())
    }

    @Test
    fun turningOffOnlyStashCountsAsRemoval() {
        val next = ManageDraft.toggleStash(stashed, actions(stashed))
        val changes = changes(entry(frozen = false), next)
        val change = changes.single()
        assertFalse(change.newIconHidden)
        assertFalse(change.newFrozen)
        assertEquals(CountSummary(added = 0, removed = 1, modified = 0, cleared = 0), ManageDraft.summarizeCounts(changes))
    }

    @Test
    fun cancellingFreezeClearsExplicitRefreezeForExternallyThawedApp() {
        val original = entry(applied = AppliedState.EXTERNALLY_THAWED)
        val selection = setOf(pkg)
        assertTrue(changes(original, both, selection).single().explicitRefreeze)
        val next = ManageDraft.toggleFreeze(both, actions(both))
        val updatedSelection = ManageDraft.refreezeAfterToggle(pkg, next, selection)
        assertTrue(updatedSelection.isEmpty())
        assertFalse(changes(original, next, updatedSelection).single().explicitRefreeze)
    }

    private fun actions(toggle: AppToggleState?) = ManageDraft.rowActions(
        toggle, StashAvailability.AVAILABLE, MethodPolicy.Availability.AVAILABLE, canEdit = true,
    )

    private fun entry(frozen: Boolean = true, applied: AppliedState = AppliedState.FROZEN) =
        ManagedEntry.builder(pkg)
            .iconHidden(true)
            .frozen(frozen)
            .frozenBy(if (frozen) FreezeMethod.DISABLE else null)
            .applied(if (frozen) applied else AppliedState.NORMAL)
            .build()

    private fun changes(original: ManagedEntry, next: AppToggleState?, refreeze: Set<String> = emptySet()) =
        ManageDraft.buildChanges(
            originalEntries = mapOf(pkg to original),
            missingPackages = emptySet(),
            draftOverrides = mapOf(pkg to next),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = refreeze,
        )
}
