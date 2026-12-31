package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.action.ActionResult;
import com.hai.helium.action.FreezeEngine;
import com.hai.helium.action.FreezeProgressTracker;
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

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

public class RefreezeServicePreservationTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static AutoFreezeScheduler.ForegroundProbe backgroundProbe() {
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

    @Test
    public void autoFreezeRefreezePreservesIconHiddenAndManagementFieldsWithoutWritingConfigStore() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        settings.setFreezeMethod(FreezeMethod.DISABLE);

        // Simulate a ConfigStore / HiddenSet file on disk and verify zero writes to it
        File configFile = new File(tmp.getRoot(), "config_store.json");
        byte[] initialConfigBytes = "{\"hidden\":[\"com.a\"]}".getBytes(StandardCharsets.UTF_8);
        Files.write(configFile.toPath(), initialConfigBytes);
        long initialConfigModified = configFile.lastModified();

        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a")
                        .iconHidden(true)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.THAWED)
                        .thawed(true)
                        .thawedAtMs(1234L)
                        .origEnabledRaw(0)
                        .build())
                .buildForCommit());

        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, () -> 5000L, null);
        scheduler.register("com.a", "LAUNCH");

        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coordinator = new OperationCoordinator(store, quarantine, () -> 5000L);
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
        FreezeEngine engine = new FreezeEngine(coordinator, reader, quarantine, () -> 5000L);

        AutoFreezeScheduler.FreezePerformer performer = RefreezeService.createPerformer(
                coordinator,
                settings,
                engine,
                reader,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override
                    public ChannelId activeChannel() {
                        return ChannelId.ROOT;
                    }

                    @Override
                    public ActionResult runWithLease(String pkg,
                                                     FreezeMethod method,
                                                     Function<PrivilegedExecutor, ActionResult> body) {
                        return body.apply(exec);
                    }
                },
                () -> ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false));

        AutoFreezeScheduler.AttemptOutcome outcome =
                scheduler.onLeave("com.a", "LEAVE", backgroundProbe(), performer);

        assertEquals(AutoFreezeScheduler.AttemptOutcome.FROZEN, outcome);
        ManagedStore.Snapshot after = store.load();
        ManagedEntry updated = after.entries.get("com.a");
        assertNotNull(updated);
        assertTrue("iconHidden must be preserved", updated.iconHidden);
        assertTrue(updated.frozen);
        assertEquals(FreezeMethod.DISABLE, updated.frozenBy);
        assertEquals(ChannelId.ROOT, updated.appliedBy);
        assertEquals(AppliedState.FROZEN, updated.applied);
        assertFalse(updated.thawed);
        assertEquals(1234L, updated.thawedAtMs);
        assertEquals(Integer.valueOf(0), updated.origEnabledRaw);
        assertTrue(after.pending.isEmpty());

        assertEquals(initialConfigModified, configFile.lastModified());
        assertEquals(new String(initialConfigBytes, StandardCharsets.UTF_8),
                new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void autoFreezeDropsPendingAndDoesNotExecuteWhenEntryRemovedOrEpochMismatchedInsideLock() throws Exception {
        // Case 1: Entry removed right before locked refreeze
        ManagedStore store1 = new ManagedStore(new File(tmp.getRoot(), "managed_1.json"));
        SettingsStore settings1 = new SettingsStore(new FakeSharedPreferences());
        settings1.setAutoFreeze(true);
        settings1.setFreezeMethod(FreezeMethod.DISABLE);
        store1.commit(store1.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a")
                        .iconHidden(true)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.THAWED)
                        .thawed(true)
                        .build())
                .buildForCommit());

        PendingFreezeLedger ledger1 = new PendingFreezeLedger(store1, settings1);
        AutoFreezeScheduler scheduler1 = new AutoFreezeScheduler(store1, settings1, ledger1, () -> 5000L, null);
        scheduler1.register("com.a", "LAUNCH");

        QuarantineTracker q1 = new QuarantineTracker();
        OperationCoordinator coord1 = new OperationCoordinator(store1, q1, () -> 5000L);
        AppStateReader reader1 = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        AtomicInteger execCalls1 = new AtomicInteger(0);
        FakeExecutor exec1 = FakeExecutor.root();
        exec1.setHandler(op -> {
            execCalls1.incrementAndGet();
            return ExecResult.ok();
        });
        FreezeEngine engine1 = new FreezeEngine(coord1, reader1, q1, () -> 5000L);

        AutoFreezeScheduler.FreezePerformer performer1 = RefreezeService.createPerformer(
                coord1, settings1, engine1, reader1,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override
                    public ChannelId activeChannel() {
                        return ChannelId.ROOT;
                    }

                    @Override
                    public ActionResult runWithLease(String pkg,
                                                     FreezeMethod method,
                                                     Function<PrivilegedExecutor, ActionResult> body) {
                        try {
                            store1.commit(store1.load().toBuilder().removeEntry("com.a").buildForCommit());
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        return body.apply(exec1);
                    }
                },
                () -> ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false));

        AutoFreezeScheduler.AttemptOutcome out1 =
                scheduler1.onLeave("com.a", "LEAVE", backgroundProbe(), performer1);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.REMOVED_MISSING, out1);
        assertEquals(0, execCalls1.get());
        assertTrue(store1.load().pending.isEmpty());

        // Case 2: Epoch incremented right before locked refreeze
        ManagedStore store2 = new ManagedStore(new File(tmp.getRoot(), "managed_2.json"));
        SettingsStore settings2 = new SettingsStore(new FakeSharedPreferences());
        settings2.setAutoFreeze(true);
        settings2.setFreezeMethod(FreezeMethod.DISABLE);
        store2.commit(store2.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.b")
                        .iconHidden(true)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.THAWED)
                        .thawed(true)
                        .build())
                .buildForCommit());

        PendingFreezeLedger ledger2 = new PendingFreezeLedger(store2, settings2);
        AutoFreezeScheduler scheduler2 = new AutoFreezeScheduler(store2, settings2, ledger2, () -> 5000L, null);
        scheduler2.register("com.b", "LAUNCH");

        QuarantineTracker q2 = new QuarantineTracker();
        OperationCoordinator coord2 = new OperationCoordinator(store2, q2, () -> 5000L);
        AppStateReader reader2 = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        AtomicInteger execCalls2 = new AtomicInteger(0);
        FakeExecutor exec2 = FakeExecutor.root();
        exec2.setHandler(op -> {
            execCalls2.incrementAndGet();
            return ExecResult.ok();
        });
        FreezeEngine engine2 = new FreezeEngine(coord2, reader2, q2, () -> 5000L);

        AutoFreezeScheduler.FreezePerformer performer2 = RefreezeService.createPerformer(
                coord2, settings2, engine2, reader2,
                new RefreezeService.RefreezeExecutorProvider() {
                    @Override
                    public ChannelId activeChannel() {
                        return ChannelId.ROOT;
                    }

                    @Override
                    public ActionResult runWithLease(String pkg,
                                                     FreezeMethod method,
                                                     Function<PrivilegedExecutor, ActionResult> body) {
                        settings2.incrementAutoFreezeEpoch();
                        return body.apply(exec2);
                    }
                },
                () -> ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false));

        AutoFreezeScheduler.AttemptOutcome out2 =
                scheduler2.onLeave("com.b", "LEAVE", backgroundProbe(), performer2);
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_EPOCH_MISMATCH, out2);
        assertEquals(0, execCalls2.get());
        assertTrue(store2.load().pending.isEmpty());
    }

    @Test
    public void performerReportsProgressWhileApplyingAndOnFailure() throws Exception {
        for (boolean succeed : new boolean[] {true, false}) {
            ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "progress_" + succeed + ".json"));
            SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
            settings.setAutoFreeze(true);
            settings.setFreezeMethod(FreezeMethod.DISABLE);
            store.commit(store.load().toBuilder()
                    .putEntry(ManagedEntry.builder("com.a").frozen(true).frozenBy(FreezeMethod.DISABLE)
                            .applied(AppliedState.THAWED).thawed(true).origEnabledRaw(0).build())
                    .buildForCommit());
            PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
            AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, () -> 5000L, null);
            scheduler.register("com.a", "LAUNCH");

            QuarantineTracker quarantine = new QuarantineTracker();
            OperationCoordinator coordinator = new OperationCoordinator(store, quarantine, () -> 5000L);
            AtomicBoolean disabled = new AtomicBoolean(false);
            AppStateReader reader = new AppStateReader(pkg -> new AppStateReader.PublicQueryResult(
                    true, true, true, disabled.get() ? 3 : 0, false, false), true);
            FreezeProgressTracker tracker = new FreezeProgressTracker();
            AtomicBoolean activeDuringApply = new AtomicBoolean(false);
            AtomicReference<ActionResult> finished = new AtomicReference<>();
            tracker.observe(event -> {
                if (event.finishedPackage != null) finished.set(event.finishedResult);
            });
            FakeExecutor exec = FakeExecutor.root();
            exec.setHandler(op -> {
                if (op.kind == Operation.Kind.READ_STATE) {
                    return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                            new PackageStateData(true, true, false, disabled.get() ? 3 : 0, false, null, "PARSED"), 0);
                }
                if (op.kind == Operation.Kind.APPLY) {
                    activeDuringApply.set(tracker.activePackages().contains("com.a"));
                    if (!succeed) return ExecResult.of(ExecResult.Status.REJECTED, "no");
                    disabled.set(true);
                }
                return ExecResult.ok();
            });
            AutoFreezeScheduler.FreezePerformer performer = RefreezeService.createPerformer(
                    coordinator, settings, new FreezeEngine(coordinator, reader, quarantine, () -> 5000L), reader,
                    new RefreezeService.RefreezeExecutorProvider() {
                        @Override
                        public ChannelId activeChannel() {
                            return ChannelId.ROOT;
                        }

                        @Override
                        public ActionResult runWithLease(String pkg, FreezeMethod method,
                                                         Function<PrivilegedExecutor, ActionResult> body) {
                            return body.apply(exec);
                        }
                    },
                    () -> ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                    () -> false,
                    tracker);

            scheduler.onLeave("com.a", "LEAVE", backgroundProbe(), performer);

            assertTrue(activeDuringApply.get());
            assertTrue(tracker.activePackages().isEmpty());
            assertNotNull(finished.get());
            assertEquals(succeed, finished.get().isSuccess());
        }
    }
}
