package com.hai.helium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class StringResourcesTest {
    private val english = readStrings("values")
    private val chinese = readStrings("values-zh")

    @Test
    fun translatedStringKeysMatch() {
        assertEquals(english.keys, chinese.keys)
    }

    @Test
    fun autoPreferenceLabelHasNoQualifier() {
        assertEquals("Auto", english["channel_pref_auto"])
        assertEquals("自动", chinese["channel_pref_auto"])
    }

    @Test
    fun activeChannelFormatAcceptsChannelName() {
        assertEquals("Active: %1\$s", english["channel_status_active"])
        assertEquals("当前启用：%1\$s", chinese["channel_status_active"])
    }

    @Test
    fun oldRootHeadlineIsRemovedInBothLocales() {
        assertFalse("channel_status_ready_root" in english)
        assertFalse("channel_status_ready_root" in chinese)
    }

    @Test
    fun modifiedSummaryAcceptsCountInBothLocales() {
        assertTrue(english["changes_summary_modify"]?.contains("%1\$d") == true)
        assertTrue(chinese["changes_summary_modify"]?.contains("%1\$d") == true)
    }

    @Test
    fun addedAndRemovedSummariesUseActionPrefixesInBothLocales() {
        assertEquals("Add +%1\$d", english["changes_summary_add"])
        assertEquals("加入 +%1\$d", chinese["changes_summary_add"])
        assertEquals("Remove −%1\$d", english["changes_summary_remove"])
        assertEquals("移出 −%1\$d", chinese["changes_summary_remove"])
    }

    private fun readStrings(directory: String): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$directory/strings.xml"))
        val elements = document.getElementsByTagName("string")
        return (0 until elements.length).associate { index ->
            val element = elements.item(index) as Element
            element.getAttribute("name") to element.textContent
        }
    }
}
