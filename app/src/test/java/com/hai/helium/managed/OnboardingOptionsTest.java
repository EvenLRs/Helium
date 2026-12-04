package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;

import com.hai.helium.exec.Capabilities;

import org.junit.Test;

public class OnboardingOptionsTest {

    @Test
    public void optionsMatchChannelCapabilitiesAndAdbExcludesHide() {
        Capabilities rootCap = Capabilities.fromUid(ChannelId.ROOT, 0);
        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, rootCap));
        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateMethodOption(FreezeMethod.HIDE, rootCap));
        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateMethodOption(FreezeMethod.SUSPEND, rootCap));

        Capabilities adbCap = Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000);
        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, adbCap));
        assertEquals(MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL,
                MethodPolicy.evaluateMethodOption(FreezeMethod.HIDE, adbCap));
        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateMethodOption(FreezeMethod.SUSPEND, adbCap));
    }
}
