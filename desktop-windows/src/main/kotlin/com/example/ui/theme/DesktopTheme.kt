package com.example.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.example.ui.components.StudioMotion
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Resolves the fallback shape for Desktop controls that rely on [LocalIndication]
 * without specifying an explicit shape via `Modifier.studioClickable`.
 *
 * Compact near-square icon buttons (`<= 52.dp`, aspect delta `<= 8.dp`) map to [CircleShape]
 * so circular Material icon buttons keep circular hover/focus rings, while wider or larger
 * surfaces fall back to [PhonAcqShapes] rounded-rectangle tokens.
 */
internal fun resolveDesktopFallbackShape(size: Size, density: Density): Shape {
    val minDimensionPx = size.minDimension
    val circularMaxPx = with(density) { 52.dp.toPx() }
    val squareDeltaMaxPx = with(density) { 8.dp.toPx() }
    val extraSmallThresholdPx = with(density) { 28.dp.toPx() }
    val smallThresholdPx = with(density) { 56.dp.toPx() }
    return when {
        minDimensionPx <= circularMaxPx && abs(size.width - size.height) <= squareDeltaMaxPx -> CircleShape
        minDimensionPx <= extraSmallThresholdPx -> PhonAcqShapes.extraSmall
        minDimensionPx <= smallThresholdPx -> PhonAcqShapes.small
        else -> PhonAcqShapes.medium
    }
}

/**
 * Custom desktop hover/press/focus indication:
 * - Clean primary-tinted fill aligned with [PhonAcqShapes]
 * - Crisp `2.dp` keyboard focus ring (`primary.copy(alpha = 0.72f)`) for accessible Tab navigation
 */
private class StudioDesktopIndication(
    private val tintColor: Color
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode {
        return StudioDesktopIndicationNode(interactionSource, tintColor)
    }

    override fun hashCode(): Int = tintColor.hashCode()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StudioDesktopIndication) return false
        return tintColor == other.tintColor
    }
}

private class StudioDesktopIndicationNode(
    private val interactionSource: InteractionSource,
    private val tintColor: Color
) : Modifier.Node(), DrawModifierNode {

    private val animatedAlpha = Animatable(0f)
    private val animatedFocusAlpha = Animatable(0f)

    override fun onAttach() {
        coroutineScope.launch {
            val activeHovers = mutableSetOf<HoverInteraction.Enter>()
            val activePresses = mutableSetOf<PressInteraction.Press>()
            val activeFocuses = mutableSetOf<FocusInteraction.Focus>()
            var fillJob: Job? = null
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

                val targetFill = when {
                    activePresses.isNotEmpty() -> 0.16f
                    activeHovers.isNotEmpty() -> 0.08f
                    activeFocuses.isNotEmpty() -> 0.05f
                    else -> 0f
                }
                val targetFocus = if (activeFocuses.isNotEmpty()) 1f else 0f

                fillJob?.cancel()
                fillJob = launch {
                    animatedAlpha.animateTo(targetFill, StudioMotion.microTween())
                }
                focusJob?.cancel()
                focusJob = launch {
                    animatedFocusAlpha.animateTo(targetFocus, StudioMotion.microTween())
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (size.width <= 0f || size.height <= 0f) return

        val alpha = animatedAlpha.value
        val focusAlpha = animatedFocusAlpha.value
        val fallbackShape = resolveDesktopFallbackShape(size, this)

        if (alpha > 0.003f) {
            val fillOutline = fallbackShape.createOutline(size, layoutDirection, this)
            drawOutline(
                outline = fillOutline,
                color = tintColor.copy(alpha = alpha)
            )
        }

        if (focusAlpha > 0.01f) {
            val strokePx = 2.dp.toPx()
            val inset = strokePx / 2f
            val insetWidth = (size.width - strokePx).coerceAtLeast(0f)
            val insetHeight = (size.height - strokePx).coerceAtLeast(0f)
            if (insetWidth > 0f && insetHeight > 0f) {
                val focusOutline = fallbackShape.createOutline(
                    size = Size(insetWidth, insetHeight),
                    layoutDirection = layoutDirection,
                    density = this
                )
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

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = false,
    @Suppress("UNUSED_PARAMETER") dynamicColor: Boolean = false,
    themePaletteId: String = PhonAcqThemePalette.STUDIO_BLUE.id,
    content: @Composable () -> Unit,
) {
    val fontFamilyResolver = LocalFontFamilyResolver.current
    remember(fontFamilyResolver) {
        DesktopTypographyChain.installCoreSync(fontFamilyResolver)
        true
    }
    LaunchedEffect(fontFamilyResolver) {
        DesktopTypographyChain.prewarmExtensions(fontFamilyResolver)
    }
    val palette = PhonAcqThemePalette.fromId(themePaletteId)
    val colorScheme = remember(palette, darkTheme) {
        buildPhonAcqColorScheme(palette = palette, darkTheme = darkTheme)
    }
    val extendedColors = remember(darkTheme) {
        buildPhonAcqExtendedColors(darkTheme = darkTheme)
    }

    val studioIndication = remember(colorScheme.primary) {
        StudioDesktopIndication(colorScheme.primary)
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = DesktopTypographyChain.typography,
        shapes = PhonAcqShapes
    ) {
        CompositionLocalProvider(
            LocalIndication provides studioIndication,
            LocalPhoneticFontFamily provides DesktopTypographyChain.activePhoneticFontFamily,
            LocalPhonAcqExtendedColors provides extendedColors,
            LocalPhonAcqExtendedShapes provides DefaultPhonAcqExtendedShapes,
            content = content
        )
    }
}
