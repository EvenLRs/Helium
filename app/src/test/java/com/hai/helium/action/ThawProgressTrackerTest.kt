package com.hai.helium.action

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThawProgressTrackerTest {

    @Test
    fun refCountingKeepsOverlappingPackageActiveUntilAllSourcesFinish() {
        val tracker = ThawProgressTracker()
        val events = ArrayList<ThawProgressTracker.Event>()
        val sub = tracker.observe { events.add(it) }
        assertEquals(1, events.size)
        assertTrue(events[0].activePackages.isEmpty())

        tracker.markStarting(listOf("com.a", "com.b"))
        tracker.markStarting("com.a")
        assertEquals(setOf("com.a", "com.b"), tracker.activePackages())

        val okA = BatchThaw.ItemOutcome.succeeded(
            "com.a",
            com.hai.helium.managed.FreezeMethod.DISABLE,
            ActionResult.of(ActionStatus.OK, "com.a", com.hai.helium.managed.FreezeMethod.DISABLE, null),
        )
        tracker.markFinished("com.a", okA)
        assertEquals(setOf("com.a", "com.b"), tracker.activePackages())

        tracker.markFinished("com.a", okA)
        assertEquals(setOf("com.b"), tracker.activePackages())

        tracker.clearPackages(listOf("com.b"))
        assertTrue(tracker.activePackages().isEmpty())

        val seqs = events.map { it.seq }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.distinct().size, seqs.size)

        val countBeforeClose = events.size
        sub.close()
        tracker.markStarting("com.c")
        assertEquals(countBeforeClose, events.size)
        assertNull(events.last().finishedPackage)
    }
}
