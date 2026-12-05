package com.hai.helium.restore;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import com.hai.helium.action.OperationCoordinator;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 基于 {@link UsageStatsManager#queryEvents} 的离开检测器（每 2s 轮询，离开前台持续 ≥5s 触发）。
 */
public final class UsageEventsLeaveDetector implements LeaveDetector {

    public static final long POLL_INTERVAL_MS = 2_000L;
    public static final long LEAVE_THRESHOLD_MS = 5_000L;

    /** 纯 Java 离开窗口追踪器，可直接用于 JVM 单测。 */
    public static final class Tracker {
        private final Map<String, Long> leftSinceMs = new HashMap<>();
        private final Set<String> observedForeground = new HashSet<>();

        public void reset() {
            leftSinceMs.clear();
            observedForeground.clear();
        }

        /**
         * @param currentForegroundPkg 最近一次观察到的前台包名（null 表示未知）
         * @param watching             当前监听的待冻结集合
         * @param nowMs                当前时间戳
         * @return 本轮判定为离开的包集合
         */
        public Set<String> onPoll(String currentForegroundPkg, Set<String> watching, long nowMs) {
            Set<String> due = new HashSet<>();
            if (watching == null || watching.isEmpty() || currentForegroundPkg == null) {
                return due;
            }
            for (String pkg : watching) {
                if (pkg.equals(currentForegroundPkg)) {
                    observedForeground.add(pkg);
                    leftSinceMs.remove(pkg);
                } else {
                    Long since = leftSinceMs.get(pkg);
                    if (since == null) {
                        leftSinceMs.put(pkg, nowMs);
                    } else if (nowMs - since >= LEAVE_THRESHOLD_MS) {
                        due.add(pkg);
                        leftSinceMs.remove(pkg);
                    }
                }
            }
            return due;
        }

        public boolean wasForegroundObserved(String pkg) {
            return observedForeground.contains(pkg);
        }
    }

    private final Context context;
    private final OperationCoordinator.Clock clock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Tracker tracker = new Tracker();
    private volatile Set<String> watching = new HashSet<>();
    private volatile Callback callback;
    private volatile boolean running;
    private long lastQueryMs;
    private String lastForegroundPkg;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            pollOnce();
            handler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    public UsageEventsLeaveDetector(Context context, OperationCoordinator.Clock clock) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    public static boolean hasUsageStatsAccess(Context context) {
        AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
        if (appOps == null) {
            return false;
        }
        int mode = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    static ForegroundKnowledge.ActivityState readActivityState(Context context,
                                                               String pkg,
                                                               boolean screenInteractive,
                                                               long nowMs) {
        return resolveActivityState(screenInteractive, pkg, nowMs,
                () -> hasUsageStatsAccess(context),
                (beginMs, endMs) -> {
                    UsageStatsManager usm = (UsageStatsManager)
                            context.getSystemService(Context.USAGE_STATS_SERVICE);
                    return usm == null ? null : queryLatestForegroundPackage(usm, beginMs, endMs);
                });
    }

    @FunctionalInterface
    interface ForegroundPackageQuery {
        String query(long beginMs, long endMs);
    }

    static ForegroundKnowledge.ActivityState resolveActivityState(boolean screenInteractive,
                                                                  String pkg,
                                                                  long nowMs,
                                                                  BooleanSupplier hasUsageAccess,
                                                                  ForegroundPackageQuery query) {
        if (!screenInteractive) {
            return ForegroundKnowledge.ActivityState.BACKGROUND;
        }
        if (!hasUsageAccess.getAsBoolean()) {
            return ForegroundKnowledge.ActivityState.UNKNOWN;
        }
        String fg = query.query(nowMs - 60_000L, nowMs);
        if (fg == null) {
            return ForegroundKnowledge.ActivityState.UNKNOWN;
        }
        return fg.equals(pkg)
                ? ForegroundKnowledge.ActivityState.FOREGROUND
                : ForegroundKnowledge.ActivityState.BACKGROUND;
    }

    @Override
    public void start(Set<String> watching, Callback cb) {
        stop();
        if (watching == null || watching.isEmpty() || cb == null) {
            return;
        }
        this.watching = new HashSet<>(watching);
        this.callback = cb;
        this.tracker.reset();
        this.lastQueryMs = clock.nowMs() - 10_000L;
        this.lastForegroundPkg = null;
        this.running = true;
        handler.post(pollTask);
    }

    @Override
    public void stop() {
        running = false;
        handler.removeCallbacks(pollTask);
        callback = null;
    }

    private void pollOnce() {
        if (!hasUsageStatsAccess(context)) {
            return;
        }
        UsageStatsManager usm = (UsageStatsManager) context.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) {
            return;
        }
        long now = clock.nowMs();
        String fg = queryLatestForegroundPackage(usm, Math.max(0L, lastQueryMs - 2_000L), now);
        lastQueryMs = now;
        if (fg != null) {
            lastForegroundPkg = fg;
        }
        Set<String> due = tracker.onPoll(lastForegroundPkg, watching, now);
        Callback cb = this.callback;
        if (cb != null) {
            for (String pkg : due) {
                cb.onLeave(pkg, "LEAVE");
            }
        }
    }

    static String queryLatestForegroundPackage(UsageStatsManager usm, long beginMs, long endMs) {
        UsageEvents events = usm.queryEvents(beginMs, endMs);
        if (events == null) {
            return null;
        }
        UsageEvents.Event ev = new UsageEvents.Event();
        String latest = null;
        long latestTs = -1L;
        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            if (ev.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED
                    && ev.getTimeStamp() >= latestTs) {
                latestTs = ev.getTimeStamp();
                latest = ev.getPackageName();
            }
        }
        return latest;
    }
}
