package com.hai.helium

import com.hai.helium.exec.Capabilities
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MethodUnavailableAlertTest {

    @Test
    fun q23MethodUnavailableTriggersPriority4AlertOnlyWhenChannelReadyAndUnsupported() {
        val adbReady = ChannelStatus(
            ChannelAvailability.READY, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000),
            ChannelId.SHIZUKU_ADB, false, false, ChannelAvailability.READY, 2000,
        )
        val noChannel = ChannelStatus(
            ChannelAvailability.NO_ROOT, null, null, false, false,
            ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )

        assertTrue(HomeStateReducer.isMethodUnavailable(FreezeMethod.HIDE, adbReady))
        assertFalse(HomeStateReducer.isMethodUnavailable(FreezeMethod.DISABLE, adbReady))
        assertFalse(HomeStateReducer.isMethodUnavailable(FreezeMethod.HIDE, noChannel))

        assertEquals(
            HomeAlert.METHOD_UNAVAILABLE,
            HomeStateReducer.selectHighestAlert(
                loading = false, unconfirmed = false, unknownCount = 0, cannotThawCount = 0,
                methodUnavailable = true, frameworkConnected = false, synced = false,
                systemScopeMissing = true, injectedEmpty = true,
            ),
        )
    }
}
