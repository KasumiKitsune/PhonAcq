package com.example.ui.components

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

/**
 * Persisted motion preference values shared across Android and Desktop.
 */
object MotionPreference {
    const val SYSTEM = "SYSTEM"
    const val REDUCED = "REDUCED"
    const val FULL = "FULL"

    fun normalize(raw: String?): String = when (raw) {
        REDUCED -> REDUCED
        FULL -> FULL
        else -> SYSTEM
    }

    fun resolveReducedMotion(preference: String, systemReducedMotion: Boolean): Boolean =
        when (normalize(preference)) {
            REDUCED -> true
            FULL -> false
            else -> systemReducedMotion
        }
}

/**
 * Effective reduced-motion state provided at both Android and Desktop theme roots.
 */
val LocalReducedMotion = compositionLocalOf { false }

/**
 * Unified, restrained studio motion token system shared across Android & Desktop.
 * Crisp desktop-grade timing (max 220ms, exits 25%-35% faster than entrances).
 * Automatically snaps to zero-duration / non-translating transitions when [LocalReducedMotion] is active.
 */
object StudioMotion {
    const val MICRO_MS = 120
    const val SHORT_IN_MS = 160
    const val SHORT_OUT_MS = 110
    const val MEDIUM_IN_MS = 200
    const val MEDIUM_OUT_MS = 145
    const val PAGE_IN_MS = 220
    const val PAGE_OUT_MS = 150
    const val THEME_MS = 220

    @Composable
    fun <T> microTween(): FiniteAnimationSpec<T> = microTween(LocalReducedMotion.current)

    fun <T> microTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = MICRO_MS,
            easing = FastOutSlowInEasing
        )

    @Composable
    fun <T> shortInTween(): FiniteAnimationSpec<T> = shortInTween(LocalReducedMotion.current)

    fun <T> shortInTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = SHORT_IN_MS,
            easing = LinearOutSlowInEasing
        )

    @Composable
    fun <T> shortOutTween(): FiniteAnimationSpec<T> = shortOutTween(LocalReducedMotion.current)

    fun <T> shortOutTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = SHORT_OUT_MS,
            easing = FastOutLinearInEasing
        )

    @Composable
    fun <T> mediumInTween(): FiniteAnimationSpec<T> = mediumInTween(LocalReducedMotion.current)

    fun <T> mediumInTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = MEDIUM_IN_MS,
            easing = FastOutSlowInEasing
        )

    @Composable
    fun <T> mediumOutTween(): FiniteAnimationSpec<T> = mediumOutTween(LocalReducedMotion.current)

    fun <T> mediumOutTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = MEDIUM_OUT_MS,
            easing = FastOutLinearInEasing
        )

    @Composable
    fun <T> pageInTween(): FiniteAnimationSpec<T> = pageInTween(LocalReducedMotion.current)

    fun <T> pageInTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = PAGE_IN_MS,
            easing = FastOutSlowInEasing
        )

    @Composable
    fun <T> pageOutTween(): FiniteAnimationSpec<T> = pageOutTween(LocalReducedMotion.current)

    fun <T> pageOutTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = PAGE_OUT_MS,
            easing = FastOutLinearInEasing
        )

    @Composable
    fun <T> themeTween(durationMillis: Int = THEME_MS): FiniteAnimationSpec<T> =
        themeTween(LocalReducedMotion.current, durationMillis)

    fun <T> themeTween(reducedMotion: Boolean, durationMillis: Int = THEME_MS): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(
            durationMillis = durationMillis,
            easing = FastOutSlowInEasing
        )

    @Composable
    fun <T> tactileSpring(visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        tactileSpring(LocalReducedMotion.current, visibilityThreshold)

    fun <T> tactileSpring(reducedMotion: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else spring(
            dampingRatio = 0.74f,
            stiffness = 620f,
            visibilityThreshold = visibilityThreshold
        )

    @Composable
    fun <T> listItemSpring(visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        listItemSpring(LocalReducedMotion.current, visibilityThreshold)

    fun <T> listItemSpring(reducedMotion: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else spring(
            dampingRatio = 0.88f,
            stiffness = 480f,
            visibilityThreshold = visibilityThreshold
        )

    fun subtleFadeScale(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) {
            EnterTransition.None togetherWith ExitTransition.None
        } else {
            (fadeIn(shortInTween(false)) + scaleIn(shortInTween(false), initialScale = 0.985f)) togetherWith
                fadeOut(shortOutTween(false))
        }

    fun pageFadeScale(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) {
            EnterTransition.None togetherWith ExitTransition.None
        } else {
            (fadeIn(pageInTween(false)) + scaleIn(pageInTween(false), initialScale = 0.985f)) togetherWith
                fadeOut(pageOutTween(false))
        }

    val verticalPanelEnter: EnterTransition
        @Composable get() = verticalPanelEnter(LocalReducedMotion.current)

    fun verticalPanelEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            EnterTransition.None
        } else {
            expandVertically(
                animationSpec = tween(MEDIUM_IN_MS, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Top
            ) + fadeIn(shortInTween(false))
        }

    val verticalPanelExit: ExitTransition
        @Composable get() = verticalPanelExit(LocalReducedMotion.current)

    fun verticalPanelExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkVertically(
                animationSpec = tween(MEDIUM_OUT_MS, easing = FastOutLinearInEasing),
                shrinkTowards = Alignment.Top
            ) + fadeOut(shortOutTween(false))
        }

    val horizontalPaneEnter: EnterTransition
        @Composable get() = horizontalPaneEnter(LocalReducedMotion.current)

    fun horizontalPaneEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            EnterTransition.None
        } else {
            expandHorizontally(
                animationSpec = tween(MEDIUM_IN_MS, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Start
            ) + fadeIn(shortInTween(false))
        }

    val horizontalPaneExit: ExitTransition
        @Composable get() = horizontalPaneExit(LocalReducedMotion.current)

    fun horizontalPaneExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkHorizontally(
                animationSpec = tween(MEDIUM_OUT_MS, easing = FastOutLinearInEasing),
                shrinkTowards = Alignment.Start
            ) + fadeOut(shortOutTween(false))
        }

    @Composable
    fun horizontalPaneEnterFromEnd(): EnterTransition =
        horizontalPaneEnterFromEnd(LocalReducedMotion.current)

    fun horizontalPaneEnterFromEnd(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            EnterTransition.None
        } else {
            expandHorizontally(
                animationSpec = tween(MEDIUM_IN_MS, easing = FastOutSlowInEasing),
                expandFrom = Alignment.End
            ) + fadeIn(shortInTween(false))
        }

    @Composable
    fun horizontalPaneExitToEnd(): ExitTransition =
        horizontalPaneExitToEnd(LocalReducedMotion.current)

    fun horizontalPaneExitToEnd(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkHorizontally(
                animationSpec = tween(MEDIUM_OUT_MS, easing = FastOutLinearInEasing),
                shrinkTowards = Alignment.End
            ) + fadeOut(shortOutTween(false))
        }
}

/**
 * Smoothly rotates a chevron/dropdown icon by [targetDegrees] (default 180°) when [expanded] changes.
 */
@Composable
fun Modifier.studioRotateOn(
    expanded: Boolean,
    targetDegrees: Float = 180f
): Modifier {
    val target = if (expanded) targetDegrees else 0f
    if (LocalReducedMotion.current) {
        return this.graphicsLayer { rotationZ = target }
    }
    val rotation by animateFloatAsState(
        targetValue = target,
        animationSpec = StudioMotion.tactileSpring(false),
        label = "StudioChevronRotation"
    )
    return this.graphicsLayer { rotationZ = rotation }
}

/**
 * Smoothly animates container size changes (pills, expandable cards, status badges) using the
 * unified [StudioMotion.MEDIUM_IN_MS] curve, or snaps immediately when reduced motion is active.
 */
@Composable
fun Modifier.studioAnimateSize(): Modifier =
    if (LocalReducedMotion.current) {
        this
    } else {
        this.animateContentSize(
            animationSpec = tween<IntSize>(
                durationMillis = StudioMotion.MEDIUM_IN_MS,
                easing = FastOutSlowInEasing
            )
        )
    }

/**
 * Smoothly animates item reordering, filtering, insertion, and removal inside a [LazyColumn] or [LazyRow],
 * or applies instant updates when reduced motion is active.
 */
@Composable
fun LazyItemScope.studioAnimateItem(modifier: Modifier = Modifier): Modifier =
    if (LocalReducedMotion.current) {
        modifier
    } else {
        modifier.animateItem(
            fadeInSpec = StudioMotion.shortInTween(false),
            placementSpec = StudioMotion.listItemSpring(false, IntOffset.VisibilityThreshold),
            fadeOutSpec = StudioMotion.shortOutTween(false)
        )
    }

/**
 * Smoothly animates item reordering, filtering, insertion, and removal inside a [LazyVerticalGrid],
 * or applies instant updates when reduced motion is active.
 */
@Composable
fun LazyGridItemScope.studioAnimateItem(modifier: Modifier = Modifier): Modifier =
    if (LocalReducedMotion.current) {
        modifier
    } else {
        modifier.animateItem(
            fadeInSpec = StudioMotion.shortInTween(false),
            placementSpec = StudioMotion.listItemSpring(false, IntOffset.VisibilityThreshold),
            fadeOutSpec = StudioMotion.shortOutTween(false)
        )
    }
