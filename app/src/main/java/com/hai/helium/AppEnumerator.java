package com.hai.helium;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;

/**
 * 枚举具备启动入口的应用（包 + 明确 component）。
 *
 * <p>依赖 Android 框架，不参与纯逻辑单测。
 */
public final class AppEnumerator {

    /** 现代模块入口检测结果，键为 APK 路径、修改时间和长度。 */
    private static final Map<String, Boolean> MODULE_ENTRY_CACHE = new ConcurrentHashMap<>();

    private AppEnumerator() {
    }

    /**
     * 枚举所有带 {@code CATEGORY_LAUNCHER} 入口的应用。
     * 包含 APK 读取，应在后台线程执行。
     */
    public static List<LaunchableApp> enumerate(Context context) {
        Map<String, ApplicationInfo> infoByPackage = new HashMap<>();
        List<LaunchableApp> apps = new ArrayList<>();
        for (LaunchableAppMerger.Merged app : query(context, null, infoByPackage)) {
            apps.add(new LaunchableApp(app.pkg, app.label, app.components, null,
                    classify(context.getPackageManager(), app.pkg, infoByPackage.get(app.pkg))));
        }
        return apps;
    }

    /**
     * 仅查询指定包（首页冷启动用）：不扫描全部应用、不读 meta-data、不打开 APK。
     * 返回项不带启动组件，点击时实时解析。未安装的包不在结果中。
     */
    public static List<LaunchableApp> enumeratePackages(Context context, Set<String> packages) {
        if (packages == null || packages.isEmpty()) {
            return Collections.emptyList();
        }
        PackageManager pm = context.getPackageManager();
        List<LaunchableApp> apps = new ArrayList<>(packages.size());
        for (String pkg : packages) {
            try {
                ApplicationInfo info = pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES);
                if (info == null || (info.flags & ApplicationInfo.FLAG_INSTALLED) == 0) {
                    continue;
                }
                CharSequence label = pm.getApplicationLabel(info);
                apps.add(new LaunchableApp(pkg, label == null ? pkg : label.toString(),
                        Collections.<String>emptyList(), null,
                        AppType.classify((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0,
                                (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0, false, false)));
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                // 已卸载或不可查询。
            }
        }
        return apps;
    }

    static String resolveLaunchComponent(Context context, String pkg) {
        List<LaunchableAppMerger.Merged> matches = query(context, pkg, null);
        return matches.isEmpty() ? null : LaunchEntryResolver.choose(matches.get(0).components, null);
    }

    private static List<LaunchableAppMerger.Merged> query(Context context, String pkg,
                                                          Map<String, ApplicationInfo> inventory) {
        PackageManager pm = context.getPackageManager();
        List<LaunchableAppMerger.Entry> fromPm = new ArrayList<>();
        List<LaunchableAppMerger.Entry> fromLauncherApps = new ArrayList<>();
        if (inventory != null) {
            // A hidden app is still installed. Retain those rows without advertising their entries.
            int flags = PackageManager.MATCH_DISABLED_COMPONENTS
                    | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                    | PackageManager.MATCH_UNINSTALLED_PACKAGES;
            for (ResolveInfo resolved : queryPm(pm, pkg, flags)) {
                ActivityInfo activity = resolved == null ? null : resolved.activityInfo;
                if (activity == null || activity.applicationInfo == null
                        || (activity.applicationInfo.flags & ApplicationInfo.FLAG_INSTALLED) == 0) {
                    continue;
                }
                fromPm.add(new LaunchableAppMerger.Entry(activity.packageName, activity.name,
                        pmLabel(pm, resolved), false));
                inventory.putIfAbsent(activity.packageName, activity.applicationInfo);
            }
        }

        // Let Android apply the package setting, component override and manifest defaults.
        // ActivityInfo.enabled itself can still hold the manifest value.
        Set<String> availablePm = new HashSet<>();
        for (ResolveInfo resolved : queryPm(pm, pkg, 0)) {
            ActivityInfo activity = resolved == null ? null : resolved.activityInfo;
            if (!canStart(context, activity) || (pkg != null && !pkg.equals(activity.packageName))) {
                continue;
            }
            fromPm.add(new LaunchableAppMerger.Entry(activity.packageName, activity.name,
                    inventory == null ? null : pmLabel(pm, resolved)));
            availablePm.add(activity.packageName + "/" + activity.name);
            if (inventory != null) {
                inventory.putIfAbsent(activity.packageName, activity.applicationInfo);
            }
        }

        try {
            LauncherApps launcherApps = context.getSystemService(LauncherApps.class);
            List<LauncherActivityInfo> activities = launcherApps == null ? null
                    : launcherApps.getActivityList(pkg, Process.myUserHandle());
            if (activities != null) {
                for (LauncherActivityInfo info : activities) {
                    ComponentName component = info == null ? null : info.getComponentName();
                    if (component == null || !LaunchableAppMerger.isRealActivity(component.getClassName())
                            || (pkg != null && !pkg.equals(component.getPackageName()))) {
                        continue;
                    }
                    boolean available = availablePm.contains(component.flattenToString())
                            || canStartLauncherActivity(context, pm, component);
                    if (available || inventory != null) {
                        fromLauncherApps.add(new LaunchableAppMerger.Entry(component.getPackageName(),
                                component.getClassName(), inventory == null ? null : launcherLabel(info), available));
                    }
                    if (inventory != null) {
                        inventory.putIfAbsent(component.getPackageName(), info.getApplicationInfo());
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Keep PackageManager results if LauncherApps is unavailable.
        }

        return LaunchableAppMerger.merge(fromPm, fromLauncherApps);
    }

    private static List<ResolveInfo> queryPm(PackageManager pm, String pkg, int flags) {
        try {
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg);
            List<ResolveInfo> resolved = pm.queryIntentActivities(launcher, flags);
            return resolved == null ? Collections.emptyList() : resolved;
        } catch (RuntimeException ignored) {
            return Collections.emptyList();
        }
    }

    private static boolean canStartLauncherActivity(Context context, PackageManager pm, ComponentName component) {
        try {
            return canStart(context, pm.getActivityInfo(component, 0));
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return false;
        }
    }

    private static boolean canStart(Context context, ActivityInfo activity) {
        return activity != null && activity.applicationInfo != null
                && LaunchableAppMerger.isRealActivity(activity.name)
                && (activity.applicationInfo.flags & ApplicationInfo.FLAG_SUSPENDED) == 0
                && (context.getPackageName().equals(activity.packageName)
                    || (activity.exported && (activity.permission == null
                        || context.checkSelfPermission(activity.permission) == PackageManager.PERMISSION_GRANTED)));
    }

    private static String pmLabel(PackageManager pm, ResolveInfo resolved) {
        try {
            CharSequence label = resolved.loadLabel(pm);
            return label == null ? null : label.toString();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String launcherLabel(LauncherActivityInfo activity) {
        try {
            CharSequence label = activity.getLabel();
            return label == null ? null : label.toString();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static AppType classify(PackageManager packageManager, String pkg, ApplicationInfo info) {
        try {
            info = packageManager.getApplicationInfo(pkg,
                    PackageManager.GET_META_DATA | PackageManager.MATCH_UNINSTALLED_PACKAGES);
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            // 应用可能已被移除。仍可使用枚举时取得的标志和 APK 路径。
        }
        if (info == null) {
            return AppType.USER;
        }
        boolean legacyModule = info.metaData != null && info.metaData.containsKey("xposedmodule");
        boolean modernModule = !legacyModule && hasModernModuleEntry(info.sourceDir);
        return AppType.classify(
                (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0,
                (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                legacyModule,
                modernModule);
    }

    private static boolean hasModernModuleEntry(String apkPath) {
        if (apkPath == null) {
            return false;
        }
        File file = new File(apkPath);
        String key = apkPath + ":" + file.lastModified() + ":" + file.length();
        Boolean cached = MODULE_ENTRY_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try (ZipFile apk = new ZipFile(apkPath)) {
            boolean found = apk.getEntry("META-INF/xposed/java_init.list") != null;
            MODULE_ENTRY_CACHE.put(key, found);
            return found;
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    /**
     * 解析当前 HOME（桌面）包名，用于保护桌面入口。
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

    public static Set<String> protectedPackages(Context context) {
        String home = Config.normalize(currentHomePackage(context));
        return home == null ? Collections.emptySet() : Collections.singleton(home);
    }
}
