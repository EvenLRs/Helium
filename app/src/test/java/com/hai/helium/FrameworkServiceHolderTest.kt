package com.hai.helium

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameworkServiceHolderTest {

    private var now = 0L
    private val holder = FrameworkServiceHolder<String> { now }

    @Test
    fun bindDuringAReadForcesAReRead() = runBlocking {
        var reads = 0
        val seen = readStable({ holder.generation() }) {
            val service = holder.service()
            if (++reads == 1) holder.onBind("A")
            service
        }
        assertEquals("A", seen)
        assertEquals(2, reads)
    }

    @Test
    fun readingStopsAfterTheAttemptLimit() = runBlocking {
        var reads = 0
        readStable({ holder.generation() }, maxAttempts = 3) {
            reads++
            holder.onBind("A$reads")
        }
        assertEquals(3, reads)
    }

    @Test
    fun replacedBinderDyingLaterKeepsTheNewOne() {
        val a = "A"
        holder.onBind(a)
        holder.onBind("B")
        val generation = holder.generation()
        assertFalse(holder.onDied(a))
        assertEquals("B", holder.service())
        assertEquals(generation, holder.generation())
    }

    @Test
    fun currentBinderDeathDoesNotReopenTheGraceWindow() {
        val a = "A"
        holder.onBind(a)
        assertTrue(holder.onDied(a))
        assertNull(holder.service())
        assertEquals(2L, holder.generation())
        assertFalse(holder.isConnecting(0L))
    }

    @Test
    fun registrationFailureOrExpiryEndsConnecting() {
        assertTrue(holder.isConnecting(0L))
        assertFalse(holder.isConnecting(FrameworkConnectionTracker.DEFAULT_GRACE_WINDOW_MS))
        holder.onGraceExpired()
        assertFalse(holder.isConnecting(0L))
    }

    @Test
    fun staleDisconnectIsNeverPublishedWhileAServiceExists() {
        val stale = FrameworkStatus()
        assertTrue(stale.guardAgainstStaleDisconnect(serviceAvailable = true).connecting)
        assertSame(stale, stale.guardAgainstStaleDisconnect(serviceAvailable = false))
        val connected = FrameworkStatus(connected = true)
        assertSame(connected, connected.guardAgainstStaleDisconnect(serviceAvailable = true))
    }
}
