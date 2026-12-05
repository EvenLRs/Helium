package com.hai.helium.restore;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 定时检测器（{@link AlarmManager#setAndAllowWhileIdle} + 服务 {@link Handler} 双触发）。
 */
public final class TimerDetector implements LeaveDetector {

    public static final String ACTION_TIMER_TICK = "com.hai.helium.action.AUTO_FREEZE_TIMER";

    private final Context context;
    private final long intervalMs;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Set<String> watching = new HashSet<>();
    private Callback callback;
    private long capturedEpoch = -1L;
    private boolean running;

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            running = false;
            Callback cb = callback;
            if (cb != null) {
                for (String pkg : watching) {
                    cb.onLeave(pkg, "TIMER");
                }
            }
        }
    };

    public TimerDetector(Context context) {
        this(context, LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
    }

    public TimerDetector(Context context, long intervalMs) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.intervalMs = Math.max(1_000L, intervalMs);
    }

    @Override
    public void start(Set<String> watching, Callback cb) {
        startWithDelay(watching, cb, intervalMs, -1L);
    }

    public void startWithDelay(Set<String> watching, Callback cb, long delayMs) {
        startWithDelay(watching, cb, delayMs, -1L);
    }

    public void startWithDelay(Set<String> watching, Callback cb, long delayMs, long capturedEpoch) {
        stop();
        if (watching == null || watching.isEmpty() || cb == null) {
            return;
        }
        this.watching = new HashSet<>(watching);
        this.callback = cb;
        this.capturedEpoch = capturedEpoch;
        this.running = true;
        long effectiveDelay = Math.max(1_000L, delayMs);
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            scheduleAlarm(effectiveDelay, capturedEpoch);
        } else {
            handler.postDelayed(tickTask, effectiveDelay);
        }
    }

    @Override
    public void stop() {
        running = false;
        handler.removeCallbacks(tickTask);
        cancelAlarm();
        callback = null;
    }

    public void scheduleAlarm(long delayMs) {
        scheduleAlarm(delayMs, this.capturedEpoch);
    }

    public void scheduleAlarm(long delayMs, long epoch) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        am.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + Math.max(1_000L, delayMs),
                buildPendingIntent(epoch));
    }

    public void cancelAlarm() {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.cancel(buildPendingIntent(this.capturedEpoch));
        }
    }

    private PendingIntent buildPendingIntent(long epoch) {
        Intent intent = new Intent(context, RefreezeService.class);
        intent.setAction(ACTION_TIMER_TICK);
        if (epoch >= 0) {
            intent.putExtra(RefreezeService.EXTRA_EPOCH, epoch);
        }
        return PendingIntent.getService(
                context, 801, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
