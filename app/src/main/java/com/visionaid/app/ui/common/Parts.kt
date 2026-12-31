package com.visionaid.app.ui.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionaid.app.ui.theme.Vt

val ButtonShape = RoundedCornerShape(14.dp)
val CardShape = RoundedCornerShape(24.dp)

/** iOS-like touch feedback, as in the Locker app: shrinks a little while pressed, springs back. */
@Composable
fun Modifier.pressScale(source: MutableInteractionSource, pressedScale: Float = 0.96f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) pressedScale else 1f,
        spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow),
        label = "pressScale",
    )
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** Clickable with the press-shrink. Put it after [morph] and before clip/background. */
@Composable
fun Modifier.tap(label: String? = null, role: Role = Role.Button, enabled: Boolean = true, shape: androidx.compose.ui.graphics.Shape = ButtonShape, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    return pressScale(source).clip(shape).clickable(interactionSource = source, indication = androidx.compose.material3.ripple(), enabled = enabled, role = role, onClickLabel = label, onClick = onClick)
}

/** Small orange heading over a group. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = Vt.colors.accent,
        modifier = modifier.padding(bottom = 12.dp).semantics { heading() },
    )
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Vt.colors.rule))
}

/** Flat light-grey panel, no shadow. */
@Composable
fun FlatCard(modifier: Modifier = Modifier, padding: Dp = 20.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.clip(CardShape).background(Vt.colors.surface).padding(padding), content = content)
}

/** The one main action on a screen: orange, big, bold. */
@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    val c = Vt.colors
    Row(
        modifier
            .tap(enabled = enabled, onClick = onClick)
            .heightIn(min = 60.dp)
            .clip(ButtonShape)
            .background(if (enabled) c.orange else c.paper)
            .padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = if (enabled) c.onOrange else c.muted, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleLarge, color = if (enabled) c.onOrange else c.muted)
    }
}

/** Outline on white: the other choice. */
@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = Vt.colors
    Box(
        modifier
            .tap(enabled = enabled, onClick = onClick)
            .heightIn(min = 52.dp)
            .clip(ButtonShape)
            .border(1.5.dp, if (enabled) c.text else c.paper, ButtonShape)
            .padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MaterialTheme.typography.titleMedium, color = if (enabled) c.text else c.muted) }
}

/** Round grey back button, the page title beside it, optional actions on the right. */
@Composable
fun TopBar(title: String, titleKey: Any?, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    val c = Vt.colors
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", onBack)
        Spacer(Modifier.width(16.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            color = c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).morph(titleKey, text = true).semantics { heading() },
        )
        actions()
    }
}

@Composable
fun RoundButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, on: Boolean = false) {
    val c = Vt.colors
    Box(
        modifier
            .tap(label = label, shape = CircleShape, onClick = onClick)
            .size(48.dp)
            .clip(CircleShape)
            .background(if (on) c.orangeSoft else c.surface),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = label, tint = if (on) c.accent else c.text) }
}

/** Orange icon on a light-orange circle. */
@Composable
fun IconBadge(icon: ImageVector, modifier: Modifier = Modifier, size: Dp = 48.dp) {
    val c = Vt.colors
    Box(modifier.size(size).clip(CircleShape).background(c.orangeSoft), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = c.accent, modifier = Modifier.size(size * 0.5f))
    }
}

/** Online, offline or unknown, as a small dot. Never colour alone: rows always say it in words too. */
@Composable
fun StatusDot(on: Boolean?, modifier: Modifier = Modifier) {
    val c = Vt.colors
    val color = when (on) { true -> c.good; false -> c.edge; null -> c.paper }
    Box(
        modifier
            .size(10.dp)
            .clip(CircleShape)
            .then(if (on == true) Modifier.background(color) else Modifier.border(1.5.dp, color, CircleShape)),
    )
}

/** 2-4 exclusive choices. The selected pill slides to its new place. */
@Composable
fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val c = Vt.colors
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(ButtonShape)
            .background(c.paper)
            .padding(4.dp),
    ) {
        val count = options.size.coerceAtLeast(1)
        val cell: Dp = maxWidth / count
        val index = options.indexOf(selected).coerceAtLeast(0)
        val x by animateDpAsState(cell * index, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 500f), label = "segment")
        Box(
            Modifier
                .offset(x = x)
                .width(cell)
                .height(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (c.isDark) c.surface else c.background),
        )
        Row(Modifier.fillMaxWidth().height(44.dp).selectableGroup()) {
            options.forEach { option ->
                val isOn = option == selected
                val color by animateColorAsState(if (isOn) c.text else c.muted, tween(200), label = "segmentText")
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .selectable(selected = isOn, role = Role.RadioButton, onClick = { onSelect(option) }),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label(option), style = MaterialTheme.typography.labelLarge, color = color, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** Label on the left, value on the right, optional trailing dot. */
@Composable
fun ReadingRow(label: String, value: String, on: Boolean? = null, onClick: (() -> Unit)? = null, dot: Boolean = onClick == null) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Vt.colors.text, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall, color = Vt.colors.muted, textAlign = TextAlign.End, modifier = Modifier.weight(1.4f))
        if (on != null || dot) {
            Spacer(Modifier.width(2.dp))
            StatusDot(on)
        }
    }
}

/**
 * Soft peach shapes in the corners, as behind the Locker kiosk. Drawn once under every page, so pages
 * morph over a still background. [accents] (0 to 1) adds the ring and dots, on Home only.
 */
@Composable
fun AbstractBackground(modifier: Modifier = Modifier, accents: () -> Float = { 0f }) {
    val c = Vt.colors
    val (p50, p100, p200, p300) = c.peach
    Box(
        modifier
            .fillMaxSize()
            .clearAndSetSemantics { }
            .drawBehind {
                val w = size.width
                val h = size.height
                drawRect(c.background)
                val glowCenter = Offset(w * 1.0f, -h * 0.02f)
                drawCircle(Brush.radialGradient(listOf(p100, p50), center = glowCenter, radius = w * 0.9f), radius = w * 0.9f, center = glowCenter)
                drawCircle(p200.copy(alpha = 0.7f), radius = w * 0.34f, center = Offset(w * 1.04f, h * 0.10f))
                drawCircle(p50, radius = w * 0.62f, center = Offset(-w * 0.10f, h * 1.04f))
                drawCircle(p300.copy(alpha = 0.45f), radius = w * 0.30f, center = Offset(w * 0.02f, h * 1.06f))
                val a = accents().coerceIn(0f, 1f)
                if (a > 0f) {
                    drawCircle(c.edge.copy(alpha = 0.35f * a), radius = w * 0.13f, center = Offset(w * 0.90f, h * 0.24f), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
                    drawCircle(c.text.copy(alpha = a), radius = 5.dp.toPx(), center = Offset(w * 0.80f, h * 0.175f))
                    val gap = 14.dp.toPx()
                    for (row in 0 until 3) for (col in 0 until 5) {
                        drawCircle(p300.copy(alpha = a), radius = 2.dp.toPx(), center = Offset(w * 0.60f + col * gap, h * 0.155f + row * gap))
                    }
                }
            },
    )
}
