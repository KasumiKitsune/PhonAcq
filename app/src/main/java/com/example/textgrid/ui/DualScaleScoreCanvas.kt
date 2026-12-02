package com.example.textgrid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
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
 * Pure read-only Dual-Scale Speech Score Canvas:
 * - Compact 6-7dp rounded 1:1 true-duration overview bar (active speech tint + collapsed silence hatch)
 * - Restrained elastic time mapping bridge (only in ELASTIC mode; sparse/stubbed on dense spans)
 * - Crisp non-overlapping horizontal tabular time ticks with common-prefix dimming
 * - Refined left tier Gutter + crisp IntervalTier / TextTier lanes using [LocalPhoneticFontFamily]
 * - Smooth 60fps playhead vertical line + top indicator dot
 * - Tap interval/point/timebar to highlight & play; 2-finger pinch zoom without stealing 1-finger scroll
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
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val phoneticFontFamily = LocalPhoneticFontFamily.current
    val textMeasurer = rememberTextMeasurer()
    val widthMeasurer = remember(textMeasurer, density, phoneticFontFamily) {
        ComposeScoreTextWidthMeasurer(textMeasurer, density.density, phoneticFontFamily)
    }

    val safeW = TextGridSafeMath.safeCoerceIn(layout.widthDp, 220f, 65536f, 360f)
    val safeH = TextGridSafeMath.safeCoerceIn(layout.heightDp, 84f, 65536f, 120f)

    val styles = remember(phoneticFontFamily, palette) {
        ScoreCanvasTextStyles(
            intervalText = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                color = palette.ink
            ),
            pointText = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.ink
            ),
            tierName = TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = palette.muted
            ),
            tierIndex = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.faint
            ),
            tickLabel = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.muted
            ),
            tickFaintPrefix = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Normal,
                color = palette.faintTick
            ),
            glossIpa = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = 10.sp,
                color = palette.glossColor
            ),
            glossRaw = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                color = palette.faint
            ),
            ctrlTag = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.ctrlCharColor
            ),
            metaSymbol = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                color = palette.metaSymbolColor
            ),
            collapsedMarker = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.faint
            ),
            continuationGhost = TextStyle(
                fontFamily = phoneticFontFamily,
                fontSize = 11.sp,
                fontStyle = FontStyle.Italic,
                color = palette.muted
            )
        )
    }

    val tapModifier = Modifier.pointerInput(doc, layout, onSelect, onSeekTime) {
        detectTapGestures { offsetPx ->
            val dpX = offsetPx.x / density.density
            val dpY = offsetPx.y / density.density
            if (!dpX.isFinite() || !dpY.isFinite()) return@detectTapGestures
            handleReadOnlyTap(
                dpX = dpX,
                dpY = dpY,
                layout = layout,
                onSelect = onSelect,
                onSeekTime = onSeekTime
            )
        }
    }

    val pinchModifier = if (onPinchZoom != null) {
        Modifier.pointerInput(layout, onPinchZoom) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                while (true) {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    if (pressed.size >= 2) {
                        val zoomChange = event.calculateZoom()
                        if (zoomChange.isFinite() && abs(zoomChange - 1f) > 0.015f) {
                            val cx = ((pressed[0].position.x + pressed[1].position.x) * 0.5f) / density.density
                            val cy = ((pressed[0].position.y + pressed[1].position.y) * 0.5f) / density.density
                            val band = findBandAtY(layout, cy) ?: layout.bands.firstOrNull()
                            val focusT = band?.timeFromElasticX(cx) ?: doc.xmin
                            onPinchZoom(zoomChange, focusT)
                            pressed.forEach { it.consume() }
                        }
                    }
                }
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(width = safeW.dp, height = safeH.dp)
            .then(tapModifier)
            .then(pinchModifier)
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            drawScoreBaseLayer(
                doc = doc,
                layout = layout,
                palette = palette,
                selection = selection,
                styles = styles,
                textMeasurer = textMeasurer,
                widthMeasurer = widthMeasurer
            )
        }

        if (playheadTimeSec != null || activePlayRange != null) {
            Canvas(modifier = Modifier.matchParentSize()) {
                drawPlayheadOverlay(
                    layout = layout,
                    palette = palette,
                    playheadTimeSec = playheadTimeSec,
                    activePlayRange = activePlayRange
                )
            }
        }
    }
}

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
 * Compose-backed [TextWidthMeasurer] matching the exact typography drawn by [DualScaleScoreCanvas].
 */
class ComposeScoreTextWidthMeasurer(
    private val textMeasurer: TextMeasurer,
    private val density: Float,
    phoneticFontFamily: FontFamily
) : TextWidthMeasurer {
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
            val safeScale = TextGridSafeMath.safeCoerceIn(fontScale, 0.6f, 2.5f, 1f)
            val base = stylesByRole[role] ?: TextStyle(fontSize = 12.sp)
            val scaled = if (abs(safeScale - 1f) > 0.01f) base.copy(fontSize = base.fontSize * safeScale) else base
            val measuredPx = textMeasurer.measure(text = AnnotatedString(text), style = scaled, maxLines = 1).size.width
            TextGridSafeMath.safeCoerceIn(measuredPx / safeDensity, 0f, 4096f, 0f)
        },
        maxEntries = 2048
    )

    override fun measurePx(text: String, role: ScoreFontRole, fontScale: Float): Float =
        cached.measurePx(text, role, fontScale)
}

private fun DrawScope.drawScoreBaseLayer(
    doc: TextGridDocument,
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    widthMeasurer: TextWidthMeasurer
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    drawRect(color = palette.surfaceBg)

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

    for (band in layout.bands) {
        val bandTopPx = dp(band.tiersTopY)
        val bandBottomPx = dp(band.tiersBottomY)

        drawLinearOverviewBar(band, palette, selectedTimes, styles, textMeasurer)

        if (band.neckBottomY > band.neckTopY + 0.5f) {
            drawElasticMappingBridge(band, palette, selectedTimes)
        }

        if (!layout.hideTicks) {
            drawHorizontalTimeTicks(band, palette, styles, textMeasurer)
        }

        val gutterLeftPx = dp(layout.padX)
        val gutterRightPx = dp(band.originX - 4f)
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

        for ((idx, col) in band.spineCols.withIndex()) {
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

        for (ti in band.displayOrder) {
            val tl = band.tiersLayout[ti] ?: continue
            val accent = palette.tierAccents[ti % palette.tierAccents.size]
            drawTierGutterHeader(
                tl = tl,
                band = band,
                padX = layout.padX,
                isTiny = layout.isTinyView,
                accent = accent,
                isSelectedTier = selection?.tierIndexOrNull == ti,
                palette = palette,
                styles = styles,
                textMeasurer = textMeasurer,
                widthMeasurer = widthMeasurer
            )

            val tier = tl.tier
            val bandRightDp = band.originX + band.bandContentWidth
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
                drawRect(
                    color = palette.oodBg.copy(alpha = 0.72f),
                    topLeft = Offset(dp(band.originX), dp(tl.y)),
                    size = Size(dp(domStartXDp - band.originX), dp(tl.height))
                )
            }
            if (domEndXDp < bandRightDp - 0.5f) {
                drawRect(
                    color = palette.oodBg.copy(alpha = 0.72f),
                    topLeft = Offset(dp(domEndXDp), dp(tl.y)),
                    size = Size(dp(bandRightDp - domEndXDp), dp(tl.height))
                )
            }

            when (tl.meta) {
                is TierLayoutMeta.IntervalMeta -> drawIntervalTier(
                    tl = tl,
                    band = band,
                    layout = layout,
                    accent = accent,
                    palette = palette,
                    selection = selection,
                    styles = styles,
                    textMeasurer = textMeasurer,
                    widthMeasurer = widthMeasurer
                )
                is TierLayoutMeta.TextMeta -> drawTextTier(
                    tl = tl,
                    band = band,
                    domStartXDp = domStartXDp,
                    domEndXDp = domEndXDp,
                    accent = accent,
                    palette = palette,
                    selection = selection,
                    styles = styles,
                    textMeasurer = textMeasurer
                )
            }

            drawTierDomainBrackets(
                doc = doc,
                tl = tl,
                band = band,
                domStart = domStart,
                domEnd = domEnd,
                palette = palette
            )
        }
    }
}

private fun DrawScope.drawLinearOverviewBar(
    band: BandLayout,
    palette: TextGridScorePalette,
    selectedTimes: Pair<Double, Double>?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val x = dp(band.originX)
    val y = dp(band.linearY)
    val w = dp(band.bandContentWidth)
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
        for (seg in band.linearSegs) {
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
                    val mark = textMeasurer.measure(AnnotatedString("//"), styles.collapsedMarker, maxLines = 1)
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
                val lx0 = dp(band.linearXForTime(max(t0, band.startT)))
                val lx1 = dp(band.linearXForTime(min(t1, band.endT)))
                val lw = max(dp(2.5f), lx1 - lx0)
                drawRect(
                    color = palette.selectionAccent.copy(alpha = 0.78f),
                    topLeft = Offset(lx0, y),
                    size = Size(lw, h)
                )
            }
        }
    }

    drawRoundRect(
        color = palette.rule.copy(alpha = 0.72f),
        topLeft = Offset(x, y),
        size = Size(w, h),
        cornerRadius = radius,
        style = Stroke(width = dp(0.6f))
    )
}

private fun DrawScope.drawElasticMappingBridge(
    band: BandLayout,
    palette: TextGridScorePalette,
    selectedTimes: Pair<Double, Double>?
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

    for ((idx, col) in band.spineCols.withIndex()) {
        val linX = dp(band.linearXForTime(col.time))
        val elX = dp(col.x)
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
            val path = Path().apply {
                moveTo(linX, topY)
                cubicTo(linX, midY, elX, midY, elX, botY)
            }
            drawPath(
                path = path,
                color = if (isMajor) palette.bridgeMajor else palette.bridgeMinor,
                style = Stroke(width = dp(if (isEndpoint) 0.9f else 0.7f))
            )
        }
    }

    if (selectedTimes != null) {
        val (t0, t1) = selectedTimes
        for (t in listOf(t0, t1)) {
            if (t >= band.startT && t <= band.endT) {
                val linX = dp(band.linearXForTime(t))
                val elX = dp(band.elasticXForTime(t))
                val path = Path().apply {
                    moveTo(linX, topY)
                    cubicTo(linX, midY, elX, midY, elX, botY)
                }
                drawPath(
                    path = path,
                    color = palette.selectionAccent.copy(alpha = 0.72f),
                    style = Stroke(width = dp(1.1f))
                )
            }
        }
    }
}

private fun DrawScope.drawHorizontalTimeTicks(
    band: BandLayout,
    palette: TextGridScorePalette,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val tickY = dp(band.tickTopY)
    val tiersTopPx = dp(band.tiersTopY)
    val tickMarkBot = tiersTopPx - dp(1f)
    val tickMarkTop = tickMarkBot - dp(3f)

    for (col in band.spineCols) {
        val xPx = dp(col.x)
        drawLine(
            color = if (col.labelVisible) palette.border.copy(alpha = 0.55f) else palette.rule.copy(alpha = 0.45f),
            start = Offset(xPx, tickMarkTop),
            end = Offset(xPx, tickMarkBot),
            strokeWidth = dp(if (col.labelVisible) 0.85f else 0.6f)
        )
    }

    var prevLabel: String? = null
    for (col in band.spineCols) {
        if (!col.labelVisible || col.label.isEmpty()) continue
        drawDimmedTickText(
            label = col.label,
            prevLabel = prevLabel,
            leftPx = dp(col.labelLeftX),
            topPx = tickY + dp(1f),
            styles = styles,
            textMeasurer = textMeasurer
        )
        prevLabel = col.label
    }

    for (iso in band.isolatedPointTicks) {
        if (!iso.labelVisible || iso.label.isEmpty()) continue
        val res = textMeasurer.measure(AnnotatedString(iso.label), styles.tickFaintPrefix, maxLines = 1)
        drawText(
            textLayoutResult = res,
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
        val res = textMeasurer.measure(AnnotatedString(label), styles.tickLabel, maxLines = 1)
        drawText(res, topLeft = Offset(leftPx, topPx))
    }
}

private fun DrawScope.drawTierGutterHeader(
    tl: TierLayout,
    band: BandLayout,
    padX: Float,
    isTiny: Boolean,
    accent: Color,
    isSelectedTier: Boolean,
    palette: TextGridScorePalette,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    widthMeasurer: TextWidthMeasurer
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
            val diamond = Path().apply {
                moveTo(iconX, midYPx - d)
                lineTo(iconX + d, midYPx)
                lineTo(iconX, midYPx + d)
                lineTo(iconX - d, midYPx)
                close()
            }
            drawPath(diamond, color = accent.copy(alpha = 0.7f))
        } else {
            drawRect(
                color = accent.copy(alpha = 0.45f),
                topLeft = Offset(iconX - dp(3f), midYPx - dp(2.5f)),
                size = Size(dp(7f), dp(5f)),
                style = Stroke(width = dp(0.9f))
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
        role = ScoreFontRole.TIER_NAME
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
            val res = textMeasurer.measure(AnnotatedString(tok.str), tokStyle, maxLines = 1)
            val textY = curTop + (lineHPx - res.size.height) * 0.5f
            drawText(res, topLeft = Offset(curX, textY))
            curX += res.size.width + if (tok.kind == RichTokenKind.TEXT) 0f else dp(1.5f)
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
    palette: TextGridScorePalette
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
    val stroke = Stroke(width = dp(2f))

    if (showStartBracket) {
        val cx = dp(band.elasticXForTime(tier.xmin))
        val path = Path().apply {
            moveTo(cx + arm, yTop)
            lineTo(cx, yTop)
            lineTo(cx, yBot)
            lineTo(cx + arm, yBot)
        }
        drawPath(path = path, color = bracketColor, style = stroke)
    }
    if (showEndBracket) {
        val cx = dp(band.elasticXForTime(tier.xmax))
        val path = Path().apply {
            moveTo(cx - arm, yTop)
            lineTo(cx, yTop)
            lineTo(cx, yBot)
            lineTo(cx - arm, yBot)
        }
        drawPath(path = path, color = bracketColor, style = stroke)
    }
}

private fun DrawScope.drawIntervalTier(
    tl: TierLayout,
    band: BandLayout,
    layout: ScoreLayout,
    accent: Color,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer,
    widthMeasurer: TextWidthMeasurer
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density
    val meta = tl.meta as TierLayoutMeta.IntervalMeta
    val isLinearMode = layout.scaleMode == TextGridScaleMode.LINEAR

    val originPx = dp(band.originX)
    val tierTopPx = dp(tl.y)
    val tierWPx = dp(band.bandContentWidth)
    val tierHPx = dp(tl.height)
    val bandRightDp = band.originX + band.bandContentWidth

    drawRoundRect(
        color = palette.emptyCell,
        topLeft = Offset(originPx, tierTopPx),
        size = Size(tierWPx, tierHPx),
        cornerRadius = CornerRadius(dp(4f), dp(4f))
    )

    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(dp(3.5f), dp(2.5f)))
    val railDashEffect = PathEffect.dashPathEffect(floatArrayOf(dp(2f), dp(2f)))
    for (gap in meta.gaps) {
        val gx0 = dp(band.elasticXForTime(max(gap.xmin, band.startT)))
        val gx1 = dp(band.elasticXForTime(min(gap.xmax, band.endT)))
        val gw = gx1 - gx0
        if (gw > dp(1f)) {
            drawRect(color = palette.gapBg, topLeft = Offset(gx0, tierTopPx), size = Size(gw, tierHPx))
            drawRect(
                color = palette.gapStroke,
                topLeft = Offset(gx0, tierTopPx),
                size = Size(gw, tierHPx),
                style = Stroke(width = dp(0.85f), pathEffect = dashEffect)
            )
        }
    }

    for (viv in tl.visibleIntervals) {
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

        // Collapsed silence `//` cues inside empty intervals
        if (isEmpty) {
            val iv = viv.positioned.interval
            for (c in band.startIdx until band.endIdx) {
                if (!layout.colCollapsed[c]) continue
                val ct0 = layout.spineT[c]
                val ct1 = layout.spineT[c + 1]
                if (iv.xmin <= ct0 && iv.xmax >= ct1) {
                    val mx = dp((band.elasticXForTime(ct0) + band.elasticXForTime(ct1)) * 0.5f)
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
        }

        // Left vertical edge or cross-band continuation arrow + ghost ellipsis
        if (!viv.clippedLeft) {
            drawLine(borderStrokeColor, Offset(x0, y0), Offset(x0, y0 + h), strokeWidth = borderStrokeW)
        } else {
            val tieY = y0 + h * 0.5f
            val arrow = Path().apply {
                moveTo(x0, tieY - dp(3.5f))
                lineTo(x0 + dp(5f), tieY)
                lineTo(x0, tieY + dp(3.5f))
                close()
            }
            drawPath(arrow, color = palette.muted)

            var renderedGhost = false
            if (!isEmpty && viv.width >= 34f) {
                val availGhostDp = viv.width - (if (viv.clippedRight) 22f else 16f)
                val ghostStr = DualScaleLayoutEngine.buildContinuationGhostText(
                    rawText = viv.positioned.interval.text,
                    availWidthDp = availGhostDp,
                    measurer = widthMeasurer,
                    fontScale = layout.fontScale,
                    options = layout.richOptions
                )
                if (ghostStr != null) {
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
                            pathEffect = railDashEffect
                        )
                    }
                    renderedGhost = true
                }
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
            val arrow = Path().apply {
                moveTo(x0 + w - dp(5f), tieY - dp(3.5f))
                lineTo(x0 + w, tieY)
                lineTo(x0 + w - dp(5f), tieY + dp(3.5f))
                close()
            }
            drawPath(arrow, color = palette.muted)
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

    for (ov in meta.overlaps) {
        val ox0 = dp(band.elasticXForTime(max(ov.xmin, band.startT)))
        val ox1 = dp(band.elasticXForTime(min(ov.xmax, band.endT)))
        if (ox1 > ox0 + dp(1f)) {
            drawLine(
                color = palette.overlapStroke,
                start = Offset(ox0, tierTopPx + dp(1.5f)),
                end = Offset(ox1, tierTopPx + dp(1.5f)),
                strokeWidth = dp(2f)
            )
        }
    }

    // Zero-duration interval vertical diamonds & badges
    for (vz in tl.visibleZeros) {
        val zx = dp(vz.x)
        val zy = dp(tl.midY)
        val tierBotPx = dp(tl.y + tl.height)
        val dxDiamond = dp(5f)
        val diamond = Path().apply {
            moveTo(zx, tierTopPx)
            lineTo(zx + dxDiamond, zy)
            lineTo(zx, tierBotPx)
            lineTo(zx - dxDiamond, zy)
            close()
        }
        drawPath(diamond, color = palette.cellFill)
        drawPath(diamond, color = palette.gapStroke, style = Stroke(width = dp(1.25f)))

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
                color = palette.zeroBg,
                topLeft = Offset(bxPx, byPx),
                size = Size(bwPx, bhPx),
                cornerRadius = CornerRadius(dp(2.5f), dp(2.5f))
            )
            drawRoundRect(
                color = palette.gapStroke,
                topLeft = Offset(bxPx, byPx),
                size = Size(bwPx, bhPx),
                cornerRadius = CornerRadius(dp(2.5f), dp(2.5f)),
                style = Stroke(width = dp(0.95f))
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
    band: BandLayout,
    domStartXDp: Float,
    domEndXDp: Float,
    accent: Color,
    palette: TextGridScorePalette,
    selection: TextGridSelection?,
    styles: ScoreCanvasTextStyles,
    textMeasurer: TextMeasurer
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    val wy = dp(tl.wireY ?: tl.midY)
    val tier = tl.tier

    if (domEndXDp > domStartXDp) {
        drawLine(
            color = palette.wire.copy(alpha = 0.55f),
            start = Offset(dp(domStartXDp), wy),
            end = Offset(dp(domEndXDp), wy),
            strokeWidth = dp(1f)
        )
    }

    val sortedPts = tl.visiblePoints.sortedByDescending { it.level }
    for (vp in sortedPts) {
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
                style = Stroke(width = dp(if (isSelected) 1.3f else 0.8f))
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

        val d = dp(3.8f)
        val diamond = Path().apply {
            moveTo(px, wy - d)
            lineTo(px + d, wy)
            lineTo(px, wy + d)
            lineTo(px - d, wy)
            close()
        }
        drawPath(diamond, color = if (vp.rich == null) palette.cellFill else strokeColor)
        drawPath(diamond, color = strokeColor, style = Stroke(width = dp(1f)))
    }
}

private fun DrawScope.drawPlayheadOverlay(
    layout: ScoreLayout,
    palette: TextGridScorePalette,
    playheadTimeSec: Double?,
    activePlayRange: TimeRange?
) {
    fun dp(v: Float): Float = TextGridSafeMath.safeFinite(v, 0f) * density

    for (band in layout.bands) {
        if (activePlayRange != null && activePlayRange.isValid) {
            if (activePlayRange.end >= band.startT && activePlayRange.start <= band.endT) {
                val rStart = max(activePlayRange.start, band.startT)
                val rEnd = min(activePlayRange.end, band.endT)
                val ex0 = dp(band.elasticXForTime(rStart))
                val ex1 = dp(band.elasticXForTime(rEnd))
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
            val linX = dp(band.linearXForTime(playheadTimeSec))
            val elX = dp(band.elasticXForTime(playheadTimeSec))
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
                val bridgePath = Path().apply {
                    moveTo(linX, neckTop)
                    cubicTo(linX, midY, elX, midY, elX, neckBot)
                }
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

private fun handleReadOnlyTap(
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

        when (tl.meta) {
            is TierLayoutMeta.IntervalMeta -> {
                for (viv in tl.visibleIntervals) {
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
                for (vp in tl.visiblePoints) {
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
