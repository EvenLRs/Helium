package com.hai.helium

import com.hai.helium.managed.SettingsStore
import com.hai.helium.restore.LeavePolicy

/**
 * FragmentActivity 要求所有 requestCode 必须小于 0x10000（低 16 位）。
 */
internal object RequestCodes {
    const val SHIZUKU_PERMISSION = 1001
    const val POST_NOTIFICATIONS = 1002

    val ALL = intArrayOf(
        SHIZUKU_PERMISSION,
        POST_NOTIFICATIONS,
    )
}

/**
 * 自动冻结开启 + Q-J 权限引导状态机（纯 Kotlin，可直接在 JVM 单测）。
 *
 * <p>保证：
 * - 跳转系统 Usage Access 设置后等待回到氦再重读真实状态，不提前请求通知、不写开关、不写 pending；
 * - 每次开启最多 finalize 一次；取消或旧代次迟到回调绝不误启用或重复登记。
 */
internal class AutoFreezeEnableStateMachine {

    enum class State {
        IDLE,
        CONFIRM_ENABLE,
        AWAITING_MANUAL_USAGE_CHOICE,
        AWAITING_SETTINGS_RETURN,
        AWAITING_SETTINGS_RETURN_PROMPT,
        AWAITING_NOTIF_PERMISSION,
        COMPLETED,
    }

    sealed class Effect {
        data object None : Effect()
        data object OpenUsageSettings : Effect()
        data class RequestNotifPermission(val attemptId: Long) : Effect()
        data class FinalizeEnable(val attemptId: Long) : Effect()
    }

    var state: State = State.IDLE
        private set
    var attemptId: Long = 0L
        private set
    var finalizeCount: Int = 0
        private set

    fun startEnable() {
        attemptId++
        state = State.CONFIRM_ENABLE
    }

    fun afterUsageGrantAttempt(
        usageGranted: Boolean,
        sdkInt: Int,
        hasPostNotifications: Boolean,
    ): Effect {
        if (state != State.CONFIRM_ENABLE) return Effect.None
        if (!usageGranted) {
            state = State.AWAITING_MANUAL_USAGE_CHOICE
            return Effect.None
        }
        return proceedToNotifOrFinalize(sdkInt, hasPostNotifications)
    }

    fun openManualUsageSettings(): Effect {
        if (state != State.AWAITING_MANUAL_USAGE_CHOICE) return Effect.None
        state = State.AWAITING_SETTINGS_RETURN
        return Effect.OpenUsageSettings
    }

    fun skipAndDegrade(sdkInt: Int, hasPostNotifications: Boolean): Effect {
        if (state != State.AWAITING_MANUAL_USAGE_CHOICE && state != State.AWAITING_SETTINGS_RETURN_PROMPT) {
            return Effect.None
        }
        return proceedToNotifOrFinalize(sdkInt, hasPostNotifications)
    }

    fun onResumeCheckUsage(
        realHasUsageAccess: Boolean,
        sdkInt: Int,
        hasPostNotifications: Boolean,
    ): Effect {
        if (state != State.AWAITING_SETTINGS_RETURN) return Effect.None
        if (realHasUsageAccess) {
            return proceedToNotifOrFinalize(sdkInt, hasPostNotifications)
        }
        state = State.AWAITING_SETTINGS_RETURN_PROMPT
        return Effect.None
    }

    fun onNotificationPermissionResult(callbackAttemptId: Long): Effect {
        if (state != State.AWAITING_NOTIF_PERMISSION || callbackAttemptId != attemptId) {
            return Effect.None
        }
        state = State.COMPLETED
        finalizeCount++
        return Effect.FinalizeEnable(attemptId)
    }

    fun cancel() {
        attemptId++
        state = State.IDLE
    }

    private fun proceedToNotifOrFinalize(sdkInt: Int, hasPostNotifications: Boolean): Effect {
        if (sdkInt >= 33 && !hasPostNotifications) {
            state = State.AWAITING_NOTIF_PERMISSION
            return Effect.RequestNotifPermission(attemptId)
        }
        state = State.COMPLETED
        finalizeCount++
        return Effect.FinalizeEnable(attemptId)
    }
}

internal object AutoFreezeFlow {
    fun isDegradedAfterPermissionResult(
        timing: SettingsStore.AutoFreezeTiming,
        hasUsageAccess: Boolean,
        sdkInt: Int,
        notifGranted: Boolean,
    ): Boolean = LeavePolicy.resolve(timing, hasUsageAccess, sdkInt, notifGranted).degraded
}
