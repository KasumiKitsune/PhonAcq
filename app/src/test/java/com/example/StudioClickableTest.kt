package com.example

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.example.ui.components.StudioCheckbox
import com.example.ui.components.StudioCheckboxRow
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioRadioRow
import com.example.ui.components.StudioSegmentedControl
import com.example.ui.components.StudioSidebarNavItem
import com.example.ui.components.StudioSwitchRow
import com.example.ui.components.studioClickable
import com.example.ui.theme.MyApplicationTheme
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class StudioClickableTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun studioClickable_acceptsKeyboardFocusWithoutLayoutShift() {
        val focusRequester = FocusRequester()
        lateinit var inputModeManager: InputModeManager
        var clicked = false

        composeTestRule.setContent {
            inputModeManager = LocalInputModeManager.current
            MyApplicationTheme(darkTheme = false) {
                val interactionSource = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(120.dp, 40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .focusRequester(focusRequester)
                        .studioClickable(
                            shape = RoundedCornerShape(12.dp),
                            interactionSource = interactionSource
                        ) { clicked = true }
                        .testTag("studio_clickable_target")
                )
            }
        }

        val node = composeTestRule.onNodeWithTag("studio_clickable_target")
        val boundsBefore = node.getUnclippedBoundsInRoot()

        composeTestRule.runOnIdle {
            inputModeManager.requestInputMode(InputMode.Keyboard)
            focusRequester.requestFocus()
        }
        composeTestRule.waitForIdle()

        node.assertIsFocused()
        val boundsAfter = node.getUnclippedBoundsInRoot()
        assertEquals("Focus ring must not cause layout shift", boundsBefore, boundsAfter)

        node.performClick()
        assertTrue("studioClickable must invoke onClick", clicked)
    }

    @Test
    fun corePrimitives_areFocusableAndClickable() {
        val chipFocus = FocusRequester()
        val switchRowFocus = FocusRequester()
        val radioRowFocus = FocusRequester()
        val checkboxFocus = FocusRequester()
        val checkboxRowFocus = FocusRequester()
        val sidebarFocus = FocusRequester()
        lateinit var inputModeManager: InputModeManager
        var segmentIdx by mutableIntStateOf(0)
        var switchChecked by mutableStateOf(false)
        var checkboxChecked by mutableStateOf(false)

        composeTestRule.setContent {
            inputModeManager = LocalInputModeManager.current
            MyApplicationTheme(darkTheme = false) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StudioFilterChip(
                        selected = true,
                        onClick = {},
                        labelText = "Filter Chip",
                        modifier = Modifier
                            .focusRequester(chipFocus)
                            .testTag("test_filter_chip")
                    )
                    StudioSwitchRow(
                        title = "Switch Row",
                        checked = switchChecked,
                        onCheckedChange = { switchChecked = it },
                        modifier = Modifier.focusRequester(switchRowFocus),
                        rowTestTag = "test_switch_row"
                    )
                    StudioRadioRow(
                        selected = true,
                        label = "Radio Row",
                        onClick = {},
                        modifier = Modifier
                            .focusRequester(radioRowFocus)
                            .testTag("test_radio_row")
                    )
                    StudioCheckbox(
                        checked = checkboxChecked,
                        onCheckedChange = { checkboxChecked = it },
                        modifier = Modifier
                            .focusRequester(checkboxFocus)
                            .testTag("test_checkbox")
                    )
                    StudioCheckboxRow(
                        checked = checkboxChecked,
                        label = "Checkbox Row",
                        onCheckedChange = { checkboxChecked = it },
                        modifier = Modifier
                            .focusRequester(checkboxRowFocus)
                            .testTag("test_checkbox_row")
                    )
                    StudioSegmentedControl(
                        options = listOf("Alpha", "Beta"),
                        selectedIndex = segmentIdx,
                        onOptionSelected = { segmentIdx = it },
                        optionTestTags = listOf("test_seg_0", "test_seg_1")
                    )
                    StudioSidebarNavItem(
                        title = "Sidebar Nav",
                        icon = Icons.Default.Settings,
                        selected = true,
                        onClick = {},
                        modifier = Modifier
                            .focusRequester(sidebarFocus)
                            .testTag("test_sidebar_nav")
                    )
                }
            }
        }

        // Verify each primitive receives keyboard focus without throwing or shifting layout
        listOf(
            chipFocus to "test_filter_chip",
            switchRowFocus to "test_switch_row",
            radioRowFocus to "test_radio_row",
            checkboxFocus to "test_checkbox",
            checkboxRowFocus to "test_checkbox_row",
            sidebarFocus to "test_sidebar_nav"
        ).forEach { (requester, tag) ->
            val node = composeTestRule.onNodeWithTag(tag)
            val before = node.getUnclippedBoundsInRoot()
            composeTestRule.runOnIdle {
                inputModeManager.requestInputMode(InputMode.Keyboard)
                requester.requestFocus()
            }
            composeTestRule.waitForIdle()
            node.assertIsFocused()
            assertEquals("No layout shift on focus for $tag", before, node.getUnclippedBoundsInRoot())
        }

        // Verify StudioSegmentedControl segment click works
        composeTestRule.onNodeWithTag("test_seg_1").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, segmentIdx)
    }

    @Test
    fun renderVisualShowcaseScreenshotForReview() {
        val focusedRoundedSrc = MutableInteractionSource()
        val focusedCircleSrc = MutableInteractionSource()
        val pressedTileSrc = MutableInteractionSource()
        val hoveredOnlySrc = MutableInteractionSource()
        val chipFocusRequester = FocusRequester()
        lateinit var inputModeManager: InputModeManager
        lateinit var scope: CoroutineScope

        composeTestRule.setContent {
            scope = rememberCoroutineScope()
            inputModeManager = LocalInputModeManager.current
            MyApplicationTheme(darkTheme = false) {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = "Shape-Aware StudioClickable Visual States",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            // 1. Focused rounded-rect control (12dp)
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(116.dp, 40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .studioClickable(
                                        shape = RoundedCornerShape(12.dp),
                                        interactionSource = focusedRoundedSrc
                                    ) {}
                            ) {
                                Text("Focused 12dp", style = MaterialTheme.typography.labelMedium)
                            }

                            // 2. Focused circular control
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer)
                                    .studioClickable(
                                        shape = CircleShape,
                                        interactionSource = focusedCircleSrc
                                    ) {}
                            ) {
                                Text("O", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            // 3. Pressed tile (press overlay active)
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(116.dp, 40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .studioClickable(
                                        shape = RoundedCornerShape(12.dp),
                                        interactionSource = pressedTileSrc
                                    ) {}
                            ) {
                                Text("Pressed Tint", style = MaterialTheme.typography.labelMedium)
                            }

                            // 4. Hovered tile (no default gray hover flash)
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(116.dp, 40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White)
                                    .studioClickable(
                                        shape = RoundedCornerShape(12.dp),
                                        interactionSource = hoveredOnlySrc,
                                        showHoverOverlay = false
                                    ) {}
                            ) {
                                Text("No Hover Fill", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        StudioFilterChip(
                            selected = false,
                            onClick = {},
                            labelText = "Focused StudioFilterChip",
                            modifier = Modifier.focusRequester(chipFocusRequester)
                        )

                        StudioSegmentedControl(
                            options = listOf("Segmented A", "Segmented B"),
                            selectedIndex = 0,
                            onOptionSelected = {}
                        )

                        StudioSidebarNavItem(
                            title = "StudioSidebarNavItem",
                            subtitle = "Shape-aware focus & press",
                            icon = Icons.Default.Settings,
                            selected = true,
                            onClick = {}
                        )
                    }
                }
            }
        }

        composeTestRule.runOnIdle {
            inputModeManager.requestInputMode(InputMode.Keyboard)
            scope.launch {
                focusedRoundedSrc.emit(FocusInteraction.Focus())
                focusedCircleSrc.emit(FocusInteraction.Focus())
                pressedTileSrc.emit(PressInteraction.Press(Offset(20f, 20f)))
                hoveredOnlySrc.emit(HoverInteraction.Enter())
            }
            chipFocusRequester.requestFocus()
        }
        composeTestRule.mainClock.advanceTimeBy(250L)
        composeTestRule.waitForIdle()

        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onRoot().captureRoboImage("/tmp/studio_clickable_states.png")
        }
    }
}
