package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.exec.Capabilities;

import org.junit.Test;

import java.util.Collections;

public class ProtectedPackagesTest {

    @Test
    public void classifiesHardWarnNoneAndDynamicHomeIme() {
        ProtectedPackages.ProtectionSnapshot snap = ProtectedPackages.ProtectionSnapshot.of(
                Collections.singleton("com.custom.ime"), false);

        assertEquals(ProtectedPackages.ProtectionLevel.HARD,
                ProtectedPackages.classify("com.android.systemui", true, snap));
        assertEquals(ProtectedPackages.ProtectionLevel.HARD,
                ProtectedPackages.classify("com.custom.ime", false, snap));
        assertEquals(ProtectedPackages.ProtectionLevel.WARN,
                ProtectedPackages.classify("com.miui.gallery", true, snap));
        assertEquals(ProtectedPackages.ProtectionLevel.NONE,
                ProtectedPackages.classify("com.example.user", false, snap));
    }

    @Test
    public void forceStopPolicyAndMethodPolicyRespectHardAndQueryFailed() {
        ProtectedPackages.ProtectionSnapshot hardSnap = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), false);
        assertFalse(ForceStopPolicy.allowed("com.android.systemui", hardSnap));
        assertTrue(ForceStopPolicy.allowed("com.example.user", hardSnap));

        ProtectedPackages.ProtectionSnapshot failedSnap = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        assertFalse(ForceStopPolicy.allowed("com.example.user", failedSnap));

        assertEquals(MethodPolicy.Availability.PROTECTION_QUERY_FAILED,
                MethodPolicy.evaluateForApp(FreezeMethod.DISABLE,
                        Capabilities.fromUid(ChannelId.ROOT, 0),
                        ProtectedPackages.ProtectionLevel.NONE, true));
        assertEquals(MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL,
                MethodPolicy.evaluateForApp(FreezeMethod.HIDE,
                        Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000),
                        ProtectedPackages.ProtectionLevel.NONE, false));
    }
}
