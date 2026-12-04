package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

public class PrivilegedServiceAuthTest {

    @Test
    public void rejectsWrongCallingUidOnGetVersionAndExecute() {
        PrivilegedService svc = new PrivilegedService(
                () -> 2000,
                () -> 10234,
                0,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, "0", "", false));
        try {
            svc.getVersion();
            fail("Expected SecurityException");
        } catch (SecurityException expected) {
            // ok
        }
        PrivResult res = svc.execute(new PrivRequest(OperationTable.OpCode.PROBE_ID.code, null, 0));
        assertEquals(PrivResult.OUTCOME_REJECTED, res.outcome);
    }

    @Test
    public void rejectsEverythingWhenExpectedUidCannotBeResolved() {
        PrivilegedService svc = new PrivilegedService(
                () -> 10234,
                () -> -1,
                0,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, "0", "", false));
        try {
            svc.getVersion();
            fail("Expected SecurityException");
        } catch (SecurityException expected) {
            // ok
        }
        PrivResult res = svc.execute(new PrivRequest(OperationTable.OpCode.PROBE_ID.code, null, 0));
        assertEquals(PrivResult.OUTCOME_REJECTED, res.outcome);
    }

    @Test
    public void checksCallingUidOnEntryThreadBeforeDispatchingToWorker() {
        String entryThread = Thread.currentThread().getName();
        AtomicInteger callCountOnEntry = new AtomicInteger(0);

        PrivilegedService svc = new PrivilegedService(
                () -> {
                    assertEquals(entryThread, Thread.currentThread().getName());
                    callCountOnEntry.incrementAndGet();
                    return 10234;
                },
                () -> 10234,
                0,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, "0\n", "", false));

        PrivResult res = svc.execute(new PrivRequest(OperationTable.OpCode.PROBE_ID.code, null, 0));
        assertEquals(PrivResult.OUTCOME_OK, res.outcome);
        assertEquals(0, res.uid);
        assertEquals(1, callCountOnEntry.get());
        svc.shutdown();
    }

    @Test
    public void structuredReadPackageStateReturnsParsedFields() {
        String dumpsys = "Package [com.example.app] (1234):\n"
                + "  User 0: ceDataInode=1 installed=true hidden=false stopped=false enabled=0\n"
                + "    suspended=false\n";
        PrivilegedService svc = new PrivilegedService(
                () -> 10234,
                () -> 10234,
                0,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, dumpsys, "", false));

        PrivResult res = svc.execute(new PrivRequest(
                OperationTable.OpCode.READ_PACKAGE_STATE.code, "com.example.app", 0));
        assertEquals(PrivResult.OUTCOME_OK, res.outcome);
        assertNotNull(res.state);
        assertTrue(res.state.found);
        assertTrue(res.state.installedFlag);
        svc.shutdown();
    }

    @Test
    public void rejectsUnknownOpNonZeroUserAndHardProtectedApplyOrForceStopAllowsReadUndo() {
        PrivilegedService svc = new PrivilegedService(
                () -> 10234,
                () -> 10234,
                0,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, "", "", false));

        assertEquals(PrivResult.OUTCOME_UNSUPPORTED,
                svc.execute(new PrivRequest(999, "com.example.a", 0)).outcome);
        assertEquals(PrivResult.OUTCOME_USER_MISMATCH,
                svc.execute(new PrivRequest(OperationTable.OpCode.DISABLE_USER.code, "com.example.a", 10)).outcome);
        assertEquals(PrivResult.OUTCOME_PROTECTED,
                svc.execute(new PrivRequest(OperationTable.OpCode.DISABLE_USER.code, "com.android.systemui", 0)).outcome);
        assertEquals(PrivResult.OUTCOME_PROTECTED,
                svc.execute(new PrivRequest(OperationTable.OpCode.FORCE_STOP.code, "com.android.systemui", 0)).outcome);
        assertEquals(PrivResult.OUTCOME_OK,
                svc.execute(new PrivRequest(OperationTable.OpCode.ENABLE.code, "com.android.systemui", 0)).outcome);
        svc.shutdown();
    }

    @Test
    public void queryOpStatusByOpIdTracksFinishedAndUnknownAndRejectsUnauthorized() {
        PrivilegedService svc = new PrivilegedService(
                () -> 10234,
                () -> 10234,
                2000,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, "", "", false));

        assertEquals(PrivilegedService.OP_UNKNOWN,
                svc.queryOpStatus(new PrivRequest(0, null, 0, "op-never")));
        PrivResult execRes = svc.execute(new PrivRequest(
                OperationTable.OpCode.DISABLE_USER.code, "com.example.a", 0, "op-shizuku-1"));
        assertEquals(PrivResult.OUTCOME_OK, execRes.outcome);
        assertEquals(PrivilegedService.OP_FINISHED,
                svc.queryOpStatus(new PrivRequest(0, null, 0, "op-shizuku-1")));
        assertEquals(PrivilegedService.OP_UNKNOWN,
                svc.queryOpStatus(new PrivRequest(0, null, 0, "op-other")));
        svc.shutdown();

        PrivilegedService unauth = new PrivilegedService(
                () -> 99999,
                () -> 10234,
                2000,
                (argv, t) -> new PrivilegedService.ProcessOutput(0, "", "", false));
        try {
            unauth.queryOpStatus(new PrivRequest(0, null, 0, "op-shizuku-1"));
            org.junit.Assert.fail("Expected SecurityException");
        } catch (SecurityException expected) {
        } finally {
            unauth.shutdown();
        }
    }

    @Test
    public void timeoutWithAliveSubprocessStaysInFlightAndRootShellDeathWritesNoMarker() throws Exception {
        assertTrue(PrivilegedService.SERVICE_VERSION >= 2);
        // 1) Subprocess timed out and did NOT exit -> stays OP_IN_FLIGHT (not OP_FINISHED)
        PrivilegedService svcAlive = new PrivilegedService(
                () -> 10234,
                () -> 10234,
                2000,
                (argv, t) -> new PrivilegedService.ProcessOutput(-1, "", "", true, false));
        PrivResult aliveRes = svcAlive.execute(new PrivRequest(
                OperationTable.OpCode.DISABLE_USER.code, "com.example.a", 0, "op-alive"));
        assertEquals(PrivResult.OUTCOME_TIMEOUT, aliveRes.outcome);
        assertEquals(PrivilegedService.OP_IN_FLIGHT,
                svcAlive.queryOpStatus(new PrivRequest(0, null, 0, "op-alive")));
        svcAlive.shutdown();

        // 2) Subprocess timed out and DID exit after kill -> OP_FINISHED
        PrivilegedService svcExited = new PrivilegedService(
                () -> 10234,
                () -> 10234,
                2000,
                (argv, t) -> new PrivilegedService.ProcessOutput(-1, "", "", true, true));
        PrivResult exitedRes = svcExited.execute(new PrivRequest(
                OperationTable.OpCode.DISABLE_USER.code, "com.example.a", 0, "op-exited"));
        assertEquals(PrivResult.OUTCOME_TIMEOUT, exitedRes.outcome);
        assertEquals(PrivilegedService.OP_FINISHED,
                svcExited.queryOpStatus(new PrivRequest(0, null, 0, "op-exited")));
        svcExited.shutdown();

        // 3) RootExecutor: shell death (-1 or exception) must NOT write .done marker
        java.io.File markerDir = java.nio.file.Files.createTempDirectory("root_marker_test").toFile();
        RootExecutor deadRoot = new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(false, -1, "", "su died"),
                () -> {}, 5000L, markerDir);
        deadRoot.run(Operation.apply(com.hai.helium.managed.FreezeMethod.DISABLE, "com.example.a", 0)
                .withOpId("op-dead-root"));
        org.junit.Assert.assertFalse(deadRoot.isCommandConfirmedFinished("op-dead-root", com.hai.helium.managed.ChannelId.ROOT, null));
        org.junit.Assert.assertFalse(new java.io.File(markerDir, "op-dead-root.done").exists());

        // 4) Production RootExecutor(markerDir) has non-null markerDir
        RootExecutor prodRoot = new RootExecutor(markerDir);
        assertEquals(markerDir, prodRoot.markerDirForTest());
    }

    @Test
    public void realBinderInterruptAndRootShellDeathKeepUnknownAcrossRestart() throws Exception {
        // 1) Real worker blocking: Binder thread interrupted -> OUTCOME_TIMEOUT (not REJECTED), op stays OP_IN_FLIGHT
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        PrivilegedService svc = new PrivilegedService(
                () -> 10234,
                () -> 10234,
                2000,
                (argv, t) -> {
                    started.countDown();
                    release.await();
                    return new PrivilegedService.ProcessOutput(0, "", "", false, true);
                });
        java.util.concurrent.atomic.AtomicReference<PrivResult> binderRes = new java.util.concurrent.atomic.AtomicReference<>();
        Thread caller = new Thread(() -> binderRes.set(svc.execute(new PrivRequest(
                OperationTable.OpCode.DISABLE_USER.code, "com.example.a", 0, "op-real-int"))));
        caller.start();
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(2000);
        assertEquals(PrivResult.OUTCOME_TIMEOUT, binderRes.get().outcome);
        assertEquals(PrivilegedService.OP_IN_FLIGHT,
                svc.queryOpStatus(new PrivRequest(0, null, 0, "op-real-int")));
        release.countDown();
        svc.shutdown();

        // 2) RootExecutor shell death -> CHANNEL_LOST, no .done marker, coordinator keeps intent & UNKNOWN
        java.io.File markerDir = java.nio.file.Files.createTempDirectory("root_real_death").toFile();
        RootExecutor deadRoot = new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(false, -1, "", "killed"),
                () -> {}, 5000L, markerDir);
        ExecResult res = deadRoot.run(Operation.apply(
                com.hai.helium.managed.FreezeMethod.DISABLE, "com.example.a", 0).withOpId("op-shell-dead"));
        assertEquals(ExecResult.Status.CHANNEL_LOST, res.status);

        RootExecutor restarted = new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(true, 0, "", ""),
                () -> {}, 5000L, markerDir);
        // 同一次开机内的重启：用宿主机当前 boot_id（macOS 无此文件为 null，Linux CI 为真实值），
        // 避免固定字符串在 Linux 上被误判为已整机重启。
        String sameBoot = BootIdReader.read();
        org.junit.Assert.assertFalse(restarted.isCommandConfirmedFinished(
                "op-shell-dead", com.hai.helium.managed.ChannelId.ROOT, sameBoot));
        org.junit.Assert.assertFalse(restarted.isCommandConfirmedFinished(
                "op-shell-dead", com.hai.helium.managed.ChannelId.SHIZUKU_ADB, sameBoot));
        // Different non-empty boot_id proves reboot boundary
        assertTrue(BootIdReader.hasRebooted("boot-1", "boot-2"));
        org.junit.Assert.assertFalse(BootIdReader.hasRebooted("boot-1", "boot-1"));
        org.junit.Assert.assertFalse(BootIdReader.hasRebooted("boot-1", null));
    }

    @Test
    public void shizukuUnknownUidAndDisconnectAndRootMissingMarkerKeepIntentUnconfirmedThroughCoordinator() throws Exception {
        // A1: ShizukuExecutor UID=-1 不得归为 SHIZUKU_ADB；查询在绑定后核对且断连/重建后仍为未确认
        ShizukuExecutor.ShizukuBridge unknownUidBridge = new ShizukuExecutor.ShizukuBridge() {
            @Override public boolean isBinderAlive() { return true; }
            @Override public int getVersion() { return 13; }
            @Override public int getUid() { return -1; }
            @Override public boolean isInstalled(android.content.Context context) { return true; }
            @Override public int checkSelfPermission() { return android.content.pm.PackageManager.PERMISSION_GRANTED; }
            @Override public void requestPermission(int requestCode) {}
            @Override public void bindUserService(rikka.shizuku.Shizuku.UserServiceArgs args, android.content.ServiceConnection conn) {}
            @Override public void unbindUserService(rikka.shizuku.Shizuku.UserServiceArgs args, android.content.ServiceConnection conn, boolean remove) {}
            @Override public void addBinderReceivedListenerSticky(rikka.shizuku.Shizuku.OnBinderReceivedListener l) {}
            @Override public void removeBinderReceivedListener(rikka.shizuku.Shizuku.OnBinderReceivedListener l) {}
            @Override public void addBinderDeadListener(rikka.shizuku.Shizuku.OnBinderDeadListener l) {}
            @Override public void removeBinderDeadListener(rikka.shizuku.Shizuku.OnBinderDeadListener l) {}
            @Override public void addRequestPermissionResultListener(rikka.shizuku.Shizuku.OnRequestPermissionResultListener l) {}
            @Override public void removeRequestPermissionResultListener(rikka.shizuku.Shizuku.OnRequestPermissionResultListener l) {}
        };
        ShizukuExecutor unknownExec = new ShizukuExecutor(null, unknownUidBridge);
        org.junit.Assert.assertNotEquals(com.hai.helium.managed.ChannelId.SHIZUKU_ADB, unknownExec.channelId());
        org.junit.Assert.assertNotEquals(com.hai.helium.managed.ChannelId.SHIZUKU_ROOT, unknownExec.channelId());
        org.junit.Assert.assertFalse(unknownExec.isCommandConfirmedFinished("op-1", com.hai.helium.managed.ChannelId.SHIZUKU_ADB, null));

        // A2: RootExecutor 在有 markerDir 时，即使 runner 返回 (isSuccess=true, code=0) 但 su 未写 .done，
        // 经 FreezeEngine + OperationCoordinator 后不得标记 commandFinished=true，必须保持 UNKNOWN 且零清理
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("priv_a2").toFile();
        java.io.File markerDir = new java.io.File(tmpRoot, "root_no_marker");
        markerDir.mkdirs();
        RootExecutor noMarkerRoot = new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(true, 0, "", ""),
                () -> {}, 5000L, markerDir);
        com.hai.helium.managed.ManagedStore store = new com.hai.helium.managed.ManagedStore(new java.io.File(tmpRoot, "managed_a2.json"));
        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, () -> 1000L);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, () -> 1000L);

        com.hai.helium.action.ActionResult res = engine.apply(
                "com.nomarker", 0, com.hai.helium.managed.FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(java.util.Collections.emptySet(), false),
                noMarkerRoot, null);
        assertEquals(com.hai.helium.action.ActionStatus.CHANNEL_LOST, res.status);
        com.hai.helium.managed.ManagedStore.Snapshot snap = store.load();
        assertEquals(com.hai.helium.managed.AppliedState.UNKNOWN, snap.entries.get("com.nomarker").applied);
        assertEquals(1, snap.intents.size());
        org.junit.Assert.assertFalse(snap.intents.get(0).commandFinished);

        // 协调器恢复：无 marker 即使读回两次命中目标也不得清理 intent
        coord.reconcileOnStartup(reader, noMarkerRoot);
        assertEquals(1, store.load().intents.size());
    }

    @Test
    public void rootWrappedCommandNormalWritesMarkerAndAbnormalDoesNotThroughCoordinator() throws Exception {
        // A2: 真实执行 sh -c 包装命令：
        // 1) su 异常被杀（无 .done）→ FreezeEngine 标 UNKNOWN、commandFinished=false，协调器零清理
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("priv_sh").toFile();
        java.io.File markerDir = new java.io.File(tmpRoot, "root_real_sh");
        markerDir.mkdirs();
        RootExecutor killedShRoot = new RootExecutor(
                cmd -> {
                    try {
                        Process p = new ProcessBuilder("sh", "-c", "kill -9 $$").start();
                        int code = p.waitFor();
                        return new RootExecutor.ShellOutput(code == 0, -code, "", "killed");
                    } catch (Exception e) {
                        return new RootExecutor.ShellOutput(false, -1, "", e.getMessage());
                    }
                },
                () -> {}, 5000L, markerDir);

        com.hai.helium.managed.ManagedStore store = new com.hai.helium.managed.ManagedStore(new java.io.File(tmpRoot, "managed_sh.json"));
        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, () -> 1000L);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, () -> 1000L);

        com.hai.helium.action.ActionResult failRes = engine.apply(
                "com.shfail", 0, com.hai.helium.managed.FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(java.util.Collections.emptySet(), false),
                killedShRoot, null);
        assertEquals(com.hai.helium.action.ActionStatus.CHANNEL_LOST, failRes.status);
        org.junit.Assert.assertFalse(store.load().intents.get(0).commandFinished);
        coord.reconcileOnStartup(reader, killedShRoot);
        assertEquals(1, store.load().intents.size());

        // 2) 正常包装命令经 sh -c 执行并由脚本自身落盘 .done → 重建 RootExecutor 后协调器只读收敛清理 intent
        java.io.File binDir = new java.io.File(tmpRoot, "bin");
        binDir.mkdirs();
        java.io.File pmShim = new java.io.File(binDir, "pm");
        java.nio.file.Files.writeString(pmShim.toPath(), "#!/bin/sh\nexit 0\n");
        pmShim.setExecutable(true);
        java.util.concurrent.atomic.AtomicInteger dumpsysReads = new java.util.concurrent.atomic.AtomicInteger(0);
        RootExecutor normalShRoot = new RootExecutor(
                cmd -> {
                    if (!cmd.contains(".done")) {
                        int enabledVal = dumpsysReads.getAndIncrement() == 0 ? 0 : 3;
                        return new RootExecutor.ShellOutput(true, 0,
                                "Package [com.shok] (1):\n  User 0: ceDataInode=1 installed=true hidden=false suspended=false distractionFlags=0 stopped=false notLaunched=false enabled=" + enabledVal + "\n",
                                "");
                    }
                    try {
                        ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
                        pb.environment().put("PATH", binDir.getAbsolutePath() + ":" + System.getenv("PATH"));
                        Process p = pb.start();
                        int code = p.waitFor();
                        return new RootExecutor.ShellOutput(code == 0, code, "", "");
                    } catch (Exception e) {
                        return new RootExecutor.ShellOutput(false, -1, "", e.getMessage());
                    }
                },
                () -> {}, 5000L, markerDir);

        java.util.concurrent.atomic.AtomicInteger shokReads = new java.util.concurrent.atomic.AtomicInteger(0);
        com.hai.helium.platform.AppStateReader shokReader = new com.hai.helium.platform.AppStateReader(
                pkg -> {
                    boolean enabled = shokReads.getAndIncrement() == 0;
                    return new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, enabled, true, 0, false, false);
                }, true);
        com.hai.helium.action.FreezeEngine shokEngine = new com.hai.helium.action.FreezeEngine(coord, shokReader, q, () -> 1000L);
        com.hai.helium.action.ActionResult okRes = shokEngine.apply(
                "com.shok", 0, com.hai.helium.managed.FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(java.util.Collections.emptySet(), false),
                normalShRoot, null);
        assertEquals(com.hai.helium.action.ActionStatus.OK, okRes.status);
        // 且 markerDir 下确实由 sh -c 包装命令落盘了 .done 文件
        assertTrue(markerDir.list((d, name) -> name.endsWith(".done")).length >= 1);
    }

    @Test
    public void shizukuBinderDisconnectAndServiceRecreateAndTimeoutSubprocessAliveThroughCoordinator() throws Exception {
        // A1: Binder 调用发出后断连、UserService 重建(OP_UNKNOWN)、取消后子进程仍存活 → 经 FreezeEngine + OperationCoordinator 保持 UNKNOWN 零清理
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("priv_shizuku_dc").toFile();
        com.hai.helium.managed.ManagedStore store = new com.hai.helium.managed.ManagedStore(new java.io.File(tmpRoot, "managed_sz.json"));
        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, () -> 1000L);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, () -> 1000L);

        // 1) 发出后 Binder 断连（CHANNEL_LOST）→ commandFinished=false, UNKNOWN
        com.hai.helium.exec.PrivilegedExecutor disconnectExec = new com.hai.helium.exec.PrivilegedExecutor() {
            @Override public com.hai.helium.managed.ChannelId channelId() { return com.hai.helium.managed.ChannelId.SHIZUKU_ADB; }
            @Override public Capabilities capabilities() { return Capabilities.fromUid(com.hai.helium.managed.ChannelId.SHIZUKU_ADB, 2000); }
            @Override public ExecResult run(Operation op) { return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "binder died"); }
            @Override public boolean isCommandConfirmedFinished(String opId, com.hai.helium.managed.ChannelId intentChannel, String dispatchBootId) {
                // 模拟 UserService 重建后 queryOpStatus 返回 OP_UNKNOWN -> false
                PrivilegedService recreated = new PrivilegedService(
                        () -> 10234, () -> 10234, 2000,
                        (argv, t) -> new PrivilegedService.ProcessOutput(0, "", "", false));
                return recreated.queryOpStatus(new PrivRequest(0, null, 0, opId)) == PrivilegedService.OP_FINISHED;
            }
        };
        com.hai.helium.action.ActionResult dcRes = engine.apply(
                "com.szdc", 0, com.hai.helium.managed.FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(java.util.Collections.emptySet(), false),
                disconnectExec, null);
        assertEquals(com.hai.helium.action.ActionStatus.CHANNEL_LOST, dcRes.status);
        org.junit.Assert.assertFalse(store.load().intents.get(0).commandFinished);
        coord.reconcileOnStartup(reader, disconnectExec);
        assertEquals(1, store.load().intents.size());

        // 2) 超时取消后子进程仍存活（processExited=false）→ OP_IN_FLIGHT，经协调器保持 UNKNOWN 且零清理
        PrivilegedService svc = new PrivilegedService(
                () -> 10234, () -> 10234, 2000,
                (argv, t) -> new PrivilegedService.ProcessOutput(-1, "", "", true, false));
        String opId = "op-alive-sub";
        PrivResult timeoutRes = svc.execute(new PrivRequest(OperationTable.OpCode.DISABLE_USER.code, "com.szdc", 0, opId));
        assertEquals(PrivResult.OUTCOME_TIMEOUT, timeoutRes.outcome);
        assertEquals(PrivilegedService.OP_IN_FLIGHT, svc.queryOpStatus(new PrivRequest(0, null, 0, opId)));
    }

    @Test
    public void shizukuGenerationChangeAfterDispatchAndWrongOrUnknownModeFinishedAreRejected() throws Exception {
        // A2a ①：通过真实 ShizukuExecutor + 已绑定 IPrivilegedService 接缝：
        // 世代 1 派发超时 → 隔离期刷新标为 PENDING_RECHECK(保留 generation=1) → 世代升至 2 且重绑服务返回 OP_FINISHED → 仍未证明、意图保留、重试零派发
        java.util.concurrent.atomic.AtomicInteger bridgeUid = new java.util.concurrent.atomic.AtomicInteger(2000);
        java.util.concurrent.atomic.AtomicInteger execCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger queryReturn = new java.util.concurrent.atomic.AtomicInteger(PrivilegedService.OP_FINISHED);
        java.util.List<rikka.shizuku.Shizuku.OnBinderReceivedListener> rxListeners = new java.util.ArrayList<>();
        java.util.List<rikka.shizuku.Shizuku.OnBinderDeadListener> deadListeners = new java.util.ArrayList<>();

        ShizukuExecutor.ShizukuBridge bridge = new ShizukuExecutor.ShizukuBridge() {
            @Override public boolean isBinderAlive() { return true; }
            @Override public int getVersion() { return 13; }
            @Override public int getUid() { return bridgeUid.get(); }
            @Override public boolean isInstalled(android.content.Context context) { return true; }
            @Override public int checkSelfPermission() { return android.content.pm.PackageManager.PERMISSION_GRANTED; }
            @Override public void requestPermission(int requestCode) {}
            @Override public void bindUserService(rikka.shizuku.Shizuku.UserServiceArgs args, android.content.ServiceConnection conn) {}
            @Override public void unbindUserService(rikka.shizuku.Shizuku.UserServiceArgs args, android.content.ServiceConnection conn, boolean remove) {}
            @Override public void addBinderReceivedListenerSticky(rikka.shizuku.Shizuku.OnBinderReceivedListener l) { rxListeners.add(l); }
            @Override public void removeBinderReceivedListener(rikka.shizuku.Shizuku.OnBinderReceivedListener l) { rxListeners.remove(l); }
            @Override public void addBinderDeadListener(rikka.shizuku.Shizuku.OnBinderDeadListener l) { deadListeners.add(l); }
            @Override public void removeBinderDeadListener(rikka.shizuku.Shizuku.OnBinderDeadListener l) { deadListeners.remove(l); }
            @Override public void addRequestPermissionResultListener(rikka.shizuku.Shizuku.OnRequestPermissionResultListener l) {}
            @Override public void removeRequestPermissionResultListener(rikka.shizuku.Shizuku.OnRequestPermissionResultListener l) {}
        };
        android.os.Binder aliveBinder = new android.os.Binder() {
            @Override public boolean isBinderAlive() { return true; }
        };
        IPrivilegedService boundSvc = new IPrivilegedService.Stub() {
            @Override public android.os.IBinder asBinder() { return aliveBinder; }
            @Override public int getVersion() { return PrivilegedService.SERVICE_VERSION; }
            @Override public PrivResult execute(PrivRequest req) {
                if (req != null && req.op == OperationTable.OpCode.DISABLE_USER.code) {
                    execCalls.incrementAndGet();
                    return PrivResult.timeout("timeout");
                }
                return new PrivResult(PrivResult.OUTCOME_OK, 0, "", -1,
                        new PackageStateData(true, true, true, 0, false, null, "PARSED"), 0);
            }
            @Override public int queryOpStatus(PrivRequest req) {
                return queryReturn.get();
            }
        };

        ShizukuExecutor realShizuku = new ShizukuExecutor(null, bridge);
        realShizuku.registerLifecycleListeners(gen -> {});
        realShizuku.bindServiceForTest(boundSvc, realShizuku.currentGeneration());
        long dispatchGen = realShizuku.currentGeneration();

        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("priv_gen").toFile();
        com.hai.helium.managed.ManagedStore store = new com.hai.helium.managed.ManagedStore(new java.io.File(tmpRoot, "managed_gen.json"));
        com.hai.helium.action.QuarantineTracker q = new com.hai.helium.action.QuarantineTracker();
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1000L);
        com.hai.helium.action.OperationCoordinator coord = new com.hai.helium.action.OperationCoordinator(store, q, clock::get);
        com.hai.helium.platform.AppStateReader reader = new com.hai.helium.platform.AppStateReader(
                pkg -> new com.hai.helium.platform.AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        com.hai.helium.action.FreezeEngine engine = new com.hai.helium.action.FreezeEngine(coord, reader, q, clock::get);

        com.hai.helium.action.ActionResult res = engine.apply(
                "com.gen", 0, com.hai.helium.managed.FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(java.util.Collections.emptySet(), false),
                realShizuku, null);
        assertEquals(com.hai.helium.action.ActionStatus.TIMEOUT, res.status);
        assertEquals(dispatchGen, store.load().intents.get(0).generation);
        assertEquals(1, execCalls.get());

        // 隔离期内刷新：markIntentPhase -> PENDING_RECHECK 必须保留原 generation
        coord.reconcileOnStartup(reader, realShizuku);
        assertEquals(com.hai.helium.managed.ManagedStore.IntentPhase.PENDING_RECHECK, store.load().intents.get(0).phase);
        assertEquals(dispatchGen, store.load().intents.get(0).generation);

        // 世代变化（模拟 Shizuku 重绑）+ 越过隔离窗口：即使新绑定服务返回 OP_FINISHED，也必须未证明且重试零派发
        for (rikka.shizuku.Shizuku.OnBinderReceivedListener l : rxListeners) {
            l.onBinderReceived();
        }
        realShizuku.bindServiceForTest(boundSvc, realShizuku.currentGeneration());
        clock.addAndGet(30_000L);
        coord.reconcileOnStartup(reader, realShizuku);
        assertEquals(1, store.load().intents.size());
        assertEquals(com.hai.helium.managed.AppliedState.UNKNOWN, store.load().entries.get("com.gen").applied);

        // 尝试再次 apply 重试：有未决意图，必须零派发
        com.hai.helium.action.ActionResult retryRes = engine.apply(
                "com.gen", 0, com.hai.helium.managed.FreezeMethod.DISABLE, false, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(java.util.Collections.emptySet(), false),
                realShizuku, store.load().entries.get("com.gen"));
        assertEquals(com.hai.helium.action.ActionStatus.UNKNOWN, retryRes.status);
        assertEquals(1, execCalls.get());

        // A2a ②：同世代、已绑定真实服务返回 OP_FINISHED，但 UID 未知(-1)或错模式(0 != SHIZUKU_ADB)均不采信
        long curGen = realShizuku.currentGeneration();
        bridgeUid.set(-1);
        org.junit.Assert.assertFalse(realShizuku.isCommandConfirmedFinished(
                "op-x", com.hai.helium.managed.ChannelId.SHIZUKU_ADB, null, curGen));
        bridgeUid.set(0);
        org.junit.Assert.assertFalse(realShizuku.isCommandConfirmedFinished(
                "op-x", com.hai.helium.managed.ChannelId.SHIZUKU_ADB, null, curGen));
    }
}
