package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.audio.*
import com.example.data.Word
import com.example.i18n.S
import com.example.i18n.withArgs
import com.example.ui.components.DesktopAdaptiveState
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioMotion
import com.example.ui.theme.LocalPhonAcqExtendedColors
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import com.example.ui.components.StudioIconButton
import com.example.ui.components.studioClickable

private const val ELLIPSE_SEGMENTS = 40
private val VOWEL_LABEL_TEXT_STYLE = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold)

private class PrecomputedVowelEllipse(
    val ellipse: VowelConfidenceEllipse,
    val centerCoord1: Float,
    val centerCoord2: Float,
    val boundaryCoords: FloatArray
)

private fun clampVowelPan(rawPan: Offset, zoom: Float, width: Float, height: Float): Offset {
    if (zoom <= 1.02f || width <= 0f || height <= 0f) return Offset.Zero
    val maxPanX = width * (zoom - 1f) * 0.55f
    val maxPanY = height * (zoom - 1f) * 0.55f
    return Offset(
        rawPan.x.coerceIn(-maxPanX, maxPanX),
        rawPan.y.coerceIn(-maxPanY, maxPanY)
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EnhancedMacroVowelSpaceCard(
    projectId: Long,
    report: SpeakerCorpusPhonologyReport,
    playingWordId: Long?,
    onPlayWord: (Word) -> Unit,
    isDesktopExpanded: Boolean = false
) {
    val context = LocalContext.current
    val vowelOverrideRevision by VowelGlideOverrideStore.overrideRevision.collectAsState()
    val allTokens = report.vowelTokens
    val ellipses = report.vowelEllipses

    // Auto-enable clutter-free Ellipse + Representative Glide view when word count > 18
    var aggregateEllipsesMode by remember(allTokens.size) {
        mutableStateOf(allTokens.size > 18 && ellipses.isNotEmpty())
    }
    var useBarkScale by remember { mutableStateOf(true) }
    var glideFilter by remember { mutableStateOf(0) } // 0 = 全部韵母, 1 = 仅单元音(点), 2 = 仅复元音(动程箭头)
    var soloGroupKey by remember { mutableStateOf<String?>(null) }
    var selectedToken by remember { mutableStateOf<NormalizedVowelToken?>(null) }

    // Keep selectedToken synchronized with latest report after manual vowel-type override
    LaunchedEffect(allTokens) {
        val cur = selectedToken ?: return@LaunchedEffect
        selectedToken = allTokens.find { it.word.id == cur.word.id && it.syllableIndex == cur.syllableIndex }
    }

    val polysyllabicWordCount = remember(allTokens) {
        allTokens.filter { it.wordSyllableCount > 1 }.map { it.word.id }.distinct().size
    }
    var showPolysyllableLinks by remember(polysyllabicWordCount) {
        mutableStateOf(polysyllabicWordCount in 1..14)
    }

    val zoomScaleState = remember { mutableStateOf(1f) }
    val panOffsetState = remember { mutableStateOf(Offset.Zero) }
    var zoomScale by zoomScaleState
    var panOffset by panOffsetState

    val precomputedEllipses = remember(ellipses, useBarkScale) {
        ellipses.map { el ->
            val cosA = cos(el.angleRadBark)
            val sinA = sin(el.angleRadBark)
            val coords = FloatArray(ELLIPSE_SEGMENTS * 2)
            for (i in 0 until ELLIPSE_SEGMENTS) {
                val theta = (2.0 * PI * i / ELLIPSE_SEGMENTS).toFloat()
                val lx = el.semiMajorBark * cos(theta)
                val ly = el.semiMinorBark * sin(theta)
                val db2 = lx * cosA - ly * sinA
                val db1 = lx * sinA + ly * cosA
                val b1 = el.centerBarkF1 + db1
                val b2 = el.centerBarkF2 + db2
                if (useBarkScale) {
                    coords[i * 2] = b1
                    coords[i * 2 + 1] = b2
                } else {
                    coords[i * 2] = PhoneticScaleUtils.barkToHz(b1)
                    coords[i * 2 + 1] = PhoneticScaleUtils.barkToHz(b2)
                }
            }
            val c1 = if (useBarkScale) el.centerBarkF1 else PhoneticScaleUtils.barkToHz(el.centerBarkF1)
            val c2 = if (useBarkScale) el.centerBarkF2 else PhoneticScaleUtils.barkToHz(el.centerBarkF2)
            PrecomputedVowelEllipse(
                ellipse = el,
                centerCoord1 = c1,
                centerCoord2 = c2,
                boundaryCoords = coords
            )
        }
    }

    val monoCount = remember(allTokens) { allTokens.count { it.vowelType == VowelGlideType.MONOPHTHONG } }
    val glideCount = remember(allTokens) { allTokens.count { it.vowelType != VowelGlideType.MONOPHTHONG } }

    val filteredTokens = remember(allTokens, glideFilter) {
        when (glideFilter) {
            1 -> allTokens.filter { it.vowelType == VowelGlideType.MONOPHTHONG }
            2 -> allTokens.filter { it.vowelType != VowelGlideType.MONOPHTHONG }
            else -> allTokens
        }
    }

    // Distinct groups for interactive legend chips
    val groupLegendEntries = remember(allTokens) {
        allTokens.groupBy { it.groupKey }
            .entries
            .map { (k, list) -> Triple(k, list.first().groupLabel, list.size) }
            .sortedByDescending { it.third }
    }
    val chartPalette = LocalPhonAcqExtendedColors.current.chartPalette
    val groupColorMap = remember(groupLegendEntries, chartPalette) {
        groupLegendEntries.mapIndexed { idx, (k, _, _) ->
            k to chartPalette[idx % chartPalette.size]
        }.toMap()
    }

    val polyGroups = remember(allTokens) {
        allTokens
            .filter { it.wordSyllableCount > 1 }
            .groupBy { it.word.id }
            .mapValues { (_, sylTokens) -> sylTokens.sortedBy { it.syllableIndex } }
    }

    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelLayoutCache = remember(textMeasurer, density, allTokens, ellipses) { HashMap<String, TextLayoutResult>(128) }
    val trapDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 7f), 0f) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("macro_vowel_space_card")
    ) {
        Column(modifier = Modifier.padding(if (isDesktopExpanded) 20.dp else 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = S.acoustics.macroVowelSpaceTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = S.acoustics.macroVowelSpaceLongDescription,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MacroSegmentedTrack {
                    MacroSegmentedItem(
                        selected = useBarkScale,
                        onClick = { useBarkScale = true },
                        label = if (isDesktopExpanded) "Bark 感知" else "Bark",
                        compact = true
                    )
                    MacroSegmentedItem(
                        selected = !useBarkScale,
                        onClick = { useBarkScale = false },
                        label = if (isDesktopExpanded) "Hz 物理" else "Hz",
                        compact = true
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // Anti-clutter & Glide Filter Bar
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (ellipses.isNotEmpty()) {
                    StudioFilterChip(
                        selected = aggregateEllipsesMode,
                        onClick = { aggregateEllipsesMode = !aggregateEllipsesMode },
                        labelText = if (aggregateEllipsesMode) S.acoustics.chipSigmaEllipseActive else S.acoustics.chipSigmaEllipse,
                        leadingIcon = { Icon(Icons.Default.BubbleChart, contentDescription = null, modifier = Modifier.size(14.dp)) },
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .testTag("vowel_toggle_ellipse_mode")
                    )
                }
                MacroSegmentedTrack(modifier = Modifier.align(Alignment.CenterVertically)) {
                    MacroSegmentedItem(
                        selected = glideFilter == 0,
                        onClick = { glideFilter = 0 },
                        label = S.acoustics.chipAllTokens.withArgs("count" to allTokens.size),
                        compact = true
                    )
                    MacroSegmentedItem(
                        selected = glideFilter == 1,
                        onClick = { glideFilter = 1 },
                        label = S.acoustics.chipMonophthongs.withArgs("count" to monoCount),
                        compact = true,
                        modifier = Modifier.testTag("vowel_filter_monophthong")
                    )
                    MacroSegmentedItem(
                        selected = glideFilter == 2,
                        onClick = { glideFilter = 2 },
                        label = S.acoustics.chipDiphthongs.withArgs("count" to glideCount),
                        compact = true,
                        modifier = Modifier.testTag("vowel_filter_diphthong")
                    )
                }
                if (polysyllabicWordCount > 0) {
                    StudioFilterChip(
                        selected = showPolysyllableLinks,
                        onClick = { showPolysyllableLinks = !showPolysyllableLinks },
                        labelText = S.acoustics.chipPolysyllabicLinks.withArgs("count" to polysyllabicWordCount),
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .testTag("vowel_toggle_polysyllable_links")
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            val vowelPlotSurfaceColor = MaterialTheme.colorScheme.surface
            val boundaryColor = MaterialTheme.colorScheme.outlineVariant
            val textHintColor = MaterialTheme.colorScheme.onSurfaceVariant
            val onSurfaceColor = MaterialTheme.colorScheme.onSurface
            val polyLinkColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.62f)
            val polyLinkHighlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.88f)

            // Keep latest interactive screen positions in a plain non-state list so Canvas draw never mutates Compose Snapshot state
            val renderedHitTargets = remember { ArrayList<Pair<Offset, NormalizedVowelToken>>(128) }
            var canvasSize by remember { mutableStateOf(IntSize.Zero) }
            val latestZoomState by rememberUpdatedState(zoomScaleState)
            val latestPanState by rememberUpdatedState(panOffsetState)
            val latestOnPlayWord by rememberUpdatedState(onPlayWord)
            val latestHitTargets by rememberUpdatedState(renderedHitTargets)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isDesktopExpanded) 396.dp else 292.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(10.dp)
                        .onSizeChanged { canvasSize = it }
                        .pointerInput(DesktopAdaptiveState.isDesktopPlatform) {
                            if (!DesktopAdaptiveState.isDesktopPlatform) return@pointerInput
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.type == PointerEventType.Scroll) {
                                        val change = event.changes.firstOrNull() ?: continue
                                        val scrollY = change.scrollDelta.y
                                        if (abs(scrollY) > 0.01f) {
                                            val factor = if (scrollY < 0f) 1.18f else (1f / 1.18f)
                                            val nextZoom = (latestZoomState.value * factor).coerceIn(1f, 3.6f)
                                            latestZoomState.value = nextZoom
                                            latestPanState.value = clampVowelPan(
                                                latestPanState.value,
                                                nextZoom,
                                                size.width.toFloat(),
                                                size.height.toFloat()
                                            )
                                            change.consume()
                                        }
                                    }
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val newZoom = (latestZoomState.value * zoom).coerceIn(1f, 3.6f)
                                latestZoomState.value = newZoom
                                latestPanState.value = clampVowelPan(
                                    latestPanState.value + pan,
                                    newZoom,
                                    size.width.toFloat(),
                                    size.height.toFloat()
                                )
                            }
                        }
                        .pointerInput(Unit) {
                            detectTapGestures { tapOffset ->
                                val hitRadiusPx = 28.dp.toPx()
                                val targets = latestHitTargets
                                var nearestTok: NormalizedVowelToken? = null
                                var nearestDist = Float.MAX_VALUE
                                for (i in 0 until targets.size) {
                                    val (pos, tok) = targets[i]
                                    val d = (pos - tapOffset).getDistance()
                                    if (d < nearestDist) {
                                        nearestDist = d
                                        nearestTok = tok
                                    }
                                }
                                if (nearestTok != null && nearestDist <= hitRadiusPx) {
                                    selectedToken = nearestTok
                                    latestOnPlayWord(nearestTok.word)
                                } else {
                                    selectedToken = null
                                }
                            }
                        }
                ) {
                    renderedHitTargets.clear()
                    val padLeft = 24.dp.toPx()
                    val padRight = 38.dp.toPx()
                    val padTop = 24.dp.toPx()
                    val padBottom = 24.dp.toPx()
                    val plotW = (size.width - padLeft - padRight).coerceAtLeast(20f)
                    val plotH = (size.height - padTop - padBottom).coerceAtLeast(20f)

                    val f2Min = 580f
                    val f2Max = 2720f
                    val f1Min = 210f
                    val f1Max = 980f
                    val b2Min = PhoneticScaleUtils.hzToBark(f2Min)
                    val b2Max = PhoneticScaleUtils.hzToBark(f2Max)
                    val b1Min = PhoneticScaleUtils.hzToBark(f1Min)
                    val b1Max = PhoneticScaleUtils.hzToBark(f1Max)

                    val centerPivot = Offset(size.width * 0.5f, size.height * 0.5f)

                    fun baseToZoomed(raw: Offset): Offset {
                        return Offset(
                            centerPivot.x + (raw.x - centerPivot.x) * zoomScale + panOffset.x,
                            centerPivot.y + (raw.y - centerPivot.y) * zoomScale + panOffset.y
                        )
                    }

                    fun mapCoord(coord1: Float, coord2: Float): Offset {
                        val xNorm = if (useBarkScale) {
                            (b2Max - coord2) / (b2Max - b2Min)
                        } else {
                            (f2Max - coord2) / (f2Max - f2Min)
                        }
                        val yNorm = if (useBarkScale) {
                            (coord1 - b1Min) / (b1Max - b1Min)
                        } else {
                            (coord1 - f1Min) / (f1Max - f1Min)
                        }
                        val raw = Offset(
                            padLeft + xNorm.coerceIn(-0.04f, 1.04f) * plotW,
                            padTop + yNorm.coerceIn(-0.04f, 1.04f) * plotH
                        )
                        return baseToZoomed(raw)
                    }

                    fun mapHz(f1: Float, f2: Float): Offset {
                        return if (useBarkScale) {
                            mapCoord(PhoneticScaleUtils.hzToBark(f1), PhoneticScaleUtils.hzToBark(f2))
                        } else {
                            mapCoord(f1, f2)
                        }
                    }

                    // 1. IPA Reference Trapezoid
                    val pI = mapHz(280f, 2360f)
                    val pU = mapHz(310f, 800f)
                    val pO = mapHz(510f, 890f)
                    val pA = mapHz(830f, 1320f)
                    val pAE = mapHz(730f, 1750f)
                    val trapPath = Path().apply {
                        moveTo(pI.x, pI.y)
                        lineTo(pU.x, pU.y)
                        lineTo(pO.x, pO.y)
                        lineTo(pA.x, pA.y)
                        lineTo(pAE.x, pAE.y)
                        close()
                    }
                    drawPath(
                        path = trapPath,
                        color = boundaryColor,
                        style = Stroke(width = 1.2.dp.toPx(), pathEffect = trapDashEffect)
                    )

                    val placedBoxes = ArrayList<androidx.compose.ui.geometry.Rect>()

                    // 2. Draw 1-Sigma Confidence Ellipses when enabled (and glideFilter != 2)
                    if (aggregateEllipsesMode && glideFilter != 2) {
                        val ellipsePath = Path()
                        precomputedEllipses.forEach { item ->
                            val el = item.ellipse
                            val col = groupColorMap[el.groupKey] ?: chartPalette[0]
                            val isSolo = soloGroupKey == el.groupKey
                            val isDim = soloGroupKey != null && !isSolo
                            val fillAlpha = if (isDim) 0.03f else 0.14f
                            val strokeAlpha = if (isDim) 0.14f else 0.72f

                            val centerPx = mapCoord(item.centerCoord1, item.centerCoord2)
                            ellipsePath.reset()
                            val coords = item.boundaryCoords
                            for (i in 0 until ELLIPSE_SEGMENTS) {
                                val pt = mapCoord(coords[i * 2], coords[i * 2 + 1])
                                if (i == 0) ellipsePath.moveTo(pt.x, pt.y) else ellipsePath.lineTo(pt.x, pt.y)
                            }
                            ellipsePath.close()

                            drawPath(path = ellipsePath, color = col.copy(alpha = fillAlpha))
                            drawPath(
                                path = ellipsePath,
                                color = col.copy(alpha = strokeAlpha),
                                style = Stroke(width = 1.6.dp.toPx(), join = StrokeJoin.Round)
                            )

                            drawCircle(color = col.copy(alpha = strokeAlpha), radius = 4.2.dp.toPx(), center = centerPx)

                            if (!isDim && zoomScale < 1.75f && !isSolo) {
                                val lblText = "${el.representativeWord} (${el.sampleCount})"
                                drawNonOverlappingLabel(
                                    textMeasurer = textMeasurer,
                                    labelLayoutCache = labelLayoutCache,
                                    text = lblText,
                                    anchor = centerPx,
                                    color = col,
                                    placedBoxes = placedBoxes,
                                    forceDraw = true
                                )
                            }
                        }
                    }

                    // 2B. Draw thin dashed inter-syllable transition connectors (╌╌╌▶) for polysyllabic words
                    if (polysyllabicWordCount > 0 && glideFilter == 0 && (showPolysyllableLinks || selectedToken != null)) {
                        polyGroups.forEach { (wId, ordered) ->
                            val isSelectedWord = selectedToken?.word?.id == wId
                            if (!showPolysyllableLinks && !isSelectedWord) return@forEach
                            for (k in 0 until ordered.size - 1) {
                                val cur = ordered[k]
                                val nxt = ordered[k + 1]
                                val fromPt = if (cur.vowelType == VowelGlideType.MONOPHTHONG) {
                                    mapHz(cur.nucleusF1Hz.toFloat(), cur.nucleusF2Hz.toFloat())
                                } else {
                                    mapHz(cur.targetF1Hz.toFloat(), cur.targetF2Hz.toFloat())
                                }
                                val toPt = if (nxt.vowelType == VowelGlideType.MONOPHTHONG) {
                                    mapHz(nxt.nucleusF1Hz.toFloat(), nxt.nucleusF2Hz.toFloat())
                                } else {
                                    mapHz(nxt.onsetF1Hz.toFloat(), nxt.onsetF2Hz.toFloat())
                                }
                                drawInterSyllableDashedLink(
                                    from = fromPt,
                                    to = toPt,
                                    color = if (isSelectedWord) polyLinkHighlightColor else polyLinkColor
                                )
                            }
                        }
                    }

                    // 3. Draw Individual Monophthongs & Diphthong/Triphthong Smooth Arrow Trajectories
                    val diphthongsShownPerGroup = HashMap<String, Int>()
                    filteredTokens.forEach { tok ->
                        val col = groupColorMap[tok.groupKey] ?: chartPalette[0]
                        val isSolo = soloGroupKey == tok.groupKey
                        val isDim = soloGroupKey != null && !isSolo
                        val isSelected = selectedToken?.word?.id == tok.word.id &&
                            selectedToken?.syllableIndex == tok.syllableIndex
                        val isSameWordSelected = selectedToken?.word?.id == tok.word.id

                        val expandDetails = !aggregateEllipsesMode || zoomScale >= 1.68f || isSolo || isSameWordSelected

                        if (tok.vowelType == VowelGlideType.MONOPHTHONG) {
                            val pt = mapHz(tok.nucleusF1Hz.toFloat(), tok.nucleusF2Hz.toFloat())
                            if (pt.x in -10f..(size.width + 10f) && pt.y in -10f..(size.height + 10f)) {
                                renderedHitTargets.add(pt to tok)
                            }
                            val dotAlpha = when {
                                isSelected -> 1f
                                isDim -> 0.12f
                                aggregateEllipsesMode && !expandDetails -> 0.42f
                                else -> 0.90f
                            }
                            if (isSelected) {
                                drawCircle(color = col.copy(alpha = 0.28f), radius = 11.dp.toPx(), center = pt)
                            }
                            drawCircle(
                                color = col.copy(alpha = dotAlpha),
                                radius = if (expandDetails) 4.0.dp.toPx() else 2.6.dp.toPx(),
                                center = pt
                            )
                            if (expandDetails && !isDim) {
                                drawNonOverlappingLabel(
                                    textMeasurer = textMeasurer,
                                    labelLayoutCache = labelLayoutCache,
                                    text = tok.displayLabel,
                                    anchor = pt,
                                    color = onSurfaceColor,
                                    placedBoxes = placedBoxes,
                                    forceDraw = isSelected
                                )
                            }
                        } else {
                            val grpShown = diphthongsShownPerGroup.getOrDefault(tok.groupKey, 0)
                            val showFullArrow = expandDetails || grpShown < 3 || filteredTokens.size <= 24
                            diphthongsShownPerGroup[tok.groupKey] = grpShown + 1

                            if (showFullArrow) {
                                val ptsScreen = if (tok.anchorsHz.size >= 4) {
                                    listOf(
                                        mapHz(tok.anchorsHz[0].first.toFloat(), tok.anchorsHz[0].second.toFloat()),
                                        mapHz(tok.anchorsHz[tok.anchorsHz.size / 3].first.toFloat(), tok.anchorsHz[tok.anchorsHz.size / 3].second.toFloat()),
                                        mapHz(tok.anchorsHz[(tok.anchorsHz.size * 2) / 3].first.toFloat(), tok.anchorsHz[(tok.anchorsHz.size * 2) / 3].second.toFloat()),
                                        mapHz(tok.anchorsHz.last().first.toFloat(), tok.anchorsHz.last().second.toFloat())
                                    )
                                } else {
                                    listOf(
                                        mapHz(tok.onsetF1Hz.toFloat(), tok.onsetF2Hz.toFloat()),
                                        mapHz(tok.nucleusF1Hz.toFloat(), tok.nucleusF2Hz.toFloat()),
                                        mapHz(tok.targetF1Hz.toFloat(), tok.targetF2Hz.toFloat())
                                    )
                                }
                                val endPt = ptsScreen.last()
                                val midPt = ptsScreen[ptsScreen.size / 2]
                                if (endPt.x in -10f..(size.width + 10f) && endPt.y in -10f..(size.height + 10f)) {
                                    renderedHitTargets.add(endPt to tok)
                                }
                                if (midPt.x in -10f..(size.width + 10f) && midPt.y in -10f..(size.height + 10f)) {
                                    renderedHitTargets.add(midPt to tok)
                                }

                                val alpha = when {
                                    isSelected -> 1f
                                    isDim -> 0.12f
                                    else -> 0.86f
                                }
                                val path = buildSmoothVowelCurvePath(ptsScreen)
                                if (isSelected) {
                                    drawPath(
                                        path = path,
                                        color = col.copy(alpha = 0.24f),
                                        style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                }
                                drawPath(
                                    path = path,
                                    color = col.copy(alpha = alpha),
                                    style = Stroke(
                                        width = if (isSelected) 3.0.dp.toPx() else 2.2.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                                drawCircle(color = vowelPlotSurfaceColor.copy(alpha = alpha), radius = 3.2.dp.toPx(), center = ptsScreen.first())
                                drawCircle(
                                    color = col.copy(alpha = alpha),
                                    radius = 3.2.dp.toPx(),
                                    center = ptsScreen.first(),
                                    style = Stroke(width = 1.6.dp.toPx())
                                )
                                drawDirectedArrowHead(
                                    from = ptsScreen[ptsScreen.size - 2],
                                    to = endPt,
                                    color = col.copy(alpha = alpha),
                                    headLenPx = 8.2.dp.toPx(),
                                    headHalfWidthPx = 4.4.dp.toPx()
                                )
                                if (!isDim) {
                                    drawNonOverlappingLabel(
                                        textMeasurer = textMeasurer,
                                        labelLayoutCache = labelLayoutCache,
                                        text = tok.displayLabel,
                                        anchor = ptsScreen.first(),
                                        color = col,
                                        placedBoxes = placedBoxes,
                                        forceDraw = isSelected
                                    )
                                }
                            }
                        }
                    }
                }

                // Corner Anatomical Orientation Hints
                Text(S.acoustics.cornerFrontHighI, fontSize = 10.sp, color = textHintColor, modifier = Modifier.align(Alignment.TopStart).padding(8.dp))
                Text(
                    text = if (useBarkScale) S.acoustics.axisLabelBarkPerceptual else S.acoustics.axisLabelF2Physical,
                    fontSize = 9.sp,
                    color = textHintColor.copy(alpha = 0.78f),
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
                )
                Text(S.acoustics.cornerBackHighU, fontSize = 10.sp, color = textHintColor, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
                Text(S.acoustics.cornerCentralLowA, fontSize = 10.sp, color = textHintColor, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))

                // Accessible Zoom Controls (+ / - / Reset) for both Touch & Desktop Mouse
                Surface(
                    shape = RoundedCornerShape(11.dp),
                    color = lerp(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.surfaceContainerHigh, 0.92f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 3.dp)
                    ) {
                        StudioIconButton(
                            onClick = {
                                val nz = (zoomScale / 1.35f).coerceAtLeast(1f)
                                zoomScale = nz
                                panOffset = clampVowelPan(panOffset, nz, canvasSize.width.toFloat(), canvasSize.height.toFloat())
                            },
                            modifier = Modifier
                                .size(28.dp)
                                .then(if (DesktopAdaptiveState.isDesktopPlatform) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                                .testTag("vowel_zoom_out")
                        ) {
                            Icon(Icons.Default.Remove, contentDescription = S.acoustics.zoomOutVowelDesc, modifier = Modifier.size(15.dp))
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (zoomScale > 1.03f) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .then(if (DesktopAdaptiveState.isDesktopPlatform) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                                .studioClickable {
                                    zoomScale = 1f
                                    panOffset = Offset.Zero
                                }
                        ) {
                            Text(
                                text = if (zoomScale > 1.03f) String.format(Locale.US, "%.1fx 复位", zoomScale) else String.format(Locale.US, "%.1fx", zoomScale),
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = if (zoomScale > 1.03f) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                        StudioIconButton(
                            onClick = {
                                val nz = (zoomScale * 1.35f).coerceAtMost(3.5f)
                                zoomScale = nz
                                panOffset = clampVowelPan(panOffset, nz, canvasSize.width.toFloat(), canvasSize.height.toFloat())
                            },
                            modifier = Modifier
                                .size(28.dp)
                                .then(if (DesktopAdaptiveState.isDesktopPlatform) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                                .testTag("vowel_zoom_in")
                        ) {
                            Icon(Icons.Default.Add, contentDescription = S.acoustics.zoomInVowelDesc, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            // Selected Token Inspector Card + Single-Word Vowel Mode Override
            val sel = selectedToken
            var cachedSel by remember { mutableStateOf<NormalizedVowelToken?>(null) }
            if (sel != null) cachedSel = sel
            AnimatedVisibility(
                visible = sel != null,
                enter = StudioMotion.verticalPanelEnter,
                exit = StudioMotion.verticalPanelExit
            ) {
                val displaySel = sel ?: cachedSel
                if (displaySel != null) {
                    val isPlaying = playingWordId == displaySel.word.id
                    val currentWordOverride = remember(displaySel.word.id, displaySel.syllableIndex, vowelOverrideRevision) {
                        VowelGlideOverrideStore.getWordSyllableOverride(context, displaySel.word.id, displaySel.syllableIndex)
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = lerp(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.primaryContainer, 0.28f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.36f)),
                        shadowElevation = 0.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    val titleStr = if (displaySel.wordSyllableCount > 1) {
                                        S.acoustics.selectedSyllableDetailFormat.withArgs(
                                            "word" to displaySel.word.text,
                                            "index" to displaySel.syllableIndex + 1,
                                            "syllable" to displaySel.syllableLabel,
                                            "group" to displaySel.groupLabel
                                        )
                                    } else {
                                        S.acoustics.selectedWordOnlyDetailFormat.withArgs(
                                            "word" to displaySel.word.text,
                                            "group" to displaySel.groupLabel
                                        )
                                    }
                                    Text(
                                        text = titleStr,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = displaySel.trajectorySummary,
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                MacroStudioActionButton(
                                    onClick = { onPlayWord(displaySel.word) },
                                    isPrimary = isPlaying
                                ) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        text = if (isPlaying) S.common.stop else S.common.playback,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))

                            VowelTypeManualOverrideRow(
                                titleLabel = "单字韵母判定",
                                currentOverride = currentWordOverride,
                                onSelectOverride = { nextType ->
                                    VowelGlideOverrideStore.setWordSyllableOverride(
                                        context = context,
                                        wordId = displaySel.word.id,
                                        syllableIndex = displaySel.syllableIndex,
                                        overrideType = nextType
                                    )
                                }
                            )
                        }
                    }
                }
            }

            // Interactive Rime / Vowel Group Solo Chips + Group-Level Manual Override
            if (groupLegendEntries.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = S.acoustics.tapRimeGroupHint,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    groupLegendEntries.forEach { (gKey, gLabel, count) ->
                        val col = groupColorMap[gKey] ?: chartPalette[0]
                        val selected = soloGroupKey == gKey
                        val grpOverridden = remember(projectId, gKey, vowelOverrideRevision) {
                            VowelGlideOverrideStore.getGroupOverride(context, projectId, gKey)
                        }
                        MacroRhymeGroupChip(
                            label = gLabel,
                            count = count,
                            accentColor = col,
                            selected = selected,
                            overrideBadge = when (grpOverridden) {
                                VowelGlideType.MONOPHTHONG -> "单"
                                VowelGlideType.DIPHTHONG -> "复"
                                VowelGlideType.TRIPHTHONG -> "三"
                                null -> null
                            },
                            onClick = {
                                soloGroupKey = if (soloGroupKey == gKey) null else gKey
                            }
                        )
                    }
                }

                val activeSoloEntry = groupLegendEntries.find { it.first == soloGroupKey }
                var cachedSoloEntry by remember { mutableStateOf<Triple<String, String, Int>?>(null) }
                if (activeSoloEntry != null) cachedSoloEntry = activeSoloEntry
                AnimatedVisibility(
                    visible = activeSoloEntry != null,
                    enter = StudioMotion.verticalPanelEnter,
                    exit = StudioMotion.verticalPanelExit
                ) {
                    val displaySolo = activeSoloEntry ?: cachedSoloEntry
                    if (displaySolo != null) {
                        val (gKey, gLabel, _) = displaySolo
                        val currentGroupOverride = remember(projectId, gKey, vowelOverrideRevision) {
                            VowelGlideOverrideStore.getGroupOverride(context, projectId, gKey)
                        }
                        VowelOverrideBarSurface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                                .testTag("macro_group_vowel_override_bar")
                        ) {
                            VowelTypeManualOverrideRow(
                                titleLabel = "「$gLabel」整组韵母判定",
                                currentOverride = currentGroupOverride,
                                onSelectOverride = { nextType ->
                                    VowelGlideOverrideStore.setGroupOverride(
                                        context = context,
                                        projectId = projectId,
                                        groupKeyOrName = gKey,
                                        overrideType = nextType
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MacroRhymeGroupChip(
    label: String,
    count: Int,
    accentColor: Color,
    selected: Boolean,
    overrideBadge: String?,
    onClick: () -> Unit
) {
    val isDesktop = DesktopAdaptiveState.isDesktopPlatform
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered = if (isDesktop) interactionSource.collectIsHoveredAsState().value else false
    val isPressed by interactionSource.collectIsPressedAsState()
    val cs = MaterialTheme.colorScheme

    val bgColor by animateColorAsState(
        targetValue = when {
            selected -> lerp(cs.surface, accentColor, 0.16f)
            isHovered -> lerp(cs.surface, accentColor, 0.08f)
            else -> cs.surface
        },
        animationSpec = tween(140),
        label = "RhymeChipBg"
    )
    val borderCol by animateColorAsState(
        targetValue = when {
            selected -> accentColor
            isHovered -> accentColor.copy(alpha = 0.65f)
            else -> cs.outlineVariant.copy(alpha = 0.55f)
        },
        animationSpec = tween(140),
        label = "RhymeChipBorder"
    )
    val scale by animateFloatAsState(
        targetValue = when {
            isPressed -> 0.96f
            isHovered && isDesktop -> 1.015f
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 640f),
        label = "RhymeChipScale"
    )

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        border = BorderStroke(if (selected) 1.4.dp else 1.dp, borderCol),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(10.dp))
            .hoverable(interactionSource)
            .then(if (isDesktop) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .studioClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(modifier = Modifier.size(8.dp).background(accentColor, CircleShape))
            Text(
                text = "$label ($count)",
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = cs.onSurface,
                maxLines = 1,
                softWrap = false
            )
            if (overrideBadge != null) {
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = lerp(cs.surface, accentColor, 0.22f)
                ) {
                    Text(
                        text = "定$overrideBadge",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = accentColor,
                        modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.dp)
                    )
                }
            }
        }
    }
}

/**
 * Collision-aware Canvas text label drawer with Level-of-Detail (LOD) culling:
 * tries 4 candidate offsets around [anchor]; if all 4 collide with already-placed labels and
 * [forceDraw] is false, cleanly skips drawing the text so high-density charts never turn into a blur!
 */
private fun DrawScope.drawNonOverlappingLabel(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    labelLayoutCache: MutableMap<String, TextLayoutResult>,
    text: String,
    anchor: Offset,
    color: Color,
    placedBoxes: MutableList<androidx.compose.ui.geometry.Rect>,
    forceDraw: Boolean
) {
    if (anchor.x !in 0f..size.width || anchor.y !in 0f..size.height) return

    val layout = labelLayoutCache.getOrPut(text) {
        textMeasurer.measure(
            text = text,
            style = VOWEL_LABEL_TEXT_STYLE
        )
    }
    val tw = layout.size.width.toFloat()
    val th = layout.size.height.toFloat()
    val margin = 3.dp.toPx()

    val candidates = arrayOf(
        Offset(anchor.x + 6.dp.toPx(), anchor.y - th * 0.5f),
        Offset(anchor.x - tw - 6.dp.toPx(), anchor.y - th * 0.5f),
        Offset(anchor.x - tw * 0.5f, anchor.y - th - 5.dp.toPx()),
        Offset(anchor.x - tw * 0.5f, anchor.y + 5.dp.toPx())
    )

    for (cand in candidates) {
        val cx = cand.x.coerceIn(2f, (size.width - tw - 2f).coerceAtLeast(2f))
        val cy = cand.y.coerceIn(2f, (size.height - th - 2f).coerceAtLeast(2f))
        val rect = androidx.compose.ui.geometry.Rect(
            left = cx - margin,
            top = cy - margin,
            right = cx + tw + margin,
            bottom = cy + th + margin
        )
        val collides = placedBoxes.any { it.overlaps(rect) }
        if (!collides) {
            placedBoxes.add(rect)
            drawText(textLayoutResult = layout, color = color, topLeft = Offset(cx, cy))
            return
        }
    }

    if (forceDraw) {
        val fallback = candidates[0]
        val cx = fallback.x.coerceIn(2f, (size.width - tw - 2f).coerceAtLeast(2f))
        val cy = fallback.y.coerceIn(2f, (size.height - th - 2f).coerceAtLeast(2f))
        drawText(textLayoutResult = layout, color = color, topLeft = Offset(cx, cy))
    }
}
