package com.hideappicon;

import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;

/**
 * 测试用内存 SharedPreferences 假实现。
 *
 * <p>可注入失败：{@link #failGetString} 让 getString 抛异常；
 * {@link #failCommit} 让所有 commit() 返回 false，{@link #throwCommit} 让所有 commit() 抛异常；
 * {@link #failOnlyFirstCommit} / {@link #throwOnlyFirstCommit} 只影响第一次 commit()，
 * 用于模拟"首次写入失败、补偿写入可用"的序列。
 */
public final class FakeSharedPreferences implements SharedPreferences {

    public final Map<String, Object> data = new HashMap<>();
    public boolean failGetString;
    public boolean failCommit;
    public boolean throwCommit;
    public boolean failOnlyFirstCommit;
    public boolean throwOnlyFirstCommit;

    private int commitCount;

    private final Editor editor = new FakeEditor();

    public class FakeEditor implements SharedPreferences.Editor {

        private final Map<String, Object> pending = new HashMap<>();

        @Override
        public SharedPreferences.Editor putString(String key, String value) {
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
        public SharedPreferences.Editor putStringSet(String key, java.util.Set<String> value) {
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
            data.clear();
            return this;
        }

        @Override
        public boolean commit() {
            commitCount++;
            if (throwOnlyFirstCommit && commitCount == 1) {
                throw new IllegalStateException("injected first commit failure");
            }
            if (throwCommit) {
                throw new IllegalStateException("injected commit failure");
            }
            if (failCommit || (failOnlyFirstCommit && commitCount == 1)) {
                return false;
            }
            data.putAll(pending);
            pending.clear();
            return true;
        }

        @Override
        public void apply() {
            commit();
        }
    }

    @Override
    public Map<String, ?> getAll() {
        return new HashMap<>(data);
    }

    @Override
    public String getString(String key, String defValue) {
        if (failGetString) {
            throw new IllegalStateException("injected getString failure");
        }
        Object value = data.get(key);
        return value == null ? defValue : (String) value;
    }

    @Override
    public java.util.Set<String> getStringSet(String key, java.util.Set<String> defValue) {
        Object value = data.get(key);
        @SuppressWarnings("unchecked")
        java.util.Set<String> result = (java.util.Set<String>) value;
        return result == null ? defValue : result;
    }

    @Override
    public int getInt(String key, int defValue) {
        Object value = data.get(key);
        return value == null ? defValue : (Integer) value;
    }

    @Override
    public long getLong(String key, long defValue) {
        Object value = data.get(key);
        return value == null ? defValue : (Long) value;
    }

    @Override
    public float getFloat(String key, float defValue) {
        Object value = data.get(key);
        return value == null ? defValue : (Float) value;
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        Object value = data.get(key);
        return value == null ? defValue : (Boolean) value;
    }

    @Override
    public boolean contains(String key) {
        return data.containsKey(key);
    }

    @Override
    public Editor edit() {
        return editor;
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    }
}
