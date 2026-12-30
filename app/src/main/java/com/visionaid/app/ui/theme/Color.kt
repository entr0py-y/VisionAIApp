package com.visionaid.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Locker-app layout in black, white and greys only. Every text colour meets 4.5:1 on its background.

@Immutable
data class VisionColors(
    val background: Color,
    /** Flat card fill. */
    val surface: Color,
    /** Pressed / selected fill, keypad-key grey. */
    val paper: Color,
    val text: Color,
    val muted: Color,
    /** Small headings and icons: dark grey. */
    val accent: Color,
    /** Main button fill: black (white in dark mode). */
    val orange: Color,
    val onOrange: Color,
    /** Light grey: icon circles, the selected tab. */
    val orangeSoft: Color,
    /** Big headline. */
    val display: Color,
    val rule: Color,
    /** Control edges: 3:1 against the background. */
    val edge: Color,
    val good: Color,
    val danger: Color,
    val onDanger: Color,
    /** Soft corner shapes behind every page. */
    val peach: List<Color>,
    val isDark: Boolean,
)

val Sunlight = VisionColors(
    background = Color(0xFFFFFFFF),
    surface = Color(0xFFF6F6F6),
    paper = Color(0xFFE6E6E6),
    text = Color(0xFF111111),
    muted = Color(0xFF6E6E6E),
    accent = Color(0xFF3D3D3D),
    orange = Color(0xFF111111),
    onOrange = Color(0xFFFFFFFF),
    orangeSoft = Color(0xFFEBEBEB),
    display = Color(0xFF111111),
    rule = Color(0xFFE6E6E6),
    edge = Color(0xFF949494),
    good = Color(0xFF1E7B45),
    danger = Color(0xFFC62828),
    onDanger = Color(0xFFFFFFFF),
    peach = listOf(Color(0xFFF9F9F9), Color(0xFFF1F1F1), Color(0xFFE9E9E9), Color(0xFFDDDDDD)),
    isDark = false,
)

val Moonshine = VisionColors(
    background = Color(0xFF111111),
    surface = Color(0xFF1E1E1E),
    paper = Color(0xFF2C2C2C),
    text = Color(0xFFFFFFFF),
    muted = Color(0xFFAAAAAA),
    accent = Color(0xFFD6D6D6),
    orange = Color(0xFFF2F2F2),
    onOrange = Color(0xFF111111),
    orangeSoft = Color(0xFF2E2E2E),
    display = Color(0xFFFFFFFF),
    rule = Color(0xFF2C2C2C),
    edge = Color(0xFF777777),
    good = Color(0xFF6FD49A),
    danger = Color(0xFFFF8A80),
    onDanger = Color(0xFF111111),
    peach = listOf(Color(0xFF151515), Color(0xFF1A1A1A), Color(0xFF202020), Color(0xFF292929)),
    isDark = true,
)

val LocalVisionColors = staticCompositionLocalOf { Sunlight }

// Names the older screens use; they now follow the current theme instead of fixed colours.
val DangerColor: Color @Composable get() = LocalVisionColors.current.danger
val SuccessColor: Color @Composable get() = LocalVisionColors.current.good
val LightMutedText: Color @Composable get() = LocalVisionColors.current.muted
