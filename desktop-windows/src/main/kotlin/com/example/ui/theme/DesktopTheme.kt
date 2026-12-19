package com.example.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.unit.dp
import com.example.ui.components.LocalReducedMotion
import com.example.ui.components.MotionPreference
import com.example.ui.components.StudioMotion
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Custom desktop hover/press/focus indication:
 * - Clean primary-tinted fill clipped to the component's own shape (no mismatched hardcoded outer border)
 * - Crisp `2.dp` keyboard focus ring (`primary.copy(alpha = 0.72f)`) for accessible Tab navigation
 */
private class StudioDesktopIndication(
    private val tintColor: Color,
    private val reducedMotion: Boolean = false
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode {
        return StudioDesktopIndicationNode(interactionSource, tintColor, reducedMotion)
    }

    override fun hashCode(): Int = 31 * tintColor.hashCode() + reducedMotion.hashCode()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StudioDesktopIndication) return false
        return tintColor == other.tintColor && reducedMotion == other.reducedMotion
    }
}

private class StudioDesktopIndicationNode(
    private val interactionSource: InteractionSource,
    private val tintColor: Color,
    private val reducedMotion: Boolean
) : Modifier.Node(), DrawModifierNode {

    private val animatedAlpha = Animatable(0f)
    private val animatedFocusAlpha = Animatable(0f)

    override fun onAttach() {
        coroutineScope.launch {
            val activeHovers = mutableSetOf<HoverInteraction.Enter>()
            val activePresses = mutableSetOf<PressInteraction.Press>()
            val activeFocuses = mutableSetOf<FocusInteraction.Focus>()

            interactionSource.interactions.collectLatest { interaction ->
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

                launch {
                    if (reducedMotion) {
                        animatedAlpha.snapTo(targetFill)
                    } else {
                        animatedAlpha.animateTo(targetFill, tween(durationMillis = StudioMotion.MICRO_MS))
                    }
                }
                launch {
                    if (reducedMotion) {
                        animatedFocusAlpha.snapTo(targetFocus)
                    } else {
                        animatedFocusAlpha.animateTo(targetFocus, tween(durationMillis = StudioMotion.MICRO_MS))
                    }
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        val alpha = animatedAlpha.value
        val focusAlpha = animatedFocusAlpha.value
        val minDim = size.minDimension
        val isCircularTarget = minDim <= 52.dp.toPx() && abs(size.width - size.height) <= 8.dp.toPx()

        if (alpha > 0.003f) {
            if (isCircularTarget) {
                drawCircle(
                    color = tintColor.copy(alpha = alpha),
                    radius = minDim / 2f,
                    center = Offset(size.width / 2f, size.height / 2f)
                )
            } else {
                drawRect(
                    color = tintColor.copy(alpha = alpha),
                    topLeft = Offset.Zero,
                    size = Size(size.width, size.height)
                )
            }
        }

        if (focusAlpha > 0.01f) {
            val strokePx = 2.dp.toPx()
            val inset = strokePx / 2f
            val ringColor = tintColor.copy(alpha = 0.72f * focusAlpha)
            if (isCircularTarget) {
                drawCircle(
                    color = ringColor,
                    radius = (minDim / 2f - inset).coerceAtLeast(1f),
                    center = Offset(size.width / 2f, size.height / 2f),
                    style = Stroke(width = strokePx)
                )
            } else {
                val r = 8.dp.toPx().coerceAtMost(minDim / 2f)
                drawRoundRect(
                    color = ringColor,
                    topLeft = Offset(inset, inset),
                    size = Size(
                        (size.width - strokePx).coerceAtLeast(0f),
                        (size.height - strokePx).coerceAtLeast(0f)
                    ),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(width = strokePx)
                )
            }
        }
    }
}

private fun runShortCommandOutput(vararg command: String, timeoutMs: Long = 1500L): String? =
    runCatching {
        val proc = ProcessBuilder(*command)
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return null
        }
        if (proc.exitValue() != 0) return null
        proc.inputStream.bufferedReader().use { it.readText() }
    }.getOrNull()

private fun queryDesktopSystemReducedMotion(): Boolean = runCatching {
    val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
    when {
        osName.contains("win") -> {
            val minAnimateOut = runShortCommandOutput(
                "reg", "query", "HKCU\\Control Panel\\Desktop\\WindowMetrics", "/v", "MinAnimate"
            )
            if (minAnimateOut != null && Regex("""MinAnimate\s+REG_SZ\s+0\b""").containsMatchIn(minAnimateOut)) {
                return@runCatching true
            }
            false
        }
        osName.contains("mac") -> {
            val out = runShortCommandOutput(
                "defaults", "read", "com.apple.universalaccess", "reduceMotion"
            )?.trim()?.lowercase(Locale.ROOT)
            out == "1" || out == "true"
        }
        else -> {
            if (System.getenv("GTK_ENABLE_ANIMATIONS") == "0") return@runCatching true
            val out = runShortCommandOutput(
                "gsettings", "get", "org.gnome.desktop.interface", "enable-animations"
            )?.trim()?.lowercase(Locale.ROOT)
            out == "false"
        }
    }
}.getOrDefault(false)

@Composable
private fun rememberDesktopSystemReducedMotion(): Boolean {
    var systemReduced by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        systemReduced = withContext(Dispatchers.IO) {
            queryDesktopSystemReducedMotion()
        }
    }
    return systemReduced
}

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = false,
    @Suppress("UNUSED_PARAMETER") dynamicColor: Boolean = false,
    themePaletteId: String = PhonAcqThemePalette.STUDIO_BLUE.id,
    motionPreference: String = MotionPreference.SYSTEM,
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
    val systemReducedMotion = rememberDesktopSystemReducedMotion()
    val effectiveReducedMotion = MotionPreference.resolveReducedMotion(
        preference = motionPreference,
        systemReducedMotion = systemReducedMotion
    )
    val palette = PhonAcqThemePalette.fromId(themePaletteId)
    val colorScheme = remember(palette, darkTheme) {
        buildPhonAcqColorScheme(palette = palette, darkTheme = darkTheme)
    }
    val extendedColors = remember(darkTheme) {
        buildPhonAcqExtendedColors(darkTheme = darkTheme)
    }

    val studioIndication = remember(colorScheme.primary, effectiveReducedMotion) {
        StudioDesktopIndication(colorScheme.primary, effectiveReducedMotion)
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
            LocalReducedMotion provides effectiveReducedMotion,
            content = content
        )
    }
}
