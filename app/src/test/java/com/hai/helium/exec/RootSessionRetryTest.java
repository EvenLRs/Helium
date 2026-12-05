package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ServiceConnection;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.SettingsStore;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import rikka.shizuku.Shizuku;

/**
 * D06 缺陷回归测试：
 * 同一进程中授权前探测非 root 主 Shell → 授权后主动重试/重新检测关闭旧非 root 会话并重建 → 判为 READY (uid=0)；
 * 已是 root 的会话在重试与后台探测中均不被关闭；后台轮询 probeNow() 不重建非 root 会话。
 */
public class RootSessionRetryTest {

    private static ShizukuExecutor unavailableShizuku() {
        return new ShizukuExecutor(null, new ShizukuExecutor.ShizukuBridge() {
            @Override
            public boolean isBinderAlive() {
                return false;
            }

            @Override
            public int getVersion() {
                return -1;
            }

            @Override
            public int getUid() {
                return -1;
            }

            @Override
            public boolean isInstalled(Context context) {
                return false;
            }

            @Override
            public int checkSelfPermission() {
                return -1;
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
            }

            @Override
            public void removeBinderReceivedListener(Shizuku.OnBinderReceivedListener listener) {
            }

            @Override
            public void addBinderDeadListener(Shizuku.OnBinderDeadListener listener) {
            }

            @Override
            public void removeBinderDeadListener(Shizuku.OnBinderDeadListener listener) {
            }

            @Override
            public void addRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener) {
            }

            @Override
            public void removeRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener) {
            }
        });
    }

    @Test
    public void sameProcessPreGrantNonRootCachedShellClosedOnRetryBecomesReadyUidZero() {
        AtomicBoolean kernelSuGranted = new AtomicBoolean(false);
        AtomicBoolean cachedSessionExists = new AtomicBoolean(false);
        AtomicBoolean cachedSessionIsRoot = new AtomicBoolean(false);
        AtomicInteger closeCount = new AtomicInteger(0);

        RootExecutor.ShellRunner runner = cmd -> {
            assertEquals("'id' '-u'", cmd);
            if (!cachedSessionExists.get()) {
                cachedSessionExists.set(true);
                cachedSessionIsRoot.set(kernelSuGranted.get());
            }
            if (cachedSessionIsRoot.get()) {
                return new RootExecutor.ShellOutput(true, 0, "0\n", "");
            }
            return new RootExecutor.ShellOutput(false, 1, "10312\n", "permission denied");
        };

        RootExecutor.ShellSessionManager sessionManager = () -> {
            if (cachedSessionExists.get() && !cachedSessionIsRoot.get()) {
                cachedSessionExists.set(false);
                closeCount.incrementAndGet();
            }
        };

        RootExecutor rootExec = new RootExecutor(runner, sessionManager, RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(rootExec, unavailableShizuku(), settings, null, null);

        try {
            // 1. 授权前探测：创建了非 root 缓存主 Shell，返回 ROOT_DENIED
            ChannelStatus before = cm.probeNow();
            assertEquals(ChannelAvailability.ROOT_DENIED, before.availability);
            assertNull(before.activeChannel);
            assertTrue(before.rootDenied);
            assertTrue(cachedSessionExists.get());
            assertFalse(cachedSessionIsRoot.get());

            // 2. KernelSU 授权生效（同进程 PID 不变），但后台 probeNow() 不应重建非 root Shell
            kernelSuGranted.set(true);
            ChannelStatus bgPoll = cm.probeNow();
            assertEquals(ChannelAvailability.ROOT_DENIED, bgPoll.availability);
            assertEquals(0, closeCount.get());

            // 3. 用户主动重试/重新检测（recheckNow & requestRootPermission）：关闭旧非 root Shell 并重建，拿到 uid=0 -> READY
            ChannelStatus afterRetry = cm.recheckNow();
            assertEquals(ChannelAvailability.READY, afterRetry.availability);
            assertEquals(ChannelId.ROOT, afterRetry.activeChannel);
            assertTrue(afterRetry.rootAvailable);
            assertFalse(afterRetry.rootDenied);
            assertEquals(1, closeCount.get());
            assertTrue(cachedSessionIsRoot.get());
        } finally {
            cm.shutdown();
        }
    }

    @Test
    public void alreadyRootCachedShellIsNotClosedOnRetryOrRequestRoot() {
        AtomicBoolean cachedSessionExists = new AtomicBoolean(true);
        AtomicBoolean cachedSessionIsRoot = new AtomicBoolean(true);
        AtomicInteger closeCount = new AtomicInteger(0);

        RootExecutor.ShellRunner runner = cmd -> {
            assertEquals("'id' '-u'", cmd);
            return new RootExecutor.ShellOutput(true, 0, "0\n", "");
        };
        RootExecutor.ShellSessionManager sessionManager = () -> {
            if (cachedSessionExists.get() && !cachedSessionIsRoot.get()) {
                cachedSessionExists.set(false);
                closeCount.incrementAndGet();
            }
        };

        RootExecutor rootExec = new RootExecutor(runner, sessionManager, RootExecutor.DEFAULT_TIMEOUT_MS);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        ChannelManager cm = new ChannelManager(rootExec, unavailableShizuku(), settings, null, null);

        try {
            ChannelStatus s1 = cm.recheckNow();
            assertEquals(ChannelAvailability.READY, s1.availability);
            assertEquals(ChannelId.ROOT, s1.activeChannel);

            AtomicBoolean callbackRan = new AtomicBoolean(false);
            cm.requestRootPermission(() -> callbackRan.set(true));
            assertTrue(callbackRan.get());
            assertEquals(ChannelAvailability.READY, cm.status().availability);
            assertEquals(0, closeCount.get());
        } finally {
            cm.shutdown();
        }
    }
}
