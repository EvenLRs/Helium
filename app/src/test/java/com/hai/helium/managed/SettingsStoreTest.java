package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;

import org.junit.Test;

public class SettingsStoreTest {

    @Test
    public void factoryDefaultsMatchQ5Q16() {
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        assertNull(settings.getFreezeMethod());
        assertTrue(settings.isDefaultIconHidden());
        assertTrue(settings.isDefaultFrozenUser());
        assertFalse(settings.isDefaultFrozenSystem());
        assertTrue(settings.isForceStopOnFreeze());
        assertFalse(settings.isAutoFreeze());
        assertEquals(SettingsStore.AutoFreezeTiming.LEAVE, settings.getAutoFreezeTiming());
        assertEquals(SettingsStore.ChannelPreference.AUTO, settings.getChannelPreference());
        assertFalse(settings.isOnboardingDone());
        assertNull(settings.getOnboardingStep());
    }

    @Test
    public void commitOnboardingCompletionAtomicallyPersistsMethodAndDone() {
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setOnboardingStep(SettingsStore.OnboardingStep.METHOD);
        settings.setOnboardingDraftMethod(FreezeMethod.SUSPEND);

        assertTrue(settings.commitOnboardingCompletion(FreezeMethod.DISABLE));

        assertTrue(settings.isOnboardingDone());
        assertEquals(FreezeMethod.DISABLE, settings.getFreezeMethod());
        assertNull(settings.getOnboardingStep());
        assertNull(settings.getOnboardingDraftMethod());
    }

    @Test
    public void commitOnboardingSkippedLeavesFreezeMethodNull() {
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        assertTrue(settings.commitOnboardingCompletion(null));
        assertTrue(settings.isOnboardingDone());
        assertNull(settings.getFreezeMethod());
    }
}
