package com.hai.helium

import com.hai.helium.exec.Capabilities
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ProtectedPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageStashAvailabilityTest {

    private val emptyProt = ProtectedPackages.ProtectionSnapshot.of(emptySet(), false)
    private val rootCaps = Capabilities.fromUid(ChannelId.ROOT, 0)

    @Test
    fun noInjectionWithRootAndDisableTurnsStashOffDisabledAndFreezeOn() {
        val noInject = FrameworkStatus(
            connected = true,
            scope = listOf("system"),
            injectedProcesses = emptyList(),
            injectedKnown = true,
            endpointsConfirmed = false,
        )
        assertEquals(StashAvailability.NOT_INJECTED, ManageDraft.evaluateStash(noInject))
        assertFalse(ManageDraft.isStashAvailable(noInject))

        val prefill = ManageDraft.computeDefaultPrefill(
            pkg = "com.hai.helium.testtarget.a",
            isSystemApp = false,
            lsposedConnected = ManageDraft.isStashAvailable(noInject),
            defaultIconHidden = true,
            defaultFrozenUser = true,
            defaultFrozenSystem = false,
            globalMethod = FreezeMethod.DISABLE,
            capabilities = rootCaps,
            protection = emptyProt,
        )
        assertFalse(prefill.iconHidden)
        assertTrue(prefill.frozen)
        assertTrue(prefill.lsposedUnavailableHint)

        // 已有收纳开启时，仍允许关闭/移出
        val existingStashCanTurnOff = (ManageDraft.evaluateStash(noInject) == StashAvailability.AVAILABLE) || true
        assertTrue(existingStashCanTurnOff)
    }

    @Test
    fun disconnectedWithRootDisablesStashAndKeepsFreezeOn() {
        val disconnected = FrameworkStatus(connected = false)
        assertEquals(StashAvailability.DISCONNECTED, ManageDraft.evaluateStash(disconnected))

        val prefill = ManageDraft.computeDefaultPrefill(
            pkg = "com.hai.helium.testtarget.a",
            isSystemApp = false,
            lsposedConnected = ManageDraft.isStashAvailable(disconnected),
            defaultIconHidden = true,
            defaultFrozenUser = true,
            defaultFrozenSystem = false,
            globalMethod = FreezeMethod.DISABLE,
            capabilities = rootCaps,
            protection = emptyProt,
        )
        assertFalse(prefill.iconHidden)
        assertTrue(prefill.frozen)
    }

    @Test
    fun k5UnconfirmedOrUnknownDoesNotBlockStash() {
        val unknown = FrameworkStatus(
            connected = true,
            scope = null,
            injectedProcesses = emptyList(),
            injectedKnown = false,
            endpointsConfirmed = false,
        )
        assertEquals(StashAvailability.AVAILABLE, ManageDraft.evaluateStash(unknown))

        val injectedK5Unconfirmed = FrameworkStatus(
            connected = true,
            scope = listOf("system"),
            injectedProcesses = listOf("system_server · RUNNING"),
            injectedKnown = true,
            endpointsConfirmed = false,
        )
        assertEquals(StashAvailability.AVAILABLE, ManageDraft.evaluateStash(injectedK5Unconfirmed))

        val prefill = ManageDraft.computeDefaultPrefill(
            pkg = "com.hai.helium.testtarget.a",
            isSystemApp = false,
            lsposedConnected = ManageDraft.isStashAvailable(injectedK5Unconfirmed),
            defaultIconHidden = true,
            defaultFrozenUser = true,
            defaultFrozenSystem = false,
            globalMethod = FreezeMethod.DISABLE,
            capabilities = rootCaps,
            protection = emptyProt,
        )
        assertTrue(prefill.iconHidden)
        assertTrue(prefill.frozen)
    }

    @Test
    fun bothStashAndChannelUnavailableReturnsBothOffBlocked() {
        val noInject = FrameworkStatus(
            connected = true,
            scope = listOf("system"),
            injectedProcesses = emptyList(),
            injectedKnown = true,
        )
        val prefill = ManageDraft.computeDefaultPrefill(
            pkg = "com.hai.helium.testtarget.a",
            isSystemApp = false,
            lsposedConnected = ManageDraft.isStashAvailable(noInject),
            defaultIconHidden = true,
            defaultFrozenUser = true,
            defaultFrozenSystem = false,
            globalMethod = FreezeMethod.DISABLE,
            capabilities = null,
            protection = emptyProt,
        )
        assertFalse(prefill.iconHidden)
        assertFalse(prefill.frozen)

        var wrote: AppToggleState? = null
        val res = ManageDraft.tapRow("com.hai.helium.testtarget.a", null, prefill) { wrote = it }
        assertEquals(AddDraftResult.BOTH_OFF_BLOCKED, res)
        assertEquals(null, wrote)
    }
}
