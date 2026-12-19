package com.example.ui.theme

import android.app.Activity
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.WindowCompat
import com.example.R
import com.example.ui.components.LocalReducedMotion
import com.example.ui.components.MotionPreference

private val AndroidPhonAcqIpaFontFamily = FontFamily(
  Font(R.font.phonacq_ipa_sans, FontWeight.Light),
  Font(R.font.phonacq_ipa_sans, FontWeight.Normal),
  Font(R.font.phonacq_ipa_sans, FontWeight.Medium),
  Font(R.font.phonacq_ipa_sans_bold, FontWeight.SemiBold),
  Font(R.font.phonacq_ipa_sans_bold, FontWeight.Bold),
  Font(R.font.phonacq_ipa_sans_bold, FontWeight.ExtraBold)
)

private val AndroidPhonAcqTypography = buildPhonAcqTypography(AndroidPhonAcqIpaFontFamily)

private fun readAndroidSystemReducedMotion(context: Context): Boolean = runCatching {
  val scale = Settings.Global.getFloat(
    context.contentResolver,
    Settings.Global.ANIMATOR_DURATION_SCALE,
    1f
  )
  scale <= 0f
}.getOrDefault(false)

@Composable
private fun rememberAndroidSystemReducedMotion(context: Context): Boolean {
  var systemReduced by remember(context) { mutableStateOf(readAndroidSystemReducedMotion(context)) }
  DisposableEffect(context) {
    val resolver = context.contentResolver
    val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
      override fun onChange(selfChange: Boolean) {
        systemReduced = readAndroidSystemReducedMotion(context)
      }
    }
    runCatching {
      resolver.registerContentObserver(uri, false, observer)
    }
    systemReduced = readAndroidSystemReducedMotion(context)
    onDispose {
      runCatching { resolver.unregisterContentObserver(observer) }
    }
  }
  return systemReduced
}

@Composable
fun MyApplicationTheme(
  darkTheme: Boolean = false,
  dynamicColor: Boolean = false,
  themePaletteId: String = PhonAcqThemePalette.STUDIO_BLUE.id,
  motionPreference: String = MotionPreference.SYSTEM,
  content: @Composable () -> Unit,
) {
  val palette = PhonAcqThemePalette.fromId(themePaletteId)
  val context = LocalContext.current
  val systemReducedMotion = rememberAndroidSystemReducedMotion(context)
  val effectiveReducedMotion = MotionPreference.resolveReducedMotion(
    preference = motionPreference,
    systemReducedMotion = systemReducedMotion
  )
  val colorScheme = remember(palette, darkTheme, dynamicColor, context) {
    if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val dyn = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
      dyn.copy(surfaceTint = Color.Transparent)
    } else {
      buildPhonAcqColorScheme(palette = palette, darkTheme = darkTheme)
    }
  }
  val extendedColors = remember(darkTheme) {
    buildPhonAcqExtendedColors(darkTheme = darkTheme)
  }

  val view = LocalView.current
  if (!view.isInEditMode) {
    SideEffect {
      val window = (view.context as? Activity)?.window
      if (window != null) {
        WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
        WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !darkTheme
      }
    }
  }

  MaterialTheme(
    colorScheme = colorScheme,
    typography = AndroidPhonAcqTypography,
    shapes = PhonAcqShapes
  ) {
    CompositionLocalProvider(
      LocalPhoneticFontFamily provides AndroidPhonAcqIpaFontFamily,
      LocalPhonAcqExtendedColors provides extendedColors,
      LocalPhonAcqExtendedShapes provides DefaultPhonAcqExtendedShapes,
      LocalReducedMotion provides effectiveReducedMotion,
      content = content
    )
  }
}
