package com.example

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.example.ui.components.DesktopAdaptiveState
import com.example.ui.components.StudioActionPill
import com.example.ui.components.StudioActionPillStyle
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioSegmentedControl
import com.example.ui.components.StudioSelectableCard
import com.example.ui.theme.MyApplicationTheme
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
class StudioControlPrimitivesTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @After
    fun tearDown() {
        DesktopAdaptiveState.isDesktopPlatform = false
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Test
    fun segmentedControlSupportsClickDragIconsAndNarrowFlowRowWrapContent() {
        DesktopAdaptiveState.isDesktopPlatform = false
        RuntimeEnvironment.setQualifiers("w320dp-h640dp-port-mdpi")

        var fullIdx by mutableIntStateOf(0)
        var compactIdx by mutableIntStateOf(0)

        composeTestRule.setContent {
            MyApplicationTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StudioSegmentedControl(
                        options = listOf("单发音人音系", "多发音人归一化 (3)"),
                        selectedIndex = fullIdx,
                        onOptionSelected = { fullIdx = it },
                        optionLeadingIcons = listOf(
                            { Icon(Icons.Default.Person, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            { Icon(Icons.Default.Groups, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        ),
                        optionTestTags = listOf("macro_tab_single_speaker", "macro_tab_multi_speaker_lobanov"),
                        modifier = Modifier.testTag("full_segmented")
                    )

                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("narrow_flow_row"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StudioSegmentedControl(
                            options = listOf("全部词条 (120)", "纯单元音 (84)", "二合与三合复元音 (36)"),
                            selectedIndex = compactIdx,
                            onOptionSelected = { compactIdx = it },
                            optionTestTags = listOf(null, "vowel_filter_monophthong", "vowel_filter_diphthong"),
                            compact = true,
                            fillMaxWidth = false,
                            modifier = Modifier.testTag("compact_wrap_segmented")
                        )
                    }
                }
            }
        }

        // Click selection on full-width segmented control with icons & tags
        composeTestRule.onNodeWithTag("macro_tab_multi_speaker_lobanov").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, fullIdx)

        // Horizontal drag back to index 0
        composeTestRule.onNodeWithTag("full_segmented").performTouchInput {
            down(Offset(width * 0.85f, height * 0.5f))
            moveTo(Offset(width * 0.15f, height * 0.5f))
            up()
        }
        composeTestRule.waitForIdle()
        assertEquals(0, fullIdx)

        // Narrow FlowRow wrap-content segmented control must not overflow parent width
        val flowBounds = composeTestRule.onNodeWithTag("narrow_flow_row").getUnclippedBoundsInRoot()
        val compactBounds = composeTestRule.onNodeWithTag("compact_wrap_segmented").getUnclippedBoundsInRoot()
        assertTrue(
            "Wrap-content segmented control (${compactBounds.width}) must fit within narrow FlowRow (${flowBounds.width})",
            compactBounds.width <= flowBounds.width + 1.dp
        )

        // Click selection on compact wrap-content segmented control
        composeTestRule.onNodeWithTag("vowel_filter_monophthong").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, compactIdx)

        // Horizontal drag to last segment on unequal-width wrap-content segmented control
        composeTestRule.onNodeWithTag("compact_wrap_segmented").performTouchInput {
            down(Offset(width * 0.45f, height * 0.5f))
            moveTo(Offset(width * 0.90f, height * 0.5f))
            up()
        }
        composeTestRule.waitForIdle()
        assertEquals(2, compactIdx)

        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onRoot().captureRoboImage("/tmp/studio_segmented_control_narrow.png")
        }
    }

    @Test
    fun actionPillSelectableCardAndFilterChipHandleClicksAndDisabledState() {
        DesktopAdaptiveState.isDesktopPlatform = true
        RuntimeEnvironment.setQualifiers("w960dp-h640dp-mdpi")

        var primaryClicks by mutableIntStateOf(0)
        var disabledClicks by mutableIntStateOf(0)
        var cardSelected by mutableStateOf(false)
        var disabledCardClicks by mutableIntStateOf(0)
        var chipSelected by mutableStateOf(false)

        composeTestRule.setContent {
            MyApplicationTheme {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    StudioActionPill(
                        onClick = { primaryClicks++ },
                        style = StudioActionPillStyle.Primary,
                        modifier = Modifier.testTag("pill_primary")
                    ) {
                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Primary")
                    }

                    StudioActionPill(
                        onClick = { disabledClicks++ },
                        enabled = false,
                        style = StudioActionPillStyle.Subtle,
                        modifier = Modifier.testTag("pill_disabled")
                    ) {
                        Text("Disabled")
                    }

                    StudioSelectableCard(
                        selected = cardSelected,
                        onClick = { cardSelected = !cardSelected },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("selectable_card_active")
                    ) {
                        Box(Modifier.padding(12.dp)) {
                            Text("Selectable Card")
                        }
                    }

                    StudioSelectableCard(
                        selected = true,
                        onClick = { disabledCardClicks++ },
                        enabled = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("selectable_card_disabled")
                    ) {
                        Box(Modifier.padding(12.dp)) {
                            Text("Disabled Card")
                        }
                    }

                    StudioFilterChip(
                        selected = chipSelected,
                        onClick = { chipSelected = !chipSelected },
                        labelText = "Filter Option",
                        modifier = Modifier.testTag("filter_chip_test")
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("pill_primary").performClick()
        composeTestRule.onNodeWithTag("pill_disabled").performClick()
        composeTestRule.onNodeWithTag("selectable_card_active").performClick()
        composeTestRule.onNodeWithTag("selectable_card_disabled").performClick()
        composeTestRule.onNodeWithTag("filter_chip_test").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, primaryClicks)
        assertEquals(0, disabledClicks)
        assertTrue(cardSelected)
        assertEquals(0, disabledCardClicks)
        assertTrue(chipSelected)

        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onRoot().captureRoboImage("/tmp/studio_primitives_desktop.png")
        }
    }
}
