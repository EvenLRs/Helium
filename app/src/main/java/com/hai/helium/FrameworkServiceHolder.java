package com.hai.helium;

import java.util.function.LongSupplier;

/**
 * 当前框架服务的身份与代次。每次绑定、以及当前服务死亡时代次递增，
 * 读取方据此发现"读取期间服务已变化"。已被替换的旧服务死亡会被忽略。
 */
public final class FrameworkServiceHolder<T> {

    private final FrameworkConnectionTracker tracker;
    private volatile T service;
    private volatile long generation;

    public FrameworkServiceHolder(LongSupplier clock) {
        tracker = new FrameworkConnectionTracker(clock);
    }

    public synchronized void onBind(T bound) {
        service = bound;
        generation++;
        tracker.onBind();
    }

    /** @return 死亡的是当前服务时为 true。 */
    public synchronized boolean onDied(T dead) {
        if (dead == null || service != dead) {
            return false;
        }
        service = null;
        generation++;
        tracker.onDied();
        return true;
    }

    /** 宽限到期，或注册监听同步失败。 */
    public void onGraceExpired() {
        tracker.onGraceExpired();
    }

    public T service() {
        return service;
    }

    public long generation() {
        return generation;
    }

    public synchronized boolean isConnecting(long nowMs) {
        return service == null && tracker.isConnecting(nowMs);
    }
}
