package com.hideappicon;

import android.content.SharedPreferences;

import java.util.Collections;
import java.util.Set;

/**
 * 远程隐藏配置的读取与缓存策略（可注入 {@link SharedPreferences}，纯逻辑可单元测试）。
 *
 * <p><b>契约（异常不隐藏）</b>：
 * <ul>
 *   <li>配置源不可用（{@code prefs == null}）→ 返回<b>空集合</b>（不隐藏），
 *       并线程安全地丢弃上次缓存，避免"曾隐藏过 → 断连后仍隐藏"；</li>
 *   <li>读取/解析抛异常 → 同上；</li>
 *   <li>读取成功 → 仅当原始字符串变化时重新解析并缓存。</li>
 * </ul>
 *
 * <p>本类不写日志（避免热路径刷屏）；失败计数与提示由调用方（Hook）节流处理。
 */
public final class RemoteHiddenSetReader {

    private final Object lock = new Object();

    private String cachedRawConfig;
    private HiddenSet cachedHiddenSet = new HiddenSet();

    /**
     * 读取当前隐藏集合。
     *
     * @param preferences 框架提供的 remote preferences；null 表示不可用
     * @return 永不为 null；不可用 / 异常时为空集合
     */
    public HiddenSet current(SharedPreferences preferences) {
        if (preferences == null) {
            return unknown();
        }
        try {
            String raw = preferences.getString(Config.KEY_HIDDEN_PACKAGES, "");
            if (raw == null) {
                raw = "";
            }
            synchronized (lock) {
                if (!raw.equals(cachedRawConfig)) {
                    cachedRawConfig = raw;
                    cachedHiddenSet = new HiddenSet(Config.deserialize(raw));
                }
                return cachedHiddenSet;
            }
        } catch (Throwable failure) {
            return unknown();
        }
    }

    /**
     * 配置不可用：清缓存并返回空集合（不隐藏）。
     */
    private HiddenSet unknown() {
        synchronized (lock) {
            cachedRawConfig = null;
            cachedHiddenSet = new HiddenSet();
            return cachedHiddenSet;
        }
    }

    /** 便于测试 / 排查：当前缓存原始串。 */
    String cachedRaw() {
        synchronized (lock) {
            return cachedRawConfig;
        }
    }

    /** 便于测试 / 排查：当前缓存集合快照。 */
    Set<String> cachedSnapshot() {
        synchronized (lock) {
            return cachedHiddenSet == null
                    ? Collections.<String>emptySet()
                    : cachedHiddenSet.snapshot();
        }
    }
}
