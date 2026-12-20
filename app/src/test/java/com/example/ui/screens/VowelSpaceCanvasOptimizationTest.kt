package com.example.ui.screens

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.example.audio.NormalizedVowelToken
import com.example.audio.VowelGlideType
import com.example.data.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.random.Random

class VowelSpaceCanvasOptimizationTest {

    private fun dummyToken(id: Long, label: String): NormalizedVowelToken = NormalizedVowelToken(
        word = Word(id = id, projectId = 1L, text = label, originalIndex = id.toInt(), groupName = "g1"),
        speakerId = 1L,
        speakerName = "S1",
        groupKey = "g1",
        groupLabel = "g1",
        displayLabel = label,
        vowelType = VowelGlideType.MONOPHTHONG,
        onsetF1Hz = 400,
        onsetF2Hz = 1800,
        nucleusF1Hz = 420,
        nucleusF2Hz = 1750,
        nucleusF3Hz = 2600,
        targetF1Hz = 450,
        targetF2Hz = 1700,
        barkGlideSpan = 0.2f,
        trajectorySummary = "mono",
        anchorsHz = emptyList(),
        z1Onset = 0f,
        z2Onset = 0f,
        z1Nucleus = 0f,
        z2Nucleus = 0f,
        z1Target = 0f,
        z2Target = 0f,
        anchorsLobanov = emptyList()
    )

    @Test
    fun viewportCullingSkipsOffScreenPointsAndRetainsMarginPoints() {
        val w = 360f
        val h = 280f
        val margin = 16f

        // Inside viewport
        assertTrue(isPointInViewport(180f, 140f, w, h, margin))
        // Exactly on expanded margin boundary
        assertTrue(isPointInViewport(-16f, 0f, w, h, margin))
        assertTrue(isPointInViewport(w + 16f, h + 16f, w, h, margin))
        // Strictly outside expanded margin
        assertFalse(isPointInViewport(-16.1f, 100f, w, h, margin))
        assertFalse(isPointInViewport(w + 16.1f, 100f, w, h, margin))
        assertFalse(isPointInViewport(100f, -16.1f, w, h, margin))
        assertFalse(isPointInViewport(100f, h + 16.1f, w, h, margin))
        // Non-finite coordinates are always culled
        assertFalse(isPointInViewport(Float.NaN, 100f, w, h, margin))
        assertFalse(isPointInViewport(100f, Float.POSITIVE_INFINITY, w, h, margin))
    }

    @Test
    fun viewportBoundingBoxCullingHandlesGlidesCrossingViewport() {
        val w = 360f
        val h = 280f
        val margin = 16f

        // Completely left of viewport
        assertFalse(isBoundsInViewport(-120f, 50f, -20f, 120f, w, h, margin))
        // Completely below viewport
        assertFalse(isBoundsInViewport(50f, h + 20f, 200f, h + 90f, w, h, margin))
        // Endpoints outside, but bounding box spans across viewport -> must NOT be culled
        assertTrue(isBoundsInViewport(-80f, 100f, w + 80f, 150f, w, h, margin))
        // Slightly touching the 16px margin -> retained
        assertTrue(isBoundsInViewport(-40f, 20f, -15f, 40f, w, h, margin))
    }

    @Test
    fun spatialGridLabelPlacerMatchesLinearRectOverlapIdentically() {
        val viewportW = 420f
        val viewportH = 310f
        val margin = 3f
        val offsetX = 6f
        val offsetY = 5f

        val placer = SpatialGridLabelPlacer(cellSizePx = 48f)
        placer.reset(viewportW, viewportH)
        val linearPlaced = ArrayList<Rect>(256)
        val outTopLeft = FloatArray(2)

        val rng = Random(20261220)
        // Include dense clusters, edge anchors, exact boundary touches, and forceDraw cases
        for (i in 0 until 600) {
            val anchorX = when {
                i % 15 == 0 -> rng.nextFloat() * 8f
                i % 15 == 1 -> viewportW - rng.nextFloat() * 8f
                else -> rng.nextFloat() * viewportW
            }
            val anchorY = when {
                i % 17 == 0 -> rng.nextFloat() * 8f
                i % 17 == 1 -> viewportH - rng.nextFloat() * 8f
                else -> rng.nextFloat() * viewportH
            }
            val tw = 16f + rng.nextFloat() * 44f
            val th = 10f + rng.nextFloat() * 8f
            val forceDraw = (i % 40 == 0)

            // Reference linear algorithm (identical to baseline drawSmartCanvasLabel / drawNonOverlappingLabel)
            val candidates = arrayOf(
                Offset(anchorX + offsetX, anchorY - th * 0.5f),
                Offset(anchorX - tw - offsetX, anchorY - th * 0.5f),
                Offset(anchorX - tw * 0.5f, anchorY - th - offsetY),
                Offset(anchorX - tw * 0.5f, anchorY + offsetY)
            )
            var linearResult: Offset? = null
            for (cand in candidates) {
                val cx = cand.x.coerceIn(2f, max(2f, viewportW - tw - 2f))
                val cy = cand.y.coerceIn(2f, max(2f, viewportH - th - 2f))
                val rect = Rect(cx - margin, cy - margin, cx + tw + margin, cy + th + margin)
                if (linearPlaced.none { it.overlaps(rect) }) {
                    linearPlaced.add(rect)
                    linearResult = Offset(cx, cy)
                    break
                }
            }
            if (linearResult == null && forceDraw) {
                val fb = candidates[0]
                val cx = fb.x.coerceIn(2f, max(2f, viewportW - tw - 2f))
                val cy = fb.y.coerceIn(2f, max(2f, viewportH - th - 2f))
                linearResult = Offset(cx, cy)
            }

            // Spatial grid placer
            val gridPlaced = placer.placeLabel(
                anchorX = anchorX,
                anchorY = anchorY,
                textWidth = tw,
                textHeight = th,
                marginPx = margin,
                offsetXPx = offsetX,
                offsetYPx = offsetY,
                forceDraw = forceDraw,
                outTopLeft = outTopLeft
            )

            assertEquals("Placement decision mismatch at label #$i", linearResult != null, gridPlaced)
            if (linearResult != null) {
                assertEquals("X mismatch at label #$i", linearResult.x, outTopLeft[0], 1e-4f)
                assertEquals("Y mismatch at label #$i", linearResult.y, outTopLeft[1], 1e-4f)
            }
        }
        assertEquals("Placed box count must match linear reference", linearPlaced.size, placer.placedCount)
    }

    @Test
    fun cachedCohortStrokeDashReturnsIdenticalInstancesAcrossCalls() {
        assertNull(cohortStrokeDash(0))
        assertNull(cohortStrokeDash(3))
        assertNull(cohortStrokeDash(6))

        val dash1a = cohortStrokeDash(1)
        val dash1b = cohortStrokeDash(4)
        val dash1c = cohortStrokeDash(7)
        assertSame(COHORT_DASH_LONG, dash1a)
        assertSame(dash1a, dash1b)
        assertSame(dash1b, dash1c)

        val dash2a = cohortStrokeDash(2)
        val dash2b = cohortStrokeDash(5)
        val dash2c = cohortStrokeDash(8)
        assertSame(COHORT_DASH_SHORT, dash2a)
        assertSame(dash2a, dash2b)
        assertSame(dash2b, dash2c)
    }

    @Test
    fun hitTargetBufferSelectsNearestWithinRadiusAndRejectsBeyondRadius() {
        val buf = VowelHitTargetBuffer(2)
        val t1 = dummyToken(1L, "a")
        val t2 = dummyToken(2L, "i")
        val t3 = dummyToken(3L, "u")
        buf.add(100f, 100f, t1)
        buf.add(118f, 100f, t2)
        buf.add(250f, 200f, t3) // exercises growth past initial capacity

        assertEquals(3, buf.size)
        assertSame(t2, buf.findNearest(115f, 102f, maxRadiusPx = 28f))
        assertSame(t1, buf.findNearest(95f, 98f, maxRadiusPx = 28f))
        assertNull(buf.findNearest(180f, 180f, maxRadiusPx = 28f))

        buf.clear()
        assertEquals(0, buf.size)
        assertNull(buf.findNearest(100f, 100f, maxRadiusPx = 28f))
    }
}
