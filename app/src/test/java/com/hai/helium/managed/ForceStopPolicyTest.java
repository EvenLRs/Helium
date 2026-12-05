package com.hai.helium.managed;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

public class ForceStopPolicyTest {

    @Test
    public void deniesHardProtectedAndQueryFailureAllowsWarnAndNone() {
        ProtectedPackages.ProtectionSnapshot normalSnap = ProtectedPackages.ProtectionSnapshot.of(
                Collections.singleton("com.dynamic.home"), false);
        assertFalse(ForceStopPolicy.allowed("com.android.systemui", normalSnap));
        assertFalse(ForceStopPolicy.allowed("com.dynamic.home", normalSnap));
        assertTrue(ForceStopPolicy.allowed("com.miui.gallery", normalSnap));
        assertTrue(ForceStopPolicy.allowed("com.example.user", normalSnap));

        ProtectedPackages.ProtectionSnapshot failedSnap = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        assertFalse(ForceStopPolicy.allowed("com.example.user", failedSnap));
        assertTrue(ForceStopPolicy.evaluate("com.example.user", failedSnap).queryFailed);
    }
}
