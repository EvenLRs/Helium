package com.hai.helium.managed;

import android.content.Context;

import com.google.gson.stream.JsonReader;
import com.hai.helium.Config;
import com.hai.helium.R;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 受保护应用判定（T4.7 / A-T15 / Q10）。
 *
 * <p>{@link ProtectionSnapshot} 为纯数据快照；动态查询失败时标记 {@code queryFailed=true}，
 * 供 {@code MutationGuard} 在新增冻结或强行停止时保守拒绝（解冻不受影响）。
 */
public final class ProtectedPackages {

    public enum ProtectionLevel {
        HARD,
        WARN,
        NONE
    }

    /** 纯数据保护快照（可注入 JVM 单测）。 */
    public static final class ProtectionSnapshot {
        public final Set<String> hardPackages;
        public final List<String> warnPrefixes;
        public final Set<String> dynamicHardPackages;
        public final boolean queryFailed;

        public ProtectionSnapshot(Set<String> hardPackages,
                                  List<String> warnPrefixes,
                                  Set<String> dynamicHardPackages,
                                  boolean queryFailed) {
            this.hardPackages = hardPackages == null ? Collections.emptySet()
                    : Collections.unmodifiableSet(new HashSet<>(hardPackages));
            this.warnPrefixes = warnPrefixes == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(warnPrefixes));
            this.dynamicHardPackages = dynamicHardPackages == null ? Collections.emptySet()
                    : Collections.unmodifiableSet(new HashSet<>(dynamicHardPackages));
            this.queryFailed = queryFailed;
        }

        public static ProtectionSnapshot of(Set<String> dynamicHard, boolean queryFailed) {
            return new ProtectionSnapshot(DEFAULT_HARD, DEFAULT_WARN_PREFIXES, dynamicHard, queryFailed);
        }
    }

    public static final Set<String> DEFAULT_HARD = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.hai.helium",
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.shell",
            Config.DEFAULT_TARGET_LAUNCHER
    )));

    public static final List<String> DEFAULT_WARN_PREFIXES = Collections.unmodifiableList(Arrays.asList(
            "com.android.",
            "com.google.android.",
            "com.miui.",
            "com.xiaomi."
    ));

    private ProtectedPackages() {
    }

    public static ProtectionLevel classify(String pkg, boolean isSystemApp, ProtectionSnapshot snapshot) {
        if (pkg == null || pkg.isEmpty()) {
            return ProtectionLevel.HARD;
        }
        ProtectionSnapshot snap = snapshot != null
                ? snapshot
                : new ProtectionSnapshot(DEFAULT_HARD, DEFAULT_WARN_PREFIXES, Collections.emptySet(), false);
        if (snap.hardPackages.contains(pkg) || snap.dynamicHardPackages.contains(pkg)) {
            return ProtectionLevel.HARD;
        }
        if (isSystemApp) {
            return ProtectionLevel.WARN;
        }
        for (String prefix : snap.warnPrefixes) {
            if (pkg.startsWith(prefix)) {
                return ProtectionLevel.WARN;
            }
        }
        return ProtectionLevel.NONE;
    }

    /** 从 {@code res/raw/protected_packages.json} 读取静态名单与动态角色快照。 */
    public static ProtectionSnapshot loadSnapshot(Context context,
                                                  Set<String> dynamicHard,
                                                  boolean dynamicQueryFailed) {
        Set<String> hard = new HashSet<>(DEFAULT_HARD);
        List<String> warn = new ArrayList<>(DEFAULT_WARN_PREFIXES);
        if (context != null) {
            try (InputStream is = context.getResources().openRawResource(R.raw.protected_packages);
                 JsonReader reader = new JsonReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if ("hardProtected".equals(name)) {
                        hard.clear();
                        reader.beginArray();
                        while (reader.hasNext()) {
                            hard.add(reader.nextString());
                        }
                        reader.endArray();
                    } else if ("warnPrefixes".equals(name)) {
                        warn.clear();
                        reader.beginArray();
                        while (reader.hasNext()) {
                            warn.add(reader.nextString());
                        }
                        reader.endArray();
                    } else {
                        reader.skipValue();
                    }
                }
                reader.endObject();
            } catch (Throwable ignored) {
            }
        }
        return new ProtectionSnapshot(hard, warn, dynamicHard, dynamicQueryFailed);
    }
}
