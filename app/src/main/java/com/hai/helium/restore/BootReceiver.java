package com.hai.helium.restore;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.hai.helium.ModuleApp;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 开机广播接收器（T8.4 / §18.7）：
 * <ul>
 *   <li>框架尚未连接时短暂持有广播（最长 3 秒），让 LSPosed 完成 binder 推送。</li>
 *   <li>{@code autoFreeze == false} 或 {@code pending[]} 为空时立刻返回。</li>
 *   <li>绝不在接收器内执行特权命令，只标记 {@code BOOT} 到期并尝试启动 {@link RefreezeService}。</li>
 * </ul>
 */
public final class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "HeliumBootReceiver";
    private static final long BOOT_BIND_WAIT_MS = 3_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        ModuleApp app = (ModuleApp) context.getApplicationContext();
        resumeAutoFreeze(context, app);
        if (app.service() == null) {
            holdUntilBound(app);
        }
    }

    private void resumeAutoFreeze(Context context, ModuleApp app) {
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

    private void holdUntilBound(ModuleApp app) {
        PendingResult pendingResult = goAsync();
        if (pendingResult == null) {
            return;
        }
        Handler handler = new Handler(Looper.getMainLooper());
        AtomicBoolean finished = new AtomicBoolean();
        ModuleApp.FrameworkListener[] listener = new ModuleApp.FrameworkListener[1];
        Runnable finish = () -> {
            if (finished.compareAndSet(false, true)) {
                app.removeFrameworkListener(listener[0]);
                pendingResult.finish();
            }
        };
        listener[0] = () -> {
            if (app.service() != null) {
                handler.removeCallbacks(finish);
                finish.run();
            }
        };
        app.addFrameworkListener(listener[0]);
        handler.postDelayed(finish, BOOT_BIND_WAIT_MS);
        // 注册监听之前可能已经连上。
        listener[0].onFrameworkChanged();
    }
}
