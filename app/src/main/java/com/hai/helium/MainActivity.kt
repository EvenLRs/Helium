package com.hai.helium

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    private val model by viewModels<HeliumModel>()
    private var simulation by mutableStateOf(UiSimulation.from(null))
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
            HeliumApp(model, simulation, ::launchApp)
        }
    }

    override fun onResume() {
        super.onResume()
        model.refresh(applicationContext, simulation)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        simulation = UiSimulation.from(intent)
        model.clearSimulationResult()
        model.refresh(applicationContext, simulation)
    }

    override fun onDestroy() {
        moduleApp.removeFrameworkListener(frameworkListener)
        super.onDestroy()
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
