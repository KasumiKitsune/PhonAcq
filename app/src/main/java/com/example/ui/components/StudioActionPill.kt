package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class StudioActionPillStyle {
    Primary,
    Tonal,
    Subtle
}

/**
 * Shared studio action pill unifying primary, tonal, and subtle action buttons across Android & Desktop.
 * Uses zero-elevation flat surfaces, [indication = null] to prevent Desktop Skia hover flash,
 * [StudioMotion.microTween] color transitions, and [Modifier.studioTactile] press/hover feedback.
 */
@Composable
fun StudioActionPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    style: StudioActionPillStyle = StudioActionPillStyle.Tonal,
    selected: Boolean = false,
    shape: Shape = MaterialTheme.shapes.small,
    minHeight: Dp = 36.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 13.dp, vertical = 7.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Center,
    content: @Composable RowScope.() -> Unit
) {
    val (interactionSource, isHoveredState) = rememberStudioInteraction()
    val isHovered = enabled && isHoveredState.value
    val cs = MaterialTheme.colorScheme

    val bgColor by animateColorAsState(
        targetValue = when (style) {
            StudioActionPillStyle.Primary -> when {
                !enabled -> lerp(cs.surface, cs.surfaceContainerHigh, 0.55f)
                isHovered -> lerp(cs.primary, cs.onPrimary, 0.10f)
                else -> cs.primary
            }
            StudioActionPillStyle.Tonal -> when {
                !enabled -> lerp(cs.surface, cs.surfaceContainerHigh, 0.55f)
                selected -> lerp(cs.surface, cs.primaryContainer, if (isHovered) 0.96f else 0.85f)
                isHovered -> lerp(cs.surfaceContainerHigh, cs.primaryContainer, 0.42f)
                else -> cs.surfaceContainerHigh
            }
            StudioActionPillStyle.Subtle -> when {
                !enabled -> lerp(cs.surface, cs.surfaceContainerLow, 0.5f)
                selected -> lerp(cs.surface, cs.primaryContainer, if (isHovered) 0.92f else 0.80f)
                isHovered -> lerp(cs.surfaceContainerHigh, cs.primaryContainer, 0.45f)
                else -> cs.surfaceContainerHigh.copy(alpha = 0.72f)
            }
        },
        animationSpec = StudioMotion.microTween(),
        label = "StudioActionPillBg"
    )

    val contentColor by animateColorAsState(
        targetValue = when (style) {
            StudioActionPillStyle.Primary -> when {
                !enabled -> cs.onSurfaceVariant.copy(alpha = 0.45f)
                else -> cs.onPrimary
            }
            StudioActionPillStyle.Tonal -> when {
                !enabled -> cs.onSurfaceVariant.copy(alpha = 0.45f)
                selected || isHovered -> cs.onPrimaryContainer
                else -> cs.onSurface
            }
            StudioActionPillStyle.Subtle -> when {
                !enabled -> cs.onSurfaceVariant.copy(alpha = 0.45f)
                selected -> cs.onPrimaryContainer
                else -> cs.onSurface
            }
        },
        animationSpec = StudioMotion.microTween(),
        label = "StudioActionPillFg"
    )

    val borderColor by animateColorAsState(
        targetValue = when (style) {
            StudioActionPillStyle.Primary -> when {
                !enabled -> cs.outlineVariant.copy(alpha = 0.25f)
                else -> cs.primary
            }
            StudioActionPillStyle.Tonal -> when {
                !enabled -> cs.outlineVariant.copy(alpha = 0.25f)
                selected -> cs.primary.copy(alpha = if (isHovered) 0.75f else 0.55f)
                isHovered -> cs.primary.copy(alpha = 0.45f)
                else -> cs.outlineVariant.copy(alpha = 0.55f)
            }
            StudioActionPillStyle.Subtle -> when {
                !enabled -> Color.Transparent
                selected -> cs.primary.copy(alpha = 0.45f)
                isHovered -> cs.primary.copy(alpha = 0.35f)
                else -> Color.Transparent
            }
        },
        animationSpec = StudioMotion.microTween(),
        label = "StudioActionPillBorder"
    )

    Surface(
        shape = shape,
        color = bgColor,
        border = if (style == StudioActionPillStyle.Subtle && borderColor == Color.Transparent) {
            null
        } else {
            BorderStroke(1.dp, borderColor)
        },
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        modifier = modifier
            .then(if (minHeight != Dp.Unspecified) Modifier.defaultMinSize(minHeight = minHeight) else Modifier)
            .studioTactile(
                interactionSource = interactionSource,
                enabled = enabled,
                pressScale = 0.95f,
                hoverScale = 1.015f
            )
            .clip(shape)
            .then(
                if (enabled) {
                    Modifier
                        .hoverable(interactionSource)
                        .studioClickable(
                            shape = shape,
                            interactionSource = interactionSource,
                            onClick = onClick
                        )
                } else {
                    Modifier
                }
            )
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Row(
                modifier = Modifier.padding(contentPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = horizontalArrangement,
                content = content
            )
        }
    }
}
