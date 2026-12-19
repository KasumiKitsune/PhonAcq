package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.TabletAndroid
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.example.i18n.S
import com.example.i18n.withArgs
import com.example.link.ActiveMicOwner
import com.example.link.DiscoveredPeer
import com.example.link.LinkRole
import com.example.link.WirelessLinkTransport
import com.example.link.WirelessStorageMode
import com.example.ui.components.AdaptiveModalSurface
import com.example.ui.components.studioClickable
import com.example.ui.components.StudioDialogEnterAnimation
import com.example.ui.components.StudioFilterChip
import com.example.ui.components.StudioModalDialog
import com.example.ui.components.StudioMotion
import com.example.ui.components.StudioSwitchRow
import com.example.ui.components.studioTactile
import com.example.viewmodel.RecordingViewModel
import kotlinx.coroutines.launch
import com.example.ui.components.StudioButton
import com.example.ui.components.StudioFilledTonalButton
import com.example.ui.components.StudioIconButton
import com.example.ui.components.StudioOutlinedButton
import com.example.ui.components.StudioTextButton
import com.example.ui.components.studioClickable

/**
 * PIN-authenticated wireless pairing dialog for connecting two PhonAcq devices
 * over the same Wi-Fi or personal mobile hotspot.
 */
@Composable
fun WirelessLinkPairingDialog(
    viewModel: RecordingViewModel,
    onDismiss: () -> Unit,
    onOpenLinkSettings: (() -> Unit)? = null
) {
    val wireless = viewModel.wirelessLink
    val scope = rememberCoroutineScope()

    val isHostingWaiting by wireless.isHostingWaiting.collectAsState()
    val isConnected by wireless.isConnected.collectAsState()
    val pairingPin by wireless.pairingPin.collectAsState()
    val localIps by wireless.localIpAddresses.collectAsState()
    val hostingTcpPort by wireless.hostingTcpPort.collectAsState()
    val discoveredPeers by wireless.discoveredPeers.collectAsState()
    val activeRole by wireless.activeRole.collectAsState()
    val activeMicOwner by wireless.activeMicOwner.collectAsState()
    val promptPolicy by wireless.promptPolicy.collectAsState()
    val currentProject by viewModel.currentProject.collectAsState()
    val allProjects by viewModel.allProjects.collectAsState()

    val localHasProjects = currentProject != null || allProjects.isNotEmpty()

    var hasUserPickedRole by remember { mutableStateOf(false) }
    var chosenRole by remember {
        mutableStateOf(
            when {
                activeRole != LinkRole.STANDALONE -> activeRole
                localHasProjects -> LinkRole.CONTROLLER
                else -> LinkRole.PROMPT_DISPLAY
            }
        )
    }
    LaunchedEffect(localHasProjects, activeRole) {
        if (!hasUserPickedRole) {
            chosenRole = when {
                activeRole != LinkRole.STANDALONE -> activeRole
                localHasProjects -> LinkRole.CONTROLLER
                else -> LinkRole.PROMPT_DISPLAY
            }
        }
    }
    var hasUserPickedMic by remember { mutableStateOf(false) }
    var chosenMicOwner by remember { mutableStateOf(activeMicOwner) }
    LaunchedEffect(activeMicOwner) {
        if (!hasUserPickedMic) {
            chosenMicOwner = activeMicOwner
        }
    }

    var showManualIp by remember { mutableStateOf(false) }
    var manualIpInput by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }
    var joinErrorText by remember { mutableStateOf<String?>(null) }
    var connectingPeerId by remember { mutableStateOf<String?>(null) }
    var isManualConnecting by remember { mutableStateOf(false) }
    val isConnecting = connectingPeerId != null || isManualConnecting
    val latestIsConnecting by rememberUpdatedState(isConnecting)

    val handleCancelAndDismiss: () -> Unit = {
        if (isConnecting) {
            connectingPeerId = null
            isManualConnecting = false
            wireless.cancelOrDisconnect()
        }
        onDismiss()
    }

    DisposableEffect(Unit) {
        wireless.startDiscoveryScan()
        onDispose {
            wireless.stopDiscoveryScan()
            if (latestIsConnecting && !wireless.isConnected.value) {
                wireless.cancelOrDisconnect()
            }
        }
    }

    // Auto-close pairing dialog once connected so user lands directly in 遥控端 or 看读端
    LaunchedEffect(isConnected) {
        if (isConnected) {
            onDismiss()
        }
    }

    fun connectToPeerWithPin(peer: DiscoveredPeer) {
        if (connectingPeerId != null || isManualConnecting) return
        val normalizedPin = pinInput.filter(Char::isDigit)
        if (normalizedPin.length != 6) {
            joinErrorText = S.wireless.errEnter6DigitPin
            return
        }
        connectingPeerId = peer.hostId
        joinErrorText = null
        scope.launch {
            try {
                val result = wireless.connectToDiscoveredPeer(
                    peer = peer,
                    localHasProjects = localHasProjects,
                    preferredLocalRole = chosenRole,
                    pin = normalizedPin
                )
                result.onFailure { err ->
                    joinErrorText = err.message ?: S.wireless.errConnectionFailedFallback
                }
            } finally {
                connectingPeerId = null
            }
        }
    }

    StudioModalDialog(
        onDismissRequest = handleCancelAndDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = !showManualIp && !isConnecting,
            usePlatformDefaultWidth = false
        )
    ) {
        StudioDialogEnterAnimation {
            AdaptiveModalSurface(
                targetMaxWidth = 540.dp,
                maxHeightFraction = 0.88f,
                shape = MaterialTheme.shapes.extraLarge,
                containerColor = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("wireless_pairing_dialog")
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 10.dp, top = 16.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.Devices,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = S.wireless.pairingDialogTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.ExtraBold
                                )
                                Text(
                                    text = S.wireless.pairingDialogSubtitle,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        val closeInteraction = remember { MutableInteractionSource() }
                        StudioIconButton(
                            onClick = handleCancelAndDismiss,
                            interactionSource = closeInteraction,
                            modifier = Modifier
                                .studioTactile(closeInteraction, pressScale = 0.90f)
                                .testTag("pair_dialog_close_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = S.wireless.closePairingDesc)
                        }
                    }

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )

                    AnimatedContent(
                        targetState = isHostingWaiting,
                        transitionSpec = {
                            StudioMotion.shortFadeContent()
                        },
                        label = "PairingWaitingStateTransition",
                        modifier = Modifier.weight(1f, fill = false)
                    ) { waitingNow ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // 1. Live Discovered Peers — always surfaced at the very top when found!
                            if (discoveredPeers.isNotEmpty()) {
                                Text(
                                    text = S.wireless.joinStep1Title,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                PairingPinInputField(
                                    pinInput = pinInput,
                                    enabled = !isConnecting,
                                    onPinChange = { next ->
                                        pinInput = next.filter(Char::isDigit).take(6)
                                        joinErrorText = null
                                    }
                                )
                                discoveredPeers.forEach { peer ->
                                    val isThisPeerConnecting = connectingPeerId == peer.hostId
                                    DiscoveredPeerOneTapCard(
                                        peer = peer,
                                        isConnecting = isThisPeerConnecting,
                                        enabled = !isConnecting,
                                        onConnect = { connectToPeerWithPin(peer) }
                                    )
                                }
                            }

                            if (!waitingNow) {
                                // 2. Choose what THIS device is used for
                                Text(
                                    text = S.wireless.hostStep1Title,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                RoleOptionCard(
                                    title = S.wireless.hostRoleControllerTitle,
                                    subtitle = S.wireless.hostRoleControllerSub,
                                    icon = Icons.Default.SettingsRemote,
                                    selected = chosenRole == LinkRole.CONTROLLER,
                                    onClick = {
                                        hasUserPickedRole = true
                                        chosenRole = LinkRole.CONTROLLER
                                    },
                                    tag = "pair_role_controller"
                                )
                                RoleOptionCard(
                                    title = S.wireless.hostRolePromptTitle,
                                    subtitle = S.wireless.hostRolePromptSub,
                                    icon = Icons.Default.TabletAndroid,
                                    selected = chosenRole == LinkRole.PROMPT_DISPLAY,
                                    onClick = {
                                        hasUserPickedRole = true
                                        chosenRole = LinkRole.PROMPT_DISPLAY
                                    },
                                    tag = "pair_role_prompt_display"
                                )

                                // Compact Mic Selector Chips
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Mic,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    StudioFilterChip(
                                        selected = chosenMicOwner == ActiveMicOwner.PROMPT_DISPLAY_MIC,
                                        onClick = {
                                            hasUserPickedMic = true
                                            chosenMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC
                                        },
                                        labelText = ActiveMicOwner.PROMPT_DISPLAY_MIC.label + S.wireless.recommendedSuffix,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("pair_mic_prompt")
                                    )
                                    StudioFilterChip(
                                        selected = chosenMicOwner == ActiveMicOwner.CONTROLLER_MIC,
                                        onClick = {
                                            hasUserPickedMic = true
                                            chosenMicOwner = ActiveMicOwner.CONTROLLER_MIC
                                        },
                                        labelText = ActiveMicOwner.CONTROLLER_MIC.label,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("pair_mic_controller")
                                    )
                                }

                                // Single Clear Switch: Dual-Device Full Backup
                                val isDualBackup = promptPolicy.storageMode == WirelessStorageMode.DUAL_FULL_MIRROR
                                StudioSwitchRow(
                                    title = S.wireless.storageBothFullTitle,
                                    subtitle = if (isDualBackup) {
                                        S.wireless.storageBothFullSub
                                    } else {
                                        S.wireless.storageHostOnlySub
                                    },
                                    checked = isDualBackup,
                                    onCheckedChange = { enabled ->
                                        val nextMode = if (enabled) {
                                            WirelessStorageMode.DUAL_FULL_MIRROR
                                        } else {
                                            WirelessStorageMode.HOST_ONLY
                                        }
                                        wireless.updatePromptPolicy { it.copy(storageMode = nextMode) }
                                    },
                                    elevatedSurface = true,
                                    rowTestTag = "pair_dual_backup_card",
                                    switchTestTag = "pair_dual_backup_switch"
                                )

                                // Subtle auto-scan indicator when no peer has appeared yet
                                if (discoveredPeers.isEmpty()) {
                                    val reducedMotion = com.example.ui.components.LocalReducedMotion.current
                                    val scanAlpha = if (reducedMotion) {
                                        0.85f
                                    } else {
                                        val scanTransition = rememberInfiniteTransition(label = "PeerScanPulse")
                                        val animatedAlpha by scanTransition.animateFloat(
                                            initialValue = 0.35f,
                                            targetValue = 1f,
                                            animationSpec = StudioMotion.loopingSpec(durationMillis = 850),
                                            label = "PeerScanDotAlpha"
                                        )
                                        animatedAlpha
                                    }
                                    Surface(
                                        shape = MaterialTheme.shapes.medium,
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .graphicsLayer { alpha = scanAlpha }
                                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                                            )
                                            Text(
                                                text = S.wireless.searchingDevices,
                                                fontSize = 12.5.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }

                                // Primary Waiting StudioButton(for the first device opened)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 2.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val startHostInteraction = remember { MutableInteractionSource() }
                                    val primaryLabel = if (chosenRole == LinkRole.PROMPT_DISPLAY) {
                                        "进入看读画面等待连接"
                                    } else {
                                        "准备就绪，等待对面连接"
                                    }
                                    StudioButton(
                                        onClick = {
                                            wireless.launchHostingSession(
                                                hostRole = chosenRole,
                                                initialMicOwner = chosenMicOwner
                                            )
                                            if (chosenRole == LinkRole.PROMPT_DISPLAY) {
                                                onDismiss()
                                            }
                                        },
                                        enabled = !isConnecting,
                                        interactionSource = startHostInteraction,
                                        shape = MaterialTheme.shapes.medium,
                                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = 50.dp)
                                            .studioTactile(startHostInteraction, pressScale = 0.975f)
                                            .testTag("pair_start_hosting_button")
                                    ) {
                                        Icon(
                                            Icons.Default.WifiTethering,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = primaryLabel,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }

                                    if (onOpenLinkSettings != null) {
                                        val linkSettingsInteraction = remember { MutableInteractionSource() }
                                        StudioFilledTonalButton(
                                            onClick = {
                                                onDismiss()
                                                onOpenLinkSettings()
                                            },
                                            interactionSource = linkSettingsInteraction,
                                            shape = MaterialTheme.shapes.medium,
                                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = 46.dp)
                                                .studioTactile(linkSettingsInteraction, pressScale = 0.975f)
                                        ) {
                                            Icon(
                                                Icons.Default.Tune,
                                                contentDescription = null,
                                                modifier = Modifier.size(17.dp)
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = S.wireless.moreLinkSettingsButton,
                                                fontSize = 13.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            } else {
                                // PIN-authenticated waiting card
                                val reducedMotion = com.example.ui.components.LocalReducedMotion.current
                                val pulseScale: Float
                                val pulseAlpha: Float
                                if (reducedMotion) {
                                    pulseScale = 1f
                                    pulseAlpha = 0.90f
                                } else {
                                    val pulseTransition = rememberInfiniteTransition(label = "WaitingPeerPulse")
                                    val animatedScale by pulseTransition.animateFloat(
                                        initialValue = 0.85f,
                                        targetValue = 1.25f,
                                        animationSpec = StudioMotion.loopingSpec(durationMillis = 900),
                                        label = "WaitingPeerDotScale"
                                    )
                                    val animatedAlpha by pulseTransition.animateFloat(
                                        initialValue = 0.45f,
                                        targetValue = 1f,
                                        animationSpec = StudioMotion.loopingSpec(durationMillis = 900),
                                        label = "WaitingPeerDotAlpha"
                                    )
                                    pulseScale = animatedScale
                                    pulseAlpha = animatedAlpha
                                }
                                Surface(
                                    shape = MaterialTheme.shapes.extraLarge,
                                    color = lerp(
                                        MaterialTheme.colorScheme.surfaceContainerLow,
                                        MaterialTheme.colorScheme.primaryContainer,
                                        0.35f
                                    ),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(20.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(9.dp)
                                                    .graphicsLayer {
                                                        scaleX = pulseScale
                                                        scaleY = pulseScale
                                                        alpha = pulseAlpha
                                                    }
                                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                                            )
                                            Text(
                                                text = S.wireless.statusWaitingLine,
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                        Surface(
                                            shape = MaterialTheme.shapes.large,
                                            color = MaterialTheme.colorScheme.surface,
                                            border = BorderStroke(
                                                1.5.dp,
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                            ),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    text = S.wireless.pinInputPlaceholder,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Text(
                                                    text = pairingPin,
                                                    fontSize = 32.sp,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    fontFamily = FontFamily.Monospace,
                                                    letterSpacing = 6.sp,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.testTag("pair_host_pin_text")
                                                )
                                            }
                                        }
                                        Text(
                                            text = S.wireless.pinGuideText,
                                            fontSize = 13.sp,
                                            lineHeight = 18.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center
                                        )
                                        Text(
                                            text = S.wireless.hostActiveSummaryLine.withArgs(
                                                "role" to activeRole.label,
                                                "mic" to activeMicOwner.label
                                            ),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary,
                                            textAlign = TextAlign.Center
                                        )
                                        val hasCustomPort = hostingTcpPort > 0 &&
                                            hostingTcpPort != WirelessLinkTransport.DEFAULT_TCP_PORT
                                        val displayedAddresses = when {
                                            localIps.isNotEmpty() && hasCustomPort ->
                                                localIps.map { ip ->
                                                    if (ip.contains(':')) "[$ip]:$hostingTcpPort" else "$ip:$hostingTcpPort"
                                                }
                                            localIps.isNotEmpty() -> localIps
                                            hasCustomPort -> listOf("127.0.0.1:$hostingTcpPort")
                                            else -> emptyList()
                                        }
                                        if (displayedAddresses.isNotEmpty()) {
                                            Text(
                                                text = S.wireless.manualConnectIpFormat.withArgs(
                                                    "ips" to displayedAddresses.joinToString(" / ")
                                                ),
                                                fontSize = 11.5.sp,
                                                color = MaterialTheme.colorScheme.outline,
                                                textAlign = TextAlign.Center,
                                                modifier = Modifier.testTag("pair_host_ip_port_text")
                                            )
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            val enterScreenInteraction = remember { MutableInteractionSource() }
                                            StudioFilledTonalButton(
                                                onClick = onDismiss,
                                                interactionSource = enterScreenInteraction,
                                                shape = MaterialTheme.shapes.medium,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .defaultMinSize(minHeight = 46.dp)
                                                    .studioTactile(enterScreenInteraction, pressScale = 0.96f)
                                            ) {
                                                Text("先进入${activeRole.label}", maxLines = 1, softWrap = false)
                                            }
                                            val cancelHostInteraction = remember { MutableInteractionSource() }
                                            StudioOutlinedButton(
                                                onClick = { wireless.cancelOrDisconnect() },
                                                interactionSource = cancelHostInteraction,
                                                shape = MaterialTheme.shapes.medium,
                                                modifier = Modifier
                                                    .defaultMinSize(minHeight = 46.dp)
                                                    .studioTactile(cancelHostInteraction, pressScale = 0.96f)
                                                    .testTag("pair_cancel_hosting_button")
                                            ) {
                                                Text(S.wireless.cancelWaitButton, maxLines = 1, softWrap = false)
                                            }
                                        }
                                    }
                                }
                            }

                            if (joinErrorText != null) {
                                Text(
                                    text = joinErrorText!!,
                                    fontSize = 12.5.sp,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.testTag("pair_join_error_text")
                                )
                            }

                            // Collapsible single-field manual IP fallback (for campus Wi-Fi AP isolation)
                            val manualIpToggleInteraction = remember { MutableInteractionSource() }
                            StudioTextButton(
                                onClick = { showManualIp = !showManualIp },
                                interactionSource = manualIpToggleInteraction,
                                modifier = Modifier
                                    .studioTactile(manualIpToggleInteraction, pressScale = 0.96f)
                                    .testTag("pair_manual_ip_toggle")
                            ) {
                                Text(
                                    text = if (showManualIp) S.wireless.collapseManualIpButton else S.wireless.expandManualIpButton,
                                    fontSize = 12.5.sp
                                )
                            }

                            AnimatedVisibility(
                                visible = showManualIp,
                                enter = StudioMotion.verticalPanelEnter,
                                exit = StudioMotion.verticalPanelExit
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (discoveredPeers.isEmpty()) {
                                        PairingPinInputField(
                                            pinInput = pinInput,
                                            enabled = !isConnecting,
                                            onPinChange = { next ->
                                                pinInput = next.filter(Char::isDigit).take(6)
                                                joinErrorText = null
                                            }
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedTextField(
                                            value = manualIpInput,
                                            onValueChange = {
                                                manualIpInput = it.trim()
                                                joinErrorText = null
                                            },
                                            label = {
                                                Text(
                                                    S.wireless.peerIpLabel,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            singleLine = true,
                                            shape = MaterialTheme.shapes.medium,
                                            modifier = Modifier
                                                .weight(1f)
                                                .testTag("pair_manual_ip_input")
                                        )
                                        val connectInteraction = remember { MutableInteractionSource() }
                                        val canManualConnect = !isConnecting && manualIpInput.isNotBlank()
                                        StudioButton(
                                            onClick = {
                                                val raw = manualIpInput.trim()
                                                if (raw.isBlank()) {
                                                    joinErrorText = S.wireless.errSelectDeviceOrIp
                                                    return@StudioButton
                                                }
                                                val normalizedPin = pinInput.filter(Char::isDigit)
                                                if (normalizedPin.length != 6) {
                                                    joinErrorText = S.wireless.errEnter6DigitPin
                                                    return@StudioButton
                                                }
                                                val parsedEndpoint = parseManualHostPort(raw)
                                                if (parsedEndpoint == null) {
                                                    joinErrorText = "地址或端口格式无效（支持 IPv4[:端口]、[IPv6]:端口 或纯 IPv6，端口范围 1–65535）"
                                                    return@StudioButton
                                                }
                                                val (hostPart, portPart) = parsedEndpoint
                                                isManualConnecting = true
                                                joinErrorText = null
                                                scope.launch {
                                                    try {
                                                        val result = wireless.joinPeerSession(hostPart, portPart, normalizedPin)
                                                        result.onFailure { err ->
                                                            joinErrorText = err.message ?: S.wireless.errConnectionFailedFallback
                                                        }
                                                    } finally {
                                                        isManualConnecting = false
                                                    }
                                                }
                                            },
                                            enabled = canManualConnect,
                                            interactionSource = connectInteraction,
                                            shape = MaterialTheme.shapes.medium,
                                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                                            modifier = Modifier
                                                .defaultMinSize(minHeight = 52.dp)
                                                .studioTactile(connectInteraction, enabled = canManualConnect, pressScale = 0.97f)
                                                .testTag("pair_connect_button")
                                        ) {
                                            Text(
                                                text = if (isManualConnecting) S.wireless.connectingButton else S.wireless.connectButton,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }

                            // Helpful hotspot tip
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = S.wireless.hotspotNoDataTip,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Parses manual peer endpoint strings supporting:
 * - IPv4 / hostname with optional `:port` (e.g. `192.168.1.8` or `192.168.1.8:41730`)
 * - Bracketed IPv6 with optional `:port` (e.g. `[::1]:41730`, `[fe80::1]`)
 * - Pure unbracketed IPv6 literal (e.g. `fe80::1`, `2001:db8::1`)
 * Validates that any explicitly specified port is within `1..65535`.
 */
internal fun parseManualHostPort(
    rawInput: String,
    defaultPort: Int = WirelessLinkTransport.DEFAULT_TCP_PORT
): Pair<String, Int>? {
    val raw = rawInput.trim()
    if (raw.isEmpty()) return null
    if (raw.startsWith("[")) {
        val closeIdx = raw.indexOf(']')
        if (closeIdx <= 1) return null
        val host = raw.substring(1, closeIdx).trim()
        if (host.isEmpty()) return null
        val rest = raw.substring(closeIdx + 1).trim()
        if (rest.isEmpty()) return host to defaultPort
        if (!rest.startsWith(":")) return null
        val port = rest.substring(1).trim().toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return host to port
    }
    val firstColon = raw.indexOf(':')
    val lastColon = raw.lastIndexOf(':')
    return when {
        firstColon == -1 -> raw to defaultPort
        firstColon != lastColon -> raw to defaultPort // Pure unbracketed IPv6 literal
        else -> {
            val host = raw.substring(0, firstColon).trim()
            if (host.isEmpty()) return null
            val port = raw.substring(firstColon + 1).trim().toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            host to port
        }
    }
}

@Composable
private fun PairingPinInputField(
    pinInput: String,
    enabled: Boolean,
    onPinChange: (String) -> Unit
) {
    OutlinedTextField(
        value = pinInput,
        onValueChange = onPinChange,
        enabled = enabled,
        label = {
            Text(
                text = S.wireless.joinStep2Title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        placeholder = {
            Text(
                text = S.wireless.pinInputPlaceholder,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        supportingText = {
            Text(
                text = "${pinInput.length} / 6",
                fontSize = 11.sp
            )
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pair_pin_input")
    )
}

@Composable
private fun DiscoveredPeerOneTapCard(
    peer: DiscoveredPeer,
    isConnecting: Boolean,
    enabled: Boolean = true,
    onConnect: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val peerInteraction = remember { MutableInteractionSource() }
    val isHovered by peerInteraction.collectIsHoveredAsState()
    val cardBg by animateColorAsState(
        targetValue = lerp(
            cs.surfaceContainerLow,
            cs.primaryContainer,
            if (isHovered) 0.48f else 0.34f
        ),
        animationSpec = StudioMotion.shortInTween(),
        label = "DiscoveredPeerOneTapBg"
    )
    Surface(
        shape = MaterialTheme.shapes.large,
        color = cardBg,
        border = BorderStroke(1.5.dp, cs.primary.copy(alpha = 0.65f)),
        modifier = Modifier
            .fillMaxWidth()
            .studioTactile(peerInteraction, enabled = enabled && !isConnecting, pressScale = 0.985f)
            .clip(MaterialTheme.shapes.large)
            .hoverable(peerInteraction)
            .studioClickable(
                shape = MaterialTheme.shapes.large,
                interactionSource = peerInteraction,
                enabled = enabled && !isConnecting,
                onClick = onConnect
            )
            .testTag("discovered_peer_${peer.hostId}")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = cs.primary,
                modifier = Modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Link,
                        contentDescription = null,
                        tint = cs.onPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val titleLine = if (peer.hasActiveProject && peer.projectName.isNotBlank()) {
                    "${peer.deviceName} · 《${peer.projectName}》"
                } else {
                    "${peer.deviceName}（${peer.hostRole.label}）"
                }
                Text(
                    text = titleLine,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = S.wireless.peerExpectedRoleLine.withArgs("role" to peer.peerExpectedRole.label),
                    fontSize = 12.sp,
                    color = cs.onSurfaceVariant
                )
            }
            StudioButton(
                onClick = onConnect,
                enabled = enabled && !isConnecting,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                modifier = Modifier.defaultMinSize(minHeight = 40.dp)
            ) {
                Text(
                    text = if (isConnecting) S.wireless.connectingButton else S.wireless.connectButton,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun RoleOptionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    val cs = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val cardBg by animateColorAsState(
        targetValue = when {
            selected -> lerp(cs.surfaceContainerLow, cs.primaryContainer, if (isHovered) 0.48f else 0.38f)
            isHovered -> lerp(cs.surfaceContainerLow, cs.primaryContainer, 0.22f)
            else -> cs.surfaceContainerLow
        },
        animationSpec = StudioMotion.shortInTween(),
        label = "RoleCardBg"
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            selected -> cs.primary
            isHovered -> cs.primary.copy(alpha = 0.48f)
            else -> cs.outlineVariant.copy(alpha = 0.45f)
        },
        animationSpec = StudioMotion.shortInTween(),
        label = "RoleCardBorder"
    )
    Surface(
        shape = MaterialTheme.shapes.large,
        color = cardBg,
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = borderColor
        ),
        modifier = Modifier
            .fillMaxWidth()
            .studioTactile(interactionSource, pressScale = 0.985f)
            .clip(MaterialTheme.shapes.large)
            .hoverable(interactionSource)
            .studioClickable(
                shape = MaterialTheme.shapes.large,
                interactionSource = interactionSource,
                onClick = onClick
            )
            .testTag(tag)
    ) {
        Row(
            modifier = Modifier.padding(13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (selected) cs.primary else cs.secondaryContainer,
                modifier = Modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (selected) cs.onPrimary else cs.onSecondaryContainer,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 13.8.sp,
                    fontWeight = FontWeight.Bold,
                    color = cs.onSurface
                )
                Text(
                    text = subtitle,
                    fontSize = 11.8.sp,
                    lineHeight = 16.5.sp,
                    color = cs.onSurfaceVariant
                )
            }
            AnimatedVisibility(
                visible = selected,
                enter = scaleIn(StudioMotion.shortInTween()) + fadeIn(StudioMotion.shortInTween()),
                exit = scaleOut(StudioMotion.shortOutTween()) + fadeOut(StudioMotion.shortOutTween())
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = S.wireless.selectedItemDesc,
                    tint = cs.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
