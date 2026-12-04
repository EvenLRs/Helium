package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.Set;

public class LeaveDetectorPolicyTest {

    @Test
    public void usageEventsTrackerRequiresFiveSecondsOutsideForeground() {
        UsageEventsLeaveDetector.Tracker tracker = new UsageEventsLeaveDetector.Tracker();
        Set<String> watching = Collections.singleton("com.example.a");

        assertTrue(tracker.onPoll("com.example.a", watching, 1_000L).isEmpty());
        assertTrue(tracker.wasForegroundObserved("com.example.a"));

        // Leaves at t=3000 -> <5s at t=6000
        assertTrue(tracker.onPoll("com.android.launcher", watching, 3_000L).isEmpty());
        assertTrue(tracker.onPoll("com.android.launcher", watching, 6_000L).isEmpty());

        // Returns briefly to foreground at t=7000 -> resets timer
        assertTrue(tracker.onPoll("com.example.a", watching, 7_000L).isEmpty());

        // Leaves at t=9000 -> >=5s at t=14000 -> triggers
        assertTrue(tracker.onPoll("com.android.launcher", watching, 9_000L).isEmpty());
        Set<String> due = tracker.onPoll("com.android.launcher", watching, 14_000L);
        assertEquals(Collections.singleton("com.example.a"), due);
    }

    @Test
    public void foregroundKnowledgeEvaluatesTwoDimensionsStrictly() {
        assertTrue(ForegroundKnowledge.evaluate(
                ForegroundKnowledge.ActivityState.BACKGROUND,
                ForegroundKnowledge.ServiceState.NONE).canFreeze);

        ForegroundKnowledge.Evaluation fg = ForegroundKnowledge.evaluate(
                ForegroundKnowledge.ActivityState.FOREGROUND,
                ForegroundKnowledge.ServiceState.NONE);
        assertFalse(fg.canFreeze);
        assertEquals(ForegroundKnowledge.DeferReason.IN_USE, fg.reason);

        ForegroundKnowledge.Evaluation fgs = ForegroundKnowledge.evaluate(
                ForegroundKnowledge.ActivityState.BACKGROUND,
                ForegroundKnowledge.ServiceState.ACTIVE_FGS);
        assertFalse(fgs.canFreeze);
        assertEquals(ForegroundKnowledge.DeferReason.ACTIVE_SERVICE, fgs.reason);

        ForegroundKnowledge.Evaluation unk = ForegroundKnowledge.evaluate(
                ForegroundKnowledge.ActivityState.UNKNOWN,
                ForegroundKnowledge.ServiceState.NONE);
        assertFalse(unk.canFreeze);
        assertEquals(ForegroundKnowledge.DeferReason.UNKNOWN_STATE, unk.reason);
    }
}
