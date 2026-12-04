package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.managed.SettingsStore;

import org.junit.Test;

public class DegradeTest {

    @Test
    public void missingUsageAccessDegradesLeaveToScreenOffAndTimer() {
        LeavePolicy.Decision d = LeavePolicy.resolve(
                SettingsStore.AutoFreezeTiming.LEAVE, false, 34, true);
        assertTrue(d.degraded);
        assertEquals(LeavePolicy.EffectiveMode.DEGRADED_SCREEN_OFF_AND_TIMER, d.mode);
        assertFalse(d.usesUsageEvents);
        assertTrue(d.usesScreenOff);
        assertTrue(d.usesTimer);
    }

    @Test
    public void api32AndBelowDoesNotRequirePostNotificationsForLeaveMode() {
        LeavePolicy.Decision api32 = LeavePolicy.resolve(
                SettingsStore.AutoFreezeTiming.LEAVE, true, 32, false);
        assertFalse(api32.degraded);
        assertEquals(LeavePolicy.EffectiveMode.USAGE_EVENTS_AND_SCREEN_OFF, api32.mode);

        LeavePolicy.Decision api33Denied = LeavePolicy.resolve(
                SettingsStore.AutoFreezeTiming.LEAVE, true, 33, false);
        assertTrue(api33Denied.degraded);
        assertEquals(LeavePolicy.EffectiveMode.DEGRADED_SCREEN_OFF_AND_TIMER, api33Denied.mode);
    }

    @Test
    public void explicitScreenOffOrTimerDoesNotMarkDegraded() {
        LeavePolicy.Decision screenOff = LeavePolicy.resolve(
                SettingsStore.AutoFreezeTiming.SCREEN_OFF, false, 34, false);
        assertFalse(screenOff.degraded);
        assertEquals(LeavePolicy.EffectiveMode.SCREEN_OFF_ONLY, screenOff.mode);

        LeavePolicy.Decision timer = LeavePolicy.resolve(
                SettingsStore.AutoFreezeTiming.TIMER, false, 34, false);
        assertFalse(timer.degraded);
        assertEquals(LeavePolicy.EffectiveMode.TIMER_ONLY, timer.mode);
    }
}
