package com.hideappicon;

import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;

/**
 * 模拟真实 App 侧 {@code io.github.libxposed.service.RemotePreferences} 语义的假实现：
 *
 * <ul>
 *   <li>{@code putString} 只写入待提交集；</li>
 *   <li>{@code commit()} <b>先</b>更新本地视图 {@link #local}（对应真实实现的 doUpdate），
 *       <b>再</b>同步调用"框架"；</li>
 *   <li>框架调用可注入失败：返回 false（{@link #failCommit}）或抛异常（{@link #throwCommit}）——
 *       此时<b>本地视图已被更新</b>但远程 {@link #remote} 未变，与真实语义一致；</li>
 *   <li>{@code getString} 读本地视图（真实实现如此，失败后仍能读到未确认值）；</li>
 *   <li>{@link #frameworkRefresh()} 模拟框架提供新快照 / 推送更新（remote → local）。</li>
 * </ul>
 */
public final class FakeRemotePreferences implements SharedPreferences {

    /** 进程内缓存视图（对应 RemotePreferences.mMap）。 */
    public final Map<String, Object> local = new HashMap<>();
    /** 框架侧持久真值（仅 commit 成功时更新）。 */
    public final Map<String, Object> remote = new HashMap<>();

    public boolean failGetString;
    public boolean failCommit;
    public boolean throwCommit;
    public boolean failOnlyFirstCommit;
    public boolean throwOnlyFirstCommit;

    private int commitCount;

    public class FakeEditor implements SharedPreferences.Editor {

        private final Map<String, Object> pending = new HashMap<>();

        @Override
        public SharedPreferences.Editor putString(String key, String value) {
            pending.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putStringSet(String key, java.util.Set<String> value) {
            pending.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putInt(String key, int value) {
            pending.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putLong(String key, long value) {
            pending.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putFloat(String key, float value) {
            pending.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putBoolean(String key, boolean value) {
            pending.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor remove(String key) {
            pending.put(key, null);
            return this;
        }

        @Override
        public SharedPreferences.Editor clear() {
            pending.clear();
            local.clear();
            return this;
        }

        @Override
        public boolean commit() {
            commitCount++;
            // 真实语义：doUpdate() 先执行——本地视图无条件更新。
            Map<String, Object> updated = new HashMap<>(local);
            for (Map.Entry<String, Object> entry : pending.entrySet()) {
                if (entry.getValue() == null) {
                    updated.remove(entry.getKey());
                } else {
                    updated.put(entry.getKey(), entry.getValue());
                }
            }
            local.clear();
            local.putAll(updated);
            pending.clear();

            if (throwOnlyFirstCommit && commitCount == 1) {
                throw new IllegalStateException("injected first commit failure");
            }
            if (throwCommit) {
                throw new IllegalStateException("injected commit failure");
            }
            if (failCommit || (failOnlyFirstCommit && commitCount == 1)) {
                return false;
            }
            remote.putAll(local);
            return true;
        }

        @Override
        public void apply() {
            commit();
        }
    }

    @Override
    public Map<String, ?> getAll() {
        return new HashMap<>(local);
    }

    @Override
    public String getString(String key, String defValue) {
        if (failGetString) {
            throw new IllegalStateException("injected getString failure");
        }
        Object value = local.get(key);
        return value == null ? defValue : (String) value;
    }

    @Override
    public java.util.Set<String> getStringSet(String key, java.util.Set<String> defValue) {
        Object value = local.get(key);
        @SuppressWarnings("unchecked")
        java.util.Set<String> result = (java.util.Set<String>) value;
        return result == null ? defValue : result;
    }

    @Override
    public int getInt(String key, int defValue) {
        Object value = local.get(key);
        return value == null ? defValue : (Integer) value;
    }

    @Override
    public long getLong(String key, long defValue) {
        Object value = local.get(key);
        return value == null ? defValue : (Long) value;
    }

    @Override
    public float getFloat(String key, float defValue) {
        Object value = local.get(key);
        return value == null ? defValue : (Float) value;
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        Object value = local.get(key);
        return value == null ? defValue : (Boolean) value;
    }

    @Override
    public boolean contains(String key) {
        return local.containsKey(key);
    }

    @Override
    public SharedPreferences.Editor edit() {
        return new FakeEditor();
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    }

    /** 模拟框架提供新快照 / 推送更新（remote → local）。 */
    public void frameworkRefresh() {
        local.clear();
        local.putAll(remote);
    }
}
