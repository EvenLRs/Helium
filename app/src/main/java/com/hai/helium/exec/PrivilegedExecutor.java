package com.hai.helium.exec;

import com.hai.helium.managed.ChannelId;

/**
 * 特权执行器统一接口（Root / Shizuku / Fake）。
 */
public interface PrivilegedExecutor {

    ChannelId channelId();

    Capabilities capabilities();

    ExecResult run(Operation op);

    /** 读取当前系统 boot_id（用于整机重启边界证明）；不可得返回 null。 */
    default String currentBootId() {
        return BootIdReader.read();
    }

    /** 读取当前执行器世代（用于 Shizuku UserService 绑定世代一致性校验）；非世代模型返回 0。 */
    default long currentGeneration() {
        return 0L;
    }

    /** 通道侧是否可确认指定 opId 的操作已结束或已无在途（需匹配原执行通道或整机重启边界）。 */
    default boolean isCommandConfirmedFinished(String opId,
                                               ChannelId intentChannel,
                                               String dispatchBootId) {
        return false;
    }

    /** 通道侧是否可确认指定 opId 的操作已结束（同时校验派发世代）。 */
    default boolean isCommandConfirmedFinished(String opId,
                                               ChannelId intentChannel,
                                               String dispatchBootId,
                                               long intentGeneration) {
        return isCommandConfirmedFinished(opId, intentChannel, dispatchBootId);
    }
}
