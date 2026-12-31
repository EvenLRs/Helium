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

    @Test
    fun realDeviceFixesStringsAreTranslatedWithMatchingPlaceholders() {
        for ((key, placeholders) in mapOf(
            "refreeze_all_failed" to listOf("%1\$d"),
            "manage_search_empty" to listOf("%1\$s"),
            "manage_search_empty_permission" to emptyList(),
            "manage_search_empty_hma" to emptyList(),
            "manage_search_empty_reload_hint" to emptyList(),
            "manage_reload_apps" to emptyList(),
        )) {
            for (value in listOf(english.getValue(key), chinese.getValue(key))) {
                val actual = Regex("%[0-9]+\\$[ds]").findAll(value).map { it.value }.toList()
                assertTrue(value.isNotBlank())
                assertEquals(key, placeholders, actual)
            }
        }
    }

    @Test
    fun searchEmptyTipsNamePermissionAndHmaInChinese() {
        assertTrue(chinese.getValue("manage_search_empty_permission").contains("获取应用列表"))
        assertTrue(chinese.getValue("manage_search_empty_hma").contains("隐藏应用列表"))
    }

    @Test
    fun compactManageRowsHaveMatchingLocalizedLabels() {
        val expected = mapOf(
            "manage_header_method" to ("Freeze method: %1\$s" to "冻结方式：%1\$s"),
            "manage_mark_add" to ("Will add" to "将加入"),
            "manage_mark_remove" to ("Will remove" to "将移出"),
            "manage_mark_modify" to ("Changed" to "已改动"),
            "manage_mark_clear" to ("Will clear" to "将清除"),
            "manage_row_state_in" to ("In list" to "在管理列表"),
            "manage_row_state_out" to ("Not in list" to "不在列表"),
        )
        for ((key, values) in expected) {
            assertEquals(values.first, english[key])
            assertEquals(values.second, chinese[key])
        }
    }

    @Test
    fun connectingAndFreezeBadgeStringsExistInBothLocales() {
        for (key in listOf("value_connecting", "badge_freezing_desc", "badge_freeze_failed_desc", "badge_thawing_desc")) {
            assertTrue(key, english[key]?.isNotBlank() == true)
            assertTrue(key, chinese[key]?.isNotBlank() == true)
        }
    }

    @Test
    fun batchThawStringsMatchPlaceholdersInBothLocales() {
        val expected = mapOf(
            "batch_thaw_selected_count" to listOf("%1\$d"),
            "batch_thaw_confirm_action" to listOf("%1\$d"),
            "thaw_all_confirm_body" to listOf("%1\$d"),
            "thaw_all_confirm_body_with_skipped" to listOf("%1\$d", "%2\$d"),
            "batch_thaw_done_success" to listOf("%1\$d"),
            "batch_thaw_done_partial" to listOf("%1\$d", "%2\$d"),
            "batch_thaw_done_none_succeeded" to listOf("%1\$d"),
            "batch_thaw_details_summary" to listOf("%1\$d", "%2\$d"),
            "batch_thaw_done_already_thawed" to emptyList(),
            "menu_thaw_all" to emptyList(),
            "long_press_batch_thaw" to emptyList(),
            "batch_thaw_done_error" to emptyList(),
            "batch_thaw_done_enroll_warning" to listOf("%1\$d", "%2\$d"),
            "batch_thaw_reason_enroll_failed" to emptyList(),
        )
        for ((key, placeholders) in expected) {
            for (value in listOf(english.getValue(key), chinese.getValue(key))) {
                val actual = Regex("%[0-9]+\\$[ds]").findAll(value).map { it.value }.toList()
                assertTrue(key, value.isNotBlank())
                assertEquals(key, placeholders, actual)
            }
        }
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
