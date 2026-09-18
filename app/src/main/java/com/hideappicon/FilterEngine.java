package com.hideappicon;

import java.util.ArrayList;
import java.util.List;

/**
 * 列表过滤引擎（纯逻辑，无 Android 依赖，可直接单元测试）。
 *
 * <p>把"是否该过滤这次调用"与"如何过滤列表"从 Hook 实现里抽出来，
 * 使"非目标调用方返回原结果""异常回退""不破坏原始列表"这些关键行为
 * 能在没有真机、没有 LSPosed 的情况下被测试覆盖。
 */
public final class FilterEngine {

    /** 从列表项取出包名；无法取出时返回 null（调用方须按"保留"处理）。 */
    public interface PackageNameResolver<T> {
        String packageNameOf(T item);
    }

    private FilterEngine() {
    }

    /**
     * 带调用方判定的过滤入口。
     *
     * <p>满足以下任一条件时<b>原样返回</b> {@code original}（同一个对象引用）：
     * <ul>
     *   <li>调用方不是目标桌面；</li>
     *   <li>请求的用户不是当前用户，或用户身份无法确定；</li>
     *   <li>列表为 null / 空；</li>
     *   <li>没有任何条目被隐藏。</li>
     * </ul>
     *
     * @param original        原始返回列表（不会被修改）
     * @param callingPackage  调用方包名
     * @param targetLaunchers 目标桌面包名集合
     * @param requestedUser   调用方请求的用户身份令牌；<b>null 表示无法确定</b>，此时不过滤
     * @param currentUser     当前进程的用户身份令牌；null 表示无法确定，此时不过滤
     * @param resolver        包名解析器
     * @param decision        过滤决策；null 表示不过滤
     * @param <T>             列表元素类型
     * @return 原始列表对象（未发生变化）或新的过滤后列表
     *
     * <p>用户身份令牌只要求实现 {@link Object#equals(Object)}；测试里可以用
     * {@link Integer} 或 {@link String}，运行时用 {@code android.os.UserHandle}
     * （其 {@code equals} 是公开 API，避免触碰隐藏的 {@code getIdentifier()}）。
     */
    public static <T> List<T> filterForCaller(List<T> original,
                                              String callingPackage,
                                              java.util.Set<String> targetLaunchers,
                                              Object requestedUser,
                                              Object currentUser,
                                              PackageNameResolver<T> resolver,
                                              FilterDecision decision) {
        if (!FilterDecision.isTargetLauncher(callingPackage, targetLaunchers)) {
            return original;
        }
        if (requestedUser == null || currentUser == null) {
            return original;
        }
        if (!requestedUser.equals(currentUser)) {
            return original;
        }
        return filter(original, resolver, decision);
    }

    /**
     * 按决策过滤列表。
     *
     * <p><b>不会修改</b> {@code original}：无变化时返回同一对象，有变化时返回新列表。
     *
     * @param original 原始列表
     * @param resolver 包名解析器
     * @param decision 过滤决策；null 表示不过滤
     */
    public static <T> List<T> filter(List<T> original,
                                     PackageNameResolver<T> resolver,
                                     FilterDecision decision) {
        if (original == null || original.isEmpty() || decision == null) {
            return original;
        }
        List<T> filtered = new ArrayList<>(original.size());
        boolean changed = false;
        for (T item : original) {
            String packageName = null;
            try {
                packageName = resolver == null ? null : resolver.packageNameOf(item);
            } catch (Throwable ignored) {
                // 单项解析失败按"保留"处理，不影响其余条目。
                packageName = null;
            }
            if (packageName != null && decision.decide(packageName) == FilterDecision.Result.HIDE) {
                changed = true;
                continue;
            }
            filtered.add(item);
        }
        return changed ? filtered : original;
    }
}
