package com.hai.helium

import com.hai.helium.exec.Capabilities
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ProtectedPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageDraftTest {

    @Test
    fun userAndSystemDefaultsFollowQ16AndQn() {
        val rootCap = Capabilities.fromUid(ChannelId.ROOT, 0)
        val prot = ProtectedPackages.ProtectionSnapshot.of(emptySet(), false)

        val userPrefill = ManageDraft.computeDefaultPrefill(
            "com.example.user", false, true, true, true, false,
            FreezeMethod.DISABLE, rootCap, prot,
        )
        assertTrue(userPrefill.iconHidden)
        assertTrue(userPrefill.frozen)

        val sysPrefill = ManageDraft.computeDefaultPrefill(
            "com.miui.gallery", true, true, true, true, false,
            FreezeMethod.DISABLE, rootCap, prot,
        )
        assertTrue(sysPrefill.iconHidden)
        assertFalse(sysPrefill.frozen)

        // Q-N: LSPosed unavailable + no channel -> both off -> BOTH_OFF_BLOCKED
        val blockedPrefill = ManageDraft.computeDefaultPrefill(
            "com.example.user", false, false, true, true, false,
            null, null, prot,
        )
        assertFalse(blockedPrefill.iconHidden)
        assertFalse(blockedPrefill.frozen)
        assertTrue(blockedPrefill.lsposedUnavailableHint)
        assertEquals(
            AddDraftResult.BOTH_OFF_BLOCKED,
            ManageDraft.tapRow("com.example.user", null, blockedPrefill) {},
        )
    }

    @Test
    fun buildChangesOnlyIncludesClearedMissingEntries() {
        val missingEntry = ManagedEntry.implicitHidden("com.gone")
        val changes = ManageDraft.buildChanges(
            originalEntries = mapOf("com.gone" to missingEntry),
            missingPackages = setOf("com.gone"),
            draftOverrides = emptyMap(),
            clearMissing = setOf("com.gone"),
            systemPackages = emptySet(),
        )
        assertEquals(1, changes.size)
        assertTrue(changes[0].isMissing)
        assertTrue(changes[0].clearMissing)
    }
}
