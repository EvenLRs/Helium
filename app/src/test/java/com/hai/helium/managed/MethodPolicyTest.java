package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;

import com.hai.helium.exec.Capabilities;

import org.junit.Test;

public class MethodPolicyTest {

    @Test
    public void evaluatesAllAvailabilityBranches() {
        Capabilities rootCap = Capabilities.fromUid(ChannelId.ROOT, 0);
        Capabilities adbCap = Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000);

        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateForApp(FreezeMethod.DISABLE, rootCap,
                        ProtectedPackages.ProtectionLevel.NONE, false));
        assertEquals(MethodPolicy.Availability.HARD_PROTECTED,
                MethodPolicy.evaluateForApp(FreezeMethod.DISABLE, rootCap,
                        ProtectedPackages.ProtectionLevel.HARD, false));
        assertEquals(MethodPolicy.Availability.PROTECTION_QUERY_FAILED,
                MethodPolicy.evaluateForApp(FreezeMethod.DISABLE, rootCap,
                        ProtectedPackages.ProtectionLevel.NONE, true));
        assertEquals(MethodPolicy.Availability.NO_CHANNEL,
                MethodPolicy.evaluateForApp(FreezeMethod.DISABLE, null,
                        ProtectedPackages.ProtectionLevel.NONE, false));
        assertEquals(MethodPolicy.Availability.NO_GLOBAL_METHOD,
                MethodPolicy.evaluateForApp(null, rootCap,
                        ProtectedPackages.ProtectionLevel.NONE, false));
        assertEquals(MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL,
                MethodPolicy.evaluateForApp(FreezeMethod.HIDE, adbCap,
                        ProtectedPackages.ProtectionLevel.NONE, false));
    }

    @Test
    public void evaluatesMethodOptionAgainstCapabilities() {
        Capabilities adbCap = Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000);
        assertEquals(MethodPolicy.Availability.AVAILABLE,
                MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, adbCap));
        assertEquals(MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL,
                MethodPolicy.evaluateMethodOption(FreezeMethod.HIDE, adbCap));
        assertEquals(MethodPolicy.Availability.NO_CHANNEL,
                MethodPolicy.evaluateMethodOption(FreezeMethod.DISABLE, null));
    }
}
