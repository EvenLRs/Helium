package com.hai.helium.platform;

import com.hai.helium.managed.FreezeMethod;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 统一包状态读模型（T02 / R02 / R06）。
 *
 * <p>所有验证、外部导入与缺失清除均消费本模型；已删除 {@code frozenBy == HIDE} 豁免。
 */
public final class PackageState {

    public enum Exists {
        PRESENT,
        MISSING,
        AMBIGUOUS
    }

    public final String packageName;
    public final int userId;
    public final Exists exists;
    public final boolean installedFlag;
    public final boolean hidden;
    public final int enabledSetting;
    public final boolean suspended;
    public final String suspendOwner;
    public final boolean privilegedReadUsed;
    public final boolean readFailed;
    /** 当前观测到的全部冻结标志（用于导入冲突展示，T12）。 */
    public final Set<FreezeMethod> activeFreezeKinds;
    public final boolean enabledPresent;
    public final boolean hiddenPresent;
    public final boolean suspendedPresent;

    public PackageState(String packageName, int userId, Exists exists,
                        boolean installedFlag, boolean hidden,
                        int enabledSetting, boolean suspended, String suspendOwner,
                        boolean privilegedReadUsed, boolean readFailed,
                        Set<FreezeMethod> activeFreezeKinds) {
        this(packageName, userId, exists, installedFlag, hidden, enabledSetting, suspended,
                suspendOwner, privilegedReadUsed, readFailed, activeFreezeKinds, true, true, true);
    }

    public PackageState(String packageName, int userId, Exists exists,
                        boolean installedFlag, boolean hidden,
                        int enabledSetting, boolean suspended, String suspendOwner,
                        boolean privilegedReadUsed, boolean readFailed,
                        Set<FreezeMethod> activeFreezeKinds,
                        boolean enabledPresent, boolean hiddenPresent, boolean suspendedPresent) {
        this.packageName = packageName;
        this.userId = userId;
        this.exists = exists;
        this.installedFlag = installedFlag;
        this.hidden = hidden;
        this.enabledSetting = enabledSetting;
        this.suspended = suspended;
        this.suspendOwner = suspendOwner;
        this.privilegedReadUsed = privilegedReadUsed;
        this.readFailed = readFailed;
        this.activeFreezeKinds = activeFreezeKinds == null || activeFreezeKinds.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(activeFreezeKinds));
        this.enabledPresent = enabledPresent;
        this.hiddenPresent = hiddenPresent;
        this.suspendedPresent = suspendedPresent;
    }

    public boolean isDisabled() {
        return enabledSetting == 2 // COMPONENT_ENABLED_STATE_DISABLED
                || enabledSetting == 3 // COMPONENT_ENABLED_STATE_DISABLED_USER
                || enabledSetting == 4; // COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
    }

    public static PackageState ambiguous(String pkg, int userId, boolean readFailed) {
        return new PackageState(pkg, userId, Exists.AMBIGUOUS, false, false,
                0, false, null, false, readFailed, Collections.emptySet());
    }

    public static PackageState missing(String pkg, int userId, boolean privilegedUsed) {
        return new PackageState(pkg, userId, Exists.MISSING, false, false,
                0, false, null, privilegedUsed, false, Collections.emptySet());
    }
}
