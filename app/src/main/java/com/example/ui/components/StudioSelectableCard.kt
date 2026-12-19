package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shared studio selectable card primitive with consistent selection fills, desktop hover tints,
 * animated border contrast, and tactile press scaling via [StudioMotion.microTween] and
 * [Modifier.studioTactile].
 */
@Composable
fun StudioSelectableCard(
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = MaterialTheme.shapes.medium,
    showBorder: Boolean = true,
    selectedBorderWidth: Dp = 1.5.dp,
    content: @Composable () -> Unit
) {
    val interactive = enabled && onClick != null
    val (interactionSource, isHoveredState) = rememberStudioInteraction()
    val isHovered = interactive && isHoveredState.value
    val colorScheme = MaterialTheme.colorScheme

    val containerColor by animateColorAsState(
        targetValue = when {
            selected && !enabled -> lerp(colorScheme.surfaceContainerLow, colorScheme.secondaryContainer, 0.38f)
            selected -> lerp(colorScheme.surface, colorScheme.primaryContainer, if (isHovered) 0.68f else 0.52f)
            isHovered -> lerp(colorScheme.surfaceContainerLow, colorScheme.primaryContainer, 0.26f)
            else -> colorScheme.surfaceContainerLow
        },
        animationSpec = StudioMotion.microTween(),
        label = "StudioSelectableCardBg"
    )

    val borderColor by animateColorAsState(
        targetValue = when {
            selected && !enabled -> colorScheme.secondary.copy(alpha = 0.42f)
            selected -> colorScheme.primary.copy(alpha = 0.90f)
            isHovered -> colorScheme.primary.copy(alpha = 0.50f)
            else -> colorScheme.outlineVariant.copy(alpha = 0.58f)
        },
        animationSpec = StudioMotion.microTween(),
        label = "StudioSelectableCardBorder"
    )

    val cardModifier = if (interactive) {
        modifier
            .studioTactile(
                interactionSource = interactionSource,
                enabled = true,
                pressScale = 0.98f
            )
            .clip(shape)
            .hoverable(interactionSource)
            .studioClickable(
                shape = shape,
                interactionSource = interactionSource,
                onClick = onClick
            )
    } else {
        modifier.clip(shape)
    }

    Surface(
        shape = shape,
        color = containerColor,
        border = if (showBorder) {
            BorderStroke(if (selected) selectedBorderWidth else 1.dp, borderColor)
        } else {
            null
        },
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        modifier = cardModifier,
        content = content
    )
}
