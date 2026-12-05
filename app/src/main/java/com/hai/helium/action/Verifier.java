package com.hai.helium.action;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.OperationTable;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;

/**
 * 真实状态读回验证器（T4.3 / A-R06 / N-R02）：不轻信命令退出码，一律以读回为准。
 */
public final class Verifier {

    private Verifier() {
    }

    public static ActionResult verifyApply(FreezeMethod method,
                                           String pkg,
                                           int userId,
                                           AppStateReader reader,
                                           PrivilegedExecutor executor,
                                           ExecResult cmdResult,
                                           boolean forceStopSent) {
        ChannelId ch = executor == null ? null : executor.channelId();
        boolean cmdAttempted = cmdResult != null;
        if (cmdResult != null) {
            if (cmdResult.status == ExecResult.Status.TIMEOUT) {
                return new ActionResult(ActionStatus.TIMEOUT, pkg, method, ch, null,
                        forceStopSent, false, false, true, cmdResult.stderrTail);
            }
            if (cmdResult.status == ExecResult.Status.CHANNEL_LOST) {
                return new ActionResult(ActionStatus.CHANNEL_LOST, pkg, method, ch, null,
                        forceStopSent, false, false, true, cmdResult.stderrTail);
            }
            if (cmdResult.status == ExecResult.Status.UNSUPPORTED) {
                return new ActionResult(ActionStatus.UNSUPPORTED, pkg, method, ch, null,
                        forceStopSent, false, false, false, cmdResult.stderrTail);
            }
            if (cmdResult.status == ExecResult.Status.PROTECTED) {
                return new ActionResult(ActionStatus.PROTECTED, pkg, method, ch, null,
                        forceStopSent, false, false, false, cmdResult.stderrTail);
            }
        }

        PackageState state = reader.read(pkg, userId, executor);
        if (state.exists == PackageState.Exists.MISSING) {
            return new ActionResult(ActionStatus.TARGET_MISSING, pkg, method, ch, state,
                    forceStopSent, false, false, cmdAttempted, "Package missing");
        }
        if (state.exists == PackageState.Exists.AMBIGUOUS || state.readFailed) {
            return new ActionResult(ActionStatus.UNKNOWN, pkg, method, ch, state,
                    forceStopSent, false, false, cmdAttempted, "State ambiguous");
        }

        boolean inTarget = isFrozenByMethod(state, method);
        boolean cmdOk = cmdResult != null && cmdResult.isOk();
        if (inTarget) {
            if (!cmdOk) {
                // 命令报失败但状态已变 → UNKNOWN（T4.3）
                return new ActionResult(ActionStatus.UNKNOWN, pkg, method, ch, state,
                        forceStopSent, false, false, cmdAttempted, "Command failed but target state observed");
            }
            boolean attributed = method != FreezeMethod.SUSPEND
                    || isHeliumOrShellOwner(state.suspendOwner);
            return new ActionResult(ActionStatus.OK, pkg, method, ch, state,
                    false, false, attributed, cmdAttempted, null);
        }

        return new ActionResult(ActionStatus.FAILED_UNCHANGED, pkg, method, ch, state,
                forceStopSent, true, false, cmdAttempted, cmdResult == null ? "Unchanged" : cmdResult.stderrTail);
    }

    public static ActionResult verifyUndo(FreezeMethod method,
                                          String pkg,
                                          int userId,
                                          AppStateReader reader,
                                          PrivilegedExecutor executor,
                                          ExecResult cmdResult) {
        ChannelId ch = executor == null ? null : executor.channelId();
        boolean cmdAttempted = cmdResult != null;
        if (cmdResult != null) {
            if (cmdResult.status == ExecResult.Status.TIMEOUT) {
                return new ActionResult(ActionStatus.TIMEOUT, pkg, method, ch, null,
                        false, false, false, true, cmdResult.stderrTail);
            }
            if (cmdResult.status == ExecResult.Status.CHANNEL_LOST) {
                return new ActionResult(ActionStatus.CHANNEL_LOST, pkg, method, ch, null,
                        false, false, false, true, cmdResult.stderrTail);
            }
            if (cmdResult.status == ExecResult.Status.UNSUPPORTED) {
                return new ActionResult(ActionStatus.UNSUPPORTED, pkg, method, ch, null,
                        false, false, false, false, cmdResult.stderrTail);
            }
        }

        PackageState state = reader.read(pkg, userId, executor);
        if (state.exists == PackageState.Exists.MISSING) {
            return new ActionResult(ActionStatus.TARGET_MISSING, pkg, method, ch, state,
                    false, false, false, cmdAttempted, "Package missing");
        }
        if (state.exists == PackageState.Exists.AMBIGUOUS || state.readFailed) {
            return new ActionResult(ActionStatus.UNKNOWN, pkg, method, ch, state,
                    false, false, false, cmdAttempted, "State ambiguous");
        }

        boolean stillFrozen = isFrozenByMethod(state, method);
        boolean cmdOk = cmdResult != null && cmdResult.isOk();

        if (method == FreezeMethod.SUSPEND) {
            if (!state.suspended) {
                if (!cmdOk) {
                    return new ActionResult(ActionStatus.UNKNOWN, pkg, method, ch, state,
                            false, true, false, cmdAttempted, "Command failed but not suspended");
                }
                return new ActionResult(ActionStatus.OK, pkg, method, ch, state,
                        false, true, true, cmdAttempted, null);
            }
            // R06: 仍 suspended 且所有者为另一方 → STILL_SUSPENDED_OTHER_OWNER
            if (state.suspendOwner != null && !isHeliumOrShellOwner(state.suspendOwner)) {
                return new ActionResult(ActionStatus.STILL_SUSPENDED_OTHER_OWNER, pkg, method, ch, state,
                        false, false, false, cmdAttempted, "Suspended by " + state.suspendOwner);
            }
            return new ActionResult(ActionStatus.FAILED_UNCHANGED, pkg, method, ch, state,
                    false, false, false, cmdAttempted, "Still suspended");
        }

        if (!stillFrozen) {
            if (!cmdOk) {
                return new ActionResult(ActionStatus.UNKNOWN, pkg, method, ch, state,
                        false, true, false, cmdAttempted, "Command failed but thawed");
            }
            return new ActionResult(ActionStatus.OK, pkg, method, ch, state,
                    false, true, true, cmdAttempted, null);
        }

        return new ActionResult(ActionStatus.FAILED_UNCHANGED, pkg, method, ch, state,
                false, false, false, cmdAttempted, cmdResult == null ? "Still frozen" : cmdResult.stderrTail);
    }

    public static boolean isFrozenByMethod(PackageState state, FreezeMethod method) {
        if (state == null || method == null) {
            return false;
        }
        switch (method) {
            case DISABLE:
                return state.isDisabled();
            case HIDE:
                return state.hidden;
            case SUSPEND:
                return state.suspended;
            default:
                return false;
        }
    }

    public static boolean isHeliumOrShellOwner(String owner) {
        if (owner == null || owner.isEmpty()) {
            return false;
        }
        return OperationTable.HELIUM_PACKAGE.equals(owner)
                || "android".equals(owner)
                || "com.android.shell".equals(owner)
                || "root".equals(owner);
    }
}
