package com.example

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import com.example.ui.screens.LiveDbBadge
import com.example.ui.screens.RecordingElapsedStatusPill
import com.example.ui.screens.RecordingStatusAndTimerText
import com.example.ui.screens.SilenceDelayBadge
import com.example.ui.screens.TestRecordElapsedText
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.TabularNumericSpanStyle
import com.example.ui.theme.buildTabularNumericText
import com.example.ui.theme.tabularMonospace
import com.example.ui.theme.tabularNumbers
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class TabularNumeralWidthStabilityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Composable
    private fun WithFontScale(
        fontScale: Float,
        content: @Composable () -> Unit
    ) {
        val baseDensity = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density = baseDensity.density, fontScale = fontScale)
        ) {
            MyApplicationTheme {
                Box(modifier = Modifier.width(420.dp)) {
                    content()
                }
            }
        }
    }

    private fun assertDpEqual(expected: Dp, actual: Dp, label: String) {
        assertEquals(label, expected.value, actual.value, 0.5f)
    }

    @Test
    fun tabularTypographyHelpers_applyTnumAndMonospaceSpans() {
        val base = TextStyle(fontSize = 12.sp)
        assertEquals("tnum", base.tabularNumbers().fontFeatureSettings)
        assertEquals("tnum", base.tabularMonospace().fontFeatureSettings)
        assertEquals(FontFamily.Monospace, base.tabularMonospace().fontFamily)

        val annotated = buildTabularNumericText("正在试录... {sec} / 5.0 秒", "sec" to "1.2")
        assertEquals("正在试录... 1.2 / 5.0 秒", annotated.text)
        assertEquals(1, annotated.spanStyles.size)
        val span = annotated.spanStyles.single()
        assertEquals(TabularNumericSpanStyle, span.item)
        assertEquals("1.2", annotated.text.substring(span.start, span.end))
    }

    @Test
    fun recordingStatusAndTimerText_constantWidthAcrossDigits_at1_0x() {
        verifyRecordingTimerWidth(fontScale = 1.0f)
    }

    @Test
    fun recordingStatusAndTimerText_constantWidthAcrossDigits_at1_3x() {
        verifyRecordingTimerWidth(fontScale = 1.3f)
    }

    private fun verifyRecordingTimerWidth(fontScale: Float) {
        var elapsedMs by mutableLongStateOf(71_100L) // 01:11.1 (narrow digits)

        composeTestRule.setContent {
            WithFontScale(fontScale) {
                RecordingStatusAndTimerText(
                    isRecording = true,
                    wordIsRecorded = false,
                    wordDurationMs = 0L,
                    isPushToTalk = false,
                    timerTextColor = Color.Red,
                    elapsedMsProvider = { elapsedMs },
                    modifier = Modifier.testTag("recording_timer")
                )
            }
        }

        val narrowWidth = composeTestRule.onNodeWithTag("recording_timer").getUnclippedBoundsInRoot().width
        assertTrue("Timer width should be positive", narrowWidth > 0.dp)

        elapsedMs = 528_800L // 08:48.8 (wide digits)
        composeTestRule.waitForIdle()
        val wideWidth = composeTestRule.onNodeWithTag("recording_timer").getUnclippedBoundsInRoot().width
        assertDpEqual(narrowWidth, wideWidth, "RecordingStatusAndTimerText width at fontScale=$fontScale (01:11.1 vs 08:48.8)")

        elapsedMs = 0L // 00:00.0
        composeTestRule.waitForIdle()
        val zeroWidth = composeTestRule.onNodeWithTag("recording_timer").getUnclippedBoundsInRoot().width
        assertDpEqual(narrowWidth, zeroWidth, "RecordingStatusAndTimerText width at fontScale=$fontScale (01:11.1 vs 00:00.0)")
    }

    @Test
    fun testRecordElapsedText_constantWidthAcrossDigits_at1_0x() {
        verifyTestRecordElapsedWidth(fontScale = 1.0f)
    }

    @Test
    fun testRecordElapsedText_constantWidthAcrossDigits_at1_3x() {
        verifyTestRecordElapsedWidth(fontScale = 1.3f)
    }

    private fun verifyTestRecordElapsedWidth(fontScale: Float) {
        var elapsedSec by mutableFloatStateOf(1.1f)

        composeTestRule.setContent {
            WithFontScale(fontScale) {
                TestRecordElapsedText(
                    elapsedSecProvider = { elapsedSec },
                    color = Color.Red,
                    modifier = Modifier.testTag("test_record_elapsed")
                )
            }
        }

        val narrowWidth = composeTestRule.onNodeWithTag("test_record_elapsed").getUnclippedBoundsInRoot().width
        assertTrue("TestRecordElapsedText width should be positive", narrowWidth > 0.dp)

        elapsedSec = 4.8f
        composeTestRule.waitForIdle()
        val wideWidth = composeTestRule.onNodeWithTag("test_record_elapsed").getUnclippedBoundsInRoot().width
        assertDpEqual(narrowWidth, wideWidth, "TestRecordElapsedText width at fontScale=$fontScale (1.1 vs 4.8)")

        elapsedSec = 0.0f
        composeTestRule.waitForIdle()
        val zeroWidth = composeTestRule.onNodeWithTag("test_record_elapsed").getUnclippedBoundsInRoot().width
        assertDpEqual(narrowWidth, zeroWidth, "TestRecordElapsedText width at fontScale=$fontScale (1.1 vs 0.0)")
    }

    @Test
    fun liveDbBadge_constantWidthAcross1To3DigitsAndUnavailable_at1_0x() {
        verifyLiveDbBadgeWidth(fontScale = 1.0f)
    }

    @Test
    fun liveDbBadge_constantWidthAcross1To3DigitsAndUnavailable_at1_3x() {
        verifyLiveDbBadgeWidth(fontScale = 1.3f)
    }

    private fun verifyLiveDbBadgeWidth(fontScale: Float) {
        var hasPermission by mutableStateOf(true)
        var liveDb by mutableFloatStateOf(-6f)

        composeTestRule.setContent {
            WithFontScale(fontScale) {
                LiveDbBadge(
                    hasPermission = hasPermission,
                    enabled = true,
                    liveDbProvider = { liveDb },
                    livePeakRatioProvider = { 0.3f },
                    modifier = Modifier.testTag("live_db_badge")
                )
            }
        }

        val baseBounds = composeTestRule.onNodeWithTag("live_db_badge").getUnclippedBoundsInRoot()
        assertTrue("LiveDbBadge width should be positive", baseBounds.width > 0.dp)

        for (db in listOf(0f, -1f, -12f, -88f, -100f)) {
            liveDb = db
            composeTestRule.waitForIdle()
            val bounds = composeTestRule.onNodeWithTag("live_db_badge").getUnclippedBoundsInRoot()
            assertDpEqual(baseBounds.width, bounds.width, "LiveDbBadge width at fontScale=$fontScale for $db dB")
            assertDpEqual(baseBounds.height, bounds.height, "LiveDbBadge single-line height at fontScale=$fontScale for $db dB")
        }

        hasPermission = false
        composeTestRule.waitForIdle()
        val unavailableBounds = composeTestRule.onNodeWithTag("live_db_badge").getUnclippedBoundsInRoot()
        assertDpEqual(baseBounds.width, unavailableBounds.width, "LiveDbBadge width at fontScale=$fontScale when unavailable")
        assertDpEqual(baseBounds.height, unavailableBounds.height, "LiveDbBadge height at fontScale=$fontScale when unavailable")
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Test
    fun recordingElapsedStatusPill_constantWidthAndStableNeighbor_at1_0x() {
        verifyRecordingElapsedStatusPill(fontScale = 1.0f)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Test
    fun recordingElapsedStatusPill_constantWidthAndStableNeighbor_at1_3x() {
        verifyRecordingElapsedStatusPill(fontScale = 1.3f)
    }

    @OptIn(ExperimentalLayoutApi::class)
    private fun verifyRecordingElapsedStatusPill(fontScale: Float) {
        var elapsedTenths by mutableIntStateOf(1) // 0.1s

        composeTestRule.setContent {
            WithFontScale(fontScale) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    RecordingElapsedStatusPill(
                        isRecording = true,
                        isHoldingRecord = false,
                        strictPushToTalk = false,
                        autoAdvanceOnHoldRelease = false,
                        elapsedTenthsOverride = elapsedTenths,
                        modifier = Modifier.testTag("elapsed_status_pill")
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.testTag("neighbor_chip")
                    ) {
                        Text(
                            text = "松手跳词",
                            fontSize = 11.5.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        val basePillBounds = composeTestRule.onNodeWithTag("elapsed_status_pill").getUnclippedBoundsInRoot()
        val baseNeighborBounds = composeTestRule.onNodeWithTag("neighbor_chip").getUnclippedBoundsInRoot()

        for (tenths in listOf(11, 88, 99, 100, 188)) {
            elapsedTenths = tenths
            composeTestRule.waitForIdle()
            val pillBounds = composeTestRule.onNodeWithTag("elapsed_status_pill").getUnclippedBoundsInRoot()
            val neighborBounds = composeTestRule.onNodeWithTag("neighbor_chip").getUnclippedBoundsInRoot()
            assertDpEqual(basePillBounds.width, pillBounds.width, "RecordingElapsedStatusPill width at fontScale=$fontScale for tenths=$tenths")
            assertDpEqual(baseNeighborBounds.left, neighborBounds.left, "Neighbor chip left offset at fontScale=$fontScale for tenths=$tenths")
        }
    }

    @Test
    fun silenceDelayBadge_constantWidthAcrossSliderRange_at1_0x() {
        verifySilenceDelayBadgeWidth(fontScale = 1.0f)
    }

    @Test
    fun silenceDelayBadge_constantWidthAcrossSliderRange_at1_3x() {
        verifySilenceDelayBadgeWidth(fontScale = 1.3f)
    }

    private fun verifySilenceDelayBadgeWidth(fontScale: Float) {
        var delayMs by mutableFloatStateOf(1100f)

        composeTestRule.setContent {
            WithFontScale(fontScale) {
                SilenceDelayBadge(
                    silenceDelayMs = delayMs,
                    modifier = Modifier.testTag("silence_delay_badge")
                )
            }
        }

        val baseBounds = composeTestRule.onNodeWithTag("silence_delay_badge").getUnclippedBoundsInRoot()
        assertTrue("SilenceDelayBadge width should be positive", baseBounds.width > 0.dp)

        for (ms in listOf(400f, 800f, 1800f, 2500f)) {
            delayMs = ms
            composeTestRule.waitForIdle()
            val bounds = composeTestRule.onNodeWithTag("silence_delay_badge").getUnclippedBoundsInRoot()
            assertDpEqual(baseBounds.width, bounds.width, "SilenceDelayBadge width at fontScale=$fontScale for ${ms}ms")
            assertDpEqual(baseBounds.height, bounds.height, "SilenceDelayBadge height at fontScale=$fontScale for ${ms}ms")
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Test
    fun renderTabularNumeralsAndPillsPreview() {
        composeTestRule.setContent {
            WithFontScale(1.0f) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp)
                        .testTag("tabular_preview_root"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Tabular Numerals & Minimum Pill Widths (1.0x)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        RecordingStatusAndTimerText(
                            isRecording = true,
                            wordIsRecorded = false,
                            wordDurationMs = 0L,
                            isPushToTalk = false,
                            timerTextColor = MaterialTheme.colorScheme.error,
                            elapsedMsProvider = { 71_100L }
                        )
                        RecordingStatusAndTimerText(
                            isRecording = true,
                            wordIsRecorded = false,
                            wordDurationMs = 0L,
                            isPushToTalk = false,
                            timerTextColor = MaterialTheme.colorScheme.error,
                            elapsedMsProvider = { 528_800L }
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        TestRecordElapsedText(elapsedSecProvider = { 1.1f }, color = MaterialTheme.colorScheme.error)
                        TestRecordElapsedText(elapsedSecProvider = { 4.8f }, color = MaterialTheme.colorScheme.error)
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LiveDbBadge(hasPermission = true, enabled = true, liveDbProvider = { -6f }, livePeakRatioProvider = { 0.3f })
                        LiveDbBadge(hasPermission = true, enabled = true, liveDbProvider = { -12f }, livePeakRatioProvider = { 0.3f })
                        LiveDbBadge(hasPermission = true, enabled = true, liveDbProvider = { -100f }, livePeakRatioProvider = { 0.1f })
                        LiveDbBadge(hasPermission = false, enabled = false, liveDbProvider = { 0f }, livePeakRatioProvider = { 0f })
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (tenths in listOf(1, 88, 188)) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                RecordingElapsedStatusPill(
                                    isRecording = true,
                                    isHoldingRecord = false,
                                    strictPushToTalk = false,
                                    autoAdvanceOnHoldRelease = false,
                                    elapsedTenthsOverride = tenths
                                )
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest
                                ) {
                                    Text(
                                        text = "松手跳词",
                                        fontSize = 11.5.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SilenceDelayBadge(silenceDelayMs = 400f)
                        SilenceDelayBadge(silenceDelayMs = 1100f)
                        SilenceDelayBadge(silenceDelayMs = 2500f)
                    }
                }
            }
        }

        val root = composeTestRule.onNodeWithTag("tabular_preview_root")
        if (System.getProperty("roborazzi.test.record") == "true") {
            root.captureRoboImage("/tmp/tabular_numerals_preview.png")
        } else {
            root.assertExists()
        }
    }
}
