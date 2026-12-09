package com.example.textgrid

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.example.textgrid.layout.DualScaleLayoutEngine
import com.example.textgrid.layout.DualScaleLayoutOptions
import com.example.textgrid.layout.HeuristicTextWidthMeasurer
import com.example.textgrid.layout.RichLayoutOptions
import com.example.textgrid.layout.RichTextLayout
import com.example.textgrid.layout.RichToken
import com.example.textgrid.layout.RichTokenKind
import com.example.textgrid.layout.ScoreFontRole
import com.example.textgrid.layout.TextGridRichText
import com.example.textgrid.layout.TextWidthMeasurer
import com.example.textgrid.layout.TrigraphDisplayMode
import com.example.textgrid.model.TextGridDocument
import com.example.textgrid.model.TextGridInterval
import com.example.textgrid.model.TextGridScoreTheme
import com.example.textgrid.model.TextGridTier
import com.example.textgrid.model.TextGridWrapMode
import com.example.textgrid.ui.TextGridThemePaletteResolver
import com.example.ui.theme.PhonAcqThemePalette
import com.example.ui.theme.buildPhonAcqColorScheme
import com.example.ui.theme.buildPhonAcqExtendedColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class TextGridRichTextAndPaletteTest {

    private fun contrastRatio(fg: Color, bg: Color): Float {
        val l1 = fg.luminance()
        val l2 = bg.luminance()
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    @Test
    fun measureTokensWidth_coalescesAdjacentTextRunsToAvoidKerningDriftWrap() {
        // Simulate a shaper/kerning measurer where "alpha beta" (10 chars) measures 50f as one run,
        // while individual tokens "alpha" (30f) + " " (5f) + "beta" (24f) sum to 59f.
        val kerningMeasurer = TextWidthMeasurer { text, _, _ ->
            when (text) {
                "alpha beta" -> 50f
                "alpha " -> 34f
                "alpha" -> 30f
                " " -> 5f
                "beta" -> 24f
                else -> text.length * 6f
            }
        }

        val tokens = listOf(
            RichToken(RichTokenKind.TEXT, "alpha"),
            RichToken(RichTokenKind.TEXT, " "),
            RichToken(RichTokenKind.TEXT, "beta")
        )
        val coalescedW = TextGridRichText.measureTokensWidthPx(
            tokens = tokens,
            role = ScoreFontRole.INTERVAL_TEXT,
            fontScale = 1f,
            measurer = kerningMeasurer
        )
        assertEquals(50f * 1.04f, coalescedW, 0.01f)

        // maxWidth = 56f: whole-string width (52f) + spaceUpgradeExtra (3.3f) = 55.3f (<= 56f),
        // whereas per-token sum alone is 61.36f (> 56f).
        // Coalesced measurement must keep "alpha beta" on a single line.
        val layout = TextGridRichText.layoutRichText(
            str = "alpha beta",
            maxWidthPx = 56f,
            role = ScoreFontRole.INTERVAL_TEXT,
            measurer = kerningMeasurer,
            isEditMode = true
        )
        assertEquals(1, layout.lines.size)
        assertEquals(50f * 1.04f, layout.lines[0].width, 0.01f)

        // Non-text tokens break coalescing cleanly
        val mixedTokens = listOf(
            RichToken(RichTokenKind.TEXT, "alpha"),
            RichToken(RichTokenKind.TAB, "⇥"),
            RichToken(RichTokenKind.TEXT, "beta")
        )
        val mixedW = TextGridRichText.measureTokensWidthPx(
            tokens = mixedTokens,
            role = ScoreFontRole.INTERVAL_TEXT,
            fontScale = 1f,
            measurer = kerningMeasurer
        )
        val expectedMixed = 30f * 1.04f + (6f + 2.5f) + 24f * 1.04f
        assertEquals(expectedMixed, mixedW, 0.01f)
    }

    @Test
    fun splitTextAtoms_protectsPraatTrigraphsFromTearingAcrossWrappedLines() {
        val raw = "\\sh\\ng\\ae\\sw"
        val protectedAtoms = TextGridRichText.splitTextAtoms(raw, preservePraatTrigraphs = true)
        assertEquals(listOf("\\sh", "\\ng", "\\ae", "\\sw"), protectedAtoms)

        val unprotectedAtoms = TextGridRichText.splitTextAtoms(raw, preservePraatTrigraphs = false)
        assertEquals(raw.length, unprotectedAtoms.size)

        // Unknown backslash escape is not protected as a trigraph
        val mixed = "a\\zz\\shb"
        assertEquals(
            listOf("a", "\\", "z", "z", "\\sh", "b"),
            TextGridRichText.splitTextAtoms(mixed, preservePraatTrigraphs = true)
        )

        // Narrow wrapping in RAW_ONLY mode must never split a \xx trigraph across lines
        val fixedCharMeasurer = TextWidthMeasurer { text, _, _ -> text.length * 7f }
        val wrappedRaw = TextGridRichText.layoutRichText(
            str = raw,
            maxWidthPx = 46f,
            role = ScoreFontRole.INTERVAL_TEXT,
            measurer = fixedCharMeasurer,
            isEditMode = true,
            options = RichLayoutOptions(
                hideMetaSymbols = true,
                trigraphMode = TrigraphDisplayMode.RAW_ONLY
            )
        )
        assertTrue("Expected multi-line wrap for narrow width", wrappedRaw.lines.size >= 2)
        val validTrigraphSet = setOf("\\sh", "\\ng", "\\ae", "\\sw")
        for (line in wrappedRaw.lines) {
            val lineStr = line.tokens.joinToString("") { it.str }
            assertFalse("Line '$lineStr' must not end with dangling backslash", lineStr.endsWith("\\"))
            var idx = 0
            while (idx < lineStr.length) {
                assertTrue(
                    "Line '$lineStr' has torn trigraph at index $idx",
                    idx + 3 <= lineStr.length && lineStr.substring(idx, idx + 3) in validTrigraphSet
                )
                idx += 3
            }
        }
        assertEquals(raw, wrappedRaw.lines.joinToString("") { l -> l.tokens.joinToString("") { it.str } })
    }

    @Test
    fun multiLineGloss_wrapsRespectsMaxLinesProtectsTrigraphsAndUpdatesTotalHeight() {
        val longRaw = "\\sh\\ng \\ae\\sw \\dh\\th \\zh\\rt \\ao\\ss \\be\\ga"
        val narrowWidth = 48f // < 56 -> maxGlossLines = 2
        val richNarrow = TextGridRichText.layoutRichText(
            str = longRaw,
            maxWidthPx = narrowWidth,
            role = ScoreFontRole.INTERVAL_TEXT,
            measurer = HeuristicTextWidthMeasurer,
            isEditMode = false,
            options = RichLayoutOptions(trigraphMode = TrigraphDisplayMode.DUAL)
        )

        assertTrue(richNarrow.glossIsRaw)
        assertNotNull(richNarrow.gloss)
        assertEquals(2, richNarrow.glossLines.size)
        assertTrue(
            "Truncated final gloss line should end with ellipsis",
            richNarrow.glossLines.last().endsWith("…")
        )
        assertEquals(14f, richNarrow.glossLineHeight, 0.01f)
        assertEquals(2f, richNarrow.glossGap, 0.01f)
        assertEquals(
            richNarrow.glossLines.size * richNarrow.glossLineHeight + richNarrow.glossGap,
            richNarrow.glossHeight,
            0.01f
        )
        assertEquals(
            richNarrow.lines.size * richNarrow.lineHeight + richNarrow.glossHeight,
            richNarrow.height,
            0.01f
        )

        // Ensure no torn Praat trigraph before the ellipsis in raw gloss lines
        for (gl in richNarrow.glossLines) {
            val withoutEllipsis = gl.removeSuffix("…")
            assertFalse("Gloss line '$gl' must not end with dangling backslash", withoutEllipsis.endsWith("\\"))
            assertFalse("Gloss line '$gl' must not have single-char backslash fragment", Regex("\\\\[^\\\\]$").containsMatchIn(withoutEllipsis))
        }

        // Medium width >= 56 allows up to 3 gloss lines
        val mediumWidth = 72f
        val richMedium = TextGridRichText.layoutRichText(
            str = longRaw,
            maxWidthPx = mediumWidth,
            role = ScoreFontRole.INTERVAL_TEXT,
            measurer = HeuristicTextWidthMeasurer,
            isEditMode = false,
            options = RichLayoutOptions(trigraphMode = TrigraphDisplayMode.DUAL)
        )
        assertTrue("Expected up to 3 gloss lines at width=72", richMedium.glossLines.size in 2..3)
        assertEquals(
            richMedium.lines.size * richMedium.lineHeight +
                richMedium.glossLines.size * richMedium.glossLineHeight +
                richMedium.glossGap,
            richMedium.height,
            0.01f
        )

        // Backward-compatible RichTextLayout construction with 7 args still compiles and works
        val legacyLayout = RichTextLayout(
            lines = emptyList(),
            width = 10f,
            height = 17f,
            lineHeight = 17f,
            gloss = null,
            glossHeight = 0f,
            glossIsRaw = false
        )
        assertTrue(legacyLayout.glossLines.isEmpty())

        // Verify DualScaleLayoutEngine accounts for multi-line gloss height so cells do not overflow
        val doc = TextGridDocument(
            name = "multiline_gloss",
            xmin = 0.0,
            xmax = 1.0,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "phones",
                    xmin = 0.0,
                    xmax = 1.0,
                    intervals = listOf(TextGridInterval(0.0, 1.0, longRaw))
                )
            )
        )
        val scoreLayout = DualScaleLayoutEngine.computeLayout(
            doc = doc,
            options = DualScaleLayoutOptions(
                wrapMode = TextGridWrapMode.SINGLE,
                targetWidthDp = 160f,
                richOptions = RichLayoutOptions(trigraphMode = TrigraphDisplayMode.DUAL)
            )
        )
        val firstTier = scoreLayout.bands.first().tiersLayout.values.first()
        val viv = firstTier.visibleIntervals.first()
        val laneH = firstTier.laneHeights.first()
        val vivRich = viv.rich
        assertNotNull(vivRich)
        assertTrue("Lane height ($laneH) must contain multi-line rich height (${vivRich!!.height})", laneH >= vivRich.height)
    }

    @Test
    fun warmAndBwPalettes_deepenSecondaryTextAndTickContrast() {
        val lightScheme = buildPhonAcqColorScheme(PhonAcqThemePalette.STUDIO_BLUE, darkTheme = false)
        val lightExt = buildPhonAcqExtendedColors(darkTheme = false)
        val warm = TextGridThemePaletteResolver.resolve(TextGridScoreTheme.WARM_PAPER, lightScheme, lightExt)
        val bw = TextGridThemePaletteResolver.resolve(TextGridScoreTheme.ACADEMIC_BW, lightScheme, lightExt)

        // Exact deepened TGrid hexes for WARM_PALETTE & BW_PALETTE
        assertEquals(Color(0xFF141413), warm.ink)
        assertEquals(Color(0xFF54514A), warm.muted)
        assertEquals(Color(0xFF5E5B53), warm.faint)
        assertEquals(Color(0xFF5C5951), warm.faintTick)

        assertEquals(Color(0xFF000000), bw.ink)
        assertEquals(Color(0xFF3B3B3B), bw.muted)
        assertEquals(Color(0xFF525252), bw.faint)
        assertEquals(Color(0xFF545454), bw.faintTick)

        // WCAG AA (>= 4.5:1) contrast checks on light surfaces
        assertTrue("WARM muted contrast >= 4.5", contrastRatio(warm.muted, warm.gutterBg) >= 4.5f)
        assertTrue("WARM faint contrast >= 4.5", contrastRatio(warm.faint, warm.gutterBg) >= 4.5f)
        assertTrue("WARM faintTick contrast >= 4.5", contrastRatio(warm.faintTick, warm.surfaceBg) >= 4.5f)

        assertTrue("BW muted contrast >= 7.0", contrastRatio(bw.muted, bw.gutterBg) >= 7.0f)
        assertTrue("BW faint contrast >= 7.0", contrastRatio(bw.faint, bw.gutterBg) >= 7.0f)
        assertTrue("BW faintTick contrast >= 7.0", contrastRatio(bw.faintTick, bw.surfaceBg) >= 7.0f)

        // FOLLOW_APP light & dark contrast checks
        val followLight = TextGridThemePaletteResolver.resolve(TextGridScoreTheme.FOLLOW_APP, lightScheme, lightExt)
        assertFalse(followLight.isDark)
        assertTrue("FOLLOW_APP light muted contrast >= 4.5", contrastRatio(followLight.muted, followLight.gutterBg) >= 4.5f)
        assertTrue("FOLLOW_APP light faint contrast >= 4.5", contrastRatio(followLight.faint, followLight.gutterBg) >= 4.5f)
        assertTrue("FOLLOW_APP light faintTick contrast >= 4.5", contrastRatio(followLight.faintTick, followLight.surfaceBg) >= 4.5f)

        val darkScheme = buildPhonAcqColorScheme(PhonAcqThemePalette.STUDIO_BLUE, darkTheme = true)
        val darkExt = buildPhonAcqExtendedColors(darkTheme = true)
        val followDark = TextGridThemePaletteResolver.resolve(TextGridScoreTheme.FOLLOW_APP, darkScheme, darkExt)
        assertTrue(followDark.isDark)
        assertTrue("FOLLOW_APP dark muted contrast >= 4.5", contrastRatio(followDark.muted, followDark.surfaceBg) >= 4.5f)
        assertTrue("FOLLOW_APP dark faint contrast >= 4.5", contrastRatio(followDark.faint, followDark.surfaceBg) >= 4.5f)
        assertTrue("FOLLOW_APP dark faintTick contrast >= 4.5", contrastRatio(followDark.faintTick, followDark.surfaceBg) >= 4.5f)
    }

    @Test
    fun tgBug08_graphemesAndPraatCombiningAtomsNeverTearAndEmptyLinesPreservedWhenMetaHidden() {
        // 1. Non-normalized IPA affricate (tie bar before combining diacritic)
        assertEquals(listOf("t\u0361\u0325s"), TextGridRichText.splitGraphemes("t\u0361\u0325s"))
        assertEquals(listOf("t\u0361\u0325s", "a"), TextGridRichText.splitGraphemes("t\u0361\u0325sa"))
        assertEquals(listOf("k\u035C\u032Ap"), TextGridRichText.splitGraphemes("k\u035C\u032Ap"))

        // 2. ZWJ Emoji, skin-tone modifier, variation selector, regional indicator pairs
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        assertEquals(listOf(family), TextGridRichText.splitGraphemes(family))
        assertEquals(listOf("\uD83D\uDC4D\uD83C\uDFFD"), TextGridRichText.splitGraphemes("\uD83D\uDC4D\uD83C\uDFFD"))
        assertEquals(listOf("\u2764\uFE0F"), TextGridRichText.splitGraphemes("\u2764\uFE0F"))
        assertEquals(
            listOf("\uD83C\uDDFA\uD83C\uDDF8", "\uD83C\uDDE8\uD83C\uDDF3"),
            TextGridRichText.splitGraphemes("\uD83C\uDDFA\uD83C\uDDF8\uD83C\uDDE8\uD83C\uDDF3")
        )

        // 3. Praat combining-mark trigraphs & Unicode combining marks on trigraphs & \li/\LI tie bars
        assertEquals(listOf("a\\~^"), TextGridRichText.splitTextAtoms("a\\~^", preservePraatTrigraphs = true))
        assertEquals(listOf("\\sw\u0303"), TextGridRichText.splitTextAtoms("\\sw\u0303", preservePraatTrigraphs = true))
        assertEquals(listOf("t\\li\\0vs"), TextGridRichText.splitTextAtoms("t\\li\\0vs", preservePraatTrigraphs = true))
        assertEquals(listOf("t\u0361\\sh"), TextGridRichText.splitTextAtoms("t\u0361\\sh", preservePraatTrigraphs = true))

        // Narrow wrapping must not split any of these atomic clusters across lines
        val fixedCharMeasurer = TextWidthMeasurer { text, _, _ -> text.length * 7f }
        val narrowCombo = "t\u0361\u0325s" + family + "a\\~^" + "\\sw\u0303"
        val wrapped = TextGridRichText.layoutRichText(
            str = narrowCombo,
            maxWidthPx = 20f,
            role = ScoreFontRole.INTERVAL_TEXT,
            measurer = fixedCharMeasurer,
            isEditMode = true,
            options = RichLayoutOptions(hideMetaSymbols = true, trigraphMode = TrigraphDisplayMode.RAW_ONLY)
        )
        val wrappedLines = wrapped.lines.map { l -> l.tokens.joinToString("") { it.str } }
        assertTrue("Non-normalized IPA affricate must not be torn: $wrappedLines", wrappedLines.any { it.contains("t\u0361\u0325s") })
        assertTrue("ZWJ family emoji must not be torn: $wrappedLines", wrappedLines.any { it.contains(family) })
        assertTrue("Praat combining trigraph a\\~^ must not be torn: $wrappedLines", wrappedLines.any { it.contains("a\\~^") })
        assertTrue("Praat trigraph + combining mark \\sw\u0303 must not be torn: $wrappedLines", wrappedLines.any { it.contains("\\sw\u0303") })

        // 4. Empty lines in multiline text are preserved when hideMetaSymbols == true and maxWidthPx > 0
        val multilineHidden = TextGridRichText.layoutRichText(
            str = "line1\n\nline3",
            maxWidthPx = 120f,
            role = ScoreFontRole.INTERVAL_TEXT,
            measurer = HeuristicTextWidthMeasurer,
            isEditMode = false,
            options = RichLayoutOptions(hideMetaSymbols = true)
        )
        assertEquals(3, multilineHidden.lines.size)
        assertTrue(multilineHidden.lines[1].tokens.isEmpty())
        assertEquals(0f, multilineHidden.lines[1].width, 0.001f)
    }
}
