package com.hai.helium.managed;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OnboardingGateTest {

    @Test
    public void showsForFreshInstallAndEmptyUpgradeAndHidesForNonEmptyOrCorruptOrDone() {
        // Fresh install: EMPTY + empty mirror + empty entries + !done -> true
        assertTrue(OnboardingGate.shouldShow(false, ManagedStore.StoreState.EMPTY, true, true));

        // Q-I: Upgrade with empty stash & empty entries -> true
        assertTrue(OnboardingGate.shouldShow(false, ManagedStore.StoreState.LOADED, true, true));

        // Upgrade with non-empty local mirror -> false
        assertFalse(OnboardingGate.shouldShow(false, ManagedStore.StoreState.EMPTY, false, true));

        // Upgrade with existing entries -> false
        assertFalse(OnboardingGate.shouldShow(false, ManagedStore.StoreState.LOADED, true, false));

        // Already done -> false
        assertFalse(OnboardingGate.shouldShow(true, ManagedStore.StoreState.EMPTY, true, true));

        // T12: CORRUPT or HIGHER_SCHEMA -> false (non-new)
        assertFalse(OnboardingGate.shouldShow(false, ManagedStore.StoreState.CORRUPT, true, true));
        assertFalse(OnboardingGate.shouldShow(false, ManagedStore.StoreState.HIGHER_SCHEMA, true, true));
    }
}
