package com.example

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.i18n.S
import com.example.ui.screens.MainScreen
import com.example.ui.screens.PhonAcqLogo
import com.example.ui.theme.MyApplicationTheme
import com.example.utils.WordImageManager
import com.example.viewmodel.RecordingViewModel
import com.example.viewmodel.RecordingViewModelFactory
import com.example.ui.components.StudioButton
import com.example.ui.components.StudioOutlinedButton

class MainActivity : ComponentActivity() {
  private lateinit var viewModel: RecordingViewModel

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setupHighRefreshRate()

    val database = AppDatabase.getDatabase(this)
    val repository = ProjectRepository(database)
    val factory = RecordingViewModelFactory(application, repository)
    viewModel = ViewModelProvider(this, factory)[RecordingViewModel::class.java]

    setContent {
      val themeMode by viewModel.themeMode.collectAsState()
      val themePaletteId by viewModel.themePaletteId.collectAsState()
      val dynamicColor by viewModel.dynamicColorEnabled.collectAsState()
      val motionPreference by viewModel.motionPreference.collectAsState()
      val systemInDark = isSystemInDarkTheme()
      val useDarkTheme = when (themeMode) {
        "LIGHT" -> false
        "DARK" -> true
        else -> systemInDark
      }

      MyApplicationTheme(
        darkTheme = useDarkTheme,
        dynamicColor = dynamicColor,
        themePaletteId = themePaletteId,
        motionPreference = motionPreference
      ) {
        var micPermissionGranted by remember {
          mutableStateOf(
            ContextCompat.checkSelfPermission(
              this,
              Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
          )
        }
        var hasRequestedPermissionOnce by remember { mutableStateOf(false) }

        fun openAppSettings() {
          val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
          ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          runCatching { startActivity(intent) }
        }

        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
          micPermissionGranted = ContextCompat.checkSelfPermission(
            this@MainActivity,
            Manifest.permission.RECORD_AUDIO
          ) == PackageManager.PERMISSION_GRANTED
        }

        val permissionLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.RequestPermission()
        ) { isGranted ->
          hasRequestedPermissionOnce = true
          micPermissionGranted = isGranted
        }

        LaunchedEffect(Unit) {
          if (!micPermissionGranted) {
            hasRequestedPermissionOnce = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
          }
        }

        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
          if (micPermissionGranted) {
            MainScreen(
              viewModel = viewModel,
              modifier = Modifier.fillMaxSize()
            )
          } else {
            Box(
              modifier = Modifier
                .fillMaxSize()
                .padding(28.dp),
              contentAlignment = Alignment.Center
            ) {
              Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth()
              ) {
                Column(
                  modifier = Modifier.padding(28.dp),
                  horizontalAlignment = Alignment.CenterHorizontally
                ) {
                  PhonAcqLogo(
                    modifier = Modifier.size(72.dp)
                  )
                  Spacer(modifier = Modifier.height(20.dp))
                  Text(
                    text = S.permissions.micRequiredTitle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                  )
                  Spacer(modifier = Modifier.height(12.dp))
                  Text(
                    text = S.permissions.micRequiredMainBody,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    lineHeight = 22.sp
                  )
                  Spacer(modifier = Modifier.height(28.dp))
                  StudioButton(
                    onClick = {
                      val permanentlyDenied = hasRequestedPermissionOnce &&
                        !ActivityCompat.shouldShowRequestPermissionRationale(
                          this@MainActivity,
                          Manifest.permission.RECORD_AUDIO
                        )
                      if (permanentlyDenied) {
                        openAppSettings()
                      } else {
                        hasRequestedPermissionOnce = true
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                      }
                    },
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                  ) {
                    Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(S.permissions.enableMicButton, fontWeight = FontWeight.Bold)
                  }
                  Spacer(modifier = Modifier.height(10.dp))
                  StudioOutlinedButton(
                    onClick = { openAppSettings() },
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().height(46.dp)
                  ) {
                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("前往系统应用设置", fontWeight = FontWeight.SemiBold)
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    val hasMicPermission = ContextCompat.checkSelfPermission(
      this,
      Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED
    val canInterceptVolumeKeys = ::viewModel.isInitialized &&
      hasMicPermission &&
      viewModel.volumeKeyControlEnabled.value &&
      viewModel.currentProject.value != null &&
      viewModel.isRecordingStageActive.value &&
      viewModel.showPhoneticWord.value == null &&
      !viewModel.showGlobalManagement.value &&
      viewModel.textGridViewerSession.value == null
    if (canInterceptVolumeKeys) {
      val actionMode = viewModel.volumeKeyAction.value
      when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> {
          if (event?.repeatCount == 0) {
            if (actionMode == "PREV_NEXT") {
              if (!viewModel.isRecording.value) viewModel.prevWord()
            } else {
              if (viewModel.isRecording.value) {
                viewModel.triggerStopRecording()
              } else {
                viewModel.triggerStartRecording()
              }
            }
          }
          return true
        }
        KeyEvent.KEYCODE_VOLUME_DOWN -> {
          if (event?.repeatCount == 0) {
            if (actionMode == "RECORD_ONLY") {
              if (viewModel.isRecording.value) {
                viewModel.triggerStopRecording()
              } else {
                viewModel.triggerStartRecording()
              }
            } else {
              if (!viewModel.isRecording.value) {
                viewModel.nextWord()
              }
            }
          }
          return true
        }
      }
    }
    return super.onKeyDown(keyCode, event)
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
      WordImageManager.onTrimMemory(level)
    }
  }

  private fun setupHighRefreshRate() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      try {
        val display = display
        val modes = display?.supportedModes
        if (modes != null && modes.isNotEmpty()) {
          val highestMode = modes.maxByOrNull { it.refreshRate }
          highestMode?.let { mode ->
            val layoutParams = window.attributes
            layoutParams.preferredDisplayModeId = mode.modeId
            window.attributes = layoutParams
          }
        }
      } catch (e: Exception) {
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        val modes = display?.supportedModes
        if (modes != null && modes.isNotEmpty()) {
          val highestMode = modes.maxByOrNull { it.refreshRate }
          highestMode?.let { mode ->
            val layoutParams = window.attributes
            layoutParams.preferredDisplayModeId = mode.modeId
            window.attributes = layoutParams
          }
        }
      }
    } else {
      @Suppress("DEPRECATION")
      val display = windowManager.defaultDisplay
      val modes = display?.supportedModes
      if (modes != null && modes.isNotEmpty()) {
        val highestMode = modes.maxByOrNull { it.refreshRate }
        highestMode?.let { mode ->
          val layoutParams = window.attributes
          layoutParams.preferredDisplayModeId = mode.modeId
          window.attributes = layoutParams
        }
      }
    }
  }
}
