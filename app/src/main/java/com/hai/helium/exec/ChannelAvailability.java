package com.hai.helium.exec;

/**
 * 执行通道可用性状态（design §8.1）。
 */
public enum ChannelAvailability {
    READY,
    NO_ROOT,
    ROOT_DENIED,
    SHIZUKU_NOT_INSTALLED,
    SHIZUKU_NOT_RUNNING,
    SHIZUKU_NO_PERMISSION,
    SHIZUKU_VERSION_TOO_LOW,
    UNKNOWN_PROBING
}
