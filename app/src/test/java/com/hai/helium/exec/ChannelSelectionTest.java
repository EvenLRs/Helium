package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.SettingsStore;

import org.junit.Test;

public class ChannelSelectionTest {

    @Test
    public void autoPrefersRootThenShizukuRootThenShizukuAdb() {
        ChannelStatus s1 = ChannelManager.selectChannel(
                SettingsStore.ChannelPreference.AUTO, true, false, ChannelAvailability.READY, 2000);
        assertEquals(ChannelId.ROOT, s1.activeChannel);
        assertTrue(s1.capabilities.supports(FreezeMethod.HIDE));

        ChannelStatus s2 = ChannelManager.selectChannel(
                SettingsStore.ChannelPreference.AUTO, false, false, ChannelAvailability.READY, 0);
        assertEquals(ChannelId.SHIZUKU_ROOT, s2.activeChannel);
        assertTrue(s2.capabilities.supports(FreezeMethod.HIDE));

        ChannelStatus s3 = ChannelManager.selectChannel(
                SettingsStore.ChannelPreference.AUTO, false, false, ChannelAvailability.READY, 2000);
        assertEquals(ChannelId.SHIZUKU_ADB, s3.activeChannel);
        assertFalse(s3.capabilities.supports(FreezeMethod.HIDE));
    }

    @Test
    public void undoDoesNotAutoSwitchChannelWithoutOneShotConsent() {
        ChannelStatus shizukuReady = ChannelManager.selectChannel(
                SettingsStore.ChannelPreference.SHIZUKU, false, false, ChannelAvailability.READY, 2000);
        Operation undo = Operation.undo(FreezeMethod.DISABLE, "com.a", 0, 0);

        assertNull(ChannelManager.resolveTargetChannel(undo, shizukuReady, ChannelId.ROOT, null));
        assertEquals(ChannelId.SHIZUKU_ADB,
                ChannelManager.resolveTargetChannel(undo, shizukuReady, ChannelId.ROOT,
                        new ChannelManager.OneShotConsent(ChannelId.SHIZUKU_ADB)));
    }

    @Test
    public void autoCannotOfferOrUseAdbToUndoRootSuspension() {
        ChannelStatus adbOnly = ChannelManager.selectChannel(
                SettingsStore.ChannelPreference.AUTO, false, false, ChannelAvailability.READY, 2000);
        Operation undo = Operation.undo(FreezeMethod.SUSPEND, "com.a", 0, 0);
        var rejection = ChannelManager.undoRejection(adbOnly, ChannelId.ROOT, undo.method);
        assertEquals(ChannelManager.UndoRejectionReason.CHANNEL_UNAVAILABLE, rejection.reason());
        assertNull(rejection.alternative());
        assertNull(ChannelManager.resolveTargetChannel(undo, adbOnly, ChannelId.ROOT,
                new ChannelManager.OneShotConsent(ChannelId.SHIZUKU_ADB)));
    }

    @Test
    public void autoCanOfferAdbToUndoRootDisableAndUseItOnlyWithConsent() {
        ChannelStatus adbOnly = ChannelManager.selectChannel(
                SettingsStore.ChannelPreference.AUTO, false, false, ChannelAvailability.READY, 2000);
        Operation undo = Operation.undo(FreezeMethod.DISABLE, "com.a", 0, 0);
        var rejection = ChannelManager.undoRejection(adbOnly, ChannelId.ROOT, undo.method);
        assertEquals(ChannelManager.UndoRejectionReason.CHANNEL_UNAVAILABLE, rejection.reason());
        assertEquals(ChannelId.SHIZUKU_ADB, rejection.alternative());
        assertNull(ChannelManager.resolveTargetChannel(undo, adbOnly, ChannelId.ROOT, null));
        assertEquals(ChannelId.SHIZUKU_ADB, ChannelManager.resolveTargetChannel(undo, adbOnly, ChannelId.ROOT,
                new ChannelManager.OneShotConsent(ChannelId.SHIZUKU_ADB)));
    }

    @Test
    public void autoStaysProbingOnlyWhileARootProbeIsInFlight() {
        for (ChannelAvailability shizuku : new ChannelAvailability[] {
                ChannelAvailability.SHIZUKU_NOT_RUNNING,
                ChannelAvailability.SHIZUKU_NO_PERMISSION,
                ChannelAvailability.SHIZUKU_NOT_INSTALLED}) {
            ChannelStatus pending = ChannelManager.selectChannel(SettingsStore.ChannelPreference.AUTO,
                    ChannelAvailability.UNKNOWN_PROBING, true, shizuku, -1);
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, pending.availability);
            assertEquals(shizuku, pending.shizukuState);
        }
        ChannelStatus notProbing = ChannelManager.selectChannel(SettingsStore.ChannelPreference.AUTO,
                ChannelAvailability.UNKNOWN_PROBING, false, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        assertEquals(ChannelAvailability.SHIZUKU_NOT_RUNNING, notProbing.availability);
        ChannelStatus granted = ChannelManager.selectChannel(SettingsStore.ChannelPreference.AUTO,
                ChannelAvailability.READY, false, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        assertEquals(ChannelAvailability.READY, granted.availability);
        ChannelStatus denied = ChannelManager.selectChannel(SettingsStore.ChannelPreference.AUTO,
                ChannelAvailability.ROOT_DENIED, false, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        assertEquals(ChannelAvailability.ROOT_DENIED, denied.availability);
        ChannelStatus explicit = ChannelManager.selectChannel(SettingsStore.ChannelPreference.SHIZUKU,
                ChannelAvailability.UNKNOWN_PROBING, true, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        assertEquals(ChannelAvailability.SHIZUKU_NOT_RUNNING, explicit.availability);
    }
}
