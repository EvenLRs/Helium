package com.hai.helium.auth;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AuthPolicyTest {

    @Test
    public void disabledNeverRequiresAuth() {
        assertFalse(AuthPolicy.needsAuth(false, 30, true, false, 0, 100_000));
    }

    @Test
    public void coldStartAndUnauthenticatedRequireAuth() {
        assertTrue(AuthPolicy.needsAuth(true, 30, true, false, 0, 1000));
        assertTrue(AuthPolicy.needsAuth(true, -1, false, false, 900, 1000));
    }

    @Test
    public void gracePeriodControlsReturnFromBackground() {
        // 30s grace: within 30s -> false, beyond 30s -> true
        assertFalse(AuthPolicy.needsAuth(true, 30, false, true, 10_000, 35_000));
        assertTrue(AuthPolicy.needsAuth(true, 30, false, true, 10_000, 41_000));

        // Immediate (0s): any leave -> true
        assertTrue(AuthPolicy.needsAuth(true, 0, false, true, 10_000, 10_100));

        // Cold start only (-1): return from background -> false
        assertFalse(AuthPolicy.needsAuth(true, -1, false, true, 10_000, 999_000));
    }
}
