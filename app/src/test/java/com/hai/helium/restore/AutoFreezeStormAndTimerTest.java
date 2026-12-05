package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.action.ActionResult;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.exec.ChannelAvailability;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class AutoFreezeStormAndTimerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static AutoFreezeScheduler.ForegroundProbe bgProbe() {
        return new AutoFreezeScheduler.ForegroundProbe() {
            @Override
            public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                return ForegroundKnowledge.ActivityState.BACKGROUND;
            }

            @Override
            public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.NONE;
            }
        };
    }

    private static AutoFreezeScheduler.ForegroundProbe activeFgsProbe() {
        return new AutoFreezeScheduler.ForegroundProbe() {
            @Override
            public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                return ForegroundKnowledge.ActivityState.BACKGROUND;
            }

            @Override
            public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.ACTIVE_FGS;
            }
        };
    }

    private static AutoFreezeScheduler.FreezePerformer countingPerformer(AtomicInteger calls) {
        return new AutoFreezeScheduler.FreezePerformer() {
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
                calls.incrementAndGet();
                return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
            }
        };
    }

    private static void seedThawed(ManagedStore store, String... pkgs) throws Exception {
        ManagedStore.Snapshot.Builder b = store.load().toBuilder();
        for (String pkg : pkgs) {
            b.putEntry(ManagedEntry.builder(pkg)
                    .frozen(true)
                    .frozenBy(FreezeMethod.DISABLE)
                    .applied(AppliedState.THAWED)
                    .thawed(true)
                    .build());
        }
        store.commit(b.buildForCommit());
    }

    @Test
    public void repeatedIdenticalReadyPublicationsDoNotTriggerReevaluation() {
        ChannelStatus unavailable = ChannelStatus.probing();
        ChannelStatus rootReady1 = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        ChannelStatus rootReady2 = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        ChannelStatus shizukuAdbReady = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.shizukuAdb().capabilities(), ChannelId.SHIZUKU_ADB,
                false, false, ChannelAvailability.READY, 2000);

        assertFalse(RefreezeService.shouldTriggerChannelReevaluation(null, unavailable));
        assertTrue(RefreezeService.shouldTriggerChannelReevaluation(unavailable, rootReady1));
        assertFalse(RefreezeService.shouldTriggerChannelReevaluation(rootReady1, rootReady2));
        assertTrue(RefreezeService.shouldTriggerChannelReevaluation(rootReady2, shizukuAdbReady));
    }

    @Test
    public void duplicateDeliveryAndBackoffWindowSkipWithoutIncrementingAttempts() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.LEAVE);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        long epoch = settings.getAutoFreezeEpoch();
        AtomicInteger freezeCalls = new AtomicInteger(0);

        // First due evaluation (user leaves app) with active FGS -> deferred with 10s backoff (nextRetryAt = 11_000L)
        assertEquals(AutoFreezeScheduler.AttemptOutcome.DEFERRED,
                scheduler.onLeave("com.a", "LEAVE", activeFgsProbe(), countingPerformer(freezeCalls)));
        assertEquals(1, store.load().pending.get(0).attempts);
        assertEquals(11_000L, store.load().pending.get(0).nextRetryAtMs);

        // Duplicate deliveries before 11_000L must skip without incrementing attempts
        clock.set(5_000L);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_NOT_DUE,
                scheduler.evaluateIfDue("com.a", epoch, activeFgsProbe(), countingPerformer(freezeCalls)));
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_NOT_DUE,
                scheduler.evaluateIfDue("com.a", epoch, bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(1, store.load().pending.get(0).attempts);
        assertEquals(0, freezeCalls.get());

        // Once clock reaches 11_000L and FGS is gone, it freezes
        clock.set(11_000L);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.FROZEN,
                scheduler.evaluateIfDue("com.a", epoch, bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(1, freezeCalls.get());
        assertTrue(store.load().pending.isEmpty());
    }

    @Test
    public void twoPackagesWithDifferentRegistrationTimesHaveIndependentTimerDeadlines() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.TIMER);
        seedThawed(store, "com.a", "com.b");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");

        clock.set(300_000L);
        scheduler.register("com.b", "LAUNCH");

        long epoch = settings.getAutoFreezeEpoch();
        AtomicInteger freezeCalls = new AtomicInteger(0);

        // At t = 1_000 + 900_000 = 901_000: com.a is due, com.b (due at 1_200_000) is NOT due
        clock.set(901_000L);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.FROZEN,
                scheduler.evaluateIfDue("com.a", epoch, bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_NOT_DUE,
                scheduler.evaluateIfDue("com.b", epoch, bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(1, freezeCalls.get());
        assertEquals(1, store.load().pending.size());
        assertEquals("com.b", store.load().pending.get(0).pkg);
        assertEquals(0, store.load().pending.get(0).attempts);

        // At t = 1_200_000: com.b becomes due
        clock.set(1_200_000L);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.FROZEN,
                scheduler.evaluateIfDue("com.b", epoch, bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(2, freezeCalls.get());
        assertTrue(store.load().pending.isEmpty());
    }

    @Test
    public void recreatingSchedulerPreservesExistingDeadlineWithoutResetting() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.TIMER);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger1 = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler1 = new AutoFreezeScheduler(store, settings, ledger1, clock::get, null);
        scheduler1.register("com.a", "LAUNCH"); // dueAtMs = 901_000

        // Simulate service restart at t = 500_000
        clock.set(500_000L);
        PendingFreezeLedger ledger2 = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler2 = new AutoFreezeScheduler(store, settings, ledger2, clock::get, null);
        scheduler2.reconcileOnStartup();
        assertEquals(901_000L, store.load().pending.get(0).dueAtMs);

        AtomicInteger freezeCalls = new AtomicInteger(0);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_NOT_DUE,
                scheduler2.evaluateIfDue("com.a", settings.getAutoFreezeEpoch(), bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(0, freezeCalls.get());

        clock.set(901_000L);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.FROZEN,
                scheduler2.evaluateIfDue("com.a", settings.getAutoFreezeEpoch(), bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(1, freezeCalls.get());
    }

    @Test
    public void backoffCapsAtSixAttemptsOverdueAndStopsPeriodicRetries() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.LEAVE);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        List<Long> delays = new ArrayList<>();
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(
                store, settings, ledger, clock::get,
                new AutoFreezeScheduler.ServiceBridge() {
                    @Override public void ensureRunning() {}
                    @Override public void scheduleRecheck(String pkg, long delayMs, long epoch) { delays.add(delayMs); }
                    @Override public void stopService() {}
                });
        scheduler.register("com.a", "LAUNCH");
        long epoch = settings.getAutoFreezeEpoch();
        AtomicInteger freezeCalls = new AtomicInteger(0);

        // Advance to initial dueAtMs, then 5 deferred attempts with backoff 10s, 30s, 2m, 5m, 5m
        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        long[] expectedDelays = {10_000L, 30_000L, 120_000L, 300_000L, 300_000L};
        for (int i = 0; i < 5; i++) {
            assertEquals(AutoFreezeScheduler.AttemptOutcome.DEFERRED,
                    scheduler.evaluateIfDue("com.a", epoch, activeFgsProbe(), countingPerformer(freezeCalls)));
            clock.addAndGet(expectedDelays[i]);
        }
        assertEquals(Arrays.asList(10_000L, 30_000L, 120_000L, 300_000L, 300_000L), delays);

        // 6th attempt -> OVERDUE, no more scheduled rechecks
        assertEquals(AutoFreezeScheduler.AttemptOutcome.OVERDUE,
                scheduler.evaluateIfDue("com.a", epoch, activeFgsProbe(), countingPerformer(freezeCalls)));
        assertEquals(6, store.load().pending.get(0).attempts);
        assertTrue(PendingFreezeLedger.isOverdue(store.load().pending.get(0)));

        // Further periodic evaluations must NOT increment attempts or schedule rechecks
        clock.addAndGet(1_000_000L);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.OVERDUE,
                scheduler.evaluateIfDue("com.a", epoch, activeFgsProbe(), countingPerformer(freezeCalls)));
        // Real recovery evaluates OVERDUE once safely (deduplicated) without incrementing attempts or scheduling rechecks
        scheduler.reevaluateOnRecovery("REC-1", activeFgsProbe(), countingPerformer(freezeCalls));
        assertEquals(6, store.load().pending.get(0).attempts);
        assertEquals(5, delays.size());
        assertEquals(0, freezeCalls.get());
        // Duplicate recovery key is deduplicated; new recovery with bgProbe freezes once
        scheduler.reevaluateOnRecovery("REC-2", bgProbe(), countingPerformer(freezeCalls));
        assertEquals(1, freezeCalls.get());
        assertTrue(store.load().pending.isEmpty());
    }

    @Test
    public void disableThenReenableIncrementsEpochAndBlocksStaleTasks() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        long oldEpoch = settings.getAutoFreezeEpoch();

        scheduler.disableAutoFreeze();
        settings.setAutoFreeze(true);
        long newEpoch = settings.getAutoFreezeEpoch();
        assertTrue(newEpoch > oldEpoch);

        // Re-register under newEpoch
        scheduler.register("com.a", "LAUNCH");
        AtomicInteger freezeCalls = new AtomicInteger(0);

        // Stale task with oldEpoch is rejected with 0 commands
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_EPOCH_MISMATCH,
                scheduler.evaluateIfDue("com.a", oldEpoch, bgProbe(), countingPerformer(freezeCalls)));
        assertEquals(0, freezeCalls.get());
        assertEquals(1, store.load().pending.size());
    }

    @Test
    public void degradedLeaveScreenOnZeroAttemptsFor15MinutesAndScreenOffChecksFgsAndBackoff() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.LEAVE);
        settings.setAutoFreezeDegraded(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");

        AtomicInteger freezeCalls = new AtomicInteger(0);
        AtomicInteger probeCalls = new AtomicInteger(0);
        AutoFreezeScheduler.ForegroundProbe fgsProbe = new AutoFreezeScheduler.ForegroundProbe() {
            @Override public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                probeCalls.incrementAndGet();
                return ForegroundKnowledge.ActivityState.BACKGROUND;
            }
            @Override public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.ACTIVE_FGS;
            }
        };

        List<Long> scheduledDelays = new ArrayList<>();
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, fgsProbe, countingPerformer(freezeCalls),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override
                    public void rebuild(List<ManagedStore.PendingRecord> pending, long capturedEpoch, Long timerDelayMs) {
                        if (timerDelayMs != null) scheduledDelays.add(timerDelayMs);
                    }
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> remaining) {}
                });

        // 亮屏 15 分钟内：onStart / onTimerTick / onChannelStatusChanged 均不触发尝试（attempts=0）
        ctrl.onStart(false);
        assertEquals(Collections.singletonList(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS), scheduledDelays);
        clock.addAndGet(60_000L);
        ctrl.onTimerTick(settings.getAutoFreezeEpoch());
        ctrl.onChannelStatusChanged(ChannelStatus.probing(), ready);
        assertEquals(0, store.load().pending.get(0).attempts);
        assertEquals(0, probeCalls.get());
        assertEquals(0, freezeCalls.get());

        // 合法 SCREEN_OFF：提前到期，但仍检查 Activity+FGS → DEFERRED(attempts=1)，并进入退避窗口
        long epoch = settings.getAutoFreezeEpoch();
        ctrl.onLeave("com.a", "SCREEN_OFF", epoch, Collections.singleton("com.a"));
        assertEquals(1, probeCalls.get());
        assertEquals(1, store.load().pending.get(0).attempts);

        // 重复 SCREEN_OFF 在退避窗口内不跳过 nextRetryAtMs
        ctrl.onLeave("com.a", "SCREEN_OFF", epoch, Collections.singleton("com.a"));
        assertEquals(1, probeCalls.get());
        assertEquals(1, store.load().pending.get(0).attempts);
    }

    @Test
    public void waitChannelDueEntryDoesNotTightPollAndOverdueEvaluatesOnceOnRecovery() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");
        seedThawed(store, "com.b");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        clock.addAndGet(5_000L);
        scheduler.register("com.b", "LAUNCH");

        // 推进到 com.a 到期但通道不可用，com.b 还有 5s
        clock.set(1_000L + LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        ChannelStatus unavailable = ChannelStatus.probing();
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        final ChannelStatus[] currentChannel = {unavailable};
        List<Long> scheduledDelays = new ArrayList<>();
        AtomicInteger freezeCalls = new AtomicInteger(0);
        AutoFreezeScheduler.FreezePerformer dynamicPerformer = new AutoFreezeScheduler.FreezePerformer() {
            @Override public boolean isChannelReady() { return currentChannel[0].activeChannel != null; }
            @Override public boolean isPackageMissing(String pkg) { return false; }
            @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                freezeCalls.incrementAndGet();
                return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
            }
        };

        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), dynamicPerformer,
                () -> currentChannel[0],
                new RefreezeService.Controller.DetectorBridge() {
                    @Override
                    public void rebuild(List<ManagedStore.PendingRecord> pending, long capturedEpoch, Long timerDelayMs) {
                        scheduledDelays.add(timerDelayMs);
                    }
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> remaining) {}
                });

        // com.a 已到期等待通道，不应排 1s 紧密轮询；应按未到期的 com.b 排 5_000ms
        ctrl.onTimerTick(settings.getAutoFreezeEpoch());
        assertEquals(Collections.singletonList(5_000L), scheduledDelays);

        // 若只有 com.a 且已到 OVERDUE，通道不可用时 timerDelayMs 为 null
        ledger.remove("com.b");
        ledger.recordDefer("com.a", PendingFreezeLedger.OVERDUE_PREFIX + "ACTIVE_SERVICE", 6, Long.MAX_VALUE);
        scheduledDelays.clear();
        ctrl.onStart(false);
        assertEquals(Collections.singletonList((Long) null), scheduledDelays);

        // 真实通道恢复：OVERDUE 只评估一次
        currentChannel[0] = ready;
        ctrl.onChannelStatusChanged(unavailable, ready);
        assertEquals(1, freezeCalls.get());
        assertTrue(store.load().pending.isEmpty());
    }

    @Test
    public void serviceEntrypointsRejectStaleEpochAndDoNotCreatePendingOnLeave() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        long oldEpoch = settings.getAutoFreezeEpoch();

        // 关闭再开启并重新登记
        scheduler.disableAutoFreeze();
        settings.setAutoFreeze(true);
        scheduler.register("com.a", "LAUNCH");
        long newEpoch = settings.getAutoFreezeEpoch();
        assertTrue(newEpoch > oldEpoch);

        // 推进到新期限之后，确保如果旧事件被误接纳会触发冻结
        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS + 10_000L);
        AtomicInteger freezeCalls = new AtomicInteger(0);
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), countingPerformer(freezeCalls),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long d) {}
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        ctrl.onTimerTick(oldEpoch);
        ctrl.onLeave("com.a", "SCREEN_OFF", oldEpoch, Collections.singleton("com.a"));
        ctrl.onLeave("com.a", "LEAVE", oldEpoch, Collections.singleton("com.a"));
        ctrl.onRecheck("com.a", oldEpoch);
        assertEquals(0, freezeCalls.get());
        assertEquals(1, store.load().pending.size());

        // 未登记的包走 onLeave 不得新建 pending
        seedThawed(store, "com.unregistered");
        ctrl.onLeave("com.unregistered", "LEAVE", newEpoch, Collections.singleton("com.unregistered"));
        assertEquals(0, freezeCalls.get());
        assertEquals(1, store.load().pending.size());
        assertEquals("com.a", store.load().pending.get(0).pkg);
    }

    @Test
    public void leaveToTimerSwitchDropsQueuedLeaveAndScreenOffCallbacks() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.LEAVE);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        long epoch = settings.getAutoFreezeEpoch();
        String pendingId = store.load().pending.get(0).pendingId;

        // 切换到 TIMER 模式（不改 epoch）
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.TIMER);

        AtomicInteger freezeCalls = new AtomicInteger(0);
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), countingPerformer(freezeCalls),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long d) {}
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        // 切换前入队的 LEAVE / SCREEN_OFF 回调在 TIMER 模式下不得提前冻结
        ctrl.onLeave("com.a", "LEAVE", epoch, pendingId, SettingsStore.AutoFreezeTiming.LEAVE, null);
        ctrl.onLeave("com.a", "SCREEN_OFF", epoch, pendingId, SettingsStore.AutoFreezeTiming.LEAVE, "SCREEN_OFF:1");
        assertEquals(0, freezeCalls.get());
        assertEquals(1, store.load().pending.size());
        assertTrue(store.load().pending.get(0).dueAtMs > clock.get());
    }

    @Test
    public void removeAndReregisterSamePackage_staleCallbackDoesNotDeleteNewPending() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        long epoch = settings.getAutoFreezeEpoch();
        String oldPendingId = store.load().pending.get(0).pendingId;

        // 同 epoch 下移出并重新登记 com.a，生成新的 pendingId
        scheduler.cancel("com.a");
        scheduler.register("com.a", "LAUNCH");
        String newPendingId = store.load().pending.get(0).pendingId;
        assertFalse(oldPendingId.equals(newPendingId));

        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        AtomicInteger freezeCalls = new AtomicInteger(0);
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), countingPerformer(freezeCalls),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long d) {}
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        // 旧 pendingId 的回调与重检均被丢弃，新待办不受影响
        ctrl.onLeave("com.a", "LEAVE", epoch, oldPendingId, SettingsStore.AutoFreezeTiming.LEAVE, null);
        ctrl.onRecheck("com.a", epoch, oldPendingId);
        assertEquals(0, freezeCalls.get());
        assertEquals(1, store.load().pending.size());
        assertEquals(newPendingId, store.load().pending.get(0).pendingId);

        // 旧 epoch 的异步 refreeze 返回时（新周期已重新登记 com.a），不得删掉新 pending
        AutoFreezeScheduler.FreezePerformer staleAsyncPerformer = new AutoFreezeScheduler.FreezePerformer() {
            @Override public boolean isChannelReady() { return true; }
            @Override public boolean isPackageMissing(String pkg) { return false; }
            @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                try {
                    scheduler.disableAutoFreeze();
                    settings.setAutoFreeze(true);
                    scheduler.register("com.a", "LAUNCH");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
            }
        };
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_EPOCH_MISMATCH,
                scheduler.evaluateAndAct("com.a", epoch, newPendingId, bgProbe(), staleAsyncPerformer));
        assertEquals(1, store.load().pending.size());
        assertFalse(newPendingId.equals(store.load().pending.get(0).pendingId));
    }

    @Test
    public void leaseFailureWaitChannelDoesNotTightPoll() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);

        // 缓存通道显示 READY，但真实租约获取/执行返回 CHANNEL_LOST
        ChannelStatus cachedReady = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        AutoFreezeScheduler.FreezePerformer leaseFailPerformer = new AutoFreezeScheduler.FreezePerformer() {
            @Override public boolean isChannelReady() { return true; }
            @Override public boolean isPackageMissing(String pkg) { return false; }
            @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, "No lease");
            }
        };
        List<Long> scheduledDelays = new ArrayList<>();
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), leaseFailPerformer,
                () -> cachedReady,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override
                    public void rebuild(List<ManagedStore.PendingRecord> pending, long capturedEpoch, Long timerDelayMs) {
                        scheduledDelays.add(timerDelayMs);
                    }
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> remaining) {}
                });

        ctrl.onTimerTick(settings.getAutoFreezeEpoch());
        assertEquals(Collections.singletonList((Long) null), scheduledDelays);
    }

    @Test
    public void duplicateSameSourceRecoveryAndScreenOffEvaluatesOverdueOnce() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.LEAVE);
        settings.setAutoFreezeDegraded(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        ledger.recordDefer("com.a", PendingFreezeLedger.OVERDUE_PREFIX + "ACTIVE_SERVICE", 6, Long.MAX_VALUE);
        String pendingId = store.load().pending.get(0).pendingId;
        long epoch = settings.getAutoFreezeEpoch();

        AtomicInteger probeCalls = new AtomicInteger(0);
        AutoFreezeScheduler.ForegroundProbe activeProbe = new AutoFreezeScheduler.ForegroundProbe() {
            @Override public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                probeCalls.incrementAndGet();
                return ForegroundKnowledge.ActivityState.BACKGROUND;
            }
            @Override public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.ACTIVE_FGS;
            }
        };
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, activeProbe, countingPerformer(new AtomicInteger()),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long d) {}
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        // 同源恢复 token 重复投递只评估一次
        ctrl.onRecovery("CHAN:ROOT:1", epoch);
        ctrl.onRecovery("CHAN:ROOT:1", epoch);
        assertEquals(1, probeCalls.get());

        // 同一 SCREEN_OFF 广播多次投递（相同 dedupKey）即使时钟推进也只评估一次
        clock.addAndGet(5_000L);
        ctrl.onLeave("com.a", "SCREEN_OFF", epoch, pendingId, SettingsStore.AutoFreezeTiming.LEAVE, "SCREEN_OFF:10");
        clock.addAndGet(5_000L);
        ctrl.onLeave("com.a", "SCREEN_OFF", epoch, pendingId, SettingsStore.AutoFreezeTiming.LEAVE, "SCREEN_OFF:10");
        assertEquals(2, probeCalls.get());
    }

    @Test
    public void ordinaryStartDoesNotTriggerOverdueReevaluation() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        ledger.recordDefer("com.a", PendingFreezeLedger.OVERDUE_PREFIX + "ACTIVE_SERVICE", 6, Long.MAX_VALUE);

        AtomicInteger freezeCalls = new AtomicInteger(0);
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), countingPerformer(freezeCalls),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long d) {}
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        ctrl.onStart(false);
        assertEquals(0, freezeCalls.get());
        assertEquals(1, store.load().pending.size());
    }

    @Test
    public void rebuildAndDestroySerializedWithoutExceptionsAndDropsPostDestroyCallbacks() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);

        java.util.List<LeaveDetector> fakeDetectors = new java.util.ArrayList<>();
        AtomicInteger freezeCalls = new AtomicInteger(0);
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), countingPerformer(freezeCalls),
                () -> ready,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override
                    public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long d) {
                        for (LeaveDetector ld : fakeDetectors) ld.stop();
                        fakeDetectors.clear();
                        fakeDetectors.add(new LeaveDetector() {
                            @Override public void start(java.util.Set<String> w, Callback cb) {}
                            @Override public void stop() {}
                        });
                    }
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        java.util.concurrent.ExecutorService singleExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<?> f1 = singleExec.submit(() -> ctrl.onStart(false));
            java.util.concurrent.Future<?> f2 = singleExec.submit(ctrl::destroy);
            java.util.concurrent.Future<?> f3 = singleExec.submit(() -> ctrl.onTimerTick(settings.getAutoFreezeEpoch()));
            f1.get();
            f2.get();
            f3.get();
        } finally {
            singleExec.shutdownNow();
        }
        // destroy 之后的回调一律丢弃，零冻结执行
        assertEquals(0, freezeCalls.get());
    }

    @Test
    public void recoveryWaitChannelDoesNotTightPollAndDuplicateTokenPreservesWaiting() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        seedThawed(store, "com.a", "com.future");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        scheduler.register("com.future", "LAUNCH"); // due in 15 min

        ChannelStatus cachedReady = new ChannelStatus(
                ChannelAvailability.READY, FakeExecutor.root().capabilities(), ChannelId.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1);
        AutoFreezeScheduler.FreezePerformer leaseFailPerformer = new AutoFreezeScheduler.FreezePerformer() {
            @Override public boolean isChannelReady() { return true; }
            @Override public boolean isPackageMissing(String pkg) { return false; }
            @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, "No lease");
            }
        };
        List<Long> scheduledDelays = new ArrayList<>();
        RefreezeService.Controller ctrl = new RefreezeService.Controller(
                settings, ledger, scheduler, clock::get, bgProbe(), leaseFailPerformer,
                () -> cachedReady,
                new RefreezeService.Controller.DetectorBridge() {
                    @Override
                    public void rebuild(List<ManagedStore.PendingRecord> p, long e, Long timerDelayMs) {
                        scheduledDelays.add(timerDelayMs);
                    }
                    @Override public void onAfterEvaluation(List<ManagedStore.PendingRecord> r) {}
                });

        long epoch = settings.getAutoFreezeEpoch();
        ctrl.onRecovery("CHAN:ROOT:1", epoch);
        // com.a 得到 WAIT_CHANNEL 后不得排 1s 紧轮询，应按 com.future 排 15 分钟
        assertEquals(Collections.singletonList(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS), scheduledDelays);

        // 重复的同一恢复 token 不清等待集合、不重复触发
        ctrl.onRecovery("CHAN:ROOT:1", epoch);
        assertEquals(1, scheduledDelays.size());
    }

    @Test
    public void pendingIdMismatchInsideRefreezeCriticalSectionDoesNotFreezeNewPending() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        seedThawed(store, "com.a");

        AtomicLong clock = new AtomicLong(1_000L);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.a", "LAUNCH");
        long epoch = settings.getAutoFreezeEpoch();
        String oldPendingId = store.load().pending.get(0).pendingId;
        clock.addAndGet(LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);

        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, clock::get);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, clock::get);
        FakeExecutor exec = FakeExecutor.root();
        AtomicInteger execCalls = new AtomicInteger(0);
        exec.setHandler(op -> {
            execCalls.incrementAndGet();
            return com.hai.helium.exec.ExecResult.ok();
        });

        AutoFreezeScheduler.FreezePerformer performer = RefreezeService.createPerformer(
                coord, settings, engine, reader,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override public ChannelId activeChannel() { return ChannelId.ROOT; }
                    @Override public ActionResult runWithLease(String pkg, FreezeMethod method,
                            java.util.function.Function<com.hai.helium.exec.PrivilegedExecutor, ActionResult> body) {
                        // 在等待租约期间同 epoch 移出并重新登记 com.a，生成新 pendingId
                        try {
                            scheduler.cancel("com.a");
                            scheduler.register("com.a", "LAUNCH");
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        return body.apply(exec);
                    }
                },
                () -> com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false));

        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_EPOCH_MISMATCH,
                scheduler.evaluateAndAct("com.a", epoch, oldPendingId, bgProbe(), performer));
        assertEquals(0, execCalls.get());
        assertEquals(1, store.load().pending.size());
        assertFalse(oldPendingId.equals(store.load().pending.get(0).pendingId));
    }

    @Test
    public void legacyJsonPendingIdMigratedAndDestroyRightBeforeDispatchStopsMutation() throws Exception {
        // 1) Legacy JSON without pendingId gets deterministic non-null pendingId on load
        File storeFile = new File(tmp.getRoot(), "managed_v1.json");
        String legacyJson = "{\"schema\":1,\"entries\":[{\"pkg\":\"com.legacy\",\"iconHidden\":false,\"frozen\":true,"
                + "\"frozenBy\":\"DISABLE\",\"applied\":\"THAWED\",\"appliedAt\":0,\"verifiedAt\":0,"
                + "\"thawed\":true,\"thawedAt\":0,\"schema\":1}],\"pending\":[{\"pkg\":\"com.legacy\","
                + "\"since\":1000,\"trigger\":\"LAUNCH\",\"attempts\":0}]}";
        java.nio.file.Files.write(storeFile.toPath(), legacyJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ManagedStore store = new ManagedStore(storeFile);
        ManagedStore.PendingRecord rec = store.load().pending.get(0);
        org.junit.Assert.assertNotNull(rec.pendingId);
        assertFalse(rec.pendingId.isEmpty());

        // 2) Destroy right before first actual mutation inside createPerformer blocks freeze
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        AtomicLong clock = new AtomicLong(1_000L + LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);

        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, clock::get);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, clock::get);
        FakeExecutor exec = FakeExecutor.root();
        AtomicInteger execCalls = new AtomicInteger(0);
        exec.setHandler(op -> {
            execCalls.incrementAndGet();
            return com.hai.helium.exec.ExecResult.ok();
        });
        java.util.concurrent.atomic.AtomicBoolean destroyedFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
        AutoFreezeScheduler.FreezePerformer performer = RefreezeService.createPerformer(
                coord, settings, engine, reader,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override public ChannelId activeChannel() { return ChannelId.ROOT; }
                    @Override public ActionResult runWithLease(String pkg, FreezeMethod method,
                            java.util.function.Function<com.hai.helium.exec.PrivilegedExecutor, ActionResult> body) {
                        return body.apply(exec);
                    }
                },
                () -> {
                    destroyedFlag.set(true); // Destroyed right before first actual mutation!
                    return com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false);
                },
                destroyedFlag::get);

        scheduler.evaluateIfDue("com.legacy", settings.getAutoFreezeEpoch(), rec.pendingId, bgProbe(), performer);
        assertEquals(0, execCalls.get());
    }

    @Test
    public void destroyedDuringPreReadStopsBeforeFirstMutationAndOverdueReplacedDoesNotFreezeNewPending() throws Exception {
        // B1: 在 FreezeEngine 预读 stateReader.read 期间发生销毁 → 零 recordIntent、零 markIntentIssued、零命令派发
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_b1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(com.hai.helium.managed.ManagedEntry.builder("com.b1")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).thawed(true).applied(AppliedState.THAWED).build())
                .buildForCommit());
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.TIMER);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(
                store, settings, new PendingFreezeLedger(store, settings), () -> 10_000L, null);
        scheduler.register("com.b1", "LAUNCH");
        ManagedStore.PendingRecord oldRec = store.load().pending.get(0);

        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, () -> 10_000L);
        java.util.concurrent.atomic.AtomicBoolean destroyed = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(pkg -> {
            destroyed.set(true); // 销毁发生在 FreezeEngine.apply 内部预读期间！
            return new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
        }, true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, () -> 10_000L);
        java.util.concurrent.atomic.AtomicInteger execCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        com.hai.helium.exec.PrivilegedExecutor exec = new com.hai.helium.exec.PrivilegedExecutor() {
            @Override public ChannelId channelId() { return ChannelId.ROOT; }
            @Override public com.hai.helium.exec.Capabilities capabilities() {
                return com.hai.helium.exec.Capabilities.fromUid(ChannelId.ROOT, 0);
            }
            @Override public com.hai.helium.exec.ExecResult run(com.hai.helium.exec.Operation op) {
                if (op.kind == com.hai.helium.exec.Operation.Kind.APPLY || op.kind == com.hai.helium.exec.Operation.Kind.FORCE_STOP) {
                    execCalls.incrementAndGet();
                }
                return com.hai.helium.exec.ExecResult.of(com.hai.helium.exec.ExecResult.Status.OK, "");
            }
        };
        AutoFreezeScheduler.FreezePerformer performer = RefreezeService.createPerformer(
                coord, settings, engine, reader,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override public ChannelId activeChannel() { return ChannelId.ROOT; }
                    @Override public ActionResult runWithLease(String pkg, FreezeMethod method,
                            java.util.function.Function<com.hai.helium.exec.PrivilegedExecutor, ActionResult> body) {
                        return body.apply(exec);
                    }
                },
                () -> com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                destroyed::get);

        scheduler.evaluateIfDue("com.b1", settings.getAutoFreezeEpoch(), oldRec.pendingId, bgProbe(), performer);
        assertEquals(0, execCalls.get());
        assertEquals(0, store.load().intents.size());

        // B2: 旧 OVERDUE 记录在评估期间被新登记替换 → 不得冻结新待办，也不得删除新待办
        ManagedStore store2 = new ManagedStore(new File(tmp.getRoot(), "managed_b2.json"));
        store2.commit(store2.load().toBuilder()
                .putEntry(com.hai.helium.managed.ManagedEntry.builder("com.b2")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).thawed(true).applied(AppliedState.THAWED).build())
                .buildForCommit());
        AutoFreezeScheduler sched2 = new AutoFreezeScheduler(
                store2, settings, new PendingFreezeLedger(store2, settings), () -> 20_000L, null);
        sched2.register("com.b2", "LAUNCH");
        String oldId = store2.load().pending.get(0).pendingId;
        // 标记为 OVERDUE
        store2.update(s -> {
            ManagedStore.PendingRecord r = s.pending.get(0);
            return s.toBuilder().replacePending(Collections.singletonList(
                    new ManagedStore.PendingRecord(r.pkg, r.sinceMs, r.trigger,
                            r.attempts, "OVERDUE:ACTIVE_SERVICE", r.dueAtMs, r.nextRetryAtMs, r.epoch, r.pendingId)))
                    .buildForCommit();
        });
        // 在 probe 阶段同包被重新登记为新的未来待办（新 pendingId，非 OVERDUE）
        java.util.concurrent.atomic.AtomicInteger b2ExecCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        sched2.reevaluateOnRecovery("rec-1", new AutoFreezeScheduler.ForegroundProbe() {
            @Override public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                try {
                    sched2.cancel("com.b2");
                    sched2.register("com.b2", "LAUNCH");
                } catch (Exception ignored) {}
                return ForegroundKnowledge.ActivityState.BACKGROUND;
            }
            @Override public ForegroundKnowledge.ServiceState readService(String pkg) {
                return ForegroundKnowledge.ServiceState.NONE;
            }
        }, new AutoFreezeScheduler.FreezePerformer() {
            @Override public boolean isChannelReady() { return true; }
            @Override public boolean isPackageMissing(String pkg) { return false; }
            @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                b2ExecCalls.incrementAndGet();
                return ActionResult.of(ActionStatus.OK, pkg, FreezeMethod.DISABLE, "ok");
            }
        });
        assertEquals(0, b2ExecCalls.get());
        assertEquals(1, store2.load().pending.size());
        org.junit.Assert.assertNotEquals(oldId, store2.load().pending.get(0).pendingId);
    }

    @Test
    public void normalRecoveryWithRealPerformerLeaseFailureUpdatesWaitChannelAndAttempts() throws Exception {
        // B3: 普通恢复时真实 performer 租约失败（runWithLease 返回 CHANNEL_LOST）→ 返回 WAIT_CHANNEL 且不递增错误次数
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_b3.json"));
        store.commit(store.load().toBuilder()
                .putEntry(com.hai.helium.managed.ManagedEntry.builder("com.b3")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).thawed(true).applied(AppliedState.THAWED).build())
                .buildForCommit());
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.TIMER);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AtomicLong clock = new AtomicLong(1_000L);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
        scheduler.register("com.b3", "LAUNCH");
        clock.set(20 * 60_000L);

        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, clock::get);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, clock::get);

        AutoFreezeScheduler.FreezePerformer leaseFailPerformer = RefreezeService.createPerformer(
                coord, settings, engine, reader,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override public ChannelId activeChannel() { return ChannelId.ROOT; }
                    @Override public ActionResult runWithLease(String pkg, FreezeMethod method,
                            java.util.function.Function<com.hai.helium.exec.PrivilegedExecutor, ActionResult> body) {
                        return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, "Lease busy");
                    }
                },
                () -> com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                () -> false);

        java.util.Map<String, AutoFreezeScheduler.EvalResult> out = scheduler.reevaluateOnRecovery("rec-lease-fail", bgProbe(), leaseFailPerformer);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.WAIT_CHANNEL, out.get("com.b3").outcome);
        assertEquals(0, store.load().pending.get(0).attempts);
    }

    @Test
    public void destroyAtDuePreReadBootIdAndIssuedStopsDispatchClearsIntentAndKeepsZeroAttempts() throws Exception {
        // B2a：时钟推进到期；分别在 1) engine 预读、2) 读 bootId、3) ISSUED 持久化 时触发销毁，断言各 hook 均命中、变更调用数=0、意图已清、attempts 不变
        java.util.concurrent.atomic.AtomicBoolean preReadHookHit = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean bootIdHookHit = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean issuedHookHit = new java.util.concurrent.atomic.AtomicBoolean(false);

        for (int phase = 0; phase < 3; phase++) {
            final int targetPhase = phase;
            ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_b2a_" + phase + ".json"));
            store.commit(store.load().toBuilder()
                    .putEntry(com.hai.helium.managed.ManagedEntry.builder("com.b2a")
                            .frozen(true).frozenBy(FreezeMethod.DISABLE).thawed(true).applied(AppliedState.THAWED).build())
                    .buildForCommit());
            SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
            settings.setAutoFreeze(true);
            settings.setAutoFreezeTiming(SettingsStore.AutoFreezeTiming.TIMER);
            PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
            AtomicLong clock = new AtomicLong(1_000L);
            AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, clock::get, null);
            scheduler.register("com.b2a", "LAUNCH");
            ManagedStore.PendingRecord pendingRec = store.load().pending.get(0);
            clock.set(pendingRec.dueAtMs + 1_000L); // 真正把时钟推进到期限

            java.util.concurrent.atomic.AtomicBoolean destroyed = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicInteger mutationCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
            com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, clock::get);
            // isPackageMissing 仅走 publicQuery(null exec)，不会调用 exec.run(READ_PACKAGE_STATE)
            com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                    pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false),
                    true);
            if (targetPhase == 2) {
                store.setCrashHook((tmpFile, targetFile) -> {
                    // 仅在磁盘已存在 INTENT（即当前正在持久化 ISSUED）时触发销毁
                    boolean hasIntentOnDisk = false;
                    for (ManagedStore.IntentRecord ir : store.load().intents) {
                        if (ir.phase == ManagedStore.IntentPhase.INTENT) {
                            hasIntentOnDisk = true;
                            break;
                        }
                    }
                    if (hasIntentOnDisk) {
                        issuedHookHit.set(true);
                        destroyed.set(true);
                    }
                });
            }
            com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, clock::get);
            com.hai.helium.exec.PrivilegedExecutor exec = new com.hai.helium.exec.PrivilegedExecutor() {
                @Override public ChannelId channelId() { return ChannelId.ROOT; }
                @Override public com.hai.helium.exec.Capabilities capabilities() {
                    return com.hai.helium.exec.Capabilities.fromUid(ChannelId.ROOT, 0);
                }
                @Override public String currentBootId() {
                    if (targetPhase == 1) {
                        bootIdHookHit.set(true);
                        destroyed.set(true); // 2) 读 bootId 期间销毁
                    }
                    return "boot-b2a";
                }
                @Override public com.hai.helium.exec.ExecResult run(com.hai.helium.exec.Operation op) {
                    if (op.kind == com.hai.helium.exec.Operation.Kind.READ_STATE) {
                        if (targetPhase == 0) {
                            preReadHookHit.set(true);
                            destroyed.set(true); // 1) 仅在 FreezeEngine 预读期间销毁
                        }
                        return new com.hai.helium.exec.ExecResult(
                                com.hai.helium.exec.ExecResult.Status.OK, 0, "", "", -1,
                                new com.hai.helium.exec.PackageStateData(true, true, true, 0, false, null, "PARSED"), 0);
                    }
                    if (op.kind == com.hai.helium.exec.Operation.Kind.APPLY
                            || op.kind == com.hai.helium.exec.Operation.Kind.FORCE_STOP) {
                        mutationCalls.incrementAndGet();
                    }
                    return com.hai.helium.exec.ExecResult.of(com.hai.helium.exec.ExecResult.Status.OK, "");
                }
            };
            AutoFreezeScheduler.FreezePerformer performer = RefreezeService.createPerformer(
                    coord, settings, engine, reader,
                    new RefreezeService.RefreezeExecutorProvider() {
                        @Override public ChannelId activeChannel() { return ChannelId.ROOT; }
                        @Override public ActionResult runWithLease(String pkg, FreezeMethod method,
                                java.util.function.Function<com.hai.helium.exec.PrivilegedExecutor, ActionResult> body) {
                            return body.apply(exec);
                        }
                    },
                    () -> com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                    destroyed::get);

            scheduler.evaluateIfDue("com.b2a", settings.getAutoFreezeEpoch(), pendingRec.pendingId, bgProbe(), performer);
            assertEquals("phase=" + phase, 0, mutationCalls.get());
            assertEquals("phase=" + phase, 0, store.load().intents.size());
            assertEquals("phase=" + phase, 0, store.load().pending.get(0).attempts);
        }
        assertTrue(preReadHookHit.get());
        assertTrue(bootIdHookHit.get());
        assertTrue(issuedHookHit.get());
    }
}
