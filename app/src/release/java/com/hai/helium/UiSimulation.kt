package com.hai.helium

import android.content.Context
import android.content.Intent
import com.hai.helium.auth.AuthGate
import com.hai.helium.auth.BiometricAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.ManagedStore

@Suppress("UNUSED_PARAMETER")
internal object UiSimulation {
    const val isActive = false
    const val connected = false
    const val readFailure = false
    const val noInjection = false

    fun overrideSnapshot(
        context: Context,
        read: () -> ConfigStore.Snapshot,
    ): ConfigStore.Snapshot = read()

    fun saveResult(): ConfigStore.SaveStatus? = null

    fun overrideChannelStatus(real: ChannelStatus): ChannelStatus = real

    fun overrideAuthGateState(): AuthGate.State? = null

    fun overrideBiometricAvailability(real: BiometricAvailability): BiometricAvailability = real

    fun overrideMissingPackages(real: Set<String>): Set<String> = real

    fun overrideStoreSnapshot(real: ManagedStore.Snapshot): ManagedStore.Snapshot = real

    const val failTestTargetA = false
    const val forceOnboarding = false

    fun wrapExecutor(real: PrivilegedExecutor): PrivilegedExecutor = real

    fun from(intent: Intent?) = this
}
