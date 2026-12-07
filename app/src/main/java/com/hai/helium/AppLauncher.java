package com.hai.helium;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import java.util.function.Predicate;
import java.util.function.Supplier;

/** Opens an explicit launcher activity independently of its visibility on the desktop. */
public final class AppLauncher {
    private AppLauncher() {
    }

    public static String resolve(Context context, String pkg) {
        return AppEnumerator.resolveLaunchComponent(context, pkg);
    }

    /** Returns false when neither the snapshot nor a fresh query provides an entry. */
    public static boolean open(Context context, String pkg, String cachedComponent) {
        return open(cachedComponent, () -> resolve(context, pkg),
                component -> start(context, component));
    }

    static boolean open(String cachedComponent, Supplier<String> resolve, Predicate<String> start) {
        String first = cachedComponent != null ? cachedComponent : resolve.get();
        if (first == null) {
            return false;
        }
        try {
            if (start.test(first)) {
                return true;
            }
        } catch (ActivityNotFoundException | SecurityException ignored) {
            // A dynamic icon change can invalidate the alias between resolution and startup.
        }
        String current = resolve.get();
        return current != null && start.test(current);
    }

    public static boolean start(Context context, String component) {
        ComponentName name = ComponentName.unflattenFromString(component);
        if (name == null) {
            return false;
        }
        context.startActivity(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return true;
    }
}
