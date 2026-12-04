package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.hai.helium.action.ActionResult;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.restore.UsageEventsLeaveDetector.ForegroundPackageQuery;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public class AutoFreezeSchedulerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private AutoFreezeScheduler newScheduler(ManagedStore store,
                                             SettingsStore settings,
                                             AtomicLong clock,
                                             List<String> bridgeEvents,
                                             List<Long> scheduledDelays) {
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        return new AutoFreezeScheduler(store, settings, ledger, clock::get,
                new AutoFreezeScheduler.ServiceBridge() {
                    @Override
                    public void ensureRunning() {
                        bridgeEvents.add("ENSURE");
                    }

                    @Override
                    public void scheduleRecheck(String pkg, long delayMs, long epoch) {
                        bridgeEvents.add("RECHECK:" + pkg + ":" + epoch);
                        scheduledDelays.add(delayMs);
                    }

                    @Override
                    public void stopService() {
                        bridgeEvents.add("STOP");
                    }
                });
    }

    private void seedThawedEntry(ManagedStore store, String pkg) throws Exception {
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder(pkg)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.THAWED)
                        .thawed(true)
                        .build())
                .buildForCommit());
    }

    @Test
    public void reconcileOnStartupNeverImmediatelyFreezesPending() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawedEntry(store, "com.a");
        List<String> events = new ArrayList<>();
        AutoFreezeScheduler scheduler = newScheduler(store, settings, new AtomicLong(1000L), events, new ArrayList<>());
        scheduler.register("com.a", "LAUNCH");
        events.clear();

        scheduler.reconcileOnStartup();
        assertEquals(Collections.singletonList("ENSURE"), events);
        assertEquals(1, store.load().pending.size());
    }

    @Test
    public void screenOffWithEmptyUsageWindowAndNoFgsFreezesWithoutQueryingUsageEvents()
            throws Exception {
        assertForegroundOutcome(false, () -> true, (beginMs, endMs) -> null, 0,
                ForegroundKnowledge.ServiceState.NONE, "SCREEN_OFF", null);
    }

    @Test
    public void screenOffWithRecentlyResumedTargetAndNoFgsFreezesWithoutQueryingUsageEvents()
            throws Exception {
        assertForegroundOutcome(false, () -> true, (beginMs, endMs) -> "com.a", 0,
                ForegroundKnowledge.ServiceState.NONE, "SCREEN_OFF", null);
    }

    @Test
    public void screenOffWithUsageAccessAndActiveFgsDefersWithoutQueryingUsageEvents()
            throws Exception {
        assertForegroundOutcome(false, () -> true, (beginMs, endMs) -> "com.a", 0,
                ForegroundKnowledge.ServiceState.ACTIVE_FGS, "SCREEN_OFF", "ACTIVE_SERVICE");
    }

    @Test
    public void screenOffWithUsageAccessAndUnknownServiceDefersWithoutQueryingUsageEvents()
            throws Exception {
        assertForegroundOutcome(false, () -> true, (beginMs, endMs) -> "com.a", 0,
                ForegroundKnowledge.ServiceState.UNKNOWN, "SCREEN_OFF", "UNKNOWN_STATE");
    }

    @Test
    public void screenOnWithTargetResumedInLastMinuteDefersAsInUse() throws Exception {
        assertForegroundOutcome(true, () -> true, (beginMs, endMs) -> {
            assertEquals(60_000L, endMs - beginMs);
            return "com.a";
        }, 1, ForegroundKnowledge.ServiceState.NONE, "TIMER", "IN_USE");
    }

    @Test
    public void screenOnWithEmptyUsageWindowDefersAsUnknown() throws Exception {
        assertForegroundOutcome(true, () -> true, (beginMs, endMs) -> null, 1,
                ForegroundKnowledge.ServiceState.NONE, "TIMER", "UNKNOWN_STATE");
    }

    @Test
    public void screenOnWithoutUsageAccessDefersAsUnknownWithoutQueryingUsageEvents()
            throws Exception {
        assertForegroundOutcome(true, () -> false, (beginMs, endMs) -> "com.a", 0,
                ForegroundKnowledge.ServiceState.NONE, "TIMER", "UNKNOWN_STATE");
    }

    @Test
    public void screenOffWithoutUsageAccessAndNoFgsStillFreezes() throws Exception {
        assertForegroundOutcome(false, () -> false, (beginMs, endMs) -> "com.a", 0,
                ForegroundKnowledge.ServiceState.NONE, "SCREEN_OFF", null);
    }

    private void assertForegroundOutcome(boolean screenInteractive,
                                         BooleanSupplier hasUsageAccess,
                                         ForegroundPackageQuery query,
                                         int expectedUsageQueries,
                                         ForegroundKnowledge.ServiceState serviceState,
                                         String trigger,
                                         String deferReason) throws Exception {
        String pkg = "com.a";
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawedEntry(store, pkg);
        AtomicLong clock = new AtomicLong(120_000L);
        AutoFreezeScheduler scheduler = newScheduler(
                store, settings, clock, new ArrayList<>(), new ArrayList<>());
        scheduler.register(pkg, "LAUNCH");
        if ("TIMER".equals(trigger)) {
            clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        }

        AtomicInteger usageQueries = new AtomicInteger();
        AtomicInteger serviceReads = new AtomicInteger();
        AtomicInteger freezeCalls = new AtomicInteger();
        AutoFreezeScheduler.AttemptOutcome outcome = scheduler.onLeave(pkg, trigger,
                new AutoFreezeScheduler.ForegroundProbe() {
                    @Override
                    public ForegroundKnowledge.ActivityState readActivity(String target) {
                        return UsageEventsLeaveDetector.resolveActivityState(
                                screenInteractive, target, clock.get(), hasUsageAccess,
                                (beginMs, endMs) -> {
                                    usageQueries.incrementAndGet();
                                    assertEquals(clock.get(), endMs);
                                    return query.query(beginMs, endMs);
                                });
                    }

                    @Override
                    public ForegroundKnowledge.ServiceState readService(String target) {
                        assertEquals(pkg, target);
                        serviceReads.incrementAndGet();
                        return serviceState;
                    }
                },
                new AutoFreezeScheduler.FreezePerformer() {
                    @Override
                    public boolean isChannelReady() {
                        return true;
                    }

                    @Override
                    public boolean isPackageMissing(String target) {
                        return false;
                    }

                    @Override
                    public ActionResult refreeze(String target, FreezeMethod method, boolean forceStopOnFreeze) {
                        assertEquals(pkg, target);
                        freezeCalls.incrementAndGet();
                        return ActionResult.of(ActionStatus.OK, target, method, "ok");
                    }
                });

        if (deferReason == null) {
            assertEquals(AutoFreezeScheduler.AttemptOutcome.FROZEN, outcome);
            assertEquals(1, freezeCalls.get());
            assertTrue(store.load().pending.isEmpty());
        } else {
            assertEquals(AutoFreezeScheduler.AttemptOutcome.DEFERRED, outcome);
            assertEquals(0, freezeCalls.get());
            assertEquals(deferReason, store.load().pending.get(0).deferReason);
        }
        assertEquals(expectedUsageQueries, usageQueries.get());
        assertEquals(1, serviceReads.get());
    }

    @Test
    public void screenOffWithActiveFgsDefersWithActiveServiceReason() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawedEntry(store, "com.a");
        List<String> events = new ArrayList<>();
        List<Long> delays = new ArrayList<>();
        AutoFreezeScheduler scheduler = newScheduler(store, settings, new AtomicLong(1000L), events, delays);
        scheduler.register("com.a", "LAUNCH");

        AtomicInteger freezeCalls = new AtomicInteger(0);
        AutoFreezeScheduler.AttemptOutcome out = scheduler.onLeave("com.a", "SCREEN_OFF",
                new AutoFreezeScheduler.ForegroundProbe() {
                    @Override
                    public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                        return ForegroundKnowledge.ActivityState.BACKGROUND;
                    }

                    @Override
                    public ForegroundKnowledge.ServiceState readService(String pkg) {
                        return ForegroundKnowledge.ServiceState.ACTIVE_FGS;
                    }
                },
                new AutoFreezeScheduler.FreezePerformer() {
                    @Override
                    public boolean isChannelReady() {
                        return true;
                    }

                    @Override
                    public boolean isPackageMissing(String pkg) {
                        return false;
                    }

                    @Override
                    public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                        freezeCalls.incrementAndGet();
                        return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
                    }
                });

        assertEquals(AutoFreezeScheduler.AttemptOutcome.DEFERRED, out);
        assertEquals(0, freezeCalls.get());
        assertEquals("ACTIVE_SERVICE", store.load().pending.get(0).deferReason);
        assertEquals(Collections.singletonList(10_000L), delays);
    }

    @Test
    public void unknownActivityDefersUpToSixTimesThenMarksOverdue() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawedEntry(store, "com.a");
        List<Long> delays = new ArrayList<>();
        AtomicLong clock = new AtomicLong(1000L);
        AutoFreezeScheduler scheduler = newScheduler(store, settings, clock, new ArrayList<>(), delays);
        scheduler.register("com.a", "TIMER");

        AutoFreezeScheduler.ForegroundProbe unknownProbe = new AutoFreezeScheduler.ForegroundProbe() {
            @Override
            public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                return ForegroundKnowledge.ActivityState.UNKNOWN;
            }

            @Override
            public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.NONE;
            }
        };
        AutoFreezeScheduler.FreezePerformer performer = new AutoFreezeScheduler.FreezePerformer() {
            @Override
            public boolean isChannelReady() {
                return true;
            }

            @Override
            public boolean isPackageMissing(String pkg) {
                return false;
            }

            @Override
            public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
            }
        };

        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        for (int i = 0; i < 5; i++) {
            assertEquals(AutoFreezeScheduler.AttemptOutcome.DEFERRED,
                    scheduler.onLeave("com.a", "TIMER", unknownProbe, performer));
            clock.addAndGet(300_000L);
        }
        assertEquals(AutoFreezeScheduler.AttemptOutcome.OVERDUE,
                scheduler.onLeave("com.a", "TIMER", unknownProbe, performer));
        assertTrue(PendingFreezeLedger.isOverdue(store.load().pending.get(0)));
        assertEquals(6, store.load().pending.get(0).attempts);
    }

    @Test
    public void disableAutoFreezeIncrementsEpochAndBlocksQueuedCommand() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawedEntry(store, "com.a");
        AutoFreezeScheduler scheduler = newScheduler(store, settings, new AtomicLong(1000L), new ArrayList<>(), new ArrayList<>());
        scheduler.register("com.a", "LAUNCH");
        long oldEpoch = settings.getAutoFreezeEpoch();

        scheduler.disableAutoFreeze();
        assertTrue(store.load().pending.isEmpty());

        AtomicInteger freezeCalls = new AtomicInteger(0);
        AutoFreezeScheduler.AttemptOutcome out = scheduler.evaluateAndAct("com.a", oldEpoch,
                new AutoFreezeScheduler.ForegroundProbe() {
                    @Override
                    public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                        return ForegroundKnowledge.ActivityState.BACKGROUND;
                    }

                    @Override
                    public ForegroundKnowledge.ServiceState readService(String pkg) {
                        return ForegroundKnowledge.ServiceState.NONE;
                    }
                },
                new AutoFreezeScheduler.FreezePerformer() {
                    @Override
                    public boolean isChannelReady() {
                        return true;
                    }

                    @Override
                    public boolean isPackageMissing(String pkg) {
                        return false;
                    }

                    @Override
                    public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                        freezeCalls.incrementAndGet();
                        return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
                    }
                });

        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_DISABLED, out);
        assertEquals(0, freezeCalls.get());
    }

    @Test
    public void channelUnavailableKeepsPendingAndMissingAppIsDropped() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawedEntry(store, "com.a");
        AutoFreezeScheduler scheduler = newScheduler(store, settings, new AtomicLong(1000L), new ArrayList<>(), new ArrayList<>());
        scheduler.register("com.a", "LAUNCH");

        AutoFreezeScheduler.ForegroundProbe bgProbe = new AutoFreezeScheduler.ForegroundProbe() {
            @Override
            public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                return ForegroundKnowledge.ActivityState.BACKGROUND;
            }

            @Override
            public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.NONE;
            }
        };

        assertEquals(AutoFreezeScheduler.AttemptOutcome.WAIT_CHANNEL,
                scheduler.onLeave("com.a", "LEAVE", bgProbe, new AutoFreezeScheduler.FreezePerformer() {
                    @Override
                    public boolean isChannelReady() {
                        return false;
                    }

                    @Override
                    public boolean isPackageMissing(String pkg) {
                        return false;
                    }

                    @Override
                    public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                        return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
                    }
                }));
        assertEquals(1, store.load().pending.size());

        // Missing package (Q-M) is dropped from pending
        assertEquals(AutoFreezeScheduler.AttemptOutcome.REMOVED_MISSING,
                scheduler.onLeave("com.a", "LEAVE", bgProbe, new AutoFreezeScheduler.FreezePerformer() {
                    @Override
                    public boolean isChannelReady() {
                        return true;
                    }

                    @Override
                    public boolean isPackageMissing(String pkg) {
                        return true;
                    }

                    @Override
                    public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                        return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
                    }
                }));
        assertTrue(store.load().pending.isEmpty());
    }

    @Test
    public void externallyThawedEntryIsBlockedFromPendingLedgerAndSchedulerRefreeze() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.ext")
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.EXTERNALLY_THAWED)
                        .build())
                .buildForCommit());

        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        assertEquals(false, ledger.register("com.ext", "SHORTCUT_LAUNCH", 1000L));
        assertTrue(store.load().pending.isEmpty());

        // Even if a stale pending record exists, scheduler drops it and never calls refreeze
        store.commit(store.load().toBuilder()
                .replacePending(Collections.singletonList(
                        new ManagedStore.PendingRecord("com.ext", 1000L, "LEGACY", 0, null)))
                .buildForCommit());
        AutoFreezeScheduler scheduler = newScheduler(store, settings, new AtomicLong(2000L), new ArrayList<>(), new ArrayList<>());
        AtomicInteger refreezeCalls = new AtomicInteger(0);
        AutoFreezeScheduler.AttemptOutcome out = scheduler.evaluateAndAct(
                "com.ext",
                settings.getAutoFreezeEpoch(),
                new AutoFreezeScheduler.ForegroundProbe() {
                    @Override public ForegroundKnowledge.ActivityState readActivity(String pkg) { return ForegroundKnowledge.ActivityState.BACKGROUND; }
                    @Override public ForegroundKnowledge.ServiceState readService(String pkg) { return ForegroundKnowledge.ServiceState.NONE; }
                },
                new AutoFreezeScheduler.FreezePerformer() {
                    @Override public boolean isChannelReady() { return true; }
                    @Override public boolean isPackageMissing(String pkg) { return false; }
                    @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                        refreezeCalls.incrementAndGet();
                        return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
                    }
                });
        assertEquals(AutoFreezeScheduler.AttemptOutcome.REMOVED_NOT_MANAGED, out);
        assertEquals(0, refreezeCalls.get());
        assertTrue(store.load().pending.isEmpty());
    }
}
