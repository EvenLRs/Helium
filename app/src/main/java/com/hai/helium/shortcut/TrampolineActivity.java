package com.hai.helium.shortcut;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;
import com.hai.helium.MainActivity;
import com.hai.helium.ModuleApp;
import com.hai.helium.R;
import com.hai.helium.action.FreezeEngine;
import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.action.QuarantineTracker;
import com.hai.helium.action.ThawAndOpen;
import com.hai.helium.exec.ChannelManager;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.exec.UserResolver;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;
import com.hai.helium.restore.AutoFreezeScheduler;
import com.hai.helium.restore.PendingFreezeLedger;
import com.hai.helium.restore.RefreezeService;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 桌面快捷方式跳板 Activity（T9.4 / §9 / A-T08 / R08 / Q20）：
 * <ul>
 *   <li>不经 {@code AuthGate}（Q20）；"在氦中查看"进入 {@link MainActivity} 正常经 {@code AuthGate}。</li>
 *   <li>{@code onCreate} 与 {@code onNewIntent} 统一调用 {@link #handleIntent(Intent)}，按包去重。</li>
 *   <li>400ms 后显示进度卡；冷启动等待 1.5s 通道就绪。</li>
 * </ul>
 */
public final class TrampolineActivity extends Activity {

    public static final String EXTRA_PKG = "pkg";
    public static final String EXTRA_USER_ID = "user_id";
    public static final String EXTRA_TOKEN = "shortcut_token";

    private static final long PROGRESS_DELAY_MS = 400L;
    private static final Set<String> IN_FLIGHT = Collections.synchronizedSet(new HashSet<>());

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private ProgressDialog progressDialog;
    private AlertDialog failureDialog;
    private Runnable showProgressTask;
    private volatile boolean cancelled;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        cancelled = true;
        cancelProgress();
        dismissFailure();
        worker.shutdownNow();
        super.onDestroy();
    }

    private void handleIntent(Intent intent) {
        if (intent == null) {
            finishQuietly();
            return;
        }
        String pkg = intent.getStringExtra(EXTRA_PKG);
        int userId = intent.getIntExtra(EXTRA_USER_ID, UserResolver.OWNER_USER_ID);
        String token = intent.getStringExtra(EXTRA_TOKEN);
        if (pkg == null || pkg.isEmpty()) {
            finishQuietly();
            return;
        }
        startRequest(pkg, userId, token, false);
    }

    private void startRequest(String pkg, int userId, String token, boolean retry) {
        if (isFinishing() || isDestroyed() || !IN_FLIGHT.add(pkg)) {
            // 并发/重复轻触同包去重，附着等待当前任务
            return;
        }

        dismissFailure();
        scheduleProgress(pkg);
        worker.execute(() -> {
            Runnable showResult;
            try {
                showResult = processRequest(pkg, userId, token, retry);
            } finally {
                IN_FLIGHT.remove(pkg);
            }
            mainHandler.post(showResult);
        });
    }

    private Runnable processRequest(String pkg, int userId, String token, boolean retry) {
        ModuleApp app = (ModuleApp) getApplicationContext();
        ManagedStore store = app.managedStore();
        ManagedStore.Snapshot snap = store.load();
        HiddenSet hiddenSet = new ConfigStore(this, app.service()).load().hidden;
        ManagedView view = ManagedView.build(hiddenSet, snap, Collections.emptySet());
        AppStateReader stateReader = new AppStateReader(this);
        PackageState state = stateReader.read(pkg, userId, null);
        boolean installed = state.exists != PackageState.Exists.MISSING;

        ShortcutTokenManager tokenManager = ShortcutTokenManager.from(this, store);
        ChannelManager cm = app.channelManager();
        Runnable retryRequest = () -> startRequest(pkg, userId, token, true);
        return TrampolineRequest.run(retry,
                () -> tokenManager.verify(view, snap, pkg, userId, token, installed),
                () -> view.get(pkg),
                decision -> handleNonActive(pkg, decision, retryRequest),
                () -> ChannelWaiter.awaitReady(cm::probeNow, System::currentTimeMillis, Thread::sleep,
                        ChannelWaiter.COLD_START_TIMEOUT_MS),
                cm::recheckNow,
                entry -> cm.acquire(Operation.undo(
                        entry.frozenBy != null ? entry.frozenBy : FreezeMethod.DISABLE,
                        pkg, userId, entry.origEnabledRaw), entry.appliedBy, null),
                (entry, status, executor, externallyThawed) -> runThaw(
                        app, store, stateReader, entry, userId, status, executor, externallyThawed, retryRequest));
    }

    private Runnable handleNonActive(String pkg, ShortcutTokenManager.VerifyDecision decision, Runnable retry) {
        if (decision == ShortcutTokenManager.VerifyDecision.MISSING_APP) {
            new ShortcutPublisher(this).disable(pkg, getString(R.string.shortcut_disabled_missing));
        }
        boolean launched = decision == ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH
                && launchExplicit(pkg);
        return () -> {
            cancelProgress();
            if (launched) {
                finishQuietly();
            } else {
                int message = decision == ShortcutTokenManager.VerifyDecision.MISSING_APP
                        ? R.string.trampoline_missing_app : R.string.trampoline_invalid_token;
                String name = TrampolineFailure.appName(this, pkg, null);
                showFailureDialog(new TrampolineFailure.Copy(
                        R.string.thaw_failed_title, name, message, 0, 0), retry);
            }
        };
    }

    private Runnable runThaw(ModuleApp app, ManagedStore store, AppStateReader stateReader, ManagedEntry entry,
                         int userId, ChannelStatus status, PrivilegedExecutor executor,
                         boolean externallyThawed, Runnable retry) {
        String pkg = entry.packageName;
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, System::currentTimeMillis);
        FreezeEngine engine = new FreezeEngine(coord, stateReader, quarantine, System::currentTimeMillis);
        ThawAndOpen thaw = new ThawAndOpen(
                engine,
                stateReader,
                (p, u) -> resolveLaunchComponent(p),
                (p, comp, u) -> launchComponent(comp),
                System::currentTimeMillis,
                Thread::sleep);

        ThawAndOpen.Outcome outcome = thaw.execute(
                entry, userId, ThawAndOpen.Origin.SHORTCUT, executor, () -> cancelled);

        SettingsStore settings = app.settingsStore();
        if (!externallyThawed && settings.isAutoFreeze() && (outcome.status == ThawAndOpen.Status.OPENED
                || outcome.status == ThawAndOpen.Status.LAUNCH_FAILED)) {
            try {
                PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
                AutoFreezeScheduler scheduler = new AutoFreezeScheduler(
                        store, settings, ledger, System::currentTimeMillis,
                        new AutoFreezeScheduler.ServiceBridge() {
                            @Override
                            public void ensureRunning() {
                                RefreezeService.tryStart(
                                        TrampolineActivity.this,
                                        RefreezeService.buildEnsureIntent(TrampolineActivity.this));
                            }

                            @Override
                            public void scheduleRecheck(String p, long delayMs, long epoch) {
                            }

                            @Override
                            public void stopService() {
                            }
                        });
                scheduler.register(pkg,
                        outcome.status == ThawAndOpen.Status.OPENED ? "SHORTCUT_LAUNCH" : "THAWED_NOT_LAUNCHED");
            } catch (Exception ignored) {
            }
        } else if (outcome.status == ThawAndOpen.Status.TARGET_MISSING) {
            new ShortcutPublisher(this).disable(pkg, getString(R.string.shortcut_disabled_missing));
        }

        return () -> {
            cancelProgress();
            if (outcome.status == ThawAndOpen.Status.OPENED || outcome.status == ThawAndOpen.Status.CANCELLED) {
                finishQuietly();
            } else {
                String name = TrampolineFailure.appName(this, pkg, entry.label);
                showFailureDialog(TrampolineFailure.forOutcome(
                        outcome.status, outcome.thawResult == null ? null : outcome.thawResult.status,
                        status, entry.appliedBy, entry.frozenBy, name), retry);
            }
        };
    }

    private String resolveLaunchComponent(String pkg) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null || launch.getComponent() == null) {
            return null;
        }
        return launch.getComponent().flattenToString();
    }

    private boolean launchExplicit(String pkg) {
        String comp = resolveLaunchComponent(pkg);
        return comp != null && launchComponent(comp);
    }

    private boolean launchComponent(String comp) {
        ComponentName cn = ComponentName.unflattenFromString(comp);
        if (cn == null) {
            return false;
        }
        try {
            startActivity(new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void scheduleProgress(String pkg) {
        showProgressTask = () -> {
            if (!isFinishing() && !isDestroyed()) {
                progressDialog = new ProgressDialog(this);
                progressDialog.setMessage(getString(R.string.trampoline_thawing, pkg));
                progressDialog.setCancelable(true);
                progressDialog.setOnCancelListener(d -> {
                    cancelled = true;
                    finishQuietly();
                });
                progressDialog.show();
            }
        };
        mainHandler.postDelayed(showProgressTask, PROGRESS_DELAY_MS);
    }

    private void cancelProgress() {
        if (showProgressTask != null) {
            mainHandler.removeCallbacks(showProgressTask);
            showProgressTask = null;
        }
        if (progressDialog != null) {
            try {
                progressDialog.dismiss();
            } catch (Exception ignored) {
            }
            progressDialog = null;
        }
    }

    private void showFailureDialog(TrampolineFailure.Copy copy, Runnable retry) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        dismissFailure();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(copy.resolveTitle(this))
                .setMessage(copy.resolveMessage(this))
                .setOnCancelListener(d -> finishQuietly());
        for (TrampolineFailure.Button button : copy.buttons()) {
            switch (button) {
                case RETRY -> dialog.setPositiveButton(R.string.auth_retry, (d, w) -> retry.run());
                case VIEW_IN_HELIUM -> dialog.setNeutralButton(R.string.trampoline_view_in_helium, (d, w) -> {
                    Intent intent = new Intent(this, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    startActivity(intent);
                    finishQuietly();
                });
                case CANCEL -> dialog.setNegativeButton(R.string.dialog_cancel, (d, w) -> finishQuietly());
            }
        }
        failureDialog = dialog.show();
    }

    private void dismissFailure() {
        if (failureDialog != null) {
            failureDialog.dismiss();
            failureDialog = null;
        }
    }

    private void finishQuietly() {
        finish();
        overridePendingTransition(0, 0);
    }
}
