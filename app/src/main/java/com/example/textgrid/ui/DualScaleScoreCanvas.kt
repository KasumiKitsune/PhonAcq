package com.example.textgrid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.textgrid.layout.BandLayout
import com.example.textgrid.layout.CachedTextWidthMeasurer
import com.example.textgrid.layout.DualScaleLayoutEngine
import com.example.textgrid.layout.RichTextLayout
import com.example.textgrid.layout.RichTokenKind
import com.example.textgrid.layout.ScoreFontRole
import com.example.textgrid.layout.ScoreLayout
import com.example.textgrid.layout.TextGridRichText
import com.example.textgrid.layout.TextGridSafeMath
import com.example.textgrid.layout.TextWidthMeasurer
import com.example.textgrid.layout.TierLayout
import com.example.textgrid.layout.TierLayoutMeta
import com.example.textgrid.model.TextGridDocument
import com.example.textgrid.model.TextGridScaleMode
import com.example.textgrid.model.TextGridSelection
import com.example.textgrid.model.TextGridTier
import com.example.textgrid.model.TimeRange
import com.example.ui.theme.LocalPhoneticFontFamily
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Maximum safe Compose Canvas dimension in dp for a given display density so pixel dimensions
 * remain well below Compose's `Constraints` ceiling (`262,142px`) even on 4×+ DPI screens.
 */
internal fun maxSafeScoreCanvasDimensionDp(density: Float): Float {
    val safeDensity = TextGridSafeMath.safeAtLeast(density, 1f)
    return (160_000f / safeDensity).coerceIn(4096f, 32768f)
}

/**
 * Returns `true` when [layout] should use viewport-windowed horizontal scrolling inside
 * [DualScaleScoreCanvas] rather than an unbounded outer `horizontalScroll` container.
 */
internal fun shouldUseWindowedScoreViewport(layout: ScoreLayout, density: Float): Boolean {
    val maxCanvasDp = maxSafeScoreCanvasDimensionDp(density)
    return layout.widthDp > maxCanvasDp || layout.autoVirtualizedSingleRow
}

/**
 * Pure read-only Dual-Scale Speech Score Canvas:
 * - Compact 6-7dp rounded 1:1 true-duration overview bar (active speech tint + collapsed silence hatch)
 * - Restrained elastic time mapping bridge (only in ELASTIC mode; sparse/stubbed on dense spans)
 * - Crisp non-overlapping horizontal tabular time ticks with common-prefix dimming
 * - Refined left tier Gutter + crisp IntervalTier / TextTier lanes using [LocalPhoneticFontFamily]
 * - RenderNode-isolated base layer (`graphicsLayer` + `drawWithCache`) + deferred 60fps playhead overlay
 * - Viewport-windowed drawing + binary-search culling for large >2500-column documents
 * - Tap interval/point/timebar to highlight & play; stable 2-finger pinch zoom without gesture cancellation
 */
@Composable
fun DualScaleScoreCanvas(
    doc: TextGridDocument,
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    playheadTimeSec: Double? = null,
    activePlayRange: TimeRange? = null,
    onSelect: (TextGridSelection?) -> Unit = {},
    onSeekTime: ((Double) -> Unit)? = null,
    onPinchZoom: ((zoomDelta: Float, focusTimeSec: Double) -> Unit)? = null,
    modifier: Modifier = Modifier,
    playheadTimeProvider: (() -> Double?)? = null,
    widthMeasurer: TextWidthMeasurer? = null,
    viewportWidthDp: Float = 0f
) {
    val density = LocalDensity.current
    val phoneticFontFamily = LocalPhoneticFontFamily.current
    val textMeasurer = rememberTextMeasurer()
    val effectiveWidthMeasurer = widthMeasurer ?: remember(textMeasurer, density, phoneticFontFamily) {
        ComposeScoreTextWidthMeasurer(textMeasurer, density.density, phoneticFontFamily, density.fontScale)
    }

    val maxCanvasDp = maxSafeScoreCanvasDimensionDp(density.density)
    val useWindowedHScroll = shouldUseWindowedScoreViewport(layout, density.density)
    val logicalW = TextGridSafeMath.safeAtLeast(layout.widthDp, 220f)
    val safeW = if (useWindowedHScroll) {
        if (viewportWidthDp.isFinite() && viewportWidthDp > 0f) {
            viewportWidthDp.coerceIn(220f, maxCanvasDp)
        } else {
            min(logicalW, maxCanvasDp)
        }
    } else {
        TextGridSafeMath.safeCoerceIn(logicalW, 220f, maxCanvasDp, 360f)
    }
    val safeH = TextGridSafeMath.safeCoerceIn(layout.heightDp, 84f, maxCanvasDp, 120f)
    val maxWindowedScrollDp = if (useWindowedHScroll) max(0f, logicalW - safeW) else 0f

    val windowedScrollState = remember(doc, layout.scaleMode, layout.effectiveWrapMode) {
        mutableFloatStateOf(0f)
    }
    if (useWindowedHScroll && windowedScrollState.floatValue > maxWindowedScrollDp) {
        windowedScrollState.floatValue = maxWindowedScrollDp
    }

    val effectiveFontScale = TextGridSafeMath.safeCoerceIn(layout.fontScale, 0.75f, 1.8f, 1f)
    val styles = remember(phoneticFontFamily, palette, density, effectiveFontScale) {
        fun scaledSp(baseDp: Float) = with(density) { (baseDp * effectiveFontScale).dp.toSp() }
        ScoreCanvasTextStyles(
            intervalText = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = scaledSp(13f),
                fontWeight = FontWeight.Normal,
                color = palette.ink
            ),
            pointText = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = scaledSp(11.5f),
                fontWeight = FontWeight.Medium,
                color = palette.ink
            ),
            tierName = TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontSize = scaledSp(11f),
                fontWeight = FontWeight.Medium,
                color = palette.muted
            ),
            tierIndex = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(9.5f),
                fontWeight = FontWeight.SemiBold,
                color = palette.faint
            ),
            tickLabel = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(9.5f),
                fontWeight = FontWeight.Medium,
                color = palette.muted
            ),
            tickFaintPrefix = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(9.5f),
                fontWeight = FontWeight.Normal,
                color = palette.faintTick
            ),
            glossIpa = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = scaledSp(10f),
                color = palette.glossColor
            ),
            glossRaw = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(9.5f),
                color = palette.faint
            ),
            ctrlTag = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(9f),
                fontWeight = FontWeight.SemiBold,
                color = palette.ctrlCharColor
            ),
            metaSymbol = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(11.5f),
                color = palette.metaSymbolColor
            ),
            collapsedMarker = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = scaledSp(8.5f),
                fontWeight = FontWeight.SemiBold,
                color = palette.faint
            ),
            continuationGhost = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = scaledSp(11f),
                fontStyle = FontStyle.Italic,
                color = palette.muted
            )
        )
    }

    val currentDoc by rememberUpdatedState(doc)
    val currentLayout by rememberUpdatedState(layout)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnSeekTime by rememberUpdatedState(onSeekTime)
    val currentOnPinchZoom by rememberUpdatedState(onPinchZoom)
    val currentDensity by rememberUpdatedState(density.density)
    val currentUseWindowed by rememberUpdatedState(useWindowedHScroll)
    val currentMaxScrollDp by rememberUpdatedState(maxWindowedScrollDp)

    val windowedScrollModifier = if (useWindowedHScroll && maxWindowedScrollDp > 0.5f) {
        val scrollableState = rememberScrollableState { deltaPx ->
            val d = TextGridSafeMath.safeAtLeast(currentDensity, 0.5f)
            val deltaDp = deltaPx / d
            if (!deltaDp.isFinite()) return@rememberScrollableState 0f
            val prev = windowedScrollState.floatValue
            val next = (prev - deltaDp).coerceIn(0f, currentMaxScrollDp)
            windowedScrollState.floatValue = next
            (prev - next) * d
        }
        Modifier.scrollable(
            state = scrollableState,
            orientation = Orientation.Horizontal
        )
    } else {
        Modifier
    }

    val tapModifier = Modifier.pointerInput(Unit) {
        detectTapGestures { offsetPx ->
            val d = TextGridSafeMath.safeAtLeast(currentDensity, 0.5f)
            val scrollOff = if (currentUseWindowed) windowedScrollState.floatValue else 0f
            val dpX = offsetPx.x / d + scrollOff
            val dpY = offsetPx.y / d
            if (!dpX.isFinite() || !dpY.isFinite()) return@detectTapGestures
            handleReadOnlyTap(
                dpX = dpX,
                dpY = dpY,
                layout = currentLayout,
                onSelect = currentOnSelect,
                onSeekTime = currentOnSeekTime
            )
        }
    }

    val pinchEnabled = onPinchZoom != null
    val pinchModifier = if (pinchEnabled) {
        Modifier.pointerInput(true) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                while (true) {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    if (pressed.size >= 2) {
                        val zoomChange = event.calculateZoom()
                        if (zoomChange.isFinite() && abs(zoomChange - 1f) > 0.015f) {
                            val d = TextGridSafeMath.safeAtLeast(currentDensity, 0.5f)
                            val scrollOff = if (currentUseWindowed) windowedScrollState.floatValue else 0f
                            val cx = ((pressed[0].position.x + pressed[1].position.x) * 0.5f) / d + scrollOff
                            val cy = ((pressed[0].position.y + pressed[1].position.y) * 0.5f) / d
                            val lay = currentLayout
                            val band = findBandAtY(lay, cy) ?: lay.bands.firstOrNull()
                            val focusT = band?.timeFromElasticX(cx) ?: currentDoc.xmin
                            currentOnPinchZoom?.invoke(zoomChange, focusT)
                        }
                        // Consume all two-finger events continuously so outer scroll containers cannot steal pinch.
                        pressed.forEach { it.consume() }
                    }
                }
            }
        }
    } else {
        Modifier
    }

    val scrollOffsetProvider: () -> Float = remember(windowedScrollState) {
        { windowedScrollState.floatValue }
    }

    val currentLegacyPlayhead by rememberUpdatedState(playheadTimeSec)
    val effectivePlayheadProvider: () -> Double? = playheadTimeProvider ?: remember {
        { currentLegacyPlayhead }
    }
    val renderPlayheadLayer = playheadTimeProvider != null || playheadTimeSec != null || activePlayRange != null

    Box(
        modifier = modifier
            .size(width = safeW.dp, height = safeH.dp)
            .then(windowedScrollModifier)
            .then(tapModifier)
            .then(pinchModifier)
    ) {
        ScoreBaseLayerCanvas(
            doc = doc,
            layout = layout,
            palette = palette,
            selection = selection,
            styles = styles,
            textMeasurer = textMeasurer,
            widthMeasurer = effectiveWidthMeasurer,
            useWindowedHScroll = useWindowedHScroll,
            viewportWidthDp = safeW,
            maxWindowedScrollDp = maxWindowedScrollDp,
            scrollOffsetProvider = scrollOffsetProvider,
            modifier = Modifier.matchParentSize()
        )

        if (renderPlayheadLayer) {
            PlayheadOverlayCanvas(
                layout = layout,
                palette = palette,
                playheadTimeProvider = effectivePlayheadProvider,
                activePlayRange = activePlayRange,
                useWindowedHScroll = useWindowedHScroll,
                viewportWidthDp = safeW,
                maxWindowedScrollDp = maxWindowedScrollDp,
                scrollOffsetProvider = scrollOffsetProvider,
                modifier = Modifier.matchParentSize()
            )
        }
    }
}

@Composable
private fun ScoreBaseLayerCanvas(
    doc: TextGridDocument,
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    widthMeasurer: TextWidthMeasurer,
    useWindowedHScroll: Boolean,
    viewportWidthDp: Float,
    maxWindowedScrollDp: Float,
    scrollOffsetProvider: () -> Float,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .graphicsLayer {}
            .drawWithCache {
                fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

                val selectedTimes: Pair<Double, Double>? = when (selection) {
                    is TextGridSelection.Interval -> {
                        val iv = (doc.tiers.getOrNull(selection.tierIndex) as? TextGridTier.IntervalTier)
                            ?.intervals?.getOrNull(selection.itemIndex)
                        iv?.let { it.xmin to it.xmax }
                    }
                    is TextGridSelection.Point -> {
                        val pt = (doc.tiers.getOrNull(selection.tierIndex) as? TextGridTier.TextTier)
                            ?.points?.getOrNull(selection.itemIndex)
                        pt?.let { it.number to it.number }
                    }
                    else -> null
                }

                val bandCollapsedColsList = Array(layout.bands.size) { bIdx ->
                    val band = layout.bands[bIdx]
                    var cnt = 0
                    for (c in band.startIdx until band.endIdx) {
                        if (c < layout.colCollapsed.size && layout.colCollapsed[c]) cnt++
                    }
                    if (cnt == 0) {
                        IntArray(0)
                    } else {
                        IntArray(cnt).also { arr ->
                            var w = 0
                            for (c in band.startIdx until band.endIdx) {
                                if (c < layout.colCollapsed.size && layout.colCollapsed[c]) arr[w++] = c
                            }
                        }
                    }
                }

                val drawResources = CachedScoreDrawResources(
                    dashEffect = PathEffect.dashPathEffect(floatArrayOf(dp(3.5f), dp(2.5f))),
                    railDashEffect = PathEffect.dashPathEffect(floatArrayOf(dp(2f), dp(2f))),
                    strokeRule06 = Stroke(width = dp(0.6f)),
                    strokeBridge07 = Stroke(width = dp(0.7f)),
                    strokeBridge09 = Stroke(width = dp(0.9f)),
                    strokeBridge11 = Stroke(width = dp(1.1f)),
                    strokeGap085 = Stroke(width = dp(0.85f), pathEffect = PathEffect.dashPathEffect(floatArrayOf(dp(3.5f), dp(2.5f)))),
                    strokeBracket20 = Stroke(width = dp(2f)),
                    strokeZero125 = Stroke(width = dp(1.25f)),
                    strokeZero095 = Stroke(width = dp(0.95f)),
                    strokePt08 = Stroke(width = dp(0.8f)),
                    strokePt10 = Stroke(width = dp(1f)),
                    strokePt13 = Stroke(width = dp(1.3f)),
                    strokeIcon09 = Stroke(width = dp(0.9f)),
                    collapsedMarkLayout = textMeasurer.measure(AnnotatedString("//"), styles.collapsedMarker, maxLines = 1),
                    scratchPath = Path()
                )

                onDrawBehind {
                    drawRect(color = palette.surfaceBg)
                    if (useWindowedHScroll) {
                        val scrollDp = scrollOffsetProvider().coerceIn(0f, maxWindowedScrollDp)
                        val visMinXDp = scrollDp - 24f
                        val visMaxXDp = scrollDp + viewportWidthDp + 24f
                        translate(left = -dp(scrollDp), top = 0f) {
                            drawScoreBaseLayer(
                                doc = doc,
                                layout = layout,
                                palette = palette,
                                selection = selection,
                                selectedTimes = selectedTimes,
                                bandCollapsedColsList = bandCollapsedColsList,
                                styles = styles,
                                textMeasurer = textMeasurer,
                                widthMeasurer = widthMeasurer,
                                res = drawResources,
                                visMinXDp = visMinXDp,
                                visMaxXDp = visMaxXDp
                            )
                        }
                        if (maxWindowedScrollDp > 1f) {
                            val trackPadPx = dp(8f)
                            val trackW = max(dp(24f), size.width - trackPadPx * 2f)
                            val thumbRatio = (viewportWidthDp / max(viewportWidthDp, layout.widthDp)).coerceIn(0.06f, 1f)
                            val thumbW = max(dp(24f), trackW * thumbRatio)
                            val progress = (scrollDp / maxWindowedScrollDp).coerceIn(0f, 1f)
                            val thumbLeft = trackPadPx + (trackW - thumbW) * progress
                            val barH = dp(3f)
                            val barY = max(0f, size.height - barH - dp(2f))
                            drawRoundRect(
                                color = palette.rule.copy(alpha = 0.25f),
                                topLeft = Offset(trackPadPx, barY),
                                size = Size(trackW, barH),
                                cornerRadius = CornerRadius(barH * 0.5f, barH * 0.5f)
                            )
                            drawRoundRect(
                                color = palette.muted.copy(alpha = 0.52f),
                                topLeft = Offset(thumbLeft, barY),
                                size = Size(thumbW, barH),
                                cornerRadius = CornerRadius(barH * 0.5f, barH * 0.5f)
                            )
                        }
                    } else {
                        drawScoreBaseLayer(
                            doc = doc,
                            layout = layout,
                            palette = palette,
                            selection = selection,
                            selectedTimes = selectedTimes,
                            bandCollapsedColsList = bandCollapsedColsList,
                            styles = styles,
                            textMeasurer = textMeasurer,
                            widthMeasurer = widthMeasurer,
                            res = drawResources,
                            visMinXDp = Float.NEGATIVE_INFINITY,
                            visMaxXDp = Float.POSITIVE_INFINITY
                        )
                    }
                }
            }
    )
}

@Composable
private fun PlayheadOverlayCanvas(
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    playheadTimeProvider: () -> Double?,
    activePlayRange: TimeRange?,
    useWindowedHScroll: Boolean,
    viewportWidthDp: Float,
    maxWindowedScrollDp: Float,
    scrollOffsetProvider: () -> Float,
    modifier: Modifier = Modifier
) {
    val bridgePath = remember { Path() }
    Canvas(modifier = modifier.graphicsLayer {}) {
        val playheadTimeSec = playheadTimeProvider()
        if (playheadTimeSec == null && activePlayRange == null) return@Canvas
        if (useWindowedHScroll) {
            val scrollDp = scrollOffsetProvider().coerceIn(0f, maxWindowedScrollDp)
            val visMinXDp = scrollDp - 16f
            val visMaxXDp = scrollDp + viewportWidthDp + 16f
            translate(left = -(TextGridSafeMath.safeFinite(scrollDp, 0f) * density), top = 0f) {
                drawPlayheadOverlay(
                    layout = layout,
                    palette = palette,
                    playheadTimeSec = playheadTimeSec,
                    activePlayRange = activePlayRange,
                    bridgePath = bridgePath,
                    visMinXDp = visMinXDp,
                    visMaxXDp = visMaxXDp
                )
            }
        } else {
            drawPlayheadOverlay(
                layout = layout,
                palette = palette,
                playheadTimeSec = playheadTimeSec,
                activePlayRange = activePlayRange,
                bridgePath = bridgePath,
                visMinXDp = Float.NEGATIVE_INFINITY,
                visMaxXDp = Float.POSITIVE_INFINITY
            )
        }
    }
}

private class CachedScoreDrawResources(
    val dashEffect: PathEffect,
    val railDashEffect: PathEffect,
    val strokeRule06: Stroke,
    val strokeBridge07: Stroke,
    val strokeBridge09: Stroke,
    val strokeBridge11: Stroke,
    val strokeGap085: Stroke,
    val strokeBracket20: Stroke,
    val strokeZero125: Stroke,
    val strokeZero095: Stroke,
    val strokePt08: Stroke,
    val strokePt10: Stroke,
    val strokePt13: Stroke,
    val strokeIcon09: Stroke,
    val collapsedMarkLayout: TextLayoutResult,
    val scratchPath: Path
)

@Immutable
private data class ScoreCanvasTextStyles(
    val intervalText: TextStyle,
    val pointText: TextStyle,
    val tierName: TextStyle,
    val tierIndex: TextStyle,
    val tickLabel: TextStyle,
    val tickFaintPrefix: TextStyle,
    val glossIpa: TextStyle,
    val glossRaw: TextStyle,
    val ctrlTag: TextStyle,
    val metaSymbol: TextStyle,
    val collapsedMarker: TextStyle,
    val continuationGhost: TextStyle
)

/**
 * Compose-backed [TextWidthMeasurer] matching the exact typography drawn by [DualScaleScoreCanvas]
 * without double-scaling system `fontScale`.
 */
class ComposeScoreTextWidthMeasurer(
    private val textMeasurer: TextMeasurer,
    private val density: Float,
    phoneticFontFamily: FontFamily,
    private val systemFontScale: Float = 1f
) : TextWidthMeasurer {
    private val baseDpByRole = mapOf(
        ScoreFontRole.INTERVAL_TEXT to 13f,
        ScoreFontRole.POINT_TEXT to 11.5f,
        ScoreFontRole.TIER_NAME to 11f,
        ScoreFontRole.TICK_LABEL to 9.5f,
        ScoreFontRole.GLOSS_IPA to 10f,
        ScoreFontRole.GLOSS_RAW to 9.5f,
        ScoreFontRole.CTRL_TAG to 9f
    )

    private val stylesByRole = mapOf(
        ScoreFontRole.INTERVAL_TEXT to TextStyle(fontFamily = phoneticFontFamily, fontSize = 13.sp),
        ScoreFontRole.POINT_TEXT to TextStyle(fontFamily = phoneticFontFamily, fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
        ScoreFontRole.TIER_NAME to TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 11.sp, fontWeight = FontWeight.Medium),
        ScoreFontRole.TICK_LABEL to TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, fontWeight = FontWeight.Medium),
        ScoreFontRole.GLOSS_IPA to TextStyle(fontFamily = phoneticFontFamily, fontSize = 10.sp),
        ScoreFontRole.GLOSS_RAW to TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9.5.sp),
        ScoreFontRole.CTRL_TAG to TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
    )

    private val cached = CachedTextWidthMeasurer(
        delegate = TextWidthMeasurer { text, role, fontScale ->
            val safeDensity = TextGridSafeMath.safeAtLeast(density, 0.5f)
            val safeSysFontScale = TextGridSafeMath.safeCoerceIn(systemFontScale, 0.5f, 4f, 1f)
            val safeScale = TextGridSafeMath.safeCoerceIn(fontScale, 0.6f, 2.5f, 1f)
            val base = stylesByRole[role] ?: TextStyle(fontSize = 12.sp)
            val baseDp = baseDpByRole[role] ?: 12f
            val targetSp = (baseDp * safeScale) / safeSysFontScale
            val scaled = if (abs(targetSp - base.fontSize.value) > 0.01f) {
                base.copy(fontSize = targetSp.sp)
            } else {
                base
            }
            val measuredPx = textMeasurer.measure(text = AnnotatedString(text), style = scaled, maxLines = 1).size.width
            TextGridSafeMath.safeCoerceIn(measuredPx / safeDensity, 0f, 4096f, 0f)
        },
        maxEntries = 2048
    )

    override fun measurePx(text: String, role: ScoreFontRole, fontScale: Float): Float =
        cached.measurePx(text, role, fontScale)
}

private fun firstSpineColAtOrAfterX(cols: List<com.example.textgrid.layout.SpineColumn>, minX: Float): Int {
    if (!minX.isFinite() || cols.isEmpty()) return 0
    var lo = 0
    var hi = cols.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (cols[mid].x < minX) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun firstLinearSegAtOrAfterX(segs: List<com.example.textgrid.layout.BandLinearSegment>, minX: Float): Int {
    if (!minX.isFinite() || segs.isEmpty()) return 0
    var lo = 0
    var hi = segs.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (segs[mid].x1 < minX) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun firstIsoTickAtOrAfterX(ticks: List<com.example.textgrid.layout.IsolatedPointTick>, minX: Float): Int {
    if (!minX.isFinite() || ticks.isEmpty()) return 0
    var lo = 0
    var hi = ticks.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (ticks[mid].x < minX) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun firstVisibleIntervalAtOrAfterX(
    intervals: List<com.example.textgrid.layout.VisibleInterval>,
    minX: Float
): Int {
    if (!minX.isFinite() || intervals.isEmpty()) return 0
    var lo = 0
    var hi = intervals.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (intervals[mid].x1 < minX) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun firstVisibleZeroAtOrAfterX(
    zeros: List<com.example.textgrid.layout.VisibleZeroInterval>,
    minX: Float
): Int {
    if (!minX.isFinite() || zeros.isEmpty()) return 0
    var lo = 0
    var hi = zeros.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (zeros[mid].x < minX) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun firstVisiblePointAtOrAfterX(
    points: List<com.example.textgrid.layout.VisiblePoint>,
    minX: Float
): Int {
    if (!minX.isFinite() || points.isEmpty()) return 0
    var lo = 0
    var hi = points.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (points[mid].x < minX) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun DrawScope.drawScoreBaseLayer(
    doc: TextGridDocument,
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    selectedTimes: Pair<Double, Double>?,
    bandCollapsedColsList: Array<IntArray>,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    widthMeasurer: TextWidthMeasurer,
    res: CachedScoreDrawResources,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    for ((bIdx, band) in layout.bands.withIndex()) {
        val bandTopPx = dp(band.tiersTopY)
        val bandBottomPx = dp(band.tiersBottomY)
        val bandRightDp = band.originX + band.bandContentWidth

        drawLinearOverviewBar(band, palette, selectedTimes, res, visMinXDp, visMaxXDp)

        if (band.neckBottomY > band.neckTopY + 0.5f) {
            drawElasticMappingBridge(band, palette, selectedTimes, res, visMinXDp, visMaxXDp)
        }

        if (!layout.hideTicks) {
            drawHorizontalTimeTicks(band, palette, styles, textMeasurer, visMinXDp, visMaxXDp)
        }

        val gutterLeftDp = layout.padX
        val gutterRightDp = band.originX - 4f
        if (gutterRightDp >= visMinXDp && gutterLeftDp <= visMaxXDp) {
            val gutterLeftPx = dp(gutterLeftDp)
            val gutterRightPx = dp(gutterRightDp)
            val gutterHeightPx = max(0f, bandBottomPx - bandTopPx)
            if (gutterRightPx > gutterLeftPx && gutterHeightPx > 1f) {
                drawRoundRect(
                    color = palette.gutterBg,
                    topLeft = Offset(gutterLeftPx, bandTopPx),
                    size = Size(gutterRightPx - gutterLeftPx, gutterHeightPx),
                    cornerRadius = CornerRadius(dp(6f), dp(6f))
                )
                drawLine(
                    color = palette.gutterDivider,
                    start = Offset(gutterRightPx, bandTopPx + dp(3f)),
                    end = Offset(gutterRightPx, bandBottomPx - dp(3f)),
                    strokeWidth = dp(0.75f)
                )
            }
        }

        val startGridIdx = firstSpineColAtOrAfterX(band.spineCols, visMinXDp)
        for (idx in startGridIdx until band.spineCols.size) {
            val col = band.spineCols[idx]
            if (col.x > visMaxXDp) break
            if (idx == 0 || idx == band.spineCols.lastIndex || col.usage >= 2) {
                val xPx = dp(col.x)
                drawLine(
                    color = palette.bridgeMinor.copy(alpha = 0.42f),
                    start = Offset(xPx, bandTopPx),
                    end = Offset(xPx, bandBottomPx),
                    strokeWidth = dp(0.5f)
                )
            }
        }

        val bandCollapsedCols = bandCollapsedColsList[bIdx]

        for (ti in band.displayOrder) {
            val tl = band.tiersLayout[ti] ?: continue
            val accent = palette.tierAccents[ti % palette.tierAccents.size]
            if (band.originX >= visMinXDp && layout.padX <= visMaxXDp) {
                drawTierGutterHeader(
                    tl = tl,
                    band = band,
                    padX = layout.padX,
                    isTiny = layout.isTinyView,
                    fontScale = layout.fontScale,
                    accent = accent,
                    isSelectedTier = selection?.tierIndexOrNull == ti,
                    palette = palette,
                    styles = styles,
                    textMeasurer = textMeasurer,
                    widthMeasurer = widthMeasurer,
                    res = res
                )
            }

            val tier = tl.tier
            val domStart = max(band.startT, if (tier.xmin.isFinite()) tier.xmin else band.startT)
            val domEnd = min(band.endT, if (tier.xmax.isFinite()) tier.xmax else band.endT)
            val domStartXDp = when {
                domStart <= band.startT -> band.originX
                domStart >= band.endT -> bandRightDp
                else -> band.elasticXForTime(domStart)
            }
            val domEndXDp = when {
                domEnd >= band.endT -> bandRightDp
                domEnd <= band.startT -> band.originX
                else -> band.elasticXForTime(domEnd)
            }

            if (domStartXDp > band.originX + 0.5f) {
                val oodL = max(band.originX, visMinXDp)
                val oodR = min(domStartXDp, visMaxXDp)
                if (oodR > oodL + 0.25f) {
                    drawRect(
                        color = palette.oodBg.copy(alpha = 0.72f),
                        topLeft = Offset(dp(oodL), dp(tl.y)),
                        size = Size(dp(oodR - oodL), dp(tl.height))
                    )
                }
            }
            if (domEndXDp < bandRightDp - 0.5f) {
                val oodL = max(domEndXDp, visMinXDp)
                val oodR = min(bandRightDp, visMaxXDp)
                if (oodR > oodL + 0.25f) {
                    drawRect(
                        color = palette.oodBg.copy(alpha = 0.72f),
                        topLeft = Offset(dp(oodL), dp(tl.y)),
                        size = Size(dp(oodR - oodL), dp(tl.height))
                    )
                }
            }

            when (tl.meta) {
                is TierLayoutMeta.IntervalMeta -> drawIntervalTier(
                    tl = tl,
                    band = band,
                    layout = layout,
                    bandCollapsedCols = bandCollapsedCols,
                    accent = accent,
                    palette = palette,
                    selection = selection,
                    styles = styles,
                    textMeasurer = textMeasurer,
                    res = res,
                    visMinXDp = visMinXDp,
                    visMaxXDp = visMaxXDp
                )
                is TierLayoutMeta.TextMeta -> drawTextTier(
                    tl = tl,
                    domStartXDp = domStartXDp,
                    domEndXDp = domEndXDp,
                    accent = accent,
                    palette = palette,
                    selection = selection,
                    styles = styles,
                    textMeasurer = textMeasurer,
                    res = res,
                    visMinXDp = visMinXDp,
                    visMaxXDp = visMaxXDp
                )
            }

            drawTierDomainBrackets(
                doc = doc,
                tl = tl,
                band = band,
                domStart = domStart,
                domEnd = domEnd,
                palette = palette,
                res = res,
                visMinXDp = visMinXDp,
                visMaxXDp = visMaxXDp
            )
        }
    }
}

private fun DrawScope.drawLinearOverviewBar(
    band: BandLayout,
    palette: TextGridScorePalette,
    selectedTimes: Pair<Double, Double>?,
    res: CachedScoreDrawResources,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val bandRightDp = band.originX + band.bandContentWidth
    val visL = max(band.originX, visMinXDp)
    val visR = min(bandRightDp, visMaxXDp)
    if (visR <= visL) return

    val drawLeftDp = if (visMinXDp.isFinite()) visL else band.originX
    val drawRightDp = if (visMaxXDp.isFinite()) visR else bandRightDp
    val x = dp(drawLeftDp)
    val y = dp(band.linearY)
    val w = dp(drawRightDp - drawLeftDp)
    val h = dp(band.linearHeight)
    if (w <= 1f || h <= 1f) return
    val radius = CornerRadius(h * 0.5f, h * 0.5f)

    drawRoundRect(
        color = palette.linearTrackBg,
        topLeft = Offset(x, y),
        size = Size(w, h),
        cornerRadius = radius
    )

    clipRect(left = x, top = y, right = x + w, bottom = y + h) {
        val firstIdx = firstLinearSegAtOrAfterX(band.linearSegs, visMinXDp)
        for (i in firstIdx until band.linearSegs.size) {
            val seg = band.linearSegs[i]
            if (seg.x0 > visMaxXDp) break
            val sx0 = dp(seg.x0)
            val sx1 = dp(seg.x1)
            val sw = max(0f, sx1 - sx0)
            if (sw <= 0.4f) continue

            if (seg.collapsed) {
                drawRect(
                    color = palette.linearCollapsedBg,
                    topLeft = Offset(sx0, y),
                    size = Size(sw, h)
                )
                if (sw >= dp(14f)) {
                    val mark = res.collapsedMarkLayout
                    drawText(
                        textLayoutResult = mark,
                        topLeft = Offset(
                            sx0 + (sw - mark.size.width) * 0.5f,
                            y + (h - mark.size.height) * 0.5f
                        )
                    )
                }
            } else if (seg.hasActiveContent) {
                drawRect(
                    color = palette.linearActiveFill,
                    topLeft = Offset(sx0, y),
                    size = Size(sw, h)
                )
            }
        }

        if (selectedTimes != null) {
            val (t0, t1) = selectedTimes
            if (t1 >= band.startT && t0 <= band.endT) {
                val lx0Dp = band.linearXForTime(max(t0, band.startT))
                val lx1Dp = band.linearXForTime(min(t1, band.endT))
                if (lx1Dp >= visMinXDp && lx0Dp <= visMaxXDp) {
                    val lx0 = dp(lx0Dp)
                    val lx1 = dp(lx1Dp)
                    val lw = max(dp(2.5f), lx1 - lx0)
                    drawRect(
                        color = palette.selectionAccent.copy(alpha = 0.78f),
                        topLeft = Offset(lx0, y),
                        size = Size(lw, h)
                    )
                }
            }
        }
    }

    drawRoundRect(
        color = palette.rule.copy(alpha = 0.72f),
        topLeft = Offset(x, y),
        size = Size(w, h),
        cornerRadius = radius,
        style = res.strokeRule06
    )
}

private fun DrawScope.drawElasticMappingBridge(
    band: BandLayout,
    palette: TextGridScorePalette,
    selectedTimes: Pair<Double, Double>?,
    res: CachedScoreDrawResources,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val topY = dp(band.neckTopY) + dp(0.5f)
    val botY = dp(band.neckBottomY)
    val midY = (topY + botY) * 0.5f
    if (botY <= topY + 1f) return

    val avgSpacing = if (band.spineCols.size > 1) {
        band.bandContentWidth / (band.spineCols.size - 1)
    } else 99f
    val dense = avgSpacing < 18f

    val canDirectIndex = band.linearSegs.size == band.spineCols.size - 1 && band.linearSegs.isNotEmpty()
    fun linearDpAt(idx: Int): Float = if (canDirectIndex) {
        if (idx < band.linearSegs.size) band.linearSegs[idx].x0 else band.linearSegs.last().x1
    } else {
        band.linearXForTime(band.spineCols[idx].time)
    }

    val startIdx = if (visMinXDp.isFinite() && band.spineCols.isNotEmpty()) {
        var lo = 0
        var hi = band.spineCols.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val maxEnd = max(linearDpAt(mid), band.spineCols[mid].x)
            if (maxEnd < visMinXDp) lo = mid + 1 else hi = mid
        }
        lo
    } else 0

    val path = res.scratchPath
    for (idx in startIdx until band.spineCols.size) {
        val col = band.spineCols[idx]
        val linDp = linearDpAt(idx)
        val elDp = col.x
        if (min(linDp, elDp) > visMaxXDp) break

        val linX = dp(linDp)
        val elX = dp(elDp)
        val isEndpoint = idx == 0 || idx == band.spineCols.lastIndex
        val isMajor = isEndpoint || col.usage >= 2

        if (dense && !isMajor) {
            drawLine(
                color = palette.bridgeMinor.copy(alpha = 0.65f),
                start = Offset(linX, topY),
                end = Offset(linX, topY + dp(2.5f)),
                strokeWidth = dp(0.75f)
            )
            drawLine(
                color = palette.bridgeMinor.copy(alpha = 0.65f),
                start = Offset(elX, botY - dp(2.5f)),
                end = Offset(elX, botY),
                strokeWidth = dp(0.75f)
            )
        } else {
            path.reset()
            path.moveTo(linX, topY)
            path.cubicTo(linX, midY, elX, midY, elX, botY)
            drawPath(
                path = path,
                color = if (isMajor) palette.bridgeMajor else palette.bridgeMinor,
                style = if (isEndpoint) res.strokeBridge09 else res.strokeBridge07
            )
        }
    }

    if (selectedTimes != null) {
        val (t0, t1) = selectedTimes
        for (t in listOf(t0, t1)) {
            if (t >= band.startT && t <= band.endT) {
                val linDp = band.linearXForTime(t)
                val elDp = band.elasticXForTime(t)
                if (max(linDp, elDp) >= visMinXDp && min(linDp, elDp) <= visMaxXDp) {
                    val linX = dp(linDp)
                    val elX = dp(elDp)
                    path.reset()
                    path.moveTo(linX, topY)
                    path.cubicTo(linX, midY, elX, midY, elX, botY)
                    drawPath(
                        path = path,
                        color = palette.selectionAccent.copy(alpha = 0.72f),
                        style = res.strokeBridge11
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawHorizontalTimeTicks(
    band: BandLayout,
    palette: TextGridScorePalette,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val tickY = dp(band.tickTopY)
    val tiersTopPx = dp(band.tiersTopY)
    val tickMarkBot = tiersTopPx - dp(1f)
    val tickMarkTop = tickMarkBot - dp(3f)

    val startMarkIdx = firstSpineColAtOrAfterX(band.spineCols, visMinXDp)
    for (idx in startMarkIdx until band.spineCols.size) {
        val col = band.spineCols[idx]
        if (col.x > visMaxXDp) break
        val xPx = dp(col.x)
        drawLine(
            color = if (col.labelVisible) palette.border.copy(alpha = 0.55f) else palette.rule.copy(alpha = 0.45f),
            start = Offset(xPx, tickMarkTop),
            end = Offset(xPx, tickMarkBot),
            strokeWidth = dp(if (col.labelVisible) 0.85f else 0.6f)
        )
    }

    val labelMinX = if (visMinXDp.isFinite()) visMinXDp - 120f else Float.NEGATIVE_INFINITY
    val labelMaxX = if (visMaxXDp.isFinite()) visMaxXDp + 120f else Float.POSITIVE_INFINITY
    val startLabelIdx = firstSpineColAtOrAfterX(band.spineCols, labelMinX)

    var prevLabel: String? = null
    if (startLabelIdx > 0) {
        for (back in (startLabelIdx - 1) downTo 0) {
            val prevCol = band.spineCols[back]
            if (prevCol.labelVisible && prevCol.label.isNotEmpty()) {
                prevLabel = prevCol.label
                break
            }
        }
    }
    for (idx in startLabelIdx until band.spineCols.size) {
        val col = band.spineCols[idx]
        if (col.x > labelMaxX) break
        if (!col.labelVisible || col.label.isEmpty()) continue
        if (col.labelLeftX + col.labelWidth >= visMinXDp && col.labelLeftX <= visMaxXDp) {
            drawDimmedTickText(
                label = col.label,
                prevLabel = prevLabel,
                leftPx = dp(col.labelLeftX),
                topPx = tickY + dp(1f),
                styles = styles,
                textMeasurer = textMeasurer
            )
        }
        prevLabel = col.label
    }

    val startIsoIdx = firstIsoTickAtOrAfterX(band.isolatedPointTicks, labelMinX)
    for (idx in startIsoIdx until band.isolatedPointTicks.size) {
        val iso = band.isolatedPointTicks[idx]
        if (iso.x > labelMaxX) break
        if (!iso.labelVisible || iso.label.isEmpty()) continue
        if (iso.labelLeftX + iso.labelWidth < visMinXDp || iso.labelLeftX > visMaxXDp) continue
        val resText = textMeasurer.measure(AnnotatedString(iso.label), styles.tickFaintPrefix, maxLines = 1)
        drawText(
            textLayoutResult = resText,
            topLeft = Offset(dp(iso.labelLeftX), tickY + dp(1f))
        )
    }
}

private fun DrawScope.drawDimmedTickText(
    label: String,
    prevLabel: String?,
    leftPx: Float,
    topPx: Float,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer
) {
    var commonLen = 0
    if (prevLabel != null && label.contains('.') && prevLabel.contains('.')) {
        val maxCmp = min(label.length, prevLabel.length)
        while (commonLen < maxCmp && label[commonLen] == prevLabel[commonLen]) {
            commonLen++
        }
        val dotIdx = label.indexOf('.')
        if (commonLen <= dotIdx || commonLen >= label.length) {
            commonLen = 0
        }
    }

    if (commonLen > 0) {
        val prefix = label.substring(0, commonLen)
        val suffix = label.substring(commonLen)
        val prefixRes = textMeasurer.measure(AnnotatedString(prefix), styles.tickFaintPrefix, maxLines = 1)
        val suffixRes = textMeasurer.measure(AnnotatedString(suffix), styles.tickLabel, maxLines = 1)
        drawText(prefixRes, topLeft = Offset(leftPx, topPx))
        drawText(suffixRes, topLeft = Offset(leftPx + prefixRes.size.width, topPx))
    } else {
        val resText = textMeasurer.measure(AnnotatedString(label), styles.tickLabel, maxLines = 1)
        drawText(resText, topLeft = Offset(leftPx, topPx))
    }
}

private fun DrawScope.drawTierGutterHeader(
    tl: TierLayout,
    band: BandLayout,
    padX: Float,
    isTiny: Boolean,
    fontScale: Float,
    accent: Color,
    isSelectedTier: Boolean,
    palette: TextGridScorePalette,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    widthMeasurer: TextWidthMeasurer,
    res: CachedScoreDrawResources
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val leftPx = dp(padX + 4f)
    val rightLimitPx = dp(band.originX - 8f)
    val midYPx = dp(tl.midY)

    val barTop = dp(tl.y + 4f)
    val barBot = dp(tl.y + tl.height - 4f)
    if (barBot > barTop + 2f) {
        drawLine(
            color = if (isSelectedTier) palette.selectionAccent else accent.copy(alpha = 0.52f),
            start = Offset(dp(padX + 1.5f), barTop),
            end = Offset(dp(padX + 1.5f), barBot),
            strokeWidth = dp(if (isSelectedTier) 2.2f else 1.6f),
            cap = StrokeCap.Round
        )
    }

    val numText = "${tl.displayNumber}"
    val numRes = textMeasurer.measure(
        AnnotatedString(numText),
        styles.tierIndex.copy(color = if (isSelectedTier) palette.selectionAccent else palette.faint),
        maxLines = 1
    )
    drawText(
        textLayoutResult = numRes,
        topLeft = Offset(leftPx + dp(2f), midYPx - numRes.size.height * 0.5f)
    )

    val showFullName = !(isTiny && band.bandIndex > 0)
    if (!showFullName) {
        val iconX = leftPx + numRes.size.width + dp(6f)
        if (tl.tier is TextGridTier.TextTier) {
            val d = dp(3f)
            val diamond = res.scratchPath
            diamond.reset()
            diamond.moveTo(iconX, midYPx - d)
            diamond.lineTo(iconX + d, midYPx)
            diamond.lineTo(iconX, midYPx + d)
            diamond.lineTo(iconX - d, midYPx)
            diamond.close()
            drawPath(diamond, color = accent.copy(alpha = 0.7f))
        } else {
            drawRect(
                color = accent.copy(alpha = 0.45f),
                topLeft = Offset(iconX - dp(3f), midYPx - dp(2.5f)),
                size = Size(dp(7f), dp(5f)),
                style = res.strokeIcon09
            )
        }
        return
    }

    val nameStartPx = leftPx + numRes.size.width + dp(6f)
    val availDp = TextGridSafeMath.safeAtLeast((rightLimitPx - nameStartPx) / density, 16f)
    val rawName = tl.tier.name.ifEmpty { "∅" }
    val displayName = TextGridRichText.truncateMiddleEllipsis(
        name = rawName,
        maxWidthPx = availDp,
        measurer = widthMeasurer,
        role = ScoreFontRole.TIER_NAME,
        fontScale = fontScale
    )
    val nameStyle = styles.tierName.copy(
        color = if (isSelectedTier) palette.selectionAccent else palette.muted,
        fontWeight = if (isSelectedTier) FontWeight.SemiBold else FontWeight.Medium
    )
    val nameRes = textMeasurer.measure(AnnotatedString(displayName), nameStyle, maxLines = 1)
    clipRect(left = nameStartPx, top = dp(tl.y), right = rightLimitPx + dp(2f), bottom = dp(tl.y + tl.height)) {
        drawText(
            textLayoutResult = nameRes,
            topLeft = Offset(nameStartPx, midYPx - nameRes.size.height * 0.5f)
        )
    }
}

private fun DrawScope.drawRichTextBlock(
    rich: RichTextLayout,
    centerXPx: Float,
    topYPx: Float,
    baseTextStyle: TextStyle,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val effectiveGlossLines = if (rich.glossLines.isNotEmpty()) rich.glossLines else listOfNotNull(rich.gloss)
    val glossLineHPx = dp(
        if (rich.glossLineHeight > 0f) rich.glossLineHeight else if (rich.glossIsRaw) 14f else 15f
    )
    val glossGapPx = dp(
        if (rich.glossGap > 0f) rich.glossGap else if (rich.glossIsRaw) 2f else 3f
    )
    val lineHPx = dp(rich.lineHeight)
    var curTop = topYPx

    // IPA gloss rendered above raw main text (edit / raw-primary modes)
    if (effectiveGlossLines.isNotEmpty() && !rich.glossIsRaw) {
        for (gl in effectiveGlossLines) {
            val glossRes = textMeasurer.measure(AnnotatedString(gl), styles.glossIpa, maxLines = 1)
            drawText(
                textLayoutResult = glossRes,
                topLeft = Offset(
                    centerXPx - glossRes.size.width * 0.5f,
                    curTop + (glossLineHPx - glossRes.size.height) * 0.5f
                )
            )
            curTop += glossLineHPx
        }
        curTop += glossGapPx
    }

    // Main rich-text lines with semantic token styling
    for (line in rich.lines) {
        val lineWPx = dp(line.width)
        var curX = centerXPx - lineWPx * 0.5f
        for (tok in line.tokens) {
            val tokStyle = when (tok.kind) {
                RichTokenKind.TEXT -> baseTextStyle
                RichTokenKind.CTRL -> styles.ctrlTag
                else -> styles.metaSymbol
            }
            val resText = textMeasurer.measure(AnnotatedString(tok.str), tokStyle, maxLines = 1)
            val textY = curTop + (lineHPx - resText.size.height) * 0.5f
            drawText(resText, topLeft = Offset(curX, textY))
            curX += resText.size.width + if (tok.kind == RichTokenKind.TEXT) 0f else dp(1.5f)
        }
        curTop += lineHPx
    }

    // Raw Praat trigraph gloss rendered below decoded IPA main text (read / dual modes)
    if (effectiveGlossLines.isNotEmpty() && rich.glossIsRaw) {
        curTop += glossGapPx
        for (gl in effectiveGlossLines) {
            val glossRes = textMeasurer.measure(AnnotatedString(gl), styles.glossRaw, maxLines = 1)
            drawText(
                textLayoutResult = glossRes,
                topLeft = Offset(
                    centerXPx - glossRes.size.width * 0.5f,
                    curTop + (glossLineHPx - glossRes.size.height) * 0.5f
                )
            )
            curTop += glossLineHPx
        }
    }
}

private fun DrawScope.drawTierDomainBrackets(
    doc: TextGridDocument,
    tl: TierLayout,
    band: BandLayout,
    domStart: Double,
    domEnd: Double,
    palette: TextGridScorePalette,
    res: CachedScoreDrawResources,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density
    val tier = tl.tier
    val tierHasValidSpanInBand = domEnd > domStart + 1e-12
    val isZeroSpanTier = tier.xmin.isFinite() && tier.xmax.isFinite() && abs(tier.xmax - tier.xmin) <= 1e-12

    val showStartBracket = tier.xmin.isFinite() &&
        doc.xmin.isFinite() &&
        abs(tier.xmin - doc.xmin) > 1e-12 &&
        ((tierHasValidSpanInBand && tier.xmin >= band.startT && tier.xmin < band.endT) ||
            (isZeroSpanTier && (if (band.bandIndex == 0) tier.xmin >= band.startT else tier.xmin > band.startT) && tier.xmin <= band.endT))

    val showEndBracket = tier.xmax.isFinite() &&
        doc.xmax.isFinite() &&
        abs(tier.xmax - doc.xmax) > 1e-12 &&
        ((tierHasValidSpanInBand && tier.xmax > band.startT && tier.xmax <= band.endT) ||
            (isZeroSpanTier && (if (band.bandIndex == 0) tier.xmax >= band.startT else tier.xmax > band.startT) && tier.xmax <= band.endT))

    val bracketColor = if (palette.isBw) palette.ink else palette.gapStroke
    val yTop = dp(tl.y)
    val yBot = dp(tl.y + tl.height)
    val arm = dp(5f)
    val path = res.scratchPath

    if (showStartBracket) {
        val cxDp = band.elasticXForTime(tier.xmin)
        if (cxDp + 6f >= visMinXDp && cxDp - 6f <= visMaxXDp) {
            val cx = dp(cxDp)
            path.reset()
            path.moveTo(cx + arm, yTop)
            path.lineTo(cx, yTop)
            path.lineTo(cx, yBot)
            path.lineTo(cx + arm, yBot)
            drawPath(path = path, color = bracketColor, style = res.strokeBracket20)
        }
    }
    if (showEndBracket) {
        val cxDp = band.elasticXForTime(tier.xmax)
        if (cxDp + 6f >= visMinXDp && cxDp - 6f <= visMaxXDp) {
            val cx = dp(cxDp)
            path.reset()
            path.moveTo(cx - arm, yTop)
            path.lineTo(cx, yTop)
            path.lineTo(cx, yBot)
            path.lineTo(cx - arm, yBot)
            drawPath(path = path, color = bracketColor, style = res.strokeBracket20)
        }
    }
}

private fun firstAnomalySpanAfter(spans: List<com.example.textgrid.layout.AnomalySpan>, startT: Double): Int {
    var lo = 0
    var hi = spans.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (spans[mid].xmax <= startT) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun DrawScope.drawIntervalTier(
    tl: TierLayout,
    band: BandLayout,
    layout: ScoreLayout,
    bandCollapsedCols: IntArray,
    accent: Color,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    res: CachedScoreDrawResources,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density
    val meta = tl.meta as TierLayoutMeta.IntervalMeta
    val isLinearMode = layout.scaleMode == TextGridScaleMode.LINEAR

    val bandRightDp = band.originX + band.bandContentWidth
    val bgLeftDp = if (visMinXDp.isFinite()) max(band.originX, visMinXDp) else band.originX
    val bgRightDp = if (visMaxXDp.isFinite()) min(bandRightDp, visMaxXDp) else bandRightDp
    val tierTopPx = dp(tl.y)
    val tierHPx = dp(tl.height)

    if (bgRightDp > bgLeftDp) {
        drawRoundRect(
            color = palette.emptyCell,
            topLeft = Offset(dp(bgLeftDp), tierTopPx),
            size = Size(dp(bgRightDp - bgLeftDp), tierHPx),
            cornerRadius = CornerRadius(dp(4f), dp(4f))
        )
    }

    var gapIdx = firstAnomalySpanAfter(meta.gaps, band.startT)
    while (gapIdx < meta.gaps.size) {
        val gap = meta.gaps[gapIdx++]
        if (gap.xmin >= band.endT) break
        val gx0Dp = band.elasticXForTime(max(gap.xmin, band.startT))
        val gx1Dp = band.elasticXForTime(min(gap.xmax, band.endT))
        if (gx1Dp < visMinXDp) continue
        if (gx0Dp > visMaxXDp) break
        val gx0 = dp(gx0Dp)
        val gx1 = dp(gx1Dp)
        val gw = gx1 - gx0
        if (gw > dp(1f)) {
            drawRect(color = palette.gapBg, topLeft = Offset(gx0, tierTopPx), size = Size(gw, tierHPx))
            drawRect(
                color = palette.gapStroke,
                topLeft = Offset(gx0, tierTopPx),
                size = Size(gw, tierHPx),
                style = res.strokeGap085
            )
        }
    }

    val canDirectSpine = band.spineCols.size == band.endIdx - band.startIdx + 1
    val startIvIdx = if (meta.laneCount <= 1 && visMinXDp.isFinite()) {
        firstVisibleIntervalAtOrAfterX(tl.visibleIntervals, visMinXDp)
    } else 0
    val path = res.scratchPath

    for (ivIdx in startIvIdx until tl.visibleIntervals.size) {
        val viv = tl.visibleIntervals[ivIdx]
        if (viv.x0 > visMaxXDp) {
            if (meta.laneCount <= 1) break else continue
        }
        if (viv.x1 < visMinXDp) continue

        val laneY = tl.y + (tl.laneOffsets.getOrNull(viv.positioned.lane) ?: 0f)
        val laneH = tl.laneHeights.getOrNull(viv.positioned.lane) ?: tl.height
        val x0 = dp(viv.x0)
        val x1 = dp(viv.x1)
        val y0 = dp(laneY)
        val w = max(dp(1.5f), dp(viv.width))
        val h = dp(laneH)
        val isEmpty = viv.positioned.interval.text.isEmpty()
        val isSelected = selection is TextGridSelection.Interval &&
            selection.tierIndex == tl.tierIndex &&
            selection.itemIndex == viv.positioned.origIndex

        val fillColor = when {
            isSelected -> palette.selectionFill
            isEmpty -> palette.emptyCell
            else -> palette.cellFill
        }

        drawRect(color = fillColor, topLeft = Offset(x0, y0), size = Size(w, h))

        if (!isEmpty && !isSelected) {
            drawLine(
                color = accent.copy(alpha = if (palette.isBw) 0.18f else 0.30f),
                start = Offset(x0 + dp(0.5f), y0 + dp(0.8f)),
                end = Offset(x0 + w - dp(0.5f), y0 + dp(0.8f)),
                strokeWidth = dp(1.4f)
            )
        }

        val borderStrokeColor = if (isSelected) {
            palette.selectionAccent
        } else {
            palette.border.copy(alpha = if (isEmpty) 0.45f else 0.72f)
        }
        val borderStrokeW = dp(if (isSelected) 1.5f else 0.8f)

        // Top & bottom borders always drawn
        drawLine(borderStrokeColor, Offset(x0, y0), Offset(x0 + w, y0), strokeWidth = borderStrokeW)
        drawLine(borderStrokeColor, Offset(x0, y0 + h), Offset(x0 + w, y0 + h), strokeWidth = borderStrokeW)

        // Collapsed silence `//` cues inside empty intervals (O(log K + K_iv))
        if (isEmpty && bandCollapsedCols.isNotEmpty()) {
            val iv = viv.positioned.interval
            var lo = 0
            var hi = bandCollapsedCols.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (layout.spineT[bandCollapsedCols[mid]] < iv.xmin) lo = mid + 1 else hi = mid
            }
            var k = lo
            while (k < bandCollapsedCols.size) {
                val c = bandCollapsedCols[k++]
                val ct0 = layout.spineT[c]
                val ct1 = layout.spineT[c + 1]
                if (ct1 > iv.xmax) break
                val localIdx = c - band.startIdx
                val cx0 = if (canDirectSpine) band.spineCols[localIdx].x else band.elasticXForTime(ct0)
                val cx1 = if (canDirectSpine) band.spineCols[localIdx + 1].x else band.elasticXForTime(ct1)
                if (cx1 < visMinXDp) continue
                if (cx0 > visMaxXDp) break
                val mx = dp((cx0 + cx1) * 0.5f)
                val my = y0 + h * 0.5f
                drawLine(
                    color = palette.muted.copy(alpha = 0.72f),
                    start = Offset(mx - dp(4f), my + dp(4.5f)),
                    end = Offset(mx - dp(0.5f), my - dp(4.5f)),
                    strokeWidth = dp(1f)
                )
                drawLine(
                    color = palette.muted.copy(alpha = 0.72f),
                    start = Offset(mx + dp(1.5f), my + dp(4.5f)),
                    end = Offset(mx + dp(5f), my - dp(4.5f)),
                    strokeWidth = dp(1f)
                )
            }
        }

        // Left vertical edge or cross-band continuation arrow + precomputed ghost ellipsis
        if (!viv.clippedLeft) {
            drawLine(borderStrokeColor, Offset(x0, y0), Offset(x0, y0 + h), strokeWidth = borderStrokeW)
        } else {
            val tieY = y0 + h * 0.5f
            path.reset()
            path.moveTo(x0, tieY - dp(3.5f))
            path.lineTo(x0 + dp(5f), tieY)
            path.lineTo(x0, tieY + dp(3.5f))
            path.close()
            drawPath(path, color = palette.muted)

            var renderedGhost = false
            val ghostStr = viv.continuationGhostText
            if (!isEmpty && viv.width >= 34f && ghostStr != null) {
                val availGhostDp = viv.width - (if (viv.clippedRight) 22f else 16f)
                val ghostRes = textMeasurer.measure(AnnotatedString(ghostStr), styles.continuationGhost, maxLines = 1)
                val ghostLeftPx = x0 + dp(8.5f)
                val clipR = min(x1 - dp(4f), ghostLeftPx + dp(availGhostDp + 2f))
                if (clipR > ghostLeftPx) {
                    clipRect(left = ghostLeftPx, top = y0 + dp(1f), right = clipR, bottom = y0 + h - dp(1f)) {
                        drawText(
                            textLayoutResult = ghostRes,
                            topLeft = Offset(ghostLeftPx, tieY - ghostRes.size.height * 0.5f)
                        )
                    }
                }
                val railStart = ghostLeftPx + ghostRes.size.width + dp(6f)
                val railEnd = x1 - dp(if (viv.clippedRight) 9f else 6f)
                if (railEnd - railStart >= dp(10f)) {
                    drawLine(
                        color = palette.rule,
                        start = Offset(railStart, tieY),
                        end = Offset(railEnd, tieY),
                        strokeWidth = dp(0.85f),
                        pathEffect = res.railDashEffect
                    )
                }
                renderedGhost = true
            }
            if (!renderedGhost && w > dp(10f)) {
                drawLine(
                    color = palette.faint,
                    start = Offset(x0 + dp(2f), tieY - dp(1.5f)),
                    end = Offset(x1 - dp(6f), tieY - dp(1.5f)),
                    strokeWidth = dp(0.85f)
                )
                drawLine(
                    color = palette.faint,
                    start = Offset(x0 + dp(2f), tieY + dp(1.5f)),
                    end = Offset(x1 - dp(6f), tieY + dp(1.5f)),
                    strokeWidth = dp(0.85f)
                )
            }
        }

        // Right vertical edge or cross-band continuation arrow
        if (!viv.clippedRight) {
            drawLine(borderStrokeColor, Offset(x0 + w, y0), Offset(x0 + w, y0 + h), strokeWidth = borderStrokeW)
        } else {
            val tieY = y0 + h * 0.5f
            path.reset()
            path.moveTo(x0 + w - dp(5f), tieY - dp(3.5f))
            path.lineTo(x0 + w, tieY)
            path.lineTo(x0 + w - dp(5f), tieY + dp(3.5f))
            path.close()
            drawPath(path, color = palette.muted)
        }

        val rich = viv.rich
        if (rich != null && w >= dp(6f)) {
            val placement = DualScaleLayoutEngine.computeIntervalTextPlacement(viv, tl.visibleZeros, isLinearMode)
            val clipLeftPx = dp(viv.x0 + max(1f, placement.leftInset + placement.padL - 0.5f))
            val clipRightPx = min(x0 + w - dp(1f), clipLeftPx + dp(placement.innerAvailW + 1f))
            if (clipRightPx > clipLeftPx + 0.5f) {
                val centerXPx = dp(placement.textCenterX)
                val centerYPx = y0 + h * 0.5f
                val totalTextHPx = dp(rich.height)
                val unscaledTopPx = centerYPx - totalTextHPx * 0.5f

                clipRect(left = clipLeftPx, top = y0 + dp(1f), right = clipRightPx, bottom = y0 + h - dp(1f)) {
                    if (placement.fitScale < 0.999f) {
                        scale(
                            scaleX = placement.fitScale,
                            scaleY = placement.fitScale,
                            pivot = Offset(centerXPx, centerYPx)
                        ) {
                            drawRichTextBlock(
                                rich = rich,
                                centerXPx = centerXPx,
                                topYPx = unscaledTopPx,
                                baseTextStyle = styles.intervalText,
                                styles = styles,
                                textMeasurer = textMeasurer
                            )
                        }
                    } else {
                        drawRichTextBlock(
                            rich = rich,
                            centerXPx = centerXPx,
                            topYPx = unscaledTopPx,
                            baseTextStyle = styles.intervalText,
                            styles = styles,
                            textMeasurer = textMeasurer
                        )
                    }
                }
            }
        }
    }

    var ovIdx = firstAnomalySpanAfter(meta.overlaps, band.startT)
    while (ovIdx < meta.overlaps.size) {
        val ov = meta.overlaps[ovIdx++]
        if (ov.xmin >= band.endT) break
        val ox0Dp = band.elasticXForTime(max(ov.xmin, band.startT))
        val ox1Dp = band.elasticXForTime(min(ov.xmax, band.endT))
        if (ox1Dp < visMinXDp) continue
        if (ox0Dp > visMaxXDp) break
        val ox0 = dp(ox0Dp)
        val ox1 = dp(ox1Dp)
        if (ox1 > ox0 + dp(1f)) {
            drawLine(
                color = palette.overlapStroke,
                start = Offset(ox0, tierTopPx + dp(1.5f)),
                end = Offset(ox1, tierTopPx + dp(1.5f)),
                strokeWidth = dp(2f)
            )
        }
    }

    // Zero-duration interval vertical diamonds & badges (binary-search culled)
    val zMinX = if (visMinXDp.isFinite()) visMinXDp - 120f else Float.NEGATIVE_INFINITY
    val zMaxX = if (visMaxXDp.isFinite()) visMaxXDp + 120f else Float.POSITIVE_INFINITY
    val startZIdx = firstVisibleZeroAtOrAfterX(tl.visibleZeros, zMinX)
    for (zIdx in startZIdx until tl.visibleZeros.size) {
        val vz = tl.visibleZeros[zIdx]
        if (vz.x > zMaxX) break
        val zx = dp(vz.x)
        val zy = dp(tl.midY)
        val tierBotPx = dp(tl.y + tl.height)
        val dxDiamond = dp(5f)
        path.reset()
        path.moveTo(zx, tierTopPx)
        path.lineTo(zx + dxDiamond, zy)
        path.lineTo(zx, tierBotPx)
        path.lineTo(zx - dxDiamond, zy)
        path.close()
        val isZeroSelected = selection is TextGridSelection.Interval &&
            selection.tierIndex == tl.tierIndex &&
            selection.itemIndex == vz.positioned.origIndex
        val zeroStrokeColor = if (isZeroSelected) palette.selectionAccent else palette.gapStroke
        val zeroBadgeBg = if (isZeroSelected) palette.selectionFill else palette.zeroBg

        drawPath(path, color = if (isZeroSelected) palette.selectionFill else palette.cellFill)
        drawPath(path, color = zeroStrokeColor, style = res.strokeZero125)

        val zRich = vz.rich
        if (zRich != null) {
            val bwDp = zRich.width + 8f
            val bhDp = zRich.height + 4f
            val maxBxDp = max(band.originX, bandRightDp - bwDp)
            val bxDp = TextGridSafeMath.safeCoerceIn(vz.x - bwDp * 0.5f, band.originX, maxBxDp, band.originX)
            val bxPx = dp(bxDp)
            val bwPx = dp(bwDp)
            val bhPx = dp(bhDp)
            val byPx = zy - bhPx * 0.5f

            drawRoundRect(
                color = zeroBadgeBg,
                topLeft = Offset(bxPx, byPx),
                size = Size(bwPx, bhPx),
                cornerRadius = CornerRadius(dp(2.5f), dp(2.5f))
            )
            drawRoundRect(
                color = zeroStrokeColor,
                topLeft = Offset(bxPx, byPx),
                size = Size(bwPx, bhPx),
                cornerRadius = CornerRadius(dp(2.5f), dp(2.5f)),
                style = res.strokeZero095
            )
            clipRect(left = bxPx + dp(2f), top = byPx + dp(1f), right = bxPx + bwPx - dp(2f), bottom = byPx + bhPx - dp(1f)) {
                drawRichTextBlock(
                    rich = zRich,
                    centerXPx = bxPx + bwPx * 0.5f,
                    topYPx = zy - dp(zRich.height) * 0.5f,
                    baseTextStyle = styles.pointText,
                    styles = styles,
                    textMeasurer = textMeasurer
                )
            }
        }
    }
}

private fun DrawScope.drawTextTier(
    tl: TierLayout,
    domStartXDp: Float,
    domEndXDp: Float,
    accent: Color,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    res: CachedScoreDrawResources,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val wy = dp(tl.wireY ?: tl.midY)
    val tier = tl.tier

    val wireL = max(domStartXDp, visMinXDp)
    val wireR = min(domEndXDp, visMaxXDp)
    if (wireR > wireL) {
        drawLine(
            color = palette.wire.copy(alpha = 0.55f),
            start = Offset(dp(wireL), wy),
            end = Offset(dp(wireR), wy),
            strokeWidth = dp(1f)
        )
    }

    val ptMinX = if (visMinXDp.isFinite()) visMinXDp - 200f else Float.NEGATIVE_INFINITY
    val ptMaxX = if (visMaxXDp.isFinite()) visMaxXDp + 200f else Float.POSITIVE_INFINITY
    val startPtIdx = firstVisiblePointAtOrAfterX(tl.visiblePoints, ptMinX)
    var endPtIdx = startPtIdx
    while (endPtIdx < tl.visiblePoints.size && tl.visiblePoints[endPtIdx].x <= ptMaxX) {
        endPtIdx++
    }
    if (startPtIdx >= endPtIdx) return

    var maxLevel = -1
    for (i in startPtIdx until endPtIdx) {
        val lv = tl.visiblePoints[i].level
        if (lv > maxLevel) maxLevel = lv
    }

    val path = res.scratchPath
    val d = dp(3.8f)

    // Draw from highest stacked level down to -1 without allocating a sorted copy of visiblePoints
    for (targetLevel in maxLevel downTo -1) {
        for (i in startPtIdx until endPtIdx) {
            val vp = tl.visiblePoints[i]
            if (vp.level != targetLevel) continue
            val px = dp(vp.x)
            val ptNum = vp.positioned.point.number
            val isOob = (tier.xmin.isFinite() && ptNum < tier.xmin) ||
                (tier.xmax.isFinite() && ptNum > tier.xmax)
            val isSelected = selection is TextGridSelection.Point &&
                selection.tierIndex == tl.tierIndex &&
                selection.itemIndex == vp.positioned.origIndex
            val strokeColor = when {
                isSelected -> palette.selectionAccent
                isOob -> palette.gapStroke
                else -> accent.copy(alpha = 0.85f)
            }

            if (vp.rich != null && vp.level >= 0) {
                val boxTop = dp(tl.y + (tl.levelOffsetsY.getOrNull(vp.level) ?: 22f))
                val boxLeft = dp(vp.boxX)
                val boxW = dp(vp.boxWidth)
                val boxH = dp(vp.boxHeight)
                val stemTargetPx = dp(vp.stemTargetX)

                drawLine(
                    color = when {
                        isSelected -> palette.selectionAccent
                        isOob -> palette.gapStroke
                        else -> palette.rule
                    },
                    start = Offset(px, wy + dp(3.5f)),
                    end = Offset(stemTargetPx, boxTop),
                    strokeWidth = dp(0.95f)
                )
                drawRoundRect(
                    color = if (isSelected) palette.selectionFill else palette.cellFill,
                    topLeft = Offset(boxLeft, boxTop),
                    size = Size(boxW, boxH),
                    cornerRadius = CornerRadius(dp(4f), dp(4f))
                )
                drawRoundRect(
                    color = when {
                        isSelected -> palette.selectionAccent
                        isOob -> palette.gapStroke
                        else -> palette.border.copy(alpha = 0.72f)
                    },
                    topLeft = Offset(boxLeft, boxTop),
                    size = Size(boxW, boxH),
                    cornerRadius = CornerRadius(dp(4f), dp(4f)),
                    style = if (isSelected) res.strokePt13 else res.strokePt08
                )

                clipRect(left = boxLeft + dp(2f), top = boxTop + dp(1f), right = boxLeft + boxW - dp(2f), bottom = boxTop + boxH - dp(1f)) {
                    drawRichTextBlock(
                        rich = vp.rich,
                        centerXPx = boxLeft + boxW * 0.5f,
                        topYPx = boxTop + (boxH - dp(vp.rich.height)) * 0.5f,
                        baseTextStyle = styles.pointText,
                        styles = styles,
                        textMeasurer = textMeasurer
                    )
                }
            }

            path.reset()
            path.moveTo(px, wy - d)
            path.lineTo(px + d, wy)
            path.lineTo(px, wy + d)
            path.lineTo(px - d, wy)
            path.close()
            drawPath(path, color = if (vp.rich == null) palette.cellFill else strokeColor)
            drawPath(path, color = strokeColor, style = res.strokePt10)
        }
    }
}

private fun DrawScope.drawPlayheadOverlay(
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    playheadTimeSec: Double?,
    activePlayRange: TimeRange?,
    bridgePath: Path,
    visMinXDp: Float,
    visMaxXDp: Float
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    for (band in layout.bands) {
        if (activePlayRange != null && activePlayRange.isValid) {
            if (activePlayRange.end >= band.startT && activePlayRange.start <= band.endT) {
                val rStart = max(activePlayRange.start, band.startT)
                val rEnd = min(activePlayRange.end, band.endT)
                val ex0Dp = max(band.elasticXForTime(rStart), visMinXDp)
                val ex1Dp = min(band.elasticXForTime(rEnd), visMaxXDp)
                val ex0 = dp(ex0Dp)
                val ex1 = dp(ex1Dp)
                if (ex1 > ex0 + 1f) {
                    drawRect(
                        color = palette.playRangeFill,
                        topLeft = Offset(ex0, dp(band.tiersTopY)),
                        size = Size(ex1 - ex0, dp(band.tiersBottomY - band.tiersTopY))
                    )
                }
            }
        }

        if (playheadTimeSec != null && playheadTimeSec.isFinite() &&
            playheadTimeSec >= band.startT - 1e-6 && playheadTimeSec <= band.endT + 1e-6
        ) {
            val linDp = band.linearXForTime(playheadTimeSec)
            val elDp = band.elasticXForTime(playheadTimeSec)
            if (max(linDp, elDp) < visMinXDp || min(linDp, elDp) > visMaxXDp) continue

            val linX = dp(linDp)
            val elX = dp(elDp)
            val linCenterY = dp(band.linearY + band.linearHeight * 0.5f)
            val neckTop = dp(band.neckTopY)
            val neckBot = dp(band.neckBottomY)
            val tiersBot = dp(band.tiersBottomY)

            drawLine(
                color = palette.playheadColor,
                start = Offset(elX, neckBot),
                end = Offset(elX, tiersBot),
                strokeWidth = dp(1.5f),
                cap = StrokeCap.Round
            )

            if (neckBot > neckTop + 1f) {
                val midY = (neckTop + neckBot) * 0.5f
                bridgePath.reset()
                bridgePath.moveTo(linX, neckTop)
                bridgePath.cubicTo(linX, midY, elX, midY, elX, neckBot)
                drawPath(
                    path = bridgePath,
                    color = palette.playheadColor.copy(alpha = 0.85f),
                    style = Stroke(width = dp(1.4f))
                )
            }

            drawCircle(
                color = palette.surfaceBg,
                radius = dp(4.5f),
                center = Offset(linX, linCenterY)
            )
            drawCircle(
                color = palette.playheadColor,
                radius = dp(3.3f),
                center = Offset(linX, linCenterY)
            )
        }
    }
}

private fun findBandAtY(layout: ScoreLayout, dpY: Float): BandLayout? {
    for (band in layout.bands) {
        if (dpY >= band.linearY - 8f && dpY <= band.tiersBottomY + 12f) {
            return band
        }
    }
    return null
}

internal fun handleReadOnlyTap(
    dpX: Float,
    dpY: Float,
    layout: ScoreLayout,
    onSelect: (TextGridSelection?) -> Unit,
    onSeekTime: ((Double) -> Unit)?
) {
    val band = findBandAtY(layout, dpY) ?: run {
        onSelect(null)
        return
    }

    if (dpY >= band.linearY - 6f && dpY <= band.neckBottomY + 2f &&
        dpX >= band.originX && dpX <= band.originX + band.bandContentWidth
    ) {
        val t = band.timeFromLinearX(dpX)
        onSeekTime?.invoke(t)
        return
    }

    for (ti in band.displayOrder) {
        val tl = band.tiersLayout[ti] ?: continue
        if (dpY < tl.y - 2f || dpY > tl.y + tl.height + 2f) continue

        if (dpX < band.originX) {
            onSelect(TextGridSelection.Tier(ti))
            return
        }

        when (val meta = tl.meta) {
            is TierLayoutMeta.IntervalMeta -> {
                // Prioritize zero-duration interval badges & diamonds drawn above regular intervals
                if (tl.visibleZeros.isNotEmpty()) {
                    val bandRightDp = band.originX + band.bandContentWidth
                    val startZIdx = firstVisibleZeroAtOrAfterX(tl.visibleZeros, dpX - 200f)
                    var endZIdx = startZIdx
                    while (endZIdx < tl.visibleZeros.size && tl.visibleZeros[endZIdx].x <= dpX + 200f) {
                        endZIdx++
                    }
                    // Check badges in reverse draw order so topmost overlapping badge wins
                    for (zIdx in endZIdx - 1 downTo startZIdx) {
                        val vz = tl.visibleZeros[zIdx]
                        val zRich = vz.rich ?: continue
                        val bwDp = zRich.width + 8f
                        val bhDp = zRich.height + 4f
                        val maxBxDp = max(band.originX, bandRightDp - bwDp)
                        val bxDp = TextGridSafeMath.safeCoerceIn(vz.x - bwDp * 0.5f, band.originX, maxBxDp, band.originX)
                        val byDp = tl.midY - bhDp * 0.5f
                        if (dpX >= bxDp - 2f && dpX <= bxDp + bwDp + 2f &&
                            dpY >= byDp - 2f && dpY <= byDp + bhDp + 2f
                        ) {
                            onSelect(TextGridSelection.Interval(ti, vz.positioned.origIndex))
                            return
                        }
                    }
                    var bestZeroIdx = -1
                    var bestZeroDist = Float.POSITIVE_INFINITY
                    for (zIdx in startZIdx until endZIdx) {
                        val vz = tl.visibleZeros[zIdx]
                        val dist = abs(dpX - vz.x)
                        if (dist <= 10f && dist < bestZeroDist) {
                            bestZeroDist = dist
                            bestZeroIdx = vz.positioned.origIndex
                        }
                    }
                    if (bestZeroIdx >= 0) {
                        onSelect(TextGridSelection.Interval(ti, bestZeroIdx))
                        return
                    }
                }

                val startIvIdx = if (meta.laneCount <= 1) {
                    firstVisibleIntervalAtOrAfterX(tl.visibleIntervals, dpX)
                } else 0
                for (idx in startIvIdx until tl.visibleIntervals.size) {
                    val viv = tl.visibleIntervals[idx]
                    if (viv.x0 > dpX) {
                        if (meta.laneCount <= 1) break else continue
                    }
                    val laneY = tl.y + (tl.laneOffsets.getOrNull(viv.positioned.lane) ?: 0f)
                    val laneH = tl.laneHeights.getOrNull(viv.positioned.lane) ?: tl.height
                    if (dpX >= viv.x0 && dpX <= viv.x1 && dpY >= laneY && dpY <= laneY + laneH) {
                        onSelect(TextGridSelection.Interval(ti, viv.positioned.origIndex))
                        return
                    }
                }
            }
            is TierLayoutMeta.TextMeta -> {
                var bestIdx = -1
                var bestDist = Float.POSITIVE_INFINITY
                val startPtIdx = firstVisiblePointAtOrAfterX(tl.visiblePoints, dpX - 200f)
                for (idx in startPtIdx until tl.visiblePoints.size) {
                    val vp = tl.visiblePoints[idx]
                    if (vp.x > dpX + 200f) break
                    if (vp.rich != null && vp.level >= 0) {
                        val boxTop = tl.y + (tl.levelOffsetsY.getOrNull(vp.level) ?: 22f)
                        if (dpX >= vp.boxX && dpX <= vp.boxX + vp.boxWidth &&
                            dpY >= boxTop && dpY <= boxTop + vp.boxHeight
                        ) {
                            onSelect(TextGridSelection.Point(ti, vp.positioned.origIndex))
                            return
                        }
                    }
                    val dist = abs(dpX - vp.x)
                    if (dist <= 16f && dist < bestDist) {
                        bestDist = dist
                        bestIdx = vp.positioned.origIndex
                    }
                }
                if (bestIdx >= 0) {
                    onSelect(TextGridSelection.Point(ti, bestIdx))
                    return
                }
            }
        }
    }

    onSelect(null)
}
