package com.example.textgrid

import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.example.textgrid.codec.TextGridCodec
import com.example.textgrid.model.SourceHighlightState
import com.example.textgrid.model.SourceSpanMap
import com.example.textgrid.model.TextGridDocument
import com.example.textgrid.model.TextGridFormatVariant
import com.example.textgrid.model.TextGridInterval
import com.example.textgrid.model.TextGridScoreTheme
import com.example.textgrid.model.TextGridSelection
import com.example.textgrid.model.TextGridTier
import com.example.textgrid.ui.TextGridScorePalette
import com.example.textgrid.ui.TextGridSourceViewer
import com.example.textgrid.ui.TextGridThemePaletteResolver
import com.example.textgrid.ui.rememberSourceHighlightState
import com.example.ui.theme.LocalPhonAcqExtendedColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TextGridSourceViewerRecompositionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun buildSampleDoc(): TextGridDocument {
        return TextGridDocument(
            name = "recomp_test",
            xmin = 0.0,
            xmax = 1.5,
            tiers = listOf(
                TextGridTier.IntervalTier(
                    name = "words",
                    xmin = 0.0,
                    xmax = 1.5,
                    intervals = listOf(
                        TextGridInterval(0.0, 0.5, "alpha"),
                        TextGridInterval(0.5, 1.0, "beta"),
                        TextGridInterval(1.0, 1.5, "gamma")
                    )
                )
            )
        )
    }

    @Composable
    private fun SourceViewerHost(
        sourceText: String,
        spanMap: SourceSpanMap,
        doc: TextGridDocument,
        selection: TextGridSelection?,
        playheadTimeProvider: () -> Double?,
        palette: TextGridScorePalette,
        onRecompose: (SourceHighlightState) -> Unit
    ) {
        val highlightState by rememberSourceHighlightState(
            spanMap = spanMap,
            doc = doc,
            selection = selection,
            playheadTimeProvider = playheadTimeProvider
        )
        SideEffect {
            onRecompose(highlightState)
        }
        TextGridSourceViewer(
            sourceText = sourceText,
            palette = palette,
            highlightState = highlightState
        )
    }

    @Test
    fun intraInterval30msPlayheadTicksCauseZeroExtraRecompositions() {
        val doc = buildSampleDoc()
        val (sourceText, spanMap) = TextGridCodec.serializeWithSpanMap(doc, TextGridFormatVariant.LONG_TEXT)
        var playheadSec by mutableStateOf<Double?>(0.03)
        var recompositionCount = 0
        var lastHighlightState: SourceHighlightState = SourceHighlightState.EMPTY

        composeTestRule.setContent {
            val palette = TextGridThemePaletteResolver.resolve(
                theme = TextGridScoreTheme.WARM_PAPER,
                colorScheme = lightColorScheme(),
                extended = LocalPhonAcqExtendedColors.current
            )
            SourceViewerHost(
                sourceText = sourceText,
                spanMap = spanMap,
                doc = doc,
                selection = null,
                playheadTimeProvider = { playheadSec },
                palette = palette,
                onRecompose = { state ->
                    recompositionCount++
                    lastHighlightState = state
                }
            )
        }

        composeTestRule.waitForIdle()
        assertEquals(1, recompositionCount)
        val interval0State = spanMap.highlightStateFor(0.03, null, doc)
        assertEquals(interval0State, lastHighlightState)

        // Advance playhead across multiple 30 ms ticks within interval [0.0, 0.5)
        for (tickSec in listOf(0.06, 0.09, 0.12, 0.15, 0.18, 0.21, 0.48)) {
            composeTestRule.runOnIdle { playheadSec = tickSec }
            composeTestRule.waitForIdle()
        }
        assertEquals(
            "Intra-interval 30 ms ticks must not trigger extra recompositions",
            1,
            recompositionCount
        )
        assertEquals(interval0State, lastHighlightState)

        // Crossing into interval [0.5, 1.0) must trigger exactly one recomposition
        composeTestRule.runOnIdle { playheadSec = 0.51 }
        composeTestRule.waitForIdle()
        assertEquals(2, recompositionCount)
        val interval1State = spanMap.highlightStateFor(0.51, null, doc)
        assertNotEquals(interval0State, interval1State)
        assertEquals(interval1State, lastHighlightState)

        // Subsequent 30 ms ticks inside interval [0.5, 1.0) must again cause zero extra recompositions
        for (tickSec in listOf(0.54, 0.57, 0.60, 0.96)) {
            composeTestRule.runOnIdle { playheadSec = tickSec }
            composeTestRule.waitForIdle()
        }
        assertEquals(
            "Intra-interval ticks in second interval must not trigger extra recompositions",
            2,
            recompositionCount
        )
    }

    @Test
    fun nonFinitePlayheadAndPausedSelectionOrSpanMapChangesUpdateImmediately() {
        val doc = buildSampleDoc()
        val (longText, longSpanMap) = TextGridCodec.serializeWithSpanMap(doc, TextGridFormatVariant.LONG_TEXT)
        val (shortText, shortSpanMap) = TextGridCodec.serializeWithSpanMap(doc, TextGridFormatVariant.SHORT_TEXT)

        var playheadSec by mutableStateOf<Double?>(null)
        var selection by mutableStateOf<TextGridSelection?>(TextGridSelection.Interval(0, 0))
        var sourcePair by mutableStateOf(longText to longSpanMap)
        var recompositionCount = 0
        var lastHighlightState: SourceHighlightState = SourceHighlightState.EMPTY

        composeTestRule.setContent {
            val palette = TextGridThemePaletteResolver.resolve(
                theme = TextGridScoreTheme.WARM_PAPER,
                colorScheme = lightColorScheme(),
                extended = LocalPhonAcqExtendedColors.current
            )
            SourceViewerHost(
                sourceText = sourcePair.first,
                spanMap = sourcePair.second,
                doc = doc,
                selection = selection,
                playheadTimeProvider = { playheadSec },
                palette = palette,
                onRecompose = { state ->
                    recompositionCount++
                    lastHighlightState = state
                }
            )
        }

        composeTestRule.waitForIdle()
        assertEquals(1, recompositionCount)
        val expectedSel0 = longSpanMap.highlightStateFor(null, selection, doc)
        assertEquals(expectedSel0, lastHighlightState)

        // Non-finite playhead values should keep selection highlights unchanged with zero recompositions
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, null)) {
            composeTestRule.runOnIdle { playheadSec = bad }
            composeTestRule.waitForIdle()
        }
        assertEquals(1, recompositionCount)
        assertEquals(expectedSel0, lastHighlightState)

        // Changing selection while paused must update highlights immediately
        val nextSel = TextGridSelection.Interval(0, 2)
        composeTestRule.runOnIdle { selection = nextSel }
        composeTestRule.waitForIdle()
        assertEquals(2, recompositionCount)
        assertEquals(longSpanMap.highlightStateFor(null, nextSel, doc), lastHighlightState)

        // Switching format variant (new spanMap) while paused must update highlights immediately
        composeTestRule.runOnIdle { sourcePair = shortText to shortSpanMap }
        composeTestRule.waitForIdle()
        assertEquals(3, recompositionCount)
        assertEquals(shortSpanMap.highlightStateFor(null, nextSel, doc), lastHighlightState)
    }
}
