package com.example.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.audio.*
import com.example.data.Speaker
import com.example.data.Word
import com.example.i18n.S
import com.example.i18n.withArgs
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioHorizontalScrollStrip
import com.example.ui.theme.LocalPhonAcqExtendedColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.*
import com.example.ui.components.StudioFilledTonalIconButton
import com.example.ui.components.studioClickable

/**
 * Dual-layer Tone Summary Banner showing Corpus Canonical Tone Category alongside Raw Token Value,
 * plus Checked Tone (入声/促声) badge and Sandhi/Outlier alert when applicable.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SingleWordCanonicalToneBanner(
    analysis: AcousticAnalyzer.PhoneticAcousticResult,
    canonicalMember: CanonicalToneMember?,
    modifier: Modifier = Modifier
) {
    if (!analysis.isValidVoiced) return

    val isPolysyllabic = analysis.segmentCount > 1
    val canonicalChao = canonicalMember?.canonicalChao?.ifBlank { analysis.canonicalToneNumbers }
        ?: analysis.canonicalToneNumbers
    val canonicalName = canonicalMember?.canonicalCategoryName?.ifBlank { analysis.canonicalToneName }
        ?: analysis.canonicalToneName
    val isOutlier = canonicalMember?.isOutlier ?: analysis.isToneOutlier

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (isPolysyllabic) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.primary
                    ) {
                        Text(
                            text = S.acoustics.polysyllableSandhiHeader.withArgs(
                                "count" to analysis.segmentCount,
                                "chao" to analysis.chaoToneNumbers
                            ),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    for (idx in 0 until analysis.segmentCount) {
                        val rawLbl = analysis.segments.getOrNull(idx)?.label?.ifBlank { null }
                            ?: S.common.syllableFallback.withArgs("index" to idx + 1)
                        val tNum = analysis.syllableToneNumbers.getOrNull(idx) ?: "--"
                        val isNeutral = analysis.syllableNeutralFlags.getOrElse(idx) { false }
                        val isChecked = analysis.syllableCheckedFlags.getOrElse(idx) { false }
                        val vMs = analysis.syllableVoicedMs.getOrElse(idx) { 0 }
                        val tagSuffix = when {
                            isNeutral -> S.acoustics.neutralShortLabel
                            isChecked -> S.acoustics.checkedShortLabel
                            else -> ""
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = when {
                                isNeutral -> MaterialTheme.colorScheme.secondaryContainer
                                isChecked -> MaterialTheme.colorScheme.tertiaryContainer
                                else -> MaterialTheme.colorScheme.surface
                            }
                        ) {
                            Text(
                                text = "${circledSyllableBadge(idx + 1)} $rawLbl [$tNum$tagSuffix]" +
                                    if (vMs > 0) " ${vMs}ms" else "",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = when {
                                    isNeutral -> MaterialTheme.colorScheme.onSecondaryContainer
                                    isChecked -> MaterialTheme.colorScheme.onTertiaryContainer
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (canonicalChao.isNotBlank()) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.primary
                        ) {
                            Text(
                                text = S.acoustics.corpusCanonicalBelongsPrefix.withArgs(
                                    "label" to canonicalName.ifBlank {
                                        S.acoustics.canonicalToneFallbackLabel.withArgs("chao" to canonicalChao)
                                    }
                                ),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        val durType = if (analysis.isCheckedTone) S.acoustics.checkedShortToneTag else S.acoustics.smoothToneTag
                        val voicedText = if (analysis.voicedDurationMs > 0) {
                            S.acoustics.voicedRimeDurationSegment.withArgs("ms" to analysis.voicedDurationMs)
                        } else ""
                        Text(
                            text = S.acoustics.tokenMeasuredLine.withArgs(
                                "chao" to analysis.chaoToneNumbers,
                                "durType" to durType,
                                "voicedText" to voicedText
                            ),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    if (analysis.isCheckedTone) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = S.acoustics.checkedShortRimeBadge,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    if (isOutlier) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = S.acoustics.outlierDeviationWarning,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

fun circledSyllableBadge(idx1Based: Int): String {
    val badges = arrayOf("①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧")
    return if (idx1Based in 1..badges.size) badges[idx1Based - 1] else "($idx1Based)"
}

private data class SpectrogramAudioMeta(
    val exists: Boolean,
    val lastModified: Long,
    val length: Long
)

/**
 * Wideband Spectrogram (0..5000 Hz) + F1/F2/F3 Formant Track + F0 Pitch Track + Active Core Window
 * with live synchronized audio playback cursor.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SingleWordWidebandSpectrogramCard(
    audioFile: File?,
    speakerGender: String?,
    pitchRange: Pair<Float, Float>?,
    isPlaying: Boolean,
    onTogglePlay: (() -> Unit)?,
    segments: List<AcousticAnalyzer.SegmentInterval> = emptyList(),
    modifier: Modifier = Modifier,
    pitchCalibrationVersion: Long = 0L,
    playbackTimeProvider: (() -> Double?)? = null,
    onStopPlayback: (() -> Unit)? = null,
    audioRefreshKey: Long = 0L
) {
    var showFormants by remember { mutableStateOf(true) }
    var showPitchTrack by remember { mutableStateOf(true) }
    var showCoreWindow by remember { mutableStateOf(true) }
    val specTextMeasurer = rememberTextMeasurer()
    val specDensity = LocalDensity.current
    val specLabelLayoutCache = remember(specTextMeasurer, specDensity) {
        mutableMapOf<String, TextLayoutResult>()
    }

    val latestIsPlaying by rememberUpdatedState(isPlaying)
    val latestOnStopPlayback by rememberUpdatedState(onStopPlayback)
    DisposableEffect(Unit) {
        onDispose {
            if (latestIsPlaying) {
                latestOnStopPlayback?.invoke()
            }
        }
    }

    val audioMeta by produceState<SpectrogramAudioMeta?>(
        initialValue = if (audioFile == null) SpectrogramAudioMeta(false, 0L, 0L) else null,
        keys = arrayOf(audioFile?.absolutePath, pitchCalibrationVersion, audioRefreshKey)
    ) {
        value = if (audioFile == null) {
            SpectrogramAudioMeta(false, 0L, 0L)
        } else {
            withContext(Dispatchers.IO) {
                val exists = audioFile.exists()
                SpectrogramAudioMeta(
                    exists = exists,
                    lastModified = if (exists) audioFile.lastModified() else 0L,
                    length = if (exists) audioFile.length() else 0L
                )
            }
        }
    }

    val specData by produceState<WidebandSpectrogramData?>(
        initialValue = null,
        keys = arrayOf(
            audioFile?.absolutePath,
            audioMeta,
            speakerGender,
            pitchRange,
            pitchCalibrationVersion
        )
    ) {
        val meta = audioMeta
        value = if (audioFile == null || meta == null || !meta.exists) {
            null
        } else {
            withContext(Dispatchers.Default) {
                FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
                    file = audioFile,
                    speakerGender = speakerGender,
                    pitchRange = pitchRange
                )
            }
        }
    }

    // Track real-time playback cursor progress synced to MediaPlayer + VSync without recomposing the card
    var playProgressSec by remember { mutableFloatStateOf(-1f) }
    LaunchedEffect(isPlaying, specData) {
        val data = specData
        if (isPlaying && data != null && data.durationSec > 0.05f) {
            val provider = playbackTimeProvider
            if (provider != null) {
                val startNs = withFrameNanos { it }
                val initialVmSec = provider()
                var hasLiveTick = false
                var anchorVmSec = -1f
                var anchorNs = startNs
                while (isPlaying) {
                    val nowNs = withFrameNanos { it }
                    val vmSec = provider()
                    if (vmSec != null && vmSec.isFinite() && vmSec >= 0.0) {
                        val vmSecF = vmSec.toFloat()
                        if (!hasLiveTick && (vmSec != initialVmSec || nowNs - startNs >= 150_000_000L)) {
                            hasLiveTick = true
                            anchorVmSec = vmSecF
                            anchorNs = nowNs
                        } else if (hasLiveTick && abs(vmSecF - anchorVmSec) > 0.0005f) {
                            anchorVmSec = vmSecF
                            anchorNs = nowNs
                        }
                        if (hasLiveTick) {
                            val interp = anchorVmSec + ((nowNs - anchorNs) / 1_000_000_000f).coerceIn(0f, 0.045f)
                            playProgressSec = interp.coerceIn(0f, data.durationSec)
                        }
                    } else {
                        val elapsedSec = (nowNs - startNs) / 1_000_000_000f
                        playProgressSec = elapsedSec.coerceAtMost(data.durationSec)
                    }
                }
            } else {
                val startNs = withFrameNanos { it }
                while (isPlaying) {
                    val nowNs = withFrameNanos { it }
                    val elapsedSec = (nowNs - startNs) / 1_000_000_000f
                    playProgressSec = elapsedSec.coerceAtMost(data.durationSec)
                    if (elapsedSec > data.durationSec + 0.08f) break
                }
            }
        } else {
            playProgressSec = -1f
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("single_word_spectrogram_card")
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = S.acoustics.widebandTitle,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = S.acoustics.widebandLongDescription,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (onTogglePlay != null && audioMeta?.exists == true) {
                    StudioFilledTonalIconButton(
                        onClick = onTogglePlay,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("spectrogram_play_button")
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) S.acoustics.stopListenDesc else S.acoustics.syncPlaySpectrogramDesc,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StudioFilterChip(
                    selected = showFormants,
                    onClick = { showFormants = !showFormants },
                    labelText = S.acoustics.formantTrackLegend,
                    modifier = Modifier.testTag("toggle_spectrogram_formants")
                )
                StudioFilterChip(
                    selected = showPitchTrack,
                    onClick = { showPitchTrack = !showPitchTrack },
                    labelText = S.acoustics.f0TrackLegend,
                    modifier = Modifier.testTag("toggle_spectrogram_f0")
                )
                StudioFilterChip(
                    selected = showCoreWindow,
                    onClick = { showCoreWindow = !showCoreWindow },
                    labelText = S.acoustics.rimeWindowLegend,
                    modifier = Modifier.testTag("toggle_spectrogram_core_window")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            val data = specData
            val colorScheme = MaterialTheme.colorScheme
            val isDark = colorScheme.surface.luminance() < 0.4f
            val specBg = remember(colorScheme, isDark) {
                if (isDark) {
                    lerp(colorScheme.surfaceContainerLowest, colorScheme.primaryContainer, 0.12f)
                } else {
                    lerp(colorScheme.surface, colorScheme.primaryContainer, 0.14f)
                }
            }
            val specPalette = remember(colorScheme, isDark, specBg) {
                val lowTone = if (isDark) {
                    lerp(specBg, colorScheme.primaryContainer, 0.88f)
                } else {
                    lerp(colorScheme.secondaryContainer, colorScheme.primaryContainer, 0.72f)
                }
                val midTone = if (isDark) {
                    lerp(colorScheme.primaryContainer, colorScheme.primary, 0.86f)
                } else {
                    lerp(colorScheme.primaryContainer, colorScheme.primary, 0.84f)
                }
                val peakTone = if (isDark) {
                    lerp(colorScheme.primary, colorScheme.onPrimaryContainer, 0.70f)
                } else {
                    lerp(colorScheme.primary, colorScheme.onPrimaryContainer, 0.86f)
                }
                Array(64) { idx ->
                    val u = idx / 63f
                    when {
                        u < 0.36f -> lerp(specBg, lowTone, u / 0.36f)
                        u < 0.74f -> lerp(lowTone, midTone, (u - 0.36f) / 0.38f)
                        else -> lerp(midTone, peakTone, (u - 0.74f) / 0.26f)
                    }
                }
            }
            val gridLineColor = colorScheme.outline.copy(alpha = if (isDark) 0.26f else 0.22f)
            val coreWinFill = colorScheme.tertiaryContainer.copy(alpha = if (isDark) 0.22f else 0.28f)
            val coreWinStroke = colorScheme.tertiary.copy(alpha = 0.88f)
            val specChartPalette = LocalPhonAcqExtendedColors.current.chartPalette
            val f1Col = remember(colorScheme, specChartPalette) {
                lerp(specChartPalette[1], colorScheme.error, 0.22f)
            }
            val f2Col = remember(colorScheme, specChartPalette) {
                lerp(specChartPalette[4], colorScheme.tertiary, 0.18f)
            }
            val f3Col = remember(colorScheme, specChartPalette) {
                lerp(specChartPalette[3], colorScheme.secondary, 0.18f)
            }
            val f0Color = remember(colorScheme, specChartPalette) {
                lerp(specChartPalette[5], colorScheme.primary, 0.20f)
            }
            val cursorColor = colorScheme.tertiary

            val specBitmapEntry by produceState<Pair<android.graphics.Bitmap, ImageBitmap>?>(
                initialValue = null,
                keys = arrayOf(data, specBg, specPalette)
            ) {
                if (data == null) {
                    value = null
                    return@produceState
                }
                val built = withContext(Dispatchers.Default) {
                    val cols = data.timeCols.coerceIn(1, 1024)
                    val bins = data.freqBins.coerceIn(1, 512)
                    val bgArgb = specBg.toArgb()
                    val paletteArgb = IntArray(specPalette.size) { specPalette[it].toArgb() }
                    val pixels = IntArray(cols * bins) { bgArgb }
                    val grid = data.normalizedDbGrid
                    for (c in 0 until cols) {
                        val colBase = c * bins
                        for (b in 0 until bins) {
                            val idx = colBase + b
                            if (idx < grid.size) {
                                val v = grid[idx]
                                if (v.isFinite() && v > 0.05f) {
                                    val norm = ((v - 0.05f) / 0.95f).coerceIn(0f, 1f).pow(1.12f)
                                    val lutIdx = (norm * 63f).toInt().coerceIn(0, 63)
                                    val row = bins - 1 - b
                                    pixels[row * cols + c] = paletteArgb[lutIdx]
                                }
                            }
                        }
                    }
                    val rawBmp = android.graphics.Bitmap.createBitmap(
                        pixels,
                        cols,
                        bins,
                        android.graphics.Bitmap.Config.ARGB_8888
                    )
                    rawBmp to rawBmp.asImageBitmap()
                }
                value = built
                awaitDispose {
                    value = null
                }
            }

            if (data == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(168.dp)
                        .background(specBg, MaterialTheme.shapes.medium)
                        .border(1.dp, colorScheme.outlineVariant.copy(alpha = 0.45f), MaterialTheme.shapes.medium),
                    contentAlignment = Alignment.Center
                ) {
                    if (audioFile == null || audioMeta?.exists == false) {
                        Text(S.acoustics.noAudioForSpectrogram, fontSize = 12.sp, color = colorScheme.outline)
                    } else {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    }
                }
            } else {
                val maxFreqHz = data.maxFreqHz.coerceAtLeast(1000)
                val gridStepHz = if (maxFreqHz > 6500) 2000 else 1000
                val tickFreqsHz = remember(maxFreqHz, gridStepHz) {
                    buildList {
                        var hz = 0
                        while (hz <= maxFreqHz) {
                            add(hz)
                            hz += gridStepHz
                        }
                        if (last() != maxFreqHz && maxFreqHz - last() >= 400) {
                            add(maxFreqHz)
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(176.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left Frequency Axis aligned to exact Canvas freqToY mapping
                    Layout(
                        content = {
                            tickFreqsHz.forEach { hz ->
                                val label = when {
                                    hz == 0 -> "0"
                                    hz % 1000 == 0 -> "${hz / 1000}k"
                                    else -> String.format(Locale.US, "%.1fk", hz / 1000f)
                                }
                                Text(
                                    text = label,
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = colorScheme.outline,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(34.dp)
                    ) { measurables, constraints ->
                        val h = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                        val w = constraints.maxWidth
                        val maxFreqF = maxFreqHz.toFloat()
                        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeables.forEachIndexed { idx, placeable ->
                                val hz = tickFreqsHz[idx].toFloat()
                                val yCenter = (h - (hz / maxFreqF.coerceAtLeast(1f)) * h).coerceIn(2f, (h - 2f).coerceAtLeast(2f))
                                val topY = (yCenter - placeable.height * 0.5f)
                                    .roundToInt()
                                    .coerceIn(0, (constraints.maxHeight - placeable.height).coerceAtLeast(0))
                                val leftX = (w - placeable.width).coerceAtLeast(0)
                                placeable.placeRelative(leftX, topY)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(MaterialTheme.shapes.medium)
                            .background(specBg)
                            .border(1.dp, colorScheme.outlineVariant.copy(alpha = 0.45f), MaterialTheme.shapes.medium)
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            if (size.width < 8f || size.height < 8f || !size.width.isFinite() || !size.height.isFinite()) {
                                return@Canvas
                            }
                            val w = size.width
                            val h = size.height

                            // 1. Blit cached Material You wideband spectrogram bitmap in 1 GPU draw call
                            val cachedEntry = specBitmapEntry
                            if (cachedEntry != null && !cachedEntry.first.isRecycled) {
                                drawImage(
                                    image = cachedEntry.second,
                                    dstSize = IntSize(
                                        w.roundToInt().coerceAtLeast(1),
                                        h.roundToInt().coerceAtLeast(1)
                                    ),
                                    filterQuality = FilterQuality.Low
                                )
                            }

                            val winSpan = (data.windowEndSec - data.windowStartSec).let {
                                if (it.isFinite()) it.coerceAtLeast(0.02f) else 0.02f
                            }
                            val safeMaxFreq = maxFreqHz.coerceAtLeast(1).toFloat()
                            val maxYBound = (h - 2f).coerceAtLeast(2f)
                            fun timeToX(sec: Float): Float {
                                if (!sec.isFinite()) return 0f
                                val raw = ((sec - data.windowStartSec) / winSpan) * w
                                return if (raw.isFinite()) raw.coerceIn(0f, w) else 0f
                            }
                            fun freqToY(hz: Float): Float {
                                if (!hz.isFinite()) return maxYBound
                                val raw = h - (hz / safeMaxFreq) * h
                                return if (raw.isFinite()) raw.coerceIn(2f, maxYBound) else maxYBound
                            }

                            // Subtle horizontal kHz guide lines aligned with left axis ticks
                            var gridHz = gridStepHz
                            while (gridHz < maxFreqHz) {
                                val gy = freqToY(gridHz.toFloat())
                                drawLine(
                                    color = gridLineColor,
                                    start = Offset(0f, gy),
                                    end = Offset(w, gy),
                                    strokeWidth = 0.8.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
                                )
                                gridHz += gridStepHz
                            }

                            // 2. Highlight active vowel rime measurement core window (or multi-syllable boundaries)
                            if (showCoreWindow && segments.size <= 1) {
                                val cx0 = timeToX(data.coreStartSec)
                                val cx1 = timeToX(data.coreEndSec)
                                if (cx1 > cx0 + 4f) {
                                    drawRect(
                                        color = coreWinFill,
                                        topLeft = Offset(cx0, 0f),
                                        size = Size(cx1 - cx0, h)
                                    )
                                    val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 5f), 0f)
                                    drawLine(
                                        color = coreWinStroke,
                                        start = Offset(cx0, 0f),
                                        end = Offset(cx0, h),
                                        strokeWidth = 1.3.dp.toPx(),
                                        pathEffect = dash
                                    )
                                    drawLine(
                                        color = coreWinStroke,
                                        start = Offset(cx1, 0f),
                                        end = Offset(cx1, h),
                                        strokeWidth = 1.3.dp.toPx(),
                                        pathEffect = dash
                                    )
                                }
                            } else if (segments.size > 1) {
                                val sylDash = PathEffect.dashPathEffect(floatArrayOf(7f, 5f), 0f)
                                segments.forEachIndexed { idx, seg ->
                                    val sx0 = timeToX(seg.startSec.toFloat())
                                    val sx1 = timeToX(seg.endSec.toFloat())
                                    if (idx > 0 && sx0 in 2f..(w - 2f)) {
                                        drawLine(
                                            color = coreWinStroke,
                                            start = Offset(sx0, 0f),
                                            end = Offset(sx0, h),
                                            strokeWidth = 1.5.dp.toPx(),
                                            pathEffect = sylDash
                                        )
                                    }
                                    val midX = ((sx0 + sx1) * 0.5f).coerceIn(10f, (w - 28f).coerceAtLeast(10f))
                                    val badgeTxt = "${circledSyllableBadge(idx + 1)}${seg.label.take(2)}"
                                    val measured = specLabelLayoutCache.getOrPut(badgeTxt) {
                                        specTextMeasurer.measure(
                                            text = badgeTxt,
                                            style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                        )
                                    }
                                    drawRoundRect(
                                        color = specBg.copy(alpha = 0.85f),
                                        topLeft = Offset((midX - measured.size.width * 0.5f - 3.dp.toPx()).coerceAtLeast(2f), 3.dp.toPx()),
                                        size = Size(measured.size.width + 6.dp.toPx(), measured.size.height + 2.dp.toPx()),
                                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx(), 4.dp.toPx())
                                    )
                                    drawText(
                                        textLayoutResult = measured,
                                        color = coreWinStroke,
                                        topLeft = Offset((midX - measured.size.width * 0.5f).coerceAtLeast(5f), 4.dp.toPx())
                                    )
                                }
                            }

                            // 3. Overlay F1 / F2 / F3 Formant Tracks with crisp surface halo
                            if (showFormants && data.formantTrackPoints.isNotEmpty()) {
                                val pts = data.formantTrackPoints
                                val haloColor = specBg.copy(alpha = 0.90f)
                                fun drawFormantBand(selector: (FormantAnchorFrame) -> Int, col: Color, radiusDp: Float) {
                                    val path = Path()
                                    var started = false
                                    val dotCenters = ArrayList<Offset>(pts.size)
                                    pts.forEach { frame ->
                                        val hz = selector(frame)
                                        if (hz in 150..data.maxFreqHz) {
                                            val px = timeToX(frame.timeSec)
                                            val py = freqToY(hz.toFloat())
                                            val pt = Offset(px, py)
                                            dotCenters.add(pt)
                                            if (!started) {
                                                path.moveTo(px, py)
                                                started = true
                                            } else {
                                                path.lineTo(px, py)
                                            }
                                        }
                                    }
                                    if (started) {
                                        drawPath(
                                            path = path,
                                            color = haloColor,
                                            style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                                        )
                                        drawPath(
                                            path = path,
                                            color = col.copy(alpha = 0.90f),
                                            style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                                        )
                                    }
                                    dotCenters.forEach { pt ->
                                        drawCircle(
                                            color = haloColor,
                                            radius = (radiusDp + 1.2f).dp.toPx(),
                                            center = pt
                                        )
                                        drawCircle(
                                            color = col,
                                            radius = radiusDp.dp.toPx(),
                                            center = pt
                                        )
                                    }
                                }
                                drawFormantBand({ it.f3Hz }, f3Col, 2.3f)
                                drawFormantBand({ it.f2Hz }, f2Col, 2.8f)
                                drawFormantBand({ it.f1Hz }, f1Col, 3.0f)
                            }

                            // 4. Overlay F0 Pitch Track (mapped to right-side scale with protective halo)
                            if (showPitchTrack && data.pitchTrackHz.isNotEmpty()) {
                                val validPitches = data.pitchTrackHz.filter { it.isFinite() && it > 0f }
                                if (validPitches.isNotEmpty()) {
                                    val f0Floor = (validPitches.minOrNull()!! * 0.82f).coerceIn(55f, 130f)
                                    val f0Ceil = (validPitches.maxOrNull()!! * 1.18f).coerceIn(f0Floor + 80f, 500f)
                                    val f0Span = (f0Ceil - f0Floor).coerceAtLeast(1f)
                                    val pitchCount = minOf(data.pitchTrackHz.size, data.pitchTrackTimeSec.size)

                                    val pPath = Path()
                                    var penDown = false
                                    for (i in 0 until pitchCount) {
                                        val hz = data.pitchTrackHz[i]
                                        val tSec = data.pitchTrackTimeSec[i]
                                        if (hz.isFinite() && hz > 0f && tSec.isFinite()) {
                                            val px = timeToX(tSec)
                                            val norm = ((hz - f0Floor) / f0Span).coerceIn(0.05f, 0.95f)
                                            val py = h - norm * h
                                            if (!penDown) {
                                                pPath.moveTo(px, py)
                                                penDown = true
                                            } else {
                                                pPath.lineTo(px, py)
                                            }
                                        } else {
                                            penDown = false
                                        }
                                    }
                                    drawPath(
                                        path = pPath,
                                        color = specBg.copy(alpha = 0.82f),
                                        style = Stroke(width = 4.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                                    )
                                    drawPath(
                                        path = pPath,
                                        color = f0Color,
                                        style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                                    )
                                }
                            }

                        }

                        // 5. Isolated 60fps Live Playback Cursor Overlay (only redraws 2 lines, never invalidates spectrogram)
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            if (size.width < 8f || size.height < 8f || !size.width.isFinite() || !size.height.isFinite()) {
                                return@Canvas
                            }
                            val curSec = playProgressSec
                            if (curSec.isFinite() && curSec >= 0f) {
                                val winSpan = (data.windowEndSec - data.windowStartSec).let {
                                    if (it.isFinite()) it.coerceAtLeast(0.02f) else 0.02f
                                }
                                val rawCursorX = ((curSec - data.windowStartSec) / winSpan) * size.width
                                val cursorX = if (rawCursorX.isFinite()) rawCursorX.coerceIn(0f, size.width) else 0f
                                drawLine(
                                    color = specBg.copy(alpha = 0.75f),
                                    start = Offset(cursorX, 0f),
                                    end = Offset(cursorX, size.height),
                                    strokeWidth = 4.0.dp.toPx()
                                )
                                drawLine(
                                    color = cursorColor,
                                    start = Offset(cursorX, 0f),
                                    end = Offset(cursorX, size.height),
                                    strokeWidth = 2.2.dp.toPx()
                                )
                            }
                        }
                    }

                    // Right F0 Axis indicator
                    if (showPitchTrack) {
                        Spacer(modifier = Modifier.width(5.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxHeight()
                                .width(32.dp)
                                .padding(vertical = 2.dp),
                            verticalArrangement = Arrangement.SpaceBetween,
                            horizontalAlignment = Alignment.Start
                        ) {
                            Text(S.acoustics.f0HighLabel, fontSize = 8.sp, fontWeight = FontWeight.Bold, color = f0Color)
                            Text(S.acoustics.f0MidLabel, fontSize = 8.sp, color = f0Color.copy(alpha = 0.78f))
                            Text(S.acoustics.f0LowLabel, fontSize = 8.sp, fontWeight = FontWeight.Bold, color = f0Color)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 38.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = String.format(Locale.US, "%.0f ms", data.windowStartSec * 1000f),
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colorScheme.outline
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        LegendDotLabel(f1Col, "F1")
                        LegendDotLabel(f2Col, "F2")
                        LegendDotLabel(f3Col, "F3")
                        LegendDotLabel(f0Color, S.acoustics.f0LegendShort)
                    }
                    Text(
                        text = String.format(Locale.US, "%.0f ms", data.windowEndSec * 1000f),
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colorScheme.outline
                    )
                }
            }
        }
    }
}

@Composable
private fun LegendDotLabel(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(modifier = Modifier.size(6.dp).background(color, CircleShape))
        Text(label, fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private data class SpeakerLobanovParams(
    val m1: Float,
    val m2: Float,
    val safeS1: Float,
    val safeS2: Float
)

private fun computeSpeakerLobanovParams(projectId: Long, spk: Speaker?): SpeakerLobanovParams? {
    val spkId = spk?.id ?: return null
    val cachedRep = CorpusPhonologyAnalyzer.lookupCachedSpeakerReport(projectId, spkId) ?: return null
    val tokens = cachedRep.vowelTokens
    if (tokens.size < 5 || !cachedRep.lobanovValid) return null
    val n = tokens.size.toDouble()
    var sum1 = 0.0
    var sum2 = 0.0
    for (t in tokens) {
        sum1 += t.nucleusF1Hz
        sum2 += t.nucleusF2Hz
    }
    val m1 = (sum1 / n).toFloat()
    val m2 = (sum2 / n).toFloat()
    var var1 = 0.0
    var var2 = 0.0
    for (t in tokens) {
        val d1 = t.nucleusF1Hz - m1
        val d2 = t.nucleusF2Hz - m2
        var1 += d1 * d1
        var2 += d2 * d2
    }
    val s1 = sqrt(var1 / n).toFloat()
    val s2 = sqrt(var2 / n).toFloat()
    if (!m1.isFinite() || !m2.isFinite() || !s1.isFinite() || !s2.isFinite()) return null
    return SpeakerLobanovParams(
        m1 = m1,
        m2 = m2,
        safeS1 = s1.coerceAtLeast(80f),
        safeS2 = s2.coerceAtLeast(240f)
    )
}

/**
 * Dynamic Vowel Space Card for a single word:
 * - Automatically distinguishes Monophthongs (steady nucleus point) vs Diphthongs/Triphthongs
 *   (smooth curved trajectory with Onset hollow ring -> Nucleus -> Target directional arrow!).
 * - Supports optional cross-speaker trajectory overlay.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SingleWordDynamicVowelCard(
    word: Word,
    speaker: Speaker?,
    analysis: AcousticAnalyzer.PhoneticAcousticResult,
    otherSpeakersEntries: List<CrossSpeakerWordAnalysis> = emptyList(),
    hiddenOtherSpeakerIds: Set<Long> = emptySet(),
    onToggleOtherSpeakerVisibility: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier,
    pitchCalibrationVersion: Long = 0L
) {
    val context = LocalContext.current
    val vowelOverrideRevision by VowelGlideOverrideStore.overrideRevision.collectAsState()
    var userToggledOverlay by remember(word.id) { mutableStateOf<Boolean?>(null) }
    val overlayOtherSpeakers = userToggledOverlay ?: otherSpeakersEntries.isNotEmpty()
    var useVocalTractNormOnOverlay by remember { mutableStateOf(true) }
    var localHiddenIds by remember(word.id) { mutableStateOf(emptySet<Long>()) }
    val effectiveHiddenIds = if (onToggleOtherSpeakerVisibility != null) hiddenOtherSpeakerIds else localHiddenIds
    var selectedSyllableIndex by remember(word.id, analysis.formantTrajectories.size) { mutableStateOf(-1) } // -1 = 全部音节

    val trajectories = remember(analysis.formantTrajectories, word.id, word.projectId, word.groupName, vowelOverrideRevision) {
        analysis.formantTrajectories.mapIndexed { idx, rawTraj ->
            val forced = VowelGlideOverrideStore.resolveEffectiveOverride(
                context = context,
                projectId = word.projectId,
                wordId = word.id,
                syllableIndex = idx,
                groupKeyOrName = word.groupName
            )
            if (forced != null) VowelGlideOverrideStore.applyOverrideToTrajectory(rawTraj, forced) else rawTraj
        }
    }
    val resolvedOtherTrajectories = remember(
        otherSpeakersEntries,
        word.projectId,
        word.id,
        word.groupName,
        vowelOverrideRevision
    ) {
        val maxSyl = otherSpeakersEntries.maxOfOrNull { it.analysis.formantTrajectories.size } ?: 0
        val overridesBySyl = List(maxSyl) { sIdx ->
            VowelGlideOverrideStore.resolveEffectiveOverride(
                context = context,
                projectId = word.projectId,
                wordId = word.id,
                syllableIndex = sIdx,
                groupKeyOrName = word.groupName
            )
        }
        otherSpeakersEntries.map { entry ->
            entry.analysis.formantTrajectories.mapIndexed { sIdx, rawOTraj ->
                val forcedOther = overridesBySyl.getOrNull(sIdx)
                if (forcedOther != null) {
                    VowelGlideOverrideStore.applyOverrideToTrajectory(rawOTraj, forcedOther)
                } else {
                    rawOTraj
                }
            }
        }
    }
    val activeLobanovParams = remember(
        speaker?.id,
        word.projectId,
        overlayOtherSpeakers,
        useVocalTractNormOnOverlay,
        pitchCalibrationVersion,
        vowelOverrideRevision
    ) {
        if (overlayOtherSpeakers && useVocalTractNormOnOverlay) {
            computeSpeakerLobanovParams(word.projectId, speaker)
        } else {
            null
        }
    }
    val otherLobanovParamsBySpeakerId = remember(
        otherSpeakersEntries,
        word.projectId,
        overlayOtherSpeakers,
        useVocalTractNormOnOverlay,
        pitchCalibrationVersion,
        vowelOverrideRevision
    ) {
        if (!overlayOtherSpeakers || !useVocalTractNormOnOverlay || otherSpeakersEntries.isEmpty()) {
            emptyMap()
        } else {
            otherSpeakersEntries.associate { entry ->
                entry.speaker.id to computeSpeakerLobanovParams(word.projectId, entry.speaker)
            }
        }
    }
    val isPolysyllabic = trajectories.size > 1 || analysis.segmentCount > 1
    val activeOverrideSylIndex = if (selectedSyllableIndex in trajectories.indices) selectedSyllableIndex else 0
    val focusedTraj = if (selectedSyllableIndex in trajectories.indices) {
        trajectories[selectedSyllableIndex]
    } else {
        trajectories.firstOrNull()
    }
    val currentWordSylOverride = remember(word.id, activeOverrideSylIndex, vowelOverrideRevision) {
        VowelGlideOverrideStore.getWordSyllableOverride(context, word.id, activeOverrideSylIndex)
    }
    val vowelTextMeasurer = rememberTextMeasurer()
    val vowelDensity = LocalDensity.current
    val vowelLabelLayoutCache = remember(vowelTextMeasurer, vowelDensity) {
        mutableMapOf<String, TextLayoutResult>()
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("single_word_dynamic_vowel_card")
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Timeline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = when {
                                isPolysyllabic && selectedSyllableIndex < 0 ->
                                    S.acoustics.polysyllableTrajectoryTitle.withArgs(
                                        "count" to trajectories.size.coerceAtLeast(analysis.segmentCount)
                                    )
                                focusedTraj != null && focusedTraj.vowelType != VowelGlideType.MONOPHTHONG ->
                                    S.acoustics.diphthongTrajectoryTitle.withArgs("type" to focusedTraj.vowelType.chineseLabel)
                                else ->
                                    S.acoustics.monophthongSteadyBarkTitle
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = when {
                            isPolysyllabic && selectedSyllableIndex < 0 ->
                                S.acoustics.polysyllableTrajectoryExplanation
                            focusedTraj != null -> focusedTraj.trajectorySummary
                            else -> S.acoustics.f1F2ArticulatoryExplanation
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (otherSpeakersEntries.isNotEmpty()) {
                    StudioFilterChip(
                        selected = overlayOtherSpeakers,
                        onClick = { userToggledOverlay = !overlayOtherSpeakers },
                        labelText = S.acoustics.multiSpeakerOverlayChip
                    )
                }
            }

            if (otherSpeakersEntries.isNotEmpty() && overlayOtherSpeakers) {
                Spacer(modifier = Modifier.height(8.dp))
                val overlayCoordScroll = rememberScrollState()
                StudioHorizontalScrollStrip(
                    state = overlayCoordScroll,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(overlayCoordScroll),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "跨人坐标:",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        StudioFilterChip(
                            selected = useVocalTractNormOnOverlay,
                            onClick = { useVocalTractNormOnOverlay = true },
                            labelText = "声道归一化相对舌位"
                        )
                        StudioFilterChip(
                            selected = !useVocalTractNormOnOverlay,
                            onClick = { useVocalTractNormOnOverlay = false },
                            labelText = "原始 Bark 物理频率"
                        )
                    }
                }
            }

            // Syllable Selector Pills when Polysyllabic
            if (trajectories.size > 1) {
                Spacer(modifier = Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StudioFilterChip(
                        selected = selectedSyllableIndex == -1,
                        onClick = { selectedSyllableIndex = -1 },
                        labelText = S.acoustics.allSyllablesChip.withArgs("count" to trajectories.size)
                    )
                    trajectories.forEachIndexed { idx, t ->
                        val lbl = t.syllableLabel.ifBlank { S.common.syllableFallback.withArgs("index" to idx + 1) }
                        StudioFilterChip(
                            selected = selectedSyllableIndex == idx,
                            onClick = { selectedSyllableIndex = if (selectedSyllableIndex == idx) -1 else idx },
                            labelText = "${circledSyllableBadge(idx + 1)} $lbl (${t.vowelType.chineseLabel.substringBefore(' ')})"
                        )
                    }
                }
            }

            if (trajectories.isNotEmpty() && (!isPolysyllabic || selectedSyllableIndex in trajectories.indices)) {
                Spacer(modifier = Modifier.height(10.dp))
                VowelOverrideBarSurface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("single_word_vowel_override_bar")
                ) {
                    val titlePrefix = if (isPolysyllabic && focusedTraj != null) {
                        val sylLbl = focusedTraj.syllableLabel.ifBlank {
                            S.common.syllableFallback.withArgs("index" to activeOverrideSylIndex + 1)
                        }
                        "「$sylLbl」韵母判定"
                    } else {
                        "本词韵母判定"
                    }
                    VowelTypeManualOverrideRow(
                        titleLabel = titlePrefix,
                        currentOverride = currentWordSylOverride,
                        onSelectOverride = { nextType ->
                            VowelGlideOverrideStore.setWordSyllableOverride(
                                context = context,
                                wordId = word.id,
                                syllableIndex = activeOverrideSylIndex,
                                overrideType = nextType
                            )
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Adaptive Formant Readout Strip:
            // - All-syllables mode on polysyllabic word: compact per-syllable F1/F2 cards
            // - Single-syllable / Diphthong focus: Onset -> Nucleus -> Target
            // - Monophthong focus: F1 / F2 / F3
            if (trajectories.size > 1 && selectedSyllableIndex == -1) {
                val formantStripScroll = rememberScrollState()
                StudioHorizontalScrollStrip(
                    state = formantStripScroll,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(formantStripScroll),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        trajectories.forEachIndexed { idx, t ->
                            val vDesc = if (t.vowelType == VowelGlideType.MONOPHTHONG) {
                                S.acoustics.steadyRimeSuffix.withArgs(
                                    "region" to PhoneticScaleUtils.describeArticulatoryRegion(t.nucleusF1, t.nucleusF2)
                                )
                            } else {
                                String.format(Locale.US, "%s · %.1f Bark", t.vowelType.chineseLabel.substringBefore(' '), t.barkGlideSpan)
                            }
                            val freqVal = if (t.vowelType == VowelGlideType.MONOPHTHONG) {
                                "${t.nucleusF1}/${t.nucleusF2} Hz"
                            } else {
                                "${t.onsetF1}→${t.targetF1} / ${t.onsetF2}→${t.targetF2}"
                            }
                            FormantMetricBox(
                                title = "${circledSyllableBadge(idx + 1)} ${t.syllableLabel.ifBlank { S.common.syllableFallback.withArgs("index" to idx + 1) }}",
                                value = freqVal,
                                sub = vDesc,
                                highlight = idx == 0,
                                modifier = Modifier.widthIn(min = 128.dp)
                            )
                        }
                    }
                }
            } else if (focusedTraj != null && focusedTraj.vowelType != VowelGlideType.MONOPHTHONG) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FormantMetricBox(
                        title = S.acoustics.onsetTitle,
                        value = "${focusedTraj.onsetF1}/${focusedTraj.onsetF2} Hz",
                        sub = PhoneticScaleUtils.describeArticulatoryRegion(focusedTraj.onsetF1, focusedTraj.onsetF2),
                        modifier = Modifier.weight(1f)
                    )
                    FormantMetricBox(
                        title = if (focusedTraj.vowelType == VowelGlideType.TRIPHTHONG) S.acoustics.triphthongMidTitle else S.acoustics.transitionMidTitle,
                        value = "${focusedTraj.nucleusF1}/${focusedTraj.nucleusF2} Hz",
                        sub = "F3: ${if (focusedTraj.nucleusF3 > 0) "${focusedTraj.nucleusF3}Hz" else "-"}",
                        modifier = Modifier.weight(1f)
                    )
                    FormantMetricBox(
                        title = S.acoustics.targetTitle,
                        value = "${focusedTraj.targetF1}/${focusedTraj.targetF2} Hz",
                        sub = S.acoustics.glideSpanBarkFormat.withArgs("span" to String.format(Locale.US, "%.1f", focusedTraj.barkGlideSpan)),
                        highlight = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val f1Txt = if (focusedTraj != null && focusedTraj.nucleusF1 > 0) {
                        "${focusedTraj.nucleusF1} Hz"
                    } else if (analysis.speakerF1.isNotEmpty()) {
                        "${analysis.speakerF1.joinToString(", ")} Hz"
                    } else S.acoustics.pitchUnavailable
                    val f2Txt = if (focusedTraj != null && focusedTraj.nucleusF2 > 0) {
                        "${focusedTraj.nucleusF2} Hz"
                    } else if (analysis.speakerF2.isNotEmpty()) {
                        "${analysis.speakerF2.joinToString(", ")} Hz"
                    } else S.acoustics.pitchUnavailable
                    val f3Val = focusedTraj?.nucleusF3 ?: analysis.speakerF3.firstOrNull() ?: 0
                    FormantMetricBox(
                        title = S.acoustics.f1HeightTitle,
                        value = f1Txt,
                        sub = S.acoustics.f1HeightSubExplanation,
                        highlight = true,
                        modifier = Modifier.weight(1f)
                    )
                    FormantMetricBox(
                        title = S.acoustics.f2BacknessTitle,
                        value = f2Txt,
                        sub = S.acoustics.f2BacknessSubExplanation,
                        highlight = true,
                        modifier = Modifier.weight(1f)
                    )
                    if (f3Val > 0) {
                        FormantMetricBox(
                            title = S.acoustics.f3RoundingTitle,
                            value = "$f3Val Hz",
                            sub = if (f3Val < 2150) S.acoustics.f3RetroflexSub else S.acoustics.f3NeutralSub,
                            modifier = Modifier.weight(0.95f)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            val vowelPlotBg = MaterialTheme.colorScheme.surface
            val boundaryColor = MaterialTheme.colorScheme.outlineVariant
            val textHintColor = MaterialTheme.colorScheme.onSurfaceVariant
            val interSylLinkColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.72f)
            val chartPalette = LocalPhonAcqExtendedColors.current.chartPalette
            val sylPalette = remember(chartPalette) {
                listOf(
                    chartPalette[6],
                    chartPalette[0],
                    chartPalette[2],
                    chartPalette[1],
                    chartPalette[3],
                    chartPalette[5]
                )
            }
            val cmpCols = remember(chartPalette) {
                listOf(
                    chartPalette[5],
                    chartPalette[3],
                    chartPalette[4],
                    chartPalette[1],
                    chartPalette[2],
                    chartPalette[0]
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(212.dp)
                    .background(vowelPlotBg, shape = MaterialTheme.shapes.medium)
                    .padding(10.dp)
            ) {
                Text(S.acoustics.cornerFrontHighI, fontSize = 10.sp, color = textHintColor, modifier = Modifier.align(Alignment.TopStart))
                Text(S.acoustics.cornerAxisF2, fontSize = 9.sp, color = textHintColor.copy(alpha = 0.72f), modifier = Modifier.align(Alignment.TopCenter))
                Text(S.acoustics.cornerBackHighU, fontSize = 10.sp, color = textHintColor, modifier = Modifier.align(Alignment.TopEnd))
                Text(S.acoustics.cornerCentralLowA, fontSize = 10.sp, color = textHintColor, modifier = Modifier.align(Alignment.BottomCenter))

                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (size.width < 8f || size.height < 8f || !size.width.isFinite() || !size.height.isFinite()) {
                        return@Canvas
                    }
                    val padH = 18.dp.toPx()
                    val padV = 18.dp.toPx()
                    val plotW = (size.width - padH * 2).coerceAtLeast(10f)
                    val plotH = (size.height - padV * 2).coerceAtLeast(10f)

                    val b2Min = PhoneticScaleUtils.hzToBark(600f)
                    val b2Max = PhoneticScaleUtils.hzToBark(2680f)
                    val b1Min = PhoneticScaleUtils.hzToBark(220f)
                    val b1Max = PhoneticScaleUtils.hzToBark(960f)
                    val b2Span = (b2Max - b2Min).coerceAtLeast(1e-3f)
                    val b1Span = (b1Max - b1Min).coerceAtLeast(1e-3f)

                    fun mapToCanvas(f1: Int, f2: Int): Offset {
                        val rawX = (b2Max - PhoneticScaleUtils.hzToBark(f2.toFloat())) / b2Span
                        val rawY = (PhoneticScaleUtils.hzToBark(f1.toFloat()) - b1Min) / b1Span
                        val xNorm = if (rawX.isFinite()) rawX.coerceIn(0f, 1f) else 0.5f
                        val yNorm = if (rawY.isFinite()) rawY.coerceIn(0f, 1f) else 0.5f
                        return Offset(padH + xNorm * plotW, padV + yNorm * plotH)
                    }

                    // Standard IPA perceptual vowel trapezoid (i - u - o - a - e)
                    val pI = mapToCanvas(280, 2350)
                    val pU = mapToCanvas(310, 820)
                    val pO = mapToCanvas(500, 900)
                    val pA = mapToCanvas(820, 1320)
                    val pAE = mapToCanvas(740, 1720)
                    val trPath = Path().apply {
                        moveTo(pI.x, pI.y)
                        lineTo(pU.x, pU.y)
                        lineTo(pO.x, pO.y)
                        lineTo(pA.x, pA.y)
                        lineTo(pAE.x, pAE.y)
                        close()
                    }
                    drawPath(
                        path = trPath,
                        color = boundaryColor,
                        style = Stroke(
                            width = 1.2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 7f), 0f)
                        )
                    )

                    fun normalizeHzForSpeaker(
                        spk: Speaker?,
                        lobanovParams: SpeakerLobanovParams?,
                        rawF1: Int,
                        rawF2: Int
                    ): Pair<Int, Int> {
                        if (!overlayOtherSpeakers || !useVocalTractNormOnOverlay) return rawF1 to rawF2
                        if (lobanovParams != null) {
                            val z1 = ((rawF1 - lobanovParams.m1) / lobanovParams.safeS1).coerceIn(-2.6f, 2.6f)
                            val z2 = ((rawF2 - lobanovParams.m2) / lobanovParams.safeS2).coerceIn(-2.6f, 2.6f)
                            val eq1 = PhoneticScaleUtils.lobanovZ1ToEquivHz(z1)
                            val eq2 = PhoneticScaleUtils.lobanovZ2ToEquivHz(z2)
                            if (eq1.isFinite() && eq2.isFinite()) {
                                return eq1.roundToInt() to eq2.roundToInt()
                            }
                        }
                        val g = spk?.gender?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        val tractFactor = when {
                            g.contains("女") || g == "f" || g.contains("female") -> 0.865f
                            g.contains("男") || g == "m" || g.contains("male") -> 1.055f
                            else -> 1.0f
                        }
                        return (rawF1 * tractFactor).roundToInt().coerceIn(200, 980) to
                            (rawF2 * tractFactor).roundToInt().coerceIn(580, 2720)
                    }

                    fun mapActiveSpeaker(f1: Int, f2: Int): Offset {
                        val (nf1, nf2) = normalizeHzForSpeaker(speaker, activeLobanovParams, f1, f2)
                        return mapToCanvas(nf1, nf2)
                    }

                    // Optional cross-speaker trajectories (dashed, with per-speaker vocal-tract normalization & visibility filter)
                    if (overlayOtherSpeakers) {
                        otherSpeakersEntries.forEachIndexed { idx, other ->
                            if (other.speaker.id in effectiveHiddenIds) return@forEachIndexed
                            val oTrajs = resolvedOtherTrajectories.getOrNull(idx) ?: other.analysis.formantTrajectories
                            val otherLobanov = otherLobanovParamsBySpeakerId[other.speaker.id]
                            val col = cmpCols[idx % cmpCols.size].copy(alpha = 0.72f)
                            oTrajs.forEachIndexed { sIdx, oTraj ->
                                if (selectedSyllableIndex != -1 && selectedSyllableIndex != sIdx) return@forEachIndexed
                                if (oTraj.nucleusF1 > 0) {
                                    drawSyllableVowelElement(
                                        traj = oTraj,
                                        mapFn = { f1, f2 ->
                                            val (nf1, nf2) = normalizeHzForSpeaker(other.speaker, otherLobanov, f1, f2)
                                            mapToCanvas(nf1, nf2)
                                        },
                                        color = col,
                                        dashed = true,
                                        haloColor = vowelPlotBg
                                    )
                                }
                            }
                        }
                    }

                    // Active speaker syllable trajectories / monophthong targets + dashed inter-syllable transition connectors
                    if (trajectories.isNotEmpty()) {
                        // Step A: Draw thin dashed inter-syllable transition connectors (╌╌╌▶) first so syllable cores sit cleanly on top
                        if (trajectories.size > 1 && selectedSyllableIndex == -1) {
                            for (k in 0 until trajectories.size - 1) {
                                val tCur = trajectories[k]
                                val tNext = trajectories[k + 1]
                                if (tCur.nucleusF1 > 0 && tNext.nucleusF1 > 0) {
                                    val fromPt = if (tCur.vowelType == VowelGlideType.MONOPHTHONG) {
                                        mapActiveSpeaker(tCur.nucleusF1, tCur.nucleusF2)
                                    } else {
                                        mapActiveSpeaker(tCur.targetF1, tCur.targetF2)
                                    }
                                    val toPt = if (tNext.vowelType == VowelGlideType.MONOPHTHONG) {
                                        mapActiveSpeaker(tNext.nucleusF1, tNext.nucleusF2)
                                    } else {
                                        mapActiveSpeaker(tNext.onsetF1, tNext.onsetF2)
                                    }
                                    drawInterSyllableDashedLink(
                                        from = fromPt,
                                        to = toPt,
                                        color = interSylLinkColor
                                    )
                                }
                            }
                        }

                        // Step B: Draw each syllable's vowel nucleus / internal diphthong arrow + numbered syllable badge
                        trajectories.forEachIndexed { sIdx, traj ->
                            val isDimmed = selectedSyllableIndex != -1 && selectedSyllableIndex != sIdx
                            if (traj.nucleusF1 > 0 && traj.nucleusF2 > 0) {
                                val baseCol = sylPalette[sIdx % sylPalette.size]
                                val drawCol = if (isDimmed) baseCol.copy(alpha = 0.20f) else baseCol
                                drawSyllableVowelElement(
                                    traj = traj,
                                    mapFn = ::mapActiveSpeaker,
                                    color = drawCol,
                                    dashed = false,
                                    haloColor = vowelPlotBg
                                )

                                if (trajectories.size > 1 && !isDimmed) {
                                    val labelAnchor = if (traj.vowelType == VowelGlideType.MONOPHTHONG) {
                                        mapActiveSpeaker(traj.nucleusF1, traj.nucleusF2)
                                    } else {
                                        mapActiveSpeaker(traj.onsetF1, traj.onsetF2)
                                    }
                                    val badgeStr = "${circledSyllableBadge(sIdx + 1)}${traj.syllableLabel.take(2)}"
                                    val measured = vowelLabelLayoutCache.getOrPut(badgeStr) {
                                        vowelTextMeasurer.measure(
                                            text = badgeStr,
                                            style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        )
                                    }
                                    val lx = (labelAnchor.x + 6.dp.toPx()).coerceIn(4f, (size.width - measured.size.width - 4f).coerceAtLeast(4f))
                                    val ly = (labelAnchor.y - measured.size.height - 4.dp.toPx()).coerceIn(4f, (size.height - measured.size.height - 4f).coerceAtLeast(4f))
                                    drawText(
                                        textLayoutResult = measured,
                                        color = baseCol,
                                        topLeft = Offset(lx, ly)
                                    )
                                }
                            }
                        }
                    } else {
                        val ptsList = ArrayList<Offset>()
                        for (s in 0 until analysis.segmentCount) {
                            val f1 = analysis.speakerF1.getOrNull(s) ?: 0
                            val f2 = analysis.speakerF2.getOrNull(s) ?: 0
                            if (f1 > 0 && f2 > 0) {
                                val pt = mapActiveSpeaker(f1, f2)
                                if (ptsList.isNotEmpty()) {
                                    drawInterSyllableDashedLink(ptsList.last(), pt, interSylLinkColor)
                                }
                                ptsList.add(pt)
                                val col = sylPalette[s % sylPalette.size]
                                drawCircle(color = col.copy(alpha = 0.22f), radius = 11.dp.toPx(), center = pt)
                                drawCircle(color = col, radius = 4.8.dp.toPx(), center = pt)
                            }
                        }
                    }
                }
            }

            // Cross-Speaker Vowel Overlay Color Legend & Interactive Visibility Toggles
            if (overlayOtherSpeakers && otherSpeakersEntries.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Box(modifier = Modifier.size(8.dp).background(sylPalette[0], CircleShape))
                        Text(
                            text = "${speaker?.name ?: "当前发音人"} (实线)",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    otherSpeakersEntries.forEachIndexed { idx, entry ->
                        val col = cmpCols[idx % cmpCols.size]
                        val isHidden = entry.speaker.id in effectiveHiddenIds
                        val t0 = entry.analysis.formantTrajectories.firstOrNull()
                        val detailTxt = if (t0 != null && t0.nucleusF1 > 0) {
                            " ${t0.vowelType.chineseLabel.substringBefore(' ')} ${t0.nucleusF1}/${t0.nucleusF2}Hz"
                        } else ""
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (isHidden) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f) else col.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, if (isHidden) MaterialTheme.colorScheme.outlineVariant else col.copy(alpha = 0.55f)),
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .studioClickable {
                                    if (onToggleOtherSpeakerVisibility != null) {
                                        onToggleOtherSpeakerVisibility(entry.speaker.id)
                                    } else {
                                        localHiddenIds = if (isHidden) localHiddenIds - entry.speaker.id else localHiddenIds + entry.speaker.id
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(if (isHidden) MaterialTheme.colorScheme.outline else col, CircleShape)
                                )
                                Text(
                                    text = "${entry.speaker.name} (虚线)$detailTxt",
                                    fontSize = 11.sp,
                                    fontWeight = if (isHidden) FontWeight.Normal else FontWeight.SemiBold,
                                    color = if (isHidden) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            // Legend for Trajectory Symbols & Inter-Syllable Dashed Transitions
            Spacer(modifier = Modifier.height(10.dp))
            val legendScroll = rememberScrollState()
            StudioHorizontalScrollStrip(
                state = legendScroll,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(legendScroll),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (trajectories.any { it.vowelType != VowelGlideType.MONOPHTHONG }) {
                        Text(S.acoustics.legendOnsetCircle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(S.acoustics.legendDiphthongArrow, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                    }
                    if (trajectories.size > 1) {
                        Text(S.acoustics.legendPolysyllableDashed, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        trajectories.forEachIndexed { idx, t ->
                            val col = sylPalette[idx % sylPalette.size]
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(modifier = Modifier.size(8.dp).background(col, CircleShape))
                                Text("${circledSyllableBadge(idx + 1)} ${t.syllableLabel} (${t.vowelType.chineseLabel.substringBefore(' ')})", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Draws a subtle dashed directed inter-syllable transition connector (╌╌╌▶) between two syllables'
 * vowel targets/nuclei so multi-syllable words show clear syllable sequence without being confused
 * with solid intra-syllabic diphthong glides.
 */
fun DrawScope.drawInterSyllableDashedLink(
    from: Offset,
    to: Offset,
    color: Color,
    arrowPath: Path = Path()
) {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val dist = hypot(dx, dy)
    if (dist < 10.dp.toPx()) return

    val ux = dx / dist
    val uy = dy / dist
    val trimStart = 6.dp.toPx()
    val trimEnd = 7.dp.toPx()
    if (dist <= trimStart + trimEnd + 4f) return

    val startPt = Offset(from.x + ux * trimStart, from.y + uy * trimStart)
    val endPt = Offset(to.x - ux * trimEnd, to.y - uy * trimEnd)

    drawLine(
        color = color,
        start = startPt,
        end = endPt,
        strokeWidth = 1.6.dp.toPx(),
        cap = StrokeCap.Round,
        pathEffect = VOWEL_INTER_SYLLABLE_LINK_DASH
    )
    drawDirectedArrowHead(
        from = startPt,
        to = endPt,
        color = color,
        headLenPx = 6.8.dp.toPx(),
        headHalfWidthPx = 3.6.dp.toPx(),
        outPath = arrowPath
    )
}

@Composable
private fun FormantMetricBox(
    title: String,
    value: String,
    sub: String,
    highlight: Boolean = false,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (highlight) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (highlight) MaterialTheme.colorScheme.primary.copy(alpha = 0.30f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
        ),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
            Text(title, fontSize = 10.sp, color = MaterialTheme.colorScheme.outline, lineHeight = 13.sp)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = value,
                fontSize = 12.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
            Text(sub, fontSize = 9.sp, lineHeight = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Shared Canvas helper that draws either a steady-state glowing vowel dot (Monophthong)
 * or a smooth Catmull-Rom / Quadratic Bezier directed arrow curve (Diphthong / Triphthong).
 */
fun DrawScope.drawSyllableVowelElement(
    traj: SyllableFormantTrajectory,
    mapFn: (Int, Int) -> Offset,
    color: Color,
    dashed: Boolean = false,
    haloColor: Color = Color.White
) {
    if (traj.vowelType == VowelGlideType.MONOPHTHONG) {
        val center = mapFn(traj.nucleusF1, traj.nucleusF2)
        drawCircle(
            color = color.copy(alpha = 0.20f),
            radius = 11.dp.toPx(),
            center = center,
            style = Fill
        )
        drawCircle(
            color = haloColor,
            radius = 5.6.dp.toPx(),
            center = center
        )
        drawCircle(
            color = color,
            radius = 4.4.dp.toPx(),
            center = center
        )
        return
    }

    val pStart = mapFn(traj.onsetF1, traj.onsetF2)
    val pMid = mapFn(traj.nucleusF1, traj.nucleusF2)
    val pEnd = mapFn(traj.targetF1, traj.targetF2)

    val rawPts = if (traj.anchors.size >= 5) {
        listOf(
            mapFn(traj.anchors[0].f1Hz, traj.anchors[0].f2Hz),
            mapFn(traj.anchors[2].f1Hz, traj.anchors[2].f2Hz),
            mapFn(traj.anchors[4].f1Hz, traj.anchors[4].f2Hz),
            mapFn(traj.anchors.last().f1Hz, traj.anchors.last().f2Hz)
        )
    } else {
        listOf(pStart, pMid, pEnd)
    }

    val curvePath = buildSmoothVowelCurvePath(rawPts)
    val strokeEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(9f, 6f), 0f) else null

    // Soft halo under trajectory
    if (!dashed) {
        drawPath(
            path = curvePath,
            color = color.copy(alpha = 0.18f),
            style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }

    drawPath(
        path = curvePath,
        color = color,
        style = Stroke(
            width = 2.8.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
            pathEffect = strokeEffect
        )
    )

    // Hollow onset circle ring
    drawCircle(
        color = haloColor,
        radius = 4.2.dp.toPx(),
        center = rawPts.first()
    )
    drawCircle(
        color = color,
        radius = 4.2.dp.toPx(),
        center = rawPts.first(),
        style = Stroke(width = 2.dp.toPx())
    )

    // Inflection / medial dot for triphthongs
    if (traj.vowelType == VowelGlideType.TRIPHTHONG) {
        drawCircle(
            color = color,
            radius = 3.dp.toPx(),
            center = pMid
        )
    }

    // Directional filled arrowhead at target
    val prevPt = rawPts[rawPts.size - 2]
    val endPt = rawPts.last()
    drawDirectedArrowHead(
        from = prevPt,
        to = endPt,
        color = color,
        headLenPx = 9.5.dp.toPx(),
        headHalfWidthPx = 5.2.dp.toPx()
    )
}

fun buildSmoothVowelCurvePath(points: List<Offset>, outPath: Path = Path()): Path {
    outPath.reset()
    if (points.isEmpty()) return outPath
    outPath.moveTo(points[0].x, points[0].y)
    if (points.size == 2) {
        outPath.lineTo(points[1].x, points[1].y)
        return outPath
    }
    for (i in 0 until points.size - 1) {
        val p0 = points[(i - 1).coerceAtLeast(0)]
        val p1 = points[i]
        val p2 = points[i + 1]
        val p3 = points[(i + 2).coerceAtMost(points.lastIndex)]

        val cp1x = p1.x + (p2.x - p0.x) / 6f
        val cp1y = p1.y + (p2.y - p0.y) / 6f
        val cp2x = p2.x - (p3.x - p1.x) / 6f
        val cp2y = p2.y - (p3.y - p1.y) / 6f
        outPath.cubicTo(cp1x, cp1y, cp2x, cp2y, p2.x, p2.y)
    }
    return outPath
}

internal fun buildSmoothVowelCurvePath(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    outPath: Path = Path()
): Path {
    outPath.reset()
    if (count <= 0) return outPath
    outPath.moveTo(xs[0], ys[0])
    if (count == 2) {
        outPath.lineTo(xs[1], ys[1])
        return outPath
    }
    val lastIdx = count - 1
    for (i in 0 until lastIdx) {
        val i0 = if (i > 0) i - 1 else 0
        val i2 = i + 1
        val i3 = if (i + 2 <= lastIdx) i + 2 else lastIdx

        val cp1x = xs[i] + (xs[i2] - xs[i0]) / 6f
        val cp1y = ys[i] + (ys[i2] - ys[i0]) / 6f
        val cp2x = xs[i2] - (xs[i3] - xs[i]) / 6f
        val cp2y = ys[i2] - (ys[i3] - ys[i]) / 6f
        outPath.cubicTo(cp1x, cp1y, cp2x, cp2y, xs[i2], ys[i2])
    }
    return outPath
}

fun DrawScope.drawDirectedArrowHead(
    from: Offset,
    to: Offset,
    color: Color,
    headLenPx: Float,
    headHalfWidthPx: Float,
    outPath: Path = Path()
) {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val len = hypot(dx, dy)
    if (!len.isFinite() || len < 1f) {
        if (to.x.isFinite() && to.y.isFinite()) {
            drawCircle(color = color, radius = headHalfWidthPx, center = to)
        }
        return
    }
    val ux = dx / len
    val uy = dy / len
    val px = -uy
    val py = ux

    val baseX = to.x - ux * headLenPx
    val baseY = to.y - uy * headLenPx

    outPath.reset()
    outPath.moveTo(to.x, to.y)
    outPath.lineTo(baseX + px * headHalfWidthPx, baseY + py * headHalfWidthPx)
    outPath.lineTo(baseX - px * headHalfWidthPx, baseY - py * headHalfWidthPx)
    outPath.close()
    drawPath(path = outPath, color = color, style = Fill)
}
