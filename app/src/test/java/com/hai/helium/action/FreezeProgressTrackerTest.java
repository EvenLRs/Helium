package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public class FreezeProgressTrackerTest {

    private static ActionResult result(ActionStatus status) {
        return ActionResult.of(status, "a", null, "");
    }

    @Test
    public void overlappingSourcesDoNotClearEarly() {
        FreezeProgressTracker tracker = new FreezeProgressTracker();
        tracker.markStarting(Arrays.asList("a", "b"));
        tracker.markStarting("a");
        tracker.markFinished("a", result(ActionStatus.OK));
        assertEquals(Set.of("a", "b"), tracker.activePackages());
        tracker.markFinished("a", result(ActionStatus.OK));
        tracker.markFinished("b", result(ActionStatus.OK));
        assertEquals(Collections.emptySet(), tracker.activePackages());
    }

    @Test
    public void listenerReceivesFinishedPackageAndResultUntilClosed() throws Exception {
        FreezeProgressTracker tracker = new FreezeProgressTracker();
        List<String> finished = new ArrayList<>();
        List<ActionResult> results = new ArrayList<>();
        AutoCloseable subscription = tracker.observe(event -> {
            if (event.finishedPackage != null) {
                finished.add(event.finishedPackage);
                results.add(event.finishedResult);
            }
        });
        ActionResult failed = result(ActionStatus.FAILED_UNCHANGED);
        tracker.markStarting("a");
        tracker.markFinished("a", failed);
        subscription.close();
        tracker.markFinished("a", failed);
        assertEquals(Collections.singletonList("a"), finished);
        assertSame(failed, results.get(0));
    }

    @Test
    public void explicitFailureClassification() {
        List<ActionStatus> notExplicit = Arrays.asList(ActionStatus.OK, ActionStatus.ALREADY_IN_STATE,
                ActionStatus.UNKNOWN, ActionStatus.TIMEOUT, ActionStatus.CHANNEL_LOST, ActionStatus.TARGET_MISSING);
        for (ActionStatus status : ActionStatus.values()) {
            assertEquals(status.name(), !notExplicit.contains(status),
                    FreezeProgressTracker.isExplicitFreezeFailure(result(status)));
        }
        assertTrue(FreezeProgressTracker.isExplicitFreezeFailure(result(ActionStatus.FAILED_UNCHANGED)));
        assertFalse(FreezeProgressTracker.isExplicitFreezeFailure(null));
    }

    @Test
    public void clearPackagesRemovesAbortedTargetsButKeepsOtherSources() {
        FreezeProgressTracker tracker = new FreezeProgressTracker();
        tracker.markStarting(Arrays.asList("a", "b"));
        tracker.markStarting("b");
        tracker.clearPackages(Arrays.asList("a", "b", "missing"));
        assertEquals(Set.of("b"), tracker.activePackages());
    }

    @Test
    public void eventsCarryTheActiveSetAtTheMomentOfEachChange() {
        FreezeProgressTracker tracker = new FreezeProgressTracker();
        tracker.markStarting("early");
        List<FreezeProgressTracker.Event> events = new ArrayList<>();
        tracker.observe(events::add);
        tracker.markStarting(Arrays.asList("a", "b"));
        tracker.markFinished("a", result(ActionStatus.OK));
        tracker.markFinished("b", result(ActionStatus.FAILED_UNCHANGED));

        assertEquals(4, events.size());
        assertEquals(Set.of("early"), events.get(0).activePackages);
        // a 的事件仍显示 b 在冻结，即使此刻 b 已经结束。
        assertEquals("a", events.get(2).finishedPackage);
        assertEquals(Set.of("early", "b"), events.get(2).activePackages);
        assertEquals(Set.of("early"), events.get(3).activePackages);
        for (int i = 1; i < events.size(); i++) {
            assertTrue(events.get(i).seq > events.get(i - 1).seq);
        }
    }
}
