package com.hai.helium

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class ManageRowMetricsTest {
    @Test
    fun actionContentAlignsWithAppName() {
        with(ManageRowMetrics) {
            assertEquals(68.dp, ContentStart)
            assertEquals(StartPadding + IconSize + IconGap, ContentStart)
        }
    }

    @Test
    fun compactRowKeepsFullSizeToggleTargets() {
        assertEquals(48.dp, ManageRowMetrics.ToggleSlot)
        assertEquals(64.dp, ManageRowMetrics.RowMinHeight)
    }
}
