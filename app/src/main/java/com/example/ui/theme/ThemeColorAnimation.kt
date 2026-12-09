package com.example.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import com.example.ui.components.StudioMotion

/**
 * Compatibility pass-through for Material 3 [ColorScheme].
 *
 * Previously this spawned 34 per-slot `animateColorAsState` instances and replaced
 * `MaterialTheme(colorScheme = ...)` on every frame during theme switches. Because
 * Material 3's `LocalColorScheme` is a `staticCompositionLocalOf`, per-frame replacement
 * invalidated the entire composition tree on every frame (13–26 full-app recompositions
 * per switch). Returning the static target scheme directly keeps theme/palette switches
 * to a single root recomposition.
 */
@Composable
fun ColorScheme.animated(
    @Suppress("UNUSED_PARAMETER") durationMillis: Int = StudioMotion.THEME_MS
): ColorScheme = this
