package com.hai.helium.managed;

/**
 * 全局唯一的冻结方式。
 *
 * <p>持久化使用 {@link #name()}，不可改名；UI 文案统一走 {@code strings.xml}。
 * 本期不包含 UNINSTALL。
 */
public enum FreezeMethod {
    /** 停用（pm disable-user / enable）。 */
    DISABLE,
    /** 隐藏（pm hide / unhide，须 uid 0；与“收纳”开关不同）。 */
    HIDE,
    /** 暂停（pm suspend / unsuspend）。 */
    SUSPEND;

    /** 是否要求 Root 级权限（uid 0）；Shizuku(adb) 下不可用。 */
    public boolean needsRootClass() {
        return this == HIDE;
    }

    /** 是否阻止后台进程与定时任务。SUSPEND 不阻止后台（Q3）。 */
    public boolean blocksBackground() {
        return this == DISABLE || this == HIDE;
    }

    /** 是否阻止通知。 */
    public boolean blocksNotifications() {
        return true;
    }
}
