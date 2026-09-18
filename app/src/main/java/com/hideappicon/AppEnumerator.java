package com.hideappicon;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 枚举具备启动入口的应用（包 + 明确 component）。
 *
 * <p>依赖 Android 框架，不参与纯逻辑单测。
 */
public final class AppEnumerator {

    private AppEnumerator() {
    }

    /**
     * 枚举所有带 {@code CATEGORY_LAUNCHER} 入口的应用。
     *
     * <p>模块自身被排除（自身保护）。
     */
    public static List<LaunchableApp> enumerate(Context context, String selfPackage) {
        PackageManager packageManager = context.getPackageManager();
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);

        List<ResolveInfo> resolved;
        try {
            resolved = packageManager.queryIntentActivities(launcherIntent, 0);
        } catch (Throwable failure) {
            return new ArrayList<>();
        }
        if (resolved == null) {
            return new ArrayList<>();
        }

        Map<String, List<String>> componentsByPackage = new LinkedHashMap<>();
        Map<String, String> labelByPackage = new HashMap<>();
        Map<String, Boolean> systemByPackage = new HashMap<>();

        for (ResolveInfo info : resolved) {
            if (info == null || info.activityInfo == null) {
                continue;
            }
            String pkg = info.activityInfo.packageName;
            if (pkg == null || pkg.equals(selfPackage)) {
                continue;
            }
            String component = pkg + "/" + info.activityInfo.name;

            List<String> components = componentsByPackage.get(pkg);
            if (components == null) {
                components = new ArrayList<>();
                componentsByPackage.put(pkg, components);
            }
            if (!components.contains(component)) {
                components.add(component);
            }

            CharSequence label;
            try {
                label = info.loadLabel(packageManager);
            } catch (Throwable failure) {
                label = null;
            }
            labelByPackage.put(pkg, label == null ? pkg : label.toString());

            ApplicationInfo appInfo = info.activityInfo.applicationInfo;
            systemByPackage.put(pkg,
                    appInfo != null && (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
        }

        List<LaunchableApp> apps = new ArrayList<>(componentsByPackage.size());
        for (Map.Entry<String, List<String>> entry : componentsByPackage.entrySet()) {
            String pkg = entry.getKey();
            apps.add(new LaunchableApp(
                    pkg,
                    labelByPackage.get(pkg),
                    entry.getValue(),
                    null,
                    Boolean.TRUE.equals(systemByPackage.get(pkg))
            ));
        }

        Collections.sort(apps, new Comparator<LaunchableApp>() {
            @Override
            public int compare(LaunchableApp left, LaunchableApp right) {
                int byLabel = left.label.compareToIgnoreCase(right.label);
                return byLabel != 0 ? byLabel : left.packageName.compareTo(right.packageName);
            }
        });
        return apps;
    }

    /**
     * 解析当前 HOME（桌面）包名，用于自身保护。
     *
     * @return HOME 包名；解析失败返回 null
     */
    public static String currentHomePackage(Context context) {
        try {
            PackageManager packageManager = context.getPackageManager();
            Intent homeIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo resolved = packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
            if (resolved != null && resolved.activityInfo != null) {
                return resolved.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
            // 解析失败不致命：返回 null，调用方仅少一层保护。
        }
        return null;
    }

    /**
     * 组装受保护包集合：模块自身 + 当前 HOME。
     */
    public static Set<String> protectedPackages(Context context, String selfPackage) {
        Set<String> protectedSet = new HashSet<>();
        String self = Config.normalize(selfPackage);
        if (self != null) {
            protectedSet.add(self);
        }
        String home = Config.normalize(currentHomePackage(context));
        if (home != null) {
            protectedSet.add(home);
        }
        return protectedSet;
    }
}
