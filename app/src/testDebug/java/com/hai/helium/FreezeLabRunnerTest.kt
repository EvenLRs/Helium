package com.hai.helium

import com.hai.helium.action.ActionStatus
import com.hai.helium.action.FreezeEngine
import com.hai.helium.action.OperationCoordinator
import com.hai.helium.action.QuarantineTracker
import com.hai.helium.exec.ExecResult
import com.hai.helium.exec.FakeExecutor
import com.hai.helium.exec.Operation
import com.hai.helium.exec.PackageStateData
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedStore
import com.hai.helium.platform.AppStateReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class FreezeLabRunnerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun setupStateMachine(initialEnabled: Int): Triple<ManagedStore, FreezeEngine, Pair<AppStateReader, FakeExecutor>> {
        val store = ManagedStore(File(tmp.root, "managed_v1.json"))
        val quarantine = QuarantineTracker()
        val coord = OperationCoordinator(store, quarantine) { 1000L }
        val enabled = AtomicInteger(initialEnabled)
        val reader = AppStateReader(
            { AppStateReader.PublicQueryResult(true, true, true, enabled.get(), false, false) },
            true,
        )
        val exec = FakeExecutor.root()
        exec.setHandler { op ->
            when (op.kind) {
                Operation.Kind.READ_STATE -> ExecResult(
                    ExecResult.Status.OK, 0, "", "", -1,
                    PackageStateData(true, true, false, enabled.get(), false, null, "PARSED"), 0,
                )
                Operation.Kind.APPLY -> {
                    enabled.set(3)
                    ExecResult.ok()
                }
                Operation.Kind.UNDO -> {
                    enabled.set(if (op.origEnabledRaw != null && op.origEnabledRaw == 0) 0 else 1)
                    ExecResult.ok()
                }
                else -> ExecResult.ok()
            }
        }
        val engine = FreezeEngine(coord, reader, quarantine) { 1000L }
        return Triple(store, engine, reader to exec)
    }

    @Test
    fun labPathRestoresDefaultZeroToThreeToZero() {
        val (store, engine, pair) = setupStateMachine(initialEnabled = 0)
        val (reader, exec) = pair
        val pkg = TestTargets.PACKAGES.first()

        val applyPlan = FreezeLabRunner.prepareOp(pkg, apply = true, FreezeMethod.DISABLE, null)
        val applyOut = FreezeLabRunner.executeOp(engine, reader, pkg, true, applyPlan, true, exec)
        assertEquals(ActionStatus.OK, applyOut.result.status)
        assertEquals(3, applyOut.observedEnabledSetting)
        assertEquals(0, store.load().entries[pkg]?.origEnabledRaw)

        val trusted = FreezeLabRunner.findTrustedEntry(store, pkg)
        val undoPlan = FreezeLabRunner.prepareOp(pkg, apply = false, FreezeMethod.DISABLE, trusted)
        assertEquals(0, undoPlan.op.origEnabledRaw)
        assertTrue(undoPlan.cmdStr.contains("default-state"))

        val undoOut = FreezeLabRunner.executeOp(engine, reader, pkg, false, undoPlan, true, exec)
        assertEquals(ActionStatus.OK, undoOut.result.status)
        assertEquals(0, undoOut.observedEnabledSetting)
    }

    @Test
    fun labPathRestoresEnabledOneToThreeToOne() {
        val (store, engine, pair) = setupStateMachine(initialEnabled = 1)
        val (reader, exec) = pair
        val pkg = TestTargets.PACKAGES.first()

        val applyPlan = FreezeLabRunner.prepareOp(pkg, apply = true, FreezeMethod.DISABLE, null)
        val applyOut = FreezeLabRunner.executeOp(engine, reader, pkg, true, applyPlan, true, exec)
        assertEquals(ActionStatus.OK, applyOut.result.status)
        assertEquals(3, applyOut.observedEnabledSetting)
        assertEquals(1, store.load().entries[pkg]?.origEnabledRaw)

        val trusted = FreezeLabRunner.findTrustedEntry(store, pkg)
        val undoPlan = FreezeLabRunner.prepareOp(pkg, apply = false, FreezeMethod.DISABLE, trusted)
        assertEquals(1, undoPlan.op.origEnabledRaw)

        val undoOut = FreezeLabRunner.executeOp(engine, reader, pkg, false, undoPlan, true, exec)
        assertEquals(ActionStatus.OK, undoOut.result.status)
        assertEquals(1, undoOut.observedEnabledSetting)
    }

    @Test
    fun labPathWithoutLedgerUsesConservativeEnableAndNotesUntrusted() {
        val (store, engine, pair) = setupStateMachine(initialEnabled = 3)
        val (reader, exec) = pair
        val pkg = TestTargets.PACKAGES.first()

        assertNull(FreezeLabRunner.findTrustedEntry(store, pkg))
        val undoPlan = FreezeLabRunner.prepareOp(pkg, apply = false, FreezeMethod.DISABLE, null)
        assertNull(undoPlan.op.origEnabledRaw)
        assertEquals("无可信原值、保守启用", undoPlan.note)
        assertTrue(undoPlan.cmdStr.contains("'enable'"))

        val undoOut = FreezeLabRunner.executeOp(engine, reader, pkg, false, undoPlan, true, exec)
        assertEquals(ActionStatus.OK, undoOut.result.status)
        assertEquals(1, undoOut.observedEnabledSetting)
        assertTrue(undoOut.summary.contains("无可信原值、保守启用"))
    }

    @Test
    fun labApplyPreservesExistingIconHidden() {
        val (store, engine, pair) = setupStateMachine(initialEnabled = 0)
        val (reader, exec) = pair
        val pkg = TestTargets.PACKAGES.first()

        store.commit(
            store.load().toBuilder()
                .putEntry(
                    com.hai.helium.managed.ManagedEntry.builder(pkg)
                        .iconHidden(true)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(com.hai.helium.managed.AppliedState.THAWED)
                        .thawed(true)
                        .thawedAtMs(4321L)
                        .build()
                )
                .buildForCommit()
        )

        val existingEntry = store.load().entries[pkg]
        val applyPlan = FreezeLabRunner.prepareOp(pkg, apply = true, FreezeMethod.DISABLE, existingEntry)
        val applyOut = FreezeLabRunner.executeOp(engine, reader, pkg, true, applyPlan, true, exec)
        assertEquals(ActionStatus.OK, applyOut.result.status)

        val after = store.load().entries[pkg]
        assertTrue("FreezeLab apply must preserve iconHidden", after?.iconHidden == true)
        assertEquals(4321L, after?.thawedAtMs)
    }
}
