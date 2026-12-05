package com.hai.helium

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class ManageRowMetricsTest {
    @Test
    fun actionContentAlignsWithAppIcon() {
        with(ManageRowMetrics) {
            assertEquals(72.dp, ContentStart)
            assertEquals(HorizontalPadding + CheckboxSlot + SlotGap, ContentStart)
        }
    }
}
