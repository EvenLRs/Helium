package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import com.hai.helium.HiddenSet;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class RefreezeAllTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void refreezesOnlyThawedActiveEntries() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 1000L);

        AtomicBoolean disabled = new AtomicBoolean(false);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, disabled.get() ? 3 : 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, disabled.get() ? 3 : 0, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.APPLY) {
                disabled.set(true);
            }
            return ExecResult.ok();
        });

        Map<String, ManagedEntry> entries = new HashMap<>();
        entries.put("com.thawed", ManagedEntry.builder("com.thawed")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());
        entries.put("com.already_frozen", ManagedEntry.builder("com.already_frozen")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        entries.put("com.gone", ManagedEntry.builder("com.gone")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());

        ManagedStore.Snapshot stored = store.commit(new ManagedStore.Snapshot(
                1, ManagedStore.StoreState.LOADED, entries, null, null, null, null, null, null));
        ManagedView view = ManagedView.build(new HiddenSet(), stored, Collections.singleton("com.gone"));

        RefreezeAll refreeze = new RefreezeAll(new FreezeEngine(coord, reader, quarantine, () -> 1000L));
        RefreezeAll.BatchOutcome outcome = refreeze.execute(view, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);

        assertEquals(1, outcome.succeeded);
        assertEquals(0, outcome.failed);
        assertEquals("com.thawed", outcome.results.get(0).packageName);
    }

    @Test
    public void coordinatorsUsingTheSameStoreSharePackageLocks() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        OperationCoordinator manual = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        OperationCoordinator automatic = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        assertSame(manual.lockForPackage("com.ext"), automatic.lockForPackage("com.ext"));
    }

    @Test
    public void staleExternalCandidateDoesNotOverrideEarlierAutomaticFreeze() throws Exception {
        String pkg = "com.ext";
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator manual = new OperationCoordinator(store, quarantine, () -> 1000L);
        OperationCoordinator automatic = new OperationCoordinator(store, quarantine, () -> 1000L);
        ManagedEntry external = ManagedEntry.builder(pkg).frozen(true).frozenBy(FreezeMethod.SUSPEND)
                .applied(AppliedState.EXTERNALLY_THAWED).build();
        store.update(snapshot -> snapshot.toBuilder().putEntry(external).buildForCommit());
        ManagedView staleView = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        synchronized (automatic.lockForPackage(pkg)) {
            automatic.commitEntryAndClearIntent(null, external.toBuilder().frozenBy(FreezeMethod.DISABLE)
                    .applied(AppliedState.FROZEN).build());
        }

        AtomicInteger calls = new AtomicInteger();
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            calls.incrementAndGet();
            return ExecResult.ok();
        });
        AppStateReader reader = new AppStateReader(
                p -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        RefreezeAll batch = new RefreezeAll(new FreezeEngine(manual, reader, quarantine, () -> 1000L));
        RefreezeAll.BatchOutcome result = batch.execute(staleView, 0, FreezeMethod.SUSPEND, true,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertEquals(1, result.succeeded);
        assertEquals(ActionStatus.ALREADY_IN_STATE, result.results.get(0).status);
        assertEquals(0, calls.get());
        assertEquals(AppliedState.FROZEN, store.load().entries.get(pkg).applied);
        assertEquals(FreezeMethod.DISABLE, store.load().entries.get(pkg).frozenBy);
    }

    @Test
    public void confirmedExternalThawUsesGlobalMethodAndNewEnabledValue() throws Exception {
        BatchFixture fixture = new BatchFixture();
        fixture.seed("com.ext", AppliedState.EXTERNALLY_THAWED, 1);
        RefreezeAll.BatchOutcome result = fixture.execute();
        assertEquals(1, result.succeeded);
        assertEquals(List.of(Operation.Kind.FORCE_STOP, Operation.Kind.APPLY), fixture.mutations.get("com.ext"));
        ManagedEntry updated = fixture.store.load().entries.get("com.ext");
        assertEquals(AppliedState.FROZEN, updated.applied);
        assertEquals(FreezeMethod.DISABLE, updated.frozenBy);
        assertEquals(Integer.valueOf(1), updated.origEnabledRaw);
    }

    @Test
    public void externalRefreezeBeforeBatchProducesUnknownWithoutMutations() throws Exception {
        BatchFixture fixture = new BatchFixture();
        fixture.seed("com.ext", AppliedState.EXTERNALLY_THAWED, 3);
        RefreezeAll.BatchOutcome result = fixture.execute();
        assertEquals(1, result.failed);
        assertEquals(ActionStatus.UNKNOWN, result.results.get(0).status);
        assertEquals(AppliedState.UNKNOWN, fixture.store.load().entries.get("com.ext").applied);
        assertEquals(Map.of(), fixture.mutations);
    }

    @Test
    public void batchProcessesBothTemporaryAndExternalThaws() throws Exception {
        BatchFixture fixture = new BatchFixture();
        fixture.seed("com.ext", AppliedState.EXTERNALLY_THAWED, 0);
        fixture.seed("com.temp", AppliedState.THAWED, 1);
        RefreezeAll.BatchOutcome result = fixture.execute();
        assertEquals(2, result.succeeded);
        assertEquals(0, result.failed);
        assertEquals(java.util.Set.of("com.ext", "com.temp"), fixture.mutations.keySet());
    }

    @Test
    public void hardProtectionStillAppliesToExternallyThawedSystemPackages() throws Exception {
        BatchFixture fixture = new BatchFixture();
        fixture.seed("com.android.x", AppliedState.EXTERNALLY_THAWED, 1);
        fixture.seed("com.android.systemui", AppliedState.EXTERNALLY_THAWED, 1);
        RefreezeAll.BatchOutcome result = fixture.execute();
        assertEquals(1, result.succeeded);
        assertEquals(1, result.failed);
        assertEquals(ActionStatus.PROTECTED, result.results.stream()
                .filter(item -> item.packageName.equals("com.android.systemui")).findFirst().orElseThrow().status);
        assertEquals(java.util.Set.of("com.android.x"), fixture.mutations.keySet());
    }

    @Test
    public void progressListenerSeesEachPackageFinishBeforeTheNextStarts() throws Exception {
        BatchFixture fixture = new BatchFixture();
        fixture.seed("com.a", AppliedState.THAWED, 1);
        fixture.seed("com.android.systemui", AppliedState.THAWED, 1);
        List<String> events = new ArrayList<>();
        fixture.listener = new RefreezeAll.ProgressListener() {
            @Override
            public void onBatchStarting(List<String> packages) {
                events.add("batch " + packages);
            }

            @Override
            public void onPackageStarting(String pkg) {
                events.add("start " + pkg);
            }

            @Override
            public void onPackageFinished(String pkg, ActionResult result) {
                events.add("end " + pkg + " " + result.isSuccess());
            }
        };
        RefreezeAll.BatchOutcome outcome = fixture.execute();
        List<String> order = new ArrayList<>();
        for (ActionResult r : outcome.results) order.add(r.packageName);
        List<String> expected = new ArrayList<>();
        expected.add("batch " + order);
        for (ActionResult r : outcome.results) {
            expected.add("start " + r.packageName);
            expected.add("end " + r.packageName + " " + r.isSuccess());
        }
        assertEquals(expected, events);
        assertEquals(1, outcome.succeeded);
        assertEquals(1, outcome.failed);
    }

    @Test
    public void missingExecutorProducesNoResultsAndNoProgress() throws Exception {
        BatchFixture fixture = new BatchFixture();
        fixture.seed("com.a", AppliedState.THAWED, 1);
        RefreezeAll batch = new RefreezeAll(new FreezeEngine(
                new OperationCoordinator(fixture.store, new QuarantineTracker(), () -> 1000L),
                new AppStateReader(p -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true),
                new QuarantineTracker(), () -> 1000L));
        List<String> started = new ArrayList<>();
        RefreezeAll.BatchOutcome outcome = batch.execute(
                ManagedView.build(new HiddenSet(), fixture.store.load(), Collections.emptySet()),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null,
                new RefreezeAll.ProgressListener() {
                    @Override
                    public void onBatchStarting(List<String> packages) {
                        started.addAll(packages);
                    }
                });
        assertEquals(0, outcome.results.size());
        assertEquals(Collections.emptyList(), started);
    }

    private final class BatchFixture {
        final ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "batch.json"));
        final Map<String, List<Operation.Kind>> mutations = new LinkedHashMap<>();
        final Map<String, Integer> enabled = new HashMap<>();
        RefreezeAll.ProgressListener listener;

        void seed(String pkg, AppliedState state, int initialEnabled) throws Exception {
            enabled.put(pkg, initialEnabled);
            ManagedEntry entry = ManagedEntry.builder(pkg).frozen(true).frozenBy(FreezeMethod.SUSPEND)
                    .origEnabledRaw(0).applied(state).thawed(state == AppliedState.THAWED).build();
            store.update(snapshot -> snapshot.toBuilder().putEntry(entry).buildForCommit());
        }

        RefreezeAll.BatchOutcome execute() {
            QuarantineTracker quarantine = new QuarantineTracker();
            OperationCoordinator coordinator = new OperationCoordinator(store, quarantine, () -> 1000L);
            AppStateReader reader = new AppStateReader(pkg -> new AppStateReader.PublicQueryResult(
                    true, true, true, enabled.get(pkg), false, false), true);
            FakeExecutor exec = FakeExecutor.root();
            exec.setHandler(op -> {
                if (op.kind == Operation.Kind.READ_STATE) {
                    return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                            new PackageStateData(true, true, false, enabled.get(op.pkg), false, null, "PARSED"), 0);
                }
                if (op.kind == Operation.Kind.FORCE_STOP || op.kind == Operation.Kind.APPLY) {
                    mutations.computeIfAbsent(op.pkg, ignored -> new ArrayList<>()).add(op.kind);
                }
                if (op.kind == Operation.Kind.APPLY) {
                    assertEquals(FreezeMethod.DISABLE, op.method);
                    enabled.put(op.pkg, 3);
                }
                return ExecResult.ok();
            });
            RefreezeAll batch = new RefreezeAll(new FreezeEngine(coordinator, reader, quarantine, () -> 1000L));
            return batch.execute(ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet()),
                    0, FreezeMethod.DISABLE, true,
                    ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, listener);
        }
    }
}
