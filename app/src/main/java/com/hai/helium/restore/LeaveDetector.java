package com.hai.helium.restore;

import java.util.Set;

/**
 * 离开/触发检测器统一接口（UsageEvents / ScreenOff / Timer）。
 */
public interface LeaveDetector {

    interface Callback {
        void onLeave(String pkg, String reason);

        default void onLeave(String pkg, String reason, String dedupKey) {
            onLeave(pkg, reason);
        }
    }

    void start(Set<String> watching, Callback cb);

    void stop();
}
