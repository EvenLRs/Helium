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
 * <p><b>本地镜像</b>：仅用于"框架未连接 / 读取失败时还能把上次已知状态显示出来"，
 * 与"已同步到框架"是两种不同状态；镜像<b>永远</b>不是同步证据，
 * 界面必须按 {@link Snapshot#synced} 区分展示。
 *
 * <p><b>写入语义（结构化结果）</b>：保存有四种互斥状态，
 * 界面必须按状态呈现，不得把任何失败状态说成"已回滚 / 已生效"：
 * <ul>
 *   <li>{@link SaveStatus#SUCCESS}：框架 commit() 成功；</li>
 *   <li>{@link SaveStatus#FAILED_COMPENSATED}：写入失败，且已把框架侧快照
 *       恢复为修改前的值并读回校验；</li>
 *   <li>{@link SaveStatus#UNKNOWN_STATE}：写入失败且<b>无法确认</b>恢复结果——
 *       桌面后续行为未知，界面必须呈现"状态未知"，不得伪装已恢复；</li>
 *   <li>{@link SaveStatus#NOT_CONNECTED}：未发生任何写入。</li>
 * </ul>
 *
 * <p>补偿是否成功以<b>框架侧恢复写入的 commit() 结果 + 恢复后读回值</b>为准；
 * 本地镜像的回读<b>不</b>作为远程确认。
 */
public final class ConfigStore {

    private static final String TAG = "HideAppIcon";

    /** 保存结果状态。 */
    public enum SaveStatus {
        /** 未连接框架，未发生任何写入。 */
        NOT_CONNECTED,
        /** 框架写入成功。 */
        SUCCESS,
        /** 写入失败，但已恢复为修改前的值（补偿成功）。 */
        FAILED_COMPENSATED,
        /** 写入失败且无法确认恢复结果；框架侧状态未知。 */
        UNKNOWN_STATE
    }

    /** 一次保存的结构化结果。 */
    public static final class SaveResult {
        public final SaveStatus status;
        /** 可直接展示给用户的结果说明；SUCCESS 时为 null。 */
        public final String message;

        SaveResult(SaveStatus status, String message) {
            this.status = status;
            this.message = message;
        }

        public boolean isApplied() {
            return status == SaveStatus.SUCCESS;
        }
    }

    /** 一次配置快照。 */
    public static final class Snapshot {
        public final HiddenSet hidden;
        /** true 表示来自框架（真相源）；false 表示仅为本地镜像 / 未知。 */
        public final boolean synced;
        /** true 表示最近一次读取出现过异常或结果不可确认。 */
        public final boolean degraded;

        Snapshot(HiddenSet hidden, boolean synced, boolean degraded) {
            this.hidden = hidden;
            this.synced = synced;
            this.degraded = degraded;
        }
    }

    /** 框架 remote preferences 的可注入来源（测试用假实现替换）。 */
    interface RemoteSource {
        /**
         * 打开框架 remote preferences。
         *
         * @return null 表示框架声明不可用；抛异常表示访问失败
         */
        SharedPreferences open() throws Exception;
    }

    private final RemoteSource remoteSource;
    private final SharedPreferences mirror;

    /** 真实构造：App 侧通过框架服务访问。 */
    public ConfigStore(Context context, XposedService service) {
        this(() -> service == null ? null : service.getRemotePreferences(Config.PREFS_GROUP),
                context.getApplicationContext()
                        .getSharedPreferences(Config.LOCAL_MIRROR_PREFS, Context.MODE_PRIVATE));
    }

    /** 测试构造：注入 remote 来源与镜像 prefs。 */
    ConfigStore(RemoteSource remoteSource, SharedPreferences mirror) {
        this.remoteSource = remoteSource;
        this.mirror = mirror;
    }

    /**
     * 读取当前配置。
     *
     * <p>框架读取成功 → 以框架为准（{@code synced=true}，{@code degraded=false}），
     * 并刷新本地镜像；框架侧读取异常 → 本地镜像 +
     * {@code synced=false} + {@code degraded=true}（失败状态<b>不得</b>伪装成已同步）；
     * 未连接框架（来源返回 null）→ 本地镜像 + {@code synced=false}、
     * {@code degraded=false}（正常降级）。
     * <b>重新连接后一次成功的框架读取即恢复同步状态</b>（degraded 随之清除）。
     */
    public Snapshot load() {
        SharedPreferences preferences;
        try {
            preferences = remoteSource.open();
        } catch (Throwable failure) {
            Log.w(TAG, "打开框架配置失败: " + failure);
            return mirrorSnapshot(true);
        }
        if (preferences == null) {
            // 框架声明不可用（等价于未连接）：这<b>不是</b>权威的"空配置"，
            // 也不是读取异常，按正常降级处理。
            return mirrorSnapshot(false);
        }
        try {
            String raw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            HiddenSet hidden = new HiddenSet(Config.deserialize(raw));
            writeMirror(Config.serialize(hidden.snapshot()));
            return new Snapshot(hidden, true, false);
        } catch (Throwable failure) {
            Log.w(TAG, "读取框架配置失败: " + failure);
            return mirrorSnapshot(true);
        }
    }

    /**
     * 保存配置。
     *
     * @param hidden 目标集合
     * @return 结构化结果；{@link SaveResult#isApplied()} 为 true 才代表框架写入成功。
     *         界面必须按 {@link SaveResult#status} 决定回滚 UI 与提示文案。
     */
    @SuppressLint("ApplySharedPref")
    public SaveResult save(HiddenSet hidden) {
        SharedPreferences preferences;
        try {
            preferences = remoteSource.open();
        } catch (Throwable failure) {
            Log.w(TAG, "打开框架配置失败: " + failure);
            return notConnected("框架服务异常：设置未保存，桌面不会发生任何变化。");
        }
        if (preferences == null) {
            return notConnected("框架未连接：设置未保存，桌面不会发生任何变化。");
        }

        String previousRaw;
        String nextRaw;
        try {
            previousRaw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            nextRaw = Config.serialize(hidden.snapshot());
        } catch (Throwable failure) {
            Log.w(TAG, "读取修改前配置失败: " + failure);
            return notConnected("框架服务异常：设置未保存，桌面不会发生任何变化。");
        }

        try {
            SharedPreferences.Editor editor = preferences.edit();
            editor.putString(Config.KEY_HIDDEN_PACKAGES, nextRaw);
            editor.putInt(Config.KEY_SCHEMA_VERSION, Config.SCHEMA_VERSION);
            // 刻意使用 commit()：需要同步结果来判断是否写入成功，界面据此回滚。
            if (editor.commit()) {
                writeMirror(nextRaw);
                return new SaveResult(SaveStatus.SUCCESS, null);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "保存配置异常: " + failure);
            // App 侧快照可能已被 putString 污染，必须尝试补偿。
            return compensate(preferences, previousRaw,
                    "保存异常：" + failure.getClass().getSimpleName() + "。");
        }

        return compensate(preferences, previousRaw,
                "保存失败：框架拒绝了本次写入。");
    }

    /**
     * 补偿：把框架侧恢复为修改前的值，并按<b>恢复结果</b>返回状态。
     *
     * <p>恢复成功后还会读回校验（以框架侧快照为准）；读回失败按状态未知处理，
     * <b>不得</b>声称"桌面不会发生变化"。
     */
    @SuppressLint("ApplySharedPref")
    private SaveResult compensate(SharedPreferences preferences,
                                  String previousRaw,
                                  String prefix) {
        String restored = previousRaw == null ? "" : previousRaw;
        boolean compensated;
        try {
            SharedPreferences.Editor editor = preferences.edit();
            editor.putString(Config.KEY_HIDDEN_PACKAGES, restored);
            compensated = editor.commit();
        } catch (Throwable failure) {
            Log.w(TAG, "回滚写入异常: " + failure);
            compensated = false;
        }
        if (!compensated) {
            return unknownState(prefix + "且无法确认远程配置是否已恢复，"
                    + "桌面行为未知；请重试保存，或使用全部恢复后重新设置。");
        }
        // 读回校验：App 侧持有的框架快照应已恢复；这用于发现被污染的进程内缓存，
        // 不作为"已持久化"的证明。校验本身失败按未知处理。
        try {
            String readBack = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            if (!restored.equals(readBack == null ? "" : readBack)) {
                return unknownState(prefix + "恢复后读回值与修改前不一致，"
                        + "桌面行为未知；请重试保存，或使用全部恢复后重新设置。");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "回滚后读回校验失败: " + failure);
            return unknownState(prefix + "且无法读回确认恢复结果，"
                    + "桌面行为未知；请重试保存，或使用全部恢复后重新设置。");
        }
        return new SaveResult(SaveStatus.FAILED_COMPENSATED,
                prefix + "已把框架侧配置恢复为修改前的值，桌面不会因此发生变化。");
    }

    private static SaveResult notConnected(String message) {
        return new SaveResult(SaveStatus.NOT_CONNECTED, message);
    }

    private static SaveResult unknownState(String message) {
        return new SaveResult(SaveStatus.UNKNOWN_STATE, message);
    }

    /** 镜像快照：synced=false；degraded 由调用方给定。 */
    private Snapshot mirrorSnapshot(boolean degraded) {
        return new Snapshot(readMirror(), false, degraded);
    }

    private HiddenSet readMirror() {
        try {
            String raw = mirror.getString(Config.KEY_HIDDEN_PACKAGES, "");
            return new HiddenSet(Config.deserialize(raw));
        } catch (Throwable failure) {
            Log.w(TAG, "读取本地镜像失败: " + failure);
            return new HiddenSet();
        }
    }

    private void writeMirror(String raw) {
        try {
            mirror.edit().putString(Config.KEY_HIDDEN_PACKAGES, raw).apply();
        } catch (Throwable failure) {
            // 镜像只是展示用，写失败不影响主流程。
            Log.w(TAG, "写入本地镜像失败: " + failure);
        }
    }
}
