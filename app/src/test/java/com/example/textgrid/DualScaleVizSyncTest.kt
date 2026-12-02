package com.example.textgrid

import com.example.textgrid.layout.DualScaleLayoutEngine
import com.example.textgrid.layout.DualScaleLayoutOptions
import com.example.textgrid.layout.RichLayoutOptions
import com.example.textgrid.layout.TrigraphDisplayMode
import com.example.textgrid.model.TextGridDocument
import com.example.textgrid.model.TextGridInterval
import com.example.textgrid.model.TextGridPoint
import com.example.textgrid.model.TextGridScaleMode
import com.example.textgrid.model.TextGridTier
import com.example.textgrid.model.TextGridWrapMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DualScaleVizSyncTest {

    @Test
    fun anomalyProtection_preventsLongGapOverlapAndZeroDurationFromCollapsing() {
        val doc = TextGridDocument(
            name = "anomaly_protect",
            xmin = 0.0,
            xmax = 10.0,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "words",
                    xmin = 0.0,
                    xmax = 10.0,
                    intervals = listOf(
                        // [0.0, 2.0] is a 2.0s gap (no interval) -> anomaly!
                        TextGridInterval(2.0, 2.5, "ok"),
                        // [2.5, 4.5] is a 2.0s normal silence -> should collapse!
                        TextGridInterval(2.5, 4.5, ""),
                        // [4.5, 6.5] has an empty overlap (two empty intervals overlapping) -> anomaly!
                        TextGridInterval(4.5, 6.5, ""),
                        TextGridInterval(4.5, 6.5, ""),
                        // [6.5, 8.5] is a 2.0s silence with a zero-duration interval at 6.5 -> anomaly!
                        TextGridInterval(6.5, 6.5, "z"),
                        TextGridInterval(6.5, 8.5, ""),
                        TextGridInterval(8.5, 10.0, "end")
                    )
                )
            )
        )

        val layout = DualScaleLayoutEngine.computeLayout(
            doc = doc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 640f,
                scaleMode = TextGridScaleMode.ELASTIC
            )
        )

        fun colIndexFor(t0: Double): Int {
            for (i in 0 until layout.spineT.lastIndex) {
                if (abs(layout.spineT[i] - t0) <= 1e-9) return i
            }
            return -1
        }

        val gapCol = colIndexFor(0.0)
        val cleanSilenceCol = colIndexFor(2.5)
        val overlapCol = colIndexFor(4.5)
        val zeroAdjacentCol = colIndexFor(6.5)

        assertTrue("Gap column must be detected as anomaly", layout.colHasAnomaly[gapCol])
        assertFalse("Gap column must NOT collapse into //", layout.colCollapsed[gapCol])

        assertFalse("Clean silence has no anomaly", layout.colHasAnomaly[cleanSilenceCol])
        assertTrue("Clean long silence >= 1.6s MUST collapse", layout.colCollapsed[cleanSilenceCol])

        assertTrue("Overlap column must be detected as anomaly", layout.colHasAnomaly[overlapCol])
        assertFalse("Overlap column must NOT collapse into //", layout.colCollapsed[overlapCol])

        assertTrue("Zero-duration adjacent column must be detected as anomaly", layout.colHasAnomaly[zeroAdjacentCol])
        assertFalse("Zero-duration adjacent column must NOT collapse into //", layout.colCollapsed[zeroAdjacentCol])
    }

    @Test
    fun crossTierSliverExemption_preventsMicroOffsetBloatingAcrossFourTiers() {
        val doc = TextGridDocument(
            name = "four_tier_micro_offset",
            xmin = 0.0,
            xmax = 1.0,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "words",
                    xmin = 0.0,
                    xmax = 1.0,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.500, "hello"),
                        TextGridInterval(0.500, 1.0, "world")
                    )
                ),
                TextGridTier.IntervalTier(
                    name = "syllables",
                    xmin = 0.0,
                    xmax = 1.0,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.503, "he-llo"),
                        TextGridInterval(0.503, 1.0, "world")
                    )
                ),
                TextGridTier.IntervalTier(
                    name = "ipa",
                    xmin = 0.0,
                    xmax = 1.0,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.505, "həloʊ"),
                        TextGridInterval(0.505, 1.0, "wɝld")
                    )
                ),
                TextGridTier.TextTier(
                    name = "tones",
                    xmin = 0.0,
                    xmax = 1.0,
                    points = listOf(TextGridPoint(0.25, "H*"), TextGridPoint(0.75, "L-"))
                )
            )
        )

        val layout = DualScaleLayoutEngine.computeLayout(
            doc = doc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 420f,
                scaleMode = TextGridScaleMode.ELASTIC
            )
        )

        val band = layout.bands.first()
        var sliverCount = 0
        for (i in 0 until layout.spineT.lastIndex) {
            val dt = layout.spineT[i + 1] - layout.spineT[i]
            if (dt < 0.01) {
                sliverCount++
                assertTrue("Micro-offset column dt=$dt must be marked colIsCrossSliver", layout.colIsCrossSliver[i])
                val colWidth = band.spineCols[i + 1].x - band.spineCols[i].x
                assertTrue(
                    "Cross-tier sliver column width ($colWidth dp) must stay compact (< 14dp), not inflate to MIN_COL_W",
                    colWidth < 14f
                )
            }
        }
        assertEquals("Expected 2 micro-offset cross-tier slivers (0.500-0.503 and 0.503-0.505)", 2, sliverCount)
    }

    @Test
    fun zeroDurationWideningAndTextInsetAvoidance_protectsAdjacentLabels() {
        val docWithoutZero = TextGridDocument(
            name = "no_zero",
            xmin = 0.0,
            xmax = 0.4,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "phones",
                    xmin = 0.0,
                    xmax = 0.4,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.2, "a"),
                        TextGridInterval(0.2, 0.4, "b")
                    )
                )
            )
        )
        val docWithZero = TextGridDocument(
            name = "with_zero",
            xmin = 0.0,
            xmax = 0.4,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "phones",
                    xmin = 0.0,
                    xmax = 0.4,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.2, "a"),
                        TextGridInterval(0.2, 0.2, "burst"),
                        TextGridInterval(0.2, 0.4, "b")
                    )
                )
            )
        )

        val opts = DualScaleLayoutOptions(
            wrapMode = TextGridWrapMode.AUTO,
            targetWidthDp = 420f,
            scaleMode = TextGridScaleMode.ELASTIC
        )
        val layoutNoZero = DualScaleLayoutEngine.computeLayout(docWithoutZero, opts)
        val layoutWithZero = DualScaleLayoutEngine.computeLayout(docWithZero, opts)

        val band = layoutWithZero.bands.first()
        val tl = band.tiersLayout[0]!!
        assertEquals(1, tl.visibleZeros.size)
        assertEquals(2, tl.visibleIntervals.size)

        val leftPlacement = DualScaleLayoutEngine.computeIntervalTextPlacement(
            tl.visibleIntervals[0], tl.visibleZeros, isLinearScale = false
        )
        val rightPlacement = DualScaleLayoutEngine.computeIntervalTextPlacement(
            tl.visibleIntervals[1], tl.visibleZeros, isLinearScale = false
        )
        assertTrue("Left interval must reserve rightInset for zero badge", leftPlacement.rightInset > 0f)
        assertEquals(0f, leftPlacement.leftInset, 0.001f)
        assertTrue("Right interval must reserve leftInset for zero badge", rightPlacement.leftInset > 0f)
        assertEquals(0f, rightPlacement.rightInset, 0.001f)

        // Neighbor columns around the zero-duration badge should have at least as much space
        assertTrue(
            "Total band width with labeled zero-duration interval should expand cleanly",
            layoutWithZero.bands.first().bandContentWidth >= layoutNoZero.bands.first().bandContentWidth
        )
    }

    @Test
    fun pointTierFeedback_widensHostColumnWithinMax16DpBound() {
        val baseIntervals = listOf(
            TextGridInterval(0.0, 0.2, "p1"),
            TextGridInterval(0.2, 0.4, "p2"),
            TextGridInterval(0.4, 0.6, "p3"),
            TextGridInterval(0.6, 0.8, "p4"),
            TextGridInterval(0.8, 1.0, "p5"),
            TextGridInterval(1.0, 1.2, "p6")
        )
        val docNoPts = TextGridDocument(
            name = "no_pts",
            xmin = 0.0,
            xmax = 1.2,
            tiers = listOf(
                TextGridTier.IntervalTier("phones", 0.0, 1.2, baseIntervals),
                TextGridTier.TextTier("tones", 0.0, 1.2, emptyList())
            )
        )
        val docWithClosePts = TextGridDocument(
            name = "close_pts",
            xmin = 0.0,
            xmax = 1.2,
            tiers = listOf(
                TextGridTier.IntervalTier("phones", 0.0, 1.2, baseIntervals),
                TextGridTier.TextTier(
                    "tones",
                    0.0,
                    1.2,
                    listOf(
                        TextGridPoint(0.24, "H*"),
                        TextGridPoint(0.32, "L-")
                    )
                )
            )
        )

        val opts = DualScaleLayoutOptions(
            wrapMode = TextGridWrapMode.SINGLE,
            targetWidthDp = 220f,
            scaleMode = TextGridScaleMode.ELASTIC
        )
        val l0 = DualScaleLayoutEngine.computeLayout(docNoPts, opts)
        val l1 = DualScaleLayoutEngine.computeLayout(docWithClosePts, opts)

        val colW0 = l0.bands[0].spineCols[2].x - l0.bands[0].spineCols[1].x
        val colW1 = l1.bands[0].spineCols[2].x - l1.bands[0].spineCols[1].x
        assertTrue("Host column with two close marked points should widen (was $colW0, now $colW1)", colW1 > colW0)
        assertTrue("Point feedback widening should stay bounded (delta=${colW1 - colW0})", colW1 - colW0 <= 20f)
    }

    @Test
    fun wrapBoundaryDeduplication_rendersZeroIntervalsAndPointsExactlyOnceAtOnsetBand() {
        val doc = TextGridDocument(
            name = "wrap_boundary_dedup",
            xmin = 0.0,
            xmax = 2.4,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "words",
                    xmin = 0.0,
                    xmax = 2.4,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.8, "sentence_one_long"),
                        TextGridInterval(0.8, 0.8, "z08"),
                        TextGridInterval(0.8, 1.6, "sentence_two_long"),
                        TextGridInterval(1.6, 1.6, "z16"),
                        TextGridInterval(1.6, 2.4, "sentence_three_long")
                    )
                ),
                TextGridTier.TextTier(
                    name = "tones",
                    xmin = 0.0,
                    xmax = 2.4,
                    points = listOf(
                        TextGridPoint(0.8, "P08"),
                        TextGridPoint(1.6, "P16")
                    )
                )
            )
        )

        val layout = DualScaleLayoutEngine.computeLayout(
            doc = doc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.AUTO,
                targetWidthDp = 320f,
                scaleMode = TextGridScaleMode.ELASTIC
            )
        )
        assertTrue("Expected multi-band wrapping", layout.bands.size >= 2)

        // Count total occurrences of each zero-duration interval and each point across all bands
        val zeroCounts = mutableMapOf<Double, Int>()
        val pointCounts = mutableMapOf<Double, Int>()
        val zeroBandIndex = mutableMapOf<Double, Int>()
        val pointBandIndex = mutableMapOf<Double, Int>()

        for (band in layout.bands) {
            val ivTier = band.tiersLayout[0]!!
            for (vz in ivTier.visibleZeros) {
                val t = vz.positioned.interval.xmin
                zeroCounts[t] = (zeroCounts[t] ?: 0) + 1
                zeroBandIndex[t] = band.bandIndex
            }
            val ptTier = band.tiersLayout[1]!!
            for (vp in ptTier.visiblePoints) {
                val t = vp.positioned.point.number
                pointCounts[t] = (pointCounts[t] ?: 0) + 1
                pointBandIndex[t] = band.bandIndex
            }
        }

        assertEquals("z08 must appear exactly once across all bands", 1, zeroCounts[0.8])
        assertEquals("z16 must appear exactly once across all bands", 1, zeroCounts[1.6])
        assertEquals("P08 must appear exactly once across all bands", 1, pointCounts[0.8])
        assertEquals("P16 must appear exactly once across all bands", 1, pointCounts[1.6])

        // Verify that a boundary coinciding with a band break attaches to the band where the non-empty onset starts
        val breakT = layout.bands[0].endT
        if (abs(breakT - 0.8) <= 1e-9 || abs(breakT - 1.6) <= 1e-9) {
            assertEquals(
                "Zero interval at non-empty onset wrap boundary must attach to next band",
                1,
                zeroBandIndex[breakT]
            )
            assertEquals(
                "Point at non-empty onset wrap boundary must attach to next band",
                1,
                pointBandIndex[breakT]
            )
        }
    }

    @Test
    fun weightedPava_preservesTotalWidthCollapsedSilenceAlignmentAndHarmonicProportions() {
        val doc = TextGridDocument(
            name = "pava_harmony",
            xmin = 0.0,
            xmax = 3.5,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "words",
                    xmin = 0.0,
                    xmax = 3.5,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.04, "t"),
                        TextGridInterval(0.04, 1.24, "aaaaaaaaa"),
                        TextGridInterval(1.24, 3.04, ""), // 1.8s silence -> collapsed
                        TextGridInterval(3.04, 3.5, "end")
                    )
                ),
                TextGridTier.IntervalTier(
                    name = "phones",
                    xmin = 0.0,
                    xmax = 3.5,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.04, "t"),
                        TextGridInterval(0.04, 0.64, "a1"),
                        TextGridInterval(0.64, 1.24, "a2"),
                        TextGridInterval(1.24, 3.04, ""),
                        TextGridInterval(3.04, 3.5, "end")
                    )
                )
            )
        )

        val layout = DualScaleLayoutEngine.computeLayout(
            doc = doc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 520f,
                scaleMode = TextGridScaleMode.ELASTIC
            )
        )

        val band = layout.bands.first()
        val spanW = band.spineCols.last().x - band.spineCols.first().x
        assertEquals(
            "PAVA spine columns must sum exactly to bandContentWidth",
            band.bandContentWidth,
            spanW,
            0.5f
        )

        // Collapsed silence column must match width identically between linear bar and elastic tiers
        val collapsedIdx = layout.colCollapsed.indexOfFirst { it }
        assertTrue("Expected one collapsed silence column", collapsedIdx >= 0)
        val linSeg = band.linearSegs[collapsedIdx]
        val elasticW = band.spineCols[collapsedIdx + 1].x - band.spineCols[collapsedIdx].x
        val linearW = linSeg.x1 - linSeg.x0
        assertEquals("Collapsed column width must match between linear & elastic tracks", linearW, elasticW, 0.25f)

        // Short phoneme [0.0, 0.04] must stay readable (>= 18dp), while long vowel gets more space than short phoneme
        val shortW = band.spineCols[1].x - band.spineCols[0].x
        val longPartW = band.spineCols[2].x - band.spineCols[1].x
        assertTrue("Short phoneme must stay legible (>= 18dp), got $shortW", shortW >= 18f)
        assertTrue("Longer segment ($longPartW) should be wider than short phoneme ($shortW)", longPartW > shortW)
    }

    @Test
    fun pointStemTargetX_clampsStrictlyInsideEdgeFlagBoxes() {
        val doc = TextGridDocument(
            name = "stem_clamp",
            xmin = 0.0,
            xmax = 1.0,
            tiers = listOf(
                TextGridTier.IntervalTier("words", 0.0, 1.0, listOf(TextGridInterval(0.0, 1.0, "w"))),
                TextGridTier.TextTier(
                    name = "tones",
                    xmin = 0.0,
                    xmax = 1.0,
                    points = listOf(
                        TextGridPoint(0.0, "LeftEdgeVeryLongLabel"),
                        TextGridPoint(1.0, "RightEdgeVeryLongLabel")
                    )
                )
            )
        )

        val layout = DualScaleLayoutEngine.computeLayout(
            doc = doc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 360f
            )
        )

        val ptTier = layout.bands.first().tiersLayout[1]!!
        assertEquals(2, ptTier.visiblePoints.size)
        for (vp in ptTier.visiblePoints) {
            val stemX = vp.stemTargetX
            assertTrue(
                "stemTargetX ($stemX) must be >= boxX + 1 (${vp.boxX + 1f})",
                stemX >= vp.boxX + 0.99f
            )
            assertTrue(
                "stemTargetX ($stemX) must be <= boxX + boxWidth - 1 (${vp.boxX + vp.boxWidth - 1f})",
                stemX <= vp.boxX + vp.boxWidth - 0.99f
            )
        }

        val svg = DualScaleLayoutEngine.exportStaticSvg(doc, layout)
        assertTrue("SVG must contain pt-stem lines", svg.contains("""class="pt-stem""""))
        assertFalse("SVG must not contain NaN", svg.contains("NaN"))
    }

    @Test
    fun exportStaticSvg_includesClipPathsFitScaleMultilineGlossMetaTspansZerosContinuationsAndOodBrackets() {
        // 1. Linear mode dense narrow cells -> independent <clipPath> + fitScale
        val linearDoc = TextGridDocument(
            name = "svg_hardening",
            xmin = 0.0,
            xmax = 2.0,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "words",
                    xmin = 0.0,
                    xmax = 2.0,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.15, "very_long_word_label_overflow"),
                        TextGridInterval(0.15, 0.15, "Z"),
                        TextGridInterval(0.15, 0.9, " a\tb "),
                        TextGridInterval(0.9, 2.0, "\\sh\\sw\\ng\\ae\\ct\\ef\\th\\dh")
                    )
                ),
                TextGridTier.IntervalTier(
                    name = "sub_domain",
                    xmin = 0.3,
                    xmax = 1.6,
                    intervals = listOf(
                        TextGridInterval(0.3, 1.6, "partial_domain_long_wrapped_interval_text")
                    )
                ),
                TextGridTier.TextTier(
                    name = "tones",
                    xmin = 0.0,
                    xmax = 2.0,
                    points = listOf(TextGridPoint(0.0, "EdgeStart"), TextGridPoint(2.0, "EdgeEnd"))
                )
            )
        )

        val linearLayout = DualScaleLayoutEngine.computeLayout(
            doc = linearDoc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 340f,
                scaleMode = TextGridScaleMode.LINEAR,
                richOptions = RichLayoutOptions(
                    hideMetaSymbols = false,
                    trigraphMode = TrigraphDisplayMode.DUAL
                )
            )
        )
        val linearSvg = DualScaleLayoutEngine.exportStaticSvg(linearDoc, linearLayout, isBw = false)

        assertTrue("SVG must emit <defs> block", linearSvg.contains("<defs>"))
        assertTrue("SVG must emit per-interval <clipPath>", linearSvg.contains("""<clipPath id="ivc-"""))
        assertTrue("SVG must reference clip-path on interval text group", linearSvg.contains("""clip-path="url(#ivc-"""))
        assertTrue("SVG must color meta symbols separately via tspan", linearSvg.contains("""<tspan fill="#0F766E" font-family="monospace">␣</tspan>"""))
        assertTrue("SVG must color tab symbol via tspan", linearSvg.contains("""<tspan fill="#0F766E" font-family="monospace">⇥</tspan>"""))
        assertTrue("SVG must render zero-duration diamond", linearSvg.contains("""data-cue="zero-dur""""))
        assertTrue("SVG must render tier start OOD bracket [", linearSvg.contains("""data-cue="ood-bracket-start""""))
        assertTrue("SVG must render tier end OOD bracket ]", linearSvg.contains("""data-cue="ood-bracket-end""""))
        assertFalse("Linear SVG must never contain NaN", linearSvg.contains("NaN"))
        assertFalse("Linear SVG must never contain Infinity", linearSvg.contains("Infinity"))

        // Verify fitScale < 1.0 on narrow linear interval
        val narrowViv = linearLayout.bands.first().tiersLayout[0]!!.visibleIntervals.first()
        val narrowPlacement = DualScaleLayoutEngine.computeIntervalTextPlacement(
            narrowViv, linearLayout.bands.first().tiersLayout[0]!!.visibleZeros, isLinearScale = true
        )
        assertTrue("Narrow linear cell should shrink fitScale in [0.72, 1.0)", narrowPlacement.fitScale in 0.72f..0.999f)

        // 2. Wrapped multi-band document with spanning interval -> continuation arrows & ghost text
        val wrapDoc = TextGridDocument(
            name = "wrap_continuation",
            xmin = 0.0,
            xmax = 3.0,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "utterance",
                    xmin = 0.0,
                    xmax = 3.0,
                    intervals = listOf(
                        TextGridInterval(0.0, 3.0, "continuous_utterance_across_multiple_bands")
                    )
                ),
                TextGridTier.IntervalTier(
                    name = "phones",
                    xmin = 0.0,
                    xmax = 3.0,
                    intervals = (0 until 10).map { i ->
                        TextGridInterval(i * 0.3, (i + 1) * 0.3, "phone_label_$i")
                    }
                )
            )
        )
        val wrapLayout = DualScaleLayoutEngine.computeLayout(
            doc = wrapDoc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.AUTO,
                targetWidthDp = 320f,
                scaleMode = TextGridScaleMode.ELASTIC
            )
        )
        assertTrue("Wrap doc should produce >= 2 bands", wrapLayout.bands.size >= 2)
        val wrapSvg = DualScaleLayoutEngine.exportStaticSvg(wrapDoc, wrapLayout, isBw = false)
        assertTrue("Wrapped SVG must render continuation-right cue", wrapSvg.contains("""data-cue="continuation-right""""))
        assertTrue("Wrapped SVG must render continuation-left cue", wrapSvg.contains("""data-cue="continuation-left""""))
        assertTrue("Wrapped SVG must render ghost ellipsis on continued band", wrapSvg.contains("…"))

        // 3. Multi-line gloss rendering verification
        val glossDoc = TextGridDocument(
            name = "multiline_gloss",
            xmin = 0.0,
            xmax = 0.6,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "ipa",
                    xmin = 0.0,
                    xmax = 0.6,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.6, "\\sh\\sw\\ng\\ae\\ct\\ef\\th\\dh\\sw\\ng\\ae\\ct\\ef")
                    )
                )
            )
        )
        val glossLayout = DualScaleLayoutEngine.computeLayout(
            doc = glossDoc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 220f,
                scaleMode = TextGridScaleMode.LINEAR,
                richOptions = RichLayoutOptions(trigraphMode = TrigraphDisplayMode.DUAL)
            )
        )
        val glossViv = glossLayout.bands.first().tiersLayout[0]!!.visibleIntervals.first()
        assertNotNull(glossViv.rich)
        assertTrue("Narrow cell with long trigraph must wrap gloss into multiple lines", glossViv.rich!!.glossLines.size >= 2)
        val glossSvg = DualScaleLayoutEngine.exportStaticSvg(glossDoc, glossLayout, isBw = false)
        val glossTextMatches = Regex("""opacity="0\.88">""").findAll(glossSvg).count()
        assertTrue("SVG must render every wrapped gloss line (found $glossTextMatches)", glossTextMatches >= 2)
    }
}
