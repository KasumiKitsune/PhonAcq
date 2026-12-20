package com.example.ui.screens

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.example.audio.NormalizedVowelToken
import com.example.audio.PhoneticScaleUtils
import com.example.audio.VowelGlideType
import com.example.data.Word
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Before-and-after JVM benchmark over fixed 500-token and 1,000-token synthetic vowel corpora
 * at 2.5x zoom measuring draw-pass wall time and heap allocation bytes.
 */
class VowelSpaceCanvasBenchmarkTest {

    private data class BenchmarkResult(
        val tokenCount: Int,
        val baselineAvgUs: Double,
        val optimizedAvgUs: Double,
        val timeReductionPct: Double,
        val baselineAllocBytesPerFrame: Long,
        val optimizedAllocBytesPerFrame: Long,
        val allocReductionPct: Double
    )

    /**
     * Lightweight JVM path sink mirroring android.graphics.Path operations so the benchmark
     * executes in pure JVM without Android native JNI overhead while still exercising identical
     * Path construction, reset/reuse, list/map/Rect/Offset allocation, culling, and label placement.
     */
    private class BenchPath {
        private var coords = FloatArray(32)
        var size = 0
        fun reset() { size = 0 }
        fun moveTo(x: Float, y: Float) { append(x, y) }
        fun lineTo(x: Float, y: Float) { append(x, y) }
        fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            append(x1, y1); append(x2, y2); append(x3, y3)
        }
        fun close() { /* no-op */ }
        private fun append(x: Float, y: Float) {
            if (size + 2 > coords.size) coords = coords.copyOf(coords.size * 2)
            coords[size++] = x
            coords[size++] = y
        }
    }

    private fun buildSyntheticCorpus(tokenCount: Int): List<NormalizedVowelToken> {
        val rng = Random(42069)
        return List(tokenCount) { idx ->
            val isGlide = idx % 2 == 1
            val f1 = 230 + rng.nextInt(720)
            val f2 = 650 + rng.nextInt(1950)
            val z1 = ((f1 - 560f) / 180f).coerceIn(-2.2f, 2.2f)
            val z2 = ((f2 - 1550f) / 420f).coerceIn(-2.2f, 2.2f)
            val group = "g${idx % 12}"
            NormalizedVowelToken(
                word = Word(id = idx.toLong() + 1L, projectId = 1L, text = "W$idx", originalIndex = idx, groupName = group),
                speakerId = (idx % 3 + 1).toLong(),
                speakerName = "S${idx % 3 + 1}",
                groupKey = group,
                groupLabel = group,
                displayLabel = "字$idx",
                vowelType = if (isGlide) VowelGlideType.DIPHTHONG else VowelGlideType.MONOPHTHONG,
                onsetF1Hz = (f1 - 45).coerceIn(210, 960),
                onsetF2Hz = (f2 + 120).coerceIn(600, 2700),
                nucleusF1Hz = f1,
                nucleusF2Hz = f2,
                nucleusF3Hz = 2600,
                targetF1Hz = (f1 + 55).coerceIn(210, 960),
                targetF2Hz = (f2 - 130).coerceIn(600, 2700),
                barkGlideSpan = if (isGlide) 1.5f else 0.2f,
                trajectorySummary = "",
                anchorsHz = emptyList(),
                z1Onset = (z1 - 0.22f).coerceIn(-2.3f, 2.3f),
                z2Onset = (z2 + 0.28f).coerceIn(-2.3f, 2.3f),
                z1Nucleus = z1,
                z2Nucleus = z2,
                z1Target = (z1 + 0.24f).coerceIn(-2.3f, 2.3f),
                z2Target = (z2 - 0.30f).coerceIn(-2.3f, 2.3f),
                anchorsLobanov = emptyList()
            )
        }
    }

    private fun runBaselineFrame(
        tokens: List<NormalizedVowelToken>,
        width: Float,
        height: Float,
        zoom: Float,
        panX: Float,
        panY: Float
    ): Int {
        val hitList = ArrayList<Pair<Offset, NormalizedVowelToken>>(256)
        val placedBoxes = ArrayList<Rect>(64)
        val diphthongsPerGroup = HashMap<String, Int>()
        val padH = 24f
        val padV = 22f
        val plotW = width - padH * 2
        val plotH = height - padV * 2
        val pivotX = width * 0.5f
        val pivotY = height * 0.5f
        val zMin = -2.35f
        val zMax = 2.35f
        var sink = 0

        fun mapLobanov(z1: Float, z2: Float): Offset {
            val xNorm = ((zMax - z2) / (zMax - zMin)).coerceIn(0f, 1f)
            val yNorm = ((z1 - zMin) / (zMax - zMin)).coerceIn(0f, 1f)
            val rx = padH + xNorm * plotW
            val ry = padV + yNorm * plotH
            return Offset(pivotX + (rx - pivotX) * zoom + panX, pivotY + (ry - pivotY) * zoom + panY)
        }

        fun placeLabelLinear(anchor: Offset) {
            if (anchor.x !in 0f..width || anchor.y !in 0f..height) return
            val tw = 24f
            val th = 12f
            val margin = 3f
            val candidates = arrayOf(
                Offset(anchor.x + 6f, anchor.y - th * 0.5f),
                Offset(anchor.x - tw - 6f, anchor.y - th * 0.5f),
                Offset(anchor.x - tw * 0.5f, anchor.y - th - 5f),
                Offset(anchor.x - tw * 0.5f, anchor.y + 5f)
            )
            for (cand in candidates) {
                val cx = cand.x.coerceIn(2f, max(2f, width - tw - 2f))
                val cy = cand.y.coerceIn(2f, max(2f, height - th - 2f))
                val rect = Rect(cx - margin, cy - margin, cx + tw + margin, cy + th + margin)
                if (placedBoxes.none { it.overlaps(rect) }) {
                    placedBoxes.add(rect)
                    sink += cx.toInt()
                    return
                }
            }
        }

        for (tok in tokens) {
            if (tok.vowelType == VowelGlideType.MONOPHTHONG) {
                val pt = mapLobanov(tok.z1Nucleus, tok.z2Nucleus)
                hitList.add(pt to tok)
                if (tok.speakerId.toInt() % 3 == 1) {
                    val tri = BenchPath()
                    tri.moveTo(pt.x, pt.y - 4.4f)
                    tri.lineTo(pt.x - 4f, pt.y + 3.4f)
                    tri.lineTo(pt.x + 4f, pt.y + 3.4f)
                    tri.close()
                    sink += tri.size
                }
                placeLabelLinear(pt)
            } else {
                val shown = diphthongsPerGroup.getOrDefault(tok.groupKey, 0)
                diphthongsPerGroup[tok.groupKey] = shown + 1
                val pts = listOf(
                    mapLobanov(tok.z1Onset, tok.z2Onset),
                    mapLobanov(tok.z1Nucleus, tok.z2Nucleus),
                    mapLobanov(tok.z1Target, tok.z2Target)
                )
                hitList.add(pts[1] to tok)
                hitList.add(pts.last() to tok)
                // Simulate per-token dash array + curve path + arrowhead path
                val dash = floatArrayOf(12f, 6f)
                val curve = BenchPath()
                curve.moveTo(pts[0].x, pts[0].y)
                for (i in 0 until pts.size - 1) {
                    val p0 = pts[(i - 1).coerceAtLeast(0)]
                    val p1 = pts[i]
                    val p2 = pts[i + 1]
                    val p3 = pts[(i + 2).coerceAtMost(pts.lastIndex)]
                    curve.cubicTo(
                        p1.x + (p2.x - p0.x) / 6f, p1.y + (p2.y - p0.y) / 6f,
                        p2.x - (p3.x - p1.x) / 6f, p2.y - (p3.y - p1.y) / 6f,
                        p2.x, p2.y
                    )
                }
                val arrow = BenchPath()
                val dx = pts[2].x - pts[1].x
                val dy = pts[2].y - pts[1].y
                val len = hypot(dx, dy).coerceAtLeast(1f)
                val ux = dx / len; val uy = dy / len
                arrow.moveTo(pts[2].x, pts[2].y)
                arrow.lineTo(pts[2].x - ux * 7.2f - uy * 3.8f, pts[2].y - uy * 7.2f + ux * 3.8f)
                arrow.lineTo(pts[2].x - ux * 7.2f + uy * 3.8f, pts[2].y - uy * 7.2f - ux * 3.8f)
                arrow.close()
                sink += curve.size + arrow.size + dash.size
                placeLabelLinear(pts[0])
            }
        }
        return sink + hitList.size + placedBoxes.size
    }

    private fun runOptimizedFrame(
        tokens: List<NormalizedVowelToken>,
        width: Float,
        height: Float,
        zoom: Float,
        panX: Float,
        panY: Float,
        hitTargets: VowelHitTargetBuffer,
        labelPlacer: SpatialGridLabelPlacer,
        diphthongsPerGroup: HashMap<String, Int>,
        curvePath: BenchPath,
        arrowPath: BenchPath,
        markerPath: BenchPath,
        glideX: FloatArray,
        glideY: FloatArray,
        outTopLeft: FloatArray
    ): Int {
        hitTargets.clear()
        labelPlacer.reset(width, height)
        diphthongsPerGroup.clear()

        val cullMargin = 16f
        val padH = 24f
        val padV = 22f
        val plotW = width - padH * 2
        val plotH = height - padV * 2
        val pivotX = width * 0.5f
        val pivotY = height * 0.5f
        val zMin = -2.35f
        val zMax = 2.35f
        val invZSpan = 1f / (zMax - zMin)
        var sink = 0

        fun mapX(z2: Float): Float {
            val xNorm = ((zMax - z2) * invZSpan).coerceIn(0f, 1f)
            val rx = padH + xNorm * plotW
            return pivotX + (rx - pivotX) * zoom + panX
        }

        fun mapY(z1: Float): Float {
            val yNorm = ((z1 - zMin) * invZSpan).coerceIn(0f, 1f)
            val ry = padV + yNorm * plotH
            return pivotY + (ry - pivotY) * zoom + panY
        }

        for (i in 0 until tokens.size) {
            val tok = tokens[i]
            if (tok.vowelType == VowelGlideType.MONOPHTHONG) {
                val px = mapX(tok.z2Nucleus)
                val py = mapY(tok.z1Nucleus)
                if (!isPointInViewport(px, py, width, height, cullMargin)) continue
                hitTargets.add(px, py, tok)
                if (tok.speakerId.toInt() % 3 == 1) {
                    markerPath.reset()
                    markerPath.moveTo(px, py - 4.4f)
                    markerPath.lineTo(px - 4f, py + 3.4f)
                    markerPath.lineTo(px + 4f, py + 3.4f)
                    markerPath.close()
                    sink += markerPath.size
                }
                if (labelPlacer.placeLabel(px, py, 24f, 12f, 3f, 6f, 5f, false, outTopLeft)) {
                    sink += outTopLeft[0].toInt()
                }
            } else {
                val p0x = mapX(tok.z2Onset); val p0y = mapY(tok.z1Onset)
                val p1x = mapX(tok.z2Nucleus); val p1y = mapY(tok.z1Nucleus)
                val p2x = mapX(tok.z2Target); val p2y = mapY(tok.z1Target)
                val minX = min(p0x, min(p1x, p2x))
                val maxX = max(p0x, max(p1x, p2x))
                val minY = min(p0y, min(p1y, p2y))
                val maxY = max(p0y, max(p1y, p2y))
                if (!isBoundsInViewport(minX, minY, maxX, maxY, width, height, cullMargin)) continue

                glideX[0] = p0x; glideY[0] = p0y
                glideX[1] = p1x; glideY[1] = p1y
                glideX[2] = p2x; glideY[2] = p2y
                hitTargets.add(p1x, p1y, tok)
                hitTargets.add(p2x, p2y, tok)

                curvePath.reset()
                curvePath.moveTo(p0x, p0y)
                for (s in 0 until 2) {
                    val i0 = if (s > 0) s - 1 else 0
                    val i2 = s + 1
                    val i3 = if (s + 2 <= 2) s + 2 else 2
                    curvePath.cubicTo(
                        glideX[s] + (glideX[i2] - glideX[i0]) / 6f,
                        glideY[s] + (glideY[i2] - glideY[i0]) / 6f,
                        glideX[i2] - (glideX[i3] - glideX[s]) / 6f,
                        glideY[i2] - (glideY[i3] - glideY[s]) / 6f,
                        glideX[i2],
                        glideY[i2]
                    )
                }
                arrowPath.reset()
                val dx = p2x - p1x
                val dy = p2y - p1y
                val len = hypot(dx, dy).coerceAtLeast(1f)
                val ux = dx / len; val uy = dy / len
                arrowPath.moveTo(p2x, p2y)
                arrowPath.lineTo(p2x - ux * 7.2f - uy * 3.8f, p2y - uy * 7.2f + ux * 3.8f)
                arrowPath.lineTo(p2x - ux * 7.2f + uy * 3.8f, p2y - uy * 7.2f - ux * 3.8f)
                arrowPath.close()
                sink += curvePath.size + arrowPath.size
                if (labelPlacer.placeLabel(p0x, p0y, 24f, 12f, 3f, 6f, 5f, false, outTopLeft)) {
                    sink += outTopLeft[0].toInt()
                }
            }
        }
        return sink + hitTargets.size + labelPlacer.placedCount
    }

    private fun benchmarkCorpus(tokenCount: Int): BenchmarkResult {
        val tokens = buildSyntheticCorpus(tokenCount)
        val width = 400f
        val height = 310f
        val zoom = 2.5f
        val panX = 35f
        val panY = -20f

        val hitTargets = VowelHitTargetBuffer(256)
        val labelPlacer = SpatialGridLabelPlacer(cellSizePx = 48f)
        val diphthongsPerGroup = HashMap<String, Int>(32)
        val curvePath = BenchPath()
        val arrowPath = BenchPath()
        val markerPath = BenchPath()
        val glideX = FloatArray(4)
        val glideY = FloatArray(4)
        val outTopLeft = FloatArray(2)

        // Warmup JIT and grow scratch buffers to steady state
        var blackhole = 0
        repeat(80) {
            blackhole += runBaselineFrame(tokens, width, height, zoom, panX, panY)
            blackhole += runOptimizedFrame(
                tokens, width, height, zoom, panX, panY,
                hitTargets, labelPlacer, diphthongsPerGroup,
                curvePath, arrowPath, markerPath, glideX, glideY, outTopLeft
            )
        }

        val threadMxBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val tid = Thread.currentThread().id
        val iterations = 250

        val baseAllocStart = threadMxBean.getThreadAllocatedBytes(tid)
        val baseTimeStart = System.nanoTime()
        repeat(iterations) {
            blackhole += runBaselineFrame(tokens, width, height, zoom, panX, panY)
        }
        val baseElapsedNs = System.nanoTime() - baseTimeStart
        val baseAllocBytes = threadMxBean.getThreadAllocatedBytes(tid) - baseAllocStart

        val optAllocStart = threadMxBean.getThreadAllocatedBytes(tid)
        val optTimeStart = System.nanoTime()
        repeat(iterations) {
            blackhole += runOptimizedFrame(
                tokens, width, height, zoom, panX, panY,
                hitTargets, labelPlacer, diphthongsPerGroup,
                curvePath, arrowPath, markerPath, glideX, glideY, outTopLeft
            )
        }
        val optElapsedNs = System.nanoTime() - optTimeStart
        val optAllocBytes = threadMxBean.getThreadAllocatedBytes(tid) - optAllocStart

        assertTrue("Benchmark sink check", blackhole != Int.MIN_VALUE)

        val baseAvgUs = baseElapsedNs.toDouble() / iterations / 1_000.0
        val optAvgUs = optElapsedNs.toDouble() / iterations / 1_000.0
        val timeReductionPct = (1.0 - optAvgUs / baseAvgUs) * 100.0
        val baseAllocPerFrame = baseAllocBytes / iterations
        val optAllocPerFrame = optAllocBytes / iterations
        val allocReductionPct = (1.0 - optAllocPerFrame.toDouble() / baseAllocPerFrame.toDouble()) * 100.0

        println(
            "VOWEL_BENCHMARK tokens=$tokenCount zoom=2.5x " +
                "baseline_us=${"%.1f".format(baseAvgUs)} optimized_us=${"%.1f".format(optAvgUs)} " +
                "time_reduction=${"%.1f".format(timeReductionPct)}% " +
                "baseline_alloc_B=$baseAllocPerFrame optimized_alloc_B=$optAllocPerFrame " +
                "alloc_reduction=${"%.1f".format(allocReductionPct)}%"
        )

        return BenchmarkResult(
            tokenCount = tokenCount,
            baselineAvgUs = baseAvgUs,
            optimizedAvgUs = optAvgUs,
            timeReductionPct = timeReductionPct,
            baselineAllocBytesPerFrame = baseAllocPerFrame,
            optimizedAllocBytesPerFrame = optAllocPerFrame,
            allocReductionPct = allocReductionPct
        )
    }

    @Test
    fun benchmark500And1000TokensAt2_5xZoomMeetLatencyAndAllocationTargets() {
        val r500 = benchmarkCorpus(500)
        val r1000 = benchmarkCorpus(1000)

        assertTrue(
            "Expected >= 50% draw-time reduction for 500 tokens at 2.5x zoom, got ${"%.1f".format(r500.timeReductionPct)}%",
            r500.timeReductionPct >= 50.0
        )
        assertTrue(
            "Expected >= 80% allocation reduction for 500 tokens at 2.5x zoom, got ${"%.1f".format(r500.allocReductionPct)}%",
            r500.allocReductionPct >= 80.0
        )
        assertTrue(
            "Expected >= 50% draw-time reduction for 1000 tokens at 2.5x zoom, got ${"%.1f".format(r1000.timeReductionPct)}%",
            r1000.timeReductionPct >= 50.0
        )
        assertTrue(
            "Expected >= 80% allocation reduction for 1000 tokens at 2.5x zoom, got ${"%.1f".format(r1000.allocReductionPct)}%",
            r1000.allocReductionPct >= 80.0
        )
    }
}
