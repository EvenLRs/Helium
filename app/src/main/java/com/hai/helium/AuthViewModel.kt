package com.hai.helium

import android.app.Application
import android.os.SystemClock
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import com.hai.helium.auth.AuthGate
import com.hai.helium.auth.AuthSettings
import com.hai.helium.auth.BiometricAuthenticator
import com.hai.helium.auth.BiometricAvailability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AuthViewModel(app: Application) : AndroidViewModel(app) {

    val authSettings = AuthSettings.from(app)
    private val authenticator = BiometricAuthenticator.androidx(app)
    private val mutableState = MutableStateFlow(AuthGate.State.UNLOCKED)
    val gateState = mutableState.asStateFlow()

    val gate = AuthGate(authSettings, authenticator) { next ->
        mutableState.value = next
    }.also {
        mutableState.value = it.state()
    }

    fun checkAvailability(): BiometricAvailability = authenticator.checkAvailability()

    fun onStart() {
        gate.onStart(SystemClock.elapsedRealtime())
        mutableState.value = gate.state()
    }

    fun onStop(isChangingConfigurations: Boolean) {
        gate.onStopped(SystemClock.elapsedRealtime(), isChangingConfigurations)
    }

    fun requestUnlock(activity: FragmentActivity, title: String, subtitle: String, cancel: String) {
        gate.requestUnlock(activity, title, subtitle, cancel)
        mutableState.value = gate.state()
    }

    fun verifyForSettingChange(
        activity: FragmentActivity?,
        targetEnabled: Boolean,
        title: String,
        subtitle: String,
        cancel: String,
        onDone: (Boolean) -> Unit,
    ) {
        gate.verifyForSettingChange(activity, targetEnabled, title, subtitle, cancel) { applied ->
            mutableState.value = gate.state()
            onDone(applied)
        }
    }
}
