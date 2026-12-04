package com.hai.helium

import com.hai.helium.action.ActionOrchestrator
import com.hai.helium.action.FreezeEngine
import com.hai.helium.action.OperationCoordinator
import com.hai.helium.action.QuarantineTracker
import com.hai.helium.action.TransitionPlanner
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.ExecResult
import com.hai.helium.exec.FakeExecutor
import com.hai.helium.exec.Operation
import com.hai.helium.exec.PackageStateData
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.ManagedView
import com.hai.helium.managed.PendingFreeze
import com.hai.helium.managed.ProtectedPackages
import com.hai.helium.managed.SettingsStore
import com.hai.helium.platform.AppStateReader
import com.hai.helium.platform.IconHideStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ManageExplicitRefreezeTest {

    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private class FakeIconHide : IconHideStrategy {
        var remote = HiddenSet()
        override fun status() = IconHideStrategy.Status.AVAILABLE
        override fun dependsOnLsposed() = true
        override fun load(): ConfigStore.Snapshot {
            val c = ConfigStore.Snapshot::class.java.getDeclaredConstructor(
                HiddenSet::class.java, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            )
            c.isAccessible = true
            return c.newInstance(HiddenSet(remote.snapshot()), true, false, false)
        }
        override fun save(hidden: HiddenSet): ConfigStore.SaveResult {
            remote = HiddenSet(hidden.snapshot())
            val c = ConfigStore.SaveResult::class.java.getDeclaredConstructor(
                ConfigStore.SaveStatus::class.java, String::class.java,
            )
            c.isAccessible = true
            return c.newInstance(ConfigStore.SaveStatus.SUCCESS, null)
        }
    }

    @Test
    fun draftGenerationUndoAndConfirmNamesForExternallyThawed() {
        val entry = ManagedEntry.builder("com.ext")
            .label("ExtApp")
            .iconHidden(false)
            .frozen(true)
            .frozenBy(FreezeMethod.DISABLE)
            .applied(AppliedState.EXTERNALLY_THAWED)
            .origEnabledRaw(0)
            .build()
        val orig = mapOf("com.ext" to entry)

        // Draft with explicitRefreeze includes unchanged switches
        val changes = ManageDraft.buildChanges(
            originalEntries = orig,
            missingPackages = emptySet(),
            draftOverrides = emptyMap(),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = setOf("com.ext"),
        )
        assertEquals(1, changes.size)
        assertTrue(changes[0].explicitRefreeze)
        val plan = TransitionPlanner.plan(changes)
        assertEquals(1, plan.step2ApplyFreeze.size)

        // Confirm dialog display names
        val names = ManageDraft.resolveExplicitRefreezeDisplayNames(
            orig, mapOf("com.ext" to "ExtApp"), changes,
        )
        assertEquals(listOf("ExtApp"), names)

        // Undo removes it from draft
        val afterUndo = ManageDraft.buildChanges(
            originalEntries = orig,
            missingPackages = emptySet(),
            draftOverrides = emptyMap(),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = emptySet(),
        )
        assertTrue(afterUndo.isEmpty())
    }

    @Test
    fun saveExplicitRefreezeRunsForceStopThenApplyAndResamplesOrigEnabledRaw() {
        val store = ManagedStore(File(tmp.root, "managed_v1.json"))
        val initial = ManagedEntry.builder("com.ext")
            .label("ExtApp")
            .iconHidden(false)
            .frozen(true)
            .frozenBy(FreezeMethod.DISABLE)
            .applied(AppliedState.EXTERNALLY_THAWED)
            .origEnabledRaw(0) // old sampled value was 0
            .build()
        store.commit(store.load().toBuilder().putEntry(initial).buildForCommit())

        var currentEnabled = 1 // externally changed to 1
        val opSequence = mutableListOf<Operation.Kind>()
        val reader = AppStateReader(
            { _ -> AppStateReader.PublicQueryResult(true, true, true, currentEnabled, false, false) },
            true,
        )
        val exec = FakeExecutor.root()
        exec.setHandler { op ->
            opSequence.add(op.kind)
            when (op.kind) {
                Operation.Kind.READ_STATE -> ExecResult(
                    ExecResult.Status.OK, 0, "", "", 0,
                    PackageStateData(true, true, false, currentEnabled, false, null, "PARSED"), 0,
                )
                Operation.Kind.APPLY -> {
                    currentEnabled = 3
                    ExecResult.ok()
                }
                else -> ExecResult.ok()
            }
        }

        val q = QuarantineTracker()
        val coord = OperationCoordinator(store, q) { 5000L }
        val engine = FreezeEngine(coord, reader, q) { 5000L }
        val orch = ActionOrchestrator(coord, FakeIconHide(), engine, reader, null)

        val changes = ManageDraft.buildChanges(
            originalEntries = store.load().entries,
            missingPackages = emptySet(),
            draftOverrides = emptyMap(),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = setOf("com.ext"),
        )
        orch.execute(
            TransitionPlanner.plan(changes),
            0, FreezeMethod.DISABLE, true, // Q-G forceStopOnFreeze=true
            ProtectedPackages.ProtectionSnapshot.of(emptySet(), false), exec, null,
        )

        val fsIdx = opSequence.indexOf(Operation.Kind.FORCE_STOP)
        val applyIdx = opSequence.indexOf(Operation.Kind.APPLY)
        assertTrue(fsIdx >= 0 && applyIdx > fsIdx)

        val updated = store.load().entries["com.ext"]!!
        assertEquals(AppliedState.FROZEN, updated.applied)
        assertFalse(updated.thawed)
        assertEquals(1, updated.origEnabledRaw) // resampled from 1, not old 0

        // Still excluded from batch one-click freeze (PendingFreeze)
        val view = ManagedView.build(HiddenSet(), store.load(), emptySet())
        assertTrue(PendingFreeze.compute(view).isEmpty())
    }

    @Test
    fun refreezeAvailabilityDistinguishesThreeReasonsAndAllowsUndoAfterDisconnect() {
        assertEquals(
            RefreezeAvailability.NO_METHOD,
            ManageDraft.evaluateRefreezeExternal(
                null,
                ChannelStatus(
                    ChannelAvailability.READY,
                    FakeExecutor.root().capabilities(),
                    ChannelId.ROOT,
                    true,
                    false,
                    ChannelAvailability.SHIZUKU_NOT_INSTALLED,
                    -1,
                ),
            ),
        )
        val noChannel = ChannelStatus(
            ChannelAvailability.SHIZUKU_NOT_RUNNING,
            null,
            null,
            false,
            false,
            ChannelAvailability.SHIZUKU_NOT_RUNNING,
            -1,
        )
        assertEquals(
            RefreezeAvailability.NO_CHANNEL,
            ManageDraft.evaluateRefreezeExternal(FreezeMethod.DISABLE, noChannel),
        )
        assertFalse(ManageDraft.canRefreezeExternal(FreezeMethod.DISABLE, noChannel))

        val readyAdbShizuku = ChannelStatus(
            ChannelAvailability.READY,
            FakeExecutor.shizukuAdb().capabilities(),
            ChannelId.SHIZUKU_ADB,
            false,
            false,
            ChannelAvailability.READY,
            2000,
        )
        assertEquals(
            RefreezeAvailability.METHOD_UNSUPPORTED,
            ManageDraft.evaluateRefreezeExternal(FreezeMethod.HIDE, readyAdbShizuku),
        )
        assertEquals(
            RefreezeAvailability.AVAILABLE,
            ManageDraft.evaluateRefreezeExternal(FreezeMethod.DISABLE, readyAdbShizuku),
        )

        // Local undo from draft works even when channel is disconnected
        val ext = ManagedEntry.builder("com.ext")
            .label("ExtApp")
            .frozen(true)
            .frozenBy(FreezeMethod.DISABLE)
            .applied(AppliedState.EXTERNALLY_THAWED)
            .build()
        val afterUndo = ManageDraft.buildChanges(
            originalEntries = mapOf("com.ext" to ext),
            missingPackages = emptySet(),
            draftOverrides = emptyMap(),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = emptySet(),
        )
        assertTrue(
            ManageDraft.resolveExplicitRefreezeDisplayNames(
                mapOf("com.ext" to ext), mapOf("com.ext" to "ExtApp"), afterUndo,
            ).isEmpty(),
        )
    }

    @Test
    fun explicitRefreezeMarksUnknownWhenExternallyRefrozenBeforeSave() {
        val store = ManagedStore(File(tmp.root, "managed_v1.json"))
        val initial = ManagedEntry.builder("com.ext")
            .label("ExtApp")
            .frozen(true)
            .frozenBy(FreezeMethod.DISABLE)
            .applied(AppliedState.EXTERNALLY_THAWED)
            .origEnabledRaw(0)
            .build()
        store.commit(store.load().toBuilder().putEntry(initial).buildForCommit())

        // Externally re-frozen (enabled=3) before Save
        val reader = AppStateReader(
            { _ -> AppStateReader.PublicQueryResult(true, true, true, 3, false, false) },
            true,
        )
        val exec = FakeExecutor.root()
        exec.setHandler { op ->
            if (op.kind == Operation.Kind.READ_STATE) {
                ExecResult(
                    ExecResult.Status.OK, 0, "", "", 0,
                    PackageStateData(true, true, false, 3, false, null, "PARSED"), 0,
                )
            } else {
                ExecResult.ok()
            }
        }

        val q = QuarantineTracker()
        val coord = OperationCoordinator(store, q) { 5000L }
        val engine = FreezeEngine(coord, reader, q) { 5000L }
        val orch = ActionOrchestrator(coord, FakeIconHide(), engine, reader, null)

        val changes = ManageDraft.buildChanges(
            originalEntries = store.load().entries,
            missingPackages = emptySet(),
            draftOverrides = emptyMap(),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = setOf("com.ext"),
        )
        val res = orch.execute(
            TransitionPlanner.plan(changes),
            0, FreezeMethod.DISABLE, true,
            ProtectedPackages.ProtectionSnapshot.of(emptySet(), false), exec, null,
        )

        assertEquals(com.hai.helium.action.ActionStatus.UNKNOWN, res.appOutcomes["com.ext"]?.step2Result?.status)
        val after = store.load().entries["com.ext"]!!
        assertEquals(AppliedState.UNKNOWN, after.applied)
    }

    @Test
    fun explicitRefreezeCrossDimensionRefrozenZeroForceStopZeroApply() {
        val store = ManagedStore(File(tmp.root, "managed_v1.json"))
        val initial = ManagedEntry.builder("com.ext.cross")
            .label("CrossExt")
            .frozen(true)
            .frozenBy(FreezeMethod.SUSPEND)
            .applied(AppliedState.EXTERNALLY_THAWED)
            .build()
        store.commit(store.load().toBuilder().putEntry(initial).buildForCommit())

        // Externally re-suspended (suspended=true), while current global method is DISABLE (enabled=0)
        val reader = AppStateReader(
            { _ -> AppStateReader.PublicQueryResult(true, true, true, 0, true, false) },
            true,
        )
        var forceStopCount = 0
        var applyCount = 0
        val exec = FakeExecutor.root()
        exec.setHandler { op ->
            when (op.kind) {
                Operation.Kind.READ_STATE -> ExecResult(
                    ExecResult.Status.OK, 0, "", "", 0,
                    PackageStateData(true, true, false, 0, true, "com.other", "PARSED"), 0,
                )
                Operation.Kind.FORCE_STOP -> {
                    forceStopCount++
                    ExecResult.ok()
                }
                Operation.Kind.APPLY -> {
                    applyCount++
                    ExecResult.ok()
                }
                else -> ExecResult.ok()
            }
        }

        val q = QuarantineTracker()
        val coord = OperationCoordinator(store, q) { 5000L }
        val engine = FreezeEngine(coord, reader, q) { 5000L }
        val orch = ActionOrchestrator(coord, FakeIconHide(), engine, reader, null)

        val changes = ManageDraft.buildChanges(
            originalEntries = store.load().entries,
            missingPackages = emptySet(),
            draftOverrides = emptyMap(),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
            explicitRefreezePkgs = setOf("com.ext.cross"),
        )
        val res = orch.execute(
            TransitionPlanner.plan(changes),
            0, FreezeMethod.DISABLE, true,
            ProtectedPackages.ProtectionSnapshot.of(emptySet(), false), exec, null,
        )

        assertEquals(0, forceStopCount)
        assertEquals(0, applyCount)
        assertEquals(com.hai.helium.action.ActionStatus.UNKNOWN, res.appOutcomes["com.ext.cross"]?.step2Result?.status)
        assertEquals(AppliedState.UNKNOWN, store.load().entries["com.ext.cross"]?.applied)
    }

    @Test
    fun batchResultSummaryShowsUnconfirmedNotSuccessForPureExplicitRefreezeUnknownAndMixed() {
        val okRes = com.hai.helium.action.ActionResult.of(
            com.hai.helium.action.ActionStatus.OK, "com.ok", FreezeMethod.DISABLE, null,
        )
        val preflightUnknownRes = com.hai.helium.action.ActionResult.of(
            com.hai.helium.action.ActionStatus.UNKNOWN,
            "com.ext",
            FreezeMethod.DISABLE,
            "Externally refrozen or unconfirmed before explicit refreeze",
        )
        val issuedUnknownRes = com.hai.helium.action.ActionResult(
            com.hai.helium.action.ActionStatus.UNKNOWN,
            "com.cmdunk",
            FreezeMethod.DISABLE,
            ChannelId.ROOT,
            null,
            false,
            false,
            false,
            true, // commandIssued
            "State ambiguous",
        )

        val pureBatch = ActionOrchestrator.BatchResult(
            null, null, null,
            mapOf("com.ext" to ActionOrchestrator.AppOutcome("com.ext", true, preflightUnknownRes, true, false, false)),
            emptySet(), false,
        )
        val cSave = ConfigStore.SaveResult::class.java.getDeclaredConstructor(
            ConfigStore.SaveStatus::class.java, String::class.java,
        )
        cSave.isAccessible = true
        val pureOutcome = SaveOutcome(cSave.newInstance(ConfigStore.SaveStatus.SUCCESS, null), false, null, pureBatch)
        assertFalse(ManageDraft.isBatchAllSucceeded(pureOutcome))
        val pureSummary = ManageDraft.summarizeBatchOutcome(
            pureOutcome, emptyMap(), mapOf("com.ext" to "ExtApp"),
        )
        assertFalse(pureSummary.allSucceeded)
        assertEquals(1, pureSummary.items.size)
        assertEquals(BatchItemStatus.UNCONFIRMED_NOT_EXECUTED, pureSummary.items[0].status)
        assertEquals(setOf("com.ext"), pureSummary.failedOrUnconfirmedPackages)

        val mixedBatch = ActionOrchestrator.BatchResult(
            null, null, null,
            linkedMapOf(
                "com.ok" to ActionOrchestrator.AppOutcome("com.ok", true, okRes, true, false, false),
                "com.cmdunk" to ActionOrchestrator.AppOutcome("com.cmdunk", true, issuedUnknownRes, true, false, false),
            ),
            emptySet(), false,
        )
        val mixedOutcome = SaveOutcome(cSave.newInstance(ConfigStore.SaveStatus.SUCCESS, null), false, null, mixedBatch)
        val mixedSummary = ManageDraft.summarizeBatchOutcome(
            mixedOutcome, emptyMap(), mapOf("com.ok" to "OkApp", "com.cmdunk" to "CmdUnkApp"),
        )
        assertFalse(mixedSummary.allSucceeded)
        assertEquals(BatchItemStatus.SUCCESS, mixedSummary.items[0].status)
        assertEquals(BatchItemStatus.UNCONFIRMED_ISSUED, mixedSummary.items[1].status)
        assertEquals(setOf("com.cmdunk"), mixedSummary.failedOrUnconfirmedPackages)
    }

    @Test
    fun batchSummaryDistinguishesChannelLostIssuedVsNotIssuedAndD17KeptReinstalled() {
        val chLostNotIssued = com.hai.helium.action.ActionResult.of(
            com.hai.helium.action.ActionStatus.CHANNEL_LOST, "com.prelost", FreezeMethod.DISABLE, "No lease",
        )
        val chLostIssued = com.hai.helium.action.ActionResult(
            com.hai.helium.action.ActionStatus.CHANNEL_LOST,
            "com.postlost",
            FreezeMethod.DISABLE,
            ChannelId.ROOT,
            null,
            false,
            false,
            false,
            true,
            "Binder died",
        )
        val batch = ActionOrchestrator.BatchResult(
            null, null, null,
            linkedMapOf(
                "com.prelost" to ActionOrchestrator.AppOutcome("com.prelost", true, chLostNotIssued, true, false, false),
                "com.postlost" to ActionOrchestrator.AppOutcome("com.postlost", true, chLostIssued, true, false, false),
                "com.reinstalled" to ActionOrchestrator.AppOutcome("com.reinstalled", true, null, true, false, true),
            ),
            setOf("com.reinstalled"),
            false,
        )
        val cSave = ConfigStore.SaveResult::class.java.getDeclaredConstructor(
            ConfigStore.SaveStatus::class.java, String::class.java,
        )
        cSave.isAccessible = true
        val outcome = SaveOutcome(cSave.newInstance(ConfigStore.SaveStatus.SUCCESS, null), false, null, batch)

        assertFalse(ManageDraft.isBatchAllSucceeded(outcome))
        val summary = ManageDraft.summarizeBatchOutcome(outcome, emptyMap(), emptyMap())
        assertEquals(BatchItemStatus.UNCONFIRMED_NOT_EXECUTED, summary.items[0].status)
        assertEquals(BatchItemStatus.UNCONFIRMED_ISSUED, summary.items[1].status)
        assertEquals(BatchItemStatus.KEPT_REINSTALLED_OR_AMBIGUOUS, summary.items[2].status)
        assertEquals(setOf("com.prelost", "com.postlost", "com.reinstalled"), summary.failedOrUnconfirmedPackages)
    }
}
