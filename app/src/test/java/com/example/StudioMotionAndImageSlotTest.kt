package com.example

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.data.Speaker
import com.example.data.Word
import com.example.ui.screens.HandheldSessionToolbar
import com.example.ui.screens.PromptStageLightboxCard
import com.example.ui.theme.MyApplicationTheme
import com.example.utils.WordImageLoadState
import com.example.utils.WordImageManager
import com.example.utils.rememberWordImageLoadState
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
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
class StudioMotionAndImageSlotTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var app: Application
    private val testProjectId = 9001L
    private lateinit var imagesDir: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        WordImageManager.clearMemoryCache(bumpRevision = true)
        imagesDir = WordImageManager.getProjectImagesDir(app, testProjectId).apply { mkdirs() }
    }

    @After
    fun tearDown() {
        WordImageManager.clearMemoryCache(bumpRevision = true)
        imagesDir.deleteRecursively()
    }

    private fun createValidPng(fileName: String): File {
        val file = File(imagesDir, fileName)
        val bmp = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(AndroidColor.rgb(66, 133, 244))
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
        return file
    }

    @Test
    fun rememberWordImageLoadState_separatesNoneLoadingLoadedAndMissing() {
        val validFile = createValidPng("valid_state_test.png")
        val missingFile = File(imagesDir, "does_not_exist.png")
        val corruptFile = File(imagesDir, "corrupt.png").apply { writeText("not a png") }

        var targetFile by mutableStateOf<File?>(null)
        val observedStates = mutableListOf<WordImageLoadState>()

        composeTestRule.setContent {
            val state by rememberWordImageLoadState(targetFile, maxEdgePx = 1280)
            if (observedStates.lastOrNull() != state) {
                observedStates.add(state)
            }
            androidx.compose.material3.Text(state::class.simpleName.orEmpty())
        }

        composeTestRule.waitForIdle()
        assertEquals(WordImageLoadState.None, observedStates.last())

        // Uncached valid file -> transitions through Loading to Loaded
        composeTestRule.runOnIdle { targetFile = validFile }
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline &&
            observedStates.lastOrNull() !is WordImageLoadState.Loaded &&
            observedStates.lastOrNull() !is WordImageLoadState.MissingOrError
        ) {
            composeTestRule.waitForIdle()
            Thread.sleep(20)
        }
        assertTrue(
            "Expected Loaded state for valid file (exists=${validFile.exists()}, len=${validFile.length()}), observed=$observedStates, cached=${WordImageManager.peekCachedBitmap(validFile, 1280) != null}",
            observedStates.lastOrNull() is WordImageLoadState.Loaded
        )
        assertTrue(
            "Expected Loading state before Loaded for uncached file, observed=$observedStates",
            observedStates.any { it is WordImageLoadState.Loading }
        )

        // Missing file -> MissingOrError
        composeTestRule.runOnIdle { targetFile = missingFile }
        val missingDeadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < missingDeadline &&
            observedStates.lastOrNull() !is WordImageLoadState.MissingOrError
        ) {
            composeTestRule.waitForIdle()
            Thread.sleep(20)
        }
        assertEquals(WordImageLoadState.MissingOrError, observedStates.lastOrNull())

        // Corrupt file -> MissingOrError
        composeTestRule.runOnIdle { targetFile = corruptFile }
        val corruptDeadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < corruptDeadline &&
            observedStates.lastOrNull() !is WordImageLoadState.MissingOrError
        ) {
            composeTestRule.waitForIdle()
            Thread.sleep(20)
        }
        assertEquals(WordImageLoadState.MissingOrError, observedStates.lastOrNull())
    }

    @Test
    fun promptStageLightboxCard_reservesImageSlotAndKeepsWordPositionStableAcrossDecode() {
        val imageName = "apple_prompt.png"
        val imageFile = createValidPng(imageName)
        WordImageManager.clearMemoryCache(bumpRevision = true)

        val word = Word(
            id = 1L,
            projectId = testProjectId,
            text = "苹果",
            remark = "píngguǒ",
            groupName = "水果",
            originalIndex = 0,
            imagePath = imageName
        )

        // Hold auto-advance so we can inspect the initial Loading frame before IO completes
        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.size(360.dp, 480.dp)) {
                    PromptStageLightboxCard(
                        word = word,
                        index = 0,
                        total = 10,
                        activeProjectId = testProjectId,
                        enablePicturePrompts = true,
                        characterSize = "大",
                        participantCleanMode = false,
                        isPlayingAudio = false,
                        onPlayClick = {},
                        onShareClick = {},
                        onInspectAcoustics = {},
                        onDeleteClick = {}
                    )
                }
            }
        }

        // Initial frame: image slot must already be reserved and word positioned for image mode
        composeTestRule.onNodeWithTag("active_word_image_box").assertExists()
        composeTestRule.onNodeWithTag("current_lexeme_word_display").assertExists()
        val initialWordBounds = composeTestRule
            .onNodeWithTag("current_lexeme_word_display")
            .getUnclippedBoundsInRoot()

        // Allow async decode and crossfade to finish
        composeTestRule.mainClock.autoAdvance = true
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            WordImageManager.peekCachedBitmap(imageFile, 1280) != null
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("active_word_image_box").assertIsDisplayed()
        val finalWordBounds = composeTestRule
            .onNodeWithTag("current_lexeme_word_display")
            .getUnclippedBoundsInRoot()

        assertTrue(
            "Word top shifted across image decode: initial=${initialWordBounds.top}, final=${finalWordBounds.top}",
            abs(initialWordBounds.top.value - finalWordBounds.top.value) < 1f
        )
        assertTrue(
            "Word height changed across image decode: initial=${initialWordBounds.bottom - initialWordBounds.top}, final=${finalWordBounds.bottom - finalWordBounds.top}",
            abs((initialWordBounds.bottom - initialWordBounds.top).value - (finalWordBounds.bottom - finalWordBounds.top).value) < 1f
        )
    }

    @Test
    fun promptStageLightboxCard_missingImageFallsBackToTextOnlyAndNeverHidesWordInCleanMode() {
        val word = Word(
            id = 2L,
            projectId = testProjectId,
            text = "香蕉",
            remark = "xiāngjiāo",
            groupName = "水果",
            originalIndex = 1,
            imagePath = "missing_banana.png"
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.size(360.dp, 480.dp)) {
                    PromptStageLightboxCard(
                        word = word,
                        index = 1,
                        total = 10,
                        activeProjectId = testProjectId,
                        enablePicturePrompts = true,
                        characterSize = "大",
                        participantCleanMode = true,
                        hideTextInCleanMode = true,
                        isPlayingAudio = false,
                        onPlayClick = {},
                        onShareClick = {},
                        onInspectAcoustics = {},
                        onDeleteClick = {}
                    )
                }
            }
        }

        // Wait for async missing-file check to settle into MissingOrError
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule
                .onAllNodes(androidx.compose.ui.test.hasTestTag("active_word_image_box"))
                .fetchSemanticsNodes()
                .isEmpty()
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("current_lexeme_word_display").assertIsDisplayed()
    }

    @Test
    fun handheldSessionToolbar_transitionsChipsAndPreservesTestTags() {
        var unrecorded by mutableIntStateOf(2)
        var recorded by mutableIntStateOf(3)
        var flagged by mutableIntStateOf(0)
        var onlyPending by mutableStateOf(false)

        val speaker = Speaker(id = 1L, name = "发音人A", gender = "女", age = 30, dialect = "北京")

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.size(400.dp, 100.dp)) {
                    HandheldSessionToolbar(
                        activeSpeaker = speaker,
                        recordedCount = recorded,
                        totalCount = 5,
                        unrecordedCount = unrecorded,
                        flaggedCount = flagged,
                        isShuffleEnabled = false,
                        onlyPendingWords = onlyPending,
                        onTriggerSpeakerDialog = {},
                        onShuffle = {},
                        onToggleOnlyPending = { onlyPending = !onlyPending },
                        onJumpNextUnrecorded = {},
                        onJumpNextFlagged = {},
                        onRequestClearAll = {},
                        onOpenArchive = {}
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("jump_unrecorded_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("only_pending_filter_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("jump_flagged_button").assertDoesNotExist()

        // Toggle quality flag -> jump_flagged_button appears
        flagged = 1
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("jump_flagged_button").assertIsDisplayed()

        // Finish recording all words & clear flag -> transitions to all_recorded_export_chip
        unrecorded = 0
        recorded = 5
        flagged = 0
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("all_recorded_export_chip").assertIsDisplayed()
        composeTestRule.onNodeWithTag("jump_unrecorded_button").assertDoesNotExist()
        composeTestRule.onNodeWithTag("jump_flagged_button").assertDoesNotExist()
    }
}
