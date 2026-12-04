package com.hai.helium

import com.hai.helium.exec.FakeExecutor
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class SimulationSaveGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun activeSimulationBlocksSaveAndProducesZeroWritesOrCommands() {
        val simulation = UiSimulation.forMode("missing_and_ambiguous")
        assertTrue(simulation.isActive)

        val store = ManagedStore(File(tmp.root, "managed_v1.json"))
        store.commit(
            store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.example.keep"))
                .buildForCommit(),
        )
        val exec = FakeExecutor.root()
        val configSaveCalls = AtomicInteger(0)

        val executed = SimulationSaveGuard.runIfAllowed(simulation.isActive) {
            configSaveCalls.incrementAndGet()
            exec.run(com.hai.helium.exec.Operation.probeId())
            true
        }

        assertNull(executed)
        assertEquals(0, configSaveCalls.get())
        assertTrue(exec.recorded().isEmpty())
        assertTrue(store.load().entries.containsKey("com.example.keep"))

        val outcome = SimulationSaveGuard.blockedOutcome(restoration = false)
        assertTrue(outcome.blockedBySimulation)
        assertFalse(outcome.result.isApplied)
        assertEquals("调试模拟中，不执行保存", outcome.result.message)
    }
}
