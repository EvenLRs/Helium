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
 * <p><b>关键事实（决定本类设计）</b>：App 侧 {@code RemotePreferences} 的 {@code commit()}
 * 先更新<b>进程内缓存</b>（{@code doUpdate()}），再同步调用框架（失败返回 false / 抛异常）。
 * 因此<b>写入失败后，同一缓存对象上 getString() 仍会读到"未确认的新值"</b>；
 * 该缓存回读<b>不是</b>框架权威读取，也<b>不能</b>解除失败状态。
 * 同一 service 生命周期内 {@code getRemotePreferences(group)} 返回同一缓存对象，
 * 重建 {@link ConfigStore} / 界面都拿不到"新的权威快照"。
 *
 * <p><b>确认状态（{@link #KEY_CONFIG_STATE}，存于本地镜像）</b>：
 * 只有<b>已确认成功的远程 commit</b>（保存成功，或补偿恢复写入被框架接受）才能把状态
 * 置回"已确认"；未知状态跨 {@link ConfigStore} 重建与界面重建保持，
 * 缓存读取正常<b>不</b>解除。未确认状态下：
 * <ul>
 *   <li>{@link #load()} 只展示<b>最后确认</b>的镜像值（synced=false、degraded/unconfirmed），
 *       不把未确认缓存写入镜像（不污染镜像）；</li>
 *   <li>后续保存的补偿基准使用<b>最后确认值</b>（镜像），不使用可能被污染的缓存回读；</li>
 *   <li>解除途径：下一次远程 commit 成功（含重新提交用户意图 / 全部恢复）。</li>
 * </ul>
 *
 * <p><b>写入语义（结构化结果）</b>：
 * <ul>
 *   <li>{@link SaveStatus#SUCCESS}：框架 commit() 成功；</li>
 *   <li>{@link SaveStatus#FAILED_COMPENSATED}：写入失败，恢复写入已被框架接受
 *       （配置已确认恢复）；<b>桌面刷新效果未知</b>（可能存在瞬时消费 / 缓存）；</li>
 *   <li>{@link SaveStatus#UNKNOWN_STATE}：写入失败且<b>无法确认</b>恢复结果——
 *       框架侧状态未知，必须跨重建保持并呈现"未知"；</li>
 *   <li>{@link SaveStatus#NOT_CONNECTED}：未发生任何写入，不改变确认状态。</li>
 * </ul>
 */
public final class ConfigStore {

    private static final String TAG = "HideAppIcon";

    /** 本地镜像中保存"配置确认状态"的键（镜像私有，仅本模块可写）。 */
    public static final String KEY_CONFIG_STATE = "config_state";

    /** 配置处于已确认状态（初始缺省也视为已确认）。 */
    public static final String STATE_CONFIRMED = "confirmed";
    /** 上次保存结果未确认：框架侧状态未知。 */
    public static final String STATE_UNCONFIRMED = "unconfirmed";

    /** 保存结果状态。 */
    public enum SaveStatus {
        /** 未连接框架，未发生任何写入。 */
        NOT_CONNECTED,
        /** 框架写入成功。 */
        SUCCESS,
        /** 写入失败，但恢复写入已被框架接受（配置已确认恢复；桌面刷新效果未知）。 */
        FAILED_RESTORED,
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
        /** true 表示来自框架读取且状态已确认；false 表示仅为本地镜像 / 未知。 */
        public final boolean synced;
        /** true 表示最近一次读取出现过异常或结果不可确认。 */
        public final boolean degraded;
        /** true 表示上次保存结果未确认（框架侧状态未知），无论本次缓存读取是否成功。 */
        public final boolean unconfirmed;

        Snapshot(HiddenSet hidden, boolean synced, boolean degraded, boolean unconfirmed) {
            this.hidden = hidden;
            this.synced = synced;
            this.degraded = degraded;
            this.unconfirmed = unconfirmed;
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

    // ------------------------------------------------------------------
    // 确认状态（镜像私有）
    // ------------------------------------------------------------------

    private boolean isUnconfirmed() {
        try {
            return STATE_UNCONFIRMED.equals(mirror.getString(KEY_CONFIG_STATE, STATE_CONFIRMED));
        } catch (Throwable failure) {
            return false;
        }
    }

    private void writeState(String state) {
        try {
            mirror.edit().putString(KEY_CONFIG_STATE, state).apply();
        } catch (Throwable failure) {
            // 状态键写失败只影响下一轮判断的准确性，不影响本次结果。
            Log.w(TAG, "写入配置确认状态失败: " + failure);
        }
    }

    // ------------------------------------------------------------------
    // load
    // ------------------------------------------------------------------

    /**
     * 读取当前配置。
     *
     * <p>未确认状态下<b>只</b>展示最后确认的镜像值：无论缓存读取是否成功，
     * 都保持 {@code synced=false}、未确认标记，且<b>不</b>把未确认缓存写入镜像；
     * 只有"已确认"状态下的框架读取成功才返回 {@code synced=true} 并刷新镜像。
     * 读取异常 → 镜像 + {@code synced=false} + {@code degraded=true}（不伪装已同步）。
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
            // 框架声明不可用（等价于未连接）：按正常降级处理，不改变确认状态。
            return mirrorSnapshot(false);
        }

        if (isUnconfirmed()) {
            // 未确认状态：缓存对象未变，其读取结果不可信；不覆盖镜像，不解除未知。
            return mirrorSnapshot(true);
        }

        try {
            String raw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            HiddenSet hidden = new HiddenSet(Config.deserialize(raw));
            writeMirror(Config.serialize(hidden.snapshot()));
            return new Snapshot(hidden, true, false, false);
        } catch (Throwable failure) {
            Log.w(TAG, "读取框架配置失败: " + failure);
            return mirrorSnapshot(true);
        }
    }

    // ------------------------------------------------------------------
    // save
    // ------------------------------------------------------------------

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

        boolean wasUnconfirmed = isUnconfirmed();

        String previousRaw;
        String nextRaw;
        try {
            // 未确认状态下，缓存回读不可信：补偿基准改用"最后确认值"（镜像）。
            previousRaw = wasUnconfirmed
                    ? mirror.getString(Config.KEY_HIDDEN_PACKAGES, "")
                    : preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            if (previousRaw == null) {
                previousRaw = "";
            }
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
                writeState(STATE_CONFIRMED);
                return new SaveResult(SaveStatus.SUCCESS, null);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "保存配置异常: " + failure);
            // 进程内缓存可能已被本次编辑污染，必须尝试补偿。
            return compensate(preferences, previousRaw,
                    "保存异常：" + failure.getClass().getSimpleName() + "。");
        }

        return compensate(preferences, previousRaw,
                "保存失败：框架拒绝了本次写入。");
    }

    /**
     * 补偿：把框架侧恢复为基准值，并按<b>恢复结果</b>返回状态。
     *
     * <p>恢复写入被框架接受（commit 成功）→ 配置<b>已确认恢复</b>；
     * 但桌面刷新效果未知（可能存在瞬时消费 / 缓存），文案不得承诺"桌面不会发生变化"。
     * 恢复失败 → {@link SaveStatus#UNKNOWN_STATE}，未知状态被记录，跨重建保持。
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
            writeState(STATE_UNCONFIRMED);
            return new SaveResult(SaveStatus.UNKNOWN_STATE,
                    prefix + "且无法确认远程配置是否已恢复，桌面行为未知；"
                            + "请重试保存，或使用全部恢复后重新设置。");
        }
        // 读回校验：仅用于发现进程内缓存未按预期更新的异常情况，
        // 不作为"已持久化"的证明（持久化证明是上面的 commit() 返回值）。
        try {
            String readBack = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            if (!restored.equals(readBack == null ? "" : readBack)) {
                writeState(STATE_UNCONFIRMED);
                return new SaveResult(SaveStatus.UNKNOWN_STATE,
                        prefix + "恢复后读回值与基准不一致，桌面行为未知；"
                                + "请重试保存，或使用全部恢复后重新设置。");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "回滚后读回校验失败: " + failure);
            writeState(STATE_UNCONFIRMED);
            return new SaveResult(SaveStatus.UNKNOWN_STATE,
                    prefix + "且无法读回确认恢复结果，桌面行为未知；"
                            + "请重试保存，或使用全部恢复后重新设置。");
        }
        writeMirror(restored);
        writeState(STATE_CONFIRMED);
        return new SaveResult(SaveStatus.FAILED_RESTORED,
                prefix + "配置已确认恢复为修改前的值；桌面刷新效果未知。");
    }

    private static SaveResult notConnected(String message) {
        return new SaveResult(SaveStatus.NOT_CONNECTED, message);
    }

    // ------------------------------------------------------------------
    // 镜像（最后确认值的展示缓存）
    // ------------------------------------------------------------------

    /** 镜像快照：synced=false；degraded / unconfirmed 由调用方给定。 */
    private Snapshot mirrorSnapshot(boolean degraded) {
        return new Snapshot(readMirror(), false, degraded, isUnconfirmed());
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
