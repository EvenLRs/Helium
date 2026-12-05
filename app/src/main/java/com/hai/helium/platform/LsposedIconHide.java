package com.hai.helium.platform;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;

import java.util.Objects;

/**
 * 基于 LSPosed {@link ConfigStore} 的 {@link IconHideStrategy} 实现；行为与原 {@link ConfigStore} 完全一致。
 */
public final class LsposedIconHide implements IconHideStrategy {

    private final ConfigStore store;
    private final boolean connected;

    public LsposedIconHide(ConfigStore store, boolean connected) {
        this.store = Objects.requireNonNull(store, "store");
        this.connected = connected;
    }

    @Override
    public Status status() {
        return connected ? Status.AVAILABLE : Status.DISCONNECTED;
    }

    @Override
    public ConfigStore.Snapshot load() {
        return store.load();
    }

    @Override
    public ConfigStore.SaveResult save(HiddenSet hidden) {
        return store.save(hidden);
    }

    @Override
    public boolean dependsOnLsposed() {
        return true;
    }
}
