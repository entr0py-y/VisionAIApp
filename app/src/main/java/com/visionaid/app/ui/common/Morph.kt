package com.visionaid.app.ui.common

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SharedTransitionScope.ResizeMode.Companion.RemeasureToBounds
import androidx.compose.animation.SharedTransitionScope.ResizeMode.Companion.ScaleToBounds
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp

/**
 * Screen changes that move like iOS: a Home card opens into its page the way an app opens from its
 * icon, while Home sinks back a little; closing runs the same thing the other way.
 *
 * One thing moves at a time. The page is laid out once at its full size and scaled as a picture, so
 * no text re-wraps on the way, and what fades out is gone before what fades in is solid.
 *
 *     ms        0     90          210            360   420
 *     size      |=============== iOS curve ================|
 *     opening   |page in|
 *     closing   |---- page solid ----|== page out ==|
 */
object Morph {
    const val TALK = "talk"
    fun page(id: String) = "page-$id"
}

const val MORPH_MILLIS = 420

/** The curve iOS uses for sheets: leaves quickly, then takes its time settling. */
val IosEasing = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)

@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedScope = staticCompositionLocalOf<SharedTransitionScope?> { null }

/** The screen that is appearing or leaving; morphs follow its animation. */
val LocalPageScope = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }

// The page lies on top of the card and is solid for nearly the whole trip, so the two are never
// seen through each other: opening, it covers the card at once; closing, it shrinks all the way down
// and only then gives way to the card underneath.
private val PageAppears = fadeIn(tween(90, easing = LinearEasing))
private val PageGoes = fadeOut(tween(150, delayMillis = 210, easing = LinearEasing))
private val CardAppears = fadeIn(tween(1))
private val CardGoes = fadeOut(tween(1, delayMillis = 200))

/** A page opening over Home: Home steps back while the card grows. */
val PageOpen: ContentTransform
    get() = fadeIn(tween(200, delayMillis = 40)) togetherWith
        (fadeOut(tween(220)) + scaleOut(tween(MORPH_MILLIS, easing = IosEasing), targetScale = 0.94f))

/** Closing a page: Home comes forward again as the page shrinks into its card. */
val PageClose: ContentTransform
    get() = (fadeIn(tween(240, delayMillis = 60)) + scaleIn(tween(MORPH_MILLIS, easing = IosEasing), initialScale = 0.94f)) togetherWith
        fadeOut(tween(160))

/** Between tabs iOS doesn't move anything; one quickly gives way to the other. */
val TabChange: ContentTransform
    get() = fadeIn(tween(180, delayMillis = 70)) togetherWith fadeOut(tween(70))

@OptIn(ExperimentalSharedTransitionApi::class)
private val MorphBounds = BoundsTransform { _, _ -> tween(MORPH_MILLIS, easing = IosEasing) }

private val MorphShape = RoundedCornerShape(28.dp)

/**
 * Gives this element a morph [key]; the element with the same key on the next screen grows out of it.
 * [page] is the bigger end of the pair, the one drawn on top. [reflow] re-lays the content to the moving size, only right for something that barely changes
 * shape, like the Talk button becoming the input bar. A null key turns it off.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.morph(key: Any?, page: Boolean = false, reflow: Boolean = false): Modifier {
    val shared = LocalSharedScope.current
    val screen = LocalPageScope.current
    if (key == null || shared == null || screen == null) return this
    return with(shared) {
        this@morph.sharedBounds(
            rememberSharedContentState(key), screen,
            enter = if (page) PageAppears else CardAppears,
            exit = if (page) PageGoes else CardGoes,
            boundsTransform = MorphBounds,
            zIndexInOverlay = if (page) 1f else 0f,
            resizeMode = if (reflow) RemeasureToBounds else ScaleToBounds(ContentScale.FillWidth, Alignment.TopCenter),
            clipInOverlayDuringTransition = OverlayClip(MorphShape),
        )
    }
}
