package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FrameworkConnectionTrackerTest {

    private long now = 1_000L;

    private FrameworkConnectionTracker tracker() {
        return new FrameworkConnectionTracker(() -> now, 2_000L);
    }

    @Test
    public void startsConnectingAndNotConnected() {
        FrameworkConnectionTracker tracker = tracker();
        assertTrue(tracker.isConnecting(now));
        assertFalse(tracker.isConnected());
    }

    @Test
    public void bindEndsConnecting() {
        FrameworkConnectionTracker tracker = tracker();
        tracker.onBind();
        assertFalse(tracker.isConnecting(now));
        assertTrue(tracker.isConnected());
    }

    @Test
    public void deathIsNotSuppressedByGraceWindow() {
        FrameworkConnectionTracker tracker = tracker();
        tracker.onBind();
        tracker.onDied();
        assertFalse(tracker.isConnected());
        assertFalse(tracker.isConnecting(now));
    }

    @Test
    public void graceExpiryByCallbackOrClockEndsConnecting() {
        FrameworkConnectionTracker expired = tracker();
        expired.onGraceExpired();
        assertFalse(expired.isConnecting(now));

        FrameworkConnectionTracker timed = tracker();
        assertTrue(timed.isConnecting(2_999L));
        assertFalse(timed.isConnecting(3_000L));
    }

    @Test
    public void remainingGraceDecreasesAndClampsAtZero() {
        FrameworkConnectionTracker tracker = tracker();
        assertEquals(2_000L, tracker.remainingGraceMs(1_000L));
        assertEquals(500L, tracker.remainingGraceMs(2_500L));
        assertEquals(0L, tracker.remainingGraceMs(9_000L));
    }
}
