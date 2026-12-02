package com.example.audio

import com.example.ui.components.ScrollbarSafeMath
import com.example.utils.AudioWavNormalizer
import com.example.utils.TextGridFormatConfig
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for `IllegalArgumentException: Cannot round NaN value.`
 * covering both:
 * 1. The root cause in Compose Desktop 1.7.3's `LazyGridScrollbarAdapter` when a `LazyVerticalGrid`
 *    reflows columns with `Modifier.animateItem()` (leaving trailing `UnknownRow == -1` items in
 *    `visibleItemsInfo`, causing `lineCount = (-1) - 0 + 1 = 0` -> `0.0 * Infinity = NaN` ->
 *    `SliderAdapter.position.roundToInt()` crash);
 * 2. Defense-in-depth finite guards across spectrogram/formant extraction, WAV normalization,
 *    and TextGrid timestamp rounding.
 */
class NanRoundGuardRegressionTest {

    @Test
    fun gridScrollbarMetrics_trailingUnknownRowDuringColumnReflow_neverProducesNaN() {
        // Exact state produced by LazyVerticalGrid when shrinking from 2 columns to 1 column
        // while opening the right-hand 390dp PhoneticDetailsPane:
        // first item has row=0, trailing animated item has row=UnknownRow (-1).
        val visibleItems = listOf(
            ScrollbarSafeMath.VisibleGridItemMetric(index = 0, line = 0, crossSlot = 0, mainAxisOffset = 0, mainAxisSize = 92),
            ScrollbarSafeMath.VisibleGridItemMetric(index = 1, line = 1, crossSlot = 0, mainAxisOffset = 102, mainAxisSize = 92),
            ScrollbarSafeMath.VisibleGridItemMetric(index = 2, line = 2, crossSlot = 0, mainAxisOffset = 204, mainAxisSize = 92),
            ScrollbarSafeMath.VisibleGridItemMetric(index = 3, line = 3, crossSlot = 0, mainAxisOffset = 306, mainAxisSize = 92),
            // Trailing UnknownRow (-1) item that broke Compose Desktop 1.7.3's LazyGridScrollbarAdapter!
            ScrollbarSafeMath.VisibleGridItemMetric(index = 4, line = -1, crossSlot = -1, mainAxisOffset = 204, mainAxisSize = 92)
        )

        val metrics = ScrollbarSafeMath.computeGridMetrics(
            visibleItems = visibleItems,
            totalItemsCount = 16,
            viewportSizePx = 760,
            mainAxisSpacingPx = 10,
            contentPaddingPx = 34,
            fallbackSlotsPerLine = 2
        )

        assertTrue("contentSize must be finite", metrics.contentSize.isFinite())
        assertTrue("scrollOffset must be finite", metrics.scrollOffset.isFinite())
        assertTrue("averageLineSize must be finite & positive", metrics.averageLineSize.isFinite() && metrics.averageLineSize >= 1.0)
        assertEquals(1, metrics.slotsPerLine)

        val (pos, thumb) = ScrollbarSafeMath.computeSliderThumbRange(metrics, trackSizePx = 752, minThumbHeightPx = 35f)
        assertTrue("slider position must be finite", pos.isFinite())
        assertTrue("slider thumbSize must be finite", thumb.isFinite())
        // Must never throw IllegalArgumentException: Cannot round NaN value.
        val startPx = pos.roundToInt()
        val endPx = startPx + thumb.roundToInt()
        assertTrue(endPx >= startPx)
    }

    @Test
    fun gridScrollbarMetrics_allUnknownRowsOrInvertedOffsets_staysFinite() {
        val allUnknown = listOf(
            ScrollbarSafeMath.VisibleGridItemMetric(index = 0, line = -1, crossSlot = -1, mainAxisOffset = 0, mainAxisSize = 90),
            ScrollbarSafeMath.VisibleGridItemMetric(index = 1, line = -1, crossSlot = -1, mainAxisOffset = 0, mainAxisSize = 90)
        )
        val m1 = ScrollbarSafeMath.computeGridMetrics(
            visibleItems = allUnknown,
            totalItemsCount = 16,
            viewportSizePx = 600,
            mainAxisSpacingPx = 10,
            contentPaddingPx = 20,
            fallbackSlotsPerLine = 2
        )
        val (p1, t1) = ScrollbarSafeMath.computeSliderThumbRange(m1, trackSizePx = 590, minThumbHeightPx = 28f)
        assertTrue(p1.isFinite() && t1.isFinite())
        p1.roundToInt()
        t1.roundToInt()

        // Inverted offsets during placement animation
        val inverted = listOf(
            ScrollbarSafeMath.VisibleGridItemMetric(index = 0, line = 0, crossSlot = 0, mainAxisOffset = 400, mainAxisSize = 80),
            ScrollbarSafeMath.VisibleGridItemMetric(index = 1, line = 1, crossSlot = 0, mainAxisOffset = 100, mainAxisSize = 80)
        )
        val m2 = ScrollbarSafeMath.computeGridMetrics(
            visibleItems = inverted,
            totalItemsCount = 16,
            viewportSizePx = 600,
            mainAxisSpacingPx = 10,
            contentPaddingPx = 20
        )
        val (p2, t2) = ScrollbarSafeMath.computeSliderThumbRange(m2, trackSizePx = 590, minThumbHeightPx = 28f)
        assertTrue(p2.isFinite() && t2.isFinite())
        p2.roundToInt()
        t2.roundToInt()
    }

    @Test
    fun listScrollbarMetrics_invertedOrZeroSizedItems_neverProducesNaN() {
        val visible = listOf(
            ScrollbarSafeMath.VisibleListItemMetric(index = 0, mainAxisOffset = 200, mainAxisSize = 0),
            ScrollbarSafeMath.VisibleListItemMetric(index = 1, mainAxisOffset = 50, mainAxisSize = 0)
        )
        val metrics = ScrollbarSafeMath.computeListMetrics(
            visibleItems = visible,
            totalItemsCount = 20,
            viewportSizePx = 500,
            mainAxisSpacingPx = 8,
            contentPaddingPx = 16
        )
        val (pos, thumb) = ScrollbarSafeMath.computeSliderThumbRange(metrics, trackSizePx = 492, minThumbHeightPx = 28f)
        assertTrue(pos.isFinite() && thumb.isFinite())
        pos.roundToInt()
        thumb.roundToInt()
    }

    @Test
    fun spectrogramAndFormants_withNonFinitePcmSamples_neverThrowCannotRoundNaN() {
        val sr = 16000
        val pcm = FloatArray(sr) { idx ->
            when {
                idx % 257 == 0 -> Float.NaN
                idx % 509 == 0 -> Float.POSITIVE_INFINITY
                else -> 0.1f * kotlin.math.sin(2.0 * Math.PI * 160.0 * idx / sr).toFloat()
            }
        }
        val spec = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
            pcm = RawFieldPcm(pcm),
            sampleRate = sr,
            speakerGender = "男",
            pitchRange = null
        )
        if (spec != null) {
            assertTrue(spec.durationSec.isFinite())
            assertTrue(spec.windowStartSec.isFinite())
            assertTrue(spec.windowEndSec.isFinite())
        }

        val traj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            pcm = RawFieldPcm(pcm),
            segStart = 0,
            segEnd = pcm.size,
            sampleRate = sr,
            syllableIndex = 0,
            syllableLabel = "希",
            syllableMeanF0 = Float.NaN,
            isHighRegister = false,
            isMidRegister = false
        )
        assertTrue(traj.barkGlideSpan.isFinite())
    }

    @Test
    fun textGridRoundToDecimals_nonFiniteAndExtremeValues_neverThrow() {
        assertEquals(0.0, TextGridFormatConfig.roundToDecimals(Double.NaN, 4), 0.0)
        assertEquals(0.0, TextGridFormatConfig.roundToDecimals(Double.POSITIVE_INFINITY, 4), 0.0)
        assertEquals(0.0, TextGridFormatConfig.roundToDecimals(Double.NEGATIVE_INFINITY, 4), 0.0)
        assertTrue(TextGridFormatConfig.roundToDecimals(1e308, 4).isFinite())
        assertEquals(2.1301, TextGridFormatConfig.roundToDecimals(2.13014, 4), 1e-9)
    }

    @Test
    fun audioWavNormalizer_writeFloatsWithNaN_neverThrowsCannotRoundNaN() {
        val tmp = File.createTempFile("nan_guard_", ".wav")
        try {
            val ok = AudioWavNormalizer.writeMono16BitWavFromFloats(
                destFile = tmp,
                samples = floatArrayOf(0f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0.5f, -0.5f),
                sampleRate = 16000
            )
            assertTrue(ok)
            assertTrue(tmp.length() > 44L)
        } finally {
            tmp.delete()
        }
    }
}
