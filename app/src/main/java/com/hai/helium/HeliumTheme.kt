@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.hai.helium

import android.app.Activity
import android.content.Context
import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat

internal val RobotoFlex = FontFamily(Font(R.font.roboto_flex))
internal val expressiveMotion = MotionScheme.expressive()

private val brandLight = lightColorScheme(
    primary = Color(0xff3859b1), onPrimary = Color.White,
    primaryContainer = Color(0xffdbe1ff), onPrimaryContainer = Color(0xff1a4198),
    secondary = Color(0xff575e74), onSecondary = Color.White,
    secondaryContainer = Color(0xffdce1fd), onSecondaryContainer = Color(0xff40465c),
    tertiary = Color(0xff944b00), onTertiary = Color.White,
    tertiaryContainer = Color(0xffffdcc5), onTertiaryContainer = Color(0xff703700),
    error = Color(0xffba1a1a), onError = Color.White,
    errorContainer = Color(0xffffdad6), onErrorContainer = Color(0xff93000a),
    background = Color(0xfffaf8fe), onBackground = Color(0xff1b1b20),
    surface = Color(0xfffaf8fe), onSurface = Color(0xff1b1b20),
    surfaceVariant = Color(0xffe1e2ec), onSurfaceVariant = Color(0xff444650),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xfff5f3f9),
    surfaceContainer = Color(0xffefedf3), surfaceContainerHigh = Color(0xffe9e7ed),
    surfaceContainerHighest = Color(0xffe3e2e7), surfaceBright = Color(0xfffaf8fe),
    surfaceDim = Color(0xffdcd9e1), outline = Color(0xff757681), outlineVariant = Color(0xffc5c6d1),
    inverseSurface = Color(0xff2f3035), inverseOnSurface = Color(0xfff2f0f6),
    inversePrimary = Color(0xffb4c5ff), scrim = Color.Black,
)

private val brandDark = darkColorScheme(
    primary = Color(0xffb4c5ff), onPrimary = Color(0xff002a77),
    primaryContainer = Color(0xff1a4198), onPrimaryContainer = Color(0xffdbe1ff),
    secondary = Color(0xffc0c5e0), onSecondary = Color(0xff293044),
    secondaryContainer = Color(0xff40465c), onSecondaryContainer = Color(0xffdce1fd),
    tertiary = Color(0xffffb783), onTertiary = Color(0xff4f2500),
    tertiaryContainer = Color(0xff703700), onTertiaryContainer = Color(0xffffdcc5),
    error = Color(0xffffb4ab), onError = Color(0xff690005),
    errorContainer = Color(0xff93000a), onErrorContainer = Color(0xffffdad6),
    background = Color(0xff121317), onBackground = Color(0xffe3e2e7),
    surface = Color(0xff121317), onSurface = Color(0xffe3e2e7),
    surfaceVariant = Color(0xff444650), onSurfaceVariant = Color(0xffc5c6d1),
    surfaceContainerLowest = Color(0xff0d0e12), surfaceContainerLow = Color(0xff1b1b20),
    surfaceContainer = Color(0xff1f1f24), surfaceContainerHigh = Color(0xff292a2e),
    surfaceContainerHighest = Color(0xff343439), surfaceBright = Color(0xff39393e),
    surfaceDim = Color(0xff121317), outline = Color(0xff8f909b), outlineVariant = Color(0xff444650),
    inverseSurface = Color(0xffe3e2e7), inverseOnSurface = Color(0xff2f3035),
    inversePrimary = Color(0xff3859b1), scrim = Color.Black,
)

@Composable
internal fun HeliumTheme(dark: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val light = remember(context) { palette(context, false) }
    val darkPalette = remember(context) { palette(context, true) }
    val fraction by animateFloatAsState(
        if (dark) 1f else 0f, spring(dampingRatio = 1f, stiffness = 1600f), label = "Theme",
    )
    val colors = when (fraction) {
        0f -> light
        1f -> darkPalette
        else -> interpolatePalette(light, darkPalette, fraction)
    }
    SideEffect {
        val window = (context as? Activity)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialExpressiveTheme(colorScheme = colors, motionScheme = expressiveMotion, content = content)
}

private fun palette(context: Context, dark: Boolean): ColorScheme {
    if (Build.VERSION.SDK_INT >= 31) {
        return if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    return if (dark) brandDark else brandLight
}

private fun interpolatePalette(light: ColorScheme, dark: ColorScheme, fraction: Float): ColorScheme {
    fun blend(a: Color, b: Color) = lerp(a, b, fraction)
    return light.copy(
        primary = blend(light.primary, dark.primary), onPrimary = blend(light.onPrimary, dark.onPrimary),
        primaryContainer = blend(light.primaryContainer, dark.primaryContainer),
        onPrimaryContainer = blend(light.onPrimaryContainer, dark.onPrimaryContainer),
        secondary = blend(light.secondary, dark.secondary),
        onSecondary = blend(light.onSecondary, dark.onSecondary),
        secondaryContainer = blend(light.secondaryContainer, dark.secondaryContainer),
        onSecondaryContainer = blend(light.onSecondaryContainer, dark.onSecondaryContainer),
        tertiary = blend(light.tertiary, dark.tertiary), onTertiary = blend(light.onTertiary, dark.onTertiary),
        tertiaryContainer = blend(light.tertiaryContainer, dark.tertiaryContainer),
        onTertiaryContainer = blend(light.onTertiaryContainer, dark.onTertiaryContainer),
        error = blend(light.error, dark.error), onError = blend(light.onError, dark.onError),
        errorContainer = blend(light.errorContainer, dark.errorContainer),
        onErrorContainer = blend(light.onErrorContainer, dark.onErrorContainer),
        background = blend(light.background, dark.background), onBackground = blend(light.onBackground, dark.onBackground),
        surface = blend(light.surface, dark.surface), onSurface = blend(light.onSurface, dark.onSurface),
        surfaceVariant = blend(light.surfaceVariant, dark.surfaceVariant),
        onSurfaceVariant = blend(light.onSurfaceVariant, dark.onSurfaceVariant),
        surfaceTint = blend(light.surfaceTint, dark.surfaceTint),
        surfaceDim = blend(light.surfaceDim, dark.surfaceDim), surfaceBright = blend(light.surfaceBright, dark.surfaceBright),
        surfaceContainerLowest = blend(light.surfaceContainerLowest, dark.surfaceContainerLowest),
        surfaceContainerLow = blend(light.surfaceContainerLow, dark.surfaceContainerLow),
        surfaceContainer = blend(light.surfaceContainer, dark.surfaceContainer),
        surfaceContainerHigh = blend(light.surfaceContainerHigh, dark.surfaceContainerHigh),
        surfaceContainerHighest = blend(light.surfaceContainerHighest, dark.surfaceContainerHighest),
        inversePrimary = blend(light.inversePrimary, dark.inversePrimary),
        inverseSurface = blend(light.inverseSurface, dark.inverseSurface),
        inverseOnSurface = blend(light.inverseOnSurface, dark.inverseOnSurface),
        outline = blend(light.outline, dark.outline), outlineVariant = blend(light.outlineVariant, dark.outlineVariant),
        scrim = blend(light.scrim, dark.scrim),
    )
}
