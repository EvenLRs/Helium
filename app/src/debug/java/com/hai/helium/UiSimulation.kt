package com.hai.helium

import android.content.Context
import android.content.Intent

internal class UiSimulation private constructor(private val mode: String?) {
    val connected get() = mode != null
    val readFailure get() = mode == "read_failure"
    val noInjection get() = mode == "no_injection"

    fun overrideSnapshot(
        context: Context,
        read: () -> ConfigStore.Snapshot,
    ): ConfigStore.Snapshot {
        if (mode != "save_unknown") return read()
        // With no remote source, load() only reads the last confirmed local copy.
        val mirror = ConfigStore(context, null).load()
        return ConfigStore.Snapshot(mirror.hidden, false, true, true)
    }

    fun saveResult(): ConfigStore.SaveStatus? = when (mode) {
        "save_unknown" -> ConfigStore.SaveStatus.UNKNOWN_STATE
        "save_restored" -> ConfigStore.SaveStatus.FAILED_RESTORED
        else -> null
    }

    companion object {
        fun from(intent: Intent?): UiSimulation {
            val mode = intent?.getStringExtra("helium_debug_simulation")
            return UiSimulation(mode?.takeIf {
                it in setOf("read_failure", "no_injection", "save_unknown", "save_restored")
            })
        }
    }
}
