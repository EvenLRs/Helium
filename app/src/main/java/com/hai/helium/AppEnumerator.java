package com.hai.helium;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Process;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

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
     * 包含 APK 读取，应在后台线程执行。
     */
    public static List<LaunchableApp> enumerate(Context context) {
        PackageManager packageManager = context.getPackageManager();
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);

        Map<String, ApplicationInfo> infoByPackage = new HashMap<>();
        List<LaunchableAppMerger.Entry> fromPm = new ArrayList<>();
        List<LaunchableAppMerger.Entry> fromLauncherApps = new ArrayList<>();
        try {
            List<ResolveInfo> resolved = packageManager.queryIntentActivities(launcherIntent,
                    PackageManager.MATCH_DISABLED_COMPONENTS
                            | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS);
            if (resolved != null) {
                for (ResolveInfo info : resolved) {
                    if (info == null || info.activityInfo == null) {
                        continue;
                    }
                    String pkg = info.activityInfo.packageName;
                    CharSequence label = null;
                    try {
                        label = info.loadLabel(packageManager);
                    } catch (RuntimeException ignored) {
                        // The other source may supply the label.
                    }
                    fromPm.add(new LaunchableAppMerger.Entry(pkg, info.activityInfo.name,
                            label == null ? null : label.toString()));
                    infoByPackage.putIfAbsent(pkg, info.activityInfo.applicationInfo);
                }
            }
        } catch (RuntimeException ignored) {
            // LauncherApps can still provide results when PackageManager is unavailable.
        }

        try {
            LauncherApps launcherApps = context.getSystemService(LauncherApps.class);
            List<LauncherActivityInfo> activities = launcherApps == null ? null
                    : launcherApps.getActivityList(null, Process.myUserHandle());
            if (activities != null) {
                for (LauncherActivityInfo info : activities) {
                    if (info == null || info.getComponentName() == null) {
                        continue;
                    }
                    String pkg = info.getComponentName().getPackageName();
                    CharSequence label = null;
                    try {
                        label = info.getLabel();
                    } catch (RuntimeException ignored) {
                        // Fall back to the package name if both sources lack a label.
                    }
                    fromLauncherApps.add(new LaunchableAppMerger.Entry(
                            pkg, info.getComponentName().getClassName(), label == null ? null : label.toString()));
                    infoByPackage.putIfAbsent(pkg, info.getApplicationInfo());
                }
            }
        } catch (RuntimeException ignored) {
            // Keep PackageManager results if LauncherApps is unavailable.
        }

        List<LaunchableApp> apps = new ArrayList<>();
        for (LaunchableAppMerger.Merged app : LaunchableAppMerger.merge(fromPm, fromLauncherApps)) {
            apps.add(new LaunchableApp(app.pkg, app.label, app.components, null,
                    classify(packageManager, app.pkg, infoByPackage.get(app.pkg))));
        }
        return apps;
    }

    private static AppType classify(PackageManager packageManager, String pkg, ApplicationInfo info) {
        try {
            info = packageManager.getApplicationInfo(pkg, PackageManager.GET_META_DATA);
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
        try (ZipFile apk = new ZipFile(apkPath)) {
            return apk.getEntry("META-INF/xposed/java_init.list") != null;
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
