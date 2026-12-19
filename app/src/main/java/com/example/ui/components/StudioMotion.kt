package com.example.ui.components

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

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

    // Canonical modal & dialog transition tokens (shared across Desktop, Android AlertDialog, and StudioModalDialog)
    const val MODAL_ENTER_MS = MEDIUM_IN_MS
    const val MODAL_EXIT_MS = MEDIUM_OUT_MS
    const val MODAL_ENTER_INITIAL_SCALE = 0.92f
    const val MODAL_EXIT_TARGET_SCALE = 0.94f
    val MODAL_ENTER_LIFT_DP: Dp = 12.dp
    val MODAL_EXIT_SETTLE_DP: Dp = 8.dp

    fun <T> microTween(): TweenSpec<T> = tween(
        durationMillis = MICRO_MS,
        easing = FastOutSlowInEasing
    )

    fun <T> microTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else microTween()

    fun <T> shortInTween(): TweenSpec<T> = tween(
        durationMillis = SHORT_IN_MS,
        easing = LinearOutSlowInEasing
    )

    fun <T> shortInTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else shortInTween()

    fun <T> shortOutTween(): TweenSpec<T> = tween(
        durationMillis = SHORT_OUT_MS,
        easing = FastOutLinearInEasing
    )

    fun <T> shortOutTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else shortOutTween()

    fun <T> mediumInTween(): TweenSpec<T> = tween(
        durationMillis = MEDIUM_IN_MS,
        easing = FastOutSlowInEasing
    )

    fun <T> mediumInTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else mediumInTween()

    fun <T> mediumOutTween(): TweenSpec<T> = tween(
        durationMillis = MEDIUM_OUT_MS,
        easing = FastOutLinearInEasing
    )

    fun <T> mediumOutTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else mediumOutTween()

    fun <T> pageInTween(): TweenSpec<T> = tween(
        durationMillis = PAGE_IN_MS,
        easing = FastOutSlowInEasing
    )

    fun <T> pageInTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else pageInTween()

    fun <T> pageOutTween(): TweenSpec<T> = tween(
        durationMillis = PAGE_OUT_MS,
        easing = FastOutLinearInEasing
    )

    fun <T> pageOutTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else pageOutTween()

    fun <T> themeTween(durationMillis: Int = THEME_MS): TweenSpec<T> = tween(
        durationMillis = durationMillis,
        easing = FastOutSlowInEasing
    )

    fun <T> themeTween(reducedMotion: Boolean, durationMillis: Int = THEME_MS): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else themeTween(durationMillis)

    fun <T> tactileSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = 0.74f,
        stiffness = 620f,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> tactileSpring(reducedMotion: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tactileSpring(visibilityThreshold)

    fun <T> pressSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = 0.65f,
        stiffness = 640f,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> pressSpring(reducedMotion: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else pressSpring(visibilityThreshold)

    fun <T> dragTrackSpring(
        stiffness: Float = 3000f,
        visibilityThreshold: T? = null
    ): SpringSpec<T> = spring(
        dampingRatio = 1f,
        stiffness = stiffness,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> gentleSpring(
        dampingRatio: Float = 0.80f,
        visibilityThreshold: T? = null
    ): SpringSpec<T> = spring(
        dampingRatio = dampingRatio,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> settleSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> listItemSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = 0.88f,
        stiffness = 480f,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> listItemSpring(reducedMotion: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else listItemSpring(visibilityThreshold)

    fun <T> meterAttackTween(): TweenSpec<T> = tween(
        durationMillis = 40,
        easing = FastOutSlowInEasing
    )

    fun <T> pressOverlayTween(): TweenSpec<T> = tween(
        durationMillis = 60,
        easing = FastOutSlowInEasing
    )

    fun <T> linearProgressTween(durationMillis: Int = 55): TweenSpec<T> = tween(
        durationMillis = durationMillis.coerceIn(1, MICRO_MS),
        easing = LinearEasing
    )

    fun <T> loopingSpec(
        durationMillis: Int,
        easing: Easing = FastOutSlowInEasing,
        repeatMode: RepeatMode = RepeatMode.Reverse
    ): InfiniteRepeatableSpec<T> = infiniteRepeatable(
        animation = tween(durationMillis = durationMillis, easing = easing),
        repeatMode = repeatMode
    )

    fun <T> modalEnterTween(): TweenSpec<T> = tween(
        durationMillis = MODAL_ENTER_MS,
        easing = FastOutSlowInEasing
    )

    fun <T> modalEnterTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else modalEnterTween()

    fun <T> modalExitTween(): TweenSpec<T> = tween(
        durationMillis = MODAL_EXIT_MS,
        easing = FastOutLinearInEasing
    )

    fun <T> modalExitTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else modalExitTween()

    fun <T> modalScrimEnterTween(): TweenSpec<T> = tween(
        durationMillis = MODAL_ENTER_MS,
        easing = LinearOutSlowInEasing
    )

    fun <T> modalScrimEnterTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else modalScrimEnterTween()

    fun <T> modalScrimExitTween(): TweenSpec<T> = modalExitTween()

    fun <T> modalScrimExitTween(reducedMotion: Boolean): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else modalScrimExitTween()

    fun <T> modalScaleSpring(visibilityThreshold: T? = null): SpringSpec<T> = spring(
        dampingRatio = 0.80f,
        stiffness = 430f,
        visibilityThreshold = visibilityThreshold
    )

    fun <T> modalScaleSpring(reducedMotion: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else modalScaleSpring(visibilityThreshold)

    fun <T> fadeSpec(durationMillis: Int, reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(durationMillis = durationMillis, easing = FastOutSlowInEasing)

    val shortFadeEnter: EnterTransition
        get() = fadeIn(shortInTween())

    val shortFadeExit: ExitTransition
        get() = fadeOut(shortOutTween())

    val overlayFadeEnter: EnterTransition
        get() = fadeIn(mediumInTween())

    fun overlayFadeEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) EnterTransition.None else fadeIn(mediumInTween())

    val overlayFadeExit: ExitTransition
        get() = fadeOut(mediumOutTween())

    fun overlayFadeExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) ExitTransition.None else fadeOut(mediumOutTween())

    fun shortFadeContent(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
        else fadeIn(shortInTween()) togetherWith fadeOut(shortOutTween())

    fun mediumFadeContent(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
        else fadeIn(mediumInTween()) togetherWith fadeOut(mediumOutTween())

    fun pageFadeContent(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
        else fadeIn(pageInTween()) togetherWith fadeOut(pageOutTween())

    fun iconMorphContent(initialScale: Float = 0.60f, reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
        else (scaleIn(pressSpring(), initialScale = initialScale) + fadeIn(microTween())) togetherWith
            (scaleOut(shortOutTween(), targetScale = initialScale) + fadeOut(shortOutTween()))

    fun subtleFadeScale(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) {
            EnterTransition.None togetherWith ExitTransition.None
        } else {
            (fadeIn(shortInTween()) + scaleIn(shortInTween(), initialScale = 0.985f)) togetherWith
                fadeOut(shortOutTween())
        }

    fun pageFadeScale(reducedMotion: Boolean = false): ContentTransform =
        if (reducedMotion) {
            EnterTransition.None togetherWith ExitTransition.None
        } else {
            (fadeIn(pageInTween()) + scaleIn(pageInTween(), initialScale = 0.985f)) togetherWith
                fadeOut(pageOutTween())
        }

    fun pageSlideHorizontal(movingRight: Boolean, reducedMotion: Boolean = false): ContentTransform {
        if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None
        val enter = slideInHorizontally(pageInTween()) { width ->
            if (movingRight) width / 5 else -width / 5
        } + fadeIn(mediumInTween())
        val exit = slideOutHorizontally(pageOutTween()) { width ->
            if (movingRight) -width / 6 else width / 6
        } + fadeOut(pageOutTween())
        return (enter togetherWith exit).apply {
            targetContentZIndex = 1f
        }
    }

    fun pageSlideVertical(
        direction: Int,
        enterDivisor: Int = 18,
        exitDivisor: Int = 24,
        reducedMotion: Boolean = false
    ): ContentTransform {
        if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None
        val enter = fadeIn(mediumInTween()) +
            slideInVertically(pageInTween()) { fullH -> direction * (fullH / enterDivisor) }
        val exit = fadeOut(shortOutTween()) +
            slideOutVertically(pageOutTween()) { fullH -> -direction * (fullH / exitDivisor) }
        return enter togetherWith exit
    }

    val chipCheckmarkEnter: EnterTransition
        get() = expandHorizontally(shortInTween()) + fadeIn(shortInTween())

    val chipCheckmarkExit: ExitTransition
        get() = shrinkHorizontally(shortOutTween()) + fadeOut(shortOutTween())

    val verticalPanelEnter: EnterTransition
        get() = verticalPanelEnter(false)

    fun verticalPanelEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            EnterTransition.None
        } else {
            expandVertically(
                animationSpec = tween(MEDIUM_IN_MS, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Top
            ) + fadeIn(shortInTween())
        }

    val verticalPanelExit: ExitTransition
        get() = verticalPanelExit(false)

    fun verticalPanelExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkVertically(
                animationSpec = tween(MEDIUM_OUT_MS, easing = FastOutLinearInEasing),
                shrinkTowards = Alignment.Top
            ) + fadeOut(shortOutTween())
        }

    val horizontalPaneEnter: EnterTransition
        get() = horizontalPaneEnter(false)

    fun horizontalPaneEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            EnterTransition.None
        } else {
            expandHorizontally(
                animationSpec = tween(MEDIUM_IN_MS, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Start
            ) + fadeIn(shortInTween())
        }

    val horizontalPaneExit: ExitTransition
        get() = horizontalPaneExit(false)

    fun horizontalPaneExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkHorizontally(
                animationSpec = tween(MEDIUM_OUT_MS, easing = FastOutLinearInEasing),
                shrinkTowards = Alignment.Start
            ) + fadeOut(shortOutTween())
        }

    fun horizontalPaneEnterFromEnd(): EnterTransition = horizontalPaneEnterFromEnd(false)

    fun horizontalPaneEnterFromEnd(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            EnterTransition.None
        } else {
            expandHorizontally(
                animationSpec = tween(MEDIUM_IN_MS, easing = FastOutSlowInEasing),
                expandFrom = Alignment.End
            ) + fadeIn(shortInTween())
        }

    fun horizontalPaneExitToEnd(): ExitTransition = horizontalPaneExitToEnd(false)

    fun horizontalPaneExitToEnd(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkHorizontally(
                animationSpec = tween(MEDIUM_OUT_MS, easing = FastOutLinearInEasing),
                shrinkTowards = Alignment.End
            ) + fadeOut(shortOutTween())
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
