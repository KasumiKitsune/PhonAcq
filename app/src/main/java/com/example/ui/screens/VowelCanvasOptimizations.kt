package com.example.ui.screens

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.audio.NormalizedVowelToken
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// Cached PathEffect constants to eliminate per-frame native dash allocations
internal val COHORT_DASH_LONG: PathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 6f), 0f)
internal val COHORT_DASH_SHORT: PathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 5f), 0f)
internal val VOWEL_TRAPEZOID_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 7f), 0f)
internal val VOWEL_GRID_CROSSHAIR_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
internal val VOWEL_CENTROID_SHIFT_OVERVIEW_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)
internal val VOWEL_CENTROID_SHIFT_FOCUSED_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 5f), 0f)
internal val VOWEL_FOCUSED_WORD_LINK_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 5f), 0f)
internal val VOWEL_INTER_SYLLABLE_LINK_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 6f), 0f)

internal val SHARED_VOWEL_LABEL_TEXT_STYLE = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold)

/**
 * Plain non-Snapshot holder for canvas IntSize so onSizeChanged does not trigger outer card recomposition.
 */
internal class CanvasIntSizeHolder(var size: IntSize = IntSize.Zero)

/**
 * Viewport culling check for a single point against [0..viewportWidth, 0..viewportHeight] expanded by [marginPx].
 */
internal fun isPointInViewport(
    x: Float,
    y: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    marginPx: Float
): Boolean {
    if (!x.isFinite() || !y.isFinite()) return false
    return x >= -marginPx && x <= viewportWidth + marginPx &&
        y >= -marginPx && y <= viewportHeight + marginPx
}

/**
 * Viewport culling check for an axis-aligned bounding box against [0..viewportWidth, 0..viewportHeight]
 * expanded by [marginPx].
 */
internal fun isBoundsInViewport(
    minX: Float,
    minY: Float,
    maxX: Float,
    maxY: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    marginPx: Float
): Boolean {
    if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) return false
    return maxX >= -marginPx && minX <= viewportWidth + marginPx &&
        maxY >= -marginPx && minY <= viewportHeight + marginPx
}

/**
 * Zero-boxing hit target buffer storing screen (x, y) coordinates in primitive FloatArrays
 * alongside the corresponding [NormalizedVowelToken] references.
 */
internal class VowelHitTargetBuffer(initialCapacity: Int = 128) {
    private var xs = FloatArray(initialCapacity)
    private var ys = FloatArray(initialCapacity)
    private val tokens = ArrayList<NormalizedVowelToken>(initialCapacity)
    var size: Int = 0
        private set

    fun clear() {
        size = 0
        tokens.clear()
    }

    fun add(x: Float, y: Float, token: NormalizedVowelToken) {
        if (size >= xs.size) {
            val nextCap = xs.size * 2
            xs = xs.copyOf(nextCap)
            ys = ys.copyOf(nextCap)
        }
        xs[size] = x
        ys[size] = y
        tokens.add(token)
        size++
    }

    fun xAt(index: Int): Float = xs[index]
    fun yAt(index: Int): Float = ys[index]
    fun tokenAt(index: Int): NormalizedVowelToken = tokens[index]

    fun findNearest(tapX: Float, tapY: Float, maxRadiusPx: Float): NormalizedVowelToken? {
        var nearestTok: NormalizedVowelToken? = null
        var nearestDist = Float.MAX_VALUE
        for (i in 0 until size) {
            val d = hypot(xs[i] - tapX, ys[i] - tapY)
            if (d < nearestDist) {
                nearestDist = d
                nearestTok = tokens[i]
            }
        }
        return if (nearestTok != null && nearestDist <= maxRadiusPx) nearestTok else null
    }
}

/**
 * Uniform spatial-grid label placer backed by flat primitive FloatArray box slots and
 * intrusive IntArray cell linked lists. Eliminates per-label Rect/Offset allocations and
 * O(N * L) linear overlap scans while preserving exact overlap semantics of Compose Rect.overlaps.
 */
internal class SpatialGridLabelPlacer(
    val cellSizePx: Float = 48f,
    initialBoxCapacity: Int = 128,
    initialEntryCapacity: Int = 512
) {
    private var boxLeft = FloatArray(initialBoxCapacity)
    private var boxTop = FloatArray(initialBoxCapacity)
    private var boxRight = FloatArray(initialBoxCapacity)
    private var boxBottom = FloatArray(initialBoxCapacity)
    var placedCount: Int = 0
        private set

    private var cellHead = IntArray(64) { -1 }
    private var entryBoxIndex = IntArray(initialEntryCapacity)
    private var entryNext = IntArray(initialEntryCapacity)
    private var entryCount: Int = 0

    private var cols: Int = 1
    private var rows: Int = 1
    private var viewportWidth: Float = 1f
    private var viewportHeight: Float = 1f

    fun reset(width: Float, height: Float) {
        viewportWidth = if (width.isFinite() && width > 1f) width else 1f
        viewportHeight = if (height.isFinite() && height > 1f) height else 1f
        cols = ceil(viewportWidth / cellSizePx).toInt().coerceAtLeast(1)
        rows = ceil(viewportHeight / cellSizePx).toInt().coerceAtLeast(1)
        val numCells = cols * rows
        if (cellHead.size < numCells) {
            cellHead = IntArray(numCells) { -1 }
        } else {
            cellHead.fill(-1, 0, numCells)
        }
        placedCount = 0
        entryCount = 0
    }

    internal fun overlapsAny(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        val c0 = floor(left / cellSizePx).toInt().coerceIn(0, cols - 1)
        val c1 = floor(right / cellSizePx).toInt().coerceIn(0, cols - 1)
        val r0 = floor(top / cellSizePx).toInt().coerceIn(0, rows - 1)
        val r1 = floor(bottom / cellSizePx).toInt().coerceIn(0, rows - 1)

        for (r in r0..r1) {
            val rowOffset = r * cols
            for (c in c0..c1) {
                var e = cellHead[rowOffset + c]
                while (e != -1) {
                    val b = entryBoxIndex[e]
                    if (left < boxRight[b] && right > boxLeft[b] &&
                        top < boxBottom[b] && bottom > boxTop[b]
                    ) {
                        return true
                    }
                    e = entryNext[e]
                }
            }
        }
        return false
    }

    private fun insertBox(left: Float, top: Float, right: Float, bottom: Float) {
        val idx = placedCount
        if (idx >= boxLeft.size) {
            val nextCap = boxLeft.size * 2
            boxLeft = boxLeft.copyOf(nextCap)
            boxTop = boxTop.copyOf(nextCap)
            boxRight = boxRight.copyOf(nextCap)
            boxBottom = boxBottom.copyOf(nextCap)
        }
        boxLeft[idx] = left
        boxTop[idx] = top
        boxRight[idx] = right
        boxBottom[idx] = bottom
        placedCount = idx + 1

        val c0 = floor(left / cellSizePx).toInt().coerceIn(0, cols - 1)
        val c1 = floor(right / cellSizePx).toInt().coerceIn(0, cols - 1)
        val r0 = floor(top / cellSizePx).toInt().coerceIn(0, rows - 1)
        val r1 = floor(bottom / cellSizePx).toInt().coerceIn(0, rows - 1)

        val needed = (r1 - r0 + 1) * (c1 - c0 + 1)
        if (entryCount + needed > entryBoxIndex.size) {
            var nextCap = entryBoxIndex.size * 2
            while (nextCap < entryCount + needed) nextCap *= 2
            entryBoxIndex = entryBoxIndex.copyOf(nextCap)
            entryNext = entryNext.copyOf(nextCap)
        }

        for (r in r0..r1) {
            val rowOffset = r * cols
            for (c in c0..c1) {
                val cell = rowOffset + c
                val e = entryCount++
                entryBoxIndex[e] = idx
                entryNext[e] = cellHead[cell]
                cellHead[cell] = e
            }
        }
    }

    /**
     * Tests the 4 standard candidate offsets around ([anchorX], [anchorY]) without allocating
     * Offset arrays or Rect objects. If placed (or [forceDraw] fallback applies), writes the
     * chosen top-left (x, y) into [outTopLeft] and returns true.
     */
    fun placeLabel(
        anchorX: Float,
        anchorY: Float,
        textWidth: Float,
        textHeight: Float,
        marginPx: Float,
        offsetXPx: Float,
        offsetYPx: Float,
        forceDraw: Boolean,
        outTopLeft: FloatArray
    ): Boolean {
        if (anchorX < 0f || anchorX > viewportWidth || anchorY < 0f || anchorY > viewportHeight) {
            return false
        }
        val maxCx = max(2f, viewportWidth - textWidth - 2f)
        val maxCy = max(2f, viewportHeight - textHeight - 2f)

        for (candIdx in 0..3) {
            val rawX: Float
            val rawY: Float
            when (candIdx) {
                0 -> {
                    rawX = anchorX + offsetXPx
                    rawY = anchorY - textHeight * 0.5f
                }
                1 -> {
                    rawX = anchorX - textWidth - offsetXPx
                    rawY = anchorY - textHeight * 0.5f
                }
                2 -> {
                    rawX = anchorX - textWidth * 0.5f
                    rawY = anchorY - textHeight - offsetYPx
                }
                else -> {
                    rawX = anchorX - textWidth * 0.5f
                    rawY = anchorY + offsetYPx
                }
            }
            val cx = rawX.coerceIn(2f, maxCx)
            val cy = rawY.coerceIn(2f, maxCy)
            val left = cx - marginPx
            val top = cy - marginPx
            val right = cx + textWidth + marginPx
            val bottom = cy + textHeight + marginPx
            if (!overlapsAny(left, top, right, bottom)) {
                insertBox(left, top, right, bottom)
                outTopLeft[0] = cx
                outTopLeft[1] = cy
                return true
            }
        }

        if (forceDraw) {
            val fallbackX = (anchorX + offsetXPx).coerceIn(2f, maxCx)
            val fallbackY = (anchorY - textHeight * 0.5f).coerceIn(2f, maxCy)
            outTopLeft[0] = fallbackX
            outTopLeft[1] = fallbackY
            return true
        }
        return false
    }
}

/**
 * Reusable per-chart scratch geometry and collection buffers remembered across draw frames
 * to eliminate per-token Path, List, HashMap, Pair, and Rect allocations.
 */
internal class VowelCanvasScratchBuffers {
    val curvePath: Path = Path()
    val arrowPath: Path = Path()
    val markerPath: Path = Path()
    val ellipsePath: Path = Path()
    val hullPath: Path = Path()
    val trapezoidPath: Path = Path()

    val glidePointsX: FloatArray = FloatArray(4)
    val glidePointsY: FloatArray = FloatArray(4)

    var centroidX: FloatArray = FloatArray(8)
        private set
    var centroidY: FloatArray = FloatArray(8)
        private set
    var centroidColorIndex: IntArray = IntArray(8)
        private set

    val diphthongsShownPerGroup: HashMap<String, Int> = HashMap(32)
    val hitTargets: VowelHitTargetBuffer = VowelHitTargetBuffer(256)
    val focusedWordTargets: VowelHitTargetBuffer = VowelHitTargetBuffer(16)
    val labelPlacer: SpatialGridLabelPlacer = SpatialGridLabelPlacer()
    val labelTopLeftOut: FloatArray = FloatArray(2)

    fun ensureCentroidCapacity(count: Int) {
        if (centroidX.size < count) {
            val next = max(count, centroidX.size * 2)
            centroidX = FloatArray(next)
            centroidY = FloatArray(next)
            centroidColorIndex = IntArray(next)
        }
    }
}

/**
 * Unified collision-aware Canvas text label drawer backed by [SpatialGridLabelPlacer].
 * Replaces both `drawNonOverlappingLabel` and `drawSmartCanvasLabel` with zero per-label
 * candidate-array or Rect allocations.
 */
internal fun DrawScope.drawVowelCanvasLabel(
    textMeasurer: TextMeasurer,
    labelLayoutCache: MutableMap<String, TextLayoutResult>,
    text: String,
    anchorX: Float,
    anchorY: Float,
    color: Color,
    scratch: VowelCanvasScratchBuffers,
    forceDraw: Boolean
) {
    if (anchorX < 0f || anchorX > size.width || anchorY < 0f || anchorY > size.height) return

    val layout = labelLayoutCache.getOrPut(text) {
        textMeasurer.measure(
            text = text,
            style = SHARED_VOWEL_LABEL_TEXT_STYLE
        )
    }
    val placed = scratch.labelPlacer.placeLabel(
        anchorX = anchorX,
        anchorY = anchorY,
        textWidth = layout.size.width.toFloat(),
        textHeight = layout.size.height.toFloat(),
        marginPx = 3.dp.toPx(),
        offsetXPx = 6.dp.toPx(),
        offsetYPx = 5.dp.toPx(),
        forceDraw = forceDraw,
        outTopLeft = scratch.labelTopLeftOut
    )
    if (placed) {
        drawText(
            textLayoutResult = layout,
            color = color,
            topLeft = Offset(scratch.labelTopLeftOut[0], scratch.labelTopLeftOut[1])
        )
    }
}
