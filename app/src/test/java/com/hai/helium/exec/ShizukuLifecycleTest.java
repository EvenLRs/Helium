package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.SettingsStore;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Queue;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import rikka.shizuku.Shizuku;

/**
 * D07 缺陷回归测试：Shizuku Binder dead/received/permission 生命周期、代次防覆盖与 UID 0/2000 切换。
 */
public class ShizukuLifecycleTest {

    private static final class FakeShizukuBridge implements ShizukuExecutor.ShizukuBridge {
        final AtomicBoolean alive = new AtomicBoolean(true);
        final AtomicInteger version = new AtomicInteger(13);
        final AtomicInteger uid = new AtomicInteger(0);
        final AtomicInteger permission = new AtomicInteger(PackageManager.PERMISSION_GRANTED);

        final List<Shizuku.OnBinderReceivedListener> receivedListeners = new CopyOnWriteArrayList<>();
        final List<Shizuku.OnBinderDeadListener> deadListeners = new CopyOnWriteArrayList<>();
        final List<Shizuku.OnRequestPermissionResultListener> permListeners = new CopyOnWriteArrayList<>();

        @Override
        public boolean isBinderAlive() {
            return alive.get();
        }

        @Override
        public int getVersion() {
            return version.get();
        }

        @Override
        public int getUid() {
            return uid.get();
        }

        @Override
        public boolean isInstalled(Context context) {
            return true;
        }

        @Override
        public int checkSelfPermission() {
            return permission.get();
        }

        @Override
        public void requestPermission(int requestCode) {
        }

        @Override
        public void bindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn) {
        }

        @Override
        public void unbindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn, boolean remove) {
        }

        @Override
        public void addBinderReceivedListenerSticky(Shizuku.OnBinderReceivedListener listener) {
            receivedListeners.add(listener);
            if (alive.get()) {
                listener.onBinderReceived();
            }
        }

        @Override
        public void removeBinderReceivedListener(Shizuku.OnBinderReceivedListener listener) {
            receivedListeners.remove(listener);
        }

        @Override
        public void addBinderDeadListener(Shizuku.OnBinderDeadListener listener) {
            deadListeners.add(listener);
        }

        @Override
        public void removeBinderDeadListener(Shizuku.OnBinderDeadListener listener) {
            deadListeners.remove(listener);
        }

        @Override
        public void addRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener) {
            permListeners.add(listener);
        }

        @Override
        public void removeRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener) {
            permListeners.remove(listener);
        }

        void fireBinderDead() {
            alive.set(false);
            for (Shizuku.OnBinderDeadListener l : deadListeners) {
                l.onBinderDead();
            }
        }

        void fireBinderReceived(int newUid) {
            uid.set(newUid);
            alive.set(true);
            for (Shizuku.OnBinderReceivedListener l : receivedListeners) {
                l.onBinderReceived();
            }
        }

        void firePermissionResult(int grantResult) {
            permission.set(grantResult);
            for (Shizuku.OnRequestPermissionResultListener l : permListeners) {
                l.onRequestPermissionResult(1001, grantResult);
            }
        }
    }

    private static RootExecutor noRootExecutor() {
        return new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(false, 1, "10312\n", "denied"),
                () -> {},
                RootExecutor.DEFAULT_TIMEOUT_MS);
    }

    @Test
    public void uid0ReadyThenBinderDeadAutomaticallyBecomesUnavailableWithoutRecheck() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(noRootExecutor(), shizuku, settings, null, null);
        List<ChannelStatus> observed = new ArrayList<>();
        cm.observe(observed::add);

        try {
            assertEquals(ChannelAvailability.READY, cm.status().availability);
            assertEquals(ChannelId.SHIZUKU_ROOT, cm.status().activeChannel);
            assertEquals(0, cm.status().shizukuUid);
            assertTrue(cm.status().capabilities.supports(FreezeMethod.HIDE));

            // 停止 Shizuku 服务触发 binder dead，不调用 recheckNow 也自动变为不可用
            bridge.fireBinderDead();

            assertFalse(cm.status().isReady());
            assertNull(cm.status().activeChannel);
            assertEquals(-1, cm.status().shizukuUid);
            assertFalse(observed.isEmpty());
            assertFalse(observed.get(observed.size() - 1).isReady());

            // 再显式重检仍不可用
            ChannelStatus rechecked = cm.recheckNow();
            assertFalse(rechecked.isReady());
            assertNull(rechecked.activeChannel);
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void deadThenBinderReceivedUid2000AutoReadyAndRecheckKeepsDisableAndSuspendOnly() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(noRootExecutor(), shizuku, settings, null, null);

        try {
            assertEquals(ChannelId.SHIZUKU_ROOT, cm.status().activeChannel);
            bridge.fireBinderDead();
            assertFalse(cm.status().isReady());

            // 重启为 ADB 模式（UID 2000）→ 自动变为 READY，能力仅有 DISABLE/SUSPEND，无 HIDE
            bridge.fireBinderReceived(2000);
            assertEquals(ChannelAvailability.READY, cm.status().availability);
            assertEquals(ChannelId.SHIZUKU_ADB, cm.status().activeChannel);
            assertEquals(2000, cm.status().shizukuUid);
            assertTrue(cm.status().capabilities.supports(FreezeMethod.DISABLE));
            assertTrue(cm.status().capabilities.supports(FreezeMethod.SUSPEND));
            assertFalse(cm.status().capabilities.supports(FreezeMethod.HIDE));

            // 显式重检也必须返回 UID 2000、SHIZUKU_ADB、无 HIDE（不残留旧 UID 0）
            ChannelStatus rechecked = cm.recheckNow();
            assertEquals(ChannelAvailability.READY, rechecked.availability);
            assertEquals(ChannelId.SHIZUKU_ADB, rechecked.activeChannel);
            assertEquals(2000, rechecked.shizukuUid);
            assertFalse(rechecked.capabilities.supports(FreezeMethod.HIDE));
            assertEquals(ChannelId.SHIZUKU_ADB, shizuku.channelId());
            assertFalse(shizuku.capabilities().supports(FreezeMethod.HIDE));
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void needsPermissionShowsNoPermissionThenGrantedAutoContinuesToReady() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.permission.set(PackageManager.PERMISSION_DENIED);
        bridge.uid.set(2000);
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(noRootExecutor(), shizuku, settings, null, null);

        try {
            assertEquals(ChannelAvailability.SHIZUKU_NO_PERMISSION, cm.status().availability);
            assertFalse(cm.status().isReady());

            bridge.firePermissionResult(PackageManager.PERMISSION_GRANTED);

            assertEquals(ChannelAvailability.READY, cm.status().availability);
            assertEquals(ChannelId.SHIZUKU_ADB, cm.status().activeChannel);
            assertEquals(2000, cm.status().shizukuUid);
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void reverseTransitionFromUid2000ToUid0RestoresHideCapability() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.uid.set(2000);
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(noRootExecutor(), shizuku, settings, null, null);

        try {
            assertEquals(ChannelId.SHIZUKU_ADB, cm.status().activeChannel);
            assertFalse(cm.status().capabilities.supports(FreezeMethod.HIDE));

            bridge.fireBinderDead();
            assertFalse(cm.status().isReady());

            bridge.fireBinderReceived(0);
            assertEquals(ChannelAvailability.READY, cm.status().availability);
            assertEquals(ChannelId.SHIZUKU_ROOT, cm.status().activeChannel);
            assertEquals(0, cm.status().shizukuUid);
            assertTrue(cm.status().capabilities.supports(FreezeMethod.HIDE));
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void staleGenerationResultArrivingLateIsDiscarded() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(noRootExecutor(), shizuku, settings, null, null);

        try {
            long staleEpoch = cm.currentEpoch();
            ChannelStatus staleUid0 = new ChannelStatus(
                    ChannelAvailability.READY,
                    Capabilities.fromUid(ChannelId.SHIZUKU_ROOT, 0),
                    ChannelId.SHIZUKU_ROOT,
                    false, false, ChannelAvailability.READY, 0);

            // 新代次：binder dead → received(2000)
            bridge.fireBinderDead();
            bridge.fireBinderReceived(2000);
            assertEquals(ChannelId.SHIZUKU_ADB, cm.status().activeChannel);

            // 旧代次结果晚到 → 必须被丢弃，不覆盖当前 UID 2000
            cm.publishIfCurrent(staleEpoch, staleUid0);
            assertEquals(ChannelId.SHIZUKU_ADB, cm.status().activeChannel);
            assertEquals(2000, cm.status().shizukuUid);
            assertFalse(cm.status().capabilities.supports(FreezeMethod.HIDE));
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void coldRootProbeSurvivesBinderArrivalWithoutPublishingNoRoot() throws Exception {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.alive.set(false);
        CountDownLatch rootStarted = new CountDownLatch(1);
        CountDownLatch finishRoot = new CountDownLatch(1);
        RootExecutor root = new RootExecutor(cmd -> {
            rootStarted.countDown();
            await(finishRoot);
            return new RootExecutor.ShellOutput(true, 0, "0\n", "");
        }, () -> {}, RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setChannelPreference(SettingsStore.ChannelPreference.ROOT);
        ChannelManager cm = new ChannelManager(
                root, new ShizukuExecutor(null, bridge), settings, null, null);
        List<ChannelStatus> observed = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();

        try (ChannelManager.Subscription sub = cm.observe(observed::add)) {
            Future<ChannelStatus> probe = caller.submit(() -> cm.probeNow());
            await(rootStarted);
            ChannelAvailability early = cm.status().availability;
            bridge.fireBinderReceived(2000);
            ChannelStatus during = cm.status();
            finishRoot.countDown();
            ChannelStatus result = probe.get(5, TimeUnit.SECONDS);

            assertEquals(ChannelAvailability.READY, result.availability);
            assertEquals(ChannelId.ROOT, result.activeChannel);
            assertEquals(2000, result.shizukuUid);
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, early);
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, during.availability);
            assertEquals(2000, during.shizukuUid);
            assertEquals(ChannelId.ROOT, cm.status().activeChannel);
            assertTrue(observed.stream().anyMatch(st -> st.availability == ChannelAvailability.UNKNOWN_PROBING));
            assertFalse(observed.stream().anyMatch(st -> st.availability == ChannelAvailability.NO_ROOT));
        } finally {
            finishRoot.countDown();
            caller.shutdownNow();
            cm.shutdown();
        }
    }

    @Test
    public void olderRootProbeCannotPublishOrSeedTheCacheAfterNewerProbeStarts() throws Exception {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.alive.set(false);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch finishFirst = new CountDownLatch(1);
        CountDownLatch secondEarlyStatus = new CountDownLatch(2);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch finishSecond = new CountDownLatch(1);
        AtomicInteger shellCalls = new AtomicInteger();
        RootExecutor root = new RootExecutor(cmd -> {
            if (shellCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                await(finishFirst);
                return new RootExecutor.ShellOutput(true, 0, "0\n", "");
            }
            secondStarted.countDown();
            await(finishSecond);
            return new RootExecutor.ShellOutput(false, 1, "", "denied");
        }, () -> {}, RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setChannelPreference(SettingsStore.ChannelPreference.ROOT);
        ChannelManager cm = new ChannelManager(
                root, new ShizukuExecutor(null, bridge), settings, null, null);
        List<ChannelStatus> observed = new CopyOnWriteArrayList<>();
        ExecutorService callers = Executors.newFixedThreadPool(2);

        try (ChannelManager.Subscription sub = cm.observe(status -> {
            observed.add(status);
            secondEarlyStatus.countDown();
        })) {
            Future<ChannelStatus> first = callers.submit(() -> cm.probeNow());
            await(firstStarted);
            Future<ChannelStatus> second = callers.submit(() -> cm.probeNow());
            await(secondEarlyStatus);
            finishFirst.countDown();
            ChannelStatus staleResult = first.get(5, TimeUnit.SECONDS);
            await(secondStarted);

            // The listener must not reuse the discarded success while the newer probe is blocked.
            bridge.fireBinderReceived(0);
            ChannelStatus during = cm.status();
            finishSecond.countDown();
            ChannelStatus latest = second.get(5, TimeUnit.SECONDS);

            assertFalse(during.rootAvailable);
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, during.availability);
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, staleResult.availability);
            assertEquals(ChannelAvailability.ROOT_DENIED, latest.availability);
            assertEquals(ChannelAvailability.ROOT_DENIED, cm.status().availability);
            assertFalse(observed.stream().anyMatch(st -> st.rootAvailable));
        } finally {
            finishFirst.countDown();
            finishSecond.countDown();
            callers.shutdownNow();
            cm.shutdown();
        }
    }

    @Test
    public void autoStickySuiStartsOneRootProbeAndDoesNotWaitBeforeMutation() {
        assertAutoInitialRootProbe(true);
    }

    @Test
    public void autoStickySuiKeepsShizukuAfterRootDenialWithoutReprobing() {
        assertAutoInitialRootProbe(false);
    }

    @Test
    public void autoUsesShizukuWhileRootIsUnprobedAndReportsProbingAfterBinderDeath() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        Queue<Runnable> worker = new ArrayDeque<>();
        ChannelManager cm = new ChannelManager(noRootExecutor(), new ShizukuExecutor(null, bridge),
                new SettingsStore(new FakeSharedPreferences()), null, null, worker::add);
        try {
            worker.remove().run();
            assertEquals(ChannelId.SHIZUKU_ROOT, cm.status().activeChannel);
            Runnable initialRoot = worker.remove();
            bridge.fireBinderDead();
            worker.remove().run();
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, cm.status().availability);
            initialRoot.run();
            assertEquals(ChannelAvailability.ROOT_DENIED, cm.status().availability);
        } finally {
            cm.shutdown();
        }
    }

    private void assertAutoInitialRootProbe(boolean rootReady) {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        Queue<Runnable> worker = new ArrayDeque<>();
        AtomicInteger probes = new AtomicInteger();
        CountDownLatch rootStarted = new CountDownLatch(1);
        CountDownLatch finishRoot = new CountDownLatch(1);
        RootExecutor root = new RootExecutor(cmd -> {
            probes.incrementAndGet();
            rootStarted.countDown();
            await(finishRoot);
            return rootReady ? new RootExecutor.ShellOutput(true, 0, "0\n", "")
                    : new RootExecutor.ShellOutput(false, 1, "", "denied");
        }, () -> {}, RootExecutor.DEFAULT_TIMEOUT_MS);
        ChannelManager cm = new ChannelManager(root, new ShizukuExecutor(null, bridge),
                new SettingsStore(new FakeSharedPreferences()), null, null, worker::add);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            worker.remove().run();
            assertEquals(ChannelId.SHIZUKU_ROOT, cm.status().activeChannel);
            Future<?> initialProbe = caller.submit(worker.remove());
            await(rootStarted);
            try (ChannelManager.Lease lease = cm.acquire(
                    Operation.apply(FreezeMethod.DISABLE, "com.a", 0), null, null)) {
                assertTrue(lease.acquired);
                assertEquals(ChannelId.SHIZUKU_ROOT, lease.channel);
            }
            finishRoot.countDown();
            initialProbe.get(5, TimeUnit.SECONDS);
            assertEquals(1, probes.get());
            assertEquals(rootReady ? ChannelId.ROOT : ChannelId.SHIZUKU_ROOT, cm.status().activeChannel);
            assertTrue(worker.isEmpty());

            bridge.fireBinderReceived(0);
            worker.remove().run();
            cm.ensureInitialAutoRootProbe();
            assertEquals(1, probes.get());
            assertTrue(worker.isEmpty());
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
                 | InterruptedException e) {
            throw new AssertionError(e);
        } finally {
            finishRoot.countDown();
            caller.shutdownNow();
            cm.shutdown();
        }
    }

    @Test
    public void autoUndoUsesReadyAppliedChannelOrReturnsTypedAlternative() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.alive.set(false);
        RootExecutor root = new RootExecutor(cmd -> new RootExecutor.ShellOutput(true, 0, "0\n", ""),
                () -> {}, RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(root, new ShizukuExecutor(null, bridge), settings, null, null);
        Operation undo = Operation.undo(FreezeMethod.DISABLE, "com.a", 0, 0);
        try {
            assertEquals(ChannelId.ROOT, cm.probeNow().activeChannel);
            bridge.fireBinderReceived(0);
            try (ChannelManager.Lease lease = cm.acquire(undo, ChannelId.SHIZUKU_ROOT, null)) {
                assertTrue(lease.acquired);
                assertEquals(ChannelId.SHIZUKU_ROOT, lease.channel);
                assertNull(lease.alternative);
            }

            settings.setChannelPreference(SettingsStore.ChannelPreference.ROOT);
            try (ChannelManager.Lease lease = cm.acquire(undo, ChannelId.SHIZUKU_ROOT, null)) {
                assertFalse(lease.acquired);
                assertEquals(ChannelId.SHIZUKU_ROOT, lease.alternative);
            }
            settings.setChannelPreference(SettingsStore.ChannelPreference.AUTO);

            bridge.fireBinderDead();
            try (ChannelManager.Lease lease = cm.acquire(undo, ChannelId.SHIZUKU_ROOT, null)) {
                assertFalse(lease.acquired);
                assertEquals(ChannelId.ROOT, lease.alternative);
            }
            try (ChannelManager.Lease lease = cm.acquire(undo, ChannelId.SHIZUKU_ROOT,
                    new ChannelManager.OneShotConsent(ChannelId.ROOT))) {
                assertTrue(lease.acquired);
                assertEquals(ChannelId.ROOT, lease.channel);
            }
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void explicitRootConflictRequiresConsentBeforeShizukuUndo() throws Exception {
        assertExplicitPreferenceConflict(SettingsStore.ChannelPreference.ROOT, ChannelId.SHIZUKU_ROOT);
    }

    @Test
    public void explicitShizukuConflictRequiresConsentBeforeRootUndo() throws Exception {
        assertExplicitPreferenceConflict(SettingsStore.ChannelPreference.SHIZUKU, ChannelId.ROOT);
    }

    private void assertExplicitPreferenceConflict(SettingsStore.ChannelPreference preference, ChannelId original)
            throws Exception {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        AtomicInteger rootUndo = new AtomicInteger();
        AtomicInteger shizukuUndo = new AtomicInteger();
        RootExecutor root = new RootExecutor(cmd -> {
            if (cmd.equals("'id' '-u'")) {
                return new RootExecutor.ShellOutput(true, 0, "0\n", "");
            }
            rootUndo.incrementAndGet();
            return new RootExecutor.ShellOutput(true, 0, "", "");
        }, () -> {}, RootExecutor.DEFAULT_TIMEOUT_MS);
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setChannelPreference(preference);
        ChannelManager cm = new ChannelManager(root, shizuku, settings, null, null);
        Operation undo = Operation.undo(FreezeMethod.DISABLE, "com.a", 0, 0);
        try {
            cm.probeNow();
            android.os.Binder aliveBinder = new android.os.Binder() {
                @Override public boolean isBinderAlive() { return true; }
            };
            shizuku.bindServiceForTest(new IPrivilegedService.Stub() {
                @Override public android.os.IBinder asBinder() { return aliveBinder; }
                @Override public int getVersion() { return PrivilegedService.SERVICE_VERSION; }
                @Override public PrivResult execute(PrivRequest request) {
                    shizukuUndo.incrementAndGet();
                    return new PrivResult(PrivResult.OUTCOME_OK, 0, "", -1, null, 0);
                }
                @Override public int queryOpStatus(PrivRequest request) { return 0; }
            }, shizuku.currentGeneration());
            try (ChannelManager.Lease lease = cm.acquire(undo, original, null)) {
                assertFalse(lease.acquired);
                assertNull(lease.executor);
                assertEquals(ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT, lease.undoRejection.reason());
                assertEquals(preference, lease.undoRejection.preference());
                assertEquals(original, lease.alternative);
            }
            assertEquals(0, rootUndo.get() + shizukuUndo.get());
            try (ChannelManager.Lease lease = cm.acquire(undo, original, new ChannelManager.OneShotConsent(original))) {
                assertTrue(lease.acquired);
                assertEquals(original, lease.executor.channelId());
                assertTrue(lease.executor.run(undo).isOk());
                if (original == ChannelId.SHIZUKU_ROOT) {
                    assertEquals(shizuku.currentGeneration(), lease.executor.currentGeneration());
                }
            }
            assertEquals(original == ChannelId.ROOT ? 1 : 0, rootUndo.get());
            assertEquals(original == ChannelId.SHIZUKU_ROOT ? 1 : 0, shizukuUndo.get());
            assertEquals(preference, settings.getChannelPreference());
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void explicitRootOffersPreferredChannelWhenOriginalIsUnavailableAndCompatible() {
        ChannelStatus root = ChannelManager.selectChannel(SettingsStore.ChannelPreference.ROOT,
                true, false, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        var rejected = ChannelManager.undoRejection(root, ChannelId.SHIZUKU_ROOT, FreezeMethod.DISABLE);
        assertEquals(ChannelManager.UndoRejectionReason.CHANNEL_UNAVAILABLE, rejected.reason());
        assertEquals(ChannelId.ROOT, rejected.alternative());
        assertNull(ChannelManager.undoRejection(root, ChannelId.SHIZUKU_ADB, FreezeMethod.SUSPEND).alternative());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue("Timed out waiting for probe", latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for probe", e);
        }
    }

    @Test
    public void shizukuUnavailableWithRootReadyAndShizukuPrefNeverUsesRootAsShizuku() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.alive.set(false);
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        RootExecutor rootReadyExec = new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(true, 0, "0\n", ""),
                () -> {},
                RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setChannelPreference(SettingsStore.ChannelPreference.SHIZUKU);
        ChannelManager cm = new ChannelManager(rootReadyExec, shizuku, settings, null, null);

        try {
            ChannelStatus st = cm.recheckNow();
            assertFalse(st.isReady());
            assertEquals(ChannelAvailability.SHIZUKU_NOT_INSTALLED, st.availability);
            assertNull(st.activeChannel);
            assertNull(st.capabilities);
            assertTrue(st.rootAvailable);
            assertEquals(ChannelAvailability.SHIZUKU_NOT_INSTALLED, st.shizukuState);
            assertEquals(-1, st.shizukuUid);
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void coldStartPublishBeforeAndAfterSubscriptionDeliversLatestStatus() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.alive.set(false);
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setChannelPreference(SettingsStore.ChannelPreference.SHIZUKU);
        ChannelManager cm = new ChannelManager(noRootExecutor(), shizuku, settings, null, null);

        try {
            // 订阅建立前：已收到初始探测/粘性状态
            ChannelStatus preSub = cm.recheckNow();
            assertFalse(preSub.isReady());
            assertEquals(ChannelAvailability.SHIZUKU_NOT_INSTALLED, preSub.availability);

            // 订阅建立后：后续 binderReceived 立即推送新状态
            List<ChannelStatus> observed = new ArrayList<>();
            ChannelManager.Subscription sub = cm.observe(observed::add);
            bridge.fireBinderReceived(2000);
            assertFalse(observed.isEmpty());
            ChannelStatus latest = observed.get(observed.size() - 1);
            assertEquals(ChannelAvailability.READY, latest.availability);
            assertEquals(ChannelId.SHIZUKU_ADB, latest.activeChannel);
            assertEquals(2000, latest.shizukuUid);
            sub.close();
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void newProcessNoSimNullBinderRootReadyShizukuPrefNeverShowsShizukuRootReady() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.alive.set(false);
        bridge.uid.set(0);
        ShizukuExecutor shizuku = new ShizukuExecutor(null, bridge);
        RootExecutor rootReadyExec = new RootExecutor(
                cmd -> new RootExecutor.ShellOutput(true, 0, "0\n", ""),
                () -> {},
                RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setChannelPreference(SettingsStore.ChannelPreference.SHIZUKU);

        ChannelManager cm = new ChannelManager(rootReadyExec, shizuku, settings, null, null);
        List<ChannelStatus> observed = new ArrayList<>();
        ChannelManager.Subscription sub = cm.observe(observed::add);

        try {
            // 初始订阅状态不得为 SHIZUKU_ROOT READY
            assertFalse(cm.status().isReady());
            assertFalse(cm.status().activeChannel == ChannelId.SHIZUKU_ROOT);

            // 首次探测 + 显式重检后，尽管直接 Root 可用，但偏好 SHIZUKU 且 binder 为 null，绝不能出现 SHIZUKU_ROOT READY
            ChannelStatus probed = cm.probeNow();
            assertFalse(probed.isReady());
            assertNull(probed.activeChannel);
            assertNull(probed.capabilities);
            assertTrue(probed.rootAvailable);

            ChannelStatus rechecked = cm.recheckNow();
            assertFalse(rechecked.isReady());
            assertNull(rechecked.activeChannel);
            assertNull(rechecked.capabilities);

            for (ChannelStatus st : observed) {
                assertFalse(st.isReady());
                assertFalse(st.activeChannel == ChannelId.SHIZUKU_ROOT);
            }
        } finally {
            sub.close();
            cm.shutdown();
        }
    }

    @Test
    public void claimingTheInitialRootProbeReturnsUnusableShizukuToProbing() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        bridge.permission.set(PackageManager.PERMISSION_DENIED);
        Queue<Runnable> worker = new ArrayDeque<>();
        ChannelManager cm = new ChannelManager(noRootExecutor(), new ShizukuExecutor(null, bridge),
                new SettingsStore(new FakeSharedPreferences()), null, null, worker::add);
        try {
            while (!worker.isEmpty()) worker.remove().run();
            assertEquals(ChannelAvailability.SHIZUKU_NO_PERMISSION, cm.status().availability);

            cm.ensureInitialAutoRootProbe();
            assertEquals(ChannelAvailability.UNKNOWN_PROBING, cm.status().availability);
            assertEquals(ChannelAvailability.SHIZUKU_NO_PERMISSION, cm.status().shizukuState);

            worker.remove().run();
            assertEquals(ChannelAvailability.ROOT_DENIED, cm.status().availability);
        } finally {
            cm.shutdown();
        }
    }
}
