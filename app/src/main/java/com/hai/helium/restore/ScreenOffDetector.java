package com.hai.helium.restore;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.PowerManager;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 息屏离开检测器（服务内动态注册 {@link Intent#ACTION_SCREEN_OFF}）。
 */
public final class ScreenOffDetector implements LeaveDetector {

    private static final AtomicLong SCREEN_OFF_SEQ = new AtomicLong(0L);
    private final Context context;
    private Set<String> watching = new HashSet<>();
    private Callback callback;
    private BroadcastReceiver receiver;

    public ScreenOffDetector(Context context) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
    }

    public static boolean isScreenInteractive(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isInteractive();
    }

    @Override
    public void start(Set<String> watching, Callback cb) {
        stop();
        if (watching == null || watching.isEmpty() || cb == null) {
            return;
        }
        this.watching = new HashSet<>(watching);
        this.callback = cb;
        this.receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent != null && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    Callback target = ScreenOffDetector.this.callback;
                    if (target != null) {
                        String token = "SCREEN_OFF:" + SCREEN_OFF_SEQ.incrementAndGet();
                        for (String pkg : ScreenOffDetector.this.watching) {
                            target.onLeave(pkg, "SCREEN_OFF", token);
                        }
                    }
                }
            }
        };
        context.registerReceiver(receiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    @Override
    public void stop() {
        if (receiver != null) {
            try {
                context.unregisterReceiver(receiver);
            } catch (IllegalArgumentException ignored) {
            }
            receiver = null;
        }
        callback = null;
    }
}
