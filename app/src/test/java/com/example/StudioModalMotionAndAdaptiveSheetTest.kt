package com.example

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.example.ui.components.DesktopAdaptiveState
import com.example.ui.components.DesktopModalManager
import com.example.ui.components.LocalAppWindowMetrics
import com.example.ui.components.LocalStudioDialogVisible
import com.example.ui.components.STUDIO_ADAPTIVE_SHEET_BREAKPOINT
import com.example.ui.components.StudioAdaptiveSheet
import com.example.ui.components.StudioMotion
import com.example.ui.components.computeAppWindowMetrics
import com.example.ui.screens.ProjectAcousticSummarySheet
import com.example.ui.theme.MyApplicationTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StudioModalMotionAndAdaptiveSheetTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Before
    fun setUp() {
        DesktopAdaptiveState.isDesktopPlatform = false
        DesktopModalManager.isOverlayHostActive = false
        DesktopModalManager.entries.clear()
    }

    @After
    fun tearDown() {
        DesktopAdaptiveState.isDesktopPlatform = false
        DesktopModalManager.isOverlayHostActive = false
        DesktopModalManager.entries.clear()
    }

    @Test
    fun studioMotion_modalTokensMatchMediumDurations() {
        assertEquals(StudioMotion.MEDIUM_IN_MS, StudioMotion.MODAL_ENTER_MS)
        assertEquals(StudioMotion.MEDIUM_OUT_MS, StudioMotion.MODAL_EXIT_MS)
        assertEquals(200, StudioMotion.modalEnterTween<Float>().durationMillis)
        assertEquals(145, StudioMotion.modalExitTween<Float>().durationMillis)
        assertEquals(200, StudioMotion.modalScrimEnterTween<Float>().durationMillis)
        assertEquals(145, StudioMotion.modalScrimExitTween<Float>().durationMillis)
        assertEquals(0.80f, StudioMotion.modalScaleSpring<Float>().dampingRatio, 0.0001f)
        assertEquals(430f, StudioMotion.modalScaleSpring<Float>().stiffness, 0.0001f)
        assertEquals(12.dp, StudioMotion.MODAL_ENTER_LIFT_DP)
        assertEquals(8.dp, StudioMotion.MODAL_EXIT_SETTLE_DP)
        assertEquals(700.dp, STUDIO_ADAPTIVE_SHEET_BREAKPOINT)
    }

    @Test
    fun adaptiveSheet_nullableValue_retainsLastNonNullDuringTabletExit() {
        composeTestRule.mainClock.autoAdvance = false
        var selectedItem by mutableStateOf<String?>("SampleWord")

        composeTestRule.setContent {
            MyApplicationTheme {
                CompositionLocalProvider(
                    LocalAppWindowMetrics provides computeAppWindowMetrics(800.dp, 1000.dp)
                ) {
                    StudioAdaptiveSheet(
                        value = selectedItem,
                        onDismissRequest = { selectedItem = null },
                        maxWidth = 640.dp
                    ) { item, onRequestClose ->
                        Column {
                            Text(text = item, modifier = Modifier.testTag("tablet_sheet_item"))
                            Button(
                                onClick = onRequestClose,
                                modifier = Modifier.testTag("tablet_sheet_close")
                            ) {
                                Text("Close")
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.mainClock.advanceTimeBy(250L)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tablet_sheet_item").assertIsDisplayed()
        composeTestRule.onNodeWithText("SampleWord").assertExists()

        // Dismiss on Android tablet width (700dp..1119dp): should retain last non-null item during exit
        composeTestRule.runOnUiThread {
            selectedItem = null
        }
        composeTestRule.mainClock.advanceTimeBy(32L)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("SampleWord").assertExists()

        // After MODAL_EXIT_MS elapses, the dialog should unmount cleanly
        org.robolectric.shadows.ShadowLooper.idleMainLooper(
            StudioMotion.MODAL_EXIT_MS.toLong() + 50L,
            java.util.concurrent.TimeUnit.MILLISECONDS
        )
        composeTestRule.mainClock.advanceTimeBy(StudioMotion.MODAL_EXIT_MS.toLong() + 50L)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("tablet_sheet_item").assertDoesNotExist()
    }

    @Test
    fun adaptiveSheet_handheldBelow700dp_unmountsImmediatelyWithoutRetentionDelay() {
        composeTestRule.mainClock.autoAdvance = false
        var visible by mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme {
                CompositionLocalProvider(
                    LocalAppWindowMetrics provides computeAppWindowMetrics(400.dp, 800.dp)
                ) {
                    StudioAdaptiveSheet(
                        visible = visible,
                        onDismissRequest = { visible = false }
                    ) { onRequestClose ->
                        Column {
                            Text("HandheldSheetBody", modifier = Modifier.testTag("handheld_body"))
                            Button(
                                onClick = onRequestClose,
                                modifier = Modifier.testTag("handheld_close")
                            ) {
                                Text("Close")
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.mainClock.advanceTimeBy(300L)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("handheld_body").assertExists()

        // Direct dismissal (as triggered by native ModalBottomSheet swipe-down onDismissRequest)
        // must unmount immediately on the next frame with zero 145ms/148ms freeze.
        composeTestRule.runOnUiThread {
            visible = false
        }
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("handheld_body").assertDoesNotExist()
    }

    @Test
    fun adaptiveSheet_handheldProgrammaticClose_invokesOnDismissRequest() {
        var visible by mutableStateOf(true)
        var dismissCount = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                CompositionLocalProvider(
                    LocalAppWindowMetrics provides computeAppWindowMetrics(400.dp, 800.dp)
                ) {
                    StudioAdaptiveSheet(
                        visible = visible,
                        onDismissRequest = {
                            dismissCount += 1
                            visible = false
                        }
                    ) { onRequestClose ->
                        Button(
                            onClick = onRequestClose,
                            modifier = Modifier.testTag("handheld_programmatic_close")
                        ) {
                            Text("Close")
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("handheld_programmatic_close").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, dismissCount)
        assertFalse(visible)
        composeTestRule.onNodeWithTag("handheld_programmatic_close").assertDoesNotExist()
    }

    @Test
    fun projectAcousticSummarySheet_usesFullscreenDialogAt700dp() {
        var visible by mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme {
                CompositionLocalProvider(
                    LocalAppWindowMetrics provides computeAppWindowMetrics(700.dp, 900.dp)
                ) {
                    ProjectAcousticSummarySheet(
                        visible = visible,
                        projectId = 1L,
                        projectName = "TestProject",
                        speaker = null,
                        words = emptyList(),
                        viewModel = null,
                        playingWordId = null,
                        onPlayWord = {},
                        onDismiss = { visible = false }
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("desktop_macro_acoustic_fullscreen").assertExists()
        composeTestRule.onNodeWithTag("close_macro_report_button").performClick()
        composeTestRule.waitForIdle()
        assertFalse(visible)
    }

    @Test
    fun projectAcousticSummarySheet_usesBottomSheetBelow700dp() {
        var visible by mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme {
                CompositionLocalProvider(
                    LocalAppWindowMetrics provides computeAppWindowMetrics(699.dp, 900.dp)
                ) {
                    ProjectAcousticSummarySheet(
                        visible = visible,
                        projectId = 1L,
                        projectName = "TestProject",
                        speaker = null,
                        words = emptyList(),
                        viewModel = null,
                        playingWordId = null,
                        onPlayWord = {},
                        onDismiss = { visible = false }
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("desktop_macro_acoustic_fullscreen").assertDoesNotExist()
        composeTestRule.onNodeWithTag("close_macro_report_button").assertExists()
        composeTestRule.onNodeWithTag("close_macro_report_button").performClick()
        composeTestRule.waitForIdle()
        assertFalse(visible)
    }
}
