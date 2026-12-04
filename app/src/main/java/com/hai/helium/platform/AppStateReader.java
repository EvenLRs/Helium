package com.hai.helium.platform;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.FreezeMethod;

import java.util.EnumSet;

/**
 * 统一只读状态读取器（T4.2 / T02 / R02）。
 *
 * <p>按 AOSP 真值：
 * <ul>
 *   <li>{@code FLAG_INSTALLED} 由 {@code installed} 独立生成，{@code hidden} 另行保存；</li>
 *   <li>公开查询：{@code MATCH_UNINSTALLED_PACKAGES} 查到且 {@code FLAG_INSTALLED} 置位，
 *       但默认查询抛 {@code NameNotFoundException} → {@code hiddenInferred = true}（若 ROM 公开视图可信）；</li>
 *   <li>特权读取 {@code READ_PACKAGE_STATE} 可直接拿到 {@code installedFlag} 与 {@code hidden}；</li>
 *   <li>读失败、通道断开（在需要特权交叉核对时）或公开/特权不一致 → {@link PackageState.Exists#AMBIGUOUS}，
 *       绝不误判为 {@code MISSING}。</li>
 * </ul>
 */
public final class AppStateReader {

    public static final int FLAG_INSTALLED = 0x00800000;
    public static final int FLAG_SUSPENDED = 0x40000000;

    /** 公开查询到的原始包信息。 */
    public static final class PublicQueryResult {
        public final boolean defaultFound;
        public final boolean matchUninstalledFound;
        public final boolean installedFlag;
        public final int enabledSetting;
        public final boolean suspendedFlag;
        public final boolean queryFailed;

        public PublicQueryResult(boolean defaultFound, boolean matchUninstalledFound,
                                 boolean installedFlag, int enabledSetting,
                                 boolean suspendedFlag, boolean queryFailed) {
            this.defaultFound = defaultFound;
            this.matchUninstalledFound = matchUninstalledFound;
            this.installedFlag = installedFlag;
            this.enabledSetting = enabledSetting;
            this.suspendedFlag = suspendedFlag;
            this.queryFailed = queryFailed;
        }
    }

    public interface PublicPackageSource {
        PublicQueryResult query(String pkg);
    }

    private final PublicPackageSource publicSource;
    private final boolean romPublicViewReliable;

    public AppStateReader(Context context) {
        this(pkg -> queryAndroidPm(context.getPackageManager(), pkg), true);
    }

    public AppStateReader(PublicPackageSource publicSource, boolean romPublicViewReliable) {
        this.publicSource = publicSource;
        this.romPublicViewReliable = romPublicViewReliable;
    }

    public PackageState read(String pkg, int userId, PrivilegedExecutor executor) {
        if (userId != 0 || pkg == null || pkg.isEmpty()) {
            return PackageState.ambiguous(pkg, userId, true);
        }
        PublicQueryResult pub = publicSource.query(pkg);
        if (pub.queryFailed) {
            return PackageState.ambiguous(pkg, userId, true);
        }

        PackageStateData priv = null;
        boolean privAttempted = executor != null;
        boolean privFailed = false;
        if (privAttempted) {
            ExecResult res = executor.run(Operation.readState(pkg, userId));
            if (res.isOk() && res.stateData != null) {
                priv = res.stateData;
            } else {
                privFailed = true;
            }
        }

        return reconcile(pkg, userId, pub, priv, privAttempted, privFailed);
    }

    /** 快捷判断是否存在（供 ManagedView.build 的 missing 集合构造）。 */
    public PackageState.Exists exists(String pkg, int userId, PrivilegedExecutor executor) {
        return read(pkg, userId, executor).exists;
    }

    private PackageState reconcile(String pkg, int userId, PublicQueryResult pub,
                                   PackageStateData priv, boolean privAttempted, boolean privFailed) {
        // 特权读取可用且成功：以特权与公开一致性判定
        if (priv != null) {
            if (!priv.found || !priv.installedFlag) {
                // 若公开视图却显示 defaultFound 且 installedFlag=true，说明不一致 → AMBIGUOUS
                if (pub.defaultFound && pub.installedFlag) {
                    return PackageState.ambiguous(pkg, userId, false);
                }
                if (priv.hidden) {
                    // 不可能未安装却 hidden，保守判 AMBIGUOUS
                    return PackageState.ambiguous(pkg, userId, false);
                }
                return PackageState.missing(pkg, userId, true);
            }
            // priv.found && priv.installedFlag == true
            boolean hidden = priv.hidden;
            int enabled = priv.enabledSetting;
            boolean suspended = priv.suspended || pub.suspendedFlag;
            EnumSet<FreezeMethod> kinds = collectKinds(enabled, hidden, suspended);
            return new PackageState(pkg, userId, PackageState.Exists.PRESENT,
                    true, hidden, enabled, suspended, priv.suspendOwner,
                    true, false, kinds,
                    priv.enabledPresent, priv.hiddenPresent, priv.suspendedPresent);
        }

        // 无特权读取或特权读取失败
        if (pub.defaultFound && pub.installedFlag) {
            EnumSet<FreezeMethod> kinds = collectKinds(pub.enabledSetting, false, pub.suspendedFlag);
            return new PackageState(pkg, userId, PackageState.Exists.PRESENT,
                    true, false, pub.enabledSetting, pub.suspendedFlag, null,
                    false, privFailed, kinds,
                    true, false, false);
        }

        if (pub.matchUninstalledFound && pub.installedFlag) {
            // MATCH 查到且 installedFlag=true，但默认查询找不到 → 推断为 hidden（AOSP 真值 R02）
            if (!romPublicViewReliable || privFailed) {
                return PackageState.ambiguous(pkg, userId, privFailed);
            }
            EnumSet<FreezeMethod> kinds = collectKinds(pub.enabledSetting, true, pub.suspendedFlag);
            return new PackageState(pkg, userId, PackageState.Exists.PRESENT,
                    true, true, pub.enabledSetting, pub.suspendedFlag, null,
                    false, false, kinds,
                    true, true, false);
        }

        // pub 既没在 default 找到、也没有 installedFlag=true
        if (privAttempted && privFailed) {
            // 通道断开或读取失败时绝不清除：保留为 AMBIGUOUS
            return PackageState.ambiguous(pkg, userId, true);
        }
        if (!romPublicViewReliable) {
            return PackageState.ambiguous(pkg, userId, false);
        }
        return PackageState.missing(pkg, userId, false);
    }

    private static EnumSet<FreezeMethod> collectKinds(int enabledSetting, boolean hidden, boolean suspended) {
        EnumSet<FreezeMethod> set = EnumSet.noneOf(FreezeMethod.class);
        if (enabledSetting == 2 || enabledSetting == 3 || enabledSetting == 4) {
            set.add(FreezeMethod.DISABLE);
        }
        if (hidden) {
            set.add(FreezeMethod.HIDE);
        }
        if (suspended) {
            set.add(FreezeMethod.SUSPEND);
        }
        return set;
    }

    private static PublicQueryResult queryAndroidPm(PackageManager pm, String pkg) {
        if (pm == null) {
            return new PublicQueryResult(false, false, false, 0, false, true);
        }
        boolean defaultFound = false;
        try {
            pm.getPackageInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS);
            defaultFound = true;
        } catch (PackageManager.NameNotFoundException ignored) {
        } catch (Throwable t) {
            return new PublicQueryResult(false, false, false, 0, false, true);
        }

        int matchFlags = PackageManager.MATCH_UNINSTALLED_PACKAGES | PackageManager.MATCH_DISABLED_COMPONENTS;
        try {
            PackageInfo info = pm.getPackageInfo(pkg, matchFlags);
            ApplicationInfo appInfo = info.applicationInfo;
            boolean installedFlag = appInfo != null && (appInfo.flags & FLAG_INSTALLED) != 0;
            boolean suspendedFlag = appInfo != null && (appInfo.flags & FLAG_SUSPENDED) != 0;
            int enabledSetting = pm.getApplicationEnabledSetting(pkg);
            return new PublicQueryResult(defaultFound, true, installedFlag, enabledSetting, suspendedFlag, false);
        } catch (PackageManager.NameNotFoundException ignored) {
            return new PublicQueryResult(defaultFound, false, false, 0, false, false);
        } catch (Throwable t) {
            return new PublicQueryResult(false, false, false, 0, false, true);
        }
    }
}
