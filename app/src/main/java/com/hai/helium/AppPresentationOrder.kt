package com.hai.helium

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLocale
import java.text.Collator
import java.util.Locale

@Composable
internal fun rememberAppOrder(apps: List<AppEntry>): List<AppEntry> {
    val locale = LocalLocale.current.platformLocale
    return remember(apps, locale) { apps.inPresentationOrder(locale) }
}

internal fun List<AppEntry>.inPresentationOrder(locale: Locale): List<AppEntry> {
    // Traditional Chinese locales may default to stroke order. Use pinyin for all Chinese locales.
    val collationLocale = if (locale.language == "zh") Locale.SIMPLIFIED_CHINESE else locale
    val collator = Collator.getInstance(collationLocale)
    return sortedWith { left, right ->
        val byLabel = collator.compare(left.app.label, right.app.label)
        if (byLabel != 0) byLabel else left.packageName.compareTo(right.packageName)
    }
}
