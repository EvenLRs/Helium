package com.hideappicon;

/**
 * "全部恢复"入口的决策（纯逻辑，可单元测试）。
 *
 * <p><b>规则</b>：
 * <ul>
 *   <li>已确认状态且隐藏记录为 0 → 无需恢复（保持原行为）；</li>
 *   <li>未确认状态（上次保存结果未知）→ <b>无论镜像计数</b>都允许进入二次确认并提交空集——
 *       提交空集是重新提交用户意图、以一次成功的远程 commit 解除未知的途径；
 *       镜像计数为 0 <b>不代表</b>远端实际隐藏 0 个应用。</li>
 * </ul>
 */
public final class RestoreGate {

    public enum Decision {
        /** 无需恢复（已确认且无隐藏记录）。 */
        NOTHING_TO_RESTORE,
        /** 进入二次确认（未确认状态必须始终允许提交空集）。 */
        SHOW_CONFIRM
    }

    private RestoreGate() {
    }

    /**
     * @param hiddenCount  界面持有的镜像隐藏记录数（最后确认值，不代表远端实际数量）
     * @param unconfirmed  true 表示上次保存结果未确认（框架侧状态未知）
     */
    public static Decision decide(int hiddenCount, boolean unconfirmed) {
        if (unconfirmed) {
            return Decision.SHOW_CONFIRM;
        }
        return hiddenCount == 0 ? Decision.NOTHING_TO_RESTORE : Decision.SHOW_CONFIRM;
    }
}
