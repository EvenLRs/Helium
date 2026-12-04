package com.hai.helium;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

        List<ResolveInfo> resolved;
        try {
            resolved = packageManager.queryIntentActivities(launcherIntent,
                    PackageManager.MATCH_DISABLED_COMPONENTS);
        } catch (Throwable failure) {
            return new ArrayList<>();
        }
        if (resolved == null) {
            return new ArrayList<>();
        }

        Map<String, List<String>> componentsByPackage = new LinkedHashMap<>();
        Map<String, String> labelByPackage = new HashMap<>();
        Map<String, ApplicationInfo> infoByPackage = new HashMap<>();

        for (ResolveInfo info : resolved) {
            if (info == null || info.activityInfo == null) {
                continue;
            }
            String pkg = info.activityInfo.packageName;
            if (pkg == null || info.activityInfo.name == null) {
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

            infoByPackage.put(pkg, info.activityInfo.applicationInfo);
        }

        List<LaunchableApp> apps = new ArrayList<>(componentsByPackage.size());
        for (Map.Entry<String, List<String>> entry : componentsByPackage.entrySet()) {
            String pkg = entry.getKey();
            apps.add(new LaunchableApp(
                    pkg,
                    labelByPackage.get(pkg),
                    entry.getValue(),
                    null,
                    classify(packageManager, pkg, infoByPackage.get(pkg))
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
