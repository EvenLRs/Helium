package com.hai.helium;

import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.UserHandle;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.github.libxposed.api.XposedInterface;

/** Retains only callbacks registered through LauncherApps by the verified desktop. */
final class LauncherChangeNotifier {
    private static final int MAX_LISTENERS = 8;
    private final Handler worker;
    private final Consumer<String> note;
    private final Supplier<Target> home;
    private final Runnable registrationChanged;
    private final Map<IBinder, Listener> listeners = new LinkedHashMap<>();
    private Method onPackageChanged;

    LauncherChangeNotifier(Handler worker, Consumer<String> note, Supplier<Target> home,
                           Runnable registrationChanged) {
        this.worker = worker;
        this.note = note;
        this.home = home;
        this.registrationChanged = registrationChanged;
    }

    void install(XposedInterface module, ClassLoader loader) {
        try {
            Class<?> callback = Class.forName("android.content.pm.IOnAppsChangedListener", false, loader);
            Class<?> owner = Class.forName("com.android.server.pm.LauncherAppsService$LauncherAppsImpl",
                    false, loader);
            onPackageChanged = callback.getMethod("onPackageChanged", UserHandle.class, String.class);
            Method add = owner.getDeclaredMethod("addOnAppsChangedListener", String.class, callback);
            Method remove = owner.getDeclaredMethod("removeOnAppsChangedListener", callback);
            module.hook(remove).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (chain.getArg(0) instanceof IInterface listener) {
                                IBinder binder = listener.asBinder();
                                int uid = Binder.getCallingUid();
                                worker.post(() -> {
                                    Listener registered = listeners.get(binder);
                                    if (registered != null && registered.uid == uid) {
                                        listeners.remove(binder);
                                    }
                                });
                            }
                        } catch (Throwable ignored) {
                            // Preserve the framework result if bookkeeping fails.
                        }
                        return result;
                    });
            module.hook(add).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            int uid = Binder.getCallingUid();
                            Target target = home.get();
                            if (chain.getArg(0) instanceof String pkg
                                    && (Config.DEFAULT_TARGET_LAUNCHER.equals(pkg)
                                            || (target != null && target.uid == uid && target.pkg.equals(pkg)))
                                    && chain.getArg(1) instanceof IInterface listener) {
                                worker.post(() -> registered(uid, pkg, listener));
                            }
                        } catch (Throwable ignored) {
                            // Preserve the framework result if bookkeeping fails.
                        }
                        return result;
                    });
            note.accept("system_server observing LauncherApps listener registrations");
        } catch (Throwable failure) {
            note.accept("desktop change callback unavailable: " + failure.getClass().getSimpleName());
        }
    }

    private void registered(int uid, String pkg, IInterface listener) {
        try {
            dropDeadListeners();
            IBinder binder = listener.asBinder();
            // Local callbacks could execute synchronously in system_server.
            if (binder == null || binder.queryLocalInterface("android.content.pm.IOnAppsChangedListener") != null
                    || !binder.isBinderAlive() || (listeners.size() >= MAX_LISTENERS
                    && !listeners.containsKey(binder))) {
                return;
            }
            listeners.put(binder, new Listener(uid, pkg, listener));
            note.accept("desktop LauncherApps listener registered uid=" + uid + " package=" + pkg);
            registrationChanged.run();
        } catch (Throwable ignored) {
            // This observer must not terminate its worker.
        }
    }

    boolean notifyChanges(Target target, UserHandle user, Set<String> packages) {
        try {
            dropDeadListeners();
            boolean delivered = false;
            boolean failed = false;
            for (Listener listener : listeners.values()) {
                if (listener.uid != target.uid || !listener.pkg.equals(target.pkg)) {
                    continue;
                }
                for (String pkg : packages) {
                    try {
                        onPackageChanged.invoke(listener.callback, user, pkg);
                        delivered = true;
                    } catch (Throwable failure) {
                        failed = true;
                    }
                }
            }
            if (delivered && !failed) {
                note.accept("desktop onPackageChanged dispatched uid=" + target.uid
                        + " count=" + packages.size());
                return true;
            }
        } catch (Throwable ignored) {
            // Callback failure leaves the previous manual refresh behavior available.
        }
        return false;
    }

    private void dropDeadListeners() {
        listeners.keySet().removeIf(binder -> !binder.isBinderAlive());
    }

    record Target(int uid, String pkg) {}
    private record Listener(int uid, String pkg, IInterface callback) {}
}
