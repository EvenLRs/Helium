package com.hai.helium.managed;

/**
 * 执行通道标识。
 */
public enum ChannelId {
    /** 直接 Root（libsu）。 */
    ROOT,
    /** Shizuku 以 Root（uid 0）运行。 */
    SHIZUKU_ROOT,
    /** Shizuku 以 ADB（uid 2000）运行。 */
    SHIZUKU_ADB,
    /** 从外部工具状态导入（通道未知）。 */
    EXTERNAL
}
