package com.visionaid.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private fun schemeFor(c: VisionColors) = if (c.isDark) {
    darkColorScheme(
        background = c.background, onBackground = c.text,
        surface = c.surface, onSurface = c.text,
        surfaceVariant = c.paper, onSurfaceVariant = c.muted,
        surfaceContainer = c.surface, surfaceContainerHigh = c.surface, surfaceContainerHighest = c.paper, surfaceContainerLow = c.surface,
        primary = c.orange, onPrimary = c.onOrange, primaryContainer = c.orangeSoft, onPrimaryContainer = c.text,
        secondary = c.text, onSecondary = c.background, secondaryContainer = c.orangeSoft, onSecondaryContainer = c.text,
        tertiary = c.accent, onTertiary = c.background,
        outline = c.edge, outlineVariant = c.rule,
        error = c.danger, onError = c.onDanger,
    )
} else {
    lightColorScheme(
        background = c.background, onBackground = c.text,
        surface = c.surface, onSurface = c.text,
        surfaceVariant = c.paper, onSurfaceVariant = c.muted,
        surfaceContainer = c.surface, surfaceContainerHigh = c.surface, surfaceContainerHighest = c.paper, surfaceContainerLow = c.surface,
        primary = c.orange, onPrimary = c.onOrange, primaryContainer = c.orangeSoft, onPrimaryContainer = c.text,
        secondary = c.text, onSecondary = c.background, secondaryContainer = c.orangeSoft, onSecondaryContainer = c.text,
        tertiary = c.accent, onTertiary = c.background,
        outline = c.edge, outlineVariant = c.rule,
        error = c.danger, onError = c.onDanger,
    )
}

/** The app's own colours, beyond what Material has names for. */
object Vt {
    val colors: VisionColors
        @Composable @ReadOnlyComposable get() = LocalVisionColors.current
}

@Composable
fun VisionAIDTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    val colors = if (darkTheme) Moonshine else Sunlight
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    CompositionLocalProvider(LocalVisionColors provides colors) {
        MaterialTheme(colorScheme = schemeFor(colors), shapes = Shapes, typography = Typography) {
            Box(Modifier.fillMaxSize().background(colors.background)) { content() }
        }
    }
}
