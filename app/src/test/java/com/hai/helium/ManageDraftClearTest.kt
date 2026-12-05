package com.hai.helium

import com.hai.helium.managed.ManagedEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageDraftClearTest {

    @Test
    fun markUndoAndClearAllMissingEntries() {
        val m1 = ManagedEntry.implicitHidden("com.gone.a")
        val m2 = ManagedEntry.implicitHidden("com.gone.b")
        val orig = mapOf("com.gone.a" to m1, "com.gone.b" to m2)
        val missing = setOf("com.gone.a", "com.gone.b")

        // None marked -> no changes
        assertTrue(ManageDraft.buildChanges(orig, missing, emptyMap(), emptySet(), emptySet()).isEmpty())

        // Mark m1 -> 1 clear change
        val one = ManageDraft.buildChanges(orig, missing, emptyMap(), setOf("com.gone.a"), emptySet())
        assertEquals(1, one.size)
        assertEquals("com.gone.a", one[0].packageName)
        assertTrue(one[0].clearMissing)

        // Clear all -> 2 clear changes
        val all = ManageDraft.buildChanges(orig, missing, emptyMap(), missing, emptySet())
        assertEquals(2, all.size)
    }
}
