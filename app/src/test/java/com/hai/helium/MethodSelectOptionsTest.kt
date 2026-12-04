package com.hai.helium

import com.hai.helium.exec.Capabilities
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.MethodPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class MethodSelectOptionsTest {

    @Test
    fun rootEnablesAllThreeWhileAdbDisablesHide() {
        val rootCap = Capabilities.fromUid(ChannelId.ROOT, 0)
        assertEquals(MethodPolicy.Availability.AVAILABLE, MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, rootCap))
        assertEquals(MethodPolicy.Availability.AVAILABLE, MethodPolicy.evaluateMethodOption(FreezeMethod.HIDE, rootCap))
        assertEquals(MethodPolicy.Availability.AVAILABLE, MethodPolicy.evaluateMethodOption(FreezeMethod.SUSPEND, rootCap))

        val adbCap = Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000)
        assertEquals(MethodPolicy.Availability.AVAILABLE, MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, adbCap))
        assertEquals(MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL, MethodPolicy.evaluateMethodOption(FreezeMethod.HIDE, adbCap))
        assertEquals(MethodPolicy.Availability.AVAILABLE, MethodPolicy.evaluateMethodOption(FreezeMethod.SUSPEND, adbCap))

        assertEquals(MethodPolicy.Availability.NO_CHANNEL, MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, null))
    }
}
