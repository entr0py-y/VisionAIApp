package com.visionaid.app.ui.common

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SharedTransitionScope.ResizeMode.Companion.RemeasureToBounds
import androidx.compose.animation.SharedTransitionScope.ResizeMode.Companion.ScaleToBounds
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.Spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.ContentScale

/**
 * Morphing between screens, the same way the SkyJumper Locker kiosk does it: instead of sliding whole
 * pages, an element on the old screen changes shape into the element with the same key on the new one.
 * A Home row grows into its full page, the Talk button becomes the chat's input bar, titles resize
 * into the next title. Anything without a partner fades.
 */
object Morph {
    const val TITLE = "title"
    const val TALK = "talk"
    const val NAV = "nav"
    fun page(id: String) = "page-$id"
    fun pageTitle(id: String) = "page-title-$id"
}

/** Calm, but quick enough on a phone that nobody waits for it. */
const val MORPH_MILLIS = 460

val SmoothEasing = CubicBezierEasing(0.25f, 0.1f, 0.1f, 1f)

@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedScope = staticCompositionLocalOf<SharedTransitionScope?> { null }

/** The screen that is appearing or leaving; morphs follow its animation. */
val LocalPageScope = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }

// Old and new looks overlap mid-way, so the shape visibly turns into the other instead of blinking.
private val MorphIn = fadeIn(tween(MORPH_MILLIS * 11 / 20, delayMillis = MORPH_MILLIS / 10, easing = SmoothEasing))
private val MorphOut = fadeOut(tween(MORPH_MILLIS * 13 / 20, easing = SmoothEasing))

/** What isn't morphing: the old screen fades out fast, the new one fades in as the morphs land. */
val PageIn = fadeIn(tween(MORPH_MILLIS / 2, delayMillis = MORPH_MILLIS / 5, easing = SmoothEasing))
val PageOut = fadeOut(tween(MORPH_MILLIS * 2 / 5, easing = SmoothEasing))

@OptIn(ExperimentalSharedTransitionApi::class)
private val MorphBounds = BoundsTransform { _, _ ->
    // Critically damped: glides out fast, settles with no wobble, and a second tap mid-way carries on
    // from where it is instead of jumping.
    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 300f, visibilityThreshold = Rect.VisibilityThreshold)
}

/**
 * Gives this element a morph [key]. A box re-lays its content to the moving bounds, so it changes
 * shape; [text] scales the text as one picture, so a big headline shrinks into a page title without
 * re-wrapping. [scaleContent] stretches heavy content as one picture. A null key turns it off.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.morph(key: Any?, text: Boolean = false, scaleContent: Boolean = false): Modifier {
    val shared = LocalSharedScope.current
    val page = LocalPageScope.current
    if (key == null || shared == null || page == null) return this
    return with(shared) {
        this@morph.sharedBounds(
            rememberSharedContentState(key), page, MorphIn, MorphOut, MorphBounds,
            resizeMode = when {
                text -> ScaleToBounds(ContentScale.Fit, Alignment.TopStart)
                scaleContent -> ScaleToBounds(ContentScale.FillBounds, Alignment.Center)
                else -> RemeasureToBounds
            },
        )
    }
}
