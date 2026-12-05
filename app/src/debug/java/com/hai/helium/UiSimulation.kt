package com.hai.helium

import android.content.Context
import android.content.Intent
import com.hai.helium.auth.AuthGate
import com.hai.helium.auth.BiometricAvailability
import com.hai.helium.exec.Capabilities
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.ExecResult
import com.hai.helium.exec.Operation
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore

internal class UiSimulation private constructor(
    private val mode: String?,
    private val faultRules: Map<String, Set<Operation.Kind>> = emptyMap(),
    val forceOnboarding: Boolean = false,
) {
    val isActive get() = mode != null
    val connected get() = mode != null && !mode.startsWith("channel_")
    val readFailure get() = mode == "read_failure"
    val noInjection get() = mode == "no_injection"

    fun overrideSnapshot(
        context: Context,
        read: () -> ConfigStore.Snapshot,
    ): ConfigStore.Snapshot {
        if (mode != "save_unknown") return read()
        val mirror = ConfigStore(context, null).load()
        return ConfigStore.Snapshot(mirror.hidden, false, true, true)
    }

    fun saveResult(): ConfigStore.SaveStatus? = when (mode) {
        "save_unknown" -> ConfigStore.SaveStatus.UNKNOWN_STATE
        "save_restored" -> ConfigStore.SaveStatus.FAILED_RESTORED
        else -> null
    }

    fun overrideChannelStatus(real: ChannelStatus): ChannelStatus = when (mode) {
        "channel_ready_root" -> ChannelStatus(
            ChannelAvailability.READY, Capabilities.fromUid(ChannelId.ROOT, 0),
            ChannelId.ROOT, true, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )
        "channel_ready_shizuku_root" -> ChannelStatus(
            ChannelAvailability.READY, Capabilities.fromUid(ChannelId.SHIZUKU_ROOT, 0),
            ChannelId.SHIZUKU_ROOT, false, false, ChannelAvailability.READY, 0,
        )
        "channel_ready_shizuku_adb" -> ChannelStatus(
            ChannelAvailability.READY, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000),
            ChannelId.SHIZUKU_ADB, false, false, ChannelAvailability.READY, 2000,
        )
        "channel_no_root" -> ChannelStatus(
            ChannelAvailability.NO_ROOT, null, null,
            false, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )
        "channel_root_denied" -> ChannelStatus(
            ChannelAvailability.ROOT_DENIED, null, null,
            false, true, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )
        "channel_shizuku_not_installed" -> ChannelStatus(
            ChannelAvailability.SHIZUKU_NOT_INSTALLED, null, null,
            false, false, ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
        )
        "channel_shizuku_not_running" -> ChannelStatus(
            ChannelAvailability.SHIZUKU_NOT_RUNNING, null, null,
            false, false, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1,
        )
        "channel_shizuku_no_perm" -> ChannelStatus(
            ChannelAvailability.SHIZUKU_NO_PERMISSION, null, null,
            false, false, ChannelAvailability.SHIZUKU_NO_PERMISSION, -1,
        )
        "channel_shizuku_low_version" -> ChannelStatus(
            ChannelAvailability.SHIZUKU_VERSION_TOO_LOW, null, null,
            false, false, ChannelAvailability.SHIZUKU_VERSION_TOO_LOW, -1,
        )
        else -> real
    }

    fun overrideAuthGateState(): AuthGate.State? = when (mode) {
        "auth_locked" -> AuthGate.State.LOCKED
        "auth_failed" -> AuthGate.State.FAILED
        "auth_lockout" -> AuthGate.State.LOCKOUT
        "auth_lockout_permanent" -> AuthGate.State.LOCKOUT_PERMANENT
        else -> null
    }

    fun overrideBiometricAvailability(real: BiometricAvailability): BiometricAvailability = when (mode) {
        "auth_no_hardware" -> BiometricAvailability.NO_HARDWARE
        "auth_none_enrolled" -> BiometricAvailability.NONE_ENROLLED
        "auth_weak_only" -> BiometricAvailability.WEAK_ONLY
        "auth_temp_unavailable" -> BiometricAvailability.TEMP_UNAVAILABLE
        else -> real
    }

    fun overrideMissingPackages(real: Set<String>): Set<String> = when (mode) {
        "missing_and_ambiguous" -> real + "com.hai.helium.testtarget.a"
        else -> real
    }

    fun overrideStoreSnapshot(real: ManagedStore.Snapshot): ManagedStore.Snapshot = when (mode) {
        "mixed_badges" -> real.toBuilder()
            .putEntry(
                ManagedEntry.builder("com.hai.helium.testtarget.a")
                    .iconHidden(true).frozen(true).frozenBy(null)
                    .thawed(true).applied(AppliedState.THAWED).build(),
            )
            .putEntry(
                ManagedEntry.builder("com.hai.helium.testtarget.b")
                    .iconHidden(false).frozen(true).frozenBy(FreezeMethod.DISABLE)
                    .applied(AppliedState.UNKNOWN).build(),
            )
            .putEntry(
                ManagedEntry.builder("com.hai.helium.testtarget.c")
                    .iconHidden(false).frozen(true).frozenBy(FreezeMethod.DISABLE)
                    .thawed(true).applied(AppliedState.EXTERNALLY_THAWED).build(),
            )
            .buildForCommit()
        "missing_and_ambiguous" -> real.toBuilder()
            .putEntry(
                ManagedEntry.builder("com.hai.helium.testtarget.a")
                    .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE)
                    .label("TestTarget A").applied(AppliedState.FROZEN).build(),
            )
            .putEntry(
                ManagedEntry.builder("com.hai.helium.testtarget.b")
                    .iconHidden(false).frozen(true).frozenBy(FreezeMethod.HIDE)
                    .label("TestTarget B").applied(AppliedState.UNKNOWN).build(),
            )
            .buildForCommit()
        else -> real
    }

    val failTestTargetA get() = mode == "freeze_fail_a"

    internal var faultLogger: (String) -> Unit = { msg ->
        android.util.Log.i("HeliumFaultInject", msg)
    }

    fun wrapExecutor(real: PrivilegedExecutor): PrivilegedExecutor {
        if (faultRules.isEmpty() && !failTestTargetA) return real
        return object : PrivilegedExecutor {
            override fun channelId() = real.channelId()
            override fun capabilities() = real.capabilities()
            override fun currentBootId() = real.currentBootId()
            override fun isCommandConfirmedFinished(
                opId: String?,
                intentChannel: ChannelId?,
                dispatchBootId: String?,
            ) = real.isCommandConfirmedFinished(opId, intentChannel, dispatchBootId)

            override fun run(op: Operation): ExecResult {
                val pkg = op.pkg
                if (pkg != null && TestTargets.isAllowed(pkg, op.userId)) {
                    if (failTestTargetA && (op.kind == Operation.Kind.APPLY || op.kind == Operation.Kind.UNDO) &&
                        pkg == "com.hai.helium.testtarget.a"
                    ) {
                        return ExecResult.of(ExecResult.Status.REJECTED, "Simulated failure on testtarget.a")
                    }
                    val steps = faultRules[pkg]
                    if (steps != null && op.kind in steps) {
                        faultLogger("Injected failure: pkg=$pkg op=${op.kind}")
                        return ExecResult.of(ExecResult.Status.REJECTED, "Injected fault: $pkg:${op.kind}")
                    }
                }
                return real.run(op)
            }
        }
    }

    companion object {
        private val MODES = setOf(
            "read_failure", "no_injection", "save_unknown", "save_restored",
            "channel_ready_root", "channel_ready_shizuku_root", "channel_ready_shizuku_adb",
            "channel_no_root", "channel_root_denied",
            "channel_shizuku_not_installed", "channel_shizuku_not_running",
            "channel_shizuku_no_perm", "channel_shizuku_low_version",
            "auth_locked", "auth_failed", "auth_lockout", "auth_lockout_permanent",
            "auth_no_hardware", "auth_none_enrolled", "auth_weak_only", "auth_temp_unavailable",
            "missing_and_ambiguous", "mixed_badges", "freeze_fail_a",
        )

        fun from(intent: Intent?): UiSimulation {
            val mode = intent?.getStringExtra("helium_debug_simulation")
            val rawFault = intent?.getStringExtra("helium_fault_inject")
            val forceOnboarding = intent?.getBooleanExtra("force_onboarding", false) == true
            return fromRaw(mode, rawFault, forceOnboarding)
        }

        fun fromRaw(
            mode: String?,
            rawFault: String?,
            forceOnboarding: Boolean = false,
            logger: (String) -> Unit = { msg -> android.util.Log.i("HeliumFaultInject", msg) },
        ): UiSimulation {
            val rules = parseFaultRules(rawFault)
            if (rawFault != null) {
                logger("HeliumFaultInject rules loaded: $rules")
            }
            return UiSimulation(mode?.takeIf { it in MODES }, rules, forceOnboarding).also {
                it.faultLogger = logger
            }
        }

        internal fun forMode(mode: String?): UiSimulation =
            UiSimulation(mode?.takeIf { it in MODES })

        private fun parseFaultRules(raw: String?): Map<String, Set<Operation.Kind>> {
            if (raw.isNullOrBlank() || raw == "clear") return emptyMap()
            val map = LinkedHashMap<String, MutableSet<Operation.Kind>>()
            for (token in raw.split(",")) {
                val parts = token.trim().split(":")
                if (parts.size != 2) continue
                val pkg = parts[0].trim()
                if (!TestTargets.isAllowed(pkg, TestTargets.FIXED_USER_ID)) continue
                val kind = runCatching { Operation.Kind.valueOf(parts[1].trim().uppercase()) }.getOrNull() ?: continue
                map.getOrPut(pkg) { LinkedHashSet() }.add(kind)
            }
            return map
        }
    }
}
