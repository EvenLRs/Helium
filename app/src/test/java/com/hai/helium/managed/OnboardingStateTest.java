package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;

import org.junit.Test;

public class OnboardingStateTest {

    @Test
    public void draftDoesNotWriteFreezeMethodUntilCommitDone() {
        SettingsStore store = new SettingsStore(new FakeSharedPreferences());
        store.setOnboardingStep(SettingsStore.OnboardingStep.METHOD);
        store.setOnboardingDraftMethod(FreezeMethod.SUSPEND);

        assertFalse(store.isOnboardingDone());
        assertNull(store.getFreezeMethod());
        assertEquals(SettingsStore.OnboardingStep.METHOD, store.getOnboardingStep());
        assertEquals(FreezeMethod.SUSPEND, store.getOnboardingDraftMethod());

        // Atomic commit on DONE
        assertTrue(store.commitOnboardingCompletion(FreezeMethod.DISABLE));
        assertTrue(store.isOnboardingDone());
        assertEquals(FreezeMethod.DISABLE, store.getFreezeMethod());
        assertNull(store.getOnboardingStep());
        assertNull(store.getOnboardingDraftMethod());
    }

    @Test
    public void reenterAndSkipPreservesExistingFreezeMethod() {
        SettingsStore store = new SettingsStore(new FakeSharedPreferences());
        store.setFreezeMethod(FreezeMethod.HIDE);
        store.setOnboardingDone(true);

        // Skipping does not overwrite existing freezeMethod
        store.setOnboardingStep(null);
        store.setOnboardingDraftMethod(null);
        assertEquals(FreezeMethod.HIDE, store.getFreezeMethod());
    }
}
