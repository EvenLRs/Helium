package com.hai.helium

import com.hai.helium.action.ActionResult
import com.hai.helium.action.ActionStatus
import com.hai.helium.action.BatchThaw
import com.hai.helium.action.FreezeProgressTracker
import com.hai.helium.action.RefreezeAll
import com.hai.helium.action.ThawProgressTracker
import com.hai.helium.exec.Capabilities
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.FakeExecutor
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.ManagedView
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HomeProjectionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val rootReady = ChannelStatus(
        ChannelAvailability.READY, Capabilities.fromUid(ChannelId.ROOT, 0),
        ChannelId.ROOT, true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
    )
    private val noRoot = ChannelStatus(
        ChannelAvailability.NO_ROOT, null, null, false, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
    )

    private fun entry(pkg: String, applied: AppliedState) = ManagedEntry.builder(pkg).frozen(true)
        .frozenBy(FreezeMethod.DISABLE).applied(applied).thawed(applied == AppliedState.THAWED).build()

    private fun store(vararg entries: ManagedEntry) = ManagedStore.Snapshot(
        1, ManagedStore.StoreState.LOADED, entries.associateBy { it.packageName },
        null, null, null, null, null, null,
    )

    private fun state(snapshot: ManagedStore.Snapshot, channel: ChannelStatus = rootReady) = HeliumState(
        freezeMethod = FreezeMethod.DISABLE,
    ).withStore(ManagedView.build(HiddenSet(), snapshot, emptySet()), snapshot, FreezeMethod.DISABLE, channel)

    private fun result(pkg: String, status: ActionStatus) = ActionResult.of(status, pkg, null, "")

    @Test
    fun cannotThawCountFollowsTheChannel() {
        val base = state(store(entry("a", AppliedState.FROZEN)), ChannelStatus.probing())
        assertEquals(0, base.cannotThawCount)
        assertEquals(1, base.withChannel(noRoot).cannotThawCount)
        assertEquals(0, base.withChannel(noRoot).withChannel(rootReady).cannotThawCount)
        assertEquals(0, base.withChannel(noRoot).withChannel(ChannelStatus.probing()).cannotThawCount)
    }

    @Test
    fun earlierFinishDoesNotClearALaterPackageBeforeItsResultIsProjected() {
        val tracker = FreezeProgressTracker()
        val events = ArrayList<FreezeProgressTracker.Event>()
        tracker.observe { events.add(it) }
        tracker.markStarting(listOf("a", "b"))
        tracker.markFinished("a", result("a", ActionStatus.OK))
        tracker.markFinished("b", result("b", ActionStatus.FAILED_UNCHANGED))

        // 两个应用都结束后，才按顺序处理事件。
        val after = store(entry("a", AppliedState.FROZEN), entry("b", AppliedState.THAWED))
        var current = state(store(entry("a", AppliedState.THAWED), entry("b", AppliedState.THAWED)))
        current = current.applyFreezeEvent(events[1], null, emptySet())
        current = current.applyFreezeEvent(events[2], after, emptySet())
        assertEquals(setOf("b"), current.freezingPkgs)
        assertEquals(AppliedState.FROZEN, current.managed.getValue("a").applied)
        assertEquals(1, current.pendingCount)
        current = current.applyFreezeEvent(events[3], after, emptySet())
        assertEquals(emptySet<String>(), current.freezingPkgs)
        assertEquals(setOf("b"), current.freezeFailedPkgs)
    }

    @Test
    fun overlappingSourcesKeepSpinningAndOldFailureDoesNotTaintNewAttempt() {
        val tracker = FreezeProgressTracker()
        val events = ArrayList<FreezeProgressTracker.Event>()
        tracker.observe { events.add(it) }
        val snapshot = store(entry("a", AppliedState.THAWED))
        var current = state(snapshot)
        var next = 1
        fun drain() {
            while (next < events.size) current = current.applyFreezeEvent(events[next++], snapshot, emptySet())
        }

        tracker.markStarting("a")
        tracker.markStarting("a")
        tracker.markFinished("a", result("a", ActionStatus.FAILED_UNCHANGED))
        drain()
        assertEquals(setOf("a"), current.freezingPkgs)
        assertTrue(current.freezeFailedPkgs.isEmpty())
        tracker.markFinished("a", result("a", ActionStatus.FAILED_UNCHANGED))
        drain()
        assertEquals(setOf("a"), current.freezeFailedPkgs)
        tracker.markStarting("a")
        drain()
        assertTrue(current.freezeFailedPkgs.isEmpty())
        tracker.markFinished("a", result("a", ActionStatus.OK))
        drain()
        assertTrue(current.freezeFailedPkgs.isEmpty())
        assertTrue(current.freezingPkgs.isEmpty())
    }

    @Test
    fun storeWriteDuringAReadDiscardsTheOldSnapshot() = runBlocking {
        val managed = ManagedStore(File(tmp.root, "managed_v1.json"))
        managed.update { it.toBuilder().putEntry(entry("a", AppliedState.THAWED)).buildForCommit() }
        var reads = 0
        val loaded = readStable({ managed.currentVersion() }) {
            val snapshot = managed.load()
            if (++reads == 1) {
                managed.update { it.toBuilder().putEntry(entry("a", AppliedState.FROZEN)).buildForCommit() }
            }
            snapshot
        }
        assertEquals(AppliedState.FROZEN, loaded.entries.getValue("a").applied)
    }

    @Test
    fun abandonedOrReadOnlyIntentsDoNotSpin() {
        val intent = ManagedStore.IntentRecord(
            "id-a", null, null, "APPLY", "a", 0, "DISABLE", null, FreezeMethod.DISABLE, "NORMAL",
            ChannelId.ROOT, 0, 0L, 0L, ManagedStore.IntentPhase.ISSUED,
        )
        fun snapshot(storeState: ManagedStore.StoreState) = ManagedStore.Snapshot(
            1, storeState, null, null, listOf(intent), null, null, null, null,
        )
        val loaded = snapshot(ManagedStore.StoreState.LOADED)
        assertEquals(setOf("a"), HomeStateReducer.inFlightApplyPkgs(loaded))
        assertTrue(HomeStateReducer.inFlightApplyPkgs(loaded, setOf("id-a")).isEmpty())
        assertTrue(HomeStateReducer.inFlightApplyPkgs(snapshot(ManagedStore.StoreState.HIGHER_SCHEMA)).isEmpty())
    }

    @Test
    fun unacquiredLeaseDispatchesNothingAndIsReleased() {
        val tracker = FreezeProgressTracker()
        val events = ArrayList<FreezeProgressTracker.Event>()
        tracker.observe { events.add(it) }
        var closed = 0
        val outcome = refreezeWithLease(tracker, RefreezeLease(null) { closed++ }) { _, _ ->
            throw AssertionError("must not execute")
        }
        assertTrue(outcome.results.isEmpty())
        assertEquals(1, events.size)
        assertEquals(1, closed)
    }

    @Test
    fun midBatchExceptionClearsOnlyThisBatchAndReleasesTheLease() {
        val tracker = FreezeProgressTracker()
        tracker.markStarting("other")
        var closed = 0
        try {
            refreezeWithLease(tracker, RefreezeLease(FakeExecutor.root()) { closed++ }) { _, progress ->
                progress.onBatchStarting(listOf("a", "b", "other"))
                progress.onPackageFinished("a", result("a", ActionStatus.OK))
                throw IllegalStateException("boom")
            }
            fail()
        } catch (expected: IllegalStateException) {
            assertEquals(setOf("other"), tracker.activePackages())
            assertEquals(1, closed)
        }
    }

    @Test
    fun guardedBatchFinishesAfterAnErrorButRethrowsCancellation() = runBlocking {
        val calls = ArrayList<String>()
        guardedBatch(
            run = { throw IllegalStateException("boom") },
            onError = { calls.add("error") },
            reset = { calls.add("reset") },
            finish = { outcome: RefreezeAll.BatchOutcome -> calls.add("finish ${outcome.results.size}") },
        )
        assertEquals(listOf("error", "reset", "finish 0"), calls)

        calls.clear()
        var cancelled = false
        try {
            guardedBatch(
                run = { throw CancellationException("stop") },
                onError = { calls.add("error") },
                reset = { calls.add("reset") },
                finish = { calls.add("finish") },
            )
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(listOf("reset"), calls)
        assertFalse("finish" in calls)
    }

    @Test
    fun withStorePopulatesUnresolvedIntentPackagesForApplyAndUndo() {
        val applyIntent = ManagedStore.IntentRecord(
            "id-a", null, null, "APPLY", "com.apply", 0, "DISABLE", null, FreezeMethod.DISABLE, "NORMAL",
            ChannelId.ROOT, 0, 0L, 0L, ManagedStore.IntentPhase.ISSUED,
        )
        val undoIntent = ManagedStore.IntentRecord(
            "id-u", null, null, "UNDO", "com.undo", 0, "DISABLE", FreezeMethod.DISABLE, null, "FROZEN",
            ChannelId.ROOT, 0, 0L, 0L, ManagedStore.IntentPhase.INTENT,
        )
        val snap = ManagedStore.Snapshot(
            1, ManagedStore.StoreState.LOADED,
            mapOf("com.apply" to entry("com.apply", AppliedState.FROZEN), "com.undo" to entry("com.undo", AppliedState.FROZEN)),
            null, listOf(applyIntent, undoIntent), null, null, null, null,
        )
        val projected = state(snap)
        assertEquals(setOf("com.apply", "com.undo"), projected.unresolvedIntentPkgs)
    }

    @Test
    fun applyThawEventProjectsProgressAndUpdatesStorePerFinishedPackage() {
        val tracker = ThawProgressTracker()
        val events = ArrayList<ThawProgressTracker.Event>()
        tracker.observe { events.add(it) }
        tracker.markStarting(listOf("a", "b"))
        val okA = BatchThaw.ItemOutcome.succeeded("a", FreezeMethod.DISABLE, result("a", ActionStatus.OK))
        val okB = BatchThaw.ItemOutcome.succeeded("b", FreezeMethod.DISABLE, result("b", ActionStatus.OK))
        tracker.markFinished("a", okA)
        tracker.markFinished("b", okB)

        val before = state(store(entry("a", AppliedState.FROZEN), entry("b", AppliedState.FROZEN)))
        assertEquals(0, before.pendingCount)
        var current = before.applyThawEvent(events[1], null)
        assertEquals(setOf("a", "b"), current.thawingPkgs)

        val afterA = store(entry("a", AppliedState.THAWED), entry("b", AppliedState.FROZEN))
        current = current.applyThawEvent(events[2], afterA)
        assertEquals(setOf("b"), current.thawingPkgs)
        assertEquals(AppliedState.THAWED, current.managed.getValue("a").applied)
        assertEquals(1, current.pendingCount)

        val afterB = store(entry("a", AppliedState.THAWED), entry("b", AppliedState.THAWED))
        current = current.applyThawEvent(events[3], afterB)
        assertTrue(current.thawingPkgs.isEmpty())
        assertEquals(2, current.pendingCount)
    }

    @Test
    fun thawWithTrackerClearsOnlyCurrentBatchOnException() {
        val tracker = ThawProgressTracker()
        tracker.markStarting("other")
        try {
            thawWithTracker(tracker) { progress ->
                progress.onBatchStarting(listOf("a", "b", "other"))
                progress.onPackageFinished(
                    "a",
                    BatchThaw.ItemOutcome.succeeded("a", FreezeMethod.DISABLE, result("a", ActionStatus.OK)),
                )
                throw IllegalStateException("boom")
            }
            fail()
        } catch (_: IllegalStateException) {
            assertEquals(setOf("other"), tracker.activePackages())
        }
    }

    @Test
    fun guardedBatchThawHandlesErrorsAndRethrowsCancellation() = runBlocking {
        val calls = ArrayList<String>()
        guardedBatchThaw(
            run = { throw IllegalStateException("boom") },
            onError = { calls.add("error") },
            reset = { calls.add("reset") },
            finish = { outcome -> calls.add("finish ${outcome.items.size}") },
        )
        assertEquals(listOf("error", "reset", "finish 0"), calls)

        calls.clear()
        var cancelled = false
        try {
            guardedBatchThaw(
                run = { throw CancellationException("stop") },
                onError = { calls.add("error") },
                reset = { calls.add("reset") },
                finish = { calls.add("finish") },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(listOf("reset"), calls)
    }

    @Test
    fun outerBatchErrorNeverReadsAsAlreadyThawed() = runBlocking {
        var received: BatchThaw.BatchOutcome? = null
        guardedBatchThaw(
            run = { throw IllegalStateException("boom") },
            onError = {},
            reset = {},
            finish = { received = it },
        )
        val summary = BatchThawReducers.buildSummary(received!!) { it }
        assertEquals(BatchThawFeedback.BATCH_ERROR, summary.feedback)

        val benign = BatchThaw.BatchOutcome(
            listOf(BatchThaw.ItemOutcome.skipped("a", BatchThaw.SkipReason.ALREADY_THAWED)),
        )
        assertEquals(BatchThawFeedback.ALREADY_THAWED, BatchThawReducers.buildSummary(benign) { it }.feedback)
        val empty = BatchThaw.BatchOutcome(emptyList())
        assertEquals(BatchThawFeedback.NONE, BatchThawReducers.buildSummary(empty) { it }.feedback)
    }

    @Test
    fun batchThawAndReconcileAreSerializedBothWays() = runBlocking {
        val operations = Mutex()
        val flow = MutableStateFlow(HeliumState())
        val order = ArrayList<String>()

        // 刷新先持锁：批量解冻等它结束。
        val release = CompletableDeferred<Unit>()
        val first = launch {
            withLockOutsideBatchThaw(operations, flow) {
                order.add("refresh1 start")
                release.await()
                order.add("refresh1 end")
            }
        }
        yield()
        flow.value = flow.value.copy(batchThawing = true)
        val queued = launch { withLockOutsideBatchThaw(operations, flow) { order.add("refresh2") } }
        val batch = launch {
            operations.withLock {
                order.add("batch")
            }
            flow.value = flow.value.copy(batchThawing = false)
        }
        yield()
        assertEquals(listOf("refresh1 start"), order)
        release.complete(Unit)
        joinAll(first, batch, queued)
        assertEquals(listOf("refresh1 start", "refresh1 end", "batch", "refresh2"), order)
    }

    @Test
    fun pendingBatchThawOutcomeIsRetainedUntilConsumed() {
        val model = HeliumModel()
        val outcome = BatchThaw.BatchOutcome(emptyList(), "x")
        model.publishBatchThawOutcome(outcome)
        assertEquals(outcome, model.pendingBatchThawOutcome.value)
        model.consumeBatchThawOutcome(BatchThaw.BatchOutcome(emptyList()))
        assertEquals(outcome, model.pendingBatchThawOutcome.value)
        model.consumeBatchThawOutcome(outcome)
        assertEquals(null, model.pendingBatchThawOutcome.value)
    }
}
