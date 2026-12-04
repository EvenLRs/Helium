package com.hai.helium.action;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 超时包跨通道隔离追踪器（R06）：
 * 同一包发生命令超时后，跨所有通道隔离，直到命令确认结束且读回稳定后才解除。
 */
public final class QuarantineTracker {

    private final Map<String, Long> quarantinedUntil = new ConcurrentHashMap<>();

    public void quarantine(String pkg, long untilMs) {
        if (pkg != null) {
            quarantinedUntil.put(pkg, untilMs);
        }
    }

    public boolean isQuarantined(String pkg, long nowMs) {
        if (pkg == null) {
            return false;
        }
        Long until = quarantinedUntil.get(pkg);
        return until != null && nowMs < until;
    }

    /** 仅在命令已结束且读回对账完成后调用解除。 */
    public void release(String pkg) {
        if (pkg != null) {
            quarantinedUntil.remove(pkg);
        }
    }
}
