package com.example

import android.app.Application
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.link.LinkRole
import com.example.ui.screens.WirelessLinkPairingDialog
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
class WirelessLinkPairingDialogTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var db: AppDatabase
    private lateinit var vm: RecordingViewModel

    @Before
    fun setUp() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = ProjectRepository(db)
        repo.bootstrapDefaultProjectIfNeeded()
        vm = RecordingViewModel(app, repo)
    }

    @After
    fun tearDown() {
        vm.wirelessLink.cancelOrDisconnect(notifyPeer = false)
        vm.viewModelScope.cancel()
        db.close()
    }

    @Test
    fun hostingStateDisplays6DigitPinAndManualJoinRequiresPin() {
        assertTrue(
            "WirelessLinkCoordinator must enforce requirePinAuth = true",
            vm.wirelessLink.transport.requirePinAuth
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                WirelessLinkPairingDialog(
                    viewModel = vm,
                    onDismiss = { }
                )
            }
        }

        // 1. Expand manual IP panel -> PIN input field must appear and block connecting without a 6-digit PIN
        composeTestRule.onNodeWithTag("pair_manual_ip_toggle").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("pair_pin_input").assertExists()
        composeTestRule.onNodeWithTag("pair_manual_ip_input").performTextInput("127.0.0.1:41730")
        composeTestRule.onNodeWithTag("pair_connect_button").performClick()

        // Without 6-digit PIN, error message must appear and no connection should be established
        composeTestRule.onNodeWithTag("pair_join_error_text").assertExists()
        assertFalse(vm.wirelessLink.isConnected.value)

        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onNodeWithTag("wireless_pairing_dialog")
                .captureRoboImage("build/outputs/roborazzi/wireless_pairing_join_pin_input.png")
        }

        // Collapse manual IP panel and start hosting as CONTROLLER
        composeTestRule.onNodeWithTag("pair_manual_ip_toggle").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("pair_role_controller").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("pair_start_hosting_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        // 2. Hosting waiting state must prominently display the generated 6-digit pairingPin
        val hostPin = vm.wirelessLink.pairingPin.value
        assertEquals("Generated pairing PIN must be 6 digits", 6, hostPin.length)
        composeTestRule.onNodeWithTag("pair_host_pin_text").assertExists()
        composeTestRule.onNodeWithTag("pair_host_pin_text").assertTextEquals(hostPin)

        if (System.getProperty("roborazzi.test.record") == "true") {
            composeTestRule.onNodeWithTag("wireless_pairing_dialog")
                .captureRoboImage("build/outputs/roborazzi/wireless_pairing_host_waiting_pin.png")
        }
    }
}
