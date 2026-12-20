package com.example.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.example.audio.AlignedVowelCategory
import com.example.audio.CohortVowelCategoryStats
import com.example.audio.MultiSpeakerAlignedAnalysis
import com.example.audio.MultiSpeakerCohort
import com.example.audio.MultiSpeakerCohortMode
import com.example.audio.NormalizedVowelToken
import com.example.audio.SpeakerCorpusPhonologyReport
import com.example.audio.VowelConfidenceEllipse
import com.example.audio.VowelGlideType
import com.example.data.Word
import com.example.ui.theme.MyApplicationTheme
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class VowelSpaceRecompositionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun buildSyntheticTokens(count: Int): List<NormalizedVowelToken> {
        return List(count) { idx ->
            val isGlide = idx % 3 != 0
            val f1 = 280 + (idx * 37) % 560
            val f2 = 850 + (idx * 89) % 1650
            val z1 = ((f1 - 550f) / 180f).coerceIn(-2f, 2f)
            val z2 = ((f2 - 1600f) / 420f).coerceIn(-2f, 2f)
            val spkId = (idx % 3 + 1).toLong()
            val group = "g${idx % 6}"
            NormalizedVowelToken(
                word = Word(
                    id = idx.toLong() + 1L,
                    projectId = 1L,
                    text = "字$idx",
                    originalIndex = idx,
                    groupName = group
                ),
                speakerId = spkId,
                speakerName = "S$spkId",
                groupKey = group,
                groupLabel = "韵$group",
                displayLabel = "字$idx",
                vowelType = if (isGlide) VowelGlideType.DIPHTHONG else VowelGlideType.MONOPHTHONG,
                onsetF1Hz = f1 - 40,
                onsetF2Hz = f2 + 90,
                nucleusF1Hz = f1,
                nucleusF2Hz = f2,
                nucleusF3Hz = 2600,
                targetF1Hz = f1 + 55,
                targetF2Hz = f2 - 110,
                barkGlideSpan = if (isGlide) 1.4f else 0.2f,
                trajectorySummary = "summary",
                anchorsHz = if (isGlide) {
                    listOf(
                        (f1 - 40) to (f2 + 90),
                        (f1 - 10) to (f2 + 30),
                        (f1 + 20) to (f2 - 40),
                        (f1 + 55) to (f2 - 110)
                    )
                } else {
                    emptyList()
                },
                z1Onset = (z1 - 0.2f).coerceIn(-2.2f, 2.2f),
                z2Onset = (z2 + 0.25f).coerceIn(-2.2f, 2.2f),
                z1Nucleus = z1,
                z2Nucleus = z2,
                z1Target = (z1 + 0.25f).coerceIn(-2.2f, 2.2f),
                z2Target = (z2 - 0.3f).coerceIn(-2.2f, 2.2f),
                anchorsLobanov = emptyList()
            )
        }
    }

    private fun buildSingleSpeakerReport(tokenCount: Int = 40): SpeakerCorpusPhonologyReport {
        val tokens = buildSyntheticTokens(tokenCount)
        val ellipses = listOf(
            VowelConfidenceEllipse(
                groupKey = "g0",
                groupLabel = "韵g0",
                speakerId = 1L,
                speakerName = "林阿婆",
                representativeWord = "字0",
                sampleCount = 8,
                centerF1Hz = 520f,
                centerF2Hz = 1680f,
                centerBarkF1 = 5.2f,
                centerBarkF2 = 12.1f,
                semiMajorBark = 0.8f,
                semiMinorBark = 0.5f,
                angleRadBark = 0.3f,
                centerLobanovZ1 = 0.1f,
                centerLobanovZ2 = 0.2f,
                semiMajorLobanov = 0.6f,
                semiMinorLobanov = 0.4f,
                angleRadLobanov = 0.3f
            )
        )
        return SpeakerCorpusPhonologyReport(
            speakerId = 1L,
            speakerName = "林阿婆",
            analyzedCount = tokenCount,
            medianVoicedDurationMs = 320,
            calibratedPitchRangeHz = 120f to 260f,
            hasCustomWordGroups = true,
            mergedToneClusters = emptyList(),
            pureAcousticToneClusters = emptyList(),
            wordIdToCanonicalMember = emptyMap(),
            vowelTokens = tokens,
            vowelEllipses = ellipses,
            lobanovValid = true
        )
    }

    private fun buildMultiSpeakerAnalysis(tokenCount: Int = 60): MultiSpeakerAlignedAnalysis {
        val tokens = buildSyntheticTokens(tokenCount)
        val cohorts = (0..2).map { idx ->
            MultiSpeakerCohort(
                cohortId = "c$idx",
                label = "发音人${idx + 1}",
                metaSubtitle = "组${idx + 1}",
                speakerIds = setOf((idx + 1).toLong()),
                primarySpeakerId = (idx + 1).toLong(),
                colorIndex = idx,
                analyzedWordCount = tokenCount / 3,
                vowelTokenCount = tokenCount / 3,
                calibratedBySharedAnchors = true,
                vowelSpaceAreaZ2 = 4.2f,
                convexHullLobanov = listOf(-1.2f to -1.1f, 1.3f to -0.9f, 0.2f to 1.4f),
                convexHullBark = listOf(8.5f to 3.2f, 14.2f to 3.4f, 11.0f to 7.4f)
            )
        }
        val dummyEllipse = VowelConfidenceEllipse(
            groupKey = "g0",
            groupLabel = "韵g0",
            speakerId = 1L,
            speakerName = "发音人1",
            representativeWord = "字0",
            sampleCount = 10,
            centerF1Hz = 500f,
            centerF2Hz = 1600f,
            centerBarkF1 = 5.0f,
            centerBarkF2 = 11.8f,
            semiMajorBark = 0.7f,
            semiMinorBark = 0.4f,
            angleRadBark = 0.2f,
            centerLobanovZ1 = 0.0f,
            centerLobanovZ2 = 0.0f,
            semiMajorLobanov = 0.5f,
            semiMinorLobanov = 0.3f,
            angleRadLobanov = 0.2f
        )
        val categories = (0..3).map { g ->
            AlignedVowelCategory(
                groupKey = "g$g",
                groupLabel = "韵g$g",
                totalTokenCount = 10,
                maxCentroidShiftZ = 0.8f,
                hasGlideTypeSplit = false,
                cohortStats = cohorts.map { c ->
                    CohortVowelCategoryStats(
                        cohortId = c.cohortId,
                        cohortLabel = c.label,
                        colorIndex = c.colorIndex,
                        sampleCount = 5,
                        dominantVowelType = VowelGlideType.MONOPHTHONG,
                        meanF1Hz = 450f + g * 40f,
                        meanF2Hz = 1500f + c.colorIndex * 80f,
                        meanBarkGlide = 0.3f,
                        centerZ1 = -0.5f + g * 0.3f,
                        centerZ2 = -0.4f + c.colorIndex * 0.3f,
                        onsetZ1 = -0.5f,
                        onsetZ2 = -0.4f,
                        targetZ1 = -0.4f,
                        targetZ2 = -0.3f,
                        ellipse = dummyEllipse
                    )
                },
                shiftVectors = emptyList()
            )
        }
        return MultiSpeakerAlignedAnalysis(
            cohortMode = MultiSpeakerCohortMode.INDIVIDUAL,
            onlySharedVocabulary = false,
            availableSpeakerGroups = emptyList(),
            availableGenders = emptyList(),
            cohorts = cohorts,
            sharedWordIds = emptySet(),
            strictAllSpeakerSharedCount = 0,
            pairwiseComparableWordCount = 0,
            calibratedSpeakerCount = 3,
            calibrationNote = "",
            calibratedTokens = tokens,
            tokenCohortMap = mapOf(1L to "c0", 2L to "c1", 3L to "c2"),
            toneAlignmentByWordGroup = false,
            speakerToneInventories = emptyList(),
            alignedToneCategories = emptyList(),
            alignedVowelCategories = categories,
            wordComparisons = emptyList(),
            topDivergentWords = emptyList(),
            toneConsistencyPercent = 90
        )
    }

    @Test
    fun enhancedMacroVowelSpaceCardHasZeroOuterRecompositionsAcross20PanAndZoomUpdates() {
        val report = buildSingleSpeakerReport()
        val zoomState = mutableFloatStateOf(1f)
        val panState = mutableStateOf(Offset.Zero)
        var outerRecompositionCount = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                EnhancedMacroVowelSpaceCard(
                    projectId = 1L,
                    report = report,
                    playingWordId = null,
                    onPlayWord = {},
                    zoomScaleState = zoomState,
                    panOffsetState = panState,
                    onOuterBodyRecompose = { outerRecompositionCount++ }
                )
            }
        }

        composeTestRule.waitForIdle()
        val baselineCount = outerRecompositionCount
        assertEquals("Initial composition should run once", 1, baselineCount)

        // Drive 20 continuous pan + zoom gesture updates
        for (step in 1..20) {
            composeTestRule.runOnIdle {
                zoomState.value = 1f + step * 0.12f
                panState.value = Offset(step * 4.5f, -step * 3.2f)
            }
            composeTestRule.waitForIdle()
        }

        assertEquals(
            "EnhancedMacroVowelSpaceCard outer card body must record zero extra recompositions across 20 pan/zoom updates",
            baselineCount,
            outerRecompositionCount
        )
        // Quantized child zoom badge still updated to 3.4x 复位 (1 + 20 * 0.12 = 3.4)
        composeTestRule.onNodeWithText("3.4x 复位").assertIsDisplayed()
    }

    @Test
    fun multiSpeakerVowelWorkbenchCardHasZeroOuterRecompositionsAcross20PanAndZoomUpdates() {
        val aligned = buildMultiSpeakerAnalysis()
        val zoomState = mutableFloatStateOf(1f)
        val panState = mutableStateOf(Offset.Zero)
        var outerRecompositionCount = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                MultiSpeakerVowelWorkbenchCard(
                    projectId = 1L,
                    aligned = aligned,
                    focusedWordId = null,
                    onFocusWordChange = {},
                    focusedGroupKey = null,
                    onFocusGroupKeyChange = {},
                    playingWordId = null,
                    sequentialPlayingWordId = null,
                    onPlayRealization = {},
                    onSequentialPlayWord = {},
                    zoomScaleState = zoomState,
                    panOffsetState = panState,
                    onOuterBodyRecompose = { outerRecompositionCount++ }
                )
            }
        }

        composeTestRule.waitForIdle()
        val baselineCount = outerRecompositionCount
        assertEquals("Initial composition should run once", 1, baselineCount)

        // Drive 20 continuous pan + zoom gesture updates (crossing 1.55x LOD threshold)
        for (step in 1..20) {
            composeTestRule.runOnIdle {
                zoomState.value = 1f + step * 0.11f
                panState.value = Offset(-step * 5.0f, step * 3.5f)
            }
            composeTestRule.waitForIdle()
        }

        assertEquals(
            "MultiSpeakerVowelWorkbenchCard outer card body must record zero extra recompositions across 20 pan/zoom updates",
            baselineCount,
            outerRecompositionCount
        )
        // Quantized child zoom badge still updated to 3.2x (1 + 20 * 0.11 = 3.2)
        composeTestRule.onNodeWithText("3.2x").assertIsDisplayed()
    }

    @Test
    fun renderMacroVowelSpaceCardAtZoom2_5xForVisualVerification() {
        RuntimeEnvironment.setQualifiers("w480dp-h720dp-mdpi")
        val report = buildSingleSpeakerReport(tokenCount = 48)
        val zoomState = mutableFloatStateOf(2.5f)
        val panState = mutableStateOf(Offset(18f, -12f))

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(Modifier.fillMaxWidth().padding(12.dp)) {
                    EnhancedMacroVowelSpaceCard(
                        projectId = 1L,
                        report = report,
                        playingWordId = null,
                        onPlayWord = {},
                        zoomScaleState = zoomState,
                        panOffsetState = panState
                    )
                }
            }
        }
        composeTestRule.waitForIdle()
        val node = composeTestRule.onNodeWithTag("macro_vowel_space_card")
        node.assertIsDisplayed()
        if (System.getProperty("roborazzi.test.record") == "true") {
            node.captureRoboImage("build/outputs/roborazzi/vowel_macro_card_zoom25.png")
        }
    }

    @Test
    fun renderMultiSpeakerVowelWorkbenchCardAtZoom2_5xForVisualVerification() {
        RuntimeEnvironment.setQualifiers("w480dp-h760dp-mdpi")
        val aligned = buildMultiSpeakerAnalysis(tokenCount = 60)
        val zoomState = mutableFloatStateOf(2.5f)
        val panState = mutableStateOf(Offset(-15f, 10f))

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(Modifier.fillMaxWidth().padding(12.dp)) {
                    MultiSpeakerVowelWorkbenchCard(
                        projectId = 1L,
                        aligned = aligned,
                        focusedWordId = null,
                        onFocusWordChange = {},
                        focusedGroupKey = null,
                        onFocusGroupKeyChange = {},
                        playingWordId = null,
                        sequentialPlayingWordId = null,
                        onPlayRealization = {},
                        onSequentialPlayWord = {},
                        zoomScaleState = zoomState,
                        panOffsetState = panState
                    )
                }
            }
        }
        composeTestRule.waitForIdle()
        val node = composeTestRule.onNodeWithTag("multi_speaker_lobanov_card")
        node.assertIsDisplayed()
        if (System.getProperty("roborazzi.test.record") == "true") {
            node.captureRoboImage("build/outputs/roborazzi/vowel_multispeaker_card_zoom25.png")
        }
    }
}
