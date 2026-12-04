package com.hai.helium

import com.hai.helium.action.ForceStopAction
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.ProtectedPackages

internal enum class LongPressActionKind {
    PIN_SHORTCUT,
    FORCE_STOP,
}

internal data class LongPressMenuState(
    val canPinShortcut: Boolean = true,
    val canForceStop: Boolean,
    val forceStopDisabledReason: String? = null,
)

internal object LongPressActions {

    fun menuState(
        pkg: String,
        isSystemApp: Boolean,
        protection: ProtectedPackages.ProtectionSnapshot?,
        disabledReason: String,
    ): LongPressMenuState {
        val level = ProtectedPackages.classify(pkg, isSystemApp, protection)
        val queryFailed = protection?.queryFailed == true
        val blocked = level == ProtectedPackages.ProtectionLevel.HARD || queryFailed
        return LongPressMenuState(
            canPinShortcut = true,
            canForceStop = !blocked,
            forceStopDisabledReason = if (blocked) disabledReason else null,
        )
    }

    /**
     * T9.1：长按菜单纯分发函数。
     * - 永不写入 ManagedStore / HiddenSet / ConfigStore。
     * - PIN_SHORTCUT 零通道命令；FORCE_STOP 仅调用 ForceStopAction。
     */
    fun onLongPressAction(
        pkg: String,
        userId: Int,
        isSystemApp: Boolean,
        protection: ProtectedPackages.ProtectionSnapshot?,
        action: LongPressActionKind,
        onPinShortcut: (String) -> Unit,
        executor: PrivilegedExecutor?,
    ): ForceStopAction.Outcome? {
        return when (action) {
            LongPressActionKind.PIN_SHORTCUT -> {
                onPinShortcut(pkg)
                null
            }
            LongPressActionKind.FORCE_STOP -> {
                ForceStopAction().run(pkg, userId, isSystemApp, protection, executor)
            }
        }
    }
}
