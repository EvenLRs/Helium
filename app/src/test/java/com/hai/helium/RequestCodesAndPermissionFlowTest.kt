package com.hai.helium

import com.hai.helium.managed.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestCodesAndPermissionFlowTest {

    @Test
    fun allRequestCodesFitWithinLower16Bits() {
        assertTrue(RequestCodes.ALL.isNotEmpty())
        for (code in RequestCodes.ALL) {
            assertTrue("requestCode $code must be non-negative", code >= 0)
            assertTrue("requestCode $code must be < 0x10000 for FragmentActivity", code < 0x10000)
            assertEquals(0, code and 0xFFFF0000.toInt())
        }
    }

    @Test
    fun api33FirstLaunchPermissionGrantedOrDeniedFinalizesAtMostOnceAndIgnoresLateCallback() {
        val sm = AutoFreezeEnableStateMachine()
        sm.startEnable()

        val eff1 = sm.afterUsageGrantAttempt(usageGranted = true, sdkInt = 34, hasPostNotifications = false)
        assertTrue(eff1 is AutoFreezeEnableStateMachine.Effect.RequestNotifPermission)
        val attempt = (eff1 as AutoFreezeEnableStateMachine.Effect.RequestNotifPermission).attemptId

        val eff2 = sm.onNotificationPermissionResult(attempt)
        assertTrue(eff2 is AutoFreezeEnableStateMachine.Effect.FinalizeEnable)
        assertEquals(1, sm.finalizeCount)

        // 重复或迟到回调绝不重复提交
        assertEquals(AutoFreezeEnableStateMachine.Effect.None, sm.onNotificationPermissionResult(attempt))
        assertEquals(1, sm.finalizeCount)
    }

    @Test
    fun cancelledFlowIgnoresLateNotificationCallbackAndKeepsDisabled() {
        val sm = AutoFreezeEnableStateMachine()
        sm.startEnable()
        val eff1 = sm.afterUsageGrantAttempt(usageGranted = true, sdkInt = 34, hasPostNotifications = false)
        val staleAttempt = (eff1 as AutoFreezeEnableStateMachine.Effect.RequestNotifPermission).attemptId

        sm.cancel()
        assertEquals(AutoFreezeEnableStateMachine.State.IDLE, sm.state)

        // 迟到回调到达时必须被丢弃
        assertEquals(AutoFreezeEnableStateMachine.Effect.None, sm.onNotificationPermissionResult(staleAttempt))
        assertEquals(0, sm.finalizeCount)
        assertEquals(AutoFreezeEnableStateMachine.State.IDLE, sm.state)
    }

    @Test
    fun alreadyGrantedOrApi32DoesNotRequestNotificationPermission() {
        val sm32 = AutoFreezeEnableStateMachine()
        sm32.startEnable()
        val eff32 = sm32.afterUsageGrantAttempt(usageGranted = true, sdkInt = 32, hasPostNotifications = false)
        assertTrue(eff32 is AutoFreezeEnableStateMachine.Effect.FinalizeEnable)
        assertEquals(1, sm32.finalizeCount)

        val smGranted = AutoFreezeEnableStateMachine()
        smGranted.startEnable()
        val effGranted = smGranted.afterUsageGrantAttempt(usageGranted = true, sdkInt = 34, hasPostNotifications = true)
        assertTrue(effGranted is AutoFreezeEnableStateMachine.Effect.FinalizeEnable)
        assertEquals(1, smGranted.finalizeCount)
    }

    @Test
    fun qjManualUsageSettingsWaitsForReturnBeforeNotifOrFinalize() {
        val sm = AutoFreezeEnableStateMachine()
        sm.startEnable()

        // appops 失败 → 进入手动引导弹窗
        assertEquals(
            AutoFreezeEnableStateMachine.Effect.None,
            sm.afterUsageGrantAttempt(usageGranted = false, sdkInt = 34, hasPostNotifications = false),
        )
        assertEquals(AutoFreezeEnableStateMachine.State.AWAITING_MANUAL_USAGE_CHOICE, sm.state)

        // 打开系统设置时，不请求通知、不 finalize
        assertEquals(AutoFreezeEnableStateMachine.Effect.OpenUsageSettings, sm.openManualUsageSettings())
        assertEquals(AutoFreezeEnableStateMachine.State.AWAITING_SETTINGS_RETURN, sm.state)
        assertEquals(0, sm.finalizeCount)

        // 分支 1：回到氦后仍未授权 → 询问是否降级继续；用户取消则结束
        assertEquals(
            AutoFreezeEnableStateMachine.Effect.None,
            sm.onResumeCheckUsage(realHasUsageAccess = false, sdkInt = 34, hasPostNotifications = false),
        )
        assertEquals(AutoFreezeEnableStateMachine.State.AWAITING_SETTINGS_RETURN_PROMPT, sm.state)

        // 用户明确选择继续（降级）→ 请求通知权限 → 完成且标降级
        val notifReq = sm.skipAndDegrade(sdkInt = 34, hasPostNotifications = false)
        assertTrue(notifReq is AutoFreezeEnableStateMachine.Effect.RequestNotifPermission)
        val fin = sm.onNotificationPermissionResult((notifReq as AutoFreezeEnableStateMachine.Effect.RequestNotifPermission).attemptId)
        assertTrue(fin is AutoFreezeEnableStateMachine.Effect.FinalizeEnable)
        assertEquals(1, sm.finalizeCount)

        // 分支 2：回到氦后已授权 → 走正常流程
        val smOk = AutoFreezeEnableStateMachine()
        smOk.startEnable()
        smOk.afterUsageGrantAttempt(usageGranted = false, sdkInt = 34, hasPostNotifications = true)
        smOk.openManualUsageSettings()
        val normalFin = smOk.onResumeCheckUsage(realHasUsageAccess = true, sdkInt = 34, hasPostNotifications = true)
        assertTrue(normalFin is AutoFreezeEnableStateMachine.Effect.FinalizeEnable)
        assertEquals(1, smOk.finalizeCount)
    }

    @Test
    fun postNotificationsAllowedAndDeniedMapDegradedStateAccurately() {
        assertFalse(
            AutoFreezeFlow.isDegradedAfterPermissionResult(
                timing = SettingsStore.AutoFreezeTiming.LEAVE,
                hasUsageAccess = true,
                sdkInt = 34,
                notifGranted = true,
            ),
        )
        assertTrue(
            AutoFreezeFlow.isDegradedAfterPermissionResult(
                timing = SettingsStore.AutoFreezeTiming.LEAVE,
                hasUsageAccess = true,
                sdkInt = 34,
                notifGranted = false,
            ),
        )
        assertTrue(
            AutoFreezeFlow.isDegradedAfterPermissionResult(
                timing = SettingsStore.AutoFreezeTiming.LEAVE,
                hasUsageAccess = false,
                sdkInt = 34,
                notifGranted = true,
            ),
        )
    }
}
