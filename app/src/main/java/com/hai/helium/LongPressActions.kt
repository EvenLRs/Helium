package com.hai.helium

import com.hai.helium.action.ForceStopAction
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.ProtectedPackages

internal enum class LongPressActionKind {
    PIN_SHORTCUT,
    FORCE_STOP,
    BATCH_THAW,
}

internal data class LongPressMenuState(
    val canPinShortcut: Boolean = true,
    val canForceStop: Boolean,
    val forceStopDisabledReason: String? = null,
    val showBatchThaw: Boolean = false,
    val canBatchThaw: Boolean = false,
    val batchThawDisabledReason: String? = null,
    val batchThawNeedsChannelAuth: Boolean = false,
)

internal object LongPressActions {

    fun menuState(
        pkg: String,
        isSystemApp: Boolean,
        protection: ProtectedPackages.ProtectionSnapshot?,
        disabledReason: String,
        inFrozenZone: Boolean = false,
        thawEntryState: ThawEntryState? = null,
        thawDisabledReason: String? = null,
    ): LongPressMenuState {
        val level = ProtectedPackages.classify(pkg, isSystemApp, protection)
        val queryFailed = protection?.queryFailed == true
        val blocked = level == ProtectedPackages.ProtectionLevel.HARD || queryFailed
        val showBatch = inFrozenZone
        val canBatch = showBatch && (thawEntryState is ThawEntryState.Enabled || thawEntryState is ThawEntryState.ClickableNoChannel)
        val needsAuth = showBatch && thawEntryState is ThawEntryState.ClickableNoChannel
        val batchReason = if (showBatch && thawEntryState is ThawEntryState.Disabled) thawDisabledReason else null
        return LongPressMenuState(
            canPinShortcut = true,
            canForceStop = !blocked,
            forceStopDisabledReason = if (blocked) disabledReason else null,
            showBatchThaw = showBatch,
            canBatchThaw = canBatch,
            batchThawDisabledReason = batchReason,
            batchThawNeedsChannelAuth = needsAuth,
        )
    }

    /**
     * T9.1：长按菜单纯分发函数。
     * - 永不写入 ManagedStore / HiddenSet / ConfigStore。
     * - PIN_SHORTCUT 与 BATCH_THAW 零通道命令；FORCE_STOP 仅调用 ForceStopAction。
     */
    fun onLongPressAction(
        pkg: String,
        userId: Int,
        isSystemApp: Boolean,
        protection: ProtectedPackages.ProtectionSnapshot?,
        action: LongPressActionKind,
        onPinShortcut: (String) -> Unit,
        executor: PrivilegedExecutor?,
        onBatchThaw: () -> Unit = {},
    ): ForceStopAction.Outcome? {
        return when (action) {
            LongPressActionKind.PIN_SHORTCUT -> {
                onPinShortcut(pkg)
                null
            }
            LongPressActionKind.FORCE_STOP -> {
                ForceStopAction().run(pkg, userId, isSystemApp, protection, executor)
            }
            LongPressActionKind.BATCH_THAW -> {
                onBatchThaw()
                null
            }
        }
    }
}
