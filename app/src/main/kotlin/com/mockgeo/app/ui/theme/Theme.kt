package com.mockgeo.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val LightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEAF1FF),
    onPrimaryContainer = Color(0xFF1745A5),
    secondary = Color(0xFF506078),
    secondaryContainer = Color(0xFFECF0F6),
    tertiary = Color(0xFF0B8277),
    surface = Color(0xFFFCFDFF),
    background = Color(0xFFF3F6FB),
    surfaceContainer = Color(0xFFF0F4FA),
    surfaceContainerLow = Color(0xFFF6F8FC),
    surfaceContainerHigh = Color(0xFFE8EEF6),
    onSurface = Color(0xFF182237),
    onSurfaceVariant = Color(0xFF68758A),
    outlineVariant = Color(0xFFE0E6EF),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9ABDFF),
    onPrimary = Color(0xFF082C70),
    primaryContainer = Color(0xFF193B75),
    onPrimaryContainer = Color(0xFFD9E6FF),
    secondary = Color(0xFFB9C7DC),
    secondaryContainer = Color(0xFF243247),
    tertiary = Color(0xFF70D5C8),
    surface = Color(0xFF111927),
    background = Color(0xFF0D1420),
    surfaceContainer = Color(0xFF172234),
    surfaceContainerLow = Color(0xFF141E2E),
    surfaceContainerHigh = Color(0xFF1E2C42),
    onSurface = Color(0xFFE6EEF9),
    onSurfaceVariant = Color(0xFF9AA9BF),
    outlineVariant = Color(0xFF2B3A52),
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun MockGeoTheme(theme: String = "system", content: @Composable () -> Unit) {
    val dark = when (theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val colors = if (dark) DarkColors else LightColors
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialTheme(colorScheme = colors) {
        // MaterialTheme does not reset LocalContentColor. Custom/alpha surfaces fall
        // back to this value, so a nested user-selected theme must override it too.
        CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
            content()
        }
    }
}
