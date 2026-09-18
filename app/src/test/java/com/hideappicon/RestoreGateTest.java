package com.hideappicon;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * {@link RestoreGate} 回归测试：覆盖"全部恢复"入口的实际 UI 决策路径
 * （MainActivity.confirmRestoreAll 的拦截判断）。
 *
 * <p>关键回归场景（Leader 复审）：
 * 已确认空集发起隐藏 → 远程保存失败 + 补偿失败 → configUnconfirmed=true 且镜像为空——
 * 此时<b>不得</b>以"隐藏记录为 0"拦截，必须允许二次确认后提交空集。
 */
public class RestoreGateTest {

    @Test
    public void confirmedAndEmptyStaysNothingToRestore() {
        // 正常已确认空集：保留原行为。
        assertEquals(RestoreGate.Decision.NOTHING_TO_RESTORE,
                RestoreGate.decide(0, false));
    }

    @Test
    public void confirmedWithRecordsShowsConfirm() {
        assertEquals(RestoreGate.Decision.SHOW_CONFIRM,
                RestoreGate.decide(3, false));
    }

    @Test
    public void unconfirmedWithEmptyMirrorStillShowsConfirm() {
        // 未确认 + 镜像 0：镜像 0 不代表远端实际隐藏 0 个，不得拦截。
        assertEquals(RestoreGate.Decision.SHOW_CONFIRM,
                RestoreGate.decide(0, true));
    }

    @Test
    public void unconfirmedWithRecordsShowsConfirm() {
        assertEquals(RestoreGate.Decision.SHOW_CONFIRM,
                RestoreGate.decide(2, true));
    }
}
