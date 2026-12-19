package com.example.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.ShufflingMode
import com.example.i18n.S
import com.example.i18n.withArgs
import com.example.ui.theme.buildTabularNumericText
import com.example.ui.theme.tabularNumbers
import com.example.ui.components.DesktopAdaptiveState
import com.example.ui.components.studioClickable
import com.example.ui.components.KeycapBadge
import com.example.ui.components.consumeDialogCardTaps
import com.example.ui.components.PredictiveBackGestureHandler
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioMotion
import com.example.ui.components.StudioRadioRow
import com.example.ui.components.StudioSwitchRow
import com.example.ui.components.TextGridSettingsSection
import com.example.ui.components.predictiveBackLayer
import com.example.ui.components.rememberPredictiveBackVisualState
import com.example.ui.components.rememberStudioInteraction
import com.example.ui.components.studioRotateOn
import com.example.ui.components.studioTactile
import com.example.textgrid.model.TextGridVisualConfig
import com.example.ui.theme.PhonAcqThemePalette
import com.example.utils.TextGridFormatConfig
import com.example.utils.TextGridPreset
import com.example.viewmodel.RecordingViewModel
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.ui.components.StudioButton
import com.example.ui.components.StudioFilledTonalButton
import com.example.ui.components.StudioIconButton
import com.example.ui.components.StudioOutlinedButton
import com.example.ui.components.StudioTextButton
import com.example.ui.components.studioClickable

enum class SettingsMenuGroup {
    CORE_WORKFLOW,
    ACOUSTICS_AND_FORMAT,
    DATA_AND_SYSTEM;

    val title: String
        get() = when (this) {
            CORE_WORKFLOW -> S.settings.groupCoreWorkflow
            ACOUSTICS_AND_FORMAT -> S.settings.groupAcousticsFormat
            DATA_AND_SYSTEM -> S.settings.groupDataSystem
        }
}

enum class SettingsCategory(
    val id: String,
    val group: SettingsMenuGroup,
    val icon: ImageVector,
    val availableInSimpleMode: Boolean
) {
    INTERFACE_MODE(
        id = "interface_mode",
        group = SettingsMenuGroup.CORE_WORKFLOW,
        icon = Icons.Default.AutoAwesome,
        availableInSimpleMode = true
    ),
    RECORDING_CONTROL(
        id = "recording_control",
        group = SettingsMenuGroup.CORE_WORKFLOW,
        icon = Icons.Default.Mic,
        availableInSimpleMode = true
    ),
    DISPLAY_PROMPT(
        id = "display_prompt",
        group = SettingsMenuGroup.CORE_WORKFLOW,
        icon = Icons.Default.TextFields,
        availableInSimpleMode = true
    ),
    MULTI_DEVICE_LINK(
        id = "multi_device_link",
        group = SettingsMenuGroup.CORE_WORKFLOW,
        icon = Icons.Default.Devices,
        availableInSimpleMode = true
    ),
    QUICK_NOTES(
        id = "quick_notes",
        group = SettingsMenuGroup.CORE_WORKFLOW,
        icon = Icons.Default.EditNote,
        availableInSimpleMode = false
    ),
    PRAAT_TEXTGRID(
        id = "praat_textgrid",
        group = SettingsMenuGroup.ACOUSTICS_AND_FORMAT,
        icon = Icons.Default.AccountTree,
        availableInSimpleMode = true
    ),
    AUDIO_HARDWARE(
        id = "audio_hardware",
        group = SettingsMenuGroup.ACOUSTICS_AND_FORMAT,
        icon = Icons.Default.GraphicEq,
        availableInSimpleMode = false
    ),
    EXPORT_STORAGE(
        id = "export_storage",
        group = SettingsMenuGroup.DATA_AND_SYSTEM,
        icon = Icons.Default.FolderZip,
        availableInSimpleMode = true
    ),
    APPEARANCE(
        id = "appearance",
        group = SettingsMenuGroup.DATA_AND_SYSTEM,
        icon = Icons.Default.Palette,
        availableInSimpleMode = true
    ),
    ABOUT(
        id = "about_phonacq",
        group = SettingsMenuGroup.DATA_AND_SYSTEM,
        icon = Icons.Default.Info,
        availableInSimpleMode = true
    );

    val title: String
        get() = when (this) {
            INTERFACE_MODE -> S.settings.catWorkModeTitle
            RECORDING_CONTROL -> S.settings.catRecordingControlTitle
            DISPLAY_PROMPT -> S.settings.catDisplayPromptTitle
            MULTI_DEVICE_LINK -> S.settings.catWirelessTitle
            QUICK_NOTES -> S.settings.catQuickNotesTitle
            PRAAT_TEXTGRID -> S.settings.catTextGridTitle
            AUDIO_HARDWARE -> S.settings.catAcousticInputTitle
            EXPORT_STORAGE -> S.settings.catExportStorageTitle
            APPEARANCE -> S.settings.catThemeAppearanceTitle
            ABOUT -> S.settings.catAboutTitle
        }

    val detailSubtitle: String
        get() = when (this) {
            INTERFACE_MODE -> S.settings.catWorkModeDesc
            RECORDING_CONTROL -> S.settings.catRecordingControlDesc
            DISPLAY_PROMPT -> S.settings.catDisplayPromptDesc
            MULTI_DEVICE_LINK -> S.settings.catWirelessDesc
            QUICK_NOTES -> S.settings.catQuickNotesDesc
            PRAAT_TEXTGRID -> S.settings.catTextGridDesc
            AUDIO_HARDWARE -> S.settings.catAcousticInputDesc
            EXPORT_STORAGE -> S.settings.catExportStorageDesc
            APPEARANCE -> S.settings.catThemeAppearanceDesc
            ABOUT -> S.settings.catAboutDesc
        }

    companion object {
        fun visibleCategories(isSimpleMode: Boolean): List<SettingsCategory> {
            return entries.filter { !isSimpleMode || it.availableInSimpleMode }
        }
    }
}

@Composable
internal fun categoryIconTintPair(category: SettingsCategory): Pair<Color, Color> {
    val cs = MaterialTheme.colorScheme
    return when (category) {
        SettingsCategory.INTERFACE_MODE -> cs.primaryContainer to cs.onPrimaryContainer
        SettingsCategory.RECORDING_CONTROL -> cs.secondaryContainer to cs.onSecondaryContainer
        SettingsCategory.DISPLAY_PROMPT -> cs.tertiaryContainer to cs.onTertiaryContainer
        SettingsCategory.MULTI_DEVICE_LINK -> cs.primaryContainer to cs.primary
        SettingsCategory.QUICK_NOTES -> cs.secondaryContainer.copy(alpha = 0.85f) to cs.onSecondaryContainer
        SettingsCategory.PRAAT_TEXTGRID -> cs.primaryContainer.copy(alpha = 0.85f) to cs.primary
        SettingsCategory.AUDIO_HARDWARE -> cs.tertiaryContainer.copy(alpha = 0.85f) to cs.onTertiaryContainer
        SettingsCategory.EXPORT_STORAGE -> cs.secondaryContainer to cs.onSecondaryContainer
        SettingsCategory.APPEARANCE -> cs.primaryContainer.copy(alpha = 0.75f) to cs.onPrimaryContainer
        SettingsCategory.ABOUT -> cs.tertiaryContainer.copy(alpha = 0.8f) to cs.onTertiaryContainer
    }
}

@Composable
internal fun CategoryDetailHeaderCard(
    category: SettingsCategory,
    trailingAction: (@Composable () -> Unit)? = null
) {
    val colorScheme = MaterialTheme.colorScheme
    val (iconBg, iconFg) = categoryIconTintPair(category)
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = lerp(colorScheme.surfaceContainerLow, colorScheme.primaryContainer, 0.18f),
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = iconBg,
                    modifier = Modifier.size(46.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = category.icon,
                            contentDescription = null,
                            tint = iconFg,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = category.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = colorScheme.onSurface
                    )
                    Text(
                        text = category.detailSubtitle,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = colorScheme.onSurfaceVariant
                    )
                }
            }
            if (trailingAction != null) {
                Spacer(modifier = Modifier.width(12.dp))
                trailingAction()
            }
        }
    }
}

@Composable
internal fun InterfaceModeCategoryContent(
    isSimpleMode: Boolean,
    onSelectSimpleMode: (Boolean) -> Unit
) {
    SettingsGroupCard(title = S.settings.selectWorkModeCardTitle) {
        SettingsUiModeSelectorSection(
            isSimpleMode = isSimpleMode,
            onSelectSimpleMode = onSelectSimpleMode
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecordingControlCategoryContent(
    viewModel: RecordingViewModel,
    isSimpleMode: Boolean
) {
    val isAutoNext by viewModel.autoNextEnabled.collectAsState()
    val silenceDelayMs by viewModel.silenceDelayMs.collectAsState()
    val isPushToTalk by viewModel.pushToTalkEnabled.collectAsState()
    val autoPlayAfterRecord by viewModel.autoPlayAfterRecord.collectAsState()
    val volumeKeyControlEnabled by viewModel.volumeKeyControlEnabled.collectAsState()
    val volumeKeyAction by viewModel.volumeKeyAction.collectAsState()
    val confirmOverwrite by viewModel.confirmOverwriteRecording.collectAsState()
    val maxRetainedTakes by viewModel.maxRetainedTakes.collectAsState()
    val autoAdvanceOnHoldRelease by viewModel.autoAdvanceOnHoldRelease.collectAsState()
    val holdOnQualityIssue by viewModel.holdOnQualityIssue.collectAsState()
    val skipSilenceOnPlayback by viewModel.skipSilenceOnPlayback.collectAsState()

    val currentHabitIndex = when {
        isPushToTalk -> 1
        isAutoNext -> 2
        else -> 0
    }
    var showFineSwitchDetails by remember { mutableStateOf(!isSimpleMode) }

    SettingsGroupCard(title = S.settings.cardRhythmPlaybackTitle) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "常用操作习惯（一键切换）",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StudioFilterChip(
                    selected = currentHabitIndex == 0,
                    onClick = {
                        viewModel.setAutoNextEnabled(false)
                        viewModel.setPushToTalkEnabled(false)
                        viewModel.setAutoAdvanceOnHoldRelease(false)
                    },
                    labelText = "点按开始/结束"
                )
                StudioFilterChip(
                    selected = currentHabitIndex == 1,
                    onClick = {
                        viewModel.setPushToTalkEnabled(true)
                        viewModel.setAutoAdvanceOnHoldRelease(true)
                    },
                    labelText = "按住说话，松手下一词"
                )
                StudioFilterChip(
                    selected = currentHabitIndex == 2,
                    onClick = {
                        viewModel.setAutoNextEnabled(true)
                        viewModel.setAutoAdvanceOnHoldRelease(false)
                    },
                    labelText = "读完停顿自动下一词"
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        if (isSimpleMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .studioClickable { showFineSwitchDetails = !showFineSwitchDetails }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "展开细分操控开关",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary
                )
                Icon(
                    imageVector = Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(18.dp)
                        .studioRotateOn(showFineSwitchDetails)
                )
            }
        }

        AnimatedVisibility(
            visible = !isSimpleMode || showFineSwitchDetails,
            enter = StudioMotion.verticalPanelEnter,
            exit = StudioMotion.verticalPanelExit
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsSwitchRow(
                    title = S.settings.autoNextTitle,
                    subtitle = S.settings.autoNextSub,
                    checked = isAutoNext,
                    onCheckedChange = { viewModel.setAutoNextEnabled(it) }
                )

        if (!isSimpleMode) {
            AnimatedVisibility(
                visible = isAutoNext && !isPushToTalk,
                enter = StudioMotion.verticalPanelEnter,
                exit = StudioMotion.verticalPanelExit
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    var silenceDelayDraft by remember(silenceDelayMs) {
                        mutableFloatStateOf(silenceDelayMs.toFloat())
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(S.settings.silenceDelayLabel, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        SilenceDelayBadge(silenceDelayMs = silenceDelayDraft)
                    }
                    Slider(
                        value = silenceDelayDraft,
                        onValueChange = { silenceDelayDraft = it },
                        onValueChangeFinished = { viewModel.setSilenceDelayMs(silenceDelayDraft.toLong()) },
                        valueRange = 400f..2500f,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        SettingsSwitchRow(
            title = S.settings.holdOnlyTitle,
            subtitle = if (DesktopAdaptiveState.isDesktopPlatform) {
                S.settings.holdOnlyDesktopSub
            } else {
                S.settings.holdOnlyMobileSub
            },
            checked = isPushToTalk,
            onCheckedChange = { viewModel.setPushToTalkEnabled(it) }
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        SettingsSwitchRow(
            title = S.settings.holdReleaseNextTitle,
            subtitle = S.settings.holdReleaseNextSub,
            checked = autoAdvanceOnHoldRelease,
            onCheckedChange = { viewModel.setAutoAdvanceOnHoldRelease(it) }
        )

        AnimatedVisibility(
            visible = !isSimpleMode && autoAdvanceOnHoldRelease,
            enter = StudioMotion.verticalPanelEnter,
            exit = StudioMotion.verticalPanelExit
        ) {
            SettingsSwitchRow(
                title = S.settings.holdOnQualityTitle,
                subtitle = S.settings.holdOnQualitySub,
                checked = holdOnQualityIssue,
                onCheckedChange = { viewModel.setHoldOnQualityIssue(it) }
            )
        }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        SettingsSwitchRow(
            title = S.settings.autoPlayTitle,
            subtitle = S.settings.autoPlaySub,
            checked = autoPlayAfterRecord,
            onCheckedChange = { viewModel.setAutoPlayAfterRecord(it) }
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        SettingsSwitchRow(
            title = "试听跳过头尾静音",
            subtitle = "仅在试听和连续播放时自动跳过开头与结尾空白，原音频文件不做任何裁切以保留声学细节",
            checked = skipSilenceOnPlayback,
            onCheckedChange = { viewModel.setSkipSilenceOnPlayback(it) }
        )
    }

    SettingsGroupCard(title = S.settings.cardAntiMistouchTitle) {
        SettingsSwitchRow(
            title = S.settings.confirmOverwriteTitle,
            subtitle = S.settings.confirmOverwriteSub,
            checked = confirmOverwrite,
            onCheckedChange = { viewModel.setConfirmOverwriteRecording(it) }
        )

        if (!isSimpleMode) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(S.settings.retainTakesTitle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    S.settings.retainTakesSub,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val takeOptions = listOf(
                        1 to S.settings.retain1Take,
                        3 to S.settings.retain3Takes,
                        5 to S.settings.retain5Takes
                    )
                    takeOptions.forEach { (count, label) ->
                        StudioFilterChip(
                            selected = maxRetainedTakes == count,
                            onClick = { viewModel.setMaxRetainedTakes(count) },
                            labelText = label
                        )
                    }
                }
            }
        }
    }

    SettingsGroupCard(
        title = if (DesktopAdaptiveState.isDesktopPlatform) {
            S.settings.cardKeyboardShortcutsTitle
        } else {
            S.settings.cardVolumeKeyTitle
        }
    ) {
        if (DesktopAdaptiveState.isDesktopPlatform) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    S.settings.desktopShortcutsGuide,
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeycapBadge("Space / F9")
                        Text(S.settings.shortcutRecordStop, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeycapBadge("← / →")
                        Text(S.settings.shortcutPrevNext, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeycapBadge("Enter / P")
                        Text(S.settings.shortcutListen, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeycapBadge("F")
                        Text(S.settings.shortcutFlag, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeycapBadge("M")
                        Text(S.settings.shortcutCleanMode, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeycapBadge("Esc")
                        Text(S.settings.shortcutBack, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            SettingsSwitchRow(
                title = S.settings.volumeKeyToggleTitle,
                subtitle = S.settings.volumeKeyToggleSub,
                checked = volumeKeyControlEnabled,
                onCheckedChange = { viewModel.setVolumeKeyControlEnabled(it) }
            )

            AnimatedVisibility(
                visible = volumeKeyControlEnabled,
                enter = StudioMotion.verticalPanelEnter,
                exit = StudioMotion.verticalPanelExit
            ) {
                val volOptions = listOf(
                    "RECORD_NEXT" to S.settings.volumeModeRecordNext,
                    "PREV_NEXT" to S.settings.volumeModePrevNext,
                    "RECORD_ONLY" to S.settings.volumeModeRecordOnly
                )
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    volOptions.forEach { (code, label) ->
                        StudioRadioRow(
                            selected = volumeKeyAction == code,
                            label = label,
                            onClick = { viewModel.setVolumeKeyAction(code) }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DisplayPromptCategoryContent(
    viewModel: RecordingViewModel,
    isSimpleMode: Boolean
) {
    val characterSize by viewModel.characterSize.collectAsState()
    val hideRemarkInCleanMode by viewModel.hideRemarkInCleanMode.collectAsState()
    val carrierSentenceEnabled by viewModel.carrierSentenceEnabled.collectAsState()
    val carrierSentenceTemplate by viewModel.carrierSentenceTemplate.collectAsState()
    val isShuffleEnabled by viewModel.isShuffleEnabled.collectAsState()
    val shufflingMode by viewModel.shufflingMode.collectAsState()
    val keepScreenOn by viewModel.keepScreenOn.collectAsState()

    com.example.ui.components.SuspendDesktopShortcutsWhen(!isSimpleMode && carrierSentenceEnabled)

    var carrierInputDraft by remember { mutableStateOf(carrierSentenceTemplate) }
    LaunchedEffect(carrierSentenceTemplate) {
        if (carrierSentenceTemplate != carrierInputDraft) {
            carrierInputDraft = carrierSentenceTemplate
        }
    }

    SettingsGroupCard(title = S.settings.cardTargetDisplayTitle) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(S.settings.displayFontSizeLabel, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                S.settings.elderFontSizeHint,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val sizes = listOf(
                    "小" to S.settings.sizeChipSmall,
                    "中" to S.settings.sizeChipMedium,
                    "大" to S.settings.sizeChipLarge,
                    "超大" to S.settings.sizeChipExtraLarge
                )
                sizes.forEach { (opt, label) ->
                    StudioFilterChip(
                        selected = characterSize == opt,
                        onClick = { viewModel.setCharacterSize(opt) },
                        labelText = label
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        SettingsSwitchRow(
            title = S.settings.hideRemarksCleanTitle,
            subtitle = S.settings.hideRemarksCleanSub,
            checked = hideRemarkInCleanMode,
            onCheckedChange = { viewModel.setHideRemarkInCleanMode(it) }
        )

        if (!DesktopAdaptiveState.isDesktopPlatform) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            SettingsSwitchRow(
                title = S.settings.keepScreenOnTitle,
                subtitle = S.settings.keepScreenOnSub,
                checked = keepScreenOn,
                onCheckedChange = { viewModel.setKeepScreenOn(it) }
            )
        }
    }

    if (!isSimpleMode) {
        SettingsGroupCard(title = S.settings.cardCarrierOrderTitle) {
            SettingsSwitchRow(
                title = S.settings.showCarrierTitle,
                subtitle = S.settings.showCarrierSub,
                checked = carrierSentenceEnabled,
                onCheckedChange = { viewModel.setCarrierSentenceEnabled(it) }
            )

            AnimatedVisibility(
                visible = carrierSentenceEnabled,
                enter = StudioMotion.verticalPanelEnter,
                exit = StudioMotion.verticalPanelExit
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    val presets = S.settings.presetCarriers
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presets.forEach { preset ->
                            StudioFilterChip(
                                selected = carrierSentenceTemplate == preset,
                                onClick = {
                                    carrierInputDraft = preset
                                    viewModel.setCarrierSentenceTemplate(preset)
                                },
                                labelText = preset
                            )
                        }
                    }
                    OutlinedTextField(
                        value = carrierInputDraft,
                        onValueChange = {
                            carrierInputDraft = it
                            viewModel.setCarrierSentenceTemplate(it)
                        },
                        label = { Text(S.settings.customCarrierLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            SettingsSwitchRow(
                title = S.settings.shuffleTitle,
                subtitle = S.settings.shuffleSub,
                checked = isShuffleEnabled,
                onCheckedChange = { viewModel.toggleShuffle() }
            )

            AnimatedVisibility(
                visible = isShuffleEnabled,
                enter = StudioMotion.verticalPanelEnter,
                exit = StudioMotion.verticalPanelExit
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val shuffleOptions = listOf(
                        ShufflingMode.RANDOM_ALL to S.settings.shuffleRandomAll,
                        ShufflingMode.BLOCK_BALANCED to S.settings.shuffleBlockBalanced
                    )
                    shuffleOptions.forEach { (mode, label) ->
                        StudioFilterChip(
                            selected = shufflingMode == mode,
                            onClick = { viewModel.setShufflingMode(mode) },
                            labelText = label
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickNotesCategoryContent(
    context: Context,
    toneSymbols: List<String>,
    fieldTags: List<String>,
    onAddToneSymbol: (String) -> Unit,
    onRemoveToneSymbol: (String) -> Unit,
    onAddFieldTag: (String) -> Unit,
    onRemoveFieldTag: (String) -> Unit,
    onResetDefaults: () -> Unit,
    ipaInitials: List<String> = RecordingViewModel.DEFAULT_DIALECT_IPA_INITIALS,
    ipaFinals: List<String> = RecordingViewModel.DEFAULT_DIALECT_IPA_FINALS,
    onAddIpaInitial: (String) -> Unit = {},
    onRemoveIpaInitial: (String) -> Unit = {},
    onAddIpaFinal: (String) -> Unit = {},
    onRemoveIpaFinal: (String) -> Unit = {}
) {
    var newToneInput by remember { mutableStateOf("") }
    var newInitialInput by remember { mutableStateOf("") }
    var newFinalInput by remember { mutableStateOf("") }
    var newTagInput by remember { mutableStateOf("") }

    SettingsGroupCard(title = S.settings.cardToneSymbolsTitle.withArgs("count" to toneSymbols.size)) {
        Text(
            text = S.settings.toneSymbolsIntro,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (toneSymbols.isEmpty()) {
            Text(S.settings.emptyToneSymbolsHint, fontSize = 13.sp, color = MaterialTheme.colorScheme.outline)
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                toneSymbols.forEach { sym ->
                    val displaySym = com.example.ui.theme.formatQuickNoteSymbolForDisplay(sym)
                    StudioFilterChip(
                        selected = false,
                        onClick = { onRemoveToneSymbol(sym) },
                        labelText = displaySym,
                        showCheckmark = false,
                        trailingIcon = {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = S.settings.deleteSymbolDesc.withArgs("symbol" to displaySym),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = newToneInput,
                onValueChange = { newToneInput = it },
                placeholder = { Text(S.settings.addSymbolPlaceholder, fontSize = 13.sp) },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.weight(1f)
            )
            StudioFilledTonalButton(
                onClick = {
                    if (newToneInput.isNotBlank()) {
                        onAddToneSymbol(newToneInput)
                        newToneInput = ""
                    }
                },
                enabled = newToneInput.isNotBlank(),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
            ) {
                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    SettingsGroupCard(title = S.settings.cardIpaInitialsTitle.withArgs("count" to ipaInitials.size)) {
        Text(
            text = S.settings.ipaInitialsIntro,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (ipaInitials.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ipaInitials.forEach { sym ->
                    val displaySym = com.example.ui.theme.formatQuickNoteSymbolForDisplay(sym)
                    StudioFilterChip(
                        selected = false,
                        onClick = { onRemoveIpaInitial(sym) },
                        labelText = displaySym,
                        showCheckmark = false,
                        trailingIcon = {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = S.settings.deleteSymbolDesc.withArgs("symbol" to displaySym),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = newInitialInput,
                onValueChange = { newInitialInput = it },
                placeholder = { Text(S.settings.addIpaInitialPlaceholder, fontSize = 13.sp) },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.weight(1f)
            )
            StudioFilledTonalButton(
                onClick = {
                    if (newInitialInput.isNotBlank()) {
                        onAddIpaInitial(newInitialInput)
                        newInitialInput = ""
                    }
                },
                enabled = newInitialInput.isNotBlank(),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
            ) {
                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    SettingsGroupCard(title = S.settings.cardIpaFinalsTitle.withArgs("count" to ipaFinals.size)) {
        Text(
            text = S.settings.ipaFinalsIntro,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (ipaFinals.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ipaFinals.forEach { sym ->
                    val displaySym = com.example.ui.theme.formatQuickNoteSymbolForDisplay(sym)
                    StudioFilterChip(
                        selected = false,
                        onClick = { onRemoveIpaFinal(sym) },
                        labelText = displaySym,
                        showCheckmark = false,
                        trailingIcon = {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = S.settings.deleteSymbolDesc.withArgs("symbol" to displaySym),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = newFinalInput,
                onValueChange = { newFinalInput = it },
                placeholder = { Text(S.settings.addIpaFinalPlaceholder, fontSize = 13.sp) },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.weight(1f)
            )
            StudioFilledTonalButton(
                onClick = {
                    if (newFinalInput.isNotBlank()) {
                        onAddIpaFinal(newFinalInput)
                        newFinalInput = ""
                    }
                },
                enabled = newFinalInput.isNotBlank(),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
            ) {
                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    SettingsGroupCard(title = S.settings.cardFieldTagsTitle.withArgs("count" to fieldTags.size)) {
        Text(
            text = S.settings.fieldTagsIntro,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (fieldTags.isEmpty()) {
            Text(S.settings.emptyFieldTagsHint, fontSize = 13.sp, color = MaterialTheme.colorScheme.outline)
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                fieldTags.forEach { tag ->
                    StudioFilterChip(
                        selected = false,
                        onClick = { onRemoveFieldTag(tag) },
                        labelText = tag,
                        showCheckmark = false,
                        trailingIcon = {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = S.settings.deleteTagDesc.withArgs("tag" to tag),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = newTagInput,
                onValueChange = { newTagInput = it },
                placeholder = { Text(S.settings.addTagPlaceholder, fontSize = 13.sp) },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.weight(1f)
            )
            StudioFilledTonalButton(
                onClick = {
                    if (newTagInput.isNotBlank()) {
                        onAddFieldTag(newTagInput)
                        newTagInput = ""
                    }
                },
                enabled = newTagInput.isNotBlank(),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
            ) {
                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            StudioOutlinedButton(
                onClick = {
                    onResetDefaults()
                    Toast.makeText(context, S.settings.restoredDefaultQuickNotesToast, Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.testTag("quick_note_reset_defaults_inline_button")
            ) {
                Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(S.settings.restoreDefaultQuickNotesBtn, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PraatTextGridCategoryContent(
    isSimpleMode: Boolean,
    textGridConfig: TextGridFormatConfig,
    visualConfig: TextGridVisualConfig = TextGridVisualConfig(),
    onSelectPreset: (TextGridPreset) -> Unit,
    onUpdateConfig: (TextGridFormatConfig) -> Unit,
    onUpdateVisualConfig: (TextGridVisualConfig) -> Unit = {},
    onSwitchToAdvancedMode: () -> Unit,
    onCustomInputActiveChange: (Boolean) -> Unit
) {
    TextGridSettingsSection(
        config = textGridConfig,
        visualConfig = visualConfig,
        isSimpleMode = isSimpleMode,
        onSelectPreset = onSelectPreset,
        onUpdateConfig = onUpdateConfig,
        onUpdateVisualConfig = onUpdateVisualConfig,
        onSwitchToAdvancedMode = onSwitchToAdvancedMode,
        onCustomInputActiveChange = onCustomInputActiveChange
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AudioHardwareCategoryContent(
    viewModel: RecordingViewModel
) {
    val vadThreshold by viewModel.vadThreshold.collectAsState()
    val lowVolumeThreshold by viewModel.lowVolumeThreshold.collectAsState()
    val creakySensitivity by viewModel.creakySensitivity.collectAsState()
    val sampleRateHz by viewModel.sampleRateHz.collectAsState()
    val audioSourceStrategy by viewModel.audioSourceStrategy.collectAsState()
    val preRollEnabled by viewModel.preRollEnabled.collectAsState()

    var vadThresholdDraft by remember(vadThreshold) { mutableFloatStateOf(vadThreshold) }
    var lowVolumeThresholdDraft by remember(lowVolumeThreshold) { mutableFloatStateOf(lowVolumeThreshold) }

    SettingsGroupCard(title = S.settings.cardVadQualityTitle) {
        // 自动翻页收音灵敏度
        val activePreset = when {
            vadThresholdDraft <= 850f -> "高灵敏"
            vadThresholdDraft >= 1650f -> "抗噪"
            else -> "标准"
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(S.settings.autoNextVadSensitivityTitle, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                ) {
                    Text(
                        S.settings.displayVadPreset(activePreset),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("高灵敏", "标准", "抗噪").forEach { preset ->
                    StudioFilterChip(
                        selected = activePreset == preset,
                        onClick = { viewModel.applyVadSensitivityPreset(preset) },
                        labelText = S.settings.displayVadPreset(preset)
                    )
                }
            }
            Text(
                S.settings.vadSensitivityHint,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Slider(
                value = vadThresholdDraft,
                onValueChange = { vadThresholdDraft = it },
                onValueChangeFinished = { viewModel.setVadThreshold(vadThresholdDraft) },
                valueRange = 200f..3000f,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        // 声音偏小提醒门槛
        val lowVolLevelLabel = when {
            lowVolumeThresholdDraft < 400f -> "宽松"
            lowVolumeThresholdDraft > 950f -> "严格"
            else -> "适中"
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(S.settings.lowVolumeThresholdTitle, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                ) {
                    Text(
                        lowVolLevelLabel,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            Text(
                S.settings.lowVolumeThresholdHint,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Slider(
                value = lowVolumeThresholdDraft,
                onValueChange = { lowVolumeThresholdDraft = it },
                onValueChangeFinished = { viewModel.setLowVolumeThreshold(lowVolumeThresholdDraft) },
                valueRange = 150f..2500f,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        // 气泡音/沙哑提醒
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(S.settings.creakyReminderTitle, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            Text(
                S.settings.creakyReminderHint,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("低", "中", "高", "关闭").forEach { option ->
                    StudioFilterChip(
                        selected = creakySensitivity == option,
                        onClick = { viewModel.setCreakySensitivity(option) },
                        labelText = S.settings.displayCreakyOption(option)
                    )
                }
            }
        }
    }

    SettingsGroupCard(title = S.settings.cardMicSamplingTitle) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(S.settings.sampleRateTitle, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val rates = listOf(
                    44100 to S.settings.sampleRate44kRec,
                    48000 to S.settings.sampleRate48kExt,
                    22050 to "22.05 kHz"
                )
                rates.forEach { (rate, label) ->
                    StudioFilterChip(
                        selected = sampleRateHz == rate,
                        onClick = { viewModel.setSampleRateHz(rate) },
                        labelText = label
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(S.settings.micInputModeTitle, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            Text(
                S.settings.micInputModeHint,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val sources = listOf(
                    "VOICE_RECOGNITION" to S.settings.micOptVoiceRecognition,
                    "UNPROCESSED" to S.settings.micOptUnprocessed,
                    "MIC" to if (DesktopAdaptiveState.isDesktopPlatform) S.settings.micOptMicDesktop else S.settings.micOptMicMobile
                )
                sources.forEach { (src, label) ->
                    StudioFilterChip(
                        selected = audioSourceStrategy == src,
                        onClick = { viewModel.setAudioSourceStrategy(src) },
                        labelText = label
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        SettingsSwitchRow(
            title = S.settings.onsetPreRollTitle,
            subtitle = S.settings.onsetPreRollSub,
            checked = preRollEnabled,
            onCheckedChange = { viewModel.setPreRollEnabled(it) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExportStorageCategoryContent(
    context: Context,
    viewModel: RecordingViewModel,
    isSimpleMode: Boolean,
    storageSizeText: String,
    isImportingBackupZip: Boolean,
    onLaunchImportBackupZip: () -> Unit,
    onStorageMutated: () -> Unit,
    onOpenRecordingsCleanup: () -> Unit
) {
    val exportNamingStyle by viewModel.exportNamingStyle.collectAsState()
    val exportFolderPerSpeaker by viewModel.exportFolderPerSpeaker.collectAsState()
    val exportAppendNoteToFileName by viewModel.exportAppendNoteToFileName.collectAsState()
    val coroutineScope = rememberCoroutineScope()

    if (!isSimpleMode) {
        SettingsGroupCard(title = S.settings.cardExportNamingTitle) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(S.settings.exportFilenameFormatTitle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                val namingOptions = listOf(
                    "CODE_INDEX_WORD" to S.settings.namingOptCodeDesc,
                    "NAME_INDEX_WORD" to S.settings.namingOptNameDesc,
                    "INDEX_WORD" to S.settings.namingOptIndexDesc
                )
                namingOptions.forEach { (style, label) ->
                    StudioRadioRow(
                        selected = exportNamingStyle == style,
                        label = label,
                        onClick = { viewModel.setExportNamingStyle(style) }
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            SettingsSwitchRow(
                title = S.settings.folderPerSpeakerTitle,
                subtitle = S.settings.folderPerSpeakerSub,
                checked = exportFolderPerSpeaker,
                onCheckedChange = { viewModel.setExportFolderPerSpeaker(it) }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            SettingsSwitchRow(
                title = S.settings.appendNoteToFileNameTitle,
                subtitle = S.settings.appendNoteToFileNameSub,
                checked = exportAppendNoteToFileName,
                onCheckedChange = { viewModel.setExportAppendNoteToFileName(it) }
            )
        }
    }

    SettingsGroupCard(title = S.settings.cardStorageTitle) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    S.settings.usedSpaceLine.withArgs("size" to storageSizeText),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    S.settings.cleanCacheNote,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    S.settings.importBackupZipHint,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StudioFilledTonalButton(
                    onClick = {
                        if (!isImportingBackupZip) {
                            onLaunchImportBackupZip()
                        }
                    },
                    enabled = !isImportingBackupZip,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("settings_import_backup_zip_button")
                ) {
                    if (isImportingBackupZip) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(S.project.importingProject, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    } else {
                        Icon(Icons.Default.FolderZip, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(S.settings.importBackupZipButton, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                StudioOutlinedButton(
                    onClick = {
                        coroutineScope.launch {
                            withContext(Dispatchers.IO) {
                                val cacheExports = File(context.cacheDir, "exports")
                                cacheExports.deleteRecursively()
                            }
                            onStorageMutated()
                            Toast.makeText(context, S.settings.cleanedCacheToast, Toast.LENGTH_SHORT).show()
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("simple_clear_cache_button")
                ) {
                    Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(S.settings.cleanCacheButton, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
                if (!isSimpleMode) {
                    StudioFilledTonalButton(
                        onClick = onOpenRecordingsCleanup,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(S.settings.manageRecordingsSpeakersButton, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppearanceCategoryContent(
    viewModel: RecordingViewModel
) {
    val themeMode by viewModel.themeMode.collectAsState()
    val themePaletteId by viewModel.themePaletteId.collectAsState()
    val dynamicColor by viewModel.dynamicColorEnabled.collectAsState()
    val motionPreference by viewModel.motionPreference.collectAsState()
    val systemDark = isSystemInDarkTheme()
    val previewDark = when (themeMode) {
        "LIGHT" -> false
        "DARK" -> true
        else -> systemDark
    }
    val useBuiltInPaletteSelected = DesktopAdaptiveState.isDesktopPlatform || !dynamicColor

    SettingsGroupCard(title = S.settings.cardThemeTitle) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val themes = listOf(
                "SYSTEM" to S.settings.themeOptSystem,
                "LIGHT" to S.settings.themeOptLight,
                "DARK" to S.settings.themeOptDark
            )
            themes.forEach { (mode, label) ->
                StudioFilterChip(
                    selected = themeMode == mode,
                    onClick = { viewModel.setThemeMode(mode) },
                    labelText = label
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = S.settings.themePaletteTitle,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = S.settings.themePaletteSubtitle,
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PhonAcqThemePalette.entries.forEach { palette ->
                    val isSelected = useBuiltInPaletteSelected && themePaletteId == palette.id
                    ThemePaletteSwatchCard(
                        palette = palette,
                        label = S.settings.displayThemePalette(palette.id),
                        previewDark = previewDark,
                        selected = isSelected,
                        onClick = {
                            if (!DesktopAdaptiveState.isDesktopPlatform && dynamicColor) {
                                viewModel.setDynamicColorEnabled(false)
                            }
                            viewModel.setThemePaletteId(palette.id)
                        }
                    )
                }
            }
        }

        if (!DesktopAdaptiveState.isDesktopPlatform) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            SettingsSwitchRow(
                title = S.settings.dynamicColorTitle,
                subtitle = S.settings.dynamicColorSub,
                checked = dynamicColor,
                onCheckedChange = { viewModel.setDynamicColorEnabled(it) }
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = S.settings.motionPreferenceTitle,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = S.settings.motionPreferenceSubtitle,
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val motionOptions = listOf(
                    Triple(com.example.ui.components.MotionPreference.SYSTEM, S.settings.motionOptSystem, "motion_pref_system"),
                    Triple(com.example.ui.components.MotionPreference.REDUCED, S.settings.motionOptReduced, "motion_pref_reduced"),
                    Triple(com.example.ui.components.MotionPreference.FULL, S.settings.motionOptFull, "motion_pref_full")
                )
                motionOptions.forEach { (pref, label, tag) ->
                    StudioFilterChip(
                        selected = motionPreference == pref,
                        onClick = { viewModel.setMotionPreference(pref) },
                        labelText = label,
                        modifier = Modifier.testTag(tag)
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemePaletteSwatchCard(
    palette: PhonAcqThemePalette,
    label: String,
    previewDark: Boolean,
    selected: Boolean,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val (swatchPrimary, swatchContainer, swatchTertiary) = remember(palette, previewDark) {
        palette.previewSwatches(previewDark)
    }
    val (interactionSource, isHoveredState) = rememberStudioInteraction()
    val isHovered by isHoveredState

    val cardBg by animateColorAsState(
        targetValue = when {
            selected -> lerp(cs.surface, cs.primaryContainer, if (isHovered) 0.65f else 0.48f)
            isHovered -> lerp(cs.surface, cs.primaryContainer, 0.25f)
            else -> cs.surface
        },
        animationSpec = StudioMotion.microTween(),
        label = "PaletteCardBg"
    )
    val cardBorder by animateColorAsState(
        targetValue = when {
            selected -> cs.primary
            isHovered -> cs.primary.copy(alpha = 0.55f)
            else -> cs.outlineVariant.copy(alpha = 0.75f)
        },
        animationSpec = StudioMotion.microTween(),
        label = "PaletteCardBorder"
    )
    val labelColor by animateColorAsState(
        targetValue = when {
            selected -> cs.onPrimaryContainer
            isHovered -> cs.primary
            else -> cs.onSurface
        },
        animationSpec = StudioMotion.microTween(),
        label = "PaletteCardLabel"
    )

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = cardBg,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, cardBorder),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        modifier = Modifier
            .width(104.dp)
            .height(72.dp)
            .studioTactile(interactionSource, pressScale = 0.96f)
            .clip(MaterialTheme.shapes.medium)
            .hoverable(interactionSource)
            .pointerHoverIcon(PointerIcon.Hand)
            .studioClickable(
                shape = MaterialTheme.shapes.medium,
                interactionSource = interactionSource,
                onClick = onClick
            )
            .testTag("settings_palette_${palette.id.lowercase()}")
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 9.dp)
        ) {
            if (selected) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(cs.primary)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = S.settings.currentCheckDesc,
                        tint = cs.onPrimary,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.Start
            ) {
                // Tri-swatch preview dots (primary / secondaryContainer / tertiary)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((-4).dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(swatchPrimary)
                            .border(1.5.dp, cs.surface, CircleShape)
                    )
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(swatchContainer)
                            .border(1.5.dp, cs.surface, CircleShape)
                    )
                    Box(
                        modifier = Modifier
                            .size(15.dp)
                            .clip(CircleShape)
                            .background(swatchTertiary)
                            .border(1.5.dp, cs.surface, CircleShape)
                    )
                }

                Text(
                    text = label,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = labelColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
fun SettingsGroupCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    StudioSwitchRow(
        title = title,
        subtitle = subtitle,
        checked = checked,
        onCheckedChange = onCheckedChange
    )
}

private data class ModeFeatureTag(
    val icon: ImageVector,
    val label: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsUiModeSelectorSection(
    isSimpleMode: Boolean,
    onSelectSimpleMode: (Boolean) -> Unit
) {
    val simpleFeatures = remember(S.settings) {
        listOf(
            ModeFeatureTag(Icons.Default.EditNote, S.settings.tagSimpleImport),
            ModeFeatureTag(Icons.Default.GraphicEq, S.settings.tagSimpleMeter),
            ModeFeatureTag(Icons.Default.FolderZip, S.settings.tagSimpleZip)
        )
    }
    val advancedFeatures = remember(S.settings) {
        listOf(
            ModeFeatureTag(Icons.Default.Insights, S.settings.tagAdvToneFormant),
            ModeFeatureTag(Icons.Default.History, S.settings.tagAdvTakesIpa),
            ModeFeatureTag(Icons.Default.Tune, "Praat / PhonTracer")
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val useSideBySide = maxWidth >= 500.dp
            if (useSideBySide) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SettingsModeOptionCard(
                        title = S.settings.modeSimpleCardTitle,
                        tagline = S.settings.modeSimpleCardTagline,
                        description = S.settings.modeSimpleCardDesc,
                        icon = Icons.Default.AutoAwesome,
                        features = simpleFeatures,
                        selected = isSimpleMode,
                        onClick = { onSelectSimpleMode(true) },
                        testTag = "settings_mode_simple",
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                    SettingsModeOptionCard(
                        title = S.settings.modeAdvCardTitle,
                        tagline = S.settings.modeAdvCardTagline,
                        description = S.settings.modeAdvCardDesc,
                        icon = Icons.Default.Analytics,
                        features = advancedFeatures,
                        selected = !isSimpleMode,
                        onClick = { onSelectSimpleMode(false) },
                        testTag = "settings_mode_advanced",
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SettingsModeOptionCard(
                        title = S.settings.modeSimpleCardTitle,
                        tagline = S.settings.modeSimpleCardTagline,
                        description = S.settings.modeSimpleCardDesc,
                        icon = Icons.Default.AutoAwesome,
                        features = simpleFeatures,
                        selected = isSimpleMode,
                        onClick = { onSelectSimpleMode(true) },
                        testTag = "settings_mode_simple",
                        modifier = Modifier.fillMaxWidth()
                    )
                    SettingsModeOptionCard(
                        title = S.settings.modeAdvCardTitle,
                        tagline = S.settings.modeAdvCardTagline,
                        description = S.settings.modeAdvCardDesc,
                        icon = Icons.Default.Analytics,
                        features = advancedFeatures,
                        selected = !isSimpleMode,
                        onClick = { onSelectSimpleMode(false) },
                        testTag = "settings_mode_advanced",
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.VerifiedUser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = S.settings.modeSwitchInstantNote,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 16.sp
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsModeOptionCard(
    title: String,
    tagline: String,
    description: String,
    icon: ImageVector,
    features: List<ModeFeatureTag>,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val (interactionSource, isHoveredState) = rememberStudioInteraction()
    val isHovered by isHoveredState
    val isPressed by interactionSource.collectIsPressedAsState()
    val colorScheme = MaterialTheme.colorScheme

    val containerColor by animateColorAsState(
        targetValue = when {
            selected && isHovered -> lerp(colorScheme.surface, colorScheme.primaryContainer, 0.48f)
            selected -> lerp(colorScheme.surface, colorScheme.primaryContainer, 0.34f)
            isHovered -> lerp(colorScheme.surface, colorScheme.primaryContainer, 0.18f)
            else -> colorScheme.surface
        },
        animationSpec = StudioMotion.shortInTween(),
        label = "ModeCardBg"
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            selected -> colorScheme.primary
            isHovered -> colorScheme.primary.copy(alpha = 0.55f)
            else -> colorScheme.outlineVariant.copy(alpha = 0.65f)
        },
        animationSpec = StudioMotion.shortInTween(),
        label = "ModeCardBorder"
    )
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.985f else 1f,
        animationSpec = StudioMotion.tactileSpring(),
        label = "ModeCardScale"
    )
    val accentGlowColor = colorScheme.primary.copy(alpha = if (selected) 0.08f else 0f)

    Surface(
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = BorderStroke(if (selected) 1.6.dp else 1.dp, borderColor),
        shadowElevation = 0.dp,
        tonalElevation = if (selected) 2.dp else 0.dp,
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(MaterialTheme.shapes.large)
            .drawBehind {
                if (selected) {
                    drawRect(
                        brush = Brush.linearGradient(
                            colors = listOf(accentGlowColor, Color.Transparent),
                            start = Offset.Zero,
                            end = Offset(size.width * 0.85f, size.height * 0.85f)
                        )
                    )
                }
            }
            .hoverable(interactionSource)
            .pointerHoverIcon(PointerIcon.Hand)
            .studioClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick
            )
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (selected) {
                                colorScheme.primary
                            } else {
                                colorScheme.surfaceContainerHighest.copy(alpha = 0.8f)
                            },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = if (selected) {
                                        colorScheme.onPrimary
                                    } else {
                                        colorScheme.primary
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                text = title,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = colorScheme.onSurface
                            )
                            Text(
                                text = tagline,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selected) colorScheme.primary else colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (selected) {
                        Surface(
                            shape = CircleShape,
                            color = colorScheme.primaryContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = S.settings.currentCheckDesc,
                                    tint = colorScheme.primary,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = S.settings.currentBadge,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .border(
                                    width = 1.5.dp,
                                    color = if (isHovered) colorScheme.primary else colorScheme.outlineVariant,
                                    shape = CircleShape
                                )
                        )
                    }
                }

                Text(
                    text = description,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = colorScheme.onSurface.copy(alpha = 0.86f)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                features.forEach { feat ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = if (selected) {
                            colorScheme.surface.copy(alpha = 0.82f)
                        } else {
                            colorScheme.surfaceContainerLow
                        },
                        border = BorderStroke(
                            width = 0.8.dp,
                            color = if (selected) {
                                colorScheme.primary.copy(alpha = 0.25f)
                            } else {
                                colorScheme.outlineVariant.copy(alpha = 0.45f)
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = feat.icon,
                                contentDescription = null,
                                tint = if (selected) {
                                    colorScheme.primary
                                } else {
                                    colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(12.5.dp)
                            )
                            Text(
                                text = feat.label,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (selected) {
                                    colorScheme.onSurface
                                } else {
                                    colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun QuickNoteCustomizationDialog(
    toneSymbols: List<String>,
    fieldTags: List<String>,
    onAddToneSymbol: (String) -> Unit,
    onRemoveToneSymbol: (String) -> Unit,
    onAddFieldTag: (String) -> Unit,
    onRemoveFieldTag: (String) -> Unit,
    onResetDefaults: () -> Unit,
    onDismiss: () -> Unit,
    ipaInitials: List<String> = RecordingViewModel.DEFAULT_DIALECT_IPA_INITIALS,
    ipaFinals: List<String> = RecordingViewModel.DEFAULT_DIALECT_IPA_FINALS,
    onAddIpaInitial: (String) -> Unit = {},
    onRemoveIpaInitial: (String) -> Unit = {},
    onAddIpaFinal: (String) -> Unit = {},
    onRemoveIpaFinal: (String) -> Unit = {}
) {
    com.example.ui.components.StudioModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        com.example.ui.components.StudioDialogEnterAnimation(
            modifier = Modifier
                .fillMaxSize()
                .consumeDialogCardTaps()
        ) {
            QuickNoteCustomizationScreen(
                toneSymbols = toneSymbols,
                fieldTags = fieldTags,
                onAddToneSymbol = onAddToneSymbol,
                onRemoveToneSymbol = onRemoveToneSymbol,
                onAddFieldTag = onAddFieldTag,
                onRemoveFieldTag = onRemoveFieldTag,
                onResetDefaults = onResetDefaults,
                onBack = onDismiss,
                ipaInitials = ipaInitials,
                ipaFinals = ipaFinals,
                onAddIpaInitial = onAddIpaInitial,
                onRemoveIpaInitial = onRemoveIpaInitial,
                onAddIpaFinal = onAddIpaFinal,
                onRemoveIpaFinal = onRemoveIpaFinal,
                enablePredictiveBack = false
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun QuickNoteCustomizationScreen(
    toneSymbols: List<String>,
    fieldTags: List<String>,
    onAddToneSymbol: (String) -> Unit,
    onRemoveToneSymbol: (String) -> Unit,
    onAddFieldTag: (String) -> Unit,
    onRemoveFieldTag: (String) -> Unit,
    onResetDefaults: () -> Unit,
    onBack: () -> Unit,
    ipaInitials: List<String> = RecordingViewModel.DEFAULT_DIALECT_IPA_INITIALS,
    ipaFinals: List<String> = RecordingViewModel.DEFAULT_DIALECT_IPA_FINALS,
    onAddIpaInitial: (String) -> Unit = {},
    onRemoveIpaInitial: (String) -> Unit = {},
    onAddIpaFinal: (String) -> Unit = {},
    onRemoveIpaFinal: (String) -> Unit = {},
    enablePredictiveBack: Boolean = true
) {
    com.example.ui.components.SuspendDesktopShortcutsWhen(true)
    val quickNoteBackState = rememberPredictiveBackVisualState()
    if (enablePredictiveBack) {
        PredictiveBackGestureHandler(
            enabled = true,
            state = quickNoteBackState
        ) {
            onBack()
        }
    }

    var newToneInput by remember { mutableStateOf("") }
    var newInitialInput by remember { mutableStateOf("") }
    var newFinalInput by remember { mutableStateOf("") }
    var newTagInput by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.EditNote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = S.settings.customQuickNotesPageTitle,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp
                        )
                    }
                },
                navigationIcon = {
                    StudioIconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("quick_note_editor_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = S.settings.backDesc
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StudioTextButton(
                        onClick = onResetDefaults,
                        modifier = Modifier.testTag("quick_note_reset_defaults_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(S.settings.restoreDefaultItemsBtn, fontWeight = FontWeight.SemiBold)
                    }
                    StudioButton(
                        onClick = onBack,
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
                        modifier = Modifier.testTag("quick_note_done_button")
                    ) {
                        Text(S.common.done, fontWeight = FontWeight.Bold)
                    }
                }
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier
            .fillMaxSize()
            .predictiveBackLayer(quickNoteBackState)
            .testTag("quick_note_customization_screen")
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 840.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = S.settings.customQuickNotesIntro,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 19.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }

                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = S.settings.toneSymbolsSectionTitle.withArgs("count" to toneSymbols.size),
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (toneSymbols.isEmpty()) {
                            Text(S.settings.emptyToneSymbolsHintBottom, fontSize = 13.sp, color = MaterialTheme.colorScheme.outline)
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                toneSymbols.forEach { sym ->
                                    val displaySym = com.example.ui.theme.formatQuickNoteSymbolForDisplay(sym)
                                    StudioFilterChip(
                                        selected = false,
                                        onClick = { onRemoveToneSymbol(sym) },
                                        labelText = displaySym,
                                        showCheckmark = false,
                                        trailingIcon = {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = S.settings.deleteSymbolDesc.withArgs("symbol" to displaySym),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = newToneInput,
                                onValueChange = { newToneInput = it },
                                placeholder = { Text(S.settings.addSymbolPlaceholder, fontSize = 13.sp) },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.weight(1f)
                            )
                            StudioFilledTonalButton(
                                onClick = {
                                    if (newToneInput.isNotBlank()) {
                                        onAddToneSymbol(newToneInput)
                                        newToneInput = ""
                                    }
                                },
                                enabled = newToneInput.isNotBlank(),
                                shape = MaterialTheme.shapes.medium,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
                            ) {
                                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = S.settings.cardIpaInitialsTitle.withArgs("count" to ipaInitials.size),
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (ipaInitials.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                ipaInitials.forEach { sym ->
                                    val displaySym = com.example.ui.theme.formatQuickNoteSymbolForDisplay(sym)
                                    StudioFilterChip(
                                        selected = false,
                                        onClick = { onRemoveIpaInitial(sym) },
                                        labelText = displaySym,
                                        showCheckmark = false,
                                        trailingIcon = {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = S.settings.deleteSymbolDesc.withArgs("symbol" to displaySym),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = newInitialInput,
                                onValueChange = { newInitialInput = it },
                                placeholder = { Text(S.settings.addIpaInitialPlaceholder, fontSize = 13.sp) },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.weight(1f)
                            )
                            StudioFilledTonalButton(
                                onClick = {
                                    if (newInitialInput.isNotBlank()) {
                                        onAddIpaInitial(newInitialInput)
                                        newInitialInput = ""
                                    }
                                },
                                enabled = newInitialInput.isNotBlank(),
                                shape = MaterialTheme.shapes.medium,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
                            ) {
                                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = S.settings.cardIpaFinalsTitle.withArgs("count" to ipaFinals.size),
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (ipaFinals.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                ipaFinals.forEach { sym ->
                                    val displaySym = com.example.ui.theme.formatQuickNoteSymbolForDisplay(sym)
                                    StudioFilterChip(
                                        selected = false,
                                        onClick = { onRemoveIpaFinal(sym) },
                                        labelText = displaySym,
                                        showCheckmark = false,
                                        trailingIcon = {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = S.settings.deleteSymbolDesc.withArgs("symbol" to displaySym),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = newFinalInput,
                                onValueChange = { newFinalInput = it },
                                placeholder = { Text(S.settings.addIpaFinalPlaceholder, fontSize = 13.sp) },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.weight(1f)
                            )
                            StudioFilledTonalButton(
                                onClick = {
                                    if (newFinalInput.isNotBlank()) {
                                        onAddIpaFinal(newFinalInput)
                                        newFinalInput = ""
                                    }
                                },
                                enabled = newFinalInput.isNotBlank(),
                                shape = MaterialTheme.shapes.medium,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
                            ) {
                                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = S.settings.fieldTagsSectionTitle.withArgs("count" to fieldTags.size),
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (fieldTags.isEmpty()) {
                            Text(S.settings.emptyFieldTagsHintBottom, fontSize = 13.sp, color = MaterialTheme.colorScheme.outline)
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                fieldTags.forEach { tag ->
                                    StudioFilterChip(
                                        selected = false,
                                        onClick = { onRemoveFieldTag(tag) },
                                        labelText = tag,
                                        showCheckmark = false,
                                        trailingIcon = {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = S.settings.deleteTagDesc.withArgs("tag" to tag),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = newTagInput,
                                onValueChange = { newTagInput = it },
                                placeholder = { Text(S.settings.addTagPlaceholder, fontSize = 13.sp) },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.weight(1f)
                            )
                            StudioFilledTonalButton(
                                onClick = {
                                    if (newTagInput.isNotBlank()) {
                                        onAddFieldTag(newTagInput)
                                        newTagInput = ""
                                    }
                                },
                                enabled = newTagInput.isNotBlank(),
                                shape = MaterialTheme.shapes.medium,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
                            ) {
                                Text(S.common.add, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
internal fun SilenceDelayBadge(
    silenceDelayMs: Float,
    modifier: Modifier = Modifier
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val badgeMinWidth = (44f * fontScale).dp + 16.dp
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
        modifier = modifier.defaultMinSize(minWidth = badgeMinWidth)
    ) {
        Text(
            text = buildTabularNumericText(
                S.settings.silenceDelaySecFormat,
                "sec" to String.format(Locale.US, "%.1f", silenceDelayMs / 1000f)
            ),
            style = LocalTextStyle.current.tabularNumbers(),
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

