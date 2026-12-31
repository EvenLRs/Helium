package com.hai.helium.action

import com.hai.helium.FakeSharedPreferences
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.restore.AutoFreezeScheduler
import com.hai.helium.restore.PendingFreezeLedger
import java.io.IOException
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ExecResult
import com.hai.helium.exec.FakeExecutor
import com.hai.helium.exec.Operation
import com.hai.helium.exec.PackageStateData
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.SettingsStore
import com.hai.helium.managed.ThawableTargets
import com.hai.helium.platform.AppStateReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BatchThawTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class PkgState(
        var exists: Boolean = true,
        var disabled: Boolean = false,
        var hidden: Boolean = false,
        var suspended: Boolean = false,
        var failUndo: Boolean = false,
        var failRead: Boolean = false,
    )

    private var publicQueries = 0

    private fun frozenEntry(
        pkg: String,
        method: FreezeMethod,
        appliedBy: ChannelId = ChannelId.ROOT,
        applied: AppliedState = AppliedState.FROZEN,
        thawed: Boolean = false,
    ): ManagedEntry = ManagedEntry.builder(pkg)
        .frozen(true)
        .frozenBy(method)
        .appliedBy(appliedBy)
        .applied(applied)
        .thawed(thawed)
        .build()

    private fun fixture(
        entries: Map<String, ManagedEntry>,
        states: MutableMap<String, PkgState>,
        storeState: ManagedStore.StoreState = ManagedStore.StoreState.LOADED,
        intents: List<ManagedStore.IntentRecord>? = null,
        execFactory: () -> FakeExecutor = { FakeExecutor.root() },
    ): Triple<ManagedStore, FakeExecutor, BatchThaw> {
        val store = ManagedStore(File(tmp.root, "managed_${System.nanoTime()}.json"))
        store.commit(
            ManagedStore.Snapshot(
                1, storeState, entries, null, intents, null, null, null, null,
            ),
        )
        val quarantine = QuarantineTracker()
        val coord = OperationCoordinator(store, quarantine) { 2_000L }
        val reader = AppStateReader(
            { pkg ->
                publicQueries++
                val st = states[pkg]
                if (st == null || !st.exists) {
                    AppStateReader.PublicQueryResult(false, true, false, 0, false, false)
                } else {
                    AppStateReader.PublicQueryResult(
                        !st.hidden, true, true, if (st.disabled) 3 else 0, st.suspended, false,
                    )
                }
            },
            true,
        )
        val exec = execFactory()
        exec.setHandler { op ->
            val st = states[op.pkg]
            when (op.kind) {
                Operation.Kind.READ_STATE -> {
                    if (st != null && st.failRead) {
                        ExecResult.of(ExecResult.Status.REJECTED, "simulated read failure")
                    } else if (st == null || !st.exists) {
                        ExecResult(
                            ExecResult.Status.OK, 0, "", "", -1,
                            PackageStateData(false, false, false, 0, false, null, "NOT_FOUND"), 0,
                        )
                    } else {
                        ExecResult(
                            ExecResult.Status.OK, 0, "", "", -1,
                            PackageStateData(
                                true, true, st.hidden, if (st.disabled) 3 else 0, st.suspended, null, "PARSED",
                            ),
                            0,
                        )
                    }
                }
                Operation.Kind.UNDO -> {
                    if (st != null && st.failUndo) {
                        ExecResult.of(ExecResult.Status.REJECTED, "simulated undo failure")
                    } else {
                        if (st != null) {
                            when (op.method) {
                                FreezeMethod.DISABLE -> st.disabled = false
                                FreezeMethod.HIDE -> st.hidden = false
                                FreezeMethod.SUSPEND -> st.suspended = false
                                null -> Unit
                            }
                        }
                        ExecResult.ok()
                    }
                }
                else -> ExecResult.ok()
            }
        }
        val engine = FreezeEngine(coord, reader, quarantine) { 2_000L }
        return Triple(store, exec, BatchThaw(engine, coord, reader))
    }

    @Test
    fun batchThawSelectedSubsetUsesPerAppMethodZeroForceStopAndRegistersAutoFreeze() {
        val entries = linkedMapOf(
            "com.a" to frozenEntry("com.a", FreezeMethod.DISABLE),
            "com.b" to frozenEntry("com.b", FreezeMethod.HIDE),
            "com.c" to frozenEntry("com.c", FreezeMethod.SUSPEND),
        )
        val states = mutableMapOf(
            "com.a" to PkgState(disabled = true),
            "com.b" to PkgState(hidden = true),
            "com.c" to PkgState(suspended = true),
        )
        val (store, exec, batch) = fixture(entries, states)
        val thawedCallbacks = ArrayList<String>()
        val progressFinished = ArrayList<String>()

        val outcome = batch.execute(
            targetPackages = listOf("com.a", "com.b"),
            userId = 0,
            leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
            listener = object : BatchThaw.ProgressListener {
                override fun onPackageFinished(pkg: String, outcome: BatchThaw.ItemOutcome?) {
                    progressFinished.add(pkg)
                }
            },
            onPackageThawed = { thawedCallbacks.add(it) },
        )

        assertEquals(2, outcome.succeeded)
        assertEquals(0, outcome.failed)
        assertFalse(outcome.hasIssues)
        assertEquals(listOf("com.a", "com.b"), thawedCallbacks)
        assertEquals(listOf("com.a", "com.b"), progressFinished)

        // 零 force-stop；仅对 com.a(DISABLE) 与 com.b(HIDE) 发出 UNDO；com.c 保持冻结
        assertTrue(exec.recorded().none { it.kind == Operation.Kind.FORCE_STOP })
        val undos = exec.recorded().filter { it.kind == Operation.Kind.UNDO }
        assertEquals(listOf("com.a" to FreezeMethod.DISABLE, "com.b" to FreezeMethod.HIDE), undos.map { it.pkg to it.method })

        val latest = store.load().entries
        assertEquals(AppliedState.THAWED, latest["com.a"]?.applied)
        assertTrue(latest["com.a"]?.thawed == true)
        assertTrue(latest["com.a"]?.frozen == true)
        assertNull(latest["com.a"]?.frozenBy)
        assertEquals(AppliedState.THAWED, latest["com.b"]?.applied)
        assertTrue(latest["com.b"]?.thawed == true)
        assertEquals(AppliedState.FROZEN, latest["com.c"]?.applied)
        assertFalse(latest["com.c"]?.thawed == true)
    }

    @Test
    fun thawAllMergesPreSkippedRestrictedItemsAndEmitsZeroCommandsForThemOrAlreadyThawed() {
        val entries = linkedMapOf(
            "com.ok" to frozenEntry("com.ok", FreezeMethod.DISABLE, ChannelId.SHIZUKU_ADB),
            "com.thawed" to frozenEntry("com.thawed", FreezeMethod.DISABLE, ChannelId.SHIZUKU_ADB, AppliedState.THAWED, thawed = true),
            "com.hide" to frozenEntry("com.hide", FreezeMethod.HIDE, ChannelId.ROOT),
        )
        val states = mutableMapOf(
            "com.ok" to PkgState(disabled = true),
            "com.thawed" to PkgState(),
            "com.hide" to PkgState(hidden = true),
        )
        val (store, exec, batch) = fixture(entries, states) { FakeExecutor.shizukuAdb() }
        val rejection = ChannelManager.UndoRejection(
            ChannelManager.UndoRejectionReason.CHANNEL_UNAVAILABLE,
            ChannelId.ROOT, null, SettingsStore.ChannelPreference.AUTO, ChannelAvailability.READY,
        )
        val preSkipped = listOf(
            BatchThaw.ItemOutcome.fromIneligible(
                ThawableTargets.Eligibility.Ineligible(
                    entries.getValue("com.hide"),
                    ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED,
                    rejection,
                ),
            ),
        )
        val thawedCallbacks = ArrayList<String>()
        val outcome = batch.execute(
            targetPackages = listOf("com.ok", "com.thawed"),
            preSkipped = preSkipped,
            userId = 0,
            leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
            onPackageThawed = { thawedCallbacks.add(it) },
        )

        assertEquals(1, outcome.succeeded)
        assertEquals(2, outcome.skipped) // com.thawed (benign) + com.hide (reportable)
        assertEquals(0, outcome.failed)
        assertTrue(outcome.hasIssues)
        assertEquals(listOf("com.hide"), outcome.reportableIssues.map { it.packageName })
        assertEquals(BatchThaw.SkipReason.CHANNEL_UNSUPPORTED, outcome.reportableIssues.single().skipReason)
        assertEquals(listOf("com.ok"), thawedCallbacks)
        // com.hide 与 com.thawed 零 UNDO 命令
        assertEquals(listOf("com.ok"), exec.recorded().filter { it.kind == Operation.Kind.UNDO }.map { it.pkg })
        assertEquals(AppliedState.THAWED, store.load().entries["com.ok"]?.applied)
    }

    @Test
    fun partialFailureDoesNotAbortOrRollbackAndHandlesUnknownInFlightMissingAndExternalThaw() {
        val intent = ManagedStore.IntentRecord(
            "id-inflight", null, null, "APPLY", "com.inflight", 0, "DISABLE", null, FreezeMethod.DISABLE,
            "NORMAL", ChannelId.ROOT, 0, 0L, 0L, ManagedStore.IntentPhase.ISSUED,
        )
        val entries = linkedMapOf(
            "com.ok1" to frozenEntry("com.ok1", FreezeMethod.DISABLE),
            "com.fail" to frozenEntry("com.fail", FreezeMethod.DISABLE),
            "com.unk" to frozenEntry("com.unk", FreezeMethod.DISABLE, applied = AppliedState.UNKNOWN),
            "com.inflight" to frozenEntry("com.inflight", FreezeMethod.DISABLE),
            "com.missing" to frozenEntry("com.missing", FreezeMethod.DISABLE),
            "com.ext_midrun" to frozenEntry("com.ext_midrun", FreezeMethod.DISABLE),
            "com.ok2" to frozenEntry("com.ok2", FreezeMethod.SUSPEND),
        )
        val states = mutableMapOf(
            "com.ok1" to PkgState(disabled = true),
            "com.fail" to PkgState(disabled = true, failUndo = true),
            "com.unk" to PkgState(disabled = true),
            "com.inflight" to PkgState(disabled = true),
            "com.missing" to PkgState(exists = false),
            "com.ext_midrun" to PkgState(disabled = false), // 已在外部解冻
            "com.ok2" to PkgState(suspended = true),
        )
        val (store, exec, batch) = fixture(entries, states, intents = listOf(intent))
        val thawed = ArrayList<String>()
        val missing = ArrayList<String>()

        val outcome = batch.execute(
            targetPackages = entries.keys.toList(),
            userId = 0,
            leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
            onPackageThawed = { thawed.add(it) },
            onPackageMissing = { missing.add(it) },
        )

        assertEquals(2, outcome.succeeded)
        assertEquals(1, outcome.failed)
        assertEquals(4, outcome.skipped)
        assertEquals(listOf("com.ok1", "com.ok2"), thawed)
        assertEquals(listOf("com.missing"), missing)
        // com.unk, com.inflight, com.missing, com.ext_midrun 零 UNDO 命令
        val undoPkgs = exec.recorded().filter { it.kind == Operation.Kind.UNDO }.map { it.pkg }
        assertEquals(listOf("com.ok1", "com.fail", "com.ok2"), undoPkgs)
        // com.ok1 不被回滚，com.ok2 正常继续完成
        val latest = store.load().entries
        assertEquals(AppliedState.THAWED, latest["com.ok1"]?.applied)
        assertEquals(AppliedState.THAWED, latest["com.ok2"]?.applied)
        // 可汇报问题包含 com.fail, com.unk, com.inflight, com.missing；不含良性幂等 com.ext_midrun
        assertEquals(
            listOf("com.fail", "com.unk", "com.inflight", "com.missing"),
            outcome.reportableIssues.map { it.packageName },
        )
    }

    @Test
    fun readOnlyStoreEmitsZeroCommandsAndReturnsReadOnlyFailure() {
        val file = File(tmp.root, "managed_higher_${System.nanoTime()}.json")
        file.writeText("""{"schema":99,"entries":[]}""")
        val store = ManagedStore(file)
        assertTrue(store.load().isReadOnly)
        val quarantine = QuarantineTracker()
        val coord = OperationCoordinator(store, quarantine) { 2_000L }
        val reader = AppStateReader({ AppStateReader.PublicQueryResult(true, true, true, 3, false, false) }, true)
        val exec = FakeExecutor.root()
        val batch = BatchThaw(FreezeEngine(coord, reader, quarantine) { 2_000L }, coord, reader)

        val outcome = batch.execute(
            targetPackages = listOf("com.a"),
            userId = 0,
            leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
        )
        assertEquals(0, outcome.succeeded)
        assertEquals(1, outcome.failed)
        assertEquals(ActionStatus.READ_ONLY_STORE, outcome.items.single().actionResult?.status)
        assertTrue(exec.recorded().isEmpty())
    }

    @Test
    fun fatalErrorNotifiesNullOutcomeForUnfinishedPackages() {
        val entries = linkedMapOf(
            "com.a" to frozenEntry("com.a", FreezeMethod.DISABLE),
            "com.b" to frozenEntry("com.b", FreezeMethod.DISABLE),
        )
        val states = mutableMapOf(
            "com.a" to PkgState(disabled = true),
            "com.b" to PkgState(disabled = true),
        )
        val (_, _, batch) = fixture(entries, states)
        val finished = ArrayList<Pair<String, BatchThaw.ItemOutcome?>>()
        try {
            batch.execute(
                targetPackages = listOf("com.a", "com.b"),
                userId = 0,
                leaseProvider = { pkg, _, _, _, _ ->
                    if (pkg == "com.a") throw AssertionError("fatal boom")
                    BatchThaw.UndoLease.rejected()
                },
                listener = object : BatchThaw.ProgressListener {
                    override fun onPackageFinished(pkg: String, outcome: BatchThaw.ItemOutcome?) {
                        finished.add(pkg to outcome)
                    }
                },
            )
            throw IllegalStateException("expected Error to propagate")
        } catch (_: AssertionError) {
            assertEquals(listOf("com.a" to null, "com.b" to null), finished)
        }
    }

    private fun BatchThaw.run(exec: FakeExecutor, vararg pkgs: String) = execute(
        targetPackages = pkgs.toList(),
        userId = 0,
        leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
        probeLeaseProvider = { BatchThaw.UndoLease.ok(exec) },
    )

    private fun FakeExecutor.undos() = recorded().filter { it.kind == Operation.Kind.UNDO }

    @Test
    fun nonOwnerUserPerformsZeroCalls() {
        for (userId in listOf(10, -1)) {
            val (store, exec, batch) = fixture(
                mapOf("com.a" to frozenEntry("com.a", FreezeMethod.DISABLE)),
                mutableMapOf("com.a" to PkgState(disabled = true)),
            )
            val version = store.currentVersion()
            var leases = 0
            val outcome = batch.execute(
                targetPackages = listOf("com.a"),
                userId = userId,
                leaseProvider = { _, _, _, _, _ -> leases++; BatchThaw.UndoLease.ok(exec) },
                probeLeaseProvider = { leases++; BatchThaw.UndoLease.ok(exec) },
            )
            assertTrue(outcome.batchError != null)
            assertTrue(outcome.items.isEmpty())
            assertEquals(0, leases)
            assertEquals(0, publicQueries)
            assertTrue(exec.recorded().isEmpty())
            assertEquals(version, store.currentVersion())
        }
    }

    @Test
    fun unconfirmedPreReadOrMethodDriftEmitsNoUndo() {
        val (_, exec, batch) = fixture(
            linkedMapOf(
                "com.readfail" to frozenEntry("com.readfail", FreezeMethod.DISABLE),
                "com.ambiguous" to frozenEntry("com.ambiguous", FreezeMethod.HIDE),
                "com.drift" to frozenEntry("com.drift", FreezeMethod.DISABLE),
            ),
            mutableMapOf(
                "com.readfail" to PkgState(disabled = true, failRead = true),
                "com.ambiguous" to PkgState(hidden = true, failRead = true),
                "com.drift" to PkgState(disabled = false, suspended = true),
            ),
        )
        val outcome = batch.run(exec, "com.readfail", "com.ambiguous", "com.drift")
        assertEquals(List(3) { BatchThaw.SkipReason.STATE_UNKNOWN }, outcome.items.map { it.skipReason })
        assertTrue(exec.undos().isEmpty())
    }

    @Test
    fun unsupportedChannelSkipsBeforeAnyStateRead() {
        val (_, exec, batch) = fixture(
            mapOf("com.hide" to frozenEntry("com.hide", FreezeMethod.HIDE)),
            mutableMapOf("com.hide" to PkgState(hidden = true)),
        ) { FakeExecutor.shizukuAdb() }
        val outcome = batch.run(exec, "com.hide")
        assertEquals(BatchThaw.SkipReason.CHANNEL_UNSUPPORTED, outcome.items.single().skipReason)
        assertTrue(exec.recorded().isEmpty())
    }

    @Test
    fun missingFrozenByUsesPrivilegedProbeAndRequiresExactlyOneFreezeKind() {
        fun legacy(pkg: String) = ManagedEntry.builder(pkg).frozen(true).applied(AppliedState.FROZEN).build()
        val pkgs = arrayOf("com.zero", "com.one", "com.two")
        val (_, exec, batch) = fixture(
            pkgs.associateWith { legacy(it) },
            mutableMapOf(
                "com.zero" to PkgState(),
                "com.one" to PkgState(hidden = true),
                "com.two" to PkgState(disabled = true, suspended = true),
            ),
        )
        val outcome = batch.run(exec, *pkgs)
        assertEquals(
            listOf(BatchThaw.SkipReason.ALREADY_THAWED, null, BatchThaw.SkipReason.STATE_UNKNOWN),
            outcome.items.map { it.skipReason },
        )
        assertEquals(BatchThaw.ItemStatus.SUCCEEDED, outcome.items[1].status)
        assertEquals(listOf("com.one" to FreezeMethod.HIDE), exec.undos().map { it.pkg to it.method })

        val noProbe = batch.execute(
            targetPackages = listOf("com.two"),
            userId = 0,
            leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
        )
        assertEquals(BatchThaw.SkipReason.CHANNEL_UNAVAILABLE, noProbe.items.single().skipReason)
    }

    @Test
    fun runtimeExceptionIsIsolatedPerPackageAndClosesLease() {
        val pkgs = arrayOf("com.a", "com.b", "com.c")
        val (_, exec, batch) = fixture(
            pkgs.associateWith { frozenEntry(it, FreezeMethod.DISABLE) },
            pkgs.associateWith { PkgState(disabled = true) }.toMutableMap(),
        )
        val throwing = object : PrivilegedExecutor by exec {
            override fun run(op: Operation): ExecResult = throw IllegalStateException("executor boom")
        }
        var closed = 0
        val outcome = batch.execute(
            targetPackages = pkgs.toList(),
            userId = 0,
            leaseProvider = { pkg, _, _, _, _ ->
                BatchThaw.UndoLease.ok(if (pkg == "com.b") throwing else exec) { closed++ }
            },
        )
        assertEquals(
            listOf(BatchThaw.ItemStatus.SUCCEEDED, BatchThaw.ItemStatus.FAILED, BatchThaw.ItemStatus.SUCCEEDED),
            outcome.items.map { it.status },
        )
        assertEquals(FreezeMethod.DISABLE, outcome.items[1].method)
        assertEquals(3, closed)

        val leaseBoom = batch.execute(
            targetPackages = listOf("com.b"),
            userId = 0,
            leaseProvider = { _, _, _, _, _ -> throw IllegalStateException("lease boom") },
        )
        assertEquals(BatchThaw.ItemStatus.FAILED, leaseBoom.items.single().status)
    }

    @Test
    fun thawEnrollsInRealAutoFreezeQueueAndWarnsWhenEnrollmentFails() {
        val settings = SettingsStore(FakeSharedPreferences())
        settings.setAutoFreeze(true)
        var ensured = 0
        for (failing in listOf(false, true)) {
            val (store, exec, batch) = fixture(
                mapOf("com.a" to frozenEntry("com.a", FreezeMethod.DISABLE)),
                mutableMapOf("com.a" to PkgState(disabled = true)),
            )
            var attempts = 0
            val scheduler = AutoFreezeScheduler(
                store, settings, PendingFreezeLedger(store, settings), { 2_000L },
                object : AutoFreezeScheduler.ServiceBridge {
                    override fun ensureRunning() {
                        ensured++
                    }

                    override fun scheduleRecheck(pkg: String, delayMs: Long, epoch: Long) {}
                    override fun stopService() {}
                },
            )
            val outcome = batch.execute(
                targetPackages = listOf("com.a"),
                userId = 0,
                leaseProvider = { _, _, _, _, _ -> BatchThaw.UndoLease.ok(exec) },
                enrollAutoFreeze = { pkg ->
                    enrollWithRetry({ settings.isAutoFreeze }) {
                        attempts++
                        if (failing) throw IOException("disk full")
                        scheduler.register(pkg, "THAW_ALL")
                    }
                },
            )
            assertEquals(1, outcome.succeeded)
            assertEquals(if (failing) 2 else 1, attempts)
            assertEquals(if (failing) 1 else 0, outcome.autoFreezeWarnings.size)
            assertEquals(if (failing) 0 else 1, store.load().pending.size)
        }
        assertEquals(1, ensured)
        assertFalse(enrollWithRetry({ true }) { false })
        assertTrue(enrollWithRetry({ false }) { false })
    }
}
