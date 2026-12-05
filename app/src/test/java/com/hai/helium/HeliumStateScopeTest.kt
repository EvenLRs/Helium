package com.hai.helium

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeliumStateScopeTest {

    @Test
    fun systemMissingIsFalseWhenSystemInScope() {
        val status = FrameworkStatus(connected = true, scope = listOf("system"))
        assertFalse(status.systemMissing)
    }

    @Test
    fun systemMissingIsTrueWhenSystemAbsent() {
        val status = FrameworkStatus(connected = true, scope = listOf(Config.DEFAULT_TARGET_LAUNCHER))
        assertTrue(status.systemMissing)
    }

    @Test
    fun extraScopeEntriesDoNotTriggerError() {
        val status = FrameworkStatus(
            connected = true,
            scope = listOf("system", Config.DEFAULT_TARGET_LAUNCHER, "com.example.extra"),
        )
        assertFalse(status.systemMissing)
    }

    @Test
    fun nullScopeDoesNotFalseReportMissing() {
        val status = FrameworkStatus(connected = true, scope = null)
        assertFalse(status.systemMissing)
    }

    @Test
    fun injectedProcessesExpectsOnlySystem() {
        assertTrue(isSystemProcessName("system"))
        assertTrue(isSystemProcessName("system_server"))
        assertFalse(isSystemProcessName(Config.DEFAULT_TARGET_LAUNCHER))
        assertFalse(isSystemProcessName("${Config.DEFAULT_TARGET_LAUNCHER}:remote"))
        assertFalse(isSystemProcessName(null))
    }

    @Test
    fun endpointsConfirmedDefaultsToFalseForK5() {
        val status = FrameworkStatus(
            connected = true,
            scope = listOf("system"),
            injectedProcesses = listOf("system_server · RUNNING"),
        )
        assertFalse(status.endpointsConfirmed)
    }
}
