package com.example.textgrid.layout

import com.example.textgrid.model.TextGridDocument
import com.example.textgrid.model.TextGridInterval
import com.example.textgrid.model.TextGridPoint
import com.example.textgrid.model.TextGridScaleMode
import com.example.textgrid.model.TextGridTickPrecision
import com.example.textgrid.model.TextGridTier
import com.example.textgrid.model.TextGridVisualConfig
import com.example.textgrid.model.TextGridWrapMode
import com.example.textgrid.model.TimeRange
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class PositionedInterval(
    val interval: TextGridInterval,
    val origIndex: Int,
    var lane: Int = 0
)

data class PositionedPoint(
    val point: TextGridPoint,
    val origIndex: Int
)

data class VisibleInterval(
    val positioned: PositionedInterval,
    val x0: Float,
    val x1: Float,
    val width: Float,
    val clippedLeft: Boolean,
    val clippedRight: Boolean,
    val rich: RichTextLayout?,
    val linearWidth: Float,
    val stretchRatio: Float,
    val isStretched: Boolean,
    val continuationGhostText: String? = null
)

data class VisibleZeroInterval(
    val positioned: PositionedInterval,
    val x: Float,
    val rich: RichTextLayout?
)

data class VisiblePoint(
    val positioned: PositionedPoint,
    val x: Float,
    val boxX: Float,
    val rich: RichTextLayout?,
    val boxWidth: Float,
    val boxHeight: Float,
    var level: Int = 0
) {
    /**
     * Horizontal stem anchor clamped strictly inside the point's flag box
     * so edge-clamped labels never have stems pointing outside their frame.
     */
    val stemTargetX: Float
        get() = if (boxWidth >= 4f) {
            TextGridSafeMath.safeCoerceIn(x, boxX + 1f, boxX + boxWidth - 1f, boxX + boxWidth * 0.5f)
        } else {
            TextGridSafeMath.safeFinite(boxX + boxWidth * 0.5f, x)
        }
}

data class IntervalTextPlacement(
    val leftInset: Float,
    val rightInset: Float,
    val padL: Float,
    val padR: Float,
    val innerAvailW: Float,
    val textCenterX: Float,
    val fitScale: Float,
    val needsClip: Boolean
)

data class AnomalySpan(
    val xmin: Double,
    val xmax: Double
)

sealed interface TierLayoutMeta {
    data class IntervalMeta(
        val normalIntervals: List<PositionedInterval>,
        val zeroIntervals: List<PositionedInterval>,
        val laneCount: Int,
        val gaps: List<AnomalySpan>,
        val overlaps: List<AnomalySpan>,
        val unrepairedEmpty: Boolean
    ) : TierLayoutMeta

    data class TextMeta(
        val finitePoints: List<PositionedPoint>
    ) : TierLayoutMeta
}

data class RectF(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
) {
    val right: Float get() = x + width
    val bottom: Float get() = y + height
}

data class TierLayout(
    val tierIndex: Int,
    val tier: TextGridTier,
    val displayNumber: Int,
    val meta: TierLayoutMeta,
    val y: Float,
    val height: Float,
    val midY: Float,
    val wireY: Float?,
    val headerBox: RectF,
    val laneOffsets: FloatArray = FloatArray(0),
    val laneHeights: FloatArray = FloatArray(0),
    val visibleIntervals: List<VisibleInterval> = emptyList(),
    val visibleZeros: List<VisibleZeroInterval> = emptyList(),
    val visiblePoints: List<VisiblePoint> = emptyList(),
    val levelOffsetsY: FloatArray = FloatArray(0)
)

data class SpineColumn(
    val globalIndex: Int,
    val time: Double,
    val x: Float,
    val label: String,
    val usage: Int,
    var labelVisible: Boolean = false,
    var labelLeftX: Float = x,
    var labelWidth: Float = 0f
)

data class IsolatedPointTick(
    val time: Double,
    val x: Float,
    val label: String,
    val labelVisible: Boolean,
    val labelLeftX: Float = x,
    val labelWidth: Float = 0f
)

data class BandLinearSegment(
    val globalIndex: Int,
    val t0: Double,
    val t1: Double,
    val x0: Float,
    val x1: Float,
    val collapsed: Boolean,
    val isStretched: Boolean,
    val hasActiveContent: Boolean = true
)

data class BandLayout(
    val bandIndex: Int,
    val startIdx: Int,
    val endIdx: Int,
    val startT: Double,
    val endT: Double,
    val gutterWidth: Float,
    val originX: Float,
    val bandContentWidth: Float,
    val linearY: Float,
    val linearHeight: Float,
    val neckTopY: Float,
    val neckBottomY: Float,
    val tickTopY: Float,
    val tiersTopY: Float,
    val tiersBottomY: Float,
    val spineCols: List<SpineColumn>,
    val isolatedPointTicks: List<IsolatedPointTick>,
    val linearSegs: List<BandLinearSegment>,
    val tiersLayout: Map<Int, TierLayout>,
    val displayOrder: List<Int>,
    val finestIntervalTierIdx: Int
) {
    fun linearXForTime(t: Double): Float {
        if (!t.isFinite() || linearSegs.isEmpty()) return originX
        if (t <= linearSegs.first().t0) return linearSegs.first().x0
        val last = linearSegs.last()
        if (t >= last.t1) return last.x1
        var lo = 0
        var hi = linearSegs.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (linearSegs[mid].t1 < t) lo = mid + 1 else hi = mid
        }
        val seg = linearSegs[lo]
        if (t >= seg.t0 && t <= seg.t1) {
            val dt = seg.t1 - seg.t0
            val raw = if (dt <= 0.0) seg.x0 else (seg.x0 + ((t - seg.t0) / dt) * (seg.x1 - seg.x0)).toFloat()
            return TextGridSafeMath.safeFinite(raw, seg.x0)
        }
        return originX
    }

    fun elasticXForTime(t: Double): Float {
        if (!t.isFinite() || spineCols.isEmpty()) return originX
        if (t <= spineCols.first().time) return spineCols.first().x
        val last = spineCols.last()
        if (t >= last.time) return last.x
        var lo = 0
        var hi = spineCols.lastIndex - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val a = spineCols[mid]
            val b = spineCols[mid + 1]
            when {
                t < a.time -> hi = mid - 1
                t > b.time -> lo = mid + 1
                else -> {
                    val dt = b.time - a.time
                    val raw = if (dt <= 0.0) a.x else (a.x + ((t - a.time) / dt) * (b.x - a.x)).toFloat()
                    return TextGridSafeMath.safeFinite(raw, a.x)
                }
            }
        }
        return originX
    }

    fun timeFromElasticX(x: Float): Double {
        if (!x.isFinite() || spineCols.isEmpty()) return startT
        if (x <= spineCols.first().x) return spineCols.first().time
        val last = spineCols.last()
        if (x >= last.x) return last.time
        var lo = 0
        var hi = spineCols.lastIndex - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (spineCols[mid + 1].x < x) lo = mid + 1 else hi = mid
        }
        val a = spineCols[lo]
        val b = spineCols[lo + 1]
        if (x >= a.x && x <= b.x) {
            val span = b.x - a.x
            val raw = if (span <= 0f) a.time else a.time + ((x - a.x) / span.toDouble()) * (b.time - a.time)
            return TextGridSafeMath.safeFinite(raw, a.time)
        }
        return last.time
    }

    fun timeFromLinearX(x: Float): Double {
        if (!x.isFinite() || linearSegs.isEmpty()) return startT
        if (x <= linearSegs.first().x0) return linearSegs.first().t0
        val last = linearSegs.last()
        if (x >= last.x1) return last.t1
        var lo = 0
        var hi = linearSegs.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (linearSegs[mid].x1 < x) lo = mid + 1 else hi = mid
        }
        val seg = linearSegs[lo]
        if (x >= seg.x0 && x <= seg.x1) {
            val w = seg.x1 - seg.x0
            val raw = if (w <= 0f) seg.t0 else seg.t0 + ((x - seg.x0) / w.toDouble()) * (seg.t1 - seg.t0)
            return TextGridSafeMath.safeFinite(raw, seg.t0)
        }
        return last.t1
    }
}

data class DualScaleLayoutOptions(
    val wrapMode: TextGridWrapMode = TextGridWrapMode.AUTO,
    val targetWidthDp: Float = 380f,
    val scaleMode: TextGridScaleMode = TextGridScaleMode.ELASTIC,
    val tickPrecision: TextGridTickPrecision = TextGridTickPrecision.P3,
    val tickFixedDecimals: Boolean = false,
    val viewDomain: TimeRange? = null,
    val richOptions: RichLayoutOptions = RichLayoutOptions(),
    val fontScale: Float = 1f,
    val hiddenTierIndices: Set<Int> = emptySet(),
    val compactMode: Boolean = false
) {
    companion object {
        fun fromVisualConfig(
            config: TextGridVisualConfig,
            targetWidthDp: Float,
            viewDomain: TimeRange? = null,
            hiddenTierIndices: Set<Int> = emptySet(),
            wrapOverride: TextGridWrapMode? = null,
            scaleOverride: TextGridScaleMode? = null,
            compactMode: Boolean = false,
            fontScale: Float = 1f
        ): DualScaleLayoutOptions {
            val safeFontScale = TextGridSafeMath.safeCoerceIn(fontScale, 0.75f, 1.8f, 1f)
            return DualScaleLayoutOptions(
                wrapMode = wrapOverride ?: config.wrapMode,
                targetWidthDp = targetWidthDp,
                scaleMode = scaleOverride ?: config.scaleMode,
                tickPrecision = config.tickPrecision,
                viewDomain = viewDomain,
                richOptions = RichLayoutOptions(
                    hideMetaSymbols = !config.showRichWhitespace,
                    trigraphMode = if (config.showRichWhitespace) TrigraphDisplayMode.AUTO else TrigraphDisplayMode.RAW_ONLY,
                    fontScale = safeFontScale
                ),
                fontScale = safeFontScale,
                hiddenTierIndices = hiddenTierIndices,
                compactMode = compactMode
            )
        }
    }
}

data class ScoreLayout(
    val widthDp: Float,
    val heightDp: Float,
    val padX: Float,
    val padTop: Float,
    val padBottom: Float,
    val hideTicks: Boolean,
    val isTinyView: Boolean,
    val scaleMode: TextGridScaleMode,
    val effectiveWrapMode: TextGridWrapMode,
    val autoVirtualizedSingleRow: Boolean,
    val spineT: DoubleArray,
    val colCollapsed: BooleanArray,
    val bands: List<BandLayout>,
    val colIsCrossSliver: BooleanArray = BooleanArray(colCollapsed.size),
    val colHasAnomaly: BooleanArray = BooleanArray(colCollapsed.size),
    val fontScale: Float = 1f,
    val richOptions: RichLayoutOptions = RichLayoutOptions()
)

/**
 * Pure read-only Dual-Scale Speech Score layout engine (dp coordinate space).
 *
 * All geometry inputs, intermediates, and outputs are strictly finite-guarded against `NaN`,
 * `Infinity`, zero-duration files, empty tiers, and narrow/zero-width viewport constraints.
 */
object DualScaleLayoutEngine {

    const val VIRTUALIZATION_COLUMN_THRESHOLD = 2500
    const val SILENCE_THRESHOLD_SEC = 1.6
    const val MAX_LOGICAL_DIMENSION_DP = 16_777_216f
    private val CONTINUATION_WS_REGEX = Regex("[\n\t]+")

    fun computeLayout(
        doc: TextGridDocument,
        options: DualScaleLayoutOptions,
        measurer: TextWidthMeasurer = HeuristicTextWidthMeasurer
    ): ScoreLayout {
        val visibleIndices = doc.tiers.indices.filter { it !in options.hiddenTierIndices }
        val hiddenSet = if (visibleIndices.isNotEmpty()) options.hiddenTierIndices else emptySet()
        fun isTierVisible(ti: Int): Boolean = ti !in hiddenSet

        val isLinear = options.scaleMode == TextGridScaleMode.LINEAR
        val targetW = TextGridSafeMath.safeCoerceIn(options.targetWidthDp, 220f, 4096f, 360f)
        val fontScale = TextGridSafeMath.safeCoerceIn(options.fontScale, 0.75f, 1.8f, 1f)
        val isCompactView = targetW < 640f
        val isTinyView = targetW < 440f

        fun safeMeasure(text: String, role: ScoreFontRole): Float {
            if (text.isEmpty()) return 0f
            return TextGridSafeMath.safeCoerceIn(measurer.measurePx(text, role, fontScale), 0f, 4096f, 0f)
        }

        val padX = when {
            options.compactMode -> 8f
            isTinyView -> 10f
            isCompactView -> 14f
            else -> 18f
        }
        val padTop = when {
            options.compactMode -> 8f
            isTinyView -> 12f
            else -> 14f
        }
        val padBottom = when {
            options.compactMode -> 8f
            isTinyView -> 12f
            else -> 14f
        }

        // Pure read-only top geometry: sleek 1:1 true-duration bar -> restrained elastic bridge -> clean horizontal ticks
        val linearH = if (options.compactMode) 6f else 7f
        val neckH = when {
            isLinear -> 0f
            options.compactMode -> 8f
            else -> 13f
        }
        val tierGap = if (options.compactMode) 4f else 6f
        val bandGap = if (options.compactMode) 14f else if (isTinyView) 20f else 24f
        val minColW = if (isTinyView) 17f else 19f
        val minFloorW = if (isTinyView) 16f else 18f
        val minSliverW = if (isTinyView) 3f else 4f
        val silenceCollapseW = if (isTinyView) 36f else 44f
        val effectiveRichOpts = options.richOptions.copy(fontScale = fontScale)
        val hideTicks = options.tickPrecision == TextGridTickPrecision.NONE || options.compactMode
        val tickBandH = if (hideTicks) 4f else (18f * fontScale).coerceAtLeast(16f)

        val viewDomain = options.viewDomain?.takeIf { it.isValid }
        val vMin = viewDomain?.start ?: Double.NEGATIVE_INFINITY
        val vMax = viewDomain?.end ?: Double.POSITIVE_INFINITY

        fun normT(t: Double): Double = if (t == 0.0) 0.0 else t

        // 1. Collect sorted finite spine timestamps
        val tsSet = LinkedHashSet<Double>()
        fun addTs(t: Double) {
            if (t.isFinite() && t >= vMin && t <= vMax) tsSet.add(normT(t))
        }
        if (viewDomain != null) {
            addTs(vMin)
            addTs(vMax)
        } else {
            addTs(doc.xmin)
            addTs(doc.xmax)
        }
        for (ti in doc.tiers.indices) {
            if (!isTierVisible(ti)) continue
            val tier = doc.tiers[ti]
            addTs(tier.xmin)
            addTs(tier.xmax)
            if (tier is TextGridTier.IntervalTier) {
                for (iv in tier.intervals) {
                    addTs(iv.xmin)
                    addTs(iv.xmax)
                }
            }
        }
        if (tsSet.size <= 2) {
            val ptTimes = ArrayList<Double>()
            for (ti in doc.tiers.indices) {
                if (!isTierVisible(ti)) continue
                val tier = doc.tiers[ti]
                if (tier is TextGridTier.TextTier) {
                    for (pt in tier.points) {
                        if (pt.number.isFinite() && pt.number >= vMin && pt.number <= vMax) {
                            ptTimes.add(normT(pt.number))
                        }
                    }
                }
            }
            ptTimes.sort()
            var lastAdded = Double.NEGATIVE_INFINITY
            for (t in ptTimes) {
                if (t - lastAdded >= 0.25) {
                    tsSet.add(t)
                    lastAdded = t
                }
            }
        }

        val spineT = if (tsSet.isEmpty()) doubleArrayOf(0.0) else tsSet.toDoubleArray().also { it.sort() }
        val tToIdx = HashMap<Double, Int>(spineT.size * 2)
        for (i in spineT.indices) tToIdx[spineT[i]] = i
        fun spineIdx(t: Double): Int? = tToIdx[normT(t)]

        val spineUsage = IntArray(spineT.size)
        for (ti in doc.tiers.indices) {
            if (!isTierVisible(ti)) continue
            val tier = doc.tiers[ti]
            val used = HashSet<Int>()
            if (tier.xmin.isFinite() && tier.xmin != doc.xmin) spineIdx(tier.xmin)?.let { used.add(it) }
            if (tier.xmax.isFinite() && tier.xmax != doc.xmax) spineIdx(tier.xmax)?.let { used.add(it) }
            when (tier) {
                is TextGridTier.IntervalTier -> {
                    for (iv in tier.intervals) {
                        spineIdx(iv.xmin)?.let { used.add(it) }
                        spineIdx(iv.xmax)?.let { used.add(it) }
                    }
                }
                is TextGridTier.TextTier -> {
                    for (pt in tier.points) {
                        spineIdx(pt.number)?.let { used.add(it) }
                    }
                }
            }
            for (idx in used) spineUsage[idx]++
        }

        // 2. Refined Gutter width calculation
        var maxTierNameW = 24f
        for (ti in doc.tiers.indices) {
            if (!isTierVisible(ti)) continue
            val name = doc.tiers[ti].name
            val w = if (name.isEmpty()) 14f else safeMeasure(name, ScoreFontRole.TIER_NAME)
            if (w > maxTierNameW) maxTierNameW = w
        }
        val gutterMin = when {
            options.compactMode -> 52f
            isTinyView -> 64f
            isCompactView -> 78f
            else -> 92f
        }
        val gutterMax = when {
            options.compactMode -> 76f
            isTinyView -> 88f
            isCompactView -> 114f
            else -> 148f
        } * max(1f, fontScale)
        val gutterFull = TextGridSafeMath.safeCoerceIn(
            ceil((if (isTinyView || options.compactMode) 28f else 36f) + maxTierNameW + 10f),
            gutterMin,
            gutterMax,
            gutterMin
        )
        val gutterSubsequent = if (isTinyView && !options.compactMode) 40f else gutterFull
        val rightOverhang = if (options.compactMode) 6f else 10f

        // 3. Adaptive tick labels (horizontal, zero overlap)
        val tickStrings = if (hideTicks) {
            Array(spineT.size) { "" }
        } else {
            TextGridRichText.buildDisplayTickStrings(
                spineT = spineT,
                precisionDigits = options.tickPrecision.maxDecimals,
                fixedDecimals = options.tickFixedDecimals
            )
        }

        // 4. Per-tier anomaly detection & overlap lane packing
        val tierMetas = Array<TierLayoutMeta>(doc.tiers.size) { ti ->
            when (val tier = doc.tiers[ti]) {
                is TextGridTier.IntervalTier -> buildIntervalTierMeta(tier)
                is TextGridTier.TextTier -> {
                    val finitePts = tier.points
                        .mapIndexed { idx, pt -> PositionedPoint(pt, idx) }
                        .filter { it.point.number.isFinite() }
                        .sortedBy { it.point.number }
                    TierLayoutMeta.TextMeta(finitePts)
                }
            }
        }

        // 5. Large-file virtualization safeguard
        val numCols = max(0, spineT.size - 1)
        val autoVirtualized = options.wrapMode == TextGridWrapMode.AUTO && numCols > VIRTUALIZATION_COLUMN_THRESHOLD
        val effectiveWrapMode = if (autoVirtualized) TextGridWrapMode.SINGLE else options.wrapMode

        val colCollapsed = BooleanArray(numCols)
        val colIsCrossSliver = BooleanArray(numCols)
        val colHasActive = BooleanArray(numCols)
        val colHasAnomaly = BooleanArray(numCols)
        val colExactAtom = BooleanArray(numCols)
        val colInteriorPt = BooleanArray(numCols)
        val dx = FloatArray(numCols) { minColW }
        val linearDx = DoubleArray(numCols)
        val colFloor = FloatArray(numCols) { minColW }
        val maxBandContentW = TextGridSafeMath.safeAtLeast(targetW - padX * 2f - gutterFull - rightOverhang, 120f)
        var hasAnyActiveTextAll = false

        // Precompute per-column activity, structural anomalies, exact single-tier atoms, and interior points
        // in O(C + I + (A + P) log C) using difference arrays, two-pointer scans, and binary search.
        if (numCols > 0) {
            val activeDiff = IntArray(numCols + 1)
            val anomalyDiff = IntArray(numCols + 1)

            fun markAnomalySpanRange(sMin: Double, sMax: Double) {
                var lo = 0
                var hi = numCols
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (sMin < spineT[mid + 1] - 1e-12) hi = mid else lo = mid + 1
                }
                val startCol = lo
                lo = startCol
                hi = numCols
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (sMax > spineT[mid] + 1e-12) lo = mid + 1 else hi = mid
                }
                val endCol = lo
                if (startCol < endCol) {
                    anomalyDiff[startCol]++
                    anomalyDiff[endCol]--
                }
            }

            for (ti in doc.tiers.indices) {
                if (!isTierVisible(ti)) continue
                when (val tm = tierMetas[ti]) {
                    is TierLayoutMeta.IntervalMeta -> {
                        var exactPtr = 0
                        for (piv in tm.normalIntervals) {
                            val iv = piv.interval
                            while (exactPtr < numCols && iv.xmin - spineT[exactPtr] > 1e-12) {
                                exactPtr++
                            }
                            var k = exactPtr
                            while (k < numCols && spineT[k] - iv.xmin <= 1e-12) {
                                if (abs(iv.xmin - spineT[k]) <= 1e-12 && abs(iv.xmax - spineT[k + 1]) <= 1e-12) {
                                    colExactAtom[k] = true
                                }
                                k++
                            }
                            if (iv.text.isNotEmpty()) {
                                val aIdx = spineIdx(iv.xmin) ?: lowerBoundDouble(spineT, iv.xmin)
                                val bIdx = spineIdx(iv.xmax) ?: (upperBoundDouble(spineT, iv.xmax) - 1)
                                val startCol = aIdx.coerceIn(0, numCols)
                                val endCol = bIdx.coerceIn(0, numCols)
                                if (startCol < endCol) {
                                    activeDiff[startCol]++
                                    activeDiff[endCol]--
                                }
                            }
                        }
                        for (g in tm.gaps) {
                            markAnomalySpanRange(g.xmin, g.xmax)
                        }
                        for (ov in tm.overlaps) {
                            markAnomalySpanRange(ov.xmin, ov.xmax)
                        }
                        for (z in tm.zeroIntervals) {
                            val zt = z.interval.xmin
                            var lo = 0
                            var hi = numCols
                            while (lo < hi) {
                                val mid = (lo + hi) ushr 1
                                if (zt <= spineT[mid + 1] + 1e-12) hi = mid else lo = mid + 1
                            }
                            val startCol = lo
                            lo = startCol
                            hi = numCols
                            while (lo < hi) {
                                val mid = (lo + hi) ushr 1
                                if (zt >= spineT[mid] - 1e-12) lo = mid + 1 else hi = mid
                            }
                            val endCol = lo
                            if (startCol < endCol) {
                                anomalyDiff[startCol]++
                                anomalyDiff[endCol]--
                            }
                        }
                    }
                    is TierLayoutMeta.TextMeta -> {
                        var lastCol = -1
                        for (ppt in tm.finitePoints) {
                            val t = ppt.point.number
                            if (t <= spineT[0]) continue
                            if (t >= spineT[numCols]) break
                            val u = lowerBoundDouble(spineT, t)
                            if (u <= 0 || u > numCols || spineT[u] == t) continue
                            val col = u - 1
                            if (col != lastCol) {
                                lastCol = col
                                colHasActive[col] = true
                                if (ppt.point.mark.isNotEmpty()) colInteriorPt[col] = true
                            }
                        }
                    }
                }
            }

            var activeAcc = 0
            var anomalyAcc = 0
            for (i in 0 until numCols) {
                activeAcc += activeDiff[i]
                anomalyAcc += anomalyDiff[i]
                if (activeAcc > 0) colHasActive[i] = true
                if (anomalyAcc > 0) colHasAnomaly[i] = true
                if (colHasActive[i]) hasAnyActiveTextAll = true
            }
        }

        // 6. Solve column widths (LINEAR vs ELASTIC)
        val unwrappedRichCache = HashMap<Long, RichTextLayout>()
        val zeroRichCache = HashMap<Long, RichTextLayout>()
        fun richCacheKey(ti: Int, origIdx: Int): Long = (ti.toLong() shl 32) or (origIdx.toLong() and 0xFFFF_FFFFL)

        if (isLinear) {
            val spanRaw = if (spineT.size >= 2) spineT.last() - spineT.first() else 0.0
            val totalSpanT = TextGridSafeMath.safeAtLeast(spanRaw, 1e-6)
            val basePxPerSec = TextGridSafeMath.safeCoerceIn(maxBandContentW.toDouble() / totalSpanT, 1.0, 20000.0, 100.0)
            val linearPxPerSec = if (effectiveWrapMode == TextGridWrapMode.SINGLE) {
                basePxPerSec
            } else {
                val targetDensity = TextGridSafeMath.safeCoerceIn((numCols * 24.0) / totalSpanT, 200.0, 460.0, 240.0)
                max(basePxPerSec, targetDensity)
            }
            for (i in 0 until numCols) {
                val dt = TextGridSafeMath.safeAtLeast(spineT[i + 1] - spineT[i], 0.0)
                val rawW = TextGridSafeMath.safeCoerceIn(dt * linearPxPerSec, 0.0, MAX_LOGICAL_DIMENSION_DP.toDouble(), 0.0)
                linearDx[i] = rawW
                dx[i] = TextGridSafeMath.safeCoerceIn(rawW.toFloat(), 0f, MAX_LOGICAL_DIMENSION_DP, 0f)
                colFloor[i] = dx[i]
            }
        } else {
            for (i in 0 until numCols) {
                val dt = TextGridSafeMath.safeAtLeast(spineT[i + 1] - spineT[i], 0.0)
                val hasActive = colHasActive[i]
                val hasAnomaly = colHasAnomaly[i]
                val isExactSingleTierAtom = colExactAtom[i]
                val hasInteriorPoint = colInteriorPt[i]

                // Only fold a long pause when the document has actual annotations, ALL visible tiers
                // are silent, AND the column contains no structural anomaly (gap / overlap / zero-duration).
                val shouldCollapse = hasAnyActiveTextAll &&
                    !hasActive &&
                    !hasAnomaly &&
                    dt >= SILENCE_THRESHOLD_SEC

                if (shouldCollapse) {
                    colCollapsed[i] = true
                    dx[i] = silenceCollapseW
                    colFloor[i] = silenceCollapseW
                } else {
                    val naturalW = if (!hasActive) {
                        TextGridSafeMath.safeRoundToInt(8.0 + 130.0 * max(dt, 0.001), minColW.toInt()).toFloat()
                    } else {
                        TextGridSafeMath.safeRoundToInt(10.0 + 62.0 * max(dt, 0.001).pow(0.72), minColW.toInt()).toFloat()
                    }
                    if (!isExactSingleTierAtom && !hasInteriorPoint) {
                        // Cross-tier micro-offset overlap sliver: exempt from MIN_COL_W inflation
                        colIsCrossSliver[i] = true
                        val sliverW = min(
                            naturalW,
                            max(minSliverW, TextGridSafeMath.safeRoundToInt(dt * 110.0, minSliverW.toInt()).toFloat())
                        )
                        dx[i] = TextGridSafeMath.safeCoerceIn(sliverW, minSliverW, 2048f, minSliverW)
                        colFloor[i] = dx[i]
                    } else {
                        dx[i] = TextGridSafeMath.safeCoerceIn(max(minColW, naturalW), minColW, 2048f, minColW)
                        val acousticFloor = if (dt >= 0.25) {
                            min(
                                TextGridSafeMath.safeRoundToInt(maxBandContentW * 0.2f, minFloorW.toInt()).toFloat(),
                                max(minFloorW, TextGridSafeMath.safeRoundToInt(8.0 + 14.0 * dt, minFloorW.toInt()).toFloat())
                            )
                        } else {
                            minFloorW
                        }
                        colFloor[i] = min(dx[i], acousticFloor)
                    }
                }
            }

            // Duration-weighted interval text widening & zero-duration neighbor expansion
            val maxSingleIntervalW = if (effectiveWrapMode == TextGridWrapMode.SINGLE) {
                360f
            } else {
                min(360f, max(120f, floor(maxBandContentW * 0.72f)))
            }
            val maxGlossIntervalW = if (effectiveWrapMode == TextGridWrapMode.SINGLE) {
                440f
            } else {
                min(440f, max(120f, floor(maxBandContentW * 0.85f)))
            }

            for (ti in doc.tiers.indices) {
                if (!isTierVisible(ti)) continue
                val tm = tierMetas[ti] as? TierLayoutMeta.IntervalMeta ?: continue
                for (piv in tm.normalIntervals) {
                    val iv = piv.interval
                    if (iv.text.isEmpty()) continue
                    val aIdx = spineIdx(max(vMin, iv.xmin)) ?: continue
                    val bIdx = spineIdx(min(vMax, iv.xmax)) ?: continue
                    if (bIdx <= aIdx) continue

                    var curSpanW = 0f
                    var curFloorSpanW = 0f
                    for (c in aIdx until bIdx) {
                        curSpanW += dx[c]
                        curFloorSpanW += colFloor[c]
                    }
                    val unwrapped = TextGridRichText.layoutRichText(
                        str = iv.text,
                        maxWidthPx = 0f,
                        role = ScoreFontRole.INTERVAL_TEXT,
                        measurer = measurer,
                        isEditMode = false,
                        options = effectiveRichOpts
                    )
                    unwrappedRichCache[richCacheKey(ti, piv.origIndex)] = unwrapped
                    val capW = if (unwrapped.gloss != null || unwrapped.glossLines.isNotEmpty()) {
                        maxGlossIntervalW
                    } else {
                        maxSingleIntervalW
                    }
                    val textPad = if (unwrapped.width <= 24f) 16f else 22f
                    val floorPad = if (unwrapped.width <= 24f) 14f else 20f
                    val desiredW = min(unwrapped.width + textPad, max(curSpanW, capW))
                    val desiredFloorW = min(unwrapped.width + floorPad, max(curFloorSpanW, capW))
                    if (curSpanW < desiredW || curFloorSpanW < desiredFloorW) {
                        var useAll = true
                        for (c in aIdx until bIdx) {
                            if (!colCollapsed[c]) {
                                useAll = false
                                break
                            }
                        }
                        var totalWeight = 0.0
                        for (c in aIdx until bIdx) {
                            if (!useAll && colCollapsed[c]) continue
                            totalWeight += max(1e-4, spineT[c + 1] - spineT[c])
                        }
                        if (totalWeight > 0.0) {
                            val extraDx = max(0f, desiredW - curSpanW)
                            val extraFloor = max(0f, desiredFloorW - curFloorSpanW)
                            for (c in aIdx until bIdx) {
                                if (!useAll && colCollapsed[c]) continue
                                val share = max(1e-4, spineT[c + 1] - spineT[c]) / totalWeight
                                if (extraDx > 0f) {
                                    dx[c] += TextGridSafeMath.safeCoerceIn((extraDx * share).toFloat(), 0f, 1024f, 0f)
                                }
                                if (extraFloor > 0f) {
                                    colFloor[c] += TextGridSafeMath.safeCoerceIn((extraFloor * share).toFloat(), 0f, 1024f, 0f)
                                }
                            }
                        }
                    }
                }

                // Zero-duration interval neighbor column widening so badges don't crush adjacent text
                if (tm.zeroIntervals.any { it.interval.text.isNotEmpty() }) {
                    val labeledEndTimes = DoubleArray(tm.normalIntervals.size)
                    var labeledEndCount = 0
                    for (piv in tm.normalIntervals) {
                        if (piv.interval.text.isNotEmpty()) {
                            labeledEndTimes[labeledEndCount++] = piv.interval.xmax
                        }
                    }
                    val sortedLabeledEnds = if (labeledEndCount == labeledEndTimes.size) {
                        labeledEndTimes.also { it.sort() }
                    } else {
                        labeledEndTimes.copyOf(labeledEndCount).also { it.sort() }
                    }
                    fun hasLabeledEndingAt(t: Double): Boolean {
                        if (sortedLabeledEnds.isEmpty()) return false
                        var lo = 0
                        var hi = sortedLabeledEnds.size
                        while (lo < hi) {
                            val mid = (lo + hi) ushr 1
                            if (t - sortedLabeledEnds[mid] > 1e-12) lo = mid + 1 else hi = mid
                        }
                        return lo < sortedLabeledEnds.size && abs(sortedLabeledEnds[lo] - t) <= 1e-12
                    }

                    for (zIv in tm.zeroIntervals) {
                        if (zIv.interval.text.isEmpty()) continue
                        val zIdx = spineIdx(zIv.interval.xmin) ?: continue
                        val zRich = TextGridRichText.layoutRichText(
                            str = zIv.interval.text,
                            maxWidthPx = 120f,
                            role = ScoreFontRole.POINT_TEXT,
                            measurer = measurer,
                            isEditMode = false,
                            options = effectiveRichOpts
                        )
                        zeroRichCache[richCacheKey(ti, zIv.origIndex)] = zRich
                        val halfNeed = min(84f, TextGridSafeMath.safeCeil((zRich.width + 8f) * 0.5f, 16f) + 4f)
                        val cL = zIdx - 1
                        val cR = zIdx
                        if (cL >= 0 && !colCollapsed[cL]) {
                            val hasLabeledLeft = hasLabeledEndingAt(zIv.interval.xmin)
                            val targetL = if (hasLabeledLeft) {
                                dx[cL] + min(36f, TextGridSafeMath.safeCeil(halfNeed * 0.65f, 0f))
                            } else {
                                max(dx[cL], halfNeed)
                            }
                            val floorL = if (hasLabeledLeft) {
                                colFloor[cL] + min(28f, TextGridSafeMath.safeCeil(halfNeed * 0.55f, 0f))
                            } else {
                                max(colFloor[cL], min(72f, halfNeed))
                            }
                            dx[cL] = max(dx[cL], targetL)
                            colFloor[cL] = min(dx[cL], max(colFloor[cL], floorL))
                        }
                        if (cR < numCols && !colCollapsed[cR]) {
                            val hasLabeledRight = hasLabeledIntervalStartingAt(tm.normalIntervals, zIv.interval.xmin)
                            val targetR = if (hasLabeledRight) {
                                dx[cR] + min(36f, TextGridSafeMath.safeCeil(halfNeed * 0.65f, 0f))
                            } else {
                                max(dx[cR], halfNeed)
                            }
                            val floorR = if (hasLabeledRight) {
                                colFloor[cR] + min(28f, TextGridSafeMath.safeCeil(halfNeed * 0.55f, 0f))
                            } else {
                                max(colFloor[cR], min(72f, halfNeed))
                            }
                            dx[cR] = max(dx[cR], targetR)
                            colFloor[cR] = min(dx[cR], max(colFloor[cR], floorR))
                        }
                    }
                }
            }

            // Bounded Point Tier width feedback: allow adjacent non-empty points within the same or adjacent
            // columns to gently widen their host column by up to +16dp so nearby short marks stay on one row.
            if (numCols > 0) {
                val maxPtColFeedback = 16f
                val ptColExtra = FloatArray(numCols)
                fun findColForTime(t: Double): Int {
                    if (t < spineT[0] || t > spineT[numCols]) return -1
                    var lo = 0
                    var hi = numCols - 1
                    while (lo <= hi) {
                        val mid = (lo + hi) ushr 1
                        when {
                            t < spineT[mid] -> hi = mid - 1
                            t > spineT[mid + 1] -> lo = mid + 1
                            else -> return mid
                        }
                    }
                    return -1
                }
                for (ti in doc.tiers.indices) {
                    if (!isTierVisible(ti)) continue
                    val tm = tierMetas[ti] as? TierLayoutMeta.TextMeta ?: continue
                    val marked = tm.finitePoints.filter { ppt ->
                        ppt.point.mark.isNotEmpty() && ppt.point.number >= spineT[0] && ppt.point.number <= spineT[numCols]
                    }
                    if (marked.size < 2) continue
                    val widths = FloatArray(marked.size) { k ->
                        val r = TextGridRichText.layoutRichText(
                            str = marked[k].point.mark,
                            maxWidthPx = 160f,
                            role = ScoreFontRole.POINT_TEXT,
                            measurer = measurer,
                            isEditMode = false,
                            options = effectiveRichOpts
                        )
                        max(18f, TextGridSafeMath.safeCeil(r.width, 18f) + 10f)
                    }
                    for (k in 0 until marked.lastIndex) {
                        val p0 = marked[k].point
                        val p1 = marked[k + 1].point
                        if (p1.number <= p0.number) continue
                        val c0 = findColForTime(p0.number)
                        val c1 = findColForTime(p1.number)
                        if (c0 < 0 || c1 < 0) continue
                        val needDist = (widths[k] + widths[k + 1]) * 0.5f + 3f
                        if (c0 == c1 && !colCollapsed[c0]) {
                            val dtCol = spineT[c0 + 1] - spineT[c0]
                            if (dtCol <= 0.0) continue
                            val curDist = (((p1.number - p0.number) / dtCol) * dx[c0]).toFloat()
                            if (curDist < needDist) {
                                val reqColW = ((needDist * dtCol) / (p1.number - p0.number)).toFloat()
                                val add = TextGridSafeMath.safeCoerceIn(reqColW - dx[c0], 0f, maxPtColFeedback, 0f)
                                if (add > ptColExtra[c0]) ptColExtra[c0] = add
                            }
                        } else if (c1 == c0 + 1 && !colCollapsed[c0] && !colCollapsed[c1]) {
                            val dt0 = spineT[c0 + 1] - spineT[c0]
                            val dt1 = spineT[c1 + 1] - spineT[c1]
                            if (dt0 <= 0.0 || dt1 <= 0.0) continue
                            val curDist = ((((spineT[c0 + 1] - p0.number) / dt0) * dx[c0]) +
                                (((p1.number - spineT[c1]) / dt1) * dx[c1])).toFloat()
                            if (curDist < needDist) {
                                val deficit = needDist - curDist
                                val halfAdd = TextGridSafeMath.safeCoerceIn(deficit * 0.65f, 0f, maxPtColFeedback, 0f)
                                if (halfAdd > ptColExtra[c0]) ptColExtra[c0] = halfAdd
                                if (halfAdd > ptColExtra[c1]) ptColExtra[c1] = halfAdd
                            }
                        }
                    }
                }
                for (c in 0 until numCols) {
                    if (ptColExtra[c] > 0f) {
                        dx[c] += ptColExtra[c]
                        colFloor[c] += ptColExtra[c]
                    }
                    if (colFloor[c] > dx[c]) colFloor[c] = dx[c]
                }
            }
        }

        // 7. Determine finest IntervalTier & display tier order (natural top-to-bottom order)
        var finestIntervalTierIdx = -1
        var maxIvCount = -1
        for (ti in doc.tiers.indices) {
            if (!isTierVisible(ti)) continue
            val t = doc.tiers[ti]
            if (t is TextGridTier.IntervalTier && t.intervals.size > maxIvCount) {
                maxIvCount = t.intervals.size
                finestIntervalTierIdx = ti
            }
        }
        val displayOrder = doc.tiers.indices.filter { isTierVisible(it) }

        // 8. Pause-aware Knuth-Plass DP balanced line wrapping
        val bandRanges = ArrayList<Pair<Int, Int>>()
        if (effectiveWrapMode == TextGridWrapMode.SINGLE || numCols == 0) {
            bandRanges.add(0 to (spineT.size - 1))
        } else {
            val prefW = DoubleArray(numCols + 1)
            for (i in 0 until numCols) prefW[i + 1] = prefW[i] + dx[i].toDouble()

            val diff = DoubleArray(numCols + 1)
            for (ti in doc.tiers.indices) {
                if (!isTierVisible(ti)) continue
                val tm = tierMetas[ti] as? TierLayoutMeta.IntervalMeta ?: continue
                for (piv in tm.normalIntervals) {
                    val iv = piv.interval
                    if (iv.xmax <= vMin || iv.xmin >= vMax) continue
                    val aIdx = if (iv.xmin < vMin) 0 else (spineIdx(max(vMin, iv.xmin)) ?: continue)
                    val bIdx = if (iv.xmax > vMax) numCols else (spineIdx(min(vMax, iv.xmax)) ?: continue)
                    if (bIdx - aIdx >= 2) {
                        val w = if (iv.text.isNotEmpty()) 120.0 else 18.0
                        diff[aIdx + 1] += w
                        diff[bIdx] -= w
                    }
                }
            }
            val cutPenalty = DoubleArray(numCols + 1)
            var accPen = 0.0
            for (k in 1 until numCols) {
                accPen += diff[k]
                cutPenalty[k] = accPen
            }

            val breakCost = DoubleArray(numCols + 1)
            for (k in 1 until numCols) {
                breakCost[k] = cutPenalty[k] - min(spineUsage[k], 4) * 10.0 - (if (colCollapsed[k - 1]) 20.0 else 0.0)
            }

            val availW0 = maxBandContentW.toDouble()
            val availWRest = TextGridSafeMath.safeAtLeast(targetW - padX * 2f - gutterSubsequent - rightOverhang, 120f).toDouble()

            if (prefW[numCols] <= availW0 + 1.0) {
                bandRanges.add(0 to numCols)
            } else {
                val estBands = max(2, 1 + TextGridSafeMath.safeRoundToInt(ceil((prefW[numCols] - availW0) / availWRest), 1))
                val targetFillRatio = TextGridSafeMath.safeCoerceIn(
                    prefW[numCols] / (availW0 + (estBands - 1) * availWRest),
                    0.62,
                    0.92,
                    0.78
                )
                val dp = DoubleArray(numCols + 1) { Double.POSITIVE_INFINITY }
                dp[numCols] = 0.0
                val nextIdx = IntArray(numCols + 1)
                val bandBase = 28.0

                for (i in numCols - 1 downTo 0) {
                    val avail = if (i == 0) availW0 else availWRest
                    var maxK = i + 1
                    while (maxK < numCols && prefW[maxK + 1] - prefW[i] <= avail) {
                        maxK++
                    }
                    var bestCost = Double.POSITIVE_INFINITY
                    var bestK = maxK
                    for (k in (i + 1)..maxK) {
                        val runW = prefW[k] - prefW[i]
                        val fill = runW / avail
                        val cost = if (k == numCols) {
                            val shortage = if (i > 0) max(0.0, targetFillRatio - fill) else 0.0
                            bandBase + if (i > 0) {
                                160.0 * shortage * shortage + if (fill < 0.45) 90.0 * (0.45 - fill) else 0.0
                            } else 0.0
                        } else {
                            val dev = max(0.0, targetFillRatio - fill)
                            val excess = max(0.0, fill - targetFillRatio)
                            val tinyGuard = if (fill < 0.38 && k < maxK) 400.0 * (0.38 - fill).pow(2) else 0.0
                            bandBase + breakCost[k] +
                                220.0 * dev * dev +
                                55.0 * (1.0 - fill).pow(2) +
                                35.0 * excess * excess +
                                tinyGuard +
                                dp[k]
                        }
                        if (cost < bestCost) {
                            bestCost = cost
                            bestK = k
                        }
                    }
                    dp[i] = bestCost
                    nextIdx[i] = bestK
                }

                var cur = 0
                while (cur < numCols) {
                    val next = if (nextIdx[cur] > cur && nextIdx[cur] <= numCols) nextIdx[cur] else cur + 1
                    bandRanges.add(cur to next)
                    cur = next
                }
            }
        }

        // Helper: does any visible IntervalTier start a non-empty interval at `breakT`?
        // Used to assign wrap-boundary zero-duration intervals & points to exactly one band.
        fun hasNonEmptyOnsetAt(breakT: Double): Boolean {
            for (ti in doc.tiers.indices) {
                if (!isTierVisible(ti)) continue
                val tm = tierMetas[ti] as? TierLayoutMeta.IntervalMeta ?: continue
                if (hasLabeledIntervalStartingAt(tm.normalIntervals, breakT)) {
                    return true
                }
            }
            return false
        }

        // Prefix sum for O(1) collapsed-column range queries across any interval span
        val collapsedPrefix = IntArray(numCols + 1)
        for (c in 0 until numCols) {
            collapsedPrefix[c + 1] = collapsedPrefix[c] + if (colCollapsed[c]) 1 else 0
        }

        // Sweep-line cursors & active-spanning lists per IntervalTier so multi-band layout
        // never re-scans all document intervals per band (O(I + totalVisible) across all bands).
        val intervalCursors = IntArray(doc.tiers.size)
        val activeSpanningIntervals = Array(doc.tiers.size) { ArrayList<PositionedInterval>() }

        // 9. Build concrete BandLayout geometries (with Weighted PAVA optimal redistribution)
        var curY = padTop
        var totalWidth = 0f
        val bandLayouts = ArrayList<BandLayout>(bandRanges.size)
        val effectiveDocMax = if (doc.xmax.isFinite()) min(doc.xmax, vMax) else vMax

        for ((bandIndex, range) in bandRanges.withIndex()) {
            val (startIdx, endIdx) = range
            val gutterW = if (bandIndex == 0) gutterFull else gutterSubsequent
            val originX = padX + gutterW
            val startT = spineT[startIdx]
            val endT = spineT[endIdx]
            val bandCols = max(0, endIdx - startIdx)
            val bandAvailW = TextGridSafeMath.safeAtLeast(targetW - padX * 2f - gutterW - rightOverhang, 120f)

            // 9a. Determine target band content width
            var rawBandW = 0f
            var collapsedSum = 0f
            var activeSum = 0f
            var activeColCount = 0
            for (i in startIdx until endIdx) {
                rawBandW += dx[i]
                if (colCollapsed[i]) {
                    collapsedSum += dx[i]
                } else {
                    activeSum += dx[i]
                    activeColCount++
                }
            }

            var bandContentW = if (bandCols == 0) max(120f, bandAvailW) else max(40f, rawBandW)
            if (!isLinear && bandCols > 0) {
                if (effectiveWrapMode == TextGridWrapMode.SINGLE || bandRanges.size == 1) {
                    val rawTargetActive = bandAvailW - collapsedSum
                    val targetActive = if (effectiveWrapMode == TextGridWrapMode.SINGLE) {
                        rawTargetActive
                    } else {
                        min(rawTargetActive, 220f + activeColCount * 145f)
                    }
                    if (activeSum > 1e-3f && targetActive > activeSum) {
                        bandContentW = max(40f, collapsedSum + targetActive)
                    }
                } else if (activeSum > 1e-3f) {
                    val isLastBand = bandIndex == bandRanges.lastIndex
                    val fillRatio = rawBandW / bandAvailW
                    bandContentW = when {
                        rawBandW > bandAvailW -> {
                            var bandFloorSum = 0f
                            for (i in startIdx until endIdx) {
                                bandFloorSum += if (colCollapsed[i]) dx[i] else colFloor[i]
                            }
                            max(40f, max(bandAvailW, bandFloorSum))
                        }
                        !isLastBand -> {
                            if (fillRatio >= 0.4f) bandAvailW else max(40f, rawBandW)
                        }
                        fillRatio >= 0.85f -> bandAvailW
                        else -> max(40f, TextGridSafeMath.safeRoundToInt(rawBandW, 40).toFloat())
                    }
                }
            }

            // 9b. Compute strictly physical linear track widths and O(N) Weighted PAVA elastic widths
            val linearSegs = ArrayList<BandLinearSegment>(max(1, bandCols))
            val colW = DoubleArray(bandCols)

            if (bandCols > 0) {
                if (isLinear) {
                    var cxLin = originX.toDouble()
                    for (k in 0 until bandCols) {
                        val gi = startIdx + k
                        val w = linearDx[gi]
                        colW[k] = w
                        linearSegs.add(
                            BandLinearSegment(
                                globalIndex = gi,
                                t0 = spineT[gi],
                                t1 = spineT[gi + 1],
                                x0 = TextGridSafeMath.safeFinite(cxLin.toFloat(), originX),
                                x1 = TextGridSafeMath.safeFinite((cxLin + w).toFloat(), originX),
                                collapsed = false,
                                isStretched = false,
                                hasActiveContent = colHasActive[gi]
                            )
                        )
                        cxLin += w
                    }
                    bandContentW = max(40f, TextGridSafeMath.safeFinite((cxLin - originX.toDouble()).toFloat(), bandContentW))
                } else {
                    var activeTime = 0.0
                    var collapsedCount = 0
                    for (i in startIdx until endIdx) {
                        if (colCollapsed[i]) {
                            collapsedCount++
                        } else {
                            activeTime += TextGridSafeMath.safeAtLeast(spineT[i + 1] - spineT[i], 0.0)
                        }
                    }

                    // Keep collapsed silence width identical between linear & elastic tracks whenever feasible
                    val breakLinearW = when {
                        collapsedCount == 0 -> 0.0
                        activeColCount == 0 -> bandContentW.toDouble() / collapsedCount
                        else -> min(
                            silenceCollapseW.toDouble(),
                            min(
                                max(20.0, floor((bandContentW.toDouble() * 0.4) / collapsedCount)),
                                max(16.0, (bandContentW.toDouble() - 20.0) / collapsedCount)
                            )
                        )
                    }
                    val availLinearW = if (activeColCount == 0) {
                        0.0
                    } else {
                        max(20.0, bandContentW.toDouble() - breakLinearW * collapsedCount)
                    }
                    val effectiveTargetBandW = max(
                        bandContentW.toDouble(),
                        breakLinearW * collapsedCount + availLinearW
                    )
                    val linW = DoubleArray(bandCols)
                    val fl = DoubleArray(bandCols)
                    var totalActiveFloor = 0.0
                    for (k in 0 until bandCols) {
                        val gi = startIdx + k
                        val dt = TextGridSafeMath.safeAtLeast(spineT[gi + 1] - spineT[gi], 0.0)
                        if (colCollapsed[gi]) {
                            linW[k] = breakLinearW
                            fl[k] = breakLinearW
                        } else {
                            linW[k] = if (activeTime > 1e-12) {
                                (dt / activeTime) * availLinearW
                            } else {
                                availLinearW / max(1, bandCols - collapsedCount)
                            }
                            fl[k] = colFloor[gi].toDouble()
                            totalActiveFloor += fl[k]
                        }
                    }

                    // Global Minimum-Shear Optimal Redistribution (O(N) Weighted PAVA Isotonic Projection)
                    if (activeColCount == 0) {
                        for (k in 0 until bandCols) colW[k] = linW[k]
                    } else if (totalActiveFloor >= availLinearW - 1e-6) {
                        val scale = availLinearW / max(1e-6, totalActiveFloor)
                        for (k in 0 until bandCols) {
                            colW[k] = if (colCollapsed[startIdx + k]) breakLinearW else fl[k] * scale
                        }
                    } else {
                        val elasticHarmonyAlpha = if (effectiveWrapMode == TextGridWrapMode.SINGLE) 0.5 else 0.62
                        var sumActiveDx = 0.0
                        for (k in 0 until bandCols) {
                            val gi = startIdx + k
                            if (!colCollapsed[gi]) sumActiveDx += dx[gi].toDouble()
                        }
                        val numNodes = bandCols + 1
                        val prefLin = DoubleArray(numNodes)
                        val prefFl = DoubleArray(numNodes)
                        for (k in 0 until bandCols) {
                            val gi = startIdx + k
                            var targetColW = linW[k]
                            if (!colCollapsed[gi] && sumActiveDx > 1e-6) {
                                val normDx = (dx[gi].toDouble() / sumActiveDx) * availLinearW
                                targetColW = (1.0 - elasticHarmonyAlpha) * linW[k] + elasticHarmonyAlpha * normDx
                            }
                            prefLin[k + 1] = prefLin[k] + targetColW
                            prefFl[k + 1] = prefFl[k] + fl[k]
                        }
                        val totalSlack = max(0.0, effectiveTargetBandW - prefFl[bandCols])

                        // Build super-nodes merging consecutive boundaries across collapsed columns
                        val nodeGroup = IntArray(numNodes)
                        var groupCount = 0
                        nodeGroup[0] = 0
                        for (k in 0 until bandCols) {
                            if (colCollapsed[startIdx + k]) {
                                nodeGroup[k + 1] = groupCount
                            } else {
                                groupCount++
                                nodeGroup[k + 1] = groupCount
                            }
                        }
                        val numGroups = groupCount + 1

                        // Weighted target Y[g] anchoring shared multi-tier boundaries closer to vertical
                        val grpSumWY = DoubleArray(numGroups)
                        val grpSumW = DoubleArray(numGroups)
                        for (j in 0 until numNodes) {
                            val g = nodeGroup[j]
                            val gi = startIdx + j
                            val isEndpoint = j == 0 || j == bandCols
                            val usageW = when {
                                isEndpoint -> 1e6
                                spineUsage[gi] >= 2 -> 2.4
                                else -> 1.0
                            }
                            val yTarget = when {
                                j == 0 -> 0.0
                                j == bandCols -> totalSlack
                                else -> prefLin[j] - prefFl[j]
                            }
                            grpSumWY[g] += usageW * yTarget
                            grpSumW[g] += usageW
                        }

                        class PavaBlock(
                            val start: Int,
                            var end: Int,
                            var sumWY: Double,
                            var sumW: Double,
                            var value: Double
                        )
                        val stack = ArrayList<PavaBlock>(max(1, numGroups - 2))
                        for (g in 1 until numGroups - 1) {
                            val w = grpSumW[g]
                            val wy = grpSumWY[g]
                            val rawVal = wy / max(1e-9, w)
                            val clampedVal = TextGridSafeMath.safeCoerceIn(rawVal, 0.0, totalSlack, 0.0)
                            stack.add(PavaBlock(g, g, wy, w, clampedVal))
                            while (stack.size >= 2) {
                                val top = stack[stack.lastIndex]
                                val prev = stack[stack.lastIndex - 1]
                                if (prev.value > top.value) {
                                    prev.end = top.end
                                    prev.sumWY += top.sumWY
                                    prev.sumW += top.sumW
                                    prev.value = TextGridSafeMath.safeCoerceIn(
                                        prev.sumWY / max(1e-9, prev.sumW),
                                        0.0,
                                        totalSlack,
                                        0.0
                                    )
                                    stack.removeAt(stack.lastIndex)
                                } else {
                                    break
                                }
                            }
                        }

                        val grpY = DoubleArray(numGroups)
                        grpY[0] = 0.0
                        grpY[numGroups - 1] = totalSlack
                        for (blk in stack) {
                            for (g in blk.start..blk.end) {
                                grpY[g] = blk.value
                            }
                        }

                        for (k in 0 until bandCols) {
                            colW[k] = if (colCollapsed[startIdx + k]) {
                                breakLinearW
                            } else {
                                val dy = max(0.0, grpY[nodeGroup[k + 1]] - grpY[nodeGroup[k]])
                                TextGridSafeMath.safeFinite(fl[k] + dy, fl[k])
                            }
                        }
                    }

                    var lx = originX.toDouble()
                    for (k in 0 until bandCols) {
                        val gi = startIdx + k
                        val w = TextGridSafeMath.safeFinite(linW[k], 0.0)
                        val elasticW = TextGridSafeMath.safeFinite(colW[k], 0.0)
                        val isStretched = !colCollapsed[gi] && w > 0.5 && (elasticW / w) > 1.6 && (elasticW - w) >= 8.0
                        linearSegs.add(
                            BandLinearSegment(
                                globalIndex = gi,
                                t0 = spineT[gi],
                                t1 = spineT[gi + 1],
                                x0 = lx.toFloat(),
                                x1 = (lx + w).toFloat(),
                                collapsed = colCollapsed[gi],
                                isStretched = isStretched,
                                hasActiveContent = colHasActive[gi]
                            )
                        )
                        lx += w
                    }
                }
            } else {
                linearSegs.add(
                    BandLinearSegment(
                        globalIndex = startIdx,
                        t0 = startT,
                        t1 = endT,
                        x0 = originX,
                        x1 = originX + bandContentW,
                        collapsed = false,
                        isStretched = false,
                        hasActiveContent = false
                    )
                )
            }

            val spineCols = ArrayList<SpineColumn>(bandCols + 1)
            var cx = originX.toDouble()
            for (i in startIdx..endIdx) {
                val lbl = tickStrings[i]
                val lblW = if (hideTicks || lbl.isEmpty()) 0f else safeMeasure(lbl, ScoreFontRole.TICK_LABEL)
                spineCols.add(
                    SpineColumn(
                        globalIndex = i,
                        time = spineT[i],
                        x = TextGridSafeMath.safeFinite(cx.toFloat(), originX),
                        label = lbl,
                        usage = spineUsage[i],
                        labelVisible = false,
                        labelLeftX = TextGridSafeMath.safeFinite(cx.toFloat(), originX),
                        labelWidth = lblW
                    )
                )
                if (i < endIdx) cx += colW[i - startIdx]
            }
            if (bandCols > 0) {
                bandContentW = max(40f, TextGridSafeMath.safeFinite((cx - originX).toFloat(), bandContentW))
            }
            val bandRightX = originX + bandContentW
            val bandTotalW = originX + bandContentW + rightOverhang + padX
            if (bandTotalW.isFinite() && bandTotalW > totalWidth) totalWidth = bandTotalW

            fun xForGlobalIdx(gi: Int): Float = spineCols[(gi - startIdx).coerceIn(0, spineCols.lastIndex)].x
            fun elasticXLocal(t: Double): Float {
                if (!t.isFinite() || spineCols.isEmpty()) return originX
                if (t <= spineCols.first().time) return spineCols.first().x
                val last = spineCols.last()
                if (t >= last.time) return last.x
                var lo = 0
                var hi = spineCols.lastIndex - 1
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (spineCols[mid + 1].time < t) lo = mid + 1 else hi = mid
                }
                val a = spineCols[lo]
                val b = spineCols[lo + 1]
                if (t >= a.time && t <= b.time) {
                    val dt = b.time - a.time
                    val raw = if (dt <= 0.0) a.x else (a.x + ((t - a.time) / dt) * (b.x - a.x)).toFloat()
                    return TextGridSafeMath.safeFinite(raw, a.x)
                }
                return originX
            }

            fun linearXLocal(t: Double): Float {
                if (!t.isFinite() || linearSegs.isEmpty()) return originX
                if (t <= linearSegs.first().t0) return linearSegs.first().x0
                val last = linearSegs.last()
                if (t >= last.t1) return last.x1
                var lo = 0
                var hi = linearSegs.lastIndex
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (linearSegs[mid].t1 < t) lo = mid + 1 else hi = mid
                }
                val seg = linearSegs[lo]
                if (t >= seg.t0 && t <= seg.t1) {
                    val dt = seg.t1 - seg.t0
                    val raw = if (dt <= 0.0) seg.x0 else (seg.x0 + ((t - seg.t0) / dt) * (seg.x1 - seg.x0)).toFloat()
                    return TextGridSafeMath.safeFinite(raw, seg.x0)
                }
                return originX
            }

            // Wrap-boundary ownership partition for zero-duration intervals and points
            val includeStartBoundary = bandIndex == 0 || hasNonEmptyOnsetAt(startT)
            val hasNextBand = bandIndex < bandRanges.lastIndex
            val deferEndBoundary = hasNextBand && endT < effectiveDocMax && hasNonEmptyOnsetAt(endT)

            // Priority-based horizontal tick placement with strict measured bounding-box non-overlap (O(C log C))
            val placedBoxes = TreeMap<Float, Float>()
            val tickPadGap = if (isTinyView) 10f else 12f

            fun conflictsWithPlaced(
                pL: Float,
                pR: Float,
                desiredLeft: Float,
                desiredRight: Float,
                anchorX: Float,
                minAnchorGap: Float
            ): Boolean {
                if (desiredLeft < pR + tickPadGap && desiredRight + tickPadGap > pL) return true
                if (minAnchorGap > 0f) {
                    val pCenter = (pL + pR) * 0.5f
                    if (abs(anchorX - pCenter) < minAnchorGap) return true
                }
                return false
            }

            fun tryPlaceTickBox(anchorX: Float, labelW: Float, isFirst: Boolean, isLast: Boolean, minAnchorGap: Float): Float? {
                val desiredLeft = when {
                    isFirst -> originX
                    isLast -> (bandRightX - labelW).coerceAtLeast(originX)
                    else -> (anchorX - labelW * 0.5f).coerceIn(originX, (bandRightX - labelW).coerceAtLeast(originX))
                }
                val desiredRight = desiredLeft + labelW
                placedBoxes.floorEntry(desiredLeft)?.let { e ->
                    if (conflictsWithPlaced(e.key, e.value, desiredLeft, desiredRight, anchorX, minAnchorGap)) return null
                }
                placedBoxes.ceilingEntry(desiredLeft)?.let { e ->
                    if (conflictsWithPlaced(e.key, e.value, desiredLeft, desiredRight, anchorX, minAnchorGap)) return null
                }
                placedBoxes[desiredLeft] = desiredRight
                return desiredLeft
            }

            if (!hideTicks) {
                data class TickItem(val idx: Int, val x: Float, val prio: Int)
                val order = spineCols.mapIndexed { idx, col ->
                    val prio = when {
                        col.time == doc.xmin || col.time == doc.xmax -> 3
                        idx == 0 || idx == spineCols.lastIndex -> 2
                        col.usage >= 2 -> 1
                        else -> 0
                    }
                    TickItem(idx, col.x, prio)
                }.sortedWith(compareByDescending<TickItem> { it.prio }.thenBy { it.idx })

                for (item in order) {
                    val col = spineCols[item.idx]
                    val isFirst = item.idx == 0
                    val isLast = item.idx == spineCols.lastIndex && spineCols.size > 1
                    val minCenterGap = if (item.prio >= 2) 0f else if (isTinyView) 28f else 32f
                    val placedLeft = tryPlaceTickBox(col.x, col.labelWidth, isFirst, isLast, minCenterGap)
                    if (placedLeft != null) {
                        col.labelVisible = true
                        col.labelLeftX = placedLeft
                    }
                }
            }

            // Isolated point ticks (secondary priority, also non-overlapping & boundary-deduped)
            val isoTimeSet = LinkedHashSet<Double>()
            for (ti in doc.tiers.indices) {
                if (!isTierVisible(ti)) continue
                val tm = tierMetas[ti] as? TierLayoutMeta.TextMeta ?: continue
                val pts = tm.finitePoints
                var ptIdx = lowerBoundPoint(pts, startT, includeStartBoundary)
                while (ptIdx < pts.size) {
                    val t = pts[ptIdx].point.number
                    if (if (deferEndBoundary) t >= endT else t > endT) break
                    val cleanT = normT(t)
                    if (!tToIdx.containsKey(cleanT)) {
                        isoTimeSet.add(cleanT)
                    }
                    ptIdx++
                }
            }
            val isoTimes = isoTimeSet.toDoubleArray().also { it.sort() }
            val isoLabels = if (hideTicks) {
                Array(isoTimes.size) { "" }
            } else {
                Array(isoTimes.size) {
                    TextGridRichText.formatDisplayTick(
                        isoTimes[it],
                        options.tickPrecision.maxDecimals,
                        options.tickFixedDecimals
                    )
                }
            }
            if (!hideTicks && isoTimes.isNotEmpty() && options.tickPrecision.maxDecimals != null) {
                val spineLabelSet = spineCols.mapTo(HashSet()) { it.label }
                val baseD = options.tickPrecision.maxDecimals!!
                for (d in (baseD + 1)..6) {
                    val colliding = HashSet<Int>()
                    for (i in isoTimes.indices) {
                        if (isoLabels[i] in spineLabelSet) colliding.add(i)
                        if (i > 0 && isoLabels[i] == isoLabels[i - 1]) {
                            colliding.add(i - 1)
                            colliding.add(i)
                        }
                    }
                    if (colliding.isEmpty()) break
                    for (idx in colliding) {
                        isoLabels[idx] = TextGridRichText.formatDisplayTick(isoTimes[idx], d, options.tickFixedDecimals)
                    }
                }
            }
            val isolatedPointTicks = ArrayList<IsolatedPointTick>(isoTimes.size)
            for (i in isoTimes.indices) {
                val t = isoTimes[i]
                val x = elasticXLocal(t)
                val lbl = isoLabels[i]
                val lblW = if (hideTicks || lbl.isEmpty()) 0f else safeMeasure(lbl, ScoreFontRole.TICK_LABEL)
                val placedLeft = if (hideTicks) null else tryPlaceTickBox(x, lblW, isFirst = false, isLast = false, minAnchorGap = 28f)
                isolatedPointTicks.add(
                    IsolatedPointTick(
                        time = t,
                        x = x,
                        label = lbl,
                        labelVisible = placedLeft != null,
                        labelLeftX = placedLeft ?: x,
                        labelWidth = lblW
                    )
                )
            }

            val linearY = curY
            val neckTopY = linearY + linearH
            val neckBotY = neckTopY + neckH
            val tickTopY = neckBotY
            val tiersTopY = tickTopY + tickBandH

            var ty = tiersTopY
            val tiersLayoutMap = LinkedHashMap<Int, TierLayout>(displayOrder.size)

            for (ti in displayOrder) {
                val tier = doc.tiers[ti]
                val dispNum = tier.displayNum ?: (ti + 1)
                when (val tm = tierMetas[ti]) {
                    is TierLayoutMeta.IntervalMeta -> {
                        val activeList = activeSpanningIntervals[ti]
                        if (activeList.isNotEmpty()) {
                            var writeIdx = 0
                            for (readIdx in 0 until activeList.size) {
                                val existing = activeList[readIdx]
                                if (existing.interval.xmax > startT) {
                                    if (writeIdx != readIdx) activeList[writeIdx] = existing
                                    writeIdx++
                                }
                            }
                            while (activeList.size > writeIdx) {
                                activeList.removeAt(activeList.lastIndex)
                            }
                        }
                        var ivCursor = intervalCursors[ti]
                        val allNormal = tm.normalIntervals
                        while (ivCursor < allNormal.size && allNormal[ivCursor].interval.xmin < endT) {
                            val cand = allNormal[ivCursor]
                            if (cand.interval.xmax > startT) {
                                activeList.add(cand)
                            }
                            ivCursor++
                        }
                        intervalCursors[ti] = ivCursor

                        val visibleIvs = ArrayList<VisibleInterval>(activeList.size)
                        val baseLaneH = (if (options.compactMode) 26f else 34f) * fontScale
                        val laneMaxH = FloatArray(tm.laneCount) { baseLaneH }

                        for (piv in activeList) {
                            val iv = piv.interval
                            val clippedLeft = iv.xmin < startT
                            val clippedRight = iv.xmax > endT
                            val x0 = if (clippedLeft) originX else spineIdx(iv.xmin)?.let(::xForGlobalIdx) ?: elasticXLocal(iv.xmin)
                            val x1 = if (clippedRight) bandRightX else spineIdx(iv.xmax)?.let(::xForGlobalIdx) ?: elasticXLocal(iv.xmax)
                            val w = max(1.5f, TextGridSafeMath.safeFinite(x1 - x0, 1.5f))
                            val showText = !clippedLeft && iv.text.isNotEmpty()
                            val horizMargin = if (isLinear) {
                                if (w < 72f) 4f else min(10f, max(5f, TextGridSafeMath.safeRoundToInt(w * 0.14f, 6).toFloat()))
                            } else {
                                min(14f, max(if (w <= 24f) 5f else 8f, TextGridSafeMath.safeRoundToInt(w * 0.2f, 8).toFloat()))
                            }
                            val richMaxW = max(14f, w - horizMargin)
                            val rich = if (showText) {
                                val cachedUnwrapped = unwrappedRichCache[richCacheKey(ti, piv.origIndex)]
                                if (cachedUnwrapped != null &&
                                    cachedUnwrapped.width + 8f * fontScale <= richMaxW &&
                                    cachedUnwrapped.lines.all { it.tokens.isNotEmpty() }
                                ) {
                                    cachedUnwrapped
                                } else {
                                    TextGridRichText.layoutRichText(
                                        str = iv.text,
                                        maxWidthPx = richMaxW,
                                        role = ScoreFontRole.INTERVAL_TEXT,
                                        measurer = measurer,
                                        isEditMode = false,
                                        options = effectiveRichOpts
                                    )
                                }
                            } else null

                            val continuationGhost = if (clippedLeft && iv.text.isNotEmpty() && w >= 34f) {
                                val availGhostDp = w - (if (clippedRight) 22f else 16f)
                                buildContinuationGhostText(
                                    rawText = iv.text,
                                    availWidthDp = availGhostDp,
                                    measurer = measurer,
                                    fontScale = fontScale,
                                    options = effectiveRichOpts
                                )
                            } else null

                            val hasGloss = rich != null && (rich.gloss != null || rich.glossLines.isNotEmpty())
                            val needH = if (rich != null) {
                                val vPad = (if (options.compactMode) 8f else if (hasGloss) 16f else 12f) * fontScale
                                max(baseLaneH, rich.height + vPad)
                            } else baseLaneH
                            if (needH > laneMaxH[piv.lane]) laneMaxH[piv.lane] = needH

                            val segT0 = max(iv.xmin, startT)
                            val segT1 = min(iv.xmax, endT)
                            val linW = max(0f, TextGridSafeMath.safeFinite(linearXLocal(segT1) - linearXLocal(segT0), 0f))
                            val segStartIdx = if (segT0 == startT) {
                                startIdx
                            } else {
                                spineIdx(segT0)?.coerceIn(startIdx, endIdx) ?: lowerBoundDouble(spineT, segT0, startIdx, endIdx)
                            }
                            val segEndIdx = if (segT1 == endT) {
                                endIdx
                            } else {
                                spineIdx(segT1)?.coerceIn(startIdx, endIdx)
                                    ?: (upperBoundDouble(spineT, segT1, startIdx, endIdx + 1) - 1).coerceIn(startIdx, endIdx)
                            }
                            val hasCollapsedCol = segStartIdx < segEndIdx &&
                                (collapsedPrefix[segEndIdx] - collapsedPrefix[segStartIdx]) > 0
                            val stretchRatio = if (!isLinear && !hasCollapsedCol && linW > 0.5f) {
                                TextGridSafeMath.safeCoerceIn(w / linW, 0.1f, 100f, 1f)
                            } else 1f
                            val isStretched = !isLinear && !hasCollapsedCol && stretchRatio > 1.6f && (w - linW) >= 8f

                            visibleIvs.add(
                                VisibleInterval(
                                    positioned = piv,
                                    x0 = x0,
                                    x1 = x0 + w,
                                    width = w,
                                    clippedLeft = clippedLeft,
                                    clippedRight = clippedRight,
                                    rich = rich,
                                    linearWidth = linW,
                                    stretchRatio = stretchRatio,
                                    isStretched = isStretched,
                                    continuationGhostText = continuationGhost
                                )
                            )
                        }

                        // Deduplicated wrap-boundary assignment for zero-duration intervals (binary-search window)
                        val zeros = tm.zeroIntervals
                        val visibleZeros = ArrayList<VisibleZeroInterval>()
                        var zIdx = lowerBoundZero(zeros, startT, includeStartBoundary)
                        while (zIdx < zeros.size) {
                            val piv = zeros[zIdx]
                            val t = piv.interval.xmin
                            if (if (deferEndBoundary) t >= endT else t > endT) break
                            val x = spineIdx(t)?.let(::xForGlobalIdx) ?: elasticXLocal(t)
                            val rich = if (piv.interval.text.isNotEmpty()) {
                                zeroRichCache[richCacheKey(ti, piv.origIndex)] ?: TextGridRichText.layoutRichText(
                                    str = piv.interval.text,
                                    maxWidthPx = 120f,
                                    role = ScoreFontRole.POINT_TEXT,
                                    measurer = measurer,
                                    isEditMode = false,
                                    options = effectiveRichOpts
                                )
                            } else null
                            visibleZeros.add(VisibleZeroInterval(piv, x, rich))
                            zIdx++
                        }

                        val laneOffsets = FloatArray(tm.laneCount)
                        var totalH = 0f
                        for (l in 0 until tm.laneCount) {
                            laneOffsets[l] = totalH
                            totalH += laneMaxH[l]
                        }
                        val minZeroTierH = 36f * fontScale
                        if (visibleZeros.isNotEmpty() && totalH < minZeroTierH) totalH = minZeroTierH

                        val headerBox = RectF(padX, ty, max(24f, gutterW - 6f), totalH)
                        tiersLayoutMap[ti] = TierLayout(
                            tierIndex = ti,
                            tier = tier,
                            displayNumber = dispNum,
                            meta = tm,
                            y = ty,
                            height = totalH,
                            midY = ty + totalH * 0.5f,
                            wireY = null,
                            headerBox = headerBox,
                            laneOffsets = laneOffsets,
                            laneHeights = laneMaxH,
                            visibleIntervals = visibleIvs,
                            visibleZeros = visibleZeros
                        )
                        ty += totalH + tierGap
                    }

                    is TierLayoutMeta.TextMeta -> {
                        val bandLeft = originX
                        val bandRight = bandRightX
                        val maxFlagW = min(184f, max(88f, bandContentW))
                        // Deduplicated wrap-boundary assignment for points (binary-search window)
                        val pts = tm.finitePoints
                        val visiblePts = ArrayList<VisiblePoint>()
                        var ptIdx = lowerBoundPoint(pts, startT, includeStartBoundary)
                        while (ptIdx < pts.size) {
                            val ppt = pts[ptIdx]
                            val t = ppt.point.number
                            if (if (deferEndBoundary) t >= endT else t > endT) break
                            val x = elasticXLocal(t)
                            val rich = if (ppt.point.mark.isNotEmpty()) {
                                TextGridRichText.layoutRichText(
                                    str = ppt.point.mark,
                                    maxWidthPx = max(48f, maxFlagW - 14f),
                                    role = ScoreFontRole.POINT_TEXT,
                                    measurer = measurer,
                                    isEditMode = false,
                                    options = effectiveRichOpts
                                )
                            } else null
                            val boxW = if (rich != null) max(18f, TextGridSafeMath.safeCeil(rich.width, 18f) + 12f) else 0f
                            val boxH = if (rich != null) max(20f * fontScale, rich.height + 6f * fontScale) else 0f
                            val maxBoxLeft = max(bandLeft, bandRight - boxW)
                            val clampedBx = TextGridSafeMath.safeCoerceIn(x - boxW * 0.5f, bandLeft, maxBoxLeft, bandLeft)
                            visiblePts.add(VisiblePoint(ppt, x, clampedBx, rich, boxW, boxH, level = 0))
                            ptIdx++
                        }

                        val levelRightEdge = ArrayList<Float>()
                        val levelMaxH = ArrayList<Float>()
                        for (vp in visiblePts) {
                            if (vp.rich == null) {
                                vp.level = -1
                                continue
                            }
                            val left = vp.boxX
                            val right = vp.boxX + vp.boxWidth
                            var lvl = 0
                            while (lvl < levelRightEdge.size && levelRightEdge[lvl] + 4f > left) {
                                lvl++
                            }
                            vp.level = lvl
                            if (lvl == levelRightEdge.size) {
                                levelRightEdge.add(right)
                                levelMaxH.add(vp.boxHeight)
                            } else {
                                levelRightEdge[lvl] = right
                                levelMaxH[lvl] = max(levelMaxH[lvl], vp.boxHeight)
                            }
                        }

                        val wireOffsetY = if (options.compactMode) 10f else 12f
                        var extraStemH = if (options.compactMode) 12f else 16f
                        val levelY = FloatArray(levelMaxH.size)
                        for (l in levelMaxH.indices) {
                            val top = wireOffsetY + 11f + if (l == 0) {
                                0f
                            } else {
                                (levelY[l - 1] - wireOffsetY - 11f) + levelMaxH[l - 1] + 5f
                            }
                            levelY[l] = top
                            extraStemH = top + levelMaxH[l] + 4f
                        }
                        val totalH = max((if (options.compactMode) 24f else 30f) * fontScale, extraStemH)
                        val wireY = ty + wireOffsetY
                        val headerBox = RectF(padX, wireY - 12f, max(24f, gutterW - 6f), 24f)

                        tiersLayoutMap[ti] = TierLayout(
                            tierIndex = ti,
                            tier = tier,
                            displayNumber = dispNum,
                            meta = tm,
                            y = ty,
                            height = totalH,
                            midY = wireY,
                            wireY = wireY,
                            headerBox = headerBox,
                            visiblePoints = visiblePts,
                            levelOffsetsY = levelY
                        )
                        ty += totalH + tierGap
                    }
                }
            }

            if (displayOrder.isEmpty()) ty += 32f else ty -= tierGap

            bandLayouts.add(
                BandLayout(
                    bandIndex = bandIndex,
                    startIdx = startIdx,
                    endIdx = endIdx,
                    startT = startT,
                    endT = endT,
                    gutterWidth = gutterW,
                    originX = originX,
                    bandContentWidth = bandContentW,
                    linearY = linearY,
                    linearHeight = linearH,
                    neckTopY = neckTopY,
                    neckBottomY = neckBotY,
                    tickTopY = tickTopY,
                    tiersTopY = tiersTopY,
                    tiersBottomY = ty,
                    spineCols = spineCols,
                    isolatedPointTicks = isolatedPointTicks,
                    linearSegs = linearSegs,
                    tiersLayout = tiersLayoutMap,
                    displayOrder = displayOrder,
                    finestIntervalTierIdx = finestIntervalTierIdx
                )
            )
            curY = ty + bandGap
        }

        val finalW = TextGridSafeMath.safeCoerceIn(TextGridSafeMath.safeCeil(totalWidth, targetW), 220f, MAX_LOGICAL_DIMENSION_DP, targetW)
        val finalH = TextGridSafeMath.safeCoerceIn(TextGridSafeMath.safeCeil(curY - bandGap + padBottom, 96f), 84f, MAX_LOGICAL_DIMENSION_DP, 120f)

        return ScoreLayout(
            widthDp = finalW,
            heightDp = finalH,
            padX = padX,
            padTop = padTop,
            padBottom = padBottom,
            hideTicks = hideTicks,
            isTinyView = isTinyView,
            scaleMode = options.scaleMode,
            effectiveWrapMode = effectiveWrapMode,
            autoVirtualizedSingleRow = autoVirtualized,
            spineT = spineT,
            colCollapsed = colCollapsed,
            bands = bandLayouts,
            colIsCrossSliver = colIsCrossSliver,
            colHasAnomaly = colHasAnomaly,
            fontScale = fontScale,
            richOptions = effectiveRichOpts
        )
    }

    private fun lowerBoundDouble(arr: DoubleArray, target: Double, fromIndex: Int = 0, toIndex: Int = arr.size): Int {
        var lo = fromIndex
        var hi = toIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBoundDouble(arr: DoubleArray, target: Double, fromIndex: Int = 0, toIndex: Int = arr.size): Int {
        var lo = fromIndex
        var hi = toIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun lowerBoundZero(list: List<PositionedInterval>, target: Double, inclusive: Boolean): Int {
        var lo = 0
        var hi = list.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val v = list[mid].interval.xmin
            if (if (inclusive) v < target else v <= target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun lowerBoundPoint(list: List<PositionedPoint>, target: Double, inclusive: Boolean): Int {
        var lo = 0
        var hi = list.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val v = list[mid].point.number
            if (if (inclusive) v < target else v <= target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun hasLabeledIntervalStartingAt(intervals: List<PositionedInterval>, t: Double): Boolean {
        if (intervals.isEmpty()) return false
        var lo = 0
        var hi = intervals.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (t - intervals[mid].interval.xmin > 1e-12) lo = mid + 1 else hi = mid
        }
        var k = lo
        while (k < intervals.size && intervals[k].interval.xmin - t <= 1e-12) {
            val iv = intervals[k].interval
            if (abs(iv.xmin - t) <= 1e-12 && iv.text.isNotEmpty()) return true
            k++
        }
        return false
    }

    private fun firstAnomalyAfter(spans: List<AnomalySpan>, startT: Double): Int {
        var lo = 0
        var hi = spans.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (spans[mid].xmax <= startT) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun buildIntervalTierMeta(tier: TextGridTier.IntervalTier): TierLayoutMeta.IntervalMeta {
        val finiteIvs = tier.intervals
            .mapIndexed { idx, iv -> PositionedInterval(iv, idx, lane = 0) }
            .filter { it.interval.xmin.isFinite() && it.interval.xmax.isFinite() && it.interval.xmax >= it.interval.xmin }
            .sortedWith(compareBy<PositionedInterval> { it.interval.xmin }.thenBy { it.interval.xmax })

        val normalIvs = ArrayList<PositionedInterval>(finiteIvs.size)
        val zeroIvs = ArrayList<PositionedInterval>()
        for (piv in finiteIvs) {
            if (piv.interval.xmin == piv.interval.xmax) zeroIvs.add(piv) else normalIvs.add(piv)
        }

        val laneEnds = ArrayList<Double>()
        for (piv in normalIvs) {
            var placed = -1
            for (l in laneEnds.indices) {
                if (laneEnds[l] <= piv.interval.xmin) {
                    placed = l
                    break
                }
            }
            if (placed == -1) {
                placed = laneEnds.size
                laneEnds.add(piv.interval.xmax)
            } else {
                laneEnds[placed] = piv.interval.xmax
            }
            piv.lane = placed
        }
        val laneCount = max(1, laneEnds.size)

        val gaps = ArrayList<AnomalySpan>()
        val overlaps = ArrayList<AnomalySpan>()
        if (normalIvs.isNotEmpty() && tier.xmin.isFinite() && tier.xmax.isFinite() && tier.xmax > tier.xmin) {
            data class SweepEvent(val t: Double, val delta: Int)
            val events = ArrayList<SweepEvent>(normalIvs.size * 2)
            for (piv in normalIvs) {
                events.add(SweepEvent(piv.interval.xmin, +1))
                events.add(SweepEvent(piv.interval.xmax, -1))
            }
            events.sortWith(compareBy<SweepEvent> { it.t }.thenBy { it.delta })

            var curT = tier.xmin
            var active = 0
            var pi = 0
            while (pi < events.size) {
                val nextT = events[pi].t
                if (nextT > curT) {
                    val segA = max(curT, tier.xmin)
                    val segB = min(nextT, tier.xmax)
                    if (segB > segA && active == 0) gaps.add(AnomalySpan(segA, segB))
                    if (active >= 2) overlaps.add(AnomalySpan(curT, nextT))
                }
                while (pi < events.size && events[pi].t == nextT) {
                    active += events[pi].delta
                    pi++
                }
                curT = nextT
            }
            val tailStart = max(curT, tier.xmin)
            if (tailStart < tier.xmax && active == 0) gaps.add(AnomalySpan(tailStart, tier.xmax))
        }

        return TierLayoutMeta.IntervalMeta(
            normalIntervals = normalIvs,
            zeroIntervals = zeroIvs,
            laneCount = laneCount,
            gaps = gaps,
            overlaps = overlaps,
            unrepairedEmpty = tier.intervals.isEmpty()
        )
    }

    /**
     * Computes horizontal zero-duration badge avoidance (`leftInset`/`rightInset`), inner padding,
     * mild `fitScale` (0.72..1.0), and clipping flag for an interval's rich text.
     * Shared by both Compose [DualScaleScoreCanvas] and [exportStaticSvg].
     */
    fun computeIntervalTextPlacement(
        viv: VisibleInterval,
        visibleZeros: List<VisibleZeroInterval>,
        isLinearScale: Boolean
    ): IntervalTextPlacement {
        var leftInset = 0f
        var rightInset = 0f
        for (vz in visibleZeros) {
            val zRich = vz.rich ?: continue
            val halfBadge = (zRich.width + 8f) * 0.5f + 3f
            if (!viv.clippedLeft && abs(vz.positioned.interval.xmin - viv.positioned.interval.xmin) <= 1e-12) {
                leftInset = max(leftInset, min(viv.width * 0.42f, halfBadge))
            }
            if (!viv.clippedRight && abs(vz.positioned.interval.xmin - viv.positioned.interval.xmax) <= 1e-12) {
                rightInset = max(rightInset, min(viv.width * 0.42f, halfBadge))
            }
        }
        val textAvailW = max(8f, viv.width - leftInset - rightInset)
        val safeSidePad = if (textAvailW >= 22f) 6f else max(2.5f, textAvailW * 0.16f)
        val padL = if (leftInset > 0f) 2f else safeSidePad
        val padR = if (rightInset > 0f) 2f else safeSidePad
        val innerAvailW = max(5f, textAvailW - padL - padR)
        val textCenterX = viv.x0 + leftInset + padL + innerAvailW * 0.5f
        val richW = viv.rich?.width ?: 0f
        val fitScale = if (richW > innerAvailW && richW > 1e-3f) {
            TextGridSafeMath.safeCoerceIn(innerAvailW / richW, 0.72f, 1f, 1f)
        } else {
            1f
        }
        val needsClip = isLinearScale || richW * fitScale > innerAvailW + 0.5f
        return IntervalTextPlacement(
            leftInset = leftInset,
            rightInset = rightInset,
            padL = padL,
            padR = padR,
            innerAvailW = innerAvailW,
            textCenterX = textCenterX,
            fitScale = fitScale,
            needsClip = needsClip
        )
    }

    /**
     * Builds grapheme-safe continuation ghost text (`…text…`) for the left-clipped continuation
     * segment of a wrapped interval, or returns `null` if the cell is too narrow.
     */
    fun buildContinuationGhostText(
        rawText: String,
        availWidthDp: Float,
        measurer: TextWidthMeasurer = HeuristicTextWidthMeasurer,
        fontScale: Float = 1f,
        options: RichLayoutOptions = RichLayoutOptions()
    ): String? {
        if (rawText.isEmpty() || availWidthDp < 12f) return null
        val decoded = if (options.trigraphMode == TrigraphDisplayMode.RAW_ONLY) {
            null
        } else {
            PraatTrigraphDecoder.decodeGlossOrNull(rawText)
        }
        val ghostSrc = decoded ?: rawText
        val flatText = if (options.hideMetaSymbols) {
            ghostSrc.replace(CONTINUATION_WS_REGEX, " ")
        } else {
            ghostSrc.replace("\n", "↵").replace("\t", "⇥")
        }
        if (flatText.isEmpty()) return null
        val safeScale = TextGridSafeMath.safeCoerceIn(fontScale, 0.6f, 2.5f, 1f)
        fun measureGhost(s: String): Float =
            TextGridSafeMath.safeCoerceIn(measurer.measurePx(s, ScoreFontRole.POINT_TEXT, safeScale), 0f, 4096f, 0f)

        var candidate = "…$flatText"
        if (measureGhost(candidate) > availWidthDp) {
            val graphemes = TextGridRichText.splitGraphemes(flatText)
            if (graphemes.isEmpty()) return null
            val prefixEnd = IntArray(graphemes.size + 1)
            val joined = buildString(flatText.length) {
                for (i in graphemes.indices) {
                    append(graphemes[i])
                    prefixEnd[i + 1] = length
                }
            }
            var lo = 1
            var hi = graphemes.size
            var best: String? = null
            while (lo <= hi) {
                val keep = (lo + hi) ushr 1
                val trimmed = "…${joined.substring(0, prefixEnd[keep])}…"
                if (measureGhost(trimmed) <= availWidthDp) {
                    best = trimmed
                    lo = keep + 1
                } else {
                    hi = keep - 1
                }
            }
            candidate = best ?: "…${graphemes[0]}…"
        }
        return if (measureGhost(candidate) <= availWidthDp + 2f) candidate else null
    }

    /**
     * Generates a clean, self-contained publication-grade SVG string matching the read-only Dual-Scale layout:
     * - Independent `<clipPath>` per interval cell to strictly prevent overflow (especially in 1:1 linear mode)
     * - Mild `fitScale` (0.72..1.0) & zero-duration badge `leftInset`/`rightInset` avoidance
     * - Multi-line `glossLines` rendering + distinct coloring for main text vs meta/control symbols
     * - Zero-duration diamonds & badges, clamped point `stemTargetX`, continuation arrows + ghost ellipsis,
     *   and tier out-of-domain `[` / `]` brackets.
     */
    fun exportStaticSvg(
        doc: TextGridDocument,
        layout: ScoreLayout,
        isBw: Boolean = false
    ): String {
        fun esc(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val cp = Character.codePointAt(s, i)
                val charCount = Character.charCount(cp)
                when {
                    cp == '&'.code -> append("&amp;")
                    cp == '<'.code -> append("&lt;")
                    cp == '>'.code -> append("&gt;")
                    cp == '"'.code -> append("&quot;")
                    cp == 0x09 || cp == 0x0A || cp == 0x0D ||
                        (cp in 0x20..0xD7FF) || (cp in 0xE000..0xFFFD) -> append(cp.toChar())
                    cp in 0x10000..0x10FFFF -> appendCodePoint(cp)
                }
                i += charCount
            }
        }

        val bg = "#FFFFFF"
        val ink = if (isBw) "#111111" else "#1C1B19"
        val borderCol = if (isBw) "#404040" else "#8C877C"
        val muted = if (isBw) "#4A4A4A" else "#5E5B53"
        val faint = if (isBw) "#666666" else "#78746B"
        val rule = if (isBw) "#C8C8C8" else "#D2CEC4"
        val emptyFill = if (isBw) "#F7F7F7" else "#F5F3EC"
        val activeBar = if (isBw) "#171717" else "#3E4C5E"
        val metaCol = if (isBw) "#525252" else "#0F766E"
        val ctrlCol = if (isBw) "#4D4D4D" else "#9A3412"
        val glossCol = if (isBw) "#525252" else "#6D28D9"
        val gapCol = if (isBw) "#333333" else "#D97706"
        val zeroBg = if (isBw) "#F5F5F5" else "#FFFBEB"
        val oodFill = if (isBw) "#EFEFEF" else "#EEECE5"
        val overlapCol = if (isBw) "#262626" else "#DC2626"

        val baseScale = TextGridSafeMath.safeCoerceIn(layout.fontScale, 0.75f, 1.8f, 1f)
        val isLinearMode = layout.scaleMode == TextGridScaleMode.LINEAR

        val w = TextGridSafeMath.safeCoerceIn(layout.widthDp, 220f, MAX_LOGICAL_DIMENSION_DP, 360f)
        val h = TextGridSafeMath.safeCoerceIn(layout.heightDp, 84f, MAX_LOGICAL_DIMENSION_DP, 120f)

        val defsBuf = StringBuilder(1024)
        val bodyBuf = StringBuilder(4096)
        var clipCounter = 0

        fun appendRichTextSvg(
            target: StringBuilder,
            rich: RichTextLayout,
            centerX: Float,
            topY: Float,
            baseFontSize: Float,
            fitScale: Float = 1f
        ) {
            val fScale = baseScale * fitScale
            val effSize = baseFontSize * fScale
            val glossIpaSize = 10.2f * fScale
            val glossRawSize = 9.5f * fScale
            val ctrlSize = 9.0f * fScale
            val effLineH = rich.lineHeight * fitScale
            val effectiveGlossLines = if (rich.glossLines.isNotEmpty()) rich.glossLines else listOfNotNull(rich.gloss)
            val effGlossLineH = (if (rich.glossLineHeight > 0f) rich.glossLineHeight else (if (rich.glossIsRaw) 13f else 14f) * baseScale) * fitScale
            val effGlossGap = (if (rich.glossGap > 0f) rich.glossGap else (if (rich.glossIsRaw) 2f else 3f) * baseScale) * fitScale

            var curY = topY
            if (effectiveGlossLines.isNotEmpty() && !rich.glossIsRaw) {
                for (gl in effectiveGlossLines) {
                    target.append(
                        String.format(
                            Locale.US,
                            """<text x="%.1f" y="%.1f" text-anchor="middle" font-family="sans-serif" font-size="%.2f" fill="%s">%s</text>""",
                            centerX, curY + 10.5f * fScale, glossIpaSize, glossCol, esc(gl)
                        )
                    ).append('\n')
                    curY += effGlossLineH
                }
                curY += effGlossGap
            }

            for (line in rich.lines) {
                target.append(
                    String.format(
                        Locale.US,
                        """<text x="%.1f" y="%.1f" text-anchor="middle" font-family="sans-serif" font-size="%.2f" xml:space="preserve">""",
                        centerX, curY + 12.2f * fScale, effSize
                    )
                )
                for (tok in line.tokens) {
                    when (tok.kind) {
                        RichTokenKind.TEXT -> {
                            target.append("""<tspan fill="$ink">${esc(tok.str)}</tspan>""")
                        }
                        RichTokenKind.WRAP -> {
                            val wrapCol = if (isBw) metaCol else faint
                            target.append(
                                String.format(
                                    Locale.US,
                                    """<tspan fill="%s" font-family="monospace" font-size="%.2f">%s</tspan>""",
                                    wrapCol, max(7f, effSize - 1.5f), esc(tok.str)
                                )
                            )
                        }
                        RichTokenKind.CTRL -> {
                            target.append(
                                String.format(
                                    Locale.US,
                                    """<tspan fill="%s" font-family="monospace" font-size="%.2f">%s</tspan>""",
                                    ctrlCol, ctrlSize, esc(tok.str)
                                )
                            )
                        }
                        RichTokenKind.SPACE_META, RichTokenKind.TAB, RichTokenKind.NEWLINE -> {
                            target.append("""<tspan fill="$metaCol" font-family="monospace">${esc(tok.str)}</tspan>""")
                        }
                    }
                }
                target.append("</text>\n")
                curY += effLineH
            }

            if (effectiveGlossLines.isNotEmpty() && rich.glossIsRaw) {
                curY += effGlossGap
                for (gl in effectiveGlossLines) {
                    target.append(
                        String.format(
                            Locale.US,
                            """<text x="%.1f" y="%.1f" text-anchor="middle" font-family="monospace" font-size="%.2f" fill="%s" opacity="0.88">%s</text>""",
                            centerX, curY + 10.0f * fScale, glossRawSize, glossCol, esc(gl)
                        )
                    ).append('\n')
                    curY += effGlossLineH
                }
            }
        }

        for (band in layout.bands) {
            val bandRightX = band.originX + band.bandContentWidth
            val r = band.linearHeight * 0.5f
            bodyBuf.append(
                String.format(
                    Locale.US,
                    """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" rx="%.1f" fill="%s" stroke="%s" stroke-width="0.6"/>""",
                    band.originX, band.linearY, band.bandContentWidth, band.linearHeight, r, emptyFill, rule
                )
            ).append('\n')

            for (seg in band.linearSegs) {
                val segW = max(0f, seg.x1 - seg.x0)
                if (segW > 0.5f && seg.hasActiveContent && !seg.collapsed) {
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" rx="%.1f" fill="%s" opacity="0.24"/>""",
                            seg.x0, band.linearY, segW, band.linearHeight, r * 0.7f, activeBar
                        )
                    ).append('\n')
                }
            }

            // Restrained elastic mapping bridge (only in ELASTIC mode)
            if (band.neckBottomY > band.neckTopY + 1f) {
                val avgSpacing = if (band.spineCols.size > 1) band.bandContentWidth / (band.spineCols.size - 1) else 99f
                val dense = avgSpacing < 18f
                val midY = (band.neckTopY + band.neckBottomY) * 0.5f
                val canDirectIndex = band.linearSegs.size == band.spineCols.size - 1 && band.linearSegs.isNotEmpty()
                for ((idx, col) in band.spineCols.withIndex()) {
                    val isMajor = idx == 0 || idx == band.spineCols.lastIndex || col.usage >= 2
                    if (dense && !isMajor) continue
                    val linX = if (canDirectIndex) {
                        if (idx < band.linearSegs.size) band.linearSegs[idx].x0 else band.linearSegs.last().x1
                    } else {
                        band.linearXForTime(col.time)
                    }
                    val opacity = if (isMajor) 0.55f else 0.30f
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<path d="M %.1f %.1f C %.1f %.1f %.1f %.1f %.1f %.1f" fill="none" stroke="%s" stroke-width="0.7" opacity="%.2f"/>""",
                            linX, band.neckTopY, linX, midY, col.x, midY, col.x, band.neckBottomY, rule, opacity
                        )
                    ).append('\n')
                }
            }

            // Clean horizontal non-overlapping time ticks
            if (!layout.hideTicks) {
                val baselineY = band.tiersTopY - 4f
                for (col in band.spineCols) {
                    if (!col.labelVisible) continue
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<text x="%.1f" y="%.1f" font-family="monospace" font-size="9.5" fill="%s">%s</text>""",
                            col.labelLeftX, baselineY, muted, esc(col.label)
                        )
                    ).append('\n')
                }
                for (iso in band.isolatedPointTicks) {
                    if (!iso.labelVisible) continue
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<text x="%.1f" y="%.1f" font-family="monospace" font-size="9" fill="%s" opacity="0.75">%s</text>""",
                            iso.labelLeftX, baselineY, muted, esc(iso.label)
                        )
                    ).append('\n')
                }
            }

            val bandCollapsedCols = ArrayList<Int>()
            for (c in band.startIdx until band.endIdx) {
                if (c < layout.colCollapsed.size && layout.colCollapsed[c]) {
                    bandCollapsedCols.add(c)
                }
            }
            val canDirectSpine = band.spineCols.size == band.endIdx - band.startIdx + 1

            // Tiers
            for (ti in band.displayOrder) {
                val tl = band.tiersLayout[ti] ?: continue
                val tier = tl.tier
                val tierLabel = if (tier.name.isEmpty()) "∅" else tier.name
                bodyBuf.append(
                    String.format(
                        Locale.US,
                        """<text x="%.1f" y="%.1f" font-family="sans-serif" font-size="10.5" fill="%s">%d · %s</text>""",
                        layout.padX + 4f, tl.midY + 3.5f, muted, tl.displayNumber, esc(tierLabel)
                    )
                ).append('\n')

                // Tier domain shading (out-of-domain bands where tier.xmin > doc.xmin or tier.xmax < doc.xmax)
                val domStart = max(band.startT, if (tier.xmin.isFinite()) tier.xmin else band.startT)
                val domEnd = min(band.endT, if (tier.xmax.isFinite()) tier.xmax else band.endT)
                val domStartX = when {
                    domStart <= band.startT -> band.originX
                    domStart >= band.endT -> bandRightX
                    else -> band.elasticXForTime(domStart)
                }
                val domEndX = when {
                    domEnd >= band.endT -> bandRightX
                    domEnd <= band.startT -> band.originX
                    else -> band.elasticXForTime(domEnd)
                }
                if (domStartX > band.originX + 0.5f) {
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" fill="%s" opacity="0.72"/>""",
                            band.originX, tl.y, domStartX - band.originX, tl.height, oodFill
                        )
                    ).append('\n')
                }
                if (domEndX < bandRightX - 0.5f) {
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" fill="%s" opacity="0.72"/>""",
                            domEndX, tl.y, bandRightX - domEndX, tl.height, oodFill
                        )
                    ).append('\n')
                }

                when (val meta = tl.meta) {
                    is TierLayoutMeta.IntervalMeta -> {
                        var gIdx = firstAnomalyAfter(meta.gaps, band.startT)
                        while (gIdx < meta.gaps.size) {
                            val gap = meta.gaps[gIdx++]
                            if (gap.xmin >= band.endT) break
                            val gx0 = band.elasticXForTime(max(gap.xmin, band.startT))
                            val gx1 = band.elasticXForTime(min(gap.xmax, band.endT))
                            if (gx1 > gx0 + 0.5f) {
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" fill="none" stroke="%s" stroke-dasharray="3,2" stroke-width="0.8"/>""",
                                        gx0, tl.y, gx1 - gx0, tl.height, gapCol
                                    )
                                ).append('\n')
                            }
                        }

                        for (viv in tl.visibleIntervals) {
                            val laneY = tl.y + (tl.laneOffsets.getOrNull(viv.positioned.lane) ?: 0f)
                            val laneH = tl.laneHeights.getOrNull(viv.positioned.lane) ?: tl.height
                            val isEmpty = viv.positioned.interval.text.isEmpty()
                            val fill = if (isEmpty) emptyFill else bg
                            // Cell fill + top/bottom borders (clipped sides get continuation cues instead of hard walls)
                            bodyBuf.append(
                                String.format(
                                    Locale.US,
                                    """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" fill="%s"/>""",
                                    viv.x0, laneY, viv.width, laneH, fill
                                )
                            ).append('\n')
                            bodyBuf.append(
                                String.format(
                                    Locale.US,
                                    """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.8"/>""",
                                    viv.x0, laneY, viv.x1, laneY, borderCol
                                )
                            ).append('\n')
                            bodyBuf.append(
                                String.format(
                                    Locale.US,
                                    """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.8"/>""",
                                    viv.x0, laneY + laneH, viv.x1, laneY + laneH, borderCol
                                )
                            ).append('\n')

                            // Collapsed silence `//` cue inside empty cells (O(log K + K_iv))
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
                                    val mx = (cx0 + cx1) * 0.5f
                                    val my = laneY + laneH * 0.5f
                                    bodyBuf.append(
                                        String.format(
                                            Locale.US,
                                            """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.9"/>""",
                                            mx - 4f, my + 4.5f, mx - 0.5f, my - 4.5f, muted
                                        )
                                    ).append('\n')
                                    bodyBuf.append(
                                        String.format(
                                            Locale.US,
                                            """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.9"/>""",
                                            mx + 1.5f, my + 4.5f, mx + 5f, my - 4.5f, muted
                                        )
                                    ).append('\n')
                                }
                            }

                            // Left boundary or cross-band continuation arrow + ghost ellipsis
                            if (!viv.clippedLeft) {
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.9"/>""",
                                        viv.x0, laneY, viv.x0, laneY + laneH, ink
                                    )
                                ).append('\n')
                            } else {
                                val tieY = laneY + laneH * 0.5f
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<polygon data-cue="continuation-left" points="%.1f,%.1f %.1f,%.1f %.1f,%.1f" fill="%s"/>""",
                                        viv.x0, tieY - 3.5f, viv.x0 + 5f, tieY, viv.x0, tieY + 3.5f, muted
                                    )
                                ).append('\n')
                                var renderedGhost = false
                                if (!isEmpty && viv.width >= 34f) {
                                    val availGhostW = viv.width - (if (viv.clippedRight) 22f else 16f)
                                    val ghostStr = viv.continuationGhostText
                                    if (ghostStr != null) {
                                        val cid = "ivc-b${band.bandIndex}-t$ti-c${clipCounter++}"
                                        defsBuf.append(
                                            String.format(
                                                Locale.US,
                                                """<clipPath id="%s"><rect x="%.1f" y="%.1f" width="%.1f" height="%.1f"/></clipPath>""",
                                                cid, viv.x0 + 7f, laneY + 1f, max(1f, availGhostW + 2f), max(1f, laneH - 2f)
                                            )
                                        ).append('\n')
                                        bodyBuf.append("""<g clip-path="url(#$cid)">""").append('\n')
                                        bodyBuf.append(
                                            String.format(
                                                Locale.US,
                                                """<text x="%.1f" y="%.1f" text-anchor="start" font-family="sans-serif" font-size="%.2f" font-style="italic" fill="%s">%s</text>""",
                                                viv.x0 + 8.5f, tieY + 3.8f, 11f * baseScale, muted, esc(ghostStr)
                                            )
                                        ).append('\n')
                                        bodyBuf.append("</g>\n")
                                        val ghostW = HeuristicTextWidthMeasurer.measurePx(ghostStr, ScoreFontRole.POINT_TEXT, baseScale)
                                        val railStart = viv.x0 + 8.5f + ghostW + 6f
                                        val railEnd = viv.x1 - (if (viv.clippedRight) 9f else 6f)
                                        if (railEnd - railStart >= 10f) {
                                            bodyBuf.append(
                                                String.format(
                                                    Locale.US,
                                                    """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.85" stroke-dasharray="2 2"/>""",
                                                    railStart, tieY, railEnd, tieY, rule
                                                )
                                            ).append('\n')
                                        }
                                        renderedGhost = true
                                    }
                                }
                                if (!renderedGhost && viv.width > 10f) {
                                    bodyBuf.append(
                                        String.format(
                                            Locale.US,
                                            """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.85"/>""",
                                            viv.x0 + 2f, tieY - 1.5f, viv.x1 - 6f, tieY - 1.5f, faint
                                        )
                                    ).append('\n')
                                    bodyBuf.append(
                                        String.format(
                                            Locale.US,
                                            """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.85"/>""",
                                            viv.x0 + 2f, tieY + 1.5f, viv.x1 - 6f, tieY + 1.5f, faint
                                        )
                                    ).append('\n')
                                }
                            }

                            // Right boundary or cross-band continuation arrow
                            if (!viv.clippedRight) {
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.9"/>""",
                                        viv.x1, laneY, viv.x1, laneY + laneH, ink
                                    )
                                ).append('\n')
                            } else {
                                val tieY = laneY + laneH * 0.5f
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<polygon data-cue="continuation-right" points="%.1f,%.1f %.1f,%.1f %.1f,%.1f" fill="%s"/>""",
                                        viv.x1 - 5f, tieY - 3.5f, viv.x1, tieY, viv.x1 - 5f, tieY + 3.5f, muted
                                    )
                                ).append('\n')
                            }

                            // Interval rich text with independent <clipPath>, fitScale, and zero-badge avoidance
                            if (viv.rich != null) {
                                val placement = computeIntervalTextPlacement(viv, tl.visibleZeros, isLinearMode)
                                val cid = "ivc-b${band.bandIndex}-t$ti-c${clipCounter++}"
                                val clipX = viv.x0 + max(1f, placement.leftInset + placement.padL - 0.5f)
                                val clipW = max(1f, placement.innerAvailW + 1f)
                                defsBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<clipPath id="%s"><rect x="%.1f" y="%.1f" width="%.1f" height="%.1f"/></clipPath>""",
                                        cid, clipX, laneY + 1f, clipW, max(1f, laneH - 2f)
                                    )
                                ).append('\n')
                                val drawY = laneY + (laneH - viv.rich.height * placement.fitScale) * 0.5f + 1f
                                bodyBuf.append("""<g clip-path="url(#$cid)">""").append('\n')
                                appendRichTextSvg(
                                    target = bodyBuf,
                                    rich = viv.rich,
                                    centerX = placement.textCenterX,
                                    topY = drawY,
                                    baseFontSize = 12.5f,
                                    fitScale = placement.fitScale
                                )
                                bodyBuf.append("</g>\n")
                            }
                        }

                        var ovIdx = firstAnomalyAfter(meta.overlaps, band.startT)
                        while (ovIdx < meta.overlaps.size) {
                            val ov = meta.overlaps[ovIdx++]
                            if (ov.xmin >= band.endT) break
                            val ox0 = band.elasticXForTime(max(ov.xmin, band.startT))
                            val ox1 = band.elasticXForTime(min(ov.xmax, band.endT))
                            if (ox1 > ox0 + 0.5f) {
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="2.0"/>""",
                                        ox0, tl.y + 1.5f, ox1, tl.y + 1.5f, overlapCol
                                    )
                                ).append('\n')
                            }
                        }

                        // Zero-duration interval diamonds & badges
                        for (vz in tl.visibleZeros) {
                            val cx = vz.x
                            val cy = tl.y + tl.height * 0.5f
                            bodyBuf.append(
                                String.format(
                                    Locale.US,
                                    """<polygon data-cue="zero-dur" points="%.1f,%.1f %.1f,%.1f %.1f,%.1f %.1f,%.1f" fill="%s" stroke="%s" stroke-width="1.2"/>""",
                                    cx, tl.y, cx + 5f, cy, cx, tl.y + tl.height, cx - 5f, cy, bg, gapCol
                                )
                            ).append('\n')
                            if (vz.rich != null) {
                                val bw = vz.rich.width + 8f
                                val bh = vz.rich.height + 4f
                                val maxBx = max(band.originX, bandRightX - bw)
                                val bx = TextGridSafeMath.safeCoerceIn(cx - bw * 0.5f, band.originX, maxBx, band.originX)
                                val by = cy - bh * 0.5f
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" rx="2" fill="%s" stroke="%s" stroke-width="0.9"/>""",
                                        bx, by, bw, bh, zeroBg, gapCol
                                    )
                                ).append('\n')
                                appendRichTextSvg(
                                    target = bodyBuf,
                                    rich = vz.rich,
                                    centerX = bx + bw * 0.5f,
                                    topY = cy - vz.rich.height * 0.5f,
                                    baseFontSize = 11f,
                                    fitScale = 1f
                                )
                            }
                        }
                    }
                    is TierLayoutMeta.TextMeta -> {
                        val wy = tl.wireY ?: tl.midY
                        if (domEndX > domStartX) {
                            bodyBuf.append(
                                String.format(
                                    Locale.US,
                                    """<line x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.9"/>""",
                                    domStartX, wy, domEndX, wy, muted
                                )
                            ).append('\n')
                        }
                        val sortedPts = tl.visiblePoints.sortedByDescending { it.level }
                        for (vp in sortedPts) {
                            val ptNum = vp.positioned.point.number
                            val isOob = (tier.xmin.isFinite() && ptNum < tier.xmin) ||
                                (tier.xmax.isFinite() && ptNum > tier.xmax)
                            val ptStroke = if (isOob) gapCol else ink
                            if (vp.rich != null && vp.level >= 0) {
                                val boxTop = tl.y + (tl.levelOffsetsY.getOrNull(vp.level) ?: 22f)
                                val stemX = vp.stemTargetX
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<line class="pt-stem" x1="%.1f" y1="%.1f" x2="%.1f" y2="%.1f" stroke="%s" stroke-width="0.9"/>""",
                                        vp.x, wy + 3.5f, stemX, boxTop, if (isOob) gapCol else muted
                                    )
                                ).append('\n')
                                bodyBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<rect x="%.1f" y="%.1f" width="%.1f" height="%.1f" rx="3" fill="%s" stroke="%s" stroke-width="0.85"/>""",
                                        vp.boxX, boxTop, vp.boxWidth, vp.boxHeight, bg, if (isOob) gapCol else borderCol
                                    )
                                ).append('\n')
                                val cid = "ptc-b${band.bandIndex}-t$ti-c${clipCounter++}"
                                defsBuf.append(
                                    String.format(
                                        Locale.US,
                                        """<clipPath id="%s"><rect x="%.1f" y="%.1f" width="%.1f" height="%.1f"/></clipPath>""",
                                        cid, vp.boxX + 1.5f, boxTop + 1f, max(1f, vp.boxWidth - 3f), max(1f, vp.boxHeight - 2f)
                                    )
                                ).append('\n')
                                bodyBuf.append("""<g clip-path="url(#$cid)">""").append('\n')
                                appendRichTextSvg(
                                    target = bodyBuf,
                                    rich = vp.rich,
                                    centerX = vp.boxX + vp.boxWidth * 0.5f,
                                    topY = boxTop + (vp.boxHeight - vp.rich.height) * 0.5f,
                                    baseFontSize = 11f,
                                    fitScale = 1f
                                )
                                bodyBuf.append("</g>\n")
                            }
                            val d = 3.5f
                            val fill = if (vp.rich == null) bg else ptStroke
                            bodyBuf.append(
                                String.format(
                                    Locale.US,
                                    """<polygon points="%.1f,%.1f %.1f,%.1f %.1f,%.1f %.1f,%.1f" fill="%s" stroke="%s" stroke-width="0.9"/>""",
                                    vp.x, wy - d, vp.x + d, wy, vp.x, wy + d, vp.x - d, wy, fill, ptStroke
                                )
                            ).append('\n')
                        }
                    }
                }

                // Tier domain `[` / `]` brackets when tier.xmin != doc.xmin or tier.xmax != doc.xmax
                val tierHasValidSpanInBand = domEnd > domStart + 1e-12
                val isZeroSpanTier = tier.xmin.isFinite() && tier.xmax.isFinite() && abs(tier.xmax - tier.xmin) <= 1e-12
                val showTierStartBracket = tier.xmin.isFinite() &&
                    doc.xmin.isFinite() &&
                    abs(tier.xmin - doc.xmin) > 1e-12 &&
                    ((tierHasValidSpanInBand && tier.xmin >= band.startT && tier.xmin < band.endT) ||
                        (isZeroSpanTier && (if (band.bandIndex == 0) tier.xmin >= band.startT else tier.xmin > band.startT) && tier.xmin <= band.endT))
                val showTierEndBracket = tier.xmax.isFinite() &&
                    doc.xmax.isFinite() &&
                    abs(tier.xmax - doc.xmax) > 1e-12 &&
                    ((tierHasValidSpanInBand && tier.xmax > band.startT && tier.xmax <= band.endT) ||
                        (isZeroSpanTier && (if (band.bandIndex == 0) tier.xmax >= band.startT else tier.xmax > band.startT) && tier.xmax <= band.endT))

                val bracketCol = if (isBw) ink else gapCol
                if (showTierStartBracket) {
                    val cx = band.elasticXForTime(tier.xmin)
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<path data-cue="ood-bracket-start" d="M%.1f,%.1f L%.1f,%.1f L%.1f,%.1f L%.1f,%.1f" fill="none" stroke="%s" stroke-width="2.0"/>""",
                            cx + 5f, tl.y, cx, tl.y, cx, tl.y + tl.height, cx + 5f, tl.y + tl.height, bracketCol
                        )
                    ).append('\n')
                }
                if (showTierEndBracket) {
                    val cx = band.elasticXForTime(tier.xmax)
                    bodyBuf.append(
                        String.format(
                            Locale.US,
                            """<path data-cue="ood-bracket-end" d="M%.1f,%.1f L%.1f,%.1f L%.1f,%.1f L%.1f,%.1f" fill="none" stroke="%s" stroke-width="2.0"/>""",
                            cx - 5f, tl.y, cx, tl.y, cx, tl.y + tl.height, cx - 5f, tl.y + tl.height, bracketCol
                        )
                    ).append('\n')
                }
            }
        }

        return buildString(defsBuf.length + bodyBuf.length + 256) {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append(
                String.format(
                    Locale.US,
                    """<svg xmlns="http://www.w3.org/2000/svg" width="%.0f" height="%.0f" viewBox="0 0 %.1f %.1f">""",
                    w, h, w, h
                )
            ).append('\n')
            if (defsBuf.isNotEmpty()) {
                append("<defs>\n")
                append(defsBuf)
                append("</defs>\n")
            }
            append("""<rect width="100%" height="100%" fill="$bg"/>""").append('\n')
            append(bodyBuf)
            append("</svg>")
        }
    }
}
