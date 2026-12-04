package com.hai.helium.managed;

/**
 * 主页分区。
 */
public enum Zone {
    /** 收纳区：仅收纳、不冻结（iconHidden && !frozen）。 */
    ICON_ONLY,
    /** 冻结区：已开启冻结（frozen == true，无论是否同时收纳）。 */
    FROZEN
}
