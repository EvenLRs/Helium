package com.hai.helium

import com.hai.helium.action.ForceStopAction
import com.hai.helium.exec.FakeExecutor
import com.hai.helium.exec.Operation
import com.hai.helium.managed.ProtectedPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongPressActionTest {

    @Test
    fun hardProtectedAppDisablesForceStopAndPinShortcutIssuesZeroChannelCommands() {
        val prot = ProtectedPackages.ProtectionSnapshot.of(setOf("com.android.systemui"), false)
        val state = LongPressActions.menuState(
            pkg = "com.android.systemui",
            isSystemApp = true,
            protection = prot,
            disabledReason = "受保护的应用不能强行停止",
        )
        assertTrue(state.canPinShortcut)
        assertFalse(state.canForceStop)
        assertEquals("受保护的应用不能强行停止", state.forceStopDisabledReason)

        val exec = FakeExecutor.root()
        var pinned: String? = null
        val pinRes = LongPressActions.onLongPressAction(
            pkg = "com.android.systemui",
            userId = 0,
            isSystemApp = true,
            protection = prot,
            action = LongPressActionKind.PIN_SHORTCUT,
            onPinShortcut = { pinned = it },
            executor = exec,
        )
        assertNull(pinRes)
        assertEquals("com.android.systemui", pinned)
        assertTrue(exec.recorded().isEmpty())
    }

    @Test
    fun forceStopOnlyInvokesForceStopWithoutMutatingOtherOperations() {
        val prot = ProtectedPackages.ProtectionSnapshot.of(emptySet(), false)
        val exec = FakeExecutor.root()
        val outcome = LongPressActions.onLongPressAction(
            pkg = "com.example.a",
            userId = 0,
            isSystemApp = false,
            protection = prot,
            action = LongPressActionKind.FORCE_STOP,
            onPinShortcut = {},
            executor = exec,
        )
        assertNotNull(outcome)
        assertEquals(ForceStopAction.ResultStatus.SENT, outcome!!.status)
        assertEquals(1, exec.recorded().size)
        assertEquals(Operation.Kind.FORCE_STOP, exec.recorded()[0].kind)
    }

    @Test
    fun batchThawMenuOnlyVisibleInFrozenZoneAndIssuesZeroChannelCommands() {
        val prot = ProtectedPackages.ProtectionSnapshot.of(emptySet(), false)
        val stashState = LongPressActions.menuState(
            pkg = "com.example.stash",
            isSystemApp = false,
            protection = prot,
            disabledReason = "protected",
            inFrozenZone = false,
            thawEntryState = ThawEntryState.Enabled(2, 0),
            thawDisabledReason = null,
        )
        assertFalse(stashState.showBatchThaw)
        assertFalse(stashState.canBatchThaw)

        val frozenEnabled = LongPressActions.menuState(
            pkg = "com.example.frozen",
            isSystemApp = false,
            protection = prot,
            disabledReason = "protected",
            inFrozenZone = true,
            thawEntryState = ThawEntryState.Enabled(2, 0),
            thawDisabledReason = null,
        )
        assertTrue(frozenEnabled.showBatchThaw)
        assertTrue(frozenEnabled.canBatchThaw)
        assertFalse(frozenEnabled.batchThawNeedsChannelAuth)
        assertNull(frozenEnabled.batchThawDisabledReason)

        val frozenNoChannel = LongPressActions.menuState(
            pkg = "com.example.frozen",
            isSystemApp = false,
            protection = prot,
            disabledReason = "protected",
            inFrozenZone = true,
            thawEntryState = ThawEntryState.ClickableNoChannel,
            thawDisabledReason = null,
        )
        assertTrue(frozenNoChannel.showBatchThaw)
        assertTrue(frozenNoChannel.canBatchThaw)
        assertTrue(frozenNoChannel.batchThawNeedsChannelAuth)

        val frozenDisabled = LongPressActions.menuState(
            pkg = "com.example.frozen",
            isSystemApp = false,
            protection = prot,
            disabledReason = "protected",
            inFrozenZone = true,
            thawEntryState = ThawEntryState.Disabled(ThawDisabledReason.ALL_ALREADY_THAWED),
            thawDisabledReason = "全部应用均已解冻",
        )
        assertTrue(frozenDisabled.showBatchThaw)
        assertFalse(frozenDisabled.canBatchThaw)
        assertEquals("全部应用均已解冻", frozenDisabled.batchThawDisabledReason)

        val exec = FakeExecutor.root()
        var entered = false
        val out = LongPressActions.onLongPressAction(
            pkg = "com.example.frozen",
            userId = 0,
            isSystemApp = false,
            protection = prot,
            action = LongPressActionKind.BATCH_THAW,
            onPinShortcut = {},
            executor = exec,
            onBatchThaw = { entered = true },
        )
        assertNull(out)
        assertTrue(entered)
        assertTrue(exec.recorded().isEmpty())
    }
}
