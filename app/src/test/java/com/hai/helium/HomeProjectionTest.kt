package com.hai.helium

import com.hai.helium.action.ActionResult
import com.hai.helium.action.ActionStatus
import com.hai.helium.action.FreezeProgressTracker
import com.hai.helium.action.RefreezeAll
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
}
