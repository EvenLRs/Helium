package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;

import org.junit.Test;

import rikka.shizuku.Shizuku;

public class ChannelStatusMappingTest {

    private static class FakeShizukuBridge implements ShizukuExecutor.ShizukuBridge {
        boolean alive;
        int version = 13;
        int uid = 2000;
        boolean installed = true;
        int perm = PackageManager.PERMISSION_GRANTED;

        @Override public boolean isBinderAlive() { return alive; }
        @Override public int getVersion() { return version; }
        @Override public int getUid() { return uid; }
        @Override public boolean isInstalled(Context context) { return installed; }
        @Override public int checkSelfPermission() { return perm; }
        @Override public void requestPermission(int requestCode) {}
        @Override public void bindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn) {}
        @Override public void unbindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn, boolean remove) {}
        @Override public void addBinderReceivedListenerSticky(Shizuku.OnBinderReceivedListener l) {}
        @Override public void removeBinderReceivedListener(Shizuku.OnBinderReceivedListener l) {}
        @Override public void addBinderDeadListener(Shizuku.OnBinderDeadListener l) {}
        @Override public void removeBinderDeadListener(Shizuku.OnBinderDeadListener l) {}
        @Override public void addRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener l) {}
        @Override public void removeRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener l) {}
    }

    @Test
    public void mapsShizukuStatesIncludingLowVersion() {
        FakeShizukuBridge bridge = new FakeShizukuBridge();
        ShizukuExecutor exec = new ShizukuExecutor(null, bridge);

        bridge.alive = false;
        bridge.installed = false;
        assertEquals(ChannelAvailability.SHIZUKU_NOT_INSTALLED, exec.probeAvailability());

        bridge.alive = true;
        bridge.version = 12;
        assertEquals(ChannelAvailability.SHIZUKU_VERSION_TOO_LOW, exec.probeAvailability());

        bridge.version = 13;
        bridge.perm = PackageManager.PERMISSION_DENIED;
        assertEquals(ChannelAvailability.SHIZUKU_NO_PERMISSION, exec.probeAvailability());

        bridge.perm = PackageManager.PERMISSION_GRANTED;
        assertEquals(ChannelAvailability.READY, exec.probeAvailability());
    }
}
