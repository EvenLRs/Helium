package com.hideappicon;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import io.github.libxposed.service.XposedService;

/**
 * 配置读写。
 *
 * <p><b>真相源</b>：框架侧的 remote preferences。App 侧通过
 * {@link XposedService#getRemotePreferences(String)} 访问（{@code service:102.0.0} 的实现）。
 *
 * <p><b>本地镜像</b>：仅用于"框架未连接时还能把上次已知状态显示出来"，
 * 与"已同步到框架"是两种不同状态，界面上必须区分展示，不得把镜像当作已生效。
 *
 * <p><b>写入语义</b>：先写框架，成功才更新镜像；失败则尝试把框架侧快照回滚到旧值，
 * 并把失败原因原样返回给界面，由界面回滚 UI。
 */
public final class ConfigStore {

    private static final String TAG = "HideAppIcon";

    /** 一次配置快照。 */
    public static final class Snapshot {
        public final HiddenSet hidden;
        /** true 表示来自框架（真相源）；false 表示仅为本地镜像。 */
        public final boolean synced;
        /** true 表示最近一次读取/写入出现过异常。 */
        public final boolean degraded;

        Snapshot(HiddenSet hidden, boolean synced, boolean degraded) {
            this.hidden = hidden;
            this.synced = synced;
            this.degraded = degraded;
        }
    }

    private final Context context;
    private final XposedService service;

    public ConfigStore(Context context, XposedService service) {
        this.context = context.getApplicationContext();
        this.service = service;
    }

    /** 框架是否已连接（可读写远程配置）。 */
    public boolean isConnected() {
        return service != null;
    }

    /**
     * 读取当前配置。
     *
     * <p>框架已连接时以框架为准；否则退回本地镜像并标记 {@code synced=false}。
     */
    public Snapshot load() {
        if (service != null) {
            try {
                SharedPreferences preferences = service.getRemotePreferences(Config.PREFS_GROUP);
                if (preferences != null) {
                    String raw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
                    HiddenSet hidden = new HiddenSet(Config.deserialize(raw));
                    writeMirror(Config.serialize(hidden.snapshot()));
                    return new Snapshot(hidden, true, false);
                }
                return new Snapshot(new HiddenSet(), true, true);
            } catch (Throwable failure) {
                Log.w(TAG, "读取框架配置失败: " + failure);
                return new Snapshot(readMirror(), false, true);
            }
        }
        return new Snapshot(readMirror(), false, false);
    }

    /**
     * 保存配置。
     *
     * @param hidden 目标集合
     * @return null 表示成功；否则为可直接展示给用户的失败原因
     */
    @SuppressLint("ApplySharedPref")
    public String save(HiddenSet hidden) {
        if (service == null) {
            return "框架未连接：设置未保存，桌面不会发生任何变化。";
        }
        String previousRaw;
        try {
            SharedPreferences preferences = service.getRemotePreferences(Config.PREFS_GROUP);
            if (preferences == null) {
                return "框架未连接：设置未保存，桌面不会发生任何变化。";
            }
            previousRaw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            String nextRaw = Config.serialize(hidden.snapshot());

            SharedPreferences.Editor editor = preferences.edit();
            editor.putString(Config.KEY_HIDDEN_PACKAGES, nextRaw);
            editor.putInt(Config.KEY_SCHEMA_VERSION, Config.SCHEMA_VERSION);
            // 刻意使用 commit()：需要同步结果来判断是否写入成功，界面据此回滚。
            if (editor.commit()) {
                writeMirror(nextRaw);
                return null;
            }

            // 写入失败：App 侧快照已在 commit() 内部被改动，这里写回旧值把它复位。
            rollback(preferences, previousRaw);
            return "保存失败：框架拒绝了本次写入，已回滚，桌面不会发生变化。";
        } catch (Throwable failure) {
            Log.w(TAG, "保存配置异常: " + failure);
            return "保存失败：" + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : " " + failure.getMessage());
        }
    }

    // 这里必须用 commit()：只有同步写入才能拿到成功/失败结果，
    // 界面要据此决定是否回滚。远程配置的实现也只提供同步语义。
    @SuppressLint("ApplySharedPref")
    private void rollback(SharedPreferences preferences, String previousRaw) {
        try {
            SharedPreferences.Editor editor = preferences.edit();
            editor.putString(Config.KEY_HIDDEN_PACKAGES, previousRaw == null ? "" : previousRaw);
            editor.commit();
        } catch (Throwable failure) {
            Log.w(TAG, "回滚失败: " + failure);
        }
    }

    private SharedPreferences mirrorPreferences() {
        return context.getSharedPreferences(Config.LOCAL_MIRROR_PREFS, Context.MODE_PRIVATE);
    }

    private HiddenSet readMirror() {
        try {
            String raw = mirrorPreferences().getString(Config.KEY_HIDDEN_PACKAGES, "");
            return new HiddenSet(Config.deserialize(raw));
        } catch (Throwable failure) {
            Log.w(TAG, "读取本地镜像失败: " + failure);
            return new HiddenSet();
        }
    }

    private void writeMirror(String raw) {
        try {
            mirrorPreferences().edit().putString(Config.KEY_HIDDEN_PACKAGES, raw).apply();
        } catch (Throwable failure) {
            // 镜像只是展示用，写失败不影响主流程。
            Log.w(TAG, "写入本地镜像失败: " + failure);
        }
    }
}
