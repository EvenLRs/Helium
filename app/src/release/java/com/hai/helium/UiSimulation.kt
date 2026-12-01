package com.hai.helium

import android.content.Context
import android.content.Intent

@Suppress("UNUSED_PARAMETER")
internal object UiSimulation {
    const val connected = false
    const val readFailure = false
    const val noInjection = false

    fun overrideSnapshot(
        context: Context,
        read: () -> ConfigStore.Snapshot,
    ): ConfigStore.Snapshot = read()

    fun saveResult(): ConfigStore.SaveStatus? = null

    fun from(intent: Intent?) = this
}
