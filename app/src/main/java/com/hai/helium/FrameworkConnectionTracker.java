package com.hai.helium;

import java.util.function.LongSupplier;

/**
 * 冷启动时的框架连接宽限期：在 LSPosed 推送 binder 之前显示"正在连接"，而不是"未连接"。
 * 纯逻辑，时钟可注入。
 */
public final class FrameworkConnectionTracker {

    public static final long DEFAULT_GRACE_WINDOW_MS = 2_000L;

    private final long graceWindowMs;
    private final long startedAtMs;
    private boolean connected;
    private boolean hasBoundOnce;
    private boolean died;
    private boolean graceExpired;

    public FrameworkConnectionTracker(LongSupplier clock) {
        this(clock, DEFAULT_GRACE_WINDOW_MS);
    }

    public FrameworkConnectionTracker(LongSupplier clock, long graceWindowMs) {
        this.graceWindowMs = graceWindowMs;
        this.startedAtMs = clock.getAsLong();
    }

    public synchronized void onBind() {
        connected = true;
        hasBoundOnce = true;
        died = false;
    }

    public synchronized void onDied() {
        connected = false;
        died = true;
    }

    public synchronized void onGraceExpired() {
        graceExpired = true;
    }

    public synchronized boolean isConnected() {
        return connected;
    }

    public synchronized boolean isConnecting(long nowMs) {
        return !connected && !hasBoundOnce && !died && !graceExpired
                && (nowMs - startedAtMs) < graceWindowMs;
    }

    public synchronized long remainingGraceMs(long nowMs) {
        return isConnecting(nowMs) ? Math.max(0L, graceWindowMs - (nowMs - startedAtMs)) : 0L;
    }
}
