package com.hai.helium.restore;

import static com.hai.helium.restore.AutoFreezeScheduler.AttemptOutcome.*;
import static com.hai.helium.restore.ForegroundKnowledge.ActivityState.BACKGROUND;
import static com.hai.helium.restore.ForegroundKnowledge.ActivityState.FOREGROUND;
import static com.hai.helium.restore.ForegroundKnowledge.ServiceState.ACTIVE_FGS;
import static com.hai.helium.restore.ForegroundKnowledge.ServiceState.NONE;
import static org.junit.Assert.*;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.action.ActionResult;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.action.FreezeEngine;
import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.action.QuarantineTracker;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

public class AutoFreezeExternalThawTest {
    private static final String PKG = "com.example.external";
    private static final long NOW = 10_000L;
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private ManagedStore store;
    private SettingsStore settings;
    private PendingFreezeLedger ledger;
    private AutoFreezeScheduler scheduler;
    private int calls;
    private int stops;
    private final List<Long> rechecks = new ArrayList<>();

    @Before
    public void setUp() {
        store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        ledger = new PendingFreezeLedger(store, settings);
        scheduler = new AutoFreezeScheduler(store, settings, ledger, () -> NOW,
                new AutoFreezeScheduler.ServiceBridge() {
                    @Override public void ensureRunning() {}
                    @Override public void scheduleRecheck(String pkg, long delay, long epoch) {
                        rechecks.add(delay);
                    }
                    @Override public void stopService() { stops++; }
                });
    }

    @Test
    public void registersOnlyExistingExternalThawsWithTimerAndEpoch() throws Exception {
        settings.incrementAutoFreezeEpoch();
        seed(external(PKG), entry("com.frozen", AppliedState.FROZEN), entry("com.unknown", AppliedState.UNKNOWN),
                external("com.missing"));
        assertEquals(1, ledger.registerExternallyThawed(store.load().entries.values(),
                pkg -> !pkg.equals("com.missing"), NOW));
        ManagedStore.PendingRecord record = solePending();
        assertEquals(PKG, record.pkg);
        assertEquals("EXTERNAL_THAW", record.trigger);
        assertEquals(NOW, record.sinceMs);
        assertEquals(NOW + 15 * 60_000L, record.dueAtMs);
        assertEquals(settings.getAutoFreezeEpoch(), record.epoch);
        assertNotNull(record.pendingId);
    }

    @Test
    public void disabledRegistrationDoesNotWrite() throws Exception {
        seed(external(PKG));
        settings.setAutoFreeze(false);
        long version = store.currentVersion();
        assertEquals(0, registerExternal());
        assertEquals(version, store.currentVersion());
        assertTrue(ledger.list().isEmpty());
    }

    @Test
    public void repeatedRegistrationDoesNotReplaceOverdueRecord() throws Exception {
        seedExternal();
        markOverdue();
        ManagedStore.PendingRecord before = solePending();
        long version = store.currentVersion();
        assertEquals(0, registerExternal());
        ManagedStore.PendingRecord after = solePending();
        assertEquals(6, after.attempts);
        assertEquals(before.dueAtMs, after.dueAtMs);
        assertEquals(before.pendingId, after.pendingId);
        assertEquals(version, store.currentVersion());
    }

    @Test
    public void enableBackfillIncludesBothThawKindsAndSkipsUnknown() throws Exception {
        seed(external(PKG), entry("com.temp", AppliedState.THAWED), entry("com.unknown", AppliedState.UNKNOWN));
        assertEquals(2, ledger.backfillThawed(store.load().entries.values(), pkg -> true, NOW));
        assertEquals(java.util.Set.of(PKG, "com.temp"),
                ledger.list().stream().map(record -> record.pkg).collect(Collectors.toSet()));
    }

    @Test
    public void canMarkAndDeferExternalThawButNotUnknown() throws Exception {
        seedExternal();
        ManagedStore.PendingRecord record = solePending();
        assertTrue(ledger.markDue(PKG, "LEAVE", NOW, record.epoch, record.pendingId));
        assertEquals(NOW, solePending().dueAtMs);
        assertTrue(ledger.recordDeferIfMatches(PKG, record.pendingId, record.epoch, "IN_USE", 1, NOW + 10_000L));
        assertEquals(1, solePending().attempts);
        assertEquals(NOW + 10_000L, solePending().nextRetryAtMs);
        seed(entry(PKG, AppliedState.UNKNOWN));
        assertFalse(ledger.markDue(PKG, "LEAVE", NOW, record.epoch, record.pendingId));
        assertFalse(ledger.recordDeferIfMatches(PKG, record.pendingId, record.epoch, "IN_USE", 2, NOW));
    }

    @Test
    public void foregroundDefersWithoutRefreezing() throws Exception {
        seedExternal();
        assertEquals(DEFERRED, evaluate(probe(FOREGROUND, NONE), result(ActionStatus.OK)));
        assertEquals(0, calls);
        assertEquals(1, solePending().attempts);
        assertEquals(List.of(10_000L), rechecks);
    }

    @Test
    public void foregroundServiceDefersWithoutRefreezing() throws Exception {
        seedExternal();
        assertEquals(DEFERRED, evaluate(probe(BACKGROUND, ACTIVE_FGS), result(ActionStatus.OK)));
        assertEquals(0, calls);
        assertEquals("ACTIVE_SERVICE", solePending().deferReason);
    }

    @Test
    public void externalThawUsesGlobalMethodWhileTemporaryThawUsesOriginalMethod() {
        assertEquals(FreezeMethod.HIDE, AutoFreezeScheduler.methodFor(external(PKG), FreezeMethod.HIDE));
        ManagedEntry thawed = entry(PKG, AppliedState.THAWED);
        assertEquals(FreezeMethod.SUSPEND, AutoFreezeScheduler.methodFor(thawed, FreezeMethod.HIDE));
        assertEquals(FreezeMethod.HIDE,
                AutoFreezeScheduler.methodFor(thawed.toBuilder().frozenBy(null).build(), FreezeMethod.HIDE));
    }

    @Test
    public void externalThawWithoutGlobalMethodWaitsForChannel() throws Exception {
        seedExternal();
        settings.setFreezeMethod(null);
        assertEquals(WAIT_CHANNEL, evaluate(probe(BACKGROUND, NONE), result(ActionStatus.OK)));
        assertEquals(0, calls);
        assertEquals(0, solePending().attempts);
    }

    @Test
    public void unknownResultRemovesRecordOnceEntryIsUnknown() throws Exception {
        assertUncertainResultClearsRecord(ActionStatus.UNKNOWN, false);
    }

    @Test
    public void timeoutResultRemovesRecordOnceEntryIsUnknown() throws Exception {
        assertUncertainResultClearsRecord(ActionStatus.TIMEOUT, false);
    }

    @Test
    public void channelLossRemovesRecordOnceEntryIsUnknown() throws Exception {
        assertUncertainResultClearsRecord(ActionStatus.CHANNEL_LOST, false);
    }

    @Test
    public void overdueAttemptAlsoClearsRecordOnceEntryIsUnknown() throws Exception {
        assertUncertainResultClearsRecord(ActionStatus.UNKNOWN, true);
    }

    @Test
    public void unknownResultRetainsRetryIfTemporaryThawStillPending() throws Exception {
        seed(entry(PKG, AppliedState.THAWED));
        assertTrue(ledger.register(PKG, "LAUNCH", NOW));
        assertEquals(DEFERRED, evaluate(probe(BACKGROUND, NONE), result(ActionStatus.UNKNOWN)));
        assertEquals(1, solePending().attempts);
        assertEquals(List.of(10_000L), rechecks);
        assertEquals(0, stops);
    }

    @Test
    public void channelLossRetainsPendingEntryWhenLeaseFailedBeforeMutation() throws Exception {
        seedExternal();
        assertEquals(WAIT_CHANNEL, evaluate(probe(BACKGROUND, NONE), result(ActionStatus.CHANNEL_LOST)));
        assertEquals(0, solePending().attempts);
        assertEquals(0, stops);
    }

    @Test
    public void overdueExternalEntryRefreezesOnceOnScreenOff() throws Exception {
        seedExternal();
        markOverdue();
        var performer = result(ActionStatus.OK);
        var probe = probe(BACKGROUND, NONE);
        assertEquals(FROZEN, scheduler.evaluateOverdueOnce(PKG, settings.getAutoFreezeEpoch(),
                "SCREEN_OFF:1", probe, performer));
        assertEquals(REMOVED_NOT_MANAGED, scheduler.evaluateOverdueOnce(PKG, settings.getAutoFreezeEpoch(),
                "SCREEN_OFF:1", probe, performer));
        assertEquals(1, calls);
        assertTrue(ledger.list().isEmpty());
    }

    @Test
    public void disablingClearsPendingAndInvalidatesQueuedAction() throws Exception {
        seedExternal();
        long oldEpoch = settings.getAutoFreezeEpoch();
        scheduler.disableAutoFreeze();
        assertEquals(oldEpoch + 1, settings.getAutoFreezeEpoch());
        assertTrue(ledger.list().isEmpty());
        assertEquals(SKIPPED_DISABLED, scheduler.evaluateAndAct(PKG, oldEpoch,
                probe(BACKGROUND, NONE), result(ActionStatus.OK)));
        assertEquals(0, calls);
    }

    @Test
    public void realPerformerUsesGlobalMethodAndVerifiesSuccessfulRefreeze() throws Exception {
        seedExternal();
        List<Operation.Kind> mutations = new ArrayList<>();
        assertEquals(FROZEN, evaluate(probe(BACKGROUND, NONE), realPerformer(1, mutations, null)));
        assertEquals(List.of(Operation.Kind.FORCE_STOP, Operation.Kind.APPLY), mutations);
        ManagedEntry updated = store.load().entries.get(PKG);
        assertEquals(AppliedState.FROZEN, updated.applied);
        assertEquals(FreezeMethod.DISABLE, updated.frozenBy);
        assertEquals(Integer.valueOf(1), updated.origEnabledRaw);
    }

    @Test
    public void realPerformerDoesNotMutateExternallyRefrozenApp() throws Exception {
        seedExternal();
        List<Operation.Kind> mutations = new ArrayList<>();
        assertEquals(REMOVED_NOT_MANAGED, evaluate(probe(BACKGROUND, NONE), realPerformer(3, mutations, null)));
        assertTrue(mutations.isEmpty());
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get(PKG).applied);
        assertTrue(ledger.list().isEmpty());
    }

    @Test
    public void schedulerDropsPendingIfManualFreezeAlreadyCompleted() throws Exception {
        seedExternal();
        seed(entry(PKG, AppliedState.FROZEN));
        assertEquals(REMOVED_NOT_MANAGED, evaluate(probe(BACKGROUND, NONE), result(ActionStatus.OK)));
        assertEquals(0, calls);
        assertTrue(ledger.list().isEmpty());
    }

    @Test
    public void performerRechecksPendingInsideLockAfterManualFreeze() throws Exception {
        seedExternal();
        List<Operation.Kind> mutations = new ArrayList<>();
        evaluate(probe(BACKGROUND, NONE), realPerformer(3, mutations, entry(PKG, AppliedState.FROZEN)));
        assertTrue(mutations.isEmpty());
        assertEquals(FreezeMethod.SUSPEND, store.load().entries.get(PKG).frozenBy);
        assertTrue(ledger.list().isEmpty());
    }

    @Test
    public void registrationRechecksEntryAfterExistenceProbe() throws Exception {
        seed(external(PKG));
        assertEquals(0, ledger.registerExternallyThawed(store.load().entries.values(), pkg -> {
            seedUnchecked(entry(PKG, AppliedState.FROZEN));
            return true;
        }, NOW));
        assertTrue(ledger.list().isEmpty());
        assertEquals(AppliedState.FROZEN, store.load().entries.get(PKG).applied);
    }

    @Test
    public void registrationRechecksEpochAfterExistenceProbe() throws Exception {
        seed(external(PKG));
        assertEquals(0, ledger.registerExternallyThawed(store.load().entries.values(), pkg -> {
            settings.incrementAutoFreezeEpoch();
            return true;
        }, NOW));
        assertTrue(ledger.list().isEmpty());
    }

    private AutoFreezeScheduler.FreezePerformer realPerformer(int initialEnabled,
            List<Operation.Kind> mutations, ManagedEntry changedBeforeLock) {
        settings.setForceStopOnFreeze(true);
        AtomicInteger enabled = new AtomicInteger(initialEnabled);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, enabled.get(), false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.FORCE_STOP || op.kind == Operation.Kind.APPLY) {
                mutations.add(op.kind);
            }
            if (op.kind == Operation.Kind.APPLY) {
                assertEquals(FreezeMethod.DISABLE, op.method);
                enabled.set(3);
            }
            return ExecResult.ok();
        });
        AppStateReader reader = new AppStateReader(pkg -> new AppStateReader.PublicQueryResult(
                true, true, true, enabled.get(), false, false), true);
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coordinator = new OperationCoordinator(store, quarantine, () -> NOW);
        FreezeEngine engine = new FreezeEngine(coordinator, reader, quarantine, () -> NOW);
        return RefreezeService.createPerformer(coordinator, settings, engine, reader,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override public ChannelId activeChannel() { return ChannelId.ROOT; }
                    @Override public ActionResult runWithLease(String pkg, FreezeMethod method,
                            Function<PrivilegedExecutor, ActionResult> body) {
                        assertEquals(FreezeMethod.DISABLE, method);
                        if (changedBeforeLock != null) {
                            seedUnchecked(changedBeforeLock);
                        }
                        return body.apply(exec);
                    }
                }, () -> ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false));
    }

    private void assertUncertainResultClearsRecord(ActionStatus status, boolean overdue) throws Exception {
        seedExternal();
        var performer = performer(method -> {
            seedUnchecked(entry(PKG, AppliedState.UNKNOWN));
            return ActionResult.of(status, PKG, method, null);
        });
        if (overdue) {
            markOverdue();
        }
        var background = probe(BACKGROUND, NONE);
        var outcome = overdue ? scheduler.evaluateOverdueOnce(PKG, settings.getAutoFreezeEpoch(),
                "SCREEN_OFF:1", background, performer) : evaluate(background, performer);
        assertEquals(REMOVED_NOT_MANAGED, outcome);
        assertTrue(ledger.list().isEmpty());
        assertEquals(1, stops);
        assertEquals(0, registerExternal());
    }

    private void markOverdue() throws IOException {
        ManagedStore.PendingRecord record = solePending();
        assertTrue(ledger.recordDeferIfMatches(PKG, record.pendingId, record.epoch,
                "OVERDUE:IN_USE", 6, Long.MAX_VALUE));
    }

    private AutoFreezeScheduler.AttemptOutcome evaluate(AutoFreezeScheduler.ForegroundProbe probe,
            AutoFreezeScheduler.FreezePerformer performer) throws IOException {
        return scheduler.evaluateAndAct(PKG, settings.getAutoFreezeEpoch(), probe, performer);
    }

    private AutoFreezeScheduler.FreezePerformer result(ActionStatus result) {
        return performer(method -> ActionResult.of(result, PKG, method, null));
    }

    private AutoFreezeScheduler.FreezePerformer performer(Function<FreezeMethod, ActionResult> result) {
        return new AutoFreezeScheduler.FreezePerformer() {
            @Override public boolean isChannelReady() { return true; }
            @Override public boolean isPackageMissing(String pkg) { return false; }
            @Override public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStop) {
                calls++;
                return result.apply(method);
            }
        };
    }

    private static AutoFreezeScheduler.ForegroundProbe probe(ForegroundKnowledge.ActivityState activity,
            ForegroundKnowledge.ServiceState service) {
        return new AutoFreezeScheduler.ForegroundProbe() {
            @Override public ForegroundKnowledge.ActivityState readActivity(String pkg) { return activity; }
            @Override public ForegroundKnowledge.ServiceState readService(String pkg) { return service; }
        };
    }

    private void seedExternal() throws IOException {
        seed(external(PKG));
        assertEquals(1, registerExternal());
    }

    private int registerExternal() throws IOException {
        return ledger.registerExternallyThawed(store.load().entries.values(), pkg -> true, NOW);
    }

    private ManagedStore.PendingRecord solePending() {
        assertEquals(1, ledger.list().size());
        return ledger.list().get(0);
    }

    private static ManagedEntry external(String pkg) {
        return entry(pkg, AppliedState.EXTERNALLY_THAWED);
    }

    private static ManagedEntry entry(String pkg, AppliedState state) {
        return ManagedEntry.builder(pkg).frozen(true).frozenBy(FreezeMethod.SUSPEND)
                .applied(state).thawed(state == AppliedState.THAWED).build();
    }

    private void seed(ManagedEntry... entries) throws IOException {
        store.update(snapshot -> {
            var builder = snapshot.toBuilder();
            for (ManagedEntry entry : entries) {
                builder.putEntry(entry);
            }
            return builder.buildForCommit();
        });
    }

    private void seedUnchecked(ManagedEntry entry) {
        try {
            seed(entry);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
