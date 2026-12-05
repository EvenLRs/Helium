package com.hai.helium

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.hai.helium.auth.AuthGate

class MainActivity : FragmentActivity() {
    private val model by viewModels<HeliumModel>()
    private val authModel by viewModels<AuthViewModel>()
    private var simulation by mutableStateOf(UiSimulation.from(null))
    private var pendingNotifCallback: ((Boolean) -> Unit)? = null
    private val moduleApp get() = application as ModuleApp
    private val frameworkListener = ModuleApp.FrameworkListener {
        model.refresh(applicationContext, simulation)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        simulation = UiSimulation.from(intent)
        moduleApp.addFrameworkListener(frameworkListener)
        setContent {
            val realGateState by authModel.gateState.collectAsState()
            val effectiveGateState = simulation.overrideAuthGateState() ?: realGateState
            val unlocked = effectiveGateState == AuthGate.State.UNLOCKED ||
                effectiveGateState == AuthGate.State.DISABLED_AUTO

            LaunchedEffect(effectiveGateState) {
                updateRecentsProtection(unlocked)
                if (effectiveGateState == AuthGate.State.LOCKED &&
                    simulation.overrideAuthGateState() == null
                ) {
                    authModel.requestUnlock(
                        this@MainActivity,
                        getString(R.string.biometric_prompt_title),
                        getString(R.string.biometric_prompt_subtitle),
                        getString(R.string.biometric_prompt_cancel),
                    )
                }
            }

            if (unlocked) {
                HeliumApp(model, authModel, simulation, ::launchApp)
                if (authModel.gate.isAutoDisabledNoticePending) {
                    HeliumTheme(isSystemInDarkTheme()) {
                        AlertDialog(
                            onDismissRequest = { authModel.gate.dismissAutoDisabledNotice() },
                            title = { Text(stringResource(R.string.lock_auto_disabled_title)) },
                            text = { Text(stringResource(R.string.lock_auto_disabled_body)) },
                            confirmButton = {
                                TextButton(onClick = { authModel.gate.dismissAutoDisabledNotice() }) {
                                    Text(stringResource(R.string.close))
                                }
                            },
                        )
                    }
                }
            } else {
                HeliumTheme(isSystemInDarkTheme()) {
                    LockScreen(
                        state = effectiveGateState,
                        onRetry = {
                            authModel.requestUnlock(
                                this@MainActivity,
                                getString(R.string.biometric_prompt_title),
                                getString(R.string.biometric_prompt_subtitle),
                                getString(R.string.biometric_prompt_cancel),
                            )
                        },
                        onExit = { finishAndRemoveTask() },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        authModel.onStart()
    }

    override fun onResume() {
        super.onResume()
        val unlocked = (simulation.overrideAuthGateState() ?: authModel.gate.state()).let {
            it == AuthGate.State.UNLOCKED || it == AuthGate.State.DISABLED_AUTO
        }
        updateRecentsProtection(unlocked)
        model.refresh(applicationContext, simulation)
    }

    override fun onPause() {
        if (authModel.authSettings.isEnabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        super.onPause()
    }

    override fun onStop() {
        authModel.onStop(isChangingConfigurations)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        simulation = UiSimulation.from(intent)
        model.clearSimulationResult()
        model.refresh(applicationContext, simulation)
    }

    fun requestNotificationPermission(onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            onResult(true)
            return
        }
        pendingNotifCallback = onResult
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            RequestCodes.POST_NOTIFICATIONS,
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RequestCodes.POST_NOTIFICATIONS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val cb = pendingNotifCallback
            pendingNotifCallback = null
            cb?.invoke(granted)
        }
    }

    override fun onDestroy() {
        moduleApp.removeFrameworkListener(frameworkListener)
        super.onDestroy()
    }

    private fun updateRecentsProtection(unlocked: Boolean) {
        val protect = !unlocked || authModel.authSettings.isEnabled
        if (!unlocked) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(!protect)
        }
    }

    private fun launchApp(entry: AppEntry): String? {
        val component = entry.app.resolvedComponent()?.let(ComponentName::unflattenFromString)
            ?: return getString(R.string.toast_no_entry)
        return try {
            startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            null
        } catch (failure: Exception) {
            getString(R.string.toast_launch_failed, failure.javaClass.simpleName)
        }
    }
}
