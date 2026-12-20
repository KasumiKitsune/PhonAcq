package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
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
import com.example.ui.components.StudioActionPill
import com.example.ui.components.StudioActionPillStyle
import com.example.ui.components.studioClickable
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioMotion
import com.example.ui.components.StudioSegmentedControl
import com.example.ui.theme.LocalPhonAcqExtendedColors
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import com.example.ui.components.StudioIconButton
import com.example.ui.components.studioClickable

private const val ELLIPSE_SEGMENTS = 40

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
    isDesktopExpanded: Boolean = false,
    zoomScaleState: MutableState<Float> = remember { mutableFloatStateOf(1f) },
    panOffsetState: MutableState<Offset> = remember { mutableStateOf(Offset.Zero) },
    onOuterBodyRecompose: (() -> Unit)? = null
) {
    if (onOuterBodyRecompose != null) {
        SideEffect(onOuterBodyRecompose)
    }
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

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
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
                StudioSegmentedControl(
                    options = listOf(
                        if (isDesktopExpanded) "Bark 感知" else "Bark",
                        if (isDesktopExpanded) "Hz 物理" else "Hz"
                    ),
                    selectedIndex = if (useBarkScale) 0 else 1,
                    onOptionSelected = { idx -> useBarkScale = idx == 0 },
                    compact = true,
                    fillMaxWidth = false
                )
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
                StudioSegmentedControl(
                    options = listOf(
                        S.acoustics.chipAllTokens.withArgs("count" to allTokens.size),
                        S.acoustics.chipMonophthongs.withArgs("count" to monoCount),
                        S.acoustics.chipDiphthongs.withArgs("count" to glideCount)
                    ),
                    selectedIndex = glideFilter.coerceIn(0, 2),
                    onOptionSelected = { idx -> glideFilter = idx },
                    optionTestTags = listOf(null, "vowel_filter_monophthong", "vowel_filter_diphthong"),
                    compact = true,
                    fillMaxWidth = false,
                    modifier = Modifier.align(Alignment.CenterVertically)
                )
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

            // Keep reusable scratch geometry, hit targets, and canvas size outside Snapshot state
            val scratch = remember { VowelCanvasScratchBuffers() }
            val canvasSizeHolder = remember { CanvasIntSizeHolder() }
            val latestZoomState by rememberUpdatedState(zoomScaleState)
            val latestPanState by rememberUpdatedState(panOffsetState)
            val latestOnPlayWord by rememberUpdatedState(onPlayWord)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isDesktopExpanded) 396.dp else 292.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(10.dp)
                        .onSizeChanged { canvasSizeHolder.size = it }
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
                                val nearestTok = scratch.hitTargets.findNearest(tapOffset.x, tapOffset.y, hitRadiusPx)
                                if (nearestTok != null) {
                                    selectedToken = nearestTok
                                    latestOnPlayWord(nearestTok.word)
                                } else {
                                    selectedToken = null
                                }
                            }
                        }
                ) {
                    val zoomScale = zoomScaleState.value
                    val panOffset = panOffsetState.value
                    val hitTargets = scratch.hitTargets
                    hitTargets.clear()
                    scratch.labelPlacer.reset(size.width, size.height)

                    val cullMarginPx = 16.dp.toPx()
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
                    val trapPath = scratch.trapezoidPath
                    trapPath.reset()
                    trapPath.moveTo(pI.x, pI.y)
                    trapPath.lineTo(pU.x, pU.y)
                    trapPath.lineTo(pO.x, pO.y)
                    trapPath.lineTo(pA.x, pA.y)
                    trapPath.lineTo(pAE.x, pAE.y)
                    trapPath.close()
                    drawPath(
                        path = trapPath,
                        color = boundaryColor,
                        style = Stroke(width = 1.2.dp.toPx(), pathEffect = VOWEL_TRAPEZOID_DASH)
                    )

                    // 2. Draw 1-Sigma Confidence Ellipses when enabled (and glideFilter != 2)
                    if (aggregateEllipsesMode && glideFilter != 2) {
                        val ellipsePath = scratch.ellipsePath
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
                                drawVowelCanvasLabel(
                                    textMeasurer = textMeasurer,
                                    labelLayoutCache = labelLayoutCache,
                                    text = lblText,
                                    anchorX = centerPx.x,
                                    anchorY = centerPx.y,
                                    color = col,
                                    scratch = scratch,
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
                                if (isBoundsInViewport(
                                        minX = min(fromPt.x, toPt.x),
                                        minY = min(fromPt.y, toPt.y),
                                        maxX = max(fromPt.x, toPt.x),
                                        maxY = max(fromPt.y, toPt.y),
                                        viewportWidth = size.width,
                                        viewportHeight = size.height,
                                        marginPx = cullMarginPx
                                    )
                                ) {
                                    drawInterSyllableDashedLink(
                                        from = fromPt,
                                        to = toPt,
                                        color = if (isSelectedWord) polyLinkHighlightColor else polyLinkColor,
                                        arrowPath = scratch.arrowPath
                                    )
                                }
                            }
                        }
                    }

                    // 3. Draw Individual Monophthongs & Diphthong/Triphthong Smooth Arrow Trajectories
                    val diphthongsShownPerGroup = scratch.diphthongsShownPerGroup
                    diphthongsShownPerGroup.clear()
                    val glideX = scratch.glidePointsX
                    val glideY = scratch.glidePointsY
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
                            if (!isPointInViewport(pt.x, pt.y, size.width, size.height, cullMarginPx)) {
                                return@forEach
                            }
                            if (pt.x in -10f..(size.width + 10f) && pt.y in -10f..(size.height + 10f)) {
                                hitTargets.add(pt.x, pt.y, tok)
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
                                drawVowelCanvasLabel(
                                    textMeasurer = textMeasurer,
                                    labelLayoutCache = labelLayoutCache,
                                    text = tok.displayLabel,
                                    anchorX = pt.x,
                                    anchorY = pt.y,
                                    color = onSurfaceColor,
                                    scratch = scratch,
                                    forceDraw = isSelected
                                )
                            }
                        } else {
                            val grpShown = diphthongsShownPerGroup.getOrDefault(tok.groupKey, 0)
                            val showFullArrow = expandDetails || grpShown < 3 || filteredTokens.size <= 24
                            diphthongsShownPerGroup[tok.groupKey] = grpShown + 1

                            if (showFullArrow) {
                                val ptCount: Int
                                if (tok.anchorsHz.size >= 4) {
                                    ptCount = 4
                                    val a0 = tok.anchorsHz[0]
                                    val a1 = tok.anchorsHz[tok.anchorsHz.size / 3]
                                    val a2 = tok.anchorsHz[(tok.anchorsHz.size * 2) / 3]
                                    val a3 = tok.anchorsHz.last()
                                    val p0 = mapHz(a0.first.toFloat(), a0.second.toFloat())
                                    val p1 = mapHz(a1.first.toFloat(), a1.second.toFloat())
                                    val p2 = mapHz(a2.first.toFloat(), a2.second.toFloat())
                                    val p3 = mapHz(a3.first.toFloat(), a3.second.toFloat())
                                    glideX[0] = p0.x; glideY[0] = p0.y
                                    glideX[1] = p1.x; glideY[1] = p1.y
                                    glideX[2] = p2.x; glideY[2] = p2.y
                                    glideX[3] = p3.x; glideY[3] = p3.y
                                } else {
                                    ptCount = 3
                                    val p0 = mapHz(tok.onsetF1Hz.toFloat(), tok.onsetF2Hz.toFloat())
                                    val p1 = mapHz(tok.nucleusF1Hz.toFloat(), tok.nucleusF2Hz.toFloat())
                                    val p2 = mapHz(tok.targetF1Hz.toFloat(), tok.targetF2Hz.toFloat())
                                    glideX[0] = p0.x; glideY[0] = p0.y
                                    glideX[1] = p1.x; glideY[1] = p1.y
                                    glideX[2] = p2.x; glideY[2] = p2.y
                                }
                                var minX = glideX[0]
                                var maxX = glideX[0]
                                var minY = glideY[0]
                                var maxY = glideY[0]
                                for (idx in 1 until ptCount) {
                                    val gx = glideX[idx]
                                    val gy = glideY[idx]
                                    if (gx < minX) minX = gx
                                    if (gx > maxX) maxX = gx
                                    if (gy < minY) minY = gy
                                    if (gy > maxY) maxY = gy
                                }
                                if (!isBoundsInViewport(minX, minY, maxX, maxY, size.width, size.height, cullMarginPx)) {
                                    return@forEach
                                }

                                val lastIdx = ptCount - 1
                                val midIdx = ptCount / 2
                                val endX = glideX[lastIdx]
                                val endY = glideY[lastIdx]
                                val midX = glideX[midIdx]
                                val midY = glideY[midIdx]
                                if (endX in -10f..(size.width + 10f) && endY in -10f..(size.height + 10f)) {
                                    hitTargets.add(endX, endY, tok)
                                }
                                if (midX in -10f..(size.width + 10f) && midY in -10f..(size.height + 10f)) {
                                    hitTargets.add(midX, midY, tok)
                                }

                                val alpha = when {
                                    isSelected -> 1f
                                    isDim -> 0.12f
                                    else -> 0.86f
                                }
                                val path = buildSmoothVowelCurvePath(glideX, glideY, ptCount, scratch.curvePath)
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
                                val startPt = Offset(glideX[0], glideY[0])
                                drawCircle(color = vowelPlotSurfaceColor.copy(alpha = alpha), radius = 3.2.dp.toPx(), center = startPt)
                                drawCircle(
                                    color = col.copy(alpha = alpha),
                                    radius = 3.2.dp.toPx(),
                                    center = startPt,
                                    style = Stroke(width = 1.6.dp.toPx())
                                )
                                drawDirectedArrowHead(
                                    from = Offset(glideX[lastIdx - 1], glideY[lastIdx - 1]),
                                    to = Offset(endX, endY),
                                    color = col.copy(alpha = alpha),
                                    headLenPx = 8.2.dp.toPx(),
                                    headHalfWidthPx = 4.4.dp.toPx(),
                                    outPath = scratch.arrowPath
                                )
                                if (!isDim) {
                                    drawVowelCanvasLabel(
                                        textMeasurer = textMeasurer,
                                        labelLayoutCache = labelLayoutCache,
                                        text = tok.displayLabel,
                                        anchorX = glideX[0],
                                        anchorY = glideY[0],
                                        color = col,
                                        scratch = scratch,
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

                // Accessible Zoom Controls (+ / - / Reset) isolated in dedicated child composable
                MacroVowelZoomControls(
                    zoomScaleState = zoomScaleState,
                    panOffsetState = panOffsetState,
                    canvasSizeProvider = { canvasSizeHolder.size },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                )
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
                        shape = MaterialTheme.shapes.medium,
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
                                StudioActionPill(
                                    onClick = { onPlayWord(displaySel.word) },
                                    style = if (isPlaying) StudioActionPillStyle.Primary else StudioActionPillStyle.Tonal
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
        animationSpec = StudioMotion.microTween(),
        label = "RhymeChipBg"
    )
    val borderCol by animateColorAsState(
        targetValue = when {
            selected -> accentColor
            isHovered -> accentColor.copy(alpha = 0.65f)
            else -> cs.outlineVariant.copy(alpha = 0.55f)
        },
        animationSpec = StudioMotion.microTween(),
        label = "RhymeChipBorder"
    )
    val scale by animateFloatAsState(
        targetValue = when {
            isPressed -> 0.96f
            isHovered && isDesktop -> 1.015f
            else -> 1f
        },
        animationSpec = StudioMotion.tactileSpring(),
        label = "RhymeChipScale"
    )

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = bgColor,
        border = BorderStroke(if (selected) 1.4.dp else 1.dp, borderCol),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(MaterialTheme.shapes.medium)
            .hoverable(interactionSource)
            .then(if (isDesktop) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .studioClickable(
                shape = MaterialTheme.shapes.small,
                interactionSource = interactionSource,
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
                    shape = MaterialTheme.shapes.extraSmall,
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

@Composable
private fun MacroVowelZoomControls(
    zoomScaleState: MutableState<Float>,
    panOffsetState: MutableState<Offset>,
    canvasSizeProvider: () -> IntSize,
    modifier: Modifier = Modifier
) {
    val isZoomed by remember(zoomScaleState) {
        derivedStateOf { zoomScaleState.value > 1.03f }
    }
    val zoomLabel by remember(zoomScaleState) {
        derivedStateOf {
            val z = zoomScaleState.value
            if (z > 1.03f) String.format(Locale.US, "%.1fx 复位", z) else String.format(Locale.US, "%.1fx", z)
        }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = lerp(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.surfaceContainerHigh, 0.92f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 0.dp,
        modifier = modifier
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 3.dp)
        ) {
            StudioIconButton(
                onClick = {
                    val nz = (zoomScaleState.value / 1.35f).coerceAtLeast(1f)
                    zoomScaleState.value = nz
                    val cSize = canvasSizeProvider()
                    panOffsetState.value = clampVowelPan(panOffsetState.value, nz, cSize.width.toFloat(), cSize.height.toFloat())
                },
                modifier = Modifier
                    .size(28.dp)
                    .then(if (DesktopAdaptiveState.isDesktopPlatform) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                    .testTag("vowel_zoom_out")
            ) {
                Icon(Icons.Default.Remove, contentDescription = S.acoustics.zoomOutVowelDesc, modifier = Modifier.size(15.dp))
            }
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = if (isZoomed) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                modifier = Modifier
                    .clip(MaterialTheme.shapes.extraSmall)
                    .then(if (DesktopAdaptiveState.isDesktopPlatform) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                    .studioClickable {
                        zoomScaleState.value = 1f
                        panOffsetState.value = Offset.Zero
                    }
            ) {
                Text(
                    text = zoomLabel,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = if (isZoomed) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }
            StudioIconButton(
                onClick = {
                    val nz = (zoomScaleState.value * 1.35f).coerceAtMost(3.5f)
                    zoomScaleState.value = nz
                    val cSize = canvasSizeProvider()
                    panOffsetState.value = clampVowelPan(panOffsetState.value, nz, cSize.width.toFloat(), cSize.height.toFloat())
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
