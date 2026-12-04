package com.hai.helium

import com.hai.helium.action.TransitionPlanner
import com.hai.helium.exec.Capabilities
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.MethodPolicy
import com.hai.helium.managed.ProtectedPackages

internal data class AppToggleState(
    val iconHidden: Boolean,
    val frozen: Boolean,
)

internal data class RowActions(
    val stashOn: Boolean,
    val freezeOn: Boolean,
    val stashEnabled: Boolean,
    val freezeEnabled: Boolean,
    val stashBlocked: StashAvailability?,
    val freezeBlocked: MethodPolicy.Availability?,
)

internal data class CountSummary(val added: Int, val removed: Int, val modified: Int, val cleared: Int)

internal enum class AddDraftResult {
    ADDED,
    REMOVED,
    BOTH_OFF_BLOCKED,
}

internal data class DefaultPrefill(
    val iconHidden: Boolean,
    val frozen: Boolean,
    val lsposedUnavailableHint: Boolean,
    val freezeUnavailableReason: MethodPolicy.Availability?,
)

internal enum class StashAvailability {
    AVAILABLE,
    DISCONNECTED,
    SCOPE_MISSING,
    NOT_INJECTED,
}

internal enum class RefreezeAvailability {
    AVAILABLE,
    NO_METHOD,
    NO_CHANNEL,
    METHOD_UNSUPPORTED,
}

internal enum class BatchItemStatus {
    SUCCESS,
    FAILED,
    UNCONFIRMED_NOT_EXECUTED,
    UNCONFIRMED_ISSUED,
    KEPT_REINSTALLED_OR_AMBIGUOUS,
}

internal data class BatchPackageOutcomeItem(
    val packageName: String,
    val displayName: String,
    val status: BatchItemStatus,
    val detail: String?,
)

internal data class BatchResultSummary(
    val allSucceeded: Boolean,
    val items: List<BatchPackageOutcomeItem>,
    val failedOrUnconfirmedPackages: Set<String>,
)

internal object ManageDraft {

    /**
     * D05 统一判据：新开启收纳是否可用（预填与行内按钮共用）。
     * 仅在确定不可用时阻断（断连 / 明确缺少 system 作用域 / system 明确未注入）；
     * 未知（如 scope==null 或 injectedKnown==false）与 K5（endpointsConfirmed==false）不阻断。
     */
    fun evaluateStash(framework: FrameworkStatus): StashAvailability = when {
        !framework.connected -> StashAvailability.DISCONNECTED
        framework.systemMissing -> StashAvailability.SCOPE_MISSING
        framework.injectedKnown && framework.injectedProcesses.isEmpty() -> StashAvailability.NOT_INJECTED
        else -> StashAvailability.AVAILABLE
    }

    fun isStashAvailable(framework: FrameworkStatus): Boolean =
        evaluateStash(framework) == StashAvailability.AVAILABLE

    fun rowActions(
        toggle: AppToggleState?,
        stashAvail: StashAvailability,
        freezeAvail: MethodPolicy.Availability,
        canEdit: Boolean,
    ): RowActions {
        val stashOn = toggle?.iconHidden == true
        val freezeOn = toggle?.frozen == true
        val stashBlocked = stashAvail.takeIf { !stashOn && it != StashAvailability.AVAILABLE }
        val freezeBlocked = freezeAvail.takeIf { !freezeOn && it != MethodPolicy.Availability.AVAILABLE }
        return RowActions(
            stashOn = stashOn,
            freezeOn = freezeOn,
            stashEnabled = canEdit && stashBlocked == null,
            freezeEnabled = canEdit && freezeBlocked == null,
            stashBlocked = stashBlocked,
            freezeBlocked = freezeBlocked,
        )
    }

    fun toggleStash(toggle: AppToggleState?, actions: RowActions): AppToggleState? {
        if (!actions.stashEnabled) return toggle
        return AppToggleState(iconHidden = !actions.stashOn, frozen = actions.freezeOn)
            .takeIf { it.iconHidden || it.frozen }
    }

    fun toggleFreeze(toggle: AppToggleState?, actions: RowActions): AppToggleState? {
        if (!actions.freezeEnabled) return toggle
        return AppToggleState(iconHidden = actions.stashOn, frozen = !actions.freezeOn)
            .takeIf { it.iconHidden || it.frozen }
    }

    fun refreezeAfterToggle(pkg: String, next: AppToggleState?, refreeze: Set<String>): Set<String> =
        if (next?.frozen != true) refreeze - pkg else refreeze

    fun summarizeCounts(changes: List<TransitionPlanner.AppChange>): CountSummary {
        var added = 0
        var removed = 0
        var modified = 0
        var cleared = 0
        for (change in changes) {
            val wasInList = change.oldIconHidden || change.oldFrozen
            val willBeInList = change.newIconHidden || change.newFrozen
            when {
                change.clearMissing -> cleared++
                !wasInList && willBeInList -> added++
                wasInList && !willBeInList && !change.isMissing -> removed++
                else -> modified++
            }
        }
        return CountSummary(added, removed, modified, cleared)
    }

    fun computeDefaultPrefill(
        pkg: String,
        isSystemApp: Boolean,
        lsposedConnected: Boolean,
        defaultIconHidden: Boolean,
        defaultFrozenUser: Boolean,
        defaultFrozenSystem: Boolean,
        globalMethod: FreezeMethod?,
        capabilities: Capabilities?,
        protection: ProtectedPackages.ProtectionSnapshot,
    ): DefaultPrefill {
        val iconHidden = if (lsposedConnected) defaultIconHidden else false
        val level = ProtectedPackages.classify(pkg, isSystemApp, protection)
        val avail = MethodPolicy.evaluateForApp(globalMethod, capabilities, level, protection.queryFailed)
        val wantFrozen = if (isSystemApp) defaultFrozenSystem else defaultFrozenUser
        val frozen = avail == MethodPolicy.Availability.AVAILABLE && wantFrozen
        return DefaultPrefill(
            iconHidden = iconHidden,
            frozen = frozen,
            lsposedUnavailableHint = !lsposedConnected,
            freezeUnavailableReason = if (avail == MethodPolicy.Availability.AVAILABLE) null else avail,
        )
    }

    fun tapRow(
        pkg: String,
        current: AppToggleState?,
        prefill: DefaultPrefill,
        onUpdate: (AppToggleState?) -> Unit,
    ): AddDraftResult {
        if (current != null && (current.iconHidden || current.frozen)) {
            onUpdate(null)
            return AddDraftResult.REMOVED
        }
        if (!prefill.iconHidden && !prefill.frozen) {
            return AddDraftResult.BOTH_OFF_BLOCKED
        }
        onUpdate(AppToggleState(prefill.iconHidden, prefill.frozen))
        return AddDraftResult.ADDED
    }

    fun buildChanges(
        originalEntries: Map<String, ManagedEntry>,
        missingPackages: Set<String>,
        draftOverrides: Map<String, AppToggleState?>,
        clearMissing: Set<String>,
        systemPackages: Set<String>,
        explicitRefreezePkgs: Set<String> = emptySet(),
    ): List<TransitionPlanner.AppChange> {
        val allPkgs = LinkedHashSet<String>()
        allPkgs.addAll(originalEntries.keys)
        allPkgs.addAll(draftOverrides.keys)
        allPkgs.addAll(clearMissing)
        allPkgs.addAll(explicitRefreezePkgs)

        val result = ArrayList<TransitionPlanner.AppChange>()
        for (pkg in allPkgs) {
            val orig = originalEntries[pkg]
            val isMissing = pkg in missingPackages
            val clear = isMissing && pkg in clearMissing
            val oldIcon = orig?.iconHidden ?: false
            val oldFrozen = orig?.frozen ?: false
            val newState = if (draftOverrides.containsKey(pkg)) draftOverrides[pkg]
                else orig?.let { AppToggleState(it.iconHidden, it.frozen) }
            val newIcon = newState?.iconHidden ?: false
            val newFrozen = newState?.frozen ?: false
            val wantExplicitRefreeze = !isMissing
                && pkg in explicitRefreezePkgs
                && orig?.applied == AppliedState.EXTERNALLY_THAWED
                && newFrozen

            if (!isMissing && oldIcon == newIcon && oldFrozen == newFrozen && !wantExplicitRefreeze) {
                continue
            }
            if (isMissing && !clear) {
                continue
            }
            result.add(
                TransitionPlanner.AppChange(
                    pkg,
                    oldIcon,
                    oldFrozen,
                    orig?.frozenBy,
                    newIcon,
                    newFrozen,
                    pkg in systemPackages,
                    isMissing,
                    clear,
                    orig,
                    wantExplicitRefreeze,
                ),
            )
        }
        return result
    }

    /**
     * W3-T04(b) / W3-R2-T03: 区分外部解冻条目"重新冻结"按钮的可用状态与不可用原因。
     */
    fun evaluateRefreezeExternal(
        globalMethod: FreezeMethod?,
        channel: com.hai.helium.exec.ChannelStatus,
    ): RefreezeAvailability = when {
        globalMethod == null -> RefreezeAvailability.NO_METHOD
        !channel.isReady() || channel.capabilities == null -> RefreezeAvailability.NO_CHANNEL
        !channel.capabilities.supports(globalMethod) -> RefreezeAvailability.METHOD_UNSUPPORTED
        else -> RefreezeAvailability.AVAILABLE
    }

    fun canRefreezeExternal(
        globalMethod: FreezeMethod?,
        channel: com.hai.helium.exec.ChannelStatus,
    ): Boolean = evaluateRefreezeExternal(globalMethod, channel) == RefreezeAvailability.AVAILABLE

    /**
     * W3-T04(b): 解析本次拟显式重新冻结的外部解冻应用显示名列表（去重，空名回退包名）。
     */
    fun resolveExplicitRefreezeDisplayNames(
        originalEntries: Map<String, ManagedEntry>,
        labelsByPkg: Map<String, String>,
        changes: List<TransitionPlanner.AppChange>,
    ): List<String> {
        val seen = LinkedHashSet<String>()
        val names = ArrayList<String>()
        for (c in changes) {
            if (!c.explicitRefreeze) continue
            if (!seen.add(c.packageName)) continue
            val label = labelsByPkg[c.packageName]?.takeIf { it.isNotBlank() }
                ?: originalEntries[c.packageName]?.label?.takeIf { it.isNotBlank() }
                ?: c.packageName
            names.add(label)
        }
        return names
    }

    /**
     * D17 UI 修复：按缺失分组顺序与包名去重，解析本次拟清除的已不存在应用显示名列表。
     * 显示名为空时回退为包名；未选中、已撤销或模糊（UNKNOWN）的项不列入。
     */
    fun resolveClearMissingDisplayNames(
        missingEntries: List<ManagedEntry>,
        changes: List<TransitionPlanner.AppChange>,
    ): List<String> {
        val clearedPkgs = changes.asSequence()
            .filter { it.clearMissing }
            .map { it.packageName }
            .toSet()
        if (clearedPkgs.isEmpty()) return emptyList()

        val seen = LinkedHashSet<String>()
        val names = ArrayList<String>()
        for (entry in missingEntries) {
            if (entry.applied == AppliedState.UNKNOWN) continue
            if (entry.packageName !in clearedPkgs) continue
            if (!seen.add(entry.packageName)) continue
            names.add(entry.label?.takeIf { it.isNotBlank() } ?: entry.packageName)
        }
        return names
    }

    /**
     * W3-R3-T02: 汇总 SaveOutcome.batch 的逐包执行结果，区分成功、失败、预检未执行与命令结果不明。
     */
    fun summarizeBatchOutcome(
        outcome: SaveOutcome?,
        managedEntries: Map<String, ManagedEntry>,
        labelsByPkg: Map<String, String>,
    ): BatchResultSummary {
        val batch = outcome?.batch
            ?: return BatchResultSummary(
                allSucceeded = outcome?.result?.isApplied == true,
                items = emptyList(),
                failedOrUnconfirmedPackages = emptySet(),
            )
        if (batch.abortedOnStep1Unknown) {
            val items = batch.appOutcomes.keys.map { pkg ->
                val name = labelsByPkg[pkg]?.takeIf { it.isNotBlank() }
                    ?: managedEntries[pkg]?.label?.takeIf { it.isNotBlank() }
                    ?: pkg
                BatchPackageOutcomeItem(pkg, name, BatchItemStatus.UNCONFIRMED_NOT_EXECUTED, null)
            }
            return BatchResultSummary(false, items, batch.appOutcomes.keys.toSet())
        }
        val items = ArrayList<BatchPackageOutcomeItem>(batch.appOutcomes.size)
        val keepPkgs = LinkedHashSet<String>()
        for ((pkg, appOut) in batch.appOutcomes) {
            val s2 = appOut.step2Result
            val status = when {
                appOut.reinstalledSkipped -> BatchItemStatus.KEPT_REINSTALLED_OR_AMBIGUOUS
                appOut.step1Ok && appOut.step3Ok && (s2 == null || s2.isSuccess) -> BatchItemStatus.SUCCESS
                s2?.status == com.hai.helium.action.ActionStatus.UNKNOWN
                    || s2?.status == com.hai.helium.action.ActionStatus.TIMEOUT
                    || s2?.status == com.hai.helium.action.ActionStatus.CHANNEL_LOST -> {
                    if (s2.commandIssued) BatchItemStatus.UNCONFIRMED_ISSUED
                    else BatchItemStatus.UNCONFIRMED_NOT_EXECUTED
                }
                s2?.status in setOf(
                    com.hai.helium.action.ActionStatus.PROTECTED,
                    com.hai.helium.action.ActionStatus.PROTECTED_UNKNOWN,
                    com.hai.helium.action.ActionStatus.TARGET_MISSING,
                    com.hai.helium.action.ActionStatus.TARGET_UNCERTAIN,
                    com.hai.helium.action.ActionStatus.USER_MISMATCH,
                    com.hai.helium.action.ActionStatus.READ_ONLY_STORE,
                    com.hai.helium.action.ActionStatus.QUARANTINED,
                    com.hai.helium.action.ActionStatus.UNSUPPORTED,
                ) -> BatchItemStatus.UNCONFIRMED_NOT_EXECUTED
                else -> BatchItemStatus.FAILED
            }
            if (status != BatchItemStatus.SUCCESS) {
                keepPkgs.add(pkg)
            }
            val name = labelsByPkg[pkg]?.takeIf { it.isNotBlank() }
                ?: managedEntries[pkg]?.label?.takeIf { it.isNotBlank() }
                ?: pkg
            items.add(BatchPackageOutcomeItem(pkg, name, status, s2?.message))
        }
        return BatchResultSummary(
            allSucceeded = keepPkgs.isEmpty(),
            items = items,
            failedOrUnconfirmedPackages = keepPkgs,
        )
    }

    fun isBatchAllSucceeded(outcome: SaveOutcome?): Boolean {
        val batch = outcome?.batch ?: return outcome?.result?.isApplied == true
        if (batch.abortedOnStep1Unknown) return false
        return batch.appOutcomes.values.all { appOut ->
            !appOut.reinstalledSkipped
                && appOut.step1Ok
                && appOut.step3Ok
                && (appOut.step2Result == null || appOut.step2Result.isSuccess)
        }
    }
}
