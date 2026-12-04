package com.hai.helium.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.biometric.BiometricPrompt;
import androidx.fragment.app.FragmentActivity;

import com.hai.helium.FakeSharedPreferences;

import org.junit.Test;

public class AuthGateTest {

    private static class FakeAuthenticator implements BiometricAuthenticator {
        BiometricAvailability availability = BiometricAvailability.AVAILABLE;
        Callback lastCallback;
        int authenticateCount = 0;

        @Override
        public BiometricAvailability checkAvailability() {
            return availability;
        }

        @Override
        public Handle authenticate(FragmentActivity activity, String title, String subtitle,
                                   String negativeButtonText, Callback callback) {
            authenticateCount++;
            lastCallback = callback;
            return () -> {};
        }
    }

    @Test
    public void unlockFlowHandlesFailedAttemptLockoutAndSuccess() {
        AuthSettings settings = new AuthSettings(new FakeSharedPreferences());
        settings.setEnabled(true);
        FakeAuthenticator auth = new FakeAuthenticator();
        AuthGate gate = new AuthGate(settings, auth, null);

        gate.onStart(1000);
        assertEquals(AuthGate.State.LOCKED, gate.state());

        gate.requestUnlock(null, "t", "s", "c");
        assertEquals(AuthGate.State.AUTHENTICATING, gate.state());

        // Re-entrancy guard while authenticating
        gate.requestUnlock(null, "t", "s", "c");
        assertEquals(1, auth.authenticateCount);

        // Non-terminal failed attempt keeps AUTHENTICATING
        auth.lastCallback.onFailedAttempt();
        assertEquals(AuthGate.State.AUTHENTICATING, gate.state());

        // Permanent lockout
        auth.lastCallback.onError(BiometricPrompt.ERROR_LOCKOUT_PERMANENT, "perm");
        assertEquals(AuthGate.State.LOCKOUT_PERMANENT, gate.state());
        assertFalse(gate.isUnlocked());

        // Retry and succeed
        gate.requestUnlock(null, "t", "s", "c");
        auth.lastCallback.onSucceeded();
        assertEquals(AuthGate.State.UNLOCKED, gate.state());
        assertTrue(gate.isUnlocked());
    }

    @Test
    public void weakOnlyAutoDisablesWhereasTempUnavailableStaysLocked() {
        AuthSettings settings = new AuthSettings(new FakeSharedPreferences());
        settings.setEnabled(true);
        FakeAuthenticator auth = new FakeAuthenticator();
        AuthGate gate = new AuthGate(settings, auth, null);

        auth.availability = BiometricAvailability.TEMP_UNAVAILABLE;
        gate.onStart(1000);
        gate.requestUnlock(null, "t", "s", "c");
        assertEquals(AuthGate.State.LOCKED, gate.state());
        assertTrue(settings.isEnabled());

        auth.availability = BiometricAvailability.WEAK_ONLY;
        gate.requestUnlock(null, "t", "s", "c");
        assertEquals(AuthGate.State.DISABLED_AUTO, gate.state());
        assertTrue(gate.isUnlocked());
        assertFalse(settings.isEnabled());
        assertTrue(gate.isAutoDisabledNoticePending());
    }

    @Test
    public void detourTokenIsBoundedAndOneShotAndConfigChangeDoesNotLock() {
        AuthSettings settings = new AuthSettings(new FakeSharedPreferences());
        settings.setEnabled(true);
        settings.setGraceSeconds(0);
        FakeAuthenticator auth = new FakeAuthenticator();
        AuthGate gate = new AuthGate(settings, auth, null);

        gate.onStart(1000);
        gate.requestUnlock(null, "t", "s", "c");
        auth.lastCallback.onSucceeded();

        gate.onStopped(2000, true);
        gate.onStart(5000);
        assertTrue(gate.isUnlocked());

        gate.beginInternalDetour(6000);
        gate.onStopped(6000, false);
        gate.onStart(20_000);
        assertTrue(gate.isUnlocked());

        gate.onStopped(21_000, false);
        gate.onStart(22_000);
        assertEquals(AuthGate.State.LOCKED, gate.state());
    }

    @Test
    public void settingChangeWritesOnlyAfterVerification() {
        AuthSettings settings = new AuthSettings(new FakeSharedPreferences());
        FakeAuthenticator auth = new FakeAuthenticator();
        AuthGate gate = new AuthGate(settings, auth, null);

        final boolean[] results = new boolean[2];
        gate.verifyForSettingChange(null, true, "t", "s", "c", applied -> results[0] = applied);
        auth.lastCallback.onError(BiometricPrompt.ERROR_USER_CANCELED, "");
        assertFalse(results[0]);
        assertFalse(settings.isEnabled());

        gate.verifyForSettingChange(null, true, "t", "s", "c", applied -> results[1] = applied);
        auth.lastCallback.onSucceeded();
        assertTrue(results[1]);
        assertTrue(settings.isEnabled());
    }
}
