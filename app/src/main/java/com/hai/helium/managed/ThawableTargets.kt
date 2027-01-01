package com.hai.helium.managed

import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.Operation
import com.hai.helium.exec.UserResolver

/**
 * 批量解冻 / 全部解冻的目标资格分类（纯逻辑，不依赖 Android）。
 * 复用 ChannelManager.resolveTargetChannel / undoRejection，保证与单应用解冻的 A-T11 "不自动改道" 规则完全一致。
 */
object ThawableTargets {

    enum class IneligibleReason {
        ALREADY_THAWED,
        EXTERNALLY_THAWED,
        STATE_UNKNOWN,
        IN_FLIGHT_INTENT,
        CHANNEL_UNSUPPORTED,
        CHANNEL_UNAVAILABLE,
        TARGET_MISSING,
    }

    sealed interface Eligibility {
        val entry: ManagedEntry

        data class Selectable(
            override val entry: ManagedEntry,
            val method: FreezeMethod?,
        ) : Eligibility

        data class Ineligible(
            override val entry: ManagedEntry,
            val reason: IneligibleReason,
            val undoRejection: ChannelManager.UndoRejection? = null,
        ) : Eligibility
    }

    data class Plan(
        val selectable: List<ManagedEntry>,
        val ineligible: Map<String, Eligibility.Ineligible>,
        val restrictedForThawAll: List<Eligibility.Ineligible>,
    ) {
        val selectablePackages: Set<String>
            get() = selectable.mapTo(LinkedHashSet()) { it.packageName }

        /** 冻结区中仍处于已冻结（未临时解冻、未外部解冻、未缺失）的应用总数。 */
        val frozenNeedingThawCount: Int
            get() = selectable.size + restrictedForThawAll.size +
                ineligible.values.count { it.reason == IneligibleReason.CHANNEL_UNAVAILABLE }
    }

    fun classify(
        view: ManagedView?,
        channel: ChannelStatus,
        unresolvedIntentPkgs: Set<String> = emptySet(),
        userId: Int = UserResolver.OWNER_USER_ID,
    ): Plan {
        if (view == null) {
            return Plan(emptyList(), emptyMap(), emptyList())
        }
        val missing = view.missingEntries().mapTo(HashSet()) { it.packageName }
        return classifyEntries(view.allEntries().values, missing, channel, unresolvedIntentPkgs, userId)
    }

    fun classifyEntries(
        entries: Collection<ManagedEntry>,
        missingPkgs: Set<String>,
        channel: ChannelStatus,
        unresolvedIntentPkgs: Set<String> = emptySet(),
        userId: Int = UserResolver.OWNER_USER_ID,
    ): Plan {
        val selectable = ArrayList<ManagedEntry>()
        val ineligible = LinkedHashMap<String, Eligibility.Ineligible>()
        val restricted = ArrayList<Eligibility.Ineligible>()

        for (entry in entries) {
            if (!entry.frozen) continue
            val decision = classifyOne(entry, missingPkgs, channel, unresolvedIntentPkgs, userId)
            when (decision) {
                is Eligibility.Selectable -> selectable.add(entry)
                is Eligibility.Ineligible -> {
                    ineligible[entry.packageName] = decision
                    if (decision.reason == IneligibleReason.CHANNEL_UNSUPPORTED ||
                        decision.reason == IneligibleReason.STATE_UNKNOWN ||
                        decision.reason == IneligibleReason.IN_FLIGHT_INTENT
                    ) {
                        restricted.add(decision)
                    }
                }
            }
        }
        return Plan(
            selectable = selectable.toList(),
            ineligible = ineligible.toMap(),
            restrictedForThawAll = restricted.toList(),
        )
    }

    private fun classifyOne(
        entry: ManagedEntry,
        missingPkgs: Set<String>,
        channel: ChannelStatus,
        unresolvedIntentPkgs: Set<String>,
        userId: Int,
    ): Eligibility {
        val pkg = entry.packageName
        // 非主用户一律拒绝，不提供任何可选目标。
        if (!UserResolver.isOwnerUser(userId)) {
            return Eligibility.Ineligible(entry, IneligibleReason.CHANNEL_UNSUPPORTED)
        }
        if (pkg in missingPkgs) {
            return Eligibility.Ineligible(entry, IneligibleReason.TARGET_MISSING)
        }
        if (entry.applied == AppliedState.EXTERNALLY_THAWED) {
            return Eligibility.Ineligible(entry, IneligibleReason.EXTERNALLY_THAWED)
        }
        if (entry.thawed) {
            return Eligibility.Ineligible(entry, IneligibleReason.ALREADY_THAWED)
        }
        if (entry.applied == AppliedState.UNKNOWN) {
            return Eligibility.Ineligible(entry, IneligibleReason.STATE_UNKNOWN)
        }
        if (pkg in unresolvedIntentPkgs) {
            return Eligibility.Ineligible(entry, IneligibleReason.IN_FLIGHT_INTENT)
        }
        if (channel.availability == ChannelAvailability.UNKNOWN_PROBING) {
            return Eligibility.Ineligible(entry, IneligibleReason.CHANNEL_UNAVAILABLE)
        }
        if (!channel.isReady()) {
            val rejection = entry.frozenBy?.let { ChannelManager.undoRejection(channel, entry.appliedBy, it) }
            return Eligibility.Ineligible(entry, IneligibleReason.CHANNEL_UNAVAILABLE, rejection)
        }
        val method = entry.frozenBy ?: return Eligibility.Selectable(entry, null)
        val op = Operation.undo(method, pkg, userId, entry.origEnabledRaw)
        val chosen = ChannelManager.resolveTargetChannel(op, channel, entry.appliedBy, null)
        if (chosen == null || !ChannelManager.isChannelReadyFor(channel, chosen, method)) {
            val rejection = ChannelManager.undoRejection(channel, entry.appliedBy, method)
            return Eligibility.Ineligible(entry, IneligibleReason.CHANNEL_UNSUPPORTED, rejection)
        }
        return Eligibility.Selectable(entry, method)
    }
}
