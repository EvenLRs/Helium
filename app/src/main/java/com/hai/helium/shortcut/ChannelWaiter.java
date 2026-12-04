package com.hai.helium.shortcut;

import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.exec.ChannelAvailability;
import com.hai.helium.exec.ChannelStatus;

/**
 * 冷启动跳板通道等待器（T9.5 / §9）：最多等待 1.5s，超时按通道不可用处理。
 */
public final class ChannelWaiter {

    public static final long COLD_START_TIMEOUT_MS = 1_500L;
    public static final long POLL_STEP_MS = 100L;

    public interface StatusSupplier {
        ChannelStatus get();
    }

    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    private ChannelWaiter() {
    }

    public static ChannelStatus awaitReady(StatusSupplier supplier,
                                           OperationCoordinator.Clock clock,
                                           Sleeper sleeper,
                                           long timeoutMs) {
        long deadline = clock.nowMs() + Math.max(0L, timeoutMs);
        ChannelStatus latest = supplier.get();
        while (latest != null && !latest.isReady()
                && latest.availability == ChannelAvailability.UNKNOWN_PROBING
                && clock.nowMs() < deadline) {
            try {
                sleeper.sleep(Math.min(POLL_STEP_MS, Math.max(1L, deadline - clock.nowMs())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            latest = supplier.get();
        }
        return latest != null ? latest : ChannelStatus.probing();
    }
}
