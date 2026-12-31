package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.exec.Operation;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class OperationCoordinatorRecoveryTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void window1_commandIssuedBeforeReadbackRecoversFromRealState() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i1", null, null, "APPLY", "com.a", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 2000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0));

        coord.reconcileOnStartup(reader, exec);

        ManagedStore.Snapshot after = store.load();
        assertTrue(after.intents.isEmpty());
        assertEquals(AppliedState.FROZEN, after.entries.get("com.a").applied);
        assertEquals(FreezeMethod.DISABLE, after.entries.get("com.a").frozenBy);
    }

    @Test
    public void window2_afterReadbackBeforeLedgerCommitCommitsAndClearsIntent() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a")
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.FROZEN)
                        .build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i2", null, null, "UNDO", "com.a", 0, "ENABLE",
                                FreezeMethod.DISABLE, null, "FROZEN", ChannelId.ROOT, 1,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 2000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 1, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 1, false, null, "PARSED"), 0));

        coord.reconcileOnStartup(reader, exec);

        ManagedStore.Snapshot after = store.load();
        assertTrue(after.intents.isEmpty());
        assertEquals(AppliedState.THAWED, after.entries.get("com.a").applied);
        assertTrue(after.entries.get("com.a").thawed);
    }

    @Test
    public void window3_saveIntentPersistedAndClearedAtomically() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .replaceSaveIntents(Collections.singletonList(
                        new ManagedStore.SaveIntentRecord("s1", "STEP_1",
                                Collections.singletonList("com.a"), Collections.emptyList(),
                                Collections.emptyList(), "PLANNED", 1000L)))
                .buildForCommit());

        assertEquals(1, store.load().saveIntents.size());
        store.update(s -> s.toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.a"))
                .replaceSaveIntents(Collections.emptyList())
                .buildForCommit());
        assertTrue(store.load().saveIntents.isEmpty());
        assertTrue(store.load().entries.containsKey("com.a"));
    }

    @Test
    public void window4_awaitingDecisionJobDoesNotAutoResumeOnStartup() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a").frozen(true).frozenBy(FreezeMethod.DISABLE).build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i1", "j1", "it1", "UNDO", "com.a", 0, "ENABLE",
                                FreezeMethod.DISABLE, null, "FROZEN", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED)))
                .replaceSwitchJobs(Collections.singletonList(
                        new ManagedStore.SwitchJobRecord("j1", FreezeMethod.DISABLE, FreezeMethod.SUSPEND,
                                "AWAITING_DECISION", "d1", "com.a", "CHANNEL_UNAVAILABLE", false, 1000L,
                                Collections.emptyList())))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 2000L);
        AppStateReader failReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, true), true);

        coord.reconcileOnStartup(failReader, null);

        ManagedStore.Snapshot after = store.load();
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.a").applied);
        assertEquals(1, after.intents.size());
        assertEquals("AWAITING_DECISION", after.switchJobs.get(0).phase);
        assertEquals("d1", after.switchJobs.get(0).decisionId);
    }

    @Test
    public void window5_lateCommandWithinSettleWindowStaysPendingRecheckAndQuarantined() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i1", null, null, "APPLY", "com.a", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        AtomicLong clock = new AtomicLong(5000L); // inside settle window (< 11000L)
        OperationCoordinator coord = new OperationCoordinator(store, q, clock::get);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));

        coord.reconcileOnStartup(reader, exec);

        ManagedStore.Snapshot after = store.load();
        assertEquals(1, after.intents.size());
        assertEquals(ManagedStore.IntentPhase.PENDING_RECHECK, after.intents.get(0).phase);
        assertTrue(q.isQuarantined("com.a", clock.get()));
    }

    @Test
    public void window6_afterSettleWindowOrigStateDropsIntentAndReleasesQuarantine() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i1", null, null, "APPLY", "com.a", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        AtomicLong clock = new AtomicLong(20000L); // past settleUntilMs=11000L
        OperationCoordinator coord = new OperationCoordinator(store, q, clock::get);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));

        coord.reconcileOnStartup(reader, exec);

        assertTrue(store.load().intents.isEmpty());
        assertFalse(q.isQuarantined("com.a", clock.get()));
    }

    @Test
    public void missingPackageIsNotSettledAsUndoTargetReached() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.missing")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i-miss", null, null, "UNDO", "com.missing", 0, "ENABLE",
                                FreezeMethod.DISABLE, null, "FROZEN", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 20_000L);
        AppStateReader missingReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);

        coord.reconcileOnStartup(missingReader, null);

        ManagedStore.Snapshot after = store.load();
        assertEquals(1, after.intents.size());
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.missing").applied);
        assertFalse(after.entries.get("com.missing").thawed);
    }

    @Test
    public void coldStartWithoutChannelThenChannelRecoveryReconcilesReadOnly() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.hide")
                        .iconHidden(true)
                        .applied(AppliedState.UNKNOWN)
                        .build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i-hide", null, null, "APPLY", "com.hide", 0, "HIDE",
                                null, FreezeMethod.HIDE, "NORMAL", ChannelId.ROOT, null,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 5000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);

        // 冷启动无通道：HIDE 需要特权读回，不能结算，保留 intent 与 UNKNOWN
        coord.reconcileOnStartup(reader, null);
        assertEquals(1, store.load().intents.size());
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.hide").applied);

        // 通道恢复后：只读对账使用特权读回，零写命令收敛为 FROZEN
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, true, 0, false, null, "PARSED"), 0));
        coord.reconcileOnStartup(reader, exec);

        ManagedStore.Snapshot after = store.load();
        assertTrue(after.intents.isEmpty());
        assertEquals(AppliedState.FROZEN, after.entries.get("com.hide").applied);
        assertEquals(FreezeMethod.HIDE, after.entries.get("com.hide").frozenBy);
        for (com.hai.helium.exec.Operation op : exec.recorded()) {
            assertEquals(com.hai.helium.exec.Operation.Kind.READ_STATE, op.kind);
        }
    }

    @Test
    public void unstableRawValues_2to3And1to0_notTreatedAsStable() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a").applied(AppliedState.UNKNOWN).build())
                .putEntry(ManagedEntry.builder("com.b").frozen(true).frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.UNKNOWN).build())
                .replaceIntents(java.util.Arrays.asList(
                        new ManagedStore.IntentRecord(
                                "i-23", null, null, "APPLY", "com.a", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true),
                        new ManagedStore.IntentRecord(
                                "i-10", null, null, "UNDO", "com.b", 0, "ENABLE",
                                FreezeMethod.DISABLE, null, "FROZEN", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, true)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 5000L);
        java.util.concurrent.atomic.AtomicInteger readsA = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger readsB = new java.util.concurrent.atomic.AtomicInteger(0);
        AppStateReader reader = new AppStateReader(pkg -> {
            if ("com.a".equals(pkg)) {
                int raw = readsA.getAndIncrement() == 0 ? 2 : 3;
                return new AppStateReader.PublicQueryResult(true, true, true, raw, false, false);
            }
            int raw = readsB.getAndIncrement() == 0 ? 1 : 0;
            return new AppStateReader.PublicQueryResult(true, true, true, raw, false, false);
        }, true);

        coord.reconcileOnStartup(reader, null);

        ManagedStore.Snapshot after = store.load();
        assertEquals(2, after.intents.size());
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.a").applied);
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.b").applied);
    }

    @Test
    public void afterSettleWindowWithoutCommandFinishedEvidenceDoesNotSettle() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a").applied(AppliedState.UNKNOWN).build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i-unfin", null, null, "APPLY", "com.a", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, false)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 20000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root(); // 未确认命令已结束
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));

        coord.reconcileOnStartup(reader, exec);

        ManagedStore.Snapshot after = store.load();
        assertEquals(1, after.intents.size());
        assertEquals(ManagedStore.IntentPhase.PENDING_RECHECK, after.intents.get(0).phase);
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.a").applied);
    }

    @Test
    public void targetReachedWithoutCommandFinishedEvidenceDoesNotSettle() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a").applied(AppliedState.UNKNOWN).build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i-target-no-end", null, null, "APPLY", "com.a", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, false, "boot-1")))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 20000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root().setBootId("boot-1");
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0));

        // 即使两次读回都命中目标状态(3)，缺少结束证据时绝不结算
        coord.reconcileOnStartup(reader, exec);

        ManagedStore.Snapshot after = store.load();
        assertEquals(1, after.intents.size());
        assertEquals(ManagedStore.IntentPhase.PENDING_RECHECK, after.intents.get(0).phase);
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.a").applied);
    }

    @Test
    public void channelLostAfterIssueKeepsIntentAndBlocksCrossChannelRetry() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 5000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 5000L);

        FakeExecutor shizuku = FakeExecutor.shizukuAdb();
        shizuku.setHandler(op -> ExecResult.of(ExecResult.Status.CHANNEL_LOST, "Binder died"));
        ActionResult res = engine.apply(
                "com.lost", 0, FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                shizuku, null);

        assertEquals(ActionStatus.CHANNEL_LOST, res.status);
        ManagedStore.Snapshot after = store.load();
        assertEquals(1, after.intents.size());
        assertFalse(after.intents.get(0).commandFinished);
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.lost").applied);

        // 跨通道尝试在 Root 重发必须被阻止（先隔离，释放隔离后仍被未决 intent 阻止）
        FakeExecutor root = FakeExecutor.root();
        ActionResult retry = engine.apply(
                "com.lost", 0, FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                root, after.entries.get("com.lost"));
        assertEquals(ActionStatus.QUARANTINED, retry.status);
        q.release("com.lost");
        ActionResult retryAfterRelease = engine.apply(
                "com.lost", 0, FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                root, after.entries.get("com.lost"));
        assertEquals(ActionStatus.UNKNOWN, retryAfterRelease.status);
        assertTrue(root.recorded().isEmpty());
    }

    @Test
    public void timeoutInRootShizukuRootShizukuAdbBlocksCrossChannelRetry() throws IOException {
        ChannelId[] channels = {ChannelId.ROOT, ChannelId.SHIZUKU_ROOT, ChannelId.SHIZUKU_ADB};
        for (int i = 0; i < channels.length; i++) {
            ChannelId ch = channels[i];
            ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_to_" + i + ".json"));
            QuarantineTracker q = new QuarantineTracker();
            OperationCoordinator coord = new OperationCoordinator(store, q, () -> 5000L);
            AppStateReader reader = new AppStateReader(
                    pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
            FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 5000L);

            FakeExecutor exec = new FakeExecutor(ch, com.hai.helium.exec.Capabilities.fromUid(ch, ch == ChannelId.ROOT ? 0 : 2000));
            exec.setHandler(op -> ExecResult.of(ExecResult.Status.TIMEOUT, "timeout"));
            ActionResult res = engine.apply(
                    "com.to", 0, FreezeMethod.DISABLE, false, false,
                    com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                    exec, null);
            assertEquals(ActionStatus.TIMEOUT, res.status);
            assertEquals(1, store.load().intents.size());
            assertEquals(ch, store.load().intents.get(0).channel);
            assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.to").applied);
        }
    }

    @Test
    public void processRestartRecoveryViaOpIdQueryAndBootIdBoundary() throws IOException {
        // 1) Root marker 持久证明 + 错通道/错 opId 不得确认
        File markerDir = tmp.newFolder("root_markers");
        com.hai.helium.exec.RootExecutor rootExec = new com.hai.helium.exec.RootExecutor(
                cmd -> {
                    if (cmd.contains("op-root-1.done")) {
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(new File(markerDir, "op-root-1.done"))) {
                            fos.write("0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        } catch (IOException ignored) {
                        }
                    }
                    return new com.hai.helium.exec.RootExecutor.ShellOutput(true, 0, "", "");
                },
                () -> {}, 5000L, markerDir);
        rootExec.run(com.hai.helium.exec.Operation.apply(FreezeMethod.DISABLE, "com.r", 0).withOpId("op-root-1"));

        // 重建 RootExecutor 实例（模拟 App 进程重启）
        com.hai.helium.exec.RootExecutor restartedRoot = new com.hai.helium.exec.RootExecutor(
                cmd -> new com.hai.helium.exec.RootExecutor.ShellOutput(true, 0, "", ""),
                () -> {}, 5000L, markerDir);
        assertTrue(restartedRoot.isCommandConfirmedFinished("op-root-1", ChannelId.ROOT, null));
        assertFalse(restartedRoot.isCommandConfirmedFinished("op-wrong", ChannelId.ROOT, null));
        assertFalse(restartedRoot.isCommandConfirmedFinished("op-root-1", ChannelId.SHIZUKU_ADB, null));

        // 2) boot_id 变化边界完成结算
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_boot.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.boot").applied(AppliedState.UNKNOWN).build())
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "op-boot", null, null, "APPLY", "com.boot", 0, "DISABLE_USER",
                                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.SHIZUKU_ADB, 0,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, false, "boot-old")))
                .buildForCommit());
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 20000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor anyExecAfterReboot = FakeExecutor.root().setBootId("boot-new");
        anyExecAfterReboot.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0));

        coord.reconcileOnStartup(reader, anyExecAfterReboot);
        assertTrue(store.load().intents.isEmpty());
        assertEquals(AppliedState.FROZEN, store.load().entries.get("com.boot").applied);
    }

    @Test
    public void reconcileWaitsForAnInFlightApplyAndNeverWritesUnknown() throws Exception {
        InFlightApply race = new InFlightApply(ExecResult.ok());
        race.run();

        assertEquals(ActionStatus.OK, race.result.get().status);
        ManagedStore.Snapshot after = race.store.load();
        assertTrue(after.intents.isEmpty());
        assertEquals(AppliedState.FROZEN, after.entries.get("com.a").applied);
        for (String written : race.writes) {
            assertFalse(written, written.contains("UNKNOWN"));
            assertFalse(written, written.contains("PENDING_RECHECK"));
        }
        assertFalse(race.writes.isEmpty());
    }

    @Test
    public void reconcileAfterATimedOutApplyKeepsUnknownPendingRecheck() throws Exception {
        InFlightApply race = new InFlightApply(ExecResult.of(ExecResult.Status.TIMEOUT, "timeout"));
        race.run();

        assertEquals(ActionStatus.TIMEOUT, race.result.get().status);
        ManagedStore.Snapshot after = race.store.load();
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.a").applied);
        assertEquals(1, after.intents.size());
        assertEquals(ManagedStore.IntentPhase.PENDING_RECHECK, after.intents.get(0).phase);
    }

    /** 冻结命令执行到一半时，另一线程发起启动对账。 */
    private final class InFlightApply {
        final ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "race.json"));
        final List<String> writes = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<ActionResult> result = new AtomicReference<>();
        private final ExecResult applyResult;

        InFlightApply(ExecResult applyResult) {
            this.applyResult = applyResult;
        }

        void run() throws Exception {
            store.update(s -> s.toBuilder().putEntry(ManagedEntry.builder("com.a")
                    .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.THAWED).thawed(true)
                    .build()).buildForCommit());
            store.setCrashHook((temp, target) ->
                    writes.add(new String(Files.readAllBytes(temp.toPath()), StandardCharsets.UTF_8)));

            QuarantineTracker quarantine = new QuarantineTracker();
            OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 1000L);
            AtomicBoolean disabled = new AtomicBoolean();
            AppStateReader reader = new AppStateReader(pkg -> new AppStateReader.PublicQueryResult(
                    true, true, true, disabled.get() ? 3 : 0, false, false), true);
            CountDownLatch dispatched = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FakeExecutor exec = FakeExecutor.root();
            exec.setHandler(op -> {
                if (op.kind == Operation.Kind.APPLY) {
                    dispatched.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    if (applyResult.isOk()) disabled.set(true);
                    return applyResult;
                }
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, disabled.get() ? 3 : 0, false, null, "PARSED"), 0);
            });
            FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, () -> 1000L);

            Thread apply = new Thread(() -> result.set(engine.apply("com.a", 0, FreezeMethod.DISABLE, false, false,
                    ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null)));
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread reconcile = new Thread(() -> {
                try {
                    coord.reconcileOnStartup(reader, exec);
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            apply.start();
            assertTrue(dispatched.await(10, TimeUnit.SECONDS));
            assertEquals(ManagedStore.IntentPhase.ISSUED, store.load().intents.get(0).phase);
            reconcile.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (reconcile.getState() != Thread.State.BLOCKED && reconcile.isAlive()
                    && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            Thread.State stateWhileApplying = reconcile.getState();
            release.countDown();
            apply.join(10_000);
            reconcile.join(10_000);

            assertEquals(Thread.State.BLOCKED, stateWhileApplying);
            assertFalse(apply.isAlive());
            assertFalse(reconcile.isAlive());
            assertNull(failure.get());
        }
    }
}
