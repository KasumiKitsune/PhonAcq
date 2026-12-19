package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import com.example.ui.components.StudioMotion
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.example.i18n.S
import com.example.i18n.SSmartImport
import com.example.i18n.withArgs
import com.example.ui.components.AdaptiveModalSurface
import com.example.ui.components.studioClickable
import com.example.ui.components.PlatformVerticalScrollbar
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioHorizontalScrollStrip
import com.example.ui.components.StudioModalDialog
import com.example.ui.components.rememberStudioInteraction
import com.example.ui.components.studioAnimateItem
import com.example.textgrid.model.TextGridVisualConfig
import com.example.textgrid.ui.TextGridMiniStrip
import com.example.utils.AudioWordPairingRow
import com.example.utils.CandidateTargetWord
import com.example.utils.ImportItemKind
import com.example.utils.PairingMatchKind
import com.example.utils.SmartImportEngine
import com.example.utils.StagedImportItem
import com.example.utils.TextGridPairingRow
import java.io.File
import java.util.Locale
import com.example.ui.components.StudioFilledTonalButton
import com.example.ui.components.StudioIconButton
import com.example.ui.components.StudioTextButton
import com.example.ui.components.studioClickable

internal data class KindVisualStyle(
    val containerColor: Color,
    val contentColor: Color,
    val icon: ImageVector,
    val badgeLabel: String
)

internal fun resolveKindVisualStyle(kind: ImportItemKind, cs: ColorScheme): KindVisualStyle {
    return when (kind) {
        ImportItemKind.PROJECT_ARCHIVE -> KindVisualStyle(
            containerColor = cs.tertiaryContainer,
            contentColor = cs.onTertiaryContainer,
            icon = Icons.Default.Archive,
            badgeLabel = SSmartImport.kindArchiveLabel
        )
        ImportItemKind.WORDLIST_DOC -> KindVisualStyle(
            containerColor = cs.primaryContainer,
            contentColor = cs.onPrimaryContainer,
            icon = Icons.Default.TableChart,
            badgeLabel = SSmartImport.kindWordlistLabel
        )
        ImportItemKind.AUDIO_CLIP -> KindVisualStyle(
            containerColor = cs.secondaryContainer,
            contentColor = cs.onSecondaryContainer,
            icon = Icons.Default.AudioFile,
            badgeLabel = SSmartImport.kindAudioLabel
        )
        ImportItemKind.PROMPT_IMAGE -> KindVisualStyle(
            containerColor = cs.surfaceContainerHighest,
            contentColor = cs.onSurfaceVariant,
            icon = Icons.Default.Image,
            badgeLabel = SSmartImport.kindImageLabel
        )
        ImportItemKind.TEXTGRID -> KindVisualStyle(
            containerColor = cs.primaryContainer,
            contentColor = cs.onPrimaryContainer,
            icon = Icons.Default.GraphicEq,
            badgeLabel = SSmartImport.kindTextGridLabel
        )
        ImportItemKind.PRAAT_COLLECTION -> KindVisualStyle(
            containerColor = cs.tertiaryContainer,
            contentColor = cs.onTertiaryContainer,
            icon = Icons.Default.GraphicEq,
            badgeLabel = SSmartImport.kindPraatCollectionLabel
        )
        ImportItemKind.UNSUPPORTED -> KindVisualStyle(
            containerColor = cs.errorContainer,
            contentColor = cs.onErrorContainer,
            icon = Icons.AutoMirrored.Filled.InsertDriveFile,
            badgeLabel = SSmartImport.kindUnsupportedLabel
        )
    }
}

internal fun formatCompactSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

@Composable
internal fun StagedImportFileRow(
    item: StagedImportItem,
    enabled: Boolean,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val style = resolveKindVisualStyle(item.kind, cs)
    val (hoverSrc, isHoveredState) = rememberStudioInteraction()
    val isHovered by isHoveredState

    val rowBg by animateColorAsState(
        targetValue = if (isHovered && enabled) {
            lerp(cs.surfaceContainerLow, cs.primaryContainer, 0.24f)
        } else {
            cs.surfaceContainerLow
        },
        animationSpec = StudioMotion.microTween(),
        label = "StagedFileRowBg"
    )

    val smartImportStrings = SSmartImport
    val subtitleText = remember(item, smartImportStrings) {
        buildList {
            if (item.relativeFolder.isNotBlank()) add(item.relativeFolder)
            when (item.kind) {
                ImportItemKind.WORDLIST_DOC -> add(smartImportStrings.wordCountMeta.withArgs("count" to item.parsedWords.size))
                ImportItemKind.PROJECT_ARCHIVE -> {
                    val ins = item.archiveInspect
                    if (ins != null) {
                        if (ins.estimatedSpeakerCount > 1) {
                            add(smartImportStrings.speakerCountMeta.withArgs("count" to ins.estimatedSpeakerCount))
                        }
                        if (ins.estimatedWordCount > 0 || ins.estimatedAudioCount > 0) {
                            add(
                                SSmartImport.archiveSummaryMeta.withArgs(
                                    "words" to ins.estimatedWordCount,
                                    "audio" to ins.estimatedAudioCount
                                )
                            )
                        } else if (!ins.parseErrorHint.isNullOrBlank()) {
                            add(ins.parseErrorHint)
                        }
                    }
                }
                ImportItemKind.AUDIO_CLIP -> {
                    if (item.estimatedDurationMs > 0L) {
                        add(String.format(Locale.US, "%.1fs", item.estimatedDurationMs / 1000.0))
                    }
                    if (item.needsAudioTranscode) {
                        add(item.extensionLower.uppercase(Locale.ROOT) + " → WAV")
                    }
                }
                ImportItemKind.PROMPT_IMAGE -> {
                    val sz = formatCompactSize(item.sizeBytes)
                    if (sz.isNotEmpty()) add(sz)
                }
                ImportItemKind.TEXTGRID, ImportItemKind.PRAAT_COLLECTION -> {
                    val tg = item.textGridInspect
                    if (tg != null) {
                        add(smartImportStrings.tgTierCountMeta.withArgs("count" to tg.tierCount))
                        if (tg.totalIntervals > 0) add(smartImportStrings.tgIntervalCountMeta.withArgs("count" to tg.totalIntervals))
                        if (tg.totalPoints > 0) add(smartImportStrings.tgPointCountMeta.withArgs("count" to tg.totalPoints))
                        if (tg.durationSec > 0.0) add(String.format(Locale.US, "%.2fs", tg.durationSec))
                    }
                    if (item.pairedAudioFile != null) {
                        add(smartImportStrings.tgPairedAudioBadge)
                    }
                }
                ImportItemKind.UNSUPPORTED -> {
                    if (!item.errorHint.isNullOrBlank()) add(item.errorHint)
                }
            }
        }.joinToString(" · ")
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = rowBg,
        border = BorderStroke(
            1.dp,
            if (item.kind == ImportItemKind.UNSUPPORTED) {
                cs.error.copy(alpha = 0.4f)
            } else if (isHovered && enabled) {
                cs.primary.copy(alpha = 0.35f)
            } else {
                cs.outlineVariant.copy(alpha = 0.45f)
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .hoverable(hoverSrc)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = style.containerColor,
                modifier = Modifier.size(34.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = style.icon,
                        contentDescription = style.badgeLabel,
                        tint = style.contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = item.displayName,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = style.containerColor.copy(alpha = 0.75f)
                    ) {
                        Text(
                            text = style.badgeLabel,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = style.contentColor,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
                if (subtitleText.isNotEmpty()) {
                    Text(
                        text = subtitleText,
                        fontSize = 11.sp,
                        color = if (item.kind == ImportItemKind.UNSUPPORTED) cs.error else cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            StudioIconButton(
                onClick = onRemove,
                enabled = enabled,
                modifier = Modifier
                    .size(40.dp)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .testTag("remove_staged_${item.id}")
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = S.common.remove,
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
internal fun TextGridQueuePreviewCard(
    textGridPairings: List<TextGridPairingRow>,
    visualConfig: TextGridVisualConfig,
    enabled: Boolean,
    onOpenVisualViewer: (File, File?) -> Unit,
    modifier: Modifier = Modifier
) {
    if (textGridPairings.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        textGridPairings.forEach { pair ->
            val item = pair.textGridItem
            val inspect = item.textGridInspect ?: return@forEach
            val openTargetFile = item.sourceLocalFile ?: item.localTempFile
            val pairedAudio = pair.pairedAudioFile

            Surface(
                shape = MaterialTheme.shapes.large,
                color = cs.surface,
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = cs.primaryContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.GraphicEq,
                                    contentDescription = null,
                                    tint = cs.onPrimaryContainer,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = inspect.formatLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.onPrimaryContainer
                                )
                            }
                        }

                        if (pairedAudio != null) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = cs.secondaryContainer
                            ) {
                                Text(
                                    text = SSmartImport.tgPairedAudioPrefix.withArgs("name" to pairedAudio.name),
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .widthIn(max = 180.dp)
                                        .padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        if (openTargetFile != null) {
                            StudioFilledTonalButton(
                                onClick = { onOpenVisualViewer(openTargetFile, pairedAudio) },
                                enabled = enabled,
                                shape = MaterialTheme.shapes.medium,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 36.dp)
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .testTag("smart_import_view_tg_${item.id}")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Visibility,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = SSmartImport.tgOpenFullViewerBtn,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = item.displayName,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val metaLine = buildString {
                            append(SSmartImport.tgTierCountMeta.withArgs("count" to inspect.tierCount))
                            if (inspect.intervalTierCount > 0) append(SSmartImport.tgIntervalTierCountSuffix.withArgs("count" to inspect.intervalTierCount))
                            if (inspect.textTierCount > 0) append(SSmartImport.tgPointTierCountSuffix.withArgs("count" to inspect.textTierCount))
                            append(" · ")
                            append(SSmartImport.tgIntervalCountMeta.withArgs("count" to inspect.totalIntervals))
                            if (inspect.totalPoints > 0) append(SSmartImport.tgPointSuffix.withArgs("count" to inspect.totalPoints))
                            append(String.format(Locale.US, " · %.2fs", inspect.durationSec))
                            if (pair.targetWord != null) {
                                append(SSmartImport.tgMatchedWordSuffix.withArgs("word" to pair.targetWord.text))
                            }
                        }
                        Text(
                            text = metaLine,
                            fontSize = 11.5.sp,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (inspect.anomalyCount > 0) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = cs.errorContainer.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = cs.error,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = SSmartImport.tgAnomalyNotice.withArgs("count" to inspect.anomalyCount),
                                    fontSize = 11.sp,
                                    color = cs.onErrorContainer
                                )
                            }
                        }
                    }

                    TextGridMiniStrip(
                        doc = inspect.document,
                        visualConfig = visualConfig,
                        rawSourceOverride = inspect.rawSourceText,
                        maxHeight = 164.dp,
                        onOpenFullViewer = if (openTargetFile != null && enabled) {
                            { onOpenVisualViewer(openTargetFile, pairedAudio) }
                        } else null,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
internal fun ArchiveQueuePreviewCard(
    archiveItems: List<StagedImportItem>,
    modifier: Modifier = Modifier
) {
    if (archiveItems.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        archiveItems.forEach { arch ->
            SingleArchivePreviewCard(
                archiveItem = arch,
                isSingleArchive = archiveItems.size == 1
            )
        }
    }
}

@Composable
private fun SingleArchivePreviewCard(
    archiveItem: StagedImportItem,
    isSingleArchive: Boolean
) {
    val cs = MaterialTheme.colorScheme
    val inspect = archiveItem.archiveInspect
    val allWords = inspect?.previewWords.orEmpty()
    val projectTitle = inspect?.archiveProjectName?.ifBlank { archiveItem.displayName } ?: archiveItem.displayName

    // Distinct groups in original order with item counts
    val groupStats = remember(allWords) {
        val counts = LinkedHashMap<String, Int>()
        for (w in allWords) {
            val g = w.groupName.trim()
            if (g.isNotEmpty()) {
                counts[g] = (counts[g] ?: 0) + 1
            }
        }
        counts.entries.map { it.key to it.value }
    }

    var selectedGroup by remember(archiveItem.id) { mutableStateOf<String?>(null) }
    var searchQuery by remember(archiveItem.id) { mutableStateOf("") }
    var showSearchBar by remember(archiveItem.id) { mutableStateOf(false) }

    val initialLimit = if (isSingleArchive) 8 else 5
    var visibleLimit by remember(archiveItem.id, selectedGroup, searchQuery) {
        mutableIntStateOf(initialLimit)
    }
    val expandedRemarkIndices = remember(archiveItem.id) { mutableStateMapOf<Int, Boolean>() }

    // Keep original 1-based word numbers even when filtering by group or keyword
    val indexedFilteredWords = remember(allWords, selectedGroup, searchQuery) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        allWords.mapIndexedNotNull { idx, pw ->
            val groupMatch = selectedGroup == null || pw.groupName.trim() == selectedGroup
            val queryMatch = q.isEmpty() ||
                pw.text.lowercase(Locale.ROOT).contains(q) ||
                pw.remark.lowercase(Locale.ROOT).contains(q) ||
                pw.groupName.lowercase(Locale.ROOT).contains(q)
            if (groupMatch && queryMatch) (idx + 1) to pw else null
        }
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = cs.surface,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = StudioMotion.shortInTween())
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 1. Clean Header Section (project identity, format badge, metrics, speakers)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(lerp(cs.surfaceContainerLow, cs.primaryContainer, 0.14f))
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = cs.primaryContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Archive,
                                contentDescription = null,
                                tint = cs.onPrimaryContainer,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = inspect?.formatLabel?.ifBlank { SSmartImport.kindArchiveLabel }
                                    ?: SSmartImport.kindArchiveLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = cs.onPrimaryContainer
                            )
                        }
                    }

                    if (inspect?.usesLongAudioSlicing == true) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = cs.secondaryContainer
                        ) {
                            Text(
                                text = SSmartImport.archiveLongAudioSlicingBadge,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Text(
                        text = SSmartImport.archiveStandaloneRestoreHint,
                        fontSize = 11.5.sp,
                        color = cs.onSurfaceVariant
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = projectTitle,
                        fontSize = 16.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = cs.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!projectTitle.equals(archiveItem.displayName.substringBeforeLast('.'), ignoreCase = true)) {
                        Text(
                            text = archiveItem.displayName,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Key Metrics Row
                if (inspect != null) {
                    val metricsScroll = rememberScrollState()
                    StudioHorizontalScrollStrip(
                        state = metricsScroll,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.horizontalScroll(metricsScroll),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ArchiveMetricPill(
                                label = SSmartImport.archiveMetricWords,
                                value = "${inspect.estimatedWordCount}",
                                accent = true
                            )
                            if (inspect.groupCount > 0) {
                                ArchiveMetricPill(
                                    label = SSmartImport.archiveMetricGroups,
                                    value = "${inspect.groupCount}"
                                )
                            }
                            if (inspect.estimatedSpeakerCount > 0) {
                                ArchiveMetricPill(
                                    label = SSmartImport.archiveMetricSpeakers,
                                    value = "${inspect.estimatedSpeakerCount}"
                                )
                            }
                            ArchiveMetricPill(
                                label = SSmartImport.archiveMetricRecordings,
                                value = "${inspect.estimatedAudioCount}"
                            )
                        }
                    }

                    // Speaker names strip
                    if (inspect.speakerNames.isNotEmpty()) {
                        val spkScroll = rememberScrollState()
                        StudioHorizontalScrollStrip(
                            state = spkScroll,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.horizontalScroll(spkScroll),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Person,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                inspect.speakerNames.forEach { spkName ->
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = cs.surface.copy(alpha = 0.85f),
                                        border = BorderStroke(0.8.dp, cs.outlineVariant.copy(alpha = 0.55f))
                                    ) {
                                        Text(
                                            text = spkName,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = cs.onSurface,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // 2. Spacious Expandable Wordlist Inspector Body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (allWords.isNotEmpty()) {
                    // Section Header + Search toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = SSmartImport.archivePreviewTitle,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface
                            )
                            Text(
                                text = SSmartImport.archivePreviewSubtitle,
                                fontSize = 11.sp,
                                color = cs.onSurfaceVariant
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (allWords.size > 12) {
                                StudioIconButton(
                                    onClick = {
                                        showSearchBar = !showSearchBar
                                        if (!showSearchBar) searchQuery = ""
                                    },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .pointerHoverIcon(PointerIcon.Hand)
                                ) {
                                    Icon(
                                        imageVector = if (showSearchBar) Icons.Default.Close else Icons.Default.Search,
                                        contentDescription = SSmartImport.archiveSearchWordsDesc,
                                        tint = if (showSearchBar) cs.primary else cs.onSurfaceVariant,
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }

                            if (indexedFilteredWords.size > initialLimit) {
                                val isShowingAll = visibleLimit >= indexedFilteredWords.size
                                val remainingCount = (indexedFilteredWords.size - visibleLimit).coerceAtLeast(0)
                                val topExpandLabel = when {
                                    isShowingAll -> SSmartImport.archivePreviewCollapse
                                    remainingCount > 100 -> SSmartImport.archivePreviewExpandMore
                                    else -> SSmartImport.archivePreviewExpandAll
                                }
                                StudioTextButton(
                                    onClick = {
                                        visibleLimit = if (isShowingAll) {
                                            initialLimit
                                        } else {
                                            minOf(indexedFilteredWords.size, maxOf(visibleLimit + 100, 100))
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                ) {
                                    Text(
                                        text = topExpandLabel,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Icon(
                                        imageVector = if (isShowingAll) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Optional search box for large wordlists
                    if (showSearchBar) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            placeholder = { Text(SSmartImport.archiveSearchWordsPlaceholder, fontSize = 12.5.sp) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp)
                                )
                            },
                            trailingIcon = if (searchQuery.isNotEmpty()) {
                                {
                                    StudioIconButton(onClick = { searchQuery = "" }) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = S.common.close,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            } else null,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // Group filter chips (when multiple groups exist)
                    if (groupStats.size > 1) {
                        val grpScroll = rememberScrollState()
                        StudioHorizontalScrollStrip(
                            state = grpScroll,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.horizontalScroll(grpScroll),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                StudioFilterChip(
                                    selected = selectedGroup == null,
                                    onClick = { selectedGroup = null },
                                    labelText = SSmartImport.archiveFilterAll.withArgs("count" to allWords.size)
                                )
                                groupStats.forEach { (grpName, count) ->
                                    StudioFilterChip(
                                        selected = selectedGroup == grpName,
                                        onClick = {
                                            selectedGroup = if (selectedGroup == grpName) null else grpName
                                        },
                                        labelText = "$grpName ($count)"
                                    )
                                }
                            }
                        }
                    }

                    // Word items list with comfortable vertical rhythm
                    if (indexedFilteredWords.isEmpty()) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = cs.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = SSmartImport.archiveNoMatchingWords,
                                fontSize = 12.5.sp,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp)
                            )
                        }
                    } else {
                        val shownRows = indexedFilteredWords.take(visibleLimit)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            shownRows.forEach { (origIndex, pw) ->
                                val isRemarkExpanded = expandedRemarkIndices[origIndex] == true
                                ArchiveWordPreviewItemRow(
                                    index1Based = origIndex,
                                    text = pw.text,
                                    groupName = pw.groupName,
                                    remark = pw.remark,
                                    expanded = isRemarkExpanded,
                                    onToggleExpand = {
                                        if (pw.remark.isNotBlank()) {
                                            expandedRemarkIndices[origIndex] = !isRemarkExpanded
                                        }
                                    }
                                )
                            }
                        }

                        // Prominent bottom Expand / Load More / Collapse action bar
                        val remaining = indexedFilteredWords.size - shownRows.size
                        if (remaining > 0 || visibleLimit > initialLimit) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (remaining > 0) {
                                    val nextStep = minOf(remaining, 100)
                                    StudioFilledTonalButton(
                                        onClick = {
                                            visibleLimit = if (remaining <= 100) {
                                                indexedFilteredWords.size
                                            } else {
                                                visibleLimit + nextStep
                                            }
                                        },
                                        shape = MaterialTheme.shapes.medium,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .defaultMinSize(minHeight = 38.dp)
                                            .pointerHoverIcon(PointerIcon.Hand)
                                            .testTag("archive_expand_words_${archiveItem.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ExpandMore,
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = if (remaining <= 100) {
                                                SSmartImport.archiveExpandAllRemainingBtn.withArgs(
                                                    "total" to indexedFilteredWords.size,
                                                    "remaining" to remaining
                                                )
                                            } else {
                                                SSmartImport.archiveExpandNextStepBtn.withArgs(
                                                    "step" to nextStep,
                                                    "shown" to shownRows.size,
                                                    "total" to indexedFilteredWords.size
                                                )
                                            },
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (visibleLimit > initialLimit) {
                                    StudioTextButton(
                                        onClick = { visibleLimit = initialLimit },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 38.dp)
                                            .pointerHoverIcon(PointerIcon.Hand)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ExpandLess,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = SSmartImport.archivePreviewCollapse,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (!inspect?.parseErrorHint.isNullOrBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = cs.errorContainer.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = SSmartImport.archivePreflightHintPrefix.withArgs("hint" to (inspect?.parseErrorHint ?: "")),
                            fontSize = 12.sp,
                            color = cs.error,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                } else {
                    Text(
                        text = SSmartImport.archiveNoPreviewWordsFallback,
                        fontSize = 12.sp,
                        color = cs.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ArchiveMetricPill(
    label: String,
    value: String,
    accent: Boolean = false
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (accent) cs.primaryContainer.copy(alpha = 0.85f) else cs.surface.copy(alpha = 0.9f),
        border = BorderStroke(
            0.8.dp,
            if (accent) cs.primary.copy(alpha = 0.35f) else cs.outlineVariant.copy(alpha = 0.55f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = value,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.ExtraBold,
                color = if (accent) cs.onPrimaryContainer else cs.onSurface
            )
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (accent) cs.onPrimaryContainer.copy(alpha = 0.85f) else cs.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ArchiveWordPreviewItemRow(
    index1Based: Int,
    text: String,
    groupName: String,
    remark: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    hasImage: Boolean = false
) {
    val cs = MaterialTheme.colorScheme
    val (hoverSrc, isHoveredState) = rememberStudioInteraction()
    val isHovered by isHoveredState
    val hasExpandableRemark = remark.isNotBlank()

    val cardBg by animateColorAsState(
        targetValue = if (isHovered && hasExpandableRemark) {
            lerp(cs.surfaceContainerLow, cs.primaryContainer, 0.22f)
        } else {
            cs.surfaceContainerLow.copy(alpha = 0.72f)
        },
        animationSpec = StudioMotion.microTween(),
        label = "ArchiveWordRowBg"
    )

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = cardBg,
        border = BorderStroke(
            0.9.dp,
            if (expanded) {
                cs.primary.copy(alpha = 0.45f)
            } else if (isHovered && hasExpandableRemark) {
                cs.primary.copy(alpha = 0.3f)
            } else {
                cs.outlineVariant.copy(alpha = 0.45f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .then(
                if (hasExpandableRemark) {
                    Modifier
                        .hoverable(hoverSrc)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .studioClickable(shape = MaterialTheme.shapes.medium, interactionSource = hoverSrc, onClick = onToggleExpand)
                } else {
                    Modifier
                }
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = String.format(Locale.US, "#%03d", index1Based),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = cs.onSurfaceVariant
                )
                Text(
                    text = text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = cs.onSurface,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.weight(1f))
                if (groupName.isNotBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = cs.secondaryContainer.copy(alpha = 0.78f)
                    ) {
                        Text(
                            text = groupName,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .widthIn(max = 150.dp)
                                .padding(horizontal = 7.dp, vertical = 2.5.dp)
                        )
                    }
                }
                if (hasImage) {
                    Icon(
                        imageVector = Icons.Default.Image,
                        contentDescription = SSmartImport.kindImageLabel,
                        tint = cs.primary,
                        modifier = Modifier.size(15.dp)
                    )
                }
                if (hasExpandableRemark && remark.length > 36) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            if (remark.isNotBlank()) {
                Text(
                    text = remark,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = cs.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun WordlistOnlyPreviewCard(
    candidateWords: List<CandidateTargetWord>,
    isMergeMode: Boolean,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val newWords = remember(candidateWords, isMergeMode) {
        if (isMergeMode) candidateWords.filter { it.existingWordId == null } else candidateWords
    }
    if (newWords.isEmpty()) return

    val initialLimit = 10
    var visibleLimit by remember(newWords.size, isMergeMode) { mutableIntStateOf(initialLimit) }
    val expandedRemarkKeys = remember(newWords.size) { mutableStateMapOf<String, Boolean>() }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = cs.surface,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = StudioMotion.shortInTween())
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = (if (isMergeMode) SSmartImport.pendingAppendWordsTitle else SSmartImport.pendingBuildWordsTitle).withArgs("count" to newWords.size),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = cs.onSurface
                )
                val groupCount = remember(newWords) {
                    newWords.map { it.groupName }.filter { it.isNotBlank() }.distinct().size
                }
                if (groupCount > 0) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = cs.primaryContainer
                    ) {
                        Text(
                            text = SSmartImport.pendingGroupCountBadge.withArgs("count" to groupCount),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = cs.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            val shown = newWords.take(visibleLimit)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                shown.forEach { cw ->
                    val isExp = expandedRemarkKeys[cw.key] == true
                    ArchiveWordPreviewItemRow(
                        index1Based = cw.displayIndex,
                        text = cw.text,
                        groupName = cw.groupName,
                        remark = cw.remark,
                        expanded = isExp,
                        onToggleExpand = {
                            if (cw.remark.isNotBlank()) {
                                expandedRemarkKeys[cw.key] = !isExp
                            }
                        },
                        hasImage = cw.stagedImageFile != null
                    )
                }
            }

            val remaining = newWords.size - shown.size
            if (remaining > 0 || visibleLimit > initialLimit) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (remaining > 0) {
                        val nextStep = minOf(remaining, 100)
                        StudioFilledTonalButton(
                            onClick = {
                                visibleLimit = if (remaining <= 100) newWords.size else visibleLimit + nextStep
                            },
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 38.dp)
                                .pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (remaining <= 100) {
                                    SSmartImport.archiveExpandAllRemainingBtn.withArgs(
                                        "total" to newWords.size,
                                        "remaining" to remaining
                                    )
                                } else {
                                    SSmartImport.archiveExpandNextStepBtn.withArgs(
                                        "step" to nextStep,
                                        "shown" to shown.size,
                                        "total" to newWords.size
                                    )
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (visibleLimit > initialLimit) {
                        StudioTextButton(
                            onClick = { visibleLimit = initialLimit },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .defaultMinSize(minHeight = 38.dp)
                                .pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ExpandLess,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = SSmartImport.archivePreviewCollapse,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AudioPairingPreviewRow(
    row: AudioWordPairingRow,
    enabled: Boolean,
    onClickRebind: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val (hoverSrc, isHoveredState) = rememberStudioInteraction()
    val isHovered by isHoveredState

    val (badgeBg, badgeFg, badgeLabel) = when (row.matchKind) {
        PairingMatchKind.EXACT_INDEX_AND_WORD -> Triple(
            cs.primaryContainer,
            cs.onPrimaryContainer,
            SSmartImport.matchExactBadge
        )
        PairingMatchKind.WORD_TEXT -> Triple(
            cs.primaryContainer.copy(alpha = 0.8f),
            cs.onPrimaryContainer,
            SSmartImport.matchWordBadge
        )
        PairingMatchKind.INDEX_ONLY -> Triple(
            cs.secondaryContainer,
            cs.onSecondaryContainer,
            SSmartImport.matchIndexBadge
        )
        PairingMatchKind.SEQUENTIAL_ORDER -> Triple(
            cs.secondaryContainer,
            cs.onSecondaryContainer,
            SSmartImport.matchSeqBadge
        )
        PairingMatchKind.AUTO_NEW_WORD -> Triple(
            cs.tertiaryContainer,
            cs.onTertiaryContainer,
            SSmartImport.matchAutoNewBadge
        )
        PairingMatchKind.MANUAL_OVERRIDE -> Triple(
            cs.primaryContainer,
            cs.onPrimaryContainer,
            SSmartImport.matchManualBadge
        )
        PairingMatchKind.UNASSIGNED -> Triple(
            cs.errorContainer.copy(alpha = 0.7f),
            cs.onErrorContainer,
            SSmartImport.matchUnassignedBadge
        )
    }

    val rowBg by animateColorAsState(
        targetValue = if (isHovered && enabled) {
            lerp(cs.surface, cs.primaryContainer, 0.25f)
        } else {
            cs.surface
        },
        animationSpec = StudioMotion.microTween(),
        label = "AudioPairingRowBg"
    )

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = rowBg,
        border = BorderStroke(
            1.dp,
            if (isHovered && enabled) cs.primary.copy(alpha = 0.45f) else cs.outlineVariant.copy(alpha = 0.5f)
        ),
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .clip(MaterialTheme.shapes.medium)
            .then(
                if (enabled) {
                    Modifier
                        .hoverable(hoverSrc)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .studioClickable(shape = MaterialTheme.shapes.medium, interactionSource = hoverSrc, onClick = onClickRebind)
                } else {
                    Modifier
                }
            )
            .testTag("pairing_row_${row.audioItem.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Source audio filename
                Icon(
                    imageVector = Icons.Default.AudioFile,
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = row.audioItem.displayName,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    tint = cs.outline,
                    modifier = Modifier.size(14.dp)
                )

                // Target word pill
                val targetWord = row.targetWord
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (targetWord != null) cs.surfaceContainerHigh else cs.errorContainer.copy(alpha = 0.5f),
                    border = BorderStroke(
                        1.dp,
                        if (isHovered && enabled) cs.primary.copy(alpha = 0.5f) else cs.outlineVariant.copy(alpha = 0.5f)
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (targetWord != null) {
                            Text(
                                text = String.format(Locale.US, "#%03d", targetWord.displayIndex),
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = cs.onSurfaceVariant
                            )
                            Text(
                                text = targetWord.text,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 110.dp)
                            )
                        } else {
                            Text(
                                text = SSmartImport.matchUnassignedBadge,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onErrorContainer
                            )
                        }
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = SSmartImport.clickToRebindHint,
                            tint = cs.primary,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
            }

            // Metadata & status badges line
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = badgeBg
                ) {
                    Text(
                        text = badgeLabel,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp)
                    )
                }

                if (row.totalTakesForTarget > 1 && row.targetWordKey != null) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = cs.secondaryContainer
                    ) {
                        Text(
                            text = SSmartImport.multiTakeBadge.withArgs("take" to row.takeSequenceInBatch),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = cs.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp)
                        )
                    }
                }

                if (row.audioItem.needsAudioTranscode && row.targetWordKey != null) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = cs.surfaceContainerHighest
                    ) {
                        Text(
                            text = SSmartImport.transcodeBadge,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                Text(
                    text = row.resolvedSpeakerName,
                    fontSize = 11.sp,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun WordRebindPickerDialog(
    row: AudioWordPairingRow,
    candidateWords: List<CandidateTargetWord>,
    onSelectOverride: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var searchQuery by remember(row.audioItem.id) { mutableStateOf("") }

    val selectableWords = remember(candidateWords, searchQuery) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        candidateWords.filter { cw ->
            q.isEmpty() ||
                cw.text.lowercase(Locale.ROOT).contains(q) ||
                cw.remark.lowercase(Locale.ROOT).contains(q) ||
                cw.groupName.lowercase(Locale.ROOT).contains(q) ||
                cw.displayIndex.toString().contains(q)
        }
    }

    val autoStemLabel = row.cleanedWordStem.ifBlank {
        row.audioItem.displayName.substringBeforeLast('.')
    }

    StudioModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = searchQuery.isEmpty(),
            usePlatformDefaultWidth = false
        )
    ) {
        AdaptiveModalSurface(
            targetMaxWidth = 480.dp,
            maxHeightFraction = 0.88f,
            shape = MaterialTheme.shapes.extraLarge,
            containerColor = cs.surface,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.6f))
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = SSmartImport.rebindDialogTitle,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = cs.onSurface
                )
                Text(
                    text = row.audioItem.displayName,
                    fontSize = 12.sp,
                    color = cs.primary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(SSmartImport.rebindSearchPlaceholder, fontSize = 13.sp) },
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                )

                // Quick special actions: Auto-create word OR Skip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = cs.tertiaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 44.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .studioClickable {
                                onSelectOverride(SmartImportEngine.OVERRIDE_AUTO_CREATE)
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AddCircleOutline,
                                contentDescription = null,
                                tint = cs.onTertiaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = SSmartImport.rebindAutoCreateOption.withArgs("word" to autoStemLabel.take(8)),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = cs.onTertiaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 44.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .studioClickable {
                                onSelectOverride(SmartImportEngine.OVERRIDE_SKIP)
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = SSmartImport.rebindSkipOption,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))

                val rebindListState = rememberLazyListState()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 120.dp, max = 300.dp)
                ) {
                    LazyColumn(
                        state = rebindListState,
                        contentPadding = PaddingValues(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(items = selectableWords, key = { it.key }) { cw ->
                            val isCurrent = cw.key == row.targetWordKey
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = if (isCurrent) cs.primaryContainer else cs.surfaceContainerLow,
                                modifier = studioAnimateItem()
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 44.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .studioClickable { onSelectOverride(cw.key) }
                            ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = String.format(Locale.US, "#%03d", cw.displayIndex),
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (isCurrent) cs.onPrimaryContainer else cs.onSurfaceVariant
                                )
                                Text(
                                    text = cw.text,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isCurrent) cs.onPrimaryContainer else cs.onSurface
                                )
                                if (cw.remark.isNotBlank()) {
                                    Text(
                                        text = cw.remark,
                                        fontSize = 11.5.sp,
                                        color = if (isCurrent) cs.onPrimaryContainer.copy(alpha = 0.8f) else cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                                if (isCurrent) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    }
                    PlatformVerticalScrollbar(
                        listState = rebindListState,
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StudioTextButton(onClick = { onSelectOverride(null) }) {
                        Text(SSmartImport.rebindRestoreAutoAction, fontSize = 12.5.sp)
                    }
                    StudioTextButton(onClick = onDismiss) {
                        Text(S.common.cancel, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
