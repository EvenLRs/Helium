package com.hai.helium.managed

import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThawableTargetsTest {

    private val rootReady = ChannelManager.selectChannel(
        SettingsStore.ChannelPreference.AUTO, true, false,
        ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
    )
    private val adbReady = ChannelManager.selectChannel(
        SettingsStore.ChannelPreference.AUTO, false, false,
        ChannelAvailability.READY, 2000,
    )
    private val shizukuPrefWithRootAvail = ChannelManager.selectChannel(
        SettingsStore.ChannelPreference.SHIZUKU, true, false,
        ChannelAvailability.READY, 2000,
    )
    private val noChannel = ChannelManager.selectChannel(
        SettingsStore.ChannelPreference.AUTO, false, false,
        ChannelAvailability.SHIZUKU_NOT_INSTALLED, -1,
    )

    private fun frozen(
        pkg: String,
        method: FreezeMethod = FreezeMethod.DISABLE,
        appliedBy: ChannelId = ChannelId.ROOT,
        applied: AppliedState = AppliedState.FROZEN,
        thawed: Boolean = false,
    ): ManagedEntry = ManagedEntry.builder(pkg)
        .frozen(true)
        .frozenBy(method)
        .appliedBy(appliedBy)
        .applied(applied)
        .thawed(thawed)
        .build()

    @Test
    fun mixedFreezeMethodsUnderRootAreAllSelectableInOrder() {
        val entries = listOf(
            frozen("com.a", FreezeMethod.DISABLE, ChannelId.ROOT),
            frozen("com.b", FreezeMethod.HIDE, ChannelId.ROOT),
            frozen("com.c", FreezeMethod.SUSPEND, ChannelId.ROOT),
            ManagedEntry.builder("com.stash").iconHidden(true).frozen(false).build(),
        )
        val plan = ThawableTargets.classifyEntries(entries, emptySet(), rootReady)
        assertEquals(listOf("com.a", "com.b", "com.c"), plan.selectable.map { it.packageName })
        assertTrue(plan.ineligible.isEmpty())
        assertTrue(plan.restrictedForThawAll.isEmpty())
    }

    @Test
    fun adbChannelMarksRootHideAsChannelUnsupportedWithUndoRejection() {
        val entries = listOf(
            frozen("com.ok", FreezeMethod.DISABLE, ChannelId.SHIZUKU_ADB),
            frozen("com.hide", FreezeMethod.HIDE, ChannelId.ROOT),
        )
        val plan = ThawableTargets.classifyEntries(entries, emptySet(), adbReady)
        assertEquals(listOf("com.ok"), plan.selectable.map { it.packageName })
        val hideIneligible = plan.ineligible["com.hide"]
        assertNotNull(hideIneligible)
        assertEquals(ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED, hideIneligible!!.reason)
        assertNotNull(hideIneligible.undoRejection)
        assertEquals(listOf("com.hide"), plan.restrictedForThawAll.map { it.entry.packageName })
    }

    @Test
    fun preferenceConflictProducesChannelUnsupportedWithPreferenceConflictReason() {
        val entry = frozen("com.root.disable", FreezeMethod.DISABLE, ChannelId.ROOT)
        val plan = ThawableTargets.classifyEntries(listOf(entry), emptySet(), shizukuPrefWithRootAvail)
        assertTrue(plan.selectable.isEmpty())
        val ineligible = plan.ineligible.getValue("com.root.disable")
        assertEquals(ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED, ineligible.reason)
        assertEquals(
            ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT,
            ineligible.undoRejection?.reason(),
        )
        assertEquals(1, plan.restrictedForThawAll.size)
    }

    @Test
    fun excludesAlreadyThawedExternallyThawedUnknownInFlightAndMissingProperly() {
        val entries = listOf(
            frozen("com.thawed", thawed = true, applied = AppliedState.THAWED),
            frozen("com.ext", applied = AppliedState.EXTERNALLY_THAWED),
            frozen("com.unk", applied = AppliedState.UNKNOWN),
            frozen("com.inflight"),
            frozen("com.missing"),
            frozen("com.ok"),
        )
        val plan = ThawableTargets.classifyEntries(
            entries = entries,
            missingPkgs = setOf("com.missing"),
            channel = rootReady,
            unresolvedIntentPkgs = setOf("com.inflight"),
        )
        assertEquals(listOf("com.ok"), plan.selectable.map { it.packageName })
        assertEquals(ThawableTargets.IneligibleReason.ALREADY_THAWED, plan.ineligible["com.thawed"]?.reason)
        assertEquals(ThawableTargets.IneligibleReason.EXTERNALLY_THAWED, plan.ineligible["com.ext"]?.reason)
        assertEquals(ThawableTargets.IneligibleReason.STATE_UNKNOWN, plan.ineligible["com.unk"]?.reason)
        assertEquals(ThawableTargets.IneligibleReason.IN_FLIGHT_INTENT, plan.ineligible["com.inflight"]?.reason)
        assertEquals(ThawableTargets.IneligibleReason.TARGET_MISSING, plan.ineligible["com.missing"]?.reason)
        // 仅 UNKNOWN 与 IN_FLIGHT_INTENT 属于全部解冻受限跳过项；已解冻/外部解冻/已卸载不计入
        assertEquals(listOf("com.unk", "com.inflight"), plan.restrictedForThawAll.map { it.entry.packageName })
    }

    @Test
    fun probingAndUnavailableChannelReportZeroSelectableButTrackNeedingThaw() {
        val entries = listOf(frozen("com.a"), frozen("com.b", thawed = true, applied = AppliedState.THAWED))
        val probingPlan = ThawableTargets.classifyEntries(entries, emptySet(), ChannelStatus.probing())
        assertTrue(probingPlan.selectable.isEmpty())
        assertEquals(1, probingPlan.frozenNeedingThawCount)
        assertTrue(probingPlan.restrictedForThawAll.isEmpty())

        val noChannelPlan = ThawableTargets.classifyEntries(entries, emptySet(), noChannel)
        assertTrue(noChannelPlan.selectable.isEmpty())
        assertEquals(1, noChannelPlan.frozenNeedingThawCount)
        assertEquals(ThawableTargets.IneligibleReason.CHANNEL_UNAVAILABLE, noChannelPlan.ineligible["com.a"]?.reason)
    }

    @Test
    fun hideWithUnknownOrExternalOriginIsUnsupportedUnderAdbWithoutSwitching() {
        for (origin in listOf(null, ChannelId.EXTERNAL)) {
            val entry = ManagedEntry.builder("com.hide").frozen(true).frozenBy(FreezeMethod.HIDE)
                .appliedBy(origin).applied(AppliedState.FROZEN).build()
            val plan = ThawableTargets.classifyEntries(listOf(entry), emptySet(), adbReady)
            assertTrue(plan.selectable.isEmpty())
            val ineligible = plan.ineligible.getValue("com.hide")
            assertEquals(ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED, ineligible.reason)
            assertNotNull(ineligible.undoRejection)
        }
    }

    @Test
    fun nonOwnerUserHasNothingSelectable() {
        val plan = ThawableTargets.classifyEntries(listOf(frozen("com.a")), emptySet(), rootReady, userId = 10)
        assertTrue(plan.selectable.isEmpty())
        assertEquals(ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED, plan.ineligible["com.a"]?.reason)
    }
}
