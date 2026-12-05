package com.hai.helium.restore;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.hai.helium.ModuleApp;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import java.io.IOException;

/**
 * 开机广播接收器（T8.4 / §18.7）：
 * <ul>
 *   <li>{@code autoFreeze == false} 或 {@code pending[]} 为空时立刻返回。</li>
 *   <li>绝不在接收器内执行特权命令，只标记 {@code BOOT} 到期并尝试启动 {@link RefreezeService}。</li>
 * </ul>
 */
public final class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "HeliumBootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        ModuleApp app = (ModuleApp) context.getApplicationContext();
        SettingsStore settings = app.settingsStore();
        if (!settings.isAutoFreeze()) {
            return;
        }
        ManagedStore store = app.managedStore();
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        if (ledger.list().isEmpty()) {
            return;
        }
        try {
            ledger.markAllDue("BOOT");
        } catch (IOException e) {
            Log.w(TAG, "Failed to mark pending entries due on boot", e);
        }
        RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context));
    }
}
