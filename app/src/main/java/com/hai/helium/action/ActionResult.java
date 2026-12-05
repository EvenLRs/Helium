package com.hai.helium.action;

import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.platform.PackageState;

/**
 * 单应用操作的结构化结果。
 */
public final class ActionResult {

    public final ActionStatus status;
    public final String packageName;
    public final FreezeMethod method;
    public final ChannelId channel;
    public final PackageState observedState;
    /** Q-G：先强行停止后冻结失败时为 true，提示"已发出强行停止，但冻结未成功"。 */
    public final boolean forceStopSentApplyFailed;
    /** R06 / N-R02：SUSPEND 撤销时目标当前是否可启动（!suspended）。 */
    public final boolean launchableNow;
    /** R06 / N-R02：是否可明确归因本次状态变化由氦施加/撤销。 */
    public final boolean attributed;
    /** W3-R4-T03: 是否已向通道发出底层系统命令（区分预检未执行与发出后断连/超时/不明）。 */
    public final boolean commandIssued;
    public final String message;

    public ActionResult(ActionStatus status, String packageName, FreezeMethod method,
                        ChannelId channel, PackageState observedState,
                        boolean forceStopSentApplyFailed, boolean launchableNow,
                        boolean attributed, String message) {
        this(status, packageName, method, channel, observedState,
                forceStopSentApplyFailed, launchableNow, attributed, false, message);
    }

    public ActionResult(ActionStatus status, String packageName, FreezeMethod method,
                        ChannelId channel, PackageState observedState,
                        boolean forceStopSentApplyFailed, boolean launchableNow,
                        boolean attributed, boolean commandIssued, String message) {
        this.status = status;
        this.packageName = packageName;
        this.method = method;
        this.channel = channel;
        this.observedState = observedState;
        this.forceStopSentApplyFailed = forceStopSentApplyFailed;
        this.launchableNow = launchableNow;
        this.attributed = attributed;
        this.commandIssued = commandIssued;
        this.message = message;
    }

    public static ActionResult of(ActionStatus status, String pkg, FreezeMethod method, String message) {
        return new ActionResult(status, pkg, method, null, null, false, false, false, false, message);
    }

    public boolean isSuccess() {
        return status == ActionStatus.OK || status == ActionStatus.ALREADY_IN_STATE;
    }
}
