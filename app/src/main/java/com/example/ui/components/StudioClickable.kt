package com.example.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Indication
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Shape-aware [IndicationNodeFactory] shared across Android and Desktop custom controls.
 *
 * - Draws a crisp `2.dp` keyboard focus ring (`tintColor.copy(alpha = 0.72f)`) inset inside
 *   the control's exact [shape] outline using [StudioMotion.MICRO_MS] timing, with zero layout shift.
 * - Suppresses default hover fill by default (`showHoverOverlay = false`) so custom controls that
 *   already animate their own hover colors never flash a double gray hover overlay.
 * - Draws a subtle shape-clipped press tint (`showPressOverlay = true`) so touch and pointer clicks
 *   always register immediate visual feedback.
 */
internal data class StudioShapeIndication(
    val shape: Shape,
    val tintColor: Color,
    val showHoverOverlay: Boolean = false,
    val showPressOverlay: Boolean = true
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode {
        return StudioShapeIndicationNode(
            interactionSource = interactionSource,
            shape = shape,
            tintColor = tintColor,
            showHoverOverlay = showHoverOverlay,
            showPressOverlay = showPressOverlay
        )
    }
}

private class StudioShapeIndicationNode(
    private val interactionSource: InteractionSource,
    private val shape: Shape,
    private val tintColor: Color,
    private val showHoverOverlay: Boolean,
    private val showPressOverlay: Boolean
) : Modifier.Node(), DrawModifierNode {

    private val animatedOverlayAlpha = Animatable(0f)
    private val animatedFocusAlpha = Animatable(0f)
    private var cachedFillSize: Size = Size.Unspecified
    private var cachedFillLayoutDirection: LayoutDirection? = null
    private var cachedFillDensity: Float = Float.NaN
    private var cachedFillOutline: Outline? = null
    private var cachedFocusSize: Size = Size.Unspecified
    private var cachedFocusLayoutDirection: LayoutDirection? = null
    private var cachedFocusDensity: Float = Float.NaN
    private var cachedFocusOutline: Outline? = null

    override fun onAttach() {
        coroutineScope.launch {
            val activeHovers = mutableSetOf<HoverInteraction.Enter>()
            val activePresses = mutableSetOf<PressInteraction.Press>()
            val activeFocuses = mutableSetOf<FocusInteraction.Focus>()
            var overlayJob: Job? = null
            var focusJob: Job? = null

            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is HoverInteraction.Enter -> activeHovers.add(interaction)
                    is HoverInteraction.Exit -> activeHovers.remove(interaction.enter)
                    is PressInteraction.Press -> activePresses.add(interaction)
                    is PressInteraction.Release -> activePresses.remove(interaction.press)
                    is PressInteraction.Cancel -> activePresses.remove(interaction.press)
                    is FocusInteraction.Focus -> activeFocuses.add(interaction)
                    is FocusInteraction.Unfocus -> activeFocuses.remove(interaction.focus)
                }

                val isPressed = activePresses.isNotEmpty()
                val isHovered = activeHovers.isNotEmpty()
                val isFocused = activeFocuses.isNotEmpty()

                val targetOverlay = when {
                    isPressed && showPressOverlay -> 0.14f
                    isHovered && showHoverOverlay -> 0.08f
                    else -> 0f
                }
                val targetFocus = if (isFocused) 1f else 0f

                val overlaySpec = if (isPressed && showPressOverlay) {
                    StudioMotion.pressOverlayTween<Float>()
                } else {
                    StudioMotion.microTween<Float>()
                }
                overlayJob?.cancel()
                overlayJob = launch {
                    animatedOverlayAlpha.animateTo(
                        targetValue = targetOverlay,
                        animationSpec = overlaySpec
                    )
                }

                focusJob?.cancel()
                focusJob = launch {
                    animatedFocusAlpha.animateTo(
                        targetValue = targetFocus,
                        animationSpec = StudioMotion.microTween<Float>()
                    )
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (size.width <= 0f || size.height <= 0f) return

        val overlayAlpha = animatedOverlayAlpha.value
        if (overlayAlpha > 0.003f) {
            val fillOutline = if (
                cachedFillOutline != null &&
                cachedFillSize == size &&
                cachedFillLayoutDirection == layoutDirection &&
                cachedFillDensity == density
            ) {
                cachedFillOutline!!
            } else {
                shape.createOutline(size, layoutDirection, this).also {
                    cachedFillSize = size
                    cachedFillLayoutDirection = layoutDirection
                    cachedFillDensity = density
                    cachedFillOutline = it
                }
            }
            drawOutline(
                outline = fillOutline,
                color = tintColor.copy(alpha = overlayAlpha)
            )
        }

        val focusAlpha = animatedFocusAlpha.value
        if (focusAlpha > 0.01f) {
            val strokePx = 2.dp.toPx()
            val inset = strokePx / 2f
            val insetWidth = (size.width - strokePx).coerceAtLeast(0f)
            val insetHeight = (size.height - strokePx).coerceAtLeast(0f)
            if (insetWidth > 0f && insetHeight > 0f) {
                val insetSize = Size(insetWidth, insetHeight)
                val focusOutline = if (
                    cachedFocusOutline != null &&
                    cachedFocusSize == insetSize &&
                    cachedFocusLayoutDirection == layoutDirection &&
                    cachedFocusDensity == density
                ) {
                    cachedFocusOutline!!
                } else {
                    shape.createOutline(
                        size = insetSize,
                        layoutDirection = layoutDirection,
                        density = this
                    ).also {
                        cachedFocusSize = insetSize
                        cachedFocusLayoutDirection = layoutDirection
                        cachedFocusDensity = density
                        cachedFocusOutline = it
                    }
                }
                val ringColor = tintColor.copy(alpha = 0.72f * focusAlpha)
                translate(left = inset, top = inset) {
                    drawOutline(
                        outline = focusOutline,
                        color = ringColor,
                        style = Stroke(width = strokePx)
                    )
                }
            }
        }
    }
}

/**
 * Remembers a shape-aware [IndicationNodeFactory] for custom interactive studio controls.
 */
@Composable
fun rememberStudioShapeIndication(
    shape: Shape,
    tintColor: Color = MaterialTheme.colorScheme.primary,
    showHoverOverlay: Boolean = false,
    showPressOverlay: Boolean = true
): IndicationNodeFactory {
    return remember(shape, tintColor, showHoverOverlay, showPressOverlay) {
        StudioShapeIndication(
            shape = shape,
            tintColor = tintColor,
            showHoverOverlay = showHoverOverlay,
            showPressOverlay = showPressOverlay
        )
    }
}

/**
 * Applies a desktop-only hover pointer icon: [PointerIcon.Hand] when [enabled] is true,
 * or [PointerIcon.Default] when [enabled] is false. No-op on Android touch devices.
 */
fun Modifier.desktopHandCursor(enabled: Boolean = true): Modifier =
    if (DesktopAdaptiveState.isDesktopPlatform) {
        this.pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
    } else {
        this
    }

/**
 * Drop-in replacement for [Modifier.clickable] that automatically applies
 * [Modifier.desktopHandCursor] on desktop platforms while leaving Android touch behavior unchanged.
 */
fun Modifier.studioClickable(
    enabled: Boolean = true,
    onClickLabel: String? = null,
    role: Role? = null,
    onClick: () -> Unit
): Modifier = this
    .desktopHandCursor(enabled)
    .clickable(
        enabled = enabled,
        onClickLabel = onClickLabel,
        role = role,
        onClick = onClick
    )

/**
 * Drop-in replacement for [Modifier.clickable] with explicit [interactionSource] and [indication]
 * that automatically applies [Modifier.desktopHandCursor] on desktop platforms while leaving
 * Android touch behavior unchanged.
 */
fun Modifier.studioClickable(
    interactionSource: MutableInteractionSource?,
    indication: Indication?,
    enabled: Boolean = true,
    onClickLabel: String? = null,
    role: Role? = null,
    onClick: () -> Unit
): Modifier = this
    .desktopHandCursor(enabled)
    .clickable(
        interactionSource = interactionSource,
        indication = indication,
        enabled = enabled,
        onClickLabel = onClickLabel,
        role = role,
        onClick = onClick
    )

/**
 * Shared shape-aware clickable modifier for custom controls across Android and Desktop.
 *
 * Replaces `clickable(interactionSource = ..., indication = null)` so every custom control:
 * 1. Displays a `2.dp` primary keyboard focus ring matching its exact [shape] outline.
 * 2. Provides immediate subtle press feedback without layout shift.
 * 3. Suppresses default hover overlays (`showHoverOverlay = false`) to avoid double hover tints.
 * 4. Shows [PointerIcon.Hand] on desktop platforms when [enabled] (no-op on Android).
 */
@Composable
fun Modifier.studioClickable(
    shape: Shape,
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    showHoverOverlay: Boolean = false,
    showPressOverlay: Boolean = true,
    tintColor: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit
): Modifier {
    val indication = rememberStudioShapeIndication(
        shape = shape,
        tintColor = tintColor,
        showHoverOverlay = showHoverOverlay,
        showPressOverlay = showPressOverlay
    )
    return this
        .desktopHandCursor(enabled)
        .clickable(
            interactionSource = interactionSource,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
            onClick = onClick
        )
}

/**
 * Shape-aware counterpart to [Modifier.combinedClickable] for custom controls supporting
 * both click and long-click/double-click interactions.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.studioCombinedClickable(
    shape: Shape,
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    onLongClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    showHoverOverlay: Boolean = false,
    showPressOverlay: Boolean = true,
    tintColor: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit
): Modifier {
    val indication = rememberStudioShapeIndication(
        shape = shape,
        tintColor = tintColor,
        showHoverOverlay = showHoverOverlay,
        showPressOverlay = showPressOverlay
    )
    return this
        .desktopHandCursor(enabled)
        .combinedClickable(
            interactionSource = interactionSource,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
            onLongClickLabel = onLongClickLabel,
            onLongClick = onLongClick,
            onDoubleClick = onDoubleClick,
            onClick = onClick
        )
}
