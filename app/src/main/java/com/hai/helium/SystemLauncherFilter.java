package com.hai.helium;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.XposedInterface;

/** Filters the two launch-activity endpoints observed on the Rust launcher. */
final class SystemLauncherFilter {
    private static final String TAG = "Helium";
    // Framework remote preferences requested by system_server belong to user 0.
    private static final int CONFIG_USER = 0;
    private static final long NOTIFY_DELAY_MS = 300;
    private static final long REFRESH_MS = 2_000;
    private static final long MAX_SNAPSHOT_AGE_MS = 5_000;

    private final XposedInterface module;
    private final Handler worker;
    private final LauncherChangeNotifier notifier;
    private final Runnable dispatchChanges = this::dispatchChanges;
    private volatile LauncherChangeNotifier.Target currentHome;
    private Set<String> latestConfig;
    private Set<String> notifiedConfig;
    private long latestGeneration;
    private final Object snapshotLock = new Object();
    private final SharedPreferences.OnSharedPreferenceChangeListener preferencesListener =
            this::onPreferencesChanged;
    private volatile Snapshot snapshot;
    private long configGeneration;
    private SharedPreferences preferences;
    private Context systemContext;
    private Method currentUser;
    private Method sliceList;
    private Constructor<?> newSlice;
    private Method launcherComponent;
    private Integer lastCount;

    SystemLauncherFilter(XposedInterface module) {
        this.module = module;
        HandlerThread thread = new HandlerThread("HeliumFilter", Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        worker = new Handler(thread.getLooper());
        notifier = new LauncherChangeNotifier(worker, this::note, () -> currentHome,
                this::scheduleChanges);
    }

    void install(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> slice = Class.forName("android.content.pm.ParceledListSlice", false, loader);
        sliceList = slice.getMethod("getList");
        newSlice = slice.getConstructor(List.class);
        currentUser = ActivityManager.class.getMethod("getCurrentUser");

        watch(loader, new Endpoint("com.android.server.pm.IPackageManagerBase", "queryIntentActivities",
                true, Intent.class, String.class, long.class, int.class));
        try {
            Class<?> item = Class.forName("android.content.pm.LauncherActivityInfoInternal", false, loader);
            launcherComponent = item.getMethod("getComponentName");
            watch(loader, new Endpoint("com.android.server.pm.LauncherAppsService$LauncherAppsImpl",
                    "getLauncherActivities", false, String.class, String.class, UserHandle.class));
        } catch (Throwable failure) {
            note("LauncherApps filter unavailable: " + failure.getClass().getSimpleName());
        }
        notifier.install(module, loader);
        worker.post(this::refreshPeriodically);
    }

    private void watch(ClassLoader loader, Endpoint endpoint) {
        try {
            Class<?> owner = Class.forName(endpoint.owner, false, loader);
            Method method = owner.getDeclaredMethod(endpoint.name, endpoint.parameters);
            if (method.getReturnType() != newSlice.getDeclaringClass()) {
                note("unexpected return type for " + endpoint.name);
                return;
            }
            module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> filter(chain, endpoint));
            note("system_server filtering " + endpoint.name);
        } catch (Throwable failure) {
            note("system_server filter unavailable for " + endpoint.name + ": "
                    + failure.getClass().getSimpleName());
        }
    }

    private Object filter(XposedInterface.Chain chain, Endpoint endpoint) throws Throwable {
        Object original = chain.proceed();
        try {
            Snapshot active = snapshot;
            if (original == null || active == null || active.decision == null
                    || SystemClock.elapsedRealtime() > active.validUntil) {
                return original;
            }
            int uid = Binder.getCallingUid();
            if (!HomeCaller.matches(uid, active.homeUid, CONFIG_USER, endpoint.requestedUser(chain))) {
                return original;
            }
            if (!endpoint.packageManager && !active.homePackage.equals(chain.getArg(0))) {
                return original;
            }
            Object replacement = filterSlice(original, endpoint, active, uid);
            return snapshot == active ? replacement : original;
        } catch (Throwable ignored) {
            // Preserve the original response on any failure in module code.
            return original;
        }
    }

    private Object filterSlice(Object original, Endpoint endpoint, Snapshot active, int uid)
            throws ReflectiveOperationException {
        if (!(sliceList.invoke(original) instanceof List<?> entries)) {
            return original;
        }
        List<Object> kept = new ArrayList<>(entries.size());
        for (Object entry : entries) {
            String pkg;
            if (endpoint.packageManager && entry instanceof ResolveInfo info && info.activityInfo != null) {
                pkg = info.activityInfo.packageName;
            } else if (!endpoint.packageManager
                    && launcherComponent.invoke(entry) instanceof ComponentName component) {
                pkg = component.getPackageName();
            } else {
                return original;
            }
            if (pkg == null) {
                return original;
            }
            if (active.decision.decide(pkg) == FilterDecision.Result.KEEP) {
                kept.add(entry);
            }
        }
        if (kept.size() == entries.size()) {
            return original;
        }
        Object replacement = newSlice.newInstance(kept);
        long time = SystemClock.elapsedRealtime();
        long lastLog = endpoint.lastLog.get();
        if (time - lastLog >= 1_000 && endpoint.lastLog.compareAndSet(lastLog, time)) {
            int before = entries.size();
            int after = kept.size();
            worker.post(() -> note("filtered " + endpoint.name + " uid=" + uid
                    + " package=" + active.homePackage + " count=" + before + " → " + after));
        }
        return replacement;
    }

    private void refreshPeriodically() {
        refresh();
        worker.postDelayed(this::refreshPeriodically, REFRESH_MS);
    }

    private void onPreferencesChanged(SharedPreferences source, String key) {
        if (key == null || Config.KEY_HIDDEN_PACKAGES.equals(key)) {
            synchronized (snapshotLock) {
                configGeneration++;
                snapshot = null;
            }
            worker.post(this::refresh);
        }
    }

    private void refresh() {
        long generation;
        synchronized (snapshotLock) {
            generation = configGeneration;
        }
        try {
            if (preferences == null) {
                SharedPreferences source = module.getRemotePreferences(Config.PREFS_GROUP);
                source.registerOnSharedPreferenceChangeListener(preferencesListener);
                preferences = source;
            }
            String raw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            if (raw == null) {
                throw new IllegalStateException("Invalid hidden configuration");
            }
            HiddenSet hidden = new HiddenSet(Config.deserialize(raw));
            LauncherChangeNotifier.Target target = resolveHome();
            Snapshot next = target == null || hidden.isEmpty() ? null : snapshotFor(target, hidden);
            synchronized (snapshotLock) {
                if (generation != configGeneration) {
                    return;
                }
                snapshot = next;
                currentHome = target;
            }
            Set<String> saved = hidden.snapshot();
            latestGeneration = generation;
            if (!saved.equals(latestConfig)) {
                latestConfig = saved;
                if (notifiedConfig == null) {
                    notifiedConfig = saved;
                }
                scheduleChanges();
            } else if (target != null && !saved.equals(notifiedConfig)
                    && !worker.hasCallbacks(dispatchChanges)) {
                scheduleChanges();
            }
            if (lastCount == null || lastCount != hidden.size()) {
                lastCount = hidden.size();
                note("system_server remote preferences count=" + lastCount);
            }
        } catch (Throwable failure) {
            snapshot = null;
            currentHome = null;
            latestConfig = null;
            if (lastCount != null) {
                note("system_server snapshot unavailable: " + failure.getClass().getSimpleName());
                lastCount = null;
            }
            if (preferences != null) {
                try {
                    preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener);
                } catch (Throwable ignored) {
                    // Retry with a fresh framework handle next cycle.
                }
                preferences = null;
            }
        }
    }

    private void scheduleChanges() {
        if (latestConfig == null || latestConfig.equals(notifiedConfig)) {
            worker.removeCallbacks(dispatchChanges);
            return;
        }
        worker.removeCallbacks(dispatchChanges);
        worker.postDelayed(dispatchChanges, NOTIFY_DELAY_MS);
    }

    private void dispatchChanges() {
        try {
            synchronized (snapshotLock) {
                if (latestGeneration != configGeneration) {
                    return;
                }
            }
            if (currentHome == null || latestConfig == null || notifiedConfig == null) {
                return;
            }
            Set<String> changes = RefreshDelta.between(notifiedConfig, latestConfig);
            changes.remove(currentHome.pkg());
            changes.remove(Config.DEFAULT_TARGET_LAUNCHER);
            if (changes.isEmpty() || notifier.notifyChanges(currentHome, Process.myUserHandle(), changes)) {
                notifiedConfig = latestConfig;
            }
        } catch (Throwable failure) {
            note("desktop notification failed: " + failure.getClass().getSimpleName());
        }
    }

    private LauncherChangeNotifier.Target resolveHome() throws ReflectiveOperationException {
        if (!Integer.valueOf(CONFIG_USER).equals(currentUser.invoke(null))) {
            return null;
        }
        if (systemContext == null) {
            Class<?> threadClass = Class.forName("android.app.ActivityThread");
            Object thread = threadClass.getMethod("currentActivityThread").invoke(null);
            systemContext = (Context) threadClass.getMethod("getSystemContext").invoke(thread);
        }
        PackageManager packages = systemContext.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo resolved = packages.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
        if (resolved == null || resolved.activityInfo == null || resolved.activityInfo.applicationInfo == null) {
            return null;
        }
        int uid = resolved.activityInfo.applicationInfo.uid;
        if (!Process.isApplicationUid(uid) || !Process.myUserHandle().equals(UserHandle.getUserHandleForUid(uid))) {
            return null;
        }
        String home = HomeCaller.resolve(packages.getPackagesForUid(uid), resolved.activityInfo.packageName);
        return home == null ? null : new LauncherChangeNotifier.Target(uid, home);
    }

    private Snapshot snapshotFor(LauncherChangeNotifier.Target target, HiddenSet hidden) {
        String home = target.pkg();
        Set<String> protectedPackages = home.equals(Config.DEFAULT_TARGET_LAUNCHER) ? Set.of(home)
                : Set.of(home, Config.DEFAULT_TARGET_LAUNCHER);
        return new Snapshot(target.uid(), home, new FilterDecision(hidden, protectedPackages),
                SystemClock.elapsedRealtime() + MAX_SNAPSHOT_AGE_MS);
    }

    private void note(String message) {
        try {
            Log.i(TAG, message);
            module.log(Log.INFO, TAG, message);
        } catch (Throwable ignored) {
            // Diagnostics must not interfere with the host.
        }
    }

    private record Snapshot(int homeUid, String homePackage, FilterDecision decision, long validUntil) {}

    private static final class Endpoint {
        final String owner;
        final String name;
        final boolean packageManager;
        final Class<?>[] parameters;
        final AtomicLong lastLog = new AtomicLong();

        Endpoint(String owner, String name, boolean packageManager, Class<?>... parameters) {
            this.owner = owner;
            this.name = name;
            this.packageManager = packageManager;
            this.parameters = parameters;
        }

        Integer requestedUser(XposedInterface.Chain chain) {
            if (!packageManager) {
                return Process.myUserHandle().equals(chain.getArg(2)) ? CONFIG_USER : null;
            }
            if (!(chain.getArg(0) instanceof Intent intent) || intent.getSelector() != null
                    || !Intent.ACTION_MAIN.equals(intent.getAction())
                    || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
                return null;
            }
            return chain.getArg(3) instanceof Integer user ? user : null;
        }
    }
}
