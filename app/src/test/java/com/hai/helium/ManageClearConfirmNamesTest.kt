package com.hai.helium

import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageClearConfirmNamesTest {

    private fun missingEntry(pkg: String, label: String?, applied: AppliedState = AppliedState.FROZEN): ManagedEntry =
        ManagedEntry.builder(pkg)
            .label(label)
            .iconHidden(true)
            .frozen(true)
            .frozenBy(FreezeMethod.DISABLE)
            .applied(applied)
            .build()

    @Test
    fun multipleMissingEntriesPreserveGroupOrderAndDeduplicate() {
        val e1 = missingEntry("com.hai.helium.testtarget.a", "TestTarget A")
        val e2 = missingEntry("com.hai.helium.testtarget.c", "TestTarget C")
        val dup = missingEntry("com.hai.helium.testtarget.a", "Duplicate A")
        val entries = listOf(e1, e2, dup)

        val changes = ManageDraft.buildChanges(
            originalEntries = mapOf(e1.packageName to e1, e2.packageName to e2),
            draftOverrides = emptyMap(),
            missingPackages = setOf(e1.packageName, e2.packageName),
            clearMissing = setOf(e1.packageName, e2.packageName),
            systemPackages = emptySet(),
        )

        val names = ManageDraft.resolveClearMissingDisplayNames(entries, changes)
        assertEquals(listOf("TestTarget A", "TestTarget C"), names)
    }

    @Test
    fun blankOrNullLabelFallsBackToPackageName() {
        val blank = missingEntry("com.example.blank", "   ")
        val nul = missingEntry("com.example.null", null)
        val entries = listOf(blank, nul)

        val changes = ManageDraft.buildChanges(
            originalEntries = mapOf(blank.packageName to blank, nul.packageName to nul),
            draftOverrides = emptyMap(),
            missingPackages = setOf(blank.packageName, nul.packageName),
            clearMissing = setOf(blank.packageName, nul.packageName),
            systemPackages = emptySet(),
        )

        val names = ManageDraft.resolveClearMissingDisplayNames(entries, changes)
        assertEquals(listOf("com.example.blank", "com.example.null"), names)
    }

    @Test
    fun unselectedUndoneAndAmbiguousEntriesAreExcluded() {
        val a = missingEntry("com.hai.helium.testtarget.a", "TestTarget A")
        val b = missingEntry("com.hai.helium.testtarget.b", "TestTarget B", AppliedState.UNKNOWN)
        val c = missingEntry("com.hai.helium.testtarget.c", "TestTarget C")
        val entries = listOf(a, b, c)

        // 只选 A（B 模糊，C 未选）
        val changesOnlyA = ManageDraft.buildChanges(
            originalEntries = mapOf(a.packageName to a, b.packageName to b, c.packageName to c),
            draftOverrides = emptyMap(),
            missingPackages = setOf(a.packageName, b.packageName, c.packageName),
            clearMissing = setOf(a.packageName, b.packageName),
            systemPackages = emptySet(),
        )
        assertEquals(listOf("TestTarget A"), ManageDraft.resolveClearMissingDisplayNames(entries, changesOnlyA))

        // 撤销 A 后不列 A
        val changesUndone = ManageDraft.buildChanges(
            originalEntries = mapOf(a.packageName to a, b.packageName to b, c.packageName to c),
            draftOverrides = emptyMap(),
            missingPackages = setOf(a.packageName, b.packageName, c.packageName),
            clearMissing = emptySet(),
            systemPackages = emptySet(),
        )
        assertTrue(ManageDraft.resolveClearMissingDisplayNames(entries, changesUndone).isEmpty())
    }

    @Test
    fun longListPreservesAllNamesWithoutSilentTruncation() {
        val entries = (1..50).map { i ->
            missingEntry("com.example.missing.$i", "Missing App $i")
        }
        val pkgs = entries.map { it.packageName }.toSet()
        val changes = ManageDraft.buildChanges(
            originalEntries = entries.associateBy { it.packageName },
            draftOverrides = emptyMap(),
            missingPackages = pkgs,
            clearMissing = pkgs,
            systemPackages = emptySet(),
        )

        val names = ManageDraft.resolveClearMissingDisplayNames(entries, changes)
        assertEquals(50, names.size)
        assertEquals("Missing App 1", names.first())
        assertEquals("Missing App 50", names.last())
    }
}
