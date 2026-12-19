package com.example

import android.app.Application
import android.provider.Settings
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.SnapSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.ui.components.ActiveMicEdgeGlowOverlay
import com.example.ui.components.AnimatedDialogVisibility
import com.example.ui.components.AnimatedNullableDialogVisibility
import com.example.ui.components.DesktopModalHost
import com.example.ui.components.DesktopModalManager
import com.example.ui.components.LocalReducedMotion
import com.example.ui.components.MotionPreference
import com.example.ui.components.StudioAlertDialog
import com.example.ui.components.StudioModalDialog
import com.example.ui.components.StudioMotion
import com.example.ui.components.StudioRecordTriggerButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import com.example.ui.screens.AppearanceCategoryContent
import com.example.ui.screens.PromptBreathingHaloContainer
import com.example.ui.screens.RecordingPulseRing
import com.example.ui.screens.RecordingTipsDialog
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.RecordingViewModel
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ReducedMotionPolicyTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var vm: RecordingViewModel

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("app_settings", Application.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("has_seen_recording_tips_v2", true)
            .commit()
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = ProjectRepository(db)
        repo.bootstrapDefaultProjectIfNeeded()
        vm = RecordingViewModel(app, repo)
    }

    @After
    fun tearDown() {
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        DesktopModalManager.entries.clear()
        DesktopModalManager.isOverlayHostActive = false
        vm.wirelessLink.cancelOrDisconnect()
        vm.viewModelScope.cancel()
        db.close()
    }

    @Test
    fun motionPreferenceNormalizationAndResolution() {
        assertEquals(MotionPreference.SYSTEM, MotionPreference.normalize(null))
        assertEquals(MotionPreference.SYSTEM, MotionPreference.normalize("UNKNOWN"))
        assertEquals(MotionPreference.REDUCED, MotionPreference.normalize("REDUCED"))
        assertEquals(MotionPreference.FULL, MotionPreference.normalize("FULL"))

        assertFalse(MotionPreference.resolveReducedMotion(MotionPreference.SYSTEM, systemReducedMotion = false))
        assertTrue(MotionPreference.resolveReducedMotion(MotionPreference.SYSTEM, systemReducedMotion = true))
        assertTrue(MotionPreference.resolveReducedMotion(MotionPreference.REDUCED, systemReducedMotion = false))
        assertTrue(MotionPreference.resolveReducedMotion(MotionPreference.REDUCED, systemReducedMotion = true))
        assertFalse(MotionPreference.resolveReducedMotion(MotionPreference.FULL, systemReducedMotion = false))
        assertFalse(MotionPreference.resolveReducedMotion(MotionPreference.FULL, systemReducedMotion = true))
    }

    @Test
    fun studioMotionReturnsSnapSpecsAndInstantTransitionsWhenReduced() {
        assertTrue(StudioMotion.microTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.shortInTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.shortOutTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.mediumInTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.mediumOutTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.pageInTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.pageOutTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.themeTween<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.tactileSpring<Float>(reducedMotion = true) is SnapSpec)
        assertTrue(StudioMotion.listItemSpring<Float>(reducedMotion = true) is SnapSpec)

        val subtle = StudioMotion.subtleFadeScale(reducedMotion = true)
        assertEquals(EnterTransition.None, subtle.targetContentEnter)
        assertEquals(ExitTransition.None, subtle.initialContentExit)

        val page = StudioMotion.pageFadeScale(reducedMotion = true)
        assertEquals(EnterTransition.None, page.targetContentEnter)
        assertEquals(ExitTransition.None, page.initialContentExit)

        assertEquals(EnterTransition.None, StudioMotion.verticalPanelEnter(reducedMotion = true))
        assertEquals(ExitTransition.None, StudioMotion.verticalPanelExit(reducedMotion = true))
        assertEquals(EnterTransition.None, StudioMotion.horizontalPaneEnter(reducedMotion = true))
        assertEquals(ExitTransition.None, StudioMotion.horizontalPaneExit(reducedMotion = true))
        assertEquals(EnterTransition.None, StudioMotion.horizontalPaneEnterFromEnd(reducedMotion = true))
        assertEquals(ExitTransition.None, StudioMotion.horizontalPaneExitToEnd(reducedMotion = true))
    }

    @Test
    fun androidThemeRespectsAnimatorDurationScaleAndInAppOverride() {
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        var motionPref by mutableStateOf(MotionPreference.SYSTEM)
        var observedReduced = false

        composeTestRule.setContent {
            MyApplicationTheme(motionPreference = motionPref) {
                observedReduced = LocalReducedMotion.current
            }
        }
        composeTestRule.waitForIdle()
        assertTrue("Expected LocalReducedMotion=true when ANIMATOR_DURATION_SCALE=0 and SYSTEM", observedReduced)

        motionPref = MotionPreference.FULL
        composeTestRule.waitForIdle()
        assertFalse("Expected LocalReducedMotion=false when overridden to FULL", observedReduced)

        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        motionPref = MotionPreference.REDUCED
        composeTestRule.waitForIdle()
        assertTrue("Expected LocalReducedMotion=true when overridden to REDUCED", observedReduced)
    }

    @Test
    fun dialogsUnmountImmediatelyWithoutDelayUnderReducedMotion() {
        composeTestRule.mainClock.autoAdvance = false
        var showBoolDialog by mutableStateOf(true)
        var nullablePayload by mutableStateOf<String?>("active")
        var showDesktopModal by mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme(motionPreference = MotionPreference.REDUCED) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AnimatedDialogVisibility(visible = showBoolDialog) {
                        Text("BoolDialog", modifier = Modifier.testTag("bool_dialog_content"))
                    }
                    AnimatedNullableDialogVisibility(value = nullablePayload) { item ->
                        Text(item, modifier = Modifier.testTag("nullable_dialog_content"))
                    }
                    DesktopModalHost(modifier = Modifier.fillMaxSize())
                    if (showDesktopModal) {
                        StudioModalDialog(onDismissRequest = { showDesktopModal = false }) {
                            Text("DesktopModal", modifier = Modifier.testTag("desktop_modal_content"))
                        }
                    }
                }
            }
        }

        composeTestRule.mainClock.advanceTimeBy(48L)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("bool_dialog_content").assertExists()
        composeTestRule.onNodeWithTag("nullable_dialog_content").assertExists()
        composeTestRule.onNodeWithTag("desktop_modal_content").assertExists()

        // Dismiss all three dialogs with autoAdvance = false and advance a single frame (16ms << 148ms)
        val clockBeforeDismiss = composeTestRule.mainClock.currentTime
        composeTestRule.runOnUiThread {
            showBoolDialog = false
            nullablePayload = null
            showDesktopModal = false
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        composeTestRule.mainClock.advanceTimeBy(32L)
        composeTestRule.waitForIdle()
        assertTrue(
            "Expected immediate unmount without 148ms delay, elapsed=${composeTestRule.mainClock.currentTime - clockBeforeDismiss}ms",
            composeTestRule.mainClock.currentTime - clockBeforeDismiss < 50L
        )

        composeTestRule.onNodeWithTag("bool_dialog_content").assertDoesNotExist()
        composeTestRule.onNodeWithTag("nullable_dialog_content").assertDoesNotExist()
        composeTestRule.onNodeWithTag("desktop_modal_content").assertDoesNotExist()
        assertTrue("DesktopModalManager entries should be empty immediately", DesktopModalManager.entries.isEmpty())
    }

    @Test
    fun studioAlertDialogComposesAndDismissesCleanlyUnderReducedMotion() {
        composeTestRule.mainClock.autoAdvance = false
        var showAlert by mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme(motionPreference = MotionPreference.REDUCED) {
                AnimatedDialogVisibility(visible = showAlert) {
                    StudioAlertDialog(
                        onDismissRequest = { showAlert = false },
                        title = { Text("Reduced Alert", modifier = Modifier.testTag("alert_title")) },
                        confirmButton = { Text("OK") }
                    )
                }
            }
        }

        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("alert_title").assertExists()

        val clockBeforeDismiss = composeTestRule.mainClock.currentTime
        composeTestRule.runOnUiThread {
            showAlert = false
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        assertTrue(
            "Expected immediate alert unmount without 148ms delay",
            composeTestRule.mainClock.currentTime - clockBeforeDismiss < 50L
        )
        composeTestRule.onNodeWithTag("alert_title").assertDoesNotExist()
    }

    @Test
    fun appearanceSettingsUpdatesAndPersistsMotionPreference() {
        composeTestRule.setContent {
            MyApplicationTheme(motionPreference = MotionPreference.REDUCED) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp)
                    ) {
                        AppearanceCategoryContent(viewModel = vm)
                    }
                }
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(MotionPreference.SYSTEM, vm.motionPreference.value)

        composeTestRule.onNodeWithTag("motion_pref_reduced").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(MotionPreference.REDUCED, vm.motionPreference.value)
        assertEquals(
            MotionPreference.REDUCED,
            app.getSharedPreferences("app_settings", Application.MODE_PRIVATE).getString("motion_preference", null)
        )

        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onRoot().captureRoboImage("/tmp/appearance_settings_motion_selector.png")
        }

        composeTestRule.onNodeWithTag("motion_pref_full").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(MotionPreference.FULL, vm.motionPreference.value)

        composeTestRule.onNodeWithTag("motion_pref_system").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(MotionPreference.SYSTEM, vm.motionPreference.value)
    }

    @Test
    fun reducedMotionStaticFallbacksComposeWithoutInfiniteAnimationStalls() {
        composeTestRule.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                MyApplicationTheme(motionPreference = MotionPreference.REDUCED) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Column {
                            RecordingPulseRing(buttonSize = 72.dp)
                            StudioRecordTriggerButton(
                                isRecording = true,
                                enabled = true,
                                dbfs = -20f,
                                onStartRecord = {},
                                onStopRecord = {},
                                onToggleRecord = {}
                            )
                        }
                        ActiveMicEdgeGlowOverlay(
                            isConnected = true,
                            connectionEpoch = 1,
                            isThisDeviceActiveMic = true,
                            thisRoleLabel = "Host",
                            peerRoleLabel = "Peer"
                        )
                    }
                }
            }
        }
        composeTestRule.waitForIdle()
    }

    @Test
    fun promptBreathingHaloContainerUsesStaticHaloInEInkAndReducedMotion() {
        composeTestRule.setContent {
            // Even when OS motion is enabled (FULL), staticHalo (INK_EBOOK) must not start an infinite transition
            MyApplicationTheme(motionPreference = MotionPreference.FULL) {
                PromptBreathingHaloContainer(
                    showHalo = true,
                    haloColor = Color.Black,
                    shape = RoundedCornerShape(16.dp),
                    staticHalo = true
                ) {
                    Text("E-Ink Prompt", modifier = Modifier.testTag("eink_prompt_text"))
                }
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("eink_prompt_text").assertExists()
    }

    @Test
    fun recordingTipsDialogRendersStaticKeyframeUnderReducedMotion() {
        composeTestRule.setContent {
            MyApplicationTheme(motionPreference = MotionPreference.REDUCED) {
                RecordingTipsDialog(onDismiss = {})
            }
        }
        composeTestRule.waitForIdle()
        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onRoot().captureRoboImage("/tmp/recording_tips_reduced_motion.png")
        }
    }
}
