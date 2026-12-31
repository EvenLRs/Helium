package com.hai.helium.restore;

import android.Manifest;
import android.app.AlarmManager;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.hai.helium.MainActivity;
import com.hai.helium.ModuleApp;
import com.hai.helium.R;
import com.hai.helium.action.ActionResult;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.action.FreezeEngine;
import com.hai.helium.action.FreezeProgressTracker;
import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.action.QuarantineTracker;
import com.hai.helium.exec.ChannelManager;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.PendingFreeze;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自动冻结按需前台服务（{@code foregroundServiceType="specialUse"}，T8.4 / R07）。
 */
public final class RefreezeService extends Service {

    private static final String TAG = "HeliumRefreeze";
    private static final String CHANNEL_ID = "helium_auto_freeze";
    private static final int NOTIFICATION_ID = 8001;

    public static final String ACTION_ENSURE = "com.hai.helium.action.REFREEZE_ENSURE";
    public static final String ACTION_MARK_DUE = "com.hai.helium.action.REFREEZE_MARK_DUE";
    public static final String ACTION_RECHECK = "com.hai.helium.action.REFREEZE_RECHECK";
    public static final String ACTION_REEVALUATE = "com.hai.helium.action.REFREEZE_REEVALUATE";
    public static final String ACTION_STOP = "com.hai.helium.action.REFREEZE_STOP";
    public static final String EXTRA_PKG = "pkg";
    public static final String EXTRA_REASON = "reason";
    public static final String EXTRA_EPOCH = "epoch";
    public static final String EXTRA_PENDING_ID = "pendingId";
    public static final String EXTRA_RECOVERY_TOKEN = "recoveryToken";

    private HandlerThread workerThread;
    private Handler workerHandler;
    private volatile boolean destroyed = false;
    private SettingsStore settings;
    private ManagedStore store;
    private PendingFreezeLedger ledger;
    private AutoFreezeScheduler scheduler;
    private ChannelManager channelManager;
    private ChannelManager.Subscription channelSub;
    private volatile ChannelStatus lastObservedChannelStatus;
    private volatile long pendingRecoveryEpoch = -1L;
    private volatile String pendingRecoveryToken = null;
    private long channelGeneration = 0L;
    private final Runnable coalescedReevaluateTask = this::runCoalescedReevaluate;
    private AppStateReader stateReader;
    private OperationCoordinator coordinator;
    private FreezeEngine freezeEngine;
    private Controller controller;
    private final List<LeaveDetector> activeDetectors = new ArrayList<>();

    public static void tryStart(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        Context app = context.getApplicationContext();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
        } catch (RuntimeException e) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && e instanceof ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Foreground service start not allowed now; ledger preserved", e);
            } else {
                Log.w(TAG, "Failed to start RefreezeService; ledger preserved", e);
            }
        }
    }

    public static Intent buildEnsureIntent(Context context) {
        Intent i = new Intent(context, RefreezeService.class);
        i.setAction(ACTION_ENSURE);
        return i;
    }

    public static Intent buildReevaluateIntent(Context context) {
        Intent i = new Intent(context, RefreezeService.class);
        i.setAction(ACTION_REEVALUATE);
        return i;
    }

    public static Intent buildStopIntent(Context context) {
        Intent i = new Intent(context, RefreezeService.class);
        i.setAction(ACTION_STOP);
        return i;
    }

    private void runCoalescedReevaluate() {
        if (destroyed || controller == null) {
            return;
        }
        long epoch = pendingRecoveryEpoch;
        String token = pendingRecoveryToken;
        if (token != null) {
            controller.onRecovery(token, epoch);
        }
    }

    private LeavePolicy.Decision resolveCurrentDecision() {
        boolean hasUsage = UsageEventsLeaveDetector.hasUsageStatsAccess(this);
        boolean hasNotif = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        return LeavePolicy.resolve(settings.getAutoFreezeTiming(), hasUsage, Build.VERSION.SDK_INT, hasNotif);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        workerThread = new HandlerThread("helium-auto-freeze");
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());

        ModuleApp app = (ModuleApp) getApplication();
        settings = app.settingsStore();
        store = app.managedStore();
        ledger = new PendingFreezeLedger(store, settings);
        channelManager = app.channelManager();
        stateReader = new AppStateReader(this);
        QuarantineTracker quarantine = new QuarantineTracker();
        coordinator = new OperationCoordinator(store, quarantine, System::currentTimeMillis);
        freezeEngine = new FreezeEngine(coordinator, stateReader, quarantine, System::currentTimeMillis);
        scheduler = new AutoFreezeScheduler(store, settings, ledger, System::currentTimeMillis,
                new AutoFreezeScheduler.ServiceBridge() {
                    @Override
                    public void ensureRunning() {
                        tryStart(RefreezeService.this, buildEnsureIntent(RefreezeService.this));
                    }

                    @Override
                    public void scheduleRecheck(String pkg, long delayMs, long epoch) {
                        scheduleRecheckAlarm(pkg, delayMs, epoch, null);
                    }

                    @Override
                    public void scheduleRecheck(String pkg, long delayMs, long epoch, String pendingId) {
                        scheduleRecheckAlarm(pkg, delayMs, epoch, pendingId);
                    }

                    @Override
                    public void stopService() {
                        stopSelfSafely();
                    }
                },
                this::resolveCurrentDecision);
        controller = new Controller(
                settings,
                ledger,
                scheduler,
                System::currentTimeMillis,
                buildProbe(),
                buildPerformer(),
                () -> channelManager.status(),
                new Controller.DetectorBridge() {
                    @Override
                    public void rebuild(List<ManagedStore.PendingRecord> pending,
                                        long capturedEpoch,
                                        Long timerDelayMs) {
                        rebuildDetectors(pending, capturedEpoch, timerDelayMs);
                    }

                    @Override
                    public void onAfterEvaluation(List<ManagedStore.PendingRecord> remaining) {
                        if (!settings.isAutoFreeze() || remaining.isEmpty()) {
                            stopSelfSafely();
                        } else {
                            ensureForeground(remaining.size());
                        }
                    }
                });

        lastObservedChannelStatus = channelManager.status();
        channelSub = channelManager.observe(status -> {
            ChannelStatus prev = lastObservedChannelStatus;
            lastObservedChannelStatus = status;
            if (!destroyed
                    && shouldTriggerChannelReevaluation(prev, status)
                    && settings.isAutoFreeze()
                    && !ledger.list().isEmpty()) {
                pendingRecoveryEpoch = settings.getAutoFreezeEpoch();
                pendingRecoveryToken = "CHAN:" + status.activeChannel + ":" + (++channelGeneration);
                workerHandler.removeCallbacks(coalescedReevaluateTask);
                workerHandler.post(coalescedReevaluateTask);
            }
        });
    }

    static boolean shouldTriggerChannelReevaluation(ChannelStatus prev, ChannelStatus next) {
        if (next == null || next.activeChannel == null) {
            return false;
        }
        if (prev == null || prev.activeChannel == null) {
            return true;
        }
        if (prev.activeChannel != next.activeChannel) {
            return true;
        }
        java.util.Set<FreezeMethod> prevCaps = prev.capabilities != null ? prev.capabilities.methods : null;
        java.util.Set<FreezeMethod> nextCaps = next.capabilities != null ? next.capabilities.methods : null;
        return !java.util.Objects.equals(prevCaps, nextCaps);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelfSafely();
            return START_NOT_STICKY;
        }
        List<ManagedStore.PendingRecord> pending = ledger.list();
        if (!settings.isAutoFreeze() || pending.isEmpty()) {
            stopSelfSafely();
            return START_NOT_STICKY;
        }

        ensureForeground(pending.size());

        if (intent == null) {
            // START_STICKY 重投递：在单一 worker 线程重建 detector，不立即冻结
            workerHandler.post(() -> controller.onStart(false));
            return START_STICKY;
        }

        String action = intent.getAction();
        if (ACTION_MARK_DUE.equals(action) || TimerDetector.ACTION_TIMER_TICK.equals(action)) {
            String pkg = intent.getStringExtra(EXTRA_PKG);
            String reason = intent.getStringExtra(EXTRA_REASON);
            long epoch = intent.getLongExtra(EXTRA_EPOCH, -1L);
            String pendingId = intent.getStringExtra(EXTRA_PENDING_ID);
            if (pkg != null) {
                workerHandler.post(() -> controller.onLeave(
                        pkg, reason != null ? reason : "DUE", epoch, pendingId, null, null));
            } else {
                workerHandler.post(() -> controller.onTimerTick(epoch));
            }
        } else if (ACTION_RECHECK.equals(action)) {
            String pkg = intent.getStringExtra(EXTRA_PKG);
            long epoch = intent.getLongExtra(EXTRA_EPOCH, -1L);
            String pendingId = intent.getStringExtra(EXTRA_PENDING_ID);
            if (pkg != null) {
                workerHandler.post(() -> controller.onRecheck(pkg, epoch, pendingId));
            }
        } else if (ACTION_REEVALUATE.equals(action)) {
            String token = intent.getStringExtra(EXTRA_RECOVERY_TOKEN);
            if (token != null && !token.isEmpty()) {
                long capturedEpoch = settings.getAutoFreezeEpoch();
                workerHandler.post(() -> controller.onRecovery(token, capturedEpoch));
            } else {
                // 普通进入/前台保活不算真实恢复，仅重建检测器
                workerHandler.post(() -> controller.onStart(false));
            }
        } else {
            workerHandler.post(() -> controller.onStart(false));
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (controller != null) {
            controller.destroy();
        }
        if (channelSub != null) {
            channelSub.close();
            channelSub = null;
        }
        if (workerHandler != null) {
            workerHandler.removeCallbacksAndMessages(null);
            workerHandler.post(this::stopDetectors);
        }
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureForeground(int pendingCount) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.auto_freeze_notif_channel),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 800, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle(getString(R.string.auto_freeze_notif_title, pendingCount))
                .setContentText(getString(R.string.auto_freeze_notif_body))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void rebuildDetectors(List<ManagedStore.PendingRecord> pending,
                                  long capturedEpoch,
                                  Long timerDelayMs) {
        stopDetectors();
        if (destroyed) {
            return;
        }
        Set<String> watching = new LinkedHashSet<>();
        Map<String, String> capturedPendingIds = new HashMap<>();
        for (ManagedStore.PendingRecord r : pending) {
            watching.add(r.pkg);
            if (r.pendingId != null) {
                capturedPendingIds.put(r.pkg, r.pendingId);
            }
        }
        if (watching.isEmpty()) {
            return;
        }
        LeavePolicy.Decision decision = resolveCurrentDecision();
        settings.setAutoFreezeDegraded(decision.degraded);
        final SettingsStore.AutoFreezeTiming capturedTiming = settings.getAutoFreezeTiming();

        LeaveDetector.Callback cb = new LeaveDetector.Callback() {
            @Override
            public void onLeave(String pkg, String reason) {
                onLeave(pkg, reason, null);
            }

            @Override
            public void onLeave(String pkg, String reason, String dedupKey) {
                if (destroyed) {
                    return;
                }
                workerHandler.post(() -> controller.onLeave(
                        pkg, reason, capturedEpoch, capturedPendingIds.get(pkg), capturedTiming, dedupKey));
            }
        };
        if (decision.usesUsageEvents) {
            UsageEventsLeaveDetector d = new UsageEventsLeaveDetector(this, System::currentTimeMillis);
            d.start(watching, cb);
            activeDetectors.add(d);
        }
        if (decision.usesScreenOff) {
            ScreenOffDetector d = new ScreenOffDetector(this);
            d.start(watching, cb);
            activeDetectors.add(d);
        }
        if (decision.usesTimer && timerDelayMs != null) {
            TimerDetector d = new TimerDetector(this);
            d.startWithDelay(watching, cb, timerDelayMs, capturedEpoch);
            activeDetectors.add(d);
        }
    }

    private void stopDetectors() {
        for (LeaveDetector d : activeDetectors) {
            d.stop();
        }
        activeDetectors.clear();
    }

    static final class Controller {
        interface DetectorBridge {
            void rebuild(List<ManagedStore.PendingRecord> pending, long capturedEpoch, Long timerDelayMs);

            void onAfterEvaluation(List<ManagedStore.PendingRecord> remaining);
        }

        private final SettingsStore settings;
        private final PendingFreezeLedger ledger;
        private final AutoFreezeScheduler scheduler;
        private final OperationCoordinator.Clock clock;
        private final AutoFreezeScheduler.ForegroundProbe probe;
        private final AutoFreezeScheduler.FreezePerformer performer;
        private final java.util.function.Supplier<ChannelStatus> channelStatusSupplier;
        private final DetectorBridge detectorBridge;
        private final Set<String> processedRecoveryKeys = new HashSet<>();
        private final Map<String, String> waitingChannelPendingIds = new HashMap<>();
        private long channelGeneration = 0L;
        private volatile boolean destroyed = false;

        Controller(SettingsStore settings,
                   PendingFreezeLedger ledger,
                   AutoFreezeScheduler scheduler,
                   OperationCoordinator.Clock clock,
                   AutoFreezeScheduler.ForegroundProbe probe,
                   AutoFreezeScheduler.FreezePerformer performer,
                   java.util.function.Supplier<ChannelStatus> channelStatusSupplier,
                   DetectorBridge detectorBridge) {
            this.settings = settings;
            this.ledger = ledger;
            this.scheduler = scheduler;
            this.clock = clock;
            this.probe = probe;
            this.performer = performer;
            this.channelStatusSupplier = channelStatusSupplier;
            this.detectorBridge = detectorBridge;
        }

        void destroy() {
            destroyed = true;
        }

        boolean onStart(boolean hasPendingAction) {
            if (destroyed) {
                return false;
            }
            List<ManagedStore.PendingRecord> pending = ledger.list();
            if (!settings.isAutoFreeze() || pending.isEmpty()) {
                detectorBridge.onAfterEvaluation(pending);
                return false;
            }
            if (!hasPendingAction) {
                rebuildFromPending(pending);
            }
            return true;
        }

        void onTimerTick(long capturedEpoch) {
            if (destroyed || !settings.isAutoFreeze()
                    || capturedEpoch < 0
                    || settings.getAutoFreezeEpoch() != capturedEpoch) {
                return;
            }
            for (ManagedStore.PendingRecord r : ledger.list()) {
                if (r.epoch > 0 && r.epoch != capturedEpoch) {
                    continue;
                }
                try {
                    AutoFreezeScheduler.AttemptOutcome out = scheduler.evaluateIfDue(
                            r.pkg, capturedEpoch, r.pendingId, probe, performer);
                    updateWaitingChannelState(r.pkg, r.pendingId, out);
                } catch (IOException e) {
                    Log.w(TAG, "AutoFreeze timer eval failed for " + r.pkg, e);
                }
            }
            afterEvaluation();
        }

        void onLeave(String pkg, String reason, long capturedEpoch, Set<String> capturedWatching) {
            onLeave(pkg, reason, capturedEpoch,
                    null, null, null, capturedWatching);
        }

        void onLeave(String pkg,
                     String reason,
                     long capturedEpoch,
                     String capturedPendingId,
                     SettingsStore.AutoFreezeTiming capturedTiming,
                     String dedupKey) {
            onLeave(pkg, reason, capturedEpoch, capturedPendingId, capturedTiming, dedupKey, null);
        }

        void onLeave(String pkg,
                     String reason,
                     long capturedEpoch,
                     String capturedPendingId,
                     SettingsStore.AutoFreezeTiming capturedTiming,
                     String dedupKey,
                     Set<String> capturedWatching) {
            if (destroyed || !settings.isAutoFreeze()
                    || pkg == null
                    || capturedEpoch < 0
                    || settings.getAutoFreezeEpoch() != capturedEpoch) {
                return;
            }
            if (capturedWatching != null && !capturedWatching.contains(pkg)) {
                return;
            }
            try {
                AutoFreezeScheduler.AttemptOutcome out = scheduler.onLeave(
                        pkg, reason, capturedEpoch, capturedPendingId, capturedTiming, dedupKey, probe, performer);
                updateWaitingChannelState(pkg, capturedPendingId != null ? capturedPendingId : findPendingId(pkg), out);
            } catch (IOException e) {
                Log.w(TAG, "AutoFreeze onLeave failed for " + pkg, e);
            }
            afterEvaluation();
        }

        void onRecheck(String pkg, long capturedEpoch) {
            onRecheck(pkg, capturedEpoch, null);
        }

        void onRecheck(String pkg, long capturedEpoch, String capturedPendingId) {
            if (destroyed || !settings.isAutoFreeze()
                    || pkg == null
                    || capturedEpoch < 0
                    || settings.getAutoFreezeEpoch() != capturedEpoch) {
                return;
            }
            try {
                AutoFreezeScheduler.AttemptOutcome out = scheduler.evaluateIfDue(
                        pkg, capturedEpoch, capturedPendingId, probe, performer);
                updateWaitingChannelState(pkg, capturedPendingId != null ? capturedPendingId : findPendingId(pkg), out);
            } catch (IOException e) {
                Log.w(TAG, "AutoFreeze onRecheck failed for " + pkg, e);
            }
            afterEvaluation();
        }

        void onChannelStatusChanged(ChannelStatus prev, ChannelStatus next) {
            if (destroyed
                    || !shouldTriggerChannelReevaluation(prev, next)
                    || !settings.isAutoFreeze()
                    || ledger.list().isEmpty()) {
                return;
            }
            onRecovery("CHAN:" + next.activeChannel + ":" + (++channelGeneration), settings.getAutoFreezeEpoch());
        }

        void onRecovery(String recoveryKey, long capturedEpoch) {
            if (destroyed || !settings.isAutoFreeze()
                    || capturedEpoch < 0
                    || settings.getAutoFreezeEpoch() != capturedEpoch) {
                return;
            }
            String effectiveKey = capturedEpoch + ":" + (recoveryKey != null ? recoveryKey : "DEFAULT");
            if (!processedRecoveryKeys.add(effectiveKey)) {
                // 重复的同一恢复 token 不清空现有等待集合，也不重复重评
                return;
            }
            try {
                Map<String, AutoFreezeScheduler.EvalResult> outcomes =
                        scheduler.reevaluateOnRecovery(recoveryKey, probe, performer);
                for (AutoFreezeScheduler.EvalResult res : outcomes.values()) {
                    if (res.epoch == settings.getAutoFreezeEpoch()
                            && res.pendingId != null
                            && res.pendingId.equals(findPendingId(res.pkg))) {
                        updateWaitingChannelState(res.pkg, res.pendingId, res.outcome);
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "AutoFreeze reevaluate failed", e);
            }
            afterEvaluation();
        }

        private String findPendingId(String pkg) {
            ManagedStore.PendingRecord r = AutoFreezeScheduler.findPending(ledger.list(), pkg);
            return r != null ? r.pendingId : null;
        }

        private void updateWaitingChannelState(String pkg, String pendingId, AutoFreezeScheduler.AttemptOutcome out) {
            if (out == AutoFreezeScheduler.AttemptOutcome.WAIT_CHANNEL) {
                waitingChannelPendingIds.put(pkg, pendingId != null ? pendingId : "");
            } else if (out != AutoFreezeScheduler.AttemptOutcome.SKIPPED_NOT_DUE) {
                waitingChannelPendingIds.remove(pkg);
            }
        }

        private void afterEvaluation() {
            if (destroyed) {
                return;
            }
            List<ManagedStore.PendingRecord> remaining = ledger.list();
            detectorBridge.onAfterEvaluation(remaining);
            if (settings.isAutoFreeze() && !remaining.isEmpty()) {
                rebuildFromPending(remaining);
            }
        }

        void rebuildFromPending(List<ManagedStore.PendingRecord> pending) {
            if (destroyed) {
                return;
            }
            long capturedEpoch = settings.getAutoFreezeEpoch();
            ChannelStatus st = channelStatusSupplier != null ? channelStatusSupplier.get() : null;
            boolean channelReady = st != null && st.activeChannel != null;
            long now = clock.nowMs();
            long earliestWakeup = Long.MAX_VALUE;
            for (ManagedStore.PendingRecord r : pending) {
                if (PendingFreezeLedger.isOverdue(r) || r.attempts >= AutoFreezeScheduler.MAX_ATTEMPTS) {
                    continue;
                }
                String waitingId = waitingChannelPendingIds.get(r.pkg);
                String currentId = r.pendingId != null ? r.pendingId : "";
                if (waitingId != null && waitingId.equals(currentId)) {
                    continue;
                }
                long baseDue = AutoFreezeScheduler.effectiveDueMs(r);
                long target = Math.max(baseDue, r.nextRetryAtMs);
                if (!channelReady && target <= now) {
                    continue;
                }
                if (target < earliestWakeup) {
                    earliestWakeup = target;
                }
            }
            Long delayMs = earliestWakeup < Long.MAX_VALUE
                    ? Math.max(1_000L, earliestWakeup - now)
                    : null;
            detectorBridge.rebuild(pending, capturedEpoch, delayMs);
        }
    }

    private void stopSelfSafely() {
        stopDetectors();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private AutoFreezeScheduler.ForegroundProbe buildProbe() {
        return new AutoFreezeScheduler.ForegroundProbe() {
            @Override
            public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                return UsageEventsLeaveDetector.readActivityState(
                        RefreezeService.this, pkg,
                        ScreenOffDetector.isScreenInteractive(RefreezeService.this),
                        System.currentTimeMillis());
            }

            @Override
            public ForegroundKnowledge.ServiceState readService(String pkg) {
                ChannelStatus st = channelManager.status();
                ChannelId activeId = st.activeChannel;
                if (activeId == null) {
                    return ForegroundKnowledge.ServiceState.UNKNOWN;
                }
                try (ChannelManager.Lease lease = channelManager.acquire(
                        Operation.readFgs(pkg, 0), activeId, null)) {
                    PrivilegedExecutor exec = lease != null && lease.acquired ? lease.executor : null;
                    if (exec == null) {
                        return ForegroundKnowledge.ServiceState.UNKNOWN;
                    }
                    ExecResult res = exec.run(Operation.readFgs(pkg, 0));
                    if (res == null || res.status != ExecResult.Status.OK) {
                        return ForegroundKnowledge.ServiceState.UNKNOWN;
                    }
                    if (res.fgsState == PackageStateData.FGS_ACTIVE) {
                        return ForegroundKnowledge.ServiceState.ACTIVE_FGS;
                    }
                    if (res.fgsState == PackageStateData.FGS_NONE) {
                        return ForegroundKnowledge.ServiceState.NONE;
                    }
                    return ForegroundKnowledge.ServiceState.UNKNOWN;
                } catch (Exception e) {
                    return ForegroundKnowledge.ServiceState.UNKNOWN;
                }
            }
        };
    }

    interface RefreezeExecutorProvider {
        ChannelId activeChannel();

        ActionResult runWithLease(String pkg,
                                  FreezeMethod method,
                                  java.util.function.Function<PrivilegedExecutor, ActionResult> body);
    }

    static AutoFreezeScheduler.FreezePerformer createPerformer(
            OperationCoordinator coordinator,
            SettingsStore settings,
            FreezeEngine freezeEngine,
            AppStateReader stateReader,
            RefreezeExecutorProvider execProvider,
            java.util.function.Supplier<ProtectedPackages.ProtectionSnapshot> protectionSupplier) {
        return createPerformer(coordinator, settings, freezeEngine, stateReader,
                execProvider, protectionSupplier, () -> false);
    }

    static AutoFreezeScheduler.FreezePerformer createPerformer(
            OperationCoordinator coordinator,
            SettingsStore settings,
            FreezeEngine freezeEngine,
            AppStateReader stateReader,
            RefreezeExecutorProvider execProvider,
            java.util.function.Supplier<ProtectedPackages.ProtectionSnapshot> protectionSupplier,
            java.util.function.BooleanSupplier isDestroyedSupplier) {
        return createPerformer(coordinator, settings, freezeEngine, stateReader,
                execProvider, protectionSupplier, isDestroyedSupplier, null);
    }

    static AutoFreezeScheduler.FreezePerformer createPerformer(
            OperationCoordinator coordinator,
            SettingsStore settings,
            FreezeEngine freezeEngine,
            AppStateReader stateReader,
            RefreezeExecutorProvider execProvider,
            java.util.function.Supplier<ProtectedPackages.ProtectionSnapshot> protectionSupplier,
            java.util.function.BooleanSupplier isDestroyedSupplier,
            FreezeProgressTracker progressTracker) {
        return new AutoFreezeScheduler.FreezePerformer() {
            @Override
            public boolean isChannelReady() {
                return execProvider.activeChannel() != null;
            }

            @Override
            public boolean isPackageMissing(String pkg) {
                PackageState st = stateReader.read(pkg, 0, null);
                return st.exists == PackageState.Exists.MISSING;
            }

            @Override
            public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                return refreeze(pkg, null, method, forceStopOnFreeze, settings.getAutoFreezeEpoch(), null);
            }

            @Override
            public ActionResult refreeze(String pkg,
                                         ManagedEntry passedEntry,
                                         FreezeMethod method,
                                         boolean forceStopOnFreeze,
                                         long capturedEpoch) {
                return refreeze(pkg, passedEntry, method, forceStopOnFreeze, capturedEpoch, null);
            }

            @Override
            public ActionResult refreeze(String pkg,
                                         ManagedEntry passedEntry,
                                         FreezeMethod method,
                                         boolean forceStopOnFreeze,
                                         long capturedEpoch,
                                         String capturedPendingId) {
                if (isDestroyedSupplier != null && isDestroyedSupplier.getAsBoolean()) {
                    return null;
                }
                if (execProvider.activeChannel() == null) {
                    return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, "No channel");
                }
                return execProvider.runWithLease(pkg, method, exec -> {
                    synchronized (coordinator.lockForPackage(pkg)) {
                        if ((isDestroyedSupplier != null && isDestroyedSupplier.getAsBoolean())
                                || !settings.isAutoFreeze()
                                || settings.getAutoFreezeEpoch() != capturedEpoch) {
                            return null;
                        }
                        ManagedStore.Snapshot snap = coordinator.loadStore();
                        ManagedEntry latestEntry = snap.entries.get(pkg);
                        ManagedStore.PendingRecord pendingRec = AutoFreezeScheduler.findPending(snap.pending, pkg);
                        if (!PendingFreeze.isPending(latestEntry)
                                || pendingRec == null
                                || (capturedPendingId != null && !capturedPendingId.equals(pendingRec.pendingId))) {
                            return ActionResult.of(ActionStatus.TARGET_MISSING, pkg, method,
                                    "Managed entry missing or expired");
                        }
                        FreezeMethod effectiveMethod = AutoFreezeScheduler.methodFor(latestEntry, method);
                        ProtectedPackages.ProtectionSnapshot prot = protectionSupplier.get();
                        if (isDestroyedSupplier != null && isDestroyedSupplier.getAsBoolean()) {
                            return null;
                        }
                        if (progressTracker != null) {
                            progressTracker.markStarting(pkg);
                        }
                        ActionResult result = null;
                        try {
                            result = freezeEngine.apply(
                                    pkg, 0, effectiveMethod, forceStopOnFreeze, false, prot, exec,
                                    latestEntry, isDestroyedSupplier);
                            return result;
                        } finally {
                            if (progressTracker != null) {
                                progressTracker.markFinished(pkg, result);
                            }
                        }
                    }
                });
            }
        };
    }

    private AutoFreezeScheduler.FreezePerformer buildPerformer() {
        return createPerformer(
                coordinator,
                settings,
                freezeEngine,
                stateReader,
                new RefreezeExecutorProvider() {
                    @Override
                    public ChannelId activeChannel() {
                        return channelManager.status().activeChannel;
                    }

                    @Override
                    public ActionResult runWithLease(
                            String pkg,
                            FreezeMethod method,
                            java.util.function.Function<PrivilegedExecutor, ActionResult> body) {
                        ChannelId activeId = channelManager.status().activeChannel;
                        if (activeId == null) {
                            return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, "No channel");
                        }
                        try (ChannelManager.Lease lease = channelManager.acquire(
                                Operation.apply(method, pkg, 0), activeId, null)) {
                            PrivilegedExecutor exec = lease != null && lease.acquired ? lease.executor : null;
                            if (exec == null) {
                                return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, "No lease");
                            }
                            return body.apply(exec);
                        } catch (Exception e) {
                            return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, method, e.getMessage());
                        }
                    }
                },
                () -> ProtectedPackages.loadSnapshot(RefreezeService.this, java.util.Collections.emptySet(), false),
                () -> destroyed,
                ((ModuleApp) getApplication()).freezeProgressTracker());
    }

    private void scheduleRecheckAlarm(String pkg, long delayMs, long epoch, String pendingId) {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        Intent i = new Intent(this, RefreezeService.class);
        i.setAction(ACTION_RECHECK);
        i.putExtra(EXTRA_PKG, pkg);
        i.putExtra(EXTRA_EPOCH, epoch);
        if (pendingId != null) {
            i.putExtra(EXTRA_PENDING_ID, pendingId);
        }
        PendingIntent pi = PendingIntent.getService(
                this, Math.abs(pkg.hashCode()) % 1000 + 900, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi);
    }
}
