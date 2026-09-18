package com.hideappicon;

import java.util.Collections;
import java.util.Set;

/**
 * 过滤决策。
 *
 * <p>纯逻辑，无 Android 依赖，可直接单元测试。
 *
 * <p>只回答一个问题：某包在<b>本次桌面枚举</b>中是否应被隐藏。
 *
 * <p><b>默认安全</b>：任何不确定输入或异常一律回退为 {@link Result#KEEP}（不隐藏）。
 * 宁可多显示一个图标，也不出现"图标消失且无法解释"的状态。
 */
public final class FilterDecision {

    public enum Result {
        /** 保留（不隐藏）。 */
        KEEP,
        /** 隐藏。 */
        HIDE
    }

    private final HiddenSet hiddenSet;
    private final String selfPackage;
    private final Set<String> protectedPackages;

    /**
     * @param hiddenSet         隐藏集合，null 视为空集合
     * @param selfPackage       模块自身包名；该包永不被隐藏
     * @param protectedPackages 额外受保护的包名（例如当前 HOME 包）；永不被隐藏
     */
    public FilterDecision(HiddenSet hiddenSet, String selfPackage, Set<String> protectedPackages) {
        this.hiddenSet = hiddenSet == null ? new HiddenSet() : hiddenSet;
        this.selfPackage = Config.normalize(selfPackage);
        this.protectedPackages = protectedPackages == null
                ? Collections.<String>emptySet()
                : protectedPackages;
    }

    /**
     * 按包名与用户维度决策。
     *
     * @param packageName     候选包名
     * @param requestedUserId 调用方请求的 userId
     * @param currentUserId   当前进程所属 userId
     * @return 决策结果；非当前用户一律 KEEP（不误伤其他 profile）
     */
    public Result decide(String packageName, int requestedUserId, int currentUserId) {
        try {
            // 用户维度：其他 profile / 无法确定用户时不处理，返回原始结果。
            if (requestedUserId != currentUserId) {
                return Result.KEEP;
            }
            return decide(packageName);
        } catch (Throwable ignored) {
            return Result.KEEP;
        }
    }

    /**
     * 仅按包名决策（用户维度已在外层处理）。
     */
    public Result decide(String packageName) {
        try {
            String normalized = Config.normalize(packageName);
            if (normalized == null) {
                return Result.KEEP;
            }
            // 快速路径：空集合等价于全不隐藏。
            if (hiddenSet.isEmpty()) {
                return Result.KEEP;
            }
            // 自身保护：模块自身与当前 HOME 入口永不被隐藏。
            if (isProtected(normalized)) {
                return Result.KEEP;
            }
            return hiddenSet.contains(normalized) ? Result.HIDE : Result.KEEP;
        } catch (Throwable ignored) {
            // 异常回退：宁可不隐藏。
            return Result.KEEP;
        }
    }

    /**
     * 是否为受保护（不可隐藏）的包。
     */
    public boolean isProtected(String packageName) {
        String normalized = Config.normalize(packageName);
        if (normalized == null) {
            return true;
        }
        if (selfPackage != null && selfPackage.equals(normalized)) {
            return true;
        }
        return protectedPackages.contains(normalized);
    }

    /**
     * 判断本次调用是否来自目标桌面。
     *
     * <p>非目标调用方必须返回原始结果，不做任何过滤。
     *
     * @param callingPackage 调用方包名
     * @param targetLaunchers 目标桌面包名集合
     */
    public static boolean isTargetLauncher(String callingPackage, Set<String> targetLaunchers) {
        String normalized = Config.normalize(callingPackage);
        if (normalized == null || targetLaunchers == null || targetLaunchers.isEmpty()) {
            return false;
        }
        return targetLaunchers.contains(normalized);
    }
}
