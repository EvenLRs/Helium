package com.hai.helium;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Merges launcher activity sources without depending on Android framework classes. */
final class LaunchableAppMerger {
    private static final String SYNTHETIC_APP_DETAILS = "android.app.AppDetailsActivity";

    static final class Entry {
        final String pkg;
        final String activityName;
        final String label;
        final boolean available;

        Entry(String pkg, String activityName, String label) {
            this(pkg, activityName, label, true);
        }

        Entry(String pkg, String activityName, String label, boolean available) {
            this.pkg = pkg;
            this.activityName = activityName;
            this.label = label;
            this.available = available;
        }
    }

    static final class Merged {
        final String pkg;
        final String label;
        final List<String> components;

        Merged(String pkg, PackageActivities activities) {
            this.pkg = pkg;
            this.label = activities.label != null ? activities.label : pkg;
            this.components = new ArrayList<>(activities.components);
        }
    }

    private static final class PackageActivities {
        final LinkedHashSet<String> components = new LinkedHashSet<>();
        String label;
    }

    private LaunchableAppMerger() {
    }

    static List<Merged> merge(List<Entry> fromPm, List<Entry> fromLauncherApps) {
        Map<String, PackageActivities> byPackage = new LinkedHashMap<>();
        append(byPackage, fromPm);
        append(byPackage, fromLauncherApps);
        List<Merged> result = new ArrayList<>(byPackage.size());
        byPackage.forEach((pkg, activities) -> result.add(new Merged(pkg, activities)));
        result.sort(Comparator.comparing((Merged app) -> app.label, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(app -> app.pkg));
        return result;
    }

    private static void append(Map<String, PackageActivities> byPackage, List<Entry> entries) {
        if (entries == null) {
            return;
        }
        for (Entry entry : entries) {
            if (entry == null || entry.pkg == null || !isRealActivity(entry.activityName)) {
                continue;
            }
            PackageActivities activities = byPackage.computeIfAbsent(entry.pkg, pkg -> new PackageActivities());
            if (entry.available) {
                activities.components.add(entry.pkg + "/" + entry.activityName);
            }
            if (activities.label == null && entry.label != null && !entry.label.trim().isEmpty()) {
                activities.label = entry.label;
            }
        }
    }

    static boolean isRealActivity(String activityName) {
        return activityName != null && !SYNTHETIC_APP_DETAILS.equals(activityName);
    }
}
