package com.hai.helium.managed;

/**
 * 首次启动引导门控（T7.1 / A-T12 / Q-I / E6）。
 *
 * <p>收纳集合是否为空取自 {@code ConfigStore} 本地镜像（LSPosed 未连接时远端读取失败）。
 */
public final class OnboardingGate {

    private OnboardingGate() {
    }

    public static boolean shouldShow(boolean onboardingDone,
                                     ManagedStore.StoreState storeState,
                                     boolean localMirrorHiddenEmpty,
                                     boolean storeEntriesEmpty) {
        if (onboardingDone) {
            return false;
        }
        if (storeState == ManagedStore.StoreState.CORRUPT
                || storeState == ManagedStore.StoreState.HIGHER_SCHEMA) {
            return false;
        }
        return localMirrorHiddenEmpty && storeEntriesEmpty;
    }
}
