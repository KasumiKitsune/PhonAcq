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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.example.ui.components.LocalReducedMotion
import com.example.ui.components.MotionPreference
import com.example.ui.components.StudioMotion
import androidx.compose.runtime.DisposableEffect
import java.awt.KeyboardFocusManager
import java.beans.PropertyChangeListener
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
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
                    if (reducedMotion) {
                        animatedAlpha.snapTo(targetFill)
                    } else {
                        animatedAlpha.animateTo(targetFill, StudioMotion.microTween())
                    }
                }
                focusJob?.cancel()
                focusJob = launch {
                    if (reducedMotion) {
                        animatedFocusAlpha.snapTo(targetFocus)
                    } else {
                        animatedFocusAlpha.animateTo(targetFocus, StudioMotion.microTween())
                    }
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

private fun runShortCommandOutput(vararg command: String, timeoutMs: Long = 1500L): String? =
    runCatching {
        val proc = ProcessBuilder(*command)
            .redirectErrorStream(true)
            .start()
        val outputBuffer = StringBuilder()
        val readerThread = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { reader ->
                    val chunk = CharArray(1024)
                    while (true) {
                        val n = reader.read(chunk)
                        if (n <= 0) break
                        if (outputBuffer.length < 16_384) {
                            outputBuffer.append(chunk, 0, n.coerceAtMost(16_384 - outputBuffer.length))
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "PhonAcqReducedMotionCmdReader"
            start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            readerThread.join(200L)
            return null
        }
        readerThread.join(300L)
        if (proc.exitValue() != 0) return null
        outputBuffer.toString()
    }.getOrNull()

internal fun parseWindowsUserPreferencesMaskReducedMotion(regQueryOutput: String): Boolean {
    val match = Regex("""UserPreferencesMask\s+REG_BINARY\s+([0-9A-Fa-f]+)""").find(regQueryOutput)
        ?: return false
    val hex = match.groupValues[1]
    // Byte 4 (0-indexed, chars 8..9), bit 1 (0x02) corresponds to SPI_GETCLIENTAREAANIMATION
    // (Windows 10/11 "Animation effects" / "Animate controls and elements inside windows").
    if (hex.length < 10) return false
    val byte4 = hex.substring(8, 10).toIntOrNull(16) ?: return false
    return (byte4 and 0x02) == 0
}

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
            val prefMaskOut = runShortCommandOutput(
                "reg", "query", "HKCU\\Control Panel\\Desktop", "/v", "UserPreferencesMask"
            )
            if (prefMaskOut != null && parseWindowsUserPreferencesMaskReducedMotion(prefMaskOut)) {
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
    var refreshTrigger by remember { mutableStateOf(0L) }

    DisposableEffect(Unit) {
        val kfm = runCatching { KeyboardFocusManager.getCurrentKeyboardFocusManager() }.getOrNull()
        val listener = PropertyChangeListener { evt ->
            if (evt.newValue != null) {
                refreshTrigger = System.nanoTime()
            }
        }
        runCatching { kfm?.addPropertyChangeListener("activeWindow", listener) }
        onDispose {
            runCatching { kfm?.removePropertyChangeListener("activeWindow", listener) }
        }
    }

    LaunchedEffect(refreshTrigger) {
        systemReduced = withContext(Dispatchers.IO) {
            queryDesktopSystemReducedMotion()
        }
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            delay(5000L)
            systemReduced = withContext(Dispatchers.IO) {
                queryDesktopSystemReducedMotion()
            }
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
            LocalPhonAcqExtendedShapes provides DefaultPhonAcqExtendedShapes,
            LocalReducedMotion provides effectiveReducedMotion,
            content = content
        )
    }
}
