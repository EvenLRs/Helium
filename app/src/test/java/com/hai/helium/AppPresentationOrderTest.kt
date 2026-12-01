package com.hai.helium

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class AppPresentationOrderTest {
    @Test
    fun chineseUsesPinyinEvenWithTraditionalChineseLocale() {
        val apps = listOf(entry("微信", "weixin"), entry("支付宝", "zhifubao"), entry("百度", "baidu"))

        assertEquals(
            listOf("baidu", "weixin", "zhifubao"),
            apps.inPresentationOrder(Locale.TAIWAN).map { it.packageName },
        )
    }

    @Test
    fun swedishUsesItsAlphabetAndBreaksNameTiesByPackage() {
        val apps = listOf(
            entry("Äpple", "apple"), entry("Zebra", "zebra.two"), entry("Zebra", "zebra.one"),
        )

        assertEquals(
            listOf("zebra.one", "zebra.two", "apple"),
            apps.inPresentationOrder(Locale.forLanguageTag("sv-SE")).map { it.packageName },
        )
    }

    private fun entry(label: String, pkg: String): AppEntry =
        AppEntry(LaunchableApp(pkg, label, emptyList(), null, AppType.USER), null)
}
