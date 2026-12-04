package com.hai.helium

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hai.helium.action.*
import com.hai.helium.exec.DumpsysParser
import com.hai.helium.exec.Operation
import com.hai.helium.exec.OperationTable
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.exec.RootCommandBuilder
import com.hai.helium.exec.UserResolver
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.ProtectedPackages
import com.hai.helium.managed.SettingsStore
import com.hai.helium.platform.AppStateReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Debug 专用冻结实验室（T4.11 / A-T01）：仅允许对 {@link TestTargets#PACKAGES} 执行测试。
 * 不包含在 release APK 中。
 */
class FreezeLabActivity : ComponentActivity() {

    companion object {
        private const val TAG = "HeliumFreezeLab"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext as ModuleApp
        val quarantine = QuarantineTracker()
        val coordinator = OperationCoordinator(app.managedStore(), quarantine, System::currentTimeMillis)
        val stateReader = AppStateReader(this)
        val engine = FreezeEngine(coordinator, stateReader, quarantine, System::currentTimeMillis)

        setContent {
            HeliumTheme(dark = false) {
                var selectedPkg by remember { mutableStateOf(TestTargets.PACKAGES.first()) }
                var selectedPref by remember { mutableStateOf(app.settingsStore().channelPreference) }
                var forceStopOnFreeze by remember { mutableStateOf(true) }
                var logText by remember { mutableStateOf("Ready (user=${UserResolver.resolveCurrentUserId()})") }
                val scope = rememberCoroutineScope()

                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Freeze Lab (Debug Only)", style = MaterialTheme.typography.headlineSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TestTargets.PACKAGES.forEach { pkg ->
                                FilterChip(
                                    selected = selectedPkg == pkg,
                                    onClick = { selectedPkg = pkg },
                                    label = { Text(pkg.substringAfterLast('.')) },
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsStore.ChannelPreference.entries.forEach { pref ->
                                FilterChip(
                                    selected = selectedPref == pref,
                                    onClick = {
                                        selectedPref = pref
                                        app.settingsStore().channelPreference = pref
                                        scope.launch(Dispatchers.IO) { app.channelManager().probeNow() }
                                    },
                                    label = { Text(pref.name) },
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox(checked = forceStopOnFreeze, onCheckedChange = { forceStopOnFreeze = it })
                            Text("forceStopOnFreeze (Q-G)")
                        }
                        FreezeMethod.entries.forEach { method ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        logText = withContext(Dispatchers.IO) {
                                            runLabOp(app, engine, selectedPkg, true, method, forceStopOnFreeze)
                                        }
                                    }
                                }) { Text("Apply ${method.name}") }
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        logText = withContext(Dispatchers.IO) {
                                            runLabOp(app, engine, selectedPkg, false, method, forceStopOnFreeze)
                                        }
                                    }
                                }) { Text("Undo ${method.name}") }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    logText = withContext(Dispatchers.IO) {
                                        if (!TestTargets.isAllowed(selectedPkg, TestTargets.FIXED_USER_ID)) {
                                            "Rejected: not in TestTargets"
                                        } else {
                                            app.channelManager().probeNow()
                                            val lease = app.channelManager().acquire(
                                                Operation.forceStop(selectedPkg, 0), null, null,
                                            )
                                            if (!lease.acquired) "No channel: ${lease.rejectReason}"
                                            else lease.use {
                                                val r = engine.forceStop(
                                                    selectedPkg, 0, false,
                                                    ProtectedPackages.ProtectionSnapshot.of(emptySet(), false),
                                                    it.executor,
                                                )
                                                val msg = "ForceStop: ${r.status} ch=${r.channel} msg=${r.message}"
                                                Log.i(TAG, msg)
                                                msg
                                            }
                                        }
                                    }
                                }
                            }) { Text("Force Stop") }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    logText = withContext(Dispatchers.IO) {
                                        readPublicAndPriv(app, stateReader, selectedPkg)
                                    }
                                }
                            }) { Text("Read D11") }
                            OutlinedButton(onClick = {
                                logText = runD36Fixtures()
                            }) { Text("Fixtures D36") }
                        }
                        HorizontalDivider()
                        Text(logText, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    private fun runLabOp(
        app: ModuleApp,
        engine: FreezeEngine,
        pkg: String,
        apply: Boolean,
        method: FreezeMethod,
        forceStopOnFreeze: Boolean,
    ): String {
        if (!TestTargets.isAllowed(pkg, TestTargets.FIXED_USER_ID)) {
            return "Rejected: $pkg not in TestTargets"
        }
        val entry = if (apply) {
            app.managedStore().load().entries[pkg]
        } else {
            FreezeLabRunner.findTrustedEntry(app.managedStore(), pkg)
        }
        val plan = FreezeLabRunner.prepareOp(pkg, apply, method, entry)
        app.channelManager().probeNow()
        Log.i(TAG, "START pkg=$pkg op=${plan.op.toOpCode()} forceStop=$forceStopOnFreeze cmd=${plan.cmdStr} chPref=${plan.preferredChannel} note=${plan.note}")
        val lease = app.channelManager().acquire(plan.op, plan.preferredChannel, null)
        if (!lease.acquired) {
            return "Channel unavailable: ${lease.rejectReason}"
        }
        return lease.use {
            val out = FreezeLabRunner.executeOp(
                engine = engine,
                stateReader = AppStateReader(this),
                pkg = pkg,
                apply = apply,
                plan = plan,
                forceStopOnFreeze = forceStopOnFreeze,
                executor = it.executor,
            )
            Log.i(TAG, out.summary)
            out.summary
        }
    }

    private fun readPublicAndPriv(app: ModuleApp, reader: AppStateReader, pkg: String): String {
        if (!TestTargets.isAllowed(pkg, TestTargets.FIXED_USER_ID)) {
            return "Rejected: $pkg not in TestTargets"
        }
        app.channelManager().probeNow()
        val lease = app.channelManager().acquire(Operation.readState(pkg, 0), null, null)
        val st = if (lease.acquired) {
            lease.use { reader.read(pkg, 0, it.executor) }
        } else {
            reader.read(pkg, 0, null)
        }
        val msg = "D11 READ pkg=$pkg exists=${st.exists} installedFlag=${st.installedFlag} " +
            "hidden=${st.hidden} enabled=${st.enabledSetting} suspended=${st.suspended} " +
            "suspendOwner=${st.suspendOwner} privUsed=${st.privilegedReadUsed} readFailed=${st.readFailed}"
        Log.i(TAG, msg)
        return msg
    }

    private fun runD36Fixtures(): String {
        val uninstalledDump = "Package [com.hai.helium.testtarget.a] (1):\n" +
            "  User 0: ceDataInode=0 installed=false hidden=false stopped=true enabled=0\n"
        val corruptDump = "GARBAGE_UNPARSEABLE_OUTPUT"
        val p1 = DumpsysParser.parsePackageState(uninstalledDump, 0, "com.hai.helium.testtarget.a", 0)
        val p2 = DumpsysParser.parsePackageState(corruptDump, 0, "com.hai.helium.testtarget.a", 0)
        val msg = "D36 FIXTURES:\n" +
            "1) uninstalled_fixture: parsed=${p1 != null} found=${p1?.found} installed=${p1?.installedFlag} hidden=${p1?.hidden}\n" +
            "2) ambiguous_fixture: parsed=$p2 (null -> AMBIGUOUS, entry preserved)"
        Log.i(TAG, msg)
        return msg
    }
}

internal object FreezeLabRunner {

    data class PreparedOp(
        val op: Operation,
        val method: FreezeMethod,
        val entry: ManagedEntry?,
        val preferredChannel: ChannelId?,
        val cmdStr: String,
        val note: String,
    )

    data class LabOutcome(
        val result: ActionResult,
        val observedEnabledSetting: Int?,
        val note: String,
        val summary: String,
    )

    fun findTrustedEntry(store: ManagedStore, pkg: String): ManagedEntry? {
        val entry = store.load().entries[pkg] ?: return null
        val isRecordedFrozen = entry.frozen || entry.applied == AppliedState.FROZEN || entry.frozenBy != null
        return if (isRecordedFrozen) entry else null
    }

    fun prepareOp(
        pkg: String,
        apply: Boolean,
        requestedMethod: FreezeMethod,
        trustedEntry: ManagedEntry?,
    ): PreparedOp {
        if (apply) {
            val op = Operation.apply(requestedMethod, pkg, TestTargets.FIXED_USER_ID)
            val cmdStr = RootCommandBuilder.buildSingleCommand(op.toOpCode(), pkg, TestTargets.FIXED_USER_ID)
            return PreparedOp(op, requestedMethod, trustedEntry, null, cmdStr, "apply")
        }
        val effectiveMethod = trustedEntry?.frozenBy ?: requestedMethod
        val origEnabled = trustedEntry?.origEnabledRaw
        val op = Operation.undo(effectiveMethod, pkg, TestTargets.FIXED_USER_ID, origEnabled)
        val cmdStr = RootCommandBuilder.buildSingleCommand(op.toOpCode(), pkg, TestTargets.FIXED_USER_ID)
        val note = if (trustedEntry == null || (effectiveMethod == FreezeMethod.DISABLE && origEnabled == null)) {
            "无可信原值、保守启用"
        } else {
            "trustedOrig=$origEnabled"
        }
        return PreparedOp(op, effectiveMethod, trustedEntry, trustedEntry?.appliedBy, cmdStr, note)
    }

    fun executeOp(
        engine: FreezeEngine,
        stateReader: AppStateReader,
        pkg: String,
        apply: Boolean,
        plan: PreparedOp,
        forceStopOnFreeze: Boolean,
        executor: PrivilegedExecutor,
    ): LabOutcome {
        val res = if (apply) {
            engine.apply(
                pkg, TestTargets.FIXED_USER_ID, plan.method, forceStopOnFreeze, false,
                ProtectedPackages.ProtectionSnapshot.of(emptySet(), false),
                executor, plan.entry,
            )
        } else {
            engine.undo(pkg, TestTargets.FIXED_USER_ID, plan.method, plan.entry, executor, true)
        }
        val postRead = stateReader.read(pkg, TestTargets.FIXED_USER_ID, executor)
        val summary = "DONE pkg=$pkg op=${if (apply) "APPLY" else "UNDO"} ${plan.method} (${plan.note}) -> " +
            "status=${res.status}, ch=${res.channel}, enabled=${postRead.enabledSetting}, " +
            "fsSentApplyFail=${res.forceStopSentApplyFailed}, launchable=${res.launchableNow}, " +
            "attr=${res.attributed}, msg=${res.message}"
        return LabOutcome(res, postRead.enabledSetting, plan.note, summary)
    }
}
