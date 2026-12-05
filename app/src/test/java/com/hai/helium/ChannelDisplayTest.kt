package com.hai.helium

import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelAvailability.READY
import com.hai.helium.exec.ChannelAvailability.SHIZUKU_NOT_INSTALLED
import com.hai.helium.exec.ChannelAvailability.SHIZUKU_NOT_RUNNING
import com.hai.helium.exec.ChannelAvailability.UNKNOWN_PROBING
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.SettingsStore.ChannelPreference
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelDisplayTest {
    @Test
    fun activeChannelNamesUseExactBrandSpelling() {
        assertEquals("Root", ChannelDisplay.activeChannelName(ChannelId.ROOT))
        assertEquals("Shizuku(Root)", ChannelDisplay.activeChannelName(ChannelId.SHIZUKU_ROOT))
        assertEquals("Shizuku(adb)", ChannelDisplay.activeChannelName(ChannelId.SHIZUKU_ADB))
    }

    @Test
    fun readyRootUsesRootHeadline() {
        val status = ChannelManager.selectChannel(ChannelPreference.ROOT, true, false, SHIZUKU_NOT_INSTALLED, -1)
        assertEquals(ChannelHeadline.Active("Root"), ChannelDisplay.headline(status))
    }

    @Test
    fun autoFallsBackToShizukuRootWhenSuIsUnavailable() {
        val status = ChannelManager.selectChannel(ChannelPreference.AUTO, false, false, READY, 0)
        assertEquals(ChannelHeadline.Active("Shizuku(Root)"), ChannelDisplay.headline(status))
    }

    @Test
    fun readyShizukuAdbUsesLowercaseAdbInHeadline() {
        val status = ChannelManager.selectChannel(ChannelPreference.SHIZUKU, false, false, READY, 2000)
        assertEquals(ChannelHeadline.Active("Shizuku(adb)"), ChannelDisplay.headline(status))
    }

    @Test
    fun nonReadyAvailabilityKeepsItsProblemHeadline() {
        for (availability in ChannelAvailability.entries.filter { it != READY }) {
            val status = ChannelStatus(availability, null, null, false, false, availability, -1)
            assertEquals(ChannelHeadline.Problem(availability), ChannelDisplay.headline(status))
        }
    }

    @Test
    fun probingAndReadyWithoutAnActiveChannelShowProbing() {
        val expected = ChannelHeadline.Problem(UNKNOWN_PROBING)
        assertEquals(expected, ChannelDisplay.headline(ChannelStatus.probing()))
        val invalidReady = ChannelStatus(READY, null, null, true, false, READY, -1)
        assertEquals(expected, ChannelDisplay.headline(invalidReady))
    }

    @Test
    fun importedChannelHasNoActiveNameAndShowsProbing() {
        val status = ChannelStatus(READY, null, ChannelId.EXTERNAL, false, false, READY, -1)
        assertEquals(null, ChannelDisplay.activeChannelName(ChannelId.EXTERNAL))
        assertEquals(ChannelHeadline.Problem(UNKNOWN_PROBING), ChannelDisplay.headline(status))
    }

    @Test
    fun headlineFollowsSelectedChannelAcrossPreferences() {
        data class Probes(val rootReady: Boolean, val shizukuState: ChannelAvailability, val uid: Int)
        val probes = listOf(
            Probes(true, READY, 0),
            Probes(true, READY, 2000),
            Probes(false, READY, 0),
            Probes(false, READY, 2000),
            Probes(true, SHIZUKU_NOT_RUNNING, -1),
            Probes(false, SHIZUKU_NOT_RUNNING, -1),
        )
        val root = ChannelHeadline.Active("Root")
        val shizukuRoot = ChannelHeadline.Active("Shizuku(Root)")
        val shizukuAdb = ChannelHeadline.Active("Shizuku(adb)")
        val noRoot = ChannelHeadline.Problem(ChannelAvailability.NO_ROOT)
        val noShizuku = ChannelHeadline.Problem(SHIZUKU_NOT_RUNNING)
        val expectedByPreference = mapOf(
            ChannelPreference.AUTO to listOf(root, root, shizukuRoot, shizukuAdb, root, noShizuku),
            ChannelPreference.ROOT to listOf(root, root, noRoot, noRoot, root, noRoot),
            ChannelPreference.SHIZUKU to listOf(shizukuRoot, shizukuAdb, shizukuRoot, shizukuAdb, noShizuku, noShizuku),
        )
        for ((preference, expected) in expectedByPreference) {
            probes.zip(expected).forEach { (probe, headline) ->
                val status = ChannelManager.selectChannel(preference, probe.rootReady, false, probe.shizukuState, probe.uid)
                assertEquals("$preference / $probe", headline, ChannelDisplay.headline(status))
            }
        }
    }
}
