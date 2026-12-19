package com.example.link

import android.content.Context
import android.media.MediaPlayer
import android.os.Build
import androidx.compose.runtime.Immutable
import com.example.audio.AudioRecorder
import com.example.audio.NaturalAudioCoach
import com.example.audio.SpeechQualityEvaluator
import com.example.i18n.S
import com.example.i18n.withArgs
import com.example.utils.WordImageManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

@Immutable
class WaveformSnapshot(val levels: FloatArray) {
    val size: Int get() = levels.size
    operator fun get(index: Int): Float = levels[index]
    fun isEmpty(): Boolean = levels.isEmpty()

    companion object {
        val EMPTY = WaveformSnapshot(FloatArray(0))
    }
}

/**
 * Result returned synchronously/suspendably after Project Host finishes stopping & saving a local take.
 */
data class CompletedHostTakeInfo(
    val projectId: Long,
    val wordId: Long,
    val speakerId: Long,
    val seqPos: Int,
    val wordText: String,
    val wordRemark: String,
    val wordGroup: String,
    val speakerNote: String,
    val wavFile: File,
    val finalStatus: String,
    val originalIndex: Int = seqPos
)

/**
 * Host callbacks implemented by RecordingViewModel so WirelessLinkCoordinator
 * stays decoupled, modular, and easy to unit-test in isolation.
 */
interface WirelessLinkHostBridge {
    val sharedRecorder: AudioRecorder
    fun buildCurrentSessionSnapshot(
        activeMicOwner: ActiveMicOwner,
        policy: PromptDisplayPolicy,
        overrideIsRecording: Boolean? = null,
        sessionCode: String = "",
        latestCoaching: PromptCoachingFeedback? = null,
        includeWordList: Boolean = true
    ): RemoteSessionSnapshot

    fun performLocalStartRecording()
    fun performLocalStopRecording()
    suspend fun performLocalStopRecordingAwait(tailHangoverMs: Long = 115L): CompletedHostTakeInfo?
    fun performLocalSelectSeqPos(seqPos: Int)
    fun performLocalNextWord(): Boolean
    fun performLocalPrevWord(): Boolean
    fun performLocalJumpNextUnrecorded(): Boolean
    fun performLocalToggleShuffle()
    fun performLocalSetShuffleEnabled(enabled: Boolean)
    fun performLocalSetShufflingMode(modeName: String)
    fun performLocalReshuffle()
    fun performLocalSelectProject(projectId: Long)
    fun performLocalSelectSpeaker(speakerId: Long)
    fun performLocalCreateSpeaker(name: String, gender: String, age: Int, dialect: String)
    fun performLocalToggleQualityFlag(wordId: Long)
    fun performLocalUpdateSpeakerNote(wordId: Long, newNote: String)
    suspend fun performLocalSelectProjectAwait(projectId: Long) {
        performLocalSelectProject(projectId)
    }
    suspend fun performLocalSelectSpeakerAwait(speakerId: Long) {
        performLocalSelectSpeaker(speakerId)
    }
    suspend fun performLocalCreateSpeakerAwait(name: String, gender: String, age: Int, dialect: String) {
        performLocalCreateSpeaker(name, gender, age, dialect)
    }
    suspend fun performLocalToggleQualityFlagAwait(wordId: Long) {
        performLocalToggleQualityFlag(wordId)
    }
    suspend fun performLocalUpdateSpeakerNoteAwait(wordId: Long, newNote: String) {
        performLocalUpdateSpeakerNote(wordId, newNote)
    }
    fun resolveRecordedWavFile(projectId: Long, wordId: Long, speakerId: Long): File?
    fun resolveWordImageFile(projectId: Long, wordId: Long, imageToken: String): File? = null
    suspend fun ingestRemoteRecordedWav(
        projectId: Long,
        wordId: Long,
        speakerId: Long,
        tempWavFile: File
    ): String
}

/**
 * Coordinates multi-device wireless collaboration (看读端 × 遥控端) across phones, tablets, and PCs:
 *  - Manages pairing PIN, auto-discovery, role assignment, and active-mic endpoint edge-glow epochs
 *  - Routes microphone capture to either 看读端近场拾音 or 遥控端麦克风拾音 with live standby pre-roll
 *  - Streams real-time 16kHz audio + dBFS levels to the 遥控端 headphone monitor
 *  - Supports 3 decoupled storage modes (HOST_ONLY / HOST_AND_CAPTURE_BACKUP / DUAL_FULL_MIRROR)
 *    via self-contained Wireless Session Capsules without forcing heterogeneous Room DB sync
 *  - Coordinates press-and-hold auto-advance, quality hold guard, and natural-language speaker coaching.
 */
class WirelessLinkCoordinator(
    private val context: Context,
    private val bridge: WirelessLinkHostBridge,
    private val scope: CoroutineScope
) {
    private val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    val earMonitor = LiveEarMonitorPlayer(context)

    val monitorDenoiseEnabled: StateFlow<Boolean> = earMonitor.isDenoiseEnabled

    val isMonitorDenoiserAvailable: Boolean
        get() = earMonitor.isDenoiserAvailable()

    fun setMonitorDenoiseEnabled(enabled: Boolean): Boolean =
        earMonitor.setDenoiseEnabled(enabled)

    fun toggleMonitorDenoise(): Boolean =
        earMonitor.setDenoiseEnabled(!earMonitor.isDenoiseEnabled.value)

    private val _activeRole = MutableStateFlow(LinkRole.STANDALONE)
    val activeRole = _activeRole.asStateFlow()

    private val _isHostingWaiting = MutableStateFlow(false)
    val isHostingWaiting = _isHostingWaiting.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected = _isConnected.asStateFlow()

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting = _isConnecting.asStateFlow()

    private val _connectionEpoch = MutableStateFlow(0)
    val connectionEpoch = _connectionEpoch.asStateFlow()

    private val _isProjectHost = MutableStateFlow(false)
    val isProjectHost = _isProjectHost.asStateFlow()

    private val _pairingPin = MutableStateFlow("000000")
    val pairingPin = _pairingPin.asStateFlow()

    private val _localIpAddresses = MutableStateFlow<List<String>>(emptyList())
    val localIpAddresses = _localIpAddresses.asStateFlow()

    private val _hostingTcpPort = MutableStateFlow(0)
    val hostingTcpPort = _hostingTcpPort.asStateFlow()

    private val _peerDeviceName = MutableStateFlow("")
    val peerDeviceName = _peerDeviceName.asStateFlow()

    private val _rttMs = MutableStateFlow(0)
    val rttMs = _rttMs.asStateFlow()

    private val _activeMicOwner = MutableStateFlow(ActiveMicOwner.PROMPT_DISPLAY_MIC)
    val activeMicOwner = _activeMicOwner.asStateFlow()

    private val _promptPolicy = MutableStateFlow(PromptDisplayPolicy.loadFromPrefs(prefs))
    val promptPolicy = _promptPolicy.asStateFlow()

    private val _sessionSnapshot = MutableStateFlow(RemoteSessionSnapshot(policy = _promptPolicy.value))
    val sessionSnapshot = _sessionSnapshot.asStateFlow()

    private val _remoteDbfs = MutableStateFlow(-60f)
    val remoteDbfs = _remoteDbfs.asStateFlow()

    private val _remoteIsClipping = MutableStateFlow(false)
    val remoteIsClipping = _remoteIsClipping.asStateFlow()

    private val _remoteWaveform = MutableStateFlow(WaveformSnapshot.EMPTY)
    val remoteWaveform = _remoteWaveform.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner = _statusBanner.asStateFlow()

    private val _isRemoteAuditionPlaying = MutableStateFlow(false)
    val isRemoteAuditionPlaying = _isRemoteAuditionPlaying.asStateFlow()

    private val _pendingSyncCount = MutableStateFlow(0)
    val pendingSyncCount = _pendingSyncCount.asStateFlow()

    private val _capsulesRefreshVersion = MutableStateFlow(0)
    val capsulesRefreshVersion = _capsulesRefreshVersion.asStateFlow()

    private val _imageCacheVersion = MutableStateFlow(0)
    val imageCacheVersion = _imageCacheVersion.asStateFlow()

    companion object {
        private const val IMAGE_REQUEST_RETRY_TIMEOUT_MS = 5_000L
        internal const val REMOTE_INGEST_SCOPE_REJECTED = "跨项目词条不匹配"
    }

    private val requestedImageKeys = ConcurrentHashMap<String, Long>()
    private val unavailableImageKeys = ConcurrentHashMap.newKeySet<String>()

    private val secureRandom = SecureRandom()

    @Volatile
    private var connectedPeerRole: LinkRole = LinkRole.STANDALONE

    @Volatile
    private var currentSessionCode: String = generateSessionCode()

    @Volatile
    private var latestCoachingState: PromptCoachingFeedback? = null

    // Dedicated recorder used when the non-Project-Host device captures audio into a temp WAV
    private val auxiliaryRecorder = AudioRecorder()
    private val auxCaptureLock = Any()
    private var activeAuxCaptureGeneration: Long = 0L
    private var activeAuxCaptureToken: Long = 0L
    private var activeAuxCaptureMeta: JSONObject? = null
    private var activeAuxCaptureFile: File? = null
    @Volatile
    private var peerCaptureActive: Boolean = false
    private val auditionLock = Any()
    private var auditionPlayer: MediaPlayer? = null
    private var currentAuditionTempFile: File? = null
    private val waveformLock = Any()
    private val waveformRing = FloatArray(48)
    private var waveformRingCount = 0
    private var waveformRingWriteIdx = 0

    private val connectJobLock = Any()
    private var activeConnectJob: Deferred<Result<LinkRole>>? = null

    private val hostStartLock = Any()
    private var hostStartGeneration: Long = 0L
    private var activeHostStartJob: Job? = null

    private val pendingSyncMutex = Mutex()
    private val inFlightSyncFiles = HashSet<String>()
    private val sendingSyncFiles = HashSet<String>()
    private val deferredAckFiles = HashSet<String>()

    private val noteEditSeqGenerator = AtomicLong(0L)
    private val latestLocalNoteEditSeqByWord = ConcurrentHashMap<Long, Long>()
    private val lastAppliedWordDeltaSeqByWord = ConcurrentHashMap<Long, Long>()
    private val lastTelemetryUiPushMs = AtomicLong(0L)

    private class LivePcmPacket(
        val samples: ShortArray,
        val count: Int,
        val sampleRate: Int,
        val dbfs: Float,
        val isClipping: Boolean
    )

    private val pcmBufferPool = ConcurrentLinkedQueue<ShortArray>()
    private val livePcmChannel = Channel<LivePcmPacket>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { recyclePcmBuffer(it.samples) }
    )
    private var livePcmConsumerJob: Job? = null

    private data class IncomingBinaryFile(
        val meta: JSONObject,
        val tempFile: File,
        val crcValid: Boolean
    )

    private val incomingBinaryChannel = Channel<IncomingBinaryFile>(
        capacity = 8,
        onUndeliveredElement = { runCatching { it.tempFile.delete() } }
    )
    private var incomingBinaryConsumerJob: Job? = null

    private val pendingSyncDir: File by lazy {
        File(context.filesDir, "link_pending_sync").apply { mkdirs() }
    }

    private val incomingStreamTempDir: File by lazy {
        File(context.cacheDir, "link_rx_stream").apply { mkdirs() }
    }

    private fun borrowPcmBuffer(minSize: Int): ShortArray {
        val pooled = pcmBufferPool.poll()
        return if (pooled != null && pooled.size >= minSize) pooled else ShortArray(minSize)
    }

    private fun recyclePcmBuffer(buf: ShortArray) {
        if (buf.size <= 16_384 && pcmBufferPool.size < 12) {
            pcmBufferPool.offer(buf)
        }
    }

    private fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

    private fun isPeerController(): Boolean = connectedPeerRole == LinkRole.CONTROLLER

    private fun isPeerPromptDisplay(): Boolean = connectedPeerRole == LinkRole.PROMPT_DISPLAY

    private fun hasLocalActiveProjects(): Boolean {
        val cur = bridge.buildCurrentSessionSnapshot(
            activeMicOwner = _activeMicOwner.value,
            policy = _promptPolicy.value,
            sessionCode = currentSessionCode,
            latestCoaching = latestCoachingState,
            includeWordList = false
        )
        return cur.projectId > 0L || cur.availableProjects.isNotEmpty()
    }

    val transport: WirelessLinkTransport = WirelessLinkTransport(
        scope = scope,
        onJsonMessage = ::handleIncomingJson,
        onBinaryWavReceived = { _, _, _ -> },
        onUdpAudioTelemetry = ::handleIncomingUdpTelemetry,
        onPeerConnected = ::handlePeerConnected,
        onPeerDisconnected = ::handlePeerDisconnected,
        onRttUpdated = { ms -> _rttMs.value = ms },
        onReverseJoinInvitedWithPin = { inviterIp, inviterPort, inviterPin ->
            scope.launch {
                joinPeerSession(ip = inviterIp, port = inviterPort, pin = inviterPin)
            }
        },
        canAcceptReverseInvite = {
            _isHostingWaiting.value && !_isConnected.value && !hasLocalActiveProjects()
        },
        requirePinAuth = true,
        onBinaryFileReceived = ::enqueueIncomingBinaryFile,
        incomingTempDir = incomingStreamTempDir,
        onLocalRoleAssigned = { assignedRole ->
            _activeRole.value = assignedRole
        }
    )

    val discoveredPeers = transport.discoveredPeers

    init {
        refreshPendingSyncCount()
        startLivePcmConsumer()
        startIncomingBinaryConsumer()
        wireRecorderLiveTelemetry(bridge.sharedRecorder)
        wireRecorderLiveTelemetry(auxiliaryRecorder)
    }

    private fun generateSessionCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString(5) {
            append('S')
            repeat(4) { append(alphabet[secureRandom.nextInt(alphabet.length)]) }
        }
    }

    /**
     * Called by UI screens after RECORD_AUDIO permission is granted so standby pre-roll
     * and live ear-monitor capture reactivate immediately without reconnecting.
     */
    fun onRecordPermissionGranted() {
        syncRecorderStandbyState()
    }

    private fun runOnMainImmediate(block: () -> Unit) {
        if (scope.isActive) {
            scope.launch(Dispatchers.Main.immediate) {
                block()
            }
        } else {
            block()
        }
    }

    private fun syncRecorderStandbyState() {
        val role = _activeRole.value
        val connected = _isConnected.value
        if (!connected || role == LinkRole.STANDALONE) {
            auxiliaryRecorder.setStandbyPreRollActive(false)
            if (role != LinkRole.STANDALONE) {
                bridge.sharedRecorder.setStandbyPreRollActive(false)
            }
            return
        }

        val isThisDeviceActiveMic = _activeMicOwner.value.isActiveOnRole(role)
        val lowThresh = prefs.getFloat("low_volume", 250f)
        val rate = prefs.getInt("sample_rate_hz", 44100)
        val sourceStrat = prefs.getString("audio_source_strategy", "VOICE_RECOGNITION") ?: "VOICE_RECOGNITION"
        val preRoll = prefs.getBoolean("pre_roll_enabled", true)

        if (_isProjectHost.value) {
            auxiliaryRecorder.setStandbyPreRollActive(false)
            bridge.sharedRecorder.setLowVolumeThreshold(lowThresh)
            bridge.sharedRecorder.configureHardware(rate, sourceStrat, preRoll)
            bridge.sharedRecorder.setStandbyPreRollActive(isThisDeviceActiveMic)
        } else {
            bridge.sharedRecorder.setStandbyPreRollActive(false)
            auxiliaryRecorder.setLowVolumeThreshold(lowThresh)
            auxiliaryRecorder.configureHardware(rate, sourceStrat, preRoll)
            auxiliaryRecorder.setStandbyPreRollActive(isThisDeviceActiveMic)
        }
    }

    private fun startLivePcmConsumer() {
        livePcmConsumerJob?.cancel()
        livePcmConsumerJob = scope.launch(Dispatchers.IO) {
            for (pkt in livePcmChannel) {
                try {
                    if (!_isConnected.value) continue
                    val localRoleNow = _activeRole.value
                    if (localRoleNow == LinkRole.PROMPT_DISPLAY) {
                        val pcm16k = LiveEarMonitorPlayer.downsampleTo16kHz(pkt.samples, pkt.count, pkt.sampleRate)
                        transport.sendUdpAudioTelemetry(pkt.dbfs, pkt.isClipping, pcm16k)
                    } else if (localRoleNow == LinkRole.CONTROLLER) {
                        pushUiAudioTelemetryThrottled(pkt.dbfs, pkt.isClipping)
                        if (earMonitor.isMonitoringEnabled.value) {
                            val pcm16k = LiveEarMonitorPlayer.downsampleTo16kHz(pkt.samples, pkt.count, pkt.sampleRate)
                            earMonitor.feed16kHzPcmFrame(pcm16k)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    recyclePcmBuffer(pkt.samples)
                }
            }
        }
    }

    private fun startIncomingBinaryConsumer() {
        incomingBinaryConsumerJob?.cancel()
        incomingBinaryConsumerJob = scope.launch(Dispatchers.IO) {
            for (item in incomingBinaryChannel) {
                try {
                    processIncomingBinaryFile(item.meta, item.tempFile, item.crcValid)
                } catch (_: Exception) {
                } finally {
                    if (item.tempFile.exists()) {
                        runCatching { item.tempFile.delete() }
                    }
                }
            }
        }
    }

    private fun enqueueIncomingBinaryFile(meta: JSONObject, tempFile: File, crcValid: Boolean) {
        val enqueued = incomingBinaryChannel.trySend(IncomingBinaryFile(meta, tempFile, crcValid))
        if (!enqueued.isSuccess) {
            runCatching { tempFile.delete() }
            if (meta.optString("purpose") == "WORD_IMAGE_SYNC") {
                val projectId = meta.optLong("projectId", 0L)
                val imageToken = meta.optString("imageToken", "")
                if (projectId > 0L && imageToken.isNotBlank()) {
                    requestedImageKeys.remove("${projectId}:${imageToken}")
                }
            }
        }
    }

    private fun pushUiAudioTelemetryThrottled(dbfs: Float, isClipping: Boolean) {
        val now = monotonicMillis()
        val prev = lastTelemetryUiPushMs.get()
        val isClippingEdge = isClipping && !_remoteIsClipping.value
        if (!isClippingEdge && now - prev < 50L) return
        if (!lastTelemetryUiPushMs.compareAndSet(prev, now) && !isClippingEdge) return
        _remoteDbfs.value = dbfs
        _remoteIsClipping.value = isClipping
        appendWaveformDbfs(dbfs)
    }

    private fun wireRecorderLiveTelemetry(recorder: AudioRecorder) {
        recorder.onLivePcmFrame = { samples, count, rate, dbfs, clip ->
            if (_isConnected.value && count > 0) {
                val copyLen = minOf(count, samples.size)
                if (copyLen > 0) {
                    val buf = borrowPcmBuffer(copyLen)
                    System.arraycopy(samples, 0, buf, 0, copyLen)
                    val res = livePcmChannel.trySend(LivePcmPacket(buf, copyLen, rate, dbfs, clip))
                    if (!res.isSuccess) {
                        recyclePcmBuffer(buf)
                    }
                }
            }
        }
    }

    private fun appendWaveformDbfs(dbfs: Float) {
        val norm = ((dbfs + 60f) / 60f).coerceIn(0.03f, 1f)
        val snapshot = synchronized(waveformLock) {
            waveformRing[waveformRingWriteIdx] = norm
            waveformRingWriteIdx = (waveformRingWriteIdx + 1) % waveformRing.size
            if (waveformRingCount < waveformRing.size) {
                waveformRingCount++
            }
            val out = FloatArray(waveformRingCount)
            if (waveformRingCount < waveformRing.size) {
                System.arraycopy(waveformRing, 0, out, 0, waveformRingCount)
            } else {
                val tailLen = waveformRing.size - waveformRingWriteIdx
                System.arraycopy(waveformRing, waveformRingWriteIdx, out, 0, tailLen)
                if (waveformRingWriteIdx > 0) {
                    System.arraycopy(waveformRing, 0, out, tailLen, waveformRingWriteIdx)
                }
            }
            WaveformSnapshot(out)
        }
        _remoteWaveform.value = snapshot
    }

    fun defaultDeviceName(): String {
        val model = Build.MODEL.trim()
        return if (model.isNotEmpty()) model else S.wireless.fallbackDeviceName
    }

    fun refreshLocalAddresses() {
        if (scope.isActive) {
            scope.launch(Dispatchers.IO) {
                _localIpAddresses.value = WirelessLinkTransport.listLocalIpv4Addresses()
            }
        }
    }

    fun startDiscoveryScan() {
        refreshLocalAddresses()
        transport.startDiscoveryListener()
    }

    fun stopDiscoveryScan() {
        transport.stopDiscoveryListener()
    }

    private fun cancelActiveConnectJob() {
        val jobToCancel = synchronized(connectJobLock) {
            val prev = activeConnectJob
            activeConnectJob = null
            _isConnecting.value = false
            prev
        }
        jobToCancel?.cancel()
    }

    private fun cancelActiveHostStartJob(): Long {
        val (jobToCancel, nextGen) = synchronized(hostStartLock) {
            hostStartGeneration++
            val prev = activeHostStartJob
            activeHostStartJob = null
            prev to hostStartGeneration
        }
        jobToCancel?.cancel()
        return nextGen
    }

    private fun isHostStartGenerationCurrent(gen: Long): Boolean = synchronized(hostStartLock) {
        hostStartGeneration == gen
    }

    private fun prepareHostSessionState(
        hostRole: LinkRole,
        initialMicOwner: ActiveMicOwner,
        cancelPendingConnect: Boolean = true
    ): String {
        if (cancelPendingConnect) {
            cancelActiveConnectJob()
        }
        val pin = (100000 + secureRandom.nextInt(900000)).toString()
        currentSessionCode = generateSessionCode()
        latestCoachingState = null
        connectedPeerRole = LinkRole.STANDALONE
        latestLocalNoteEditSeqByWord.clear()
        lastAppliedWordDeltaSeqByWord.clear()
        _pairingPin.value = pin
        _activeMicOwner.value = initialMicOwner
        _isProjectHost.value = true
        _isConnected.value = false
        _isHostingWaiting.value = true
        _hostingTcpPort.value = 0
        _statusBanner.value = null
        refreshLocalAddresses()

        val snap = bridge.buildCurrentSessionSnapshot(
            activeMicOwner = initialMicOwner,
            policy = _promptPolicy.value,
            sessionCode = currentSessionCode,
            latestCoaching = null
        )
        _sessionSnapshot.value = snap
        return pin
    }

    private fun finalizeHostStartResult(hostRole: LinkRole, port: Int): Int {
        if (port <= 0) {
            _isHostingWaiting.value = false
            _isProjectHost.value = false
            _hostingTcpPort.value = 0
            _activeRole.value = LinkRole.STANDALONE
            _statusBanner.value = S.wireless.errConnectionFailedFallback
            return 0
        }
        _hostingTcpPort.value = port
        // Enter role preview once peer connects; keep waiting state visible in Pairing Dialog
        _activeRole.value = hostRole
        return port
    }

    /**
     * Starts hosting on the Project Host device (blocking; kept for unit tests).
     * [hostRole] can be either `LinkRole.CONTROLLER` ("本机作遥控端") or `LinkRole.PROMPT_DISPLAY` ("本机作看读端").
     */
    fun startHostingSession(
        hostRole: LinkRole,
        initialMicOwner: ActiveMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
        preferredPort: Int = 0
    ): Int {
        cancelActiveHostStartJob()
        val pin = prepareHostSessionState(hostRole, initialMicOwner)
        val port = transport.startHosting(
            deviceName = defaultDeviceName(),
            role = hostRole,
            pin = pin,
            projectNameProvider = {
                bridge.buildCurrentSessionSnapshot(
                    activeMicOwner = _activeMicOwner.value,
                    policy = _promptPolicy.value,
                    sessionCode = currentSessionCode,
                    latestCoaching = latestCoachingState,
                    includeWordList = false
                ).projectName
            },
            preferredPort = preferredPort,
            hasActiveProjectProvider = { hasLocalActiveProjects() }
        )
        return finalizeHostStartResult(hostRole, port)
    }

    /**
     * Non-blocking host-start entry point for UI callers.
     * Prepares the waiting state immediately on the caller thread, binds TCP/UDP sockets on [Dispatchers.IO],
     * and guards completion with a host-start generation so [cancelOrDisconnect] cancels stale startups cleanly.
     */
    fun launchHostingSession(
        hostRole: LinkRole,
        initialMicOwner: ActiveMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
        preferredPort: Int = 0
    ) {
        val myGen = cancelActiveHostStartJob()
        val pin = prepareHostSessionState(hostRole, initialMicOwner)
        if (!scope.isActive) {
            finalizeHostStartResult(hostRole, 0)
            return
        }
        val job = scope.launch(Dispatchers.IO) {
            val myJob = coroutineContext[Job]
            try {
                if (!isHostStartGenerationCurrent(myGen)) return@launch
                val port = transport.startHostingAsync(
                    deviceName = defaultDeviceName(),
                    role = hostRole,
                    pin = pin,
                    projectNameProvider = {
                        bridge.buildCurrentSessionSnapshot(
                            activeMicOwner = _activeMicOwner.value,
                            policy = _promptPolicy.value,
                            sessionCode = currentSessionCode,
                            latestCoaching = latestCoachingState
                        ).projectName
                    },
                    preferredPort = preferredPort,
                    hasActiveProjectProvider = { hasLocalActiveProjects() },
                    shouldCancel = { !isHostStartGenerationCurrent(myGen) }
                )
                if (isHostStartGenerationCurrent(myGen)) {
                    finalizeHostStartResult(hostRole, port)
                }
            } finally {
                synchronized(hostStartLock) {
                    if (activeHostStartJob === myJob) {
                        activeHostStartJob = null
                    }
                }
            }
        }
        val superseded = synchronized(hostStartLock) {
            if (hostStartGeneration == myGen) {
                activeHostStartJob = job
                false
            } else {
                true
            }
        }
        if (superseded) {
            job.cancel()
        }
    }

    private suspend fun startHostingSessionAsync(
        hostRole: LinkRole,
        initialMicOwner: ActiveMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
        preferredPort: Int = 0
    ): Int {
        val myGen = cancelActiveHostStartJob()
        val pin = prepareHostSessionState(hostRole, initialMicOwner, cancelPendingConnect = false)
        val port = transport.startHostingAsync(
            deviceName = defaultDeviceName(),
            role = hostRole,
            pin = pin,
            projectNameProvider = {
                bridge.buildCurrentSessionSnapshot(
                    activeMicOwner = _activeMicOwner.value,
                    policy = _promptPolicy.value,
                    sessionCode = currentSessionCode,
                    latestCoaching = latestCoachingState,
                    includeWordList = false
                ).projectName
            },
            preferredPort = preferredPort,
            hasActiveProjectProvider = { hasLocalActiveProjects() },
            shouldCancel = { !isHostStartGenerationCurrent(myGen) }
        )
        if (!isHostStartGenerationCurrent(myGen)) {
            return 0
        }
        return finalizeHostStartResult(hostRole, port)
    }

    private fun revertFailedConnectionState() {
        transport.disconnect(notifyPeer = false)
        _isProjectHost.value = false
        _isHostingWaiting.value = false
        _isConnected.value = false
        _hostingTcpPort.value = 0
        connectedPeerRole = LinkRole.STANDALONE
        peerCaptureActive = false
        latestCoachingState = null
        _activeRole.value = LinkRole.STANDALONE
        _sessionSnapshot.value = RemoteSessionSnapshot(hasSnapshotArrived = false, policy = _promptPolicy.value)
        syncRecorderStandbyState()
    }

    private suspend fun runTrackedConnect(block: suspend () -> Result<LinkRole>): Result<LinkRole> {
        val deferred = synchronized(connectJobLock) {
            activeConnectJob?.cancel()
            _isConnecting.value = true
            scope.async(Dispatchers.IO) {
                val myJob = coroutineContext[Job]
                try {
                    block()
                } catch (e: CancellationException) {
                    val stillCurrent = synchronized(connectJobLock) {
                        activeConnectJob === myJob
                    }
                    if (stillCurrent) {
                        revertFailedConnectionState()
                    }
                    throw e
                } finally {
                    synchronized(connectJobLock) {
                        if (activeConnectJob === myJob) {
                            activeConnectJob = null
                            _isConnecting.value = false
                        }
                    }
                }
            }.also { activeConnectJob = it }
        }
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            // If the caller's scope (e.g. pairing dialog rememberCoroutineScope) is cancelled,
            // cancel the tracked coordinator connect job so the socket closes immediately and
            // no zombie STANDALONE connection is stranded.
            deferred.cancel(e)
            throw e
        }
    }

    private suspend fun joinPeerSessionInternal(ip: String, port: Int, pin: String = ""): Result<LinkRole> {
        cancelActiveHostStartJob()
        _statusBanner.value = null
        latestCoachingState = null
        // Clear host role and stale remote snapshot BEFORE calling connectToHost so onPeerConnected
        // never observes stale host flags or broadcasts an empty snapshot back to the real Host.
        _isProjectHost.value = false
        _isHostingWaiting.value = false
        _hostingTcpPort.value = 0
        connectedPeerRole = LinkRole.STANDALONE
        peerCaptureActive = false
        latestLocalNoteEditSeqByWord.clear()
        lastAppliedWordDeltaSeqByWord.clear()
        _sessionSnapshot.value = RemoteSessionSnapshot(hasSnapshotArrived = false, policy = _promptPolicy.value)

        val res = transport.connectToHost(
            ip = ip,
            port = port,
            pin = pin,
            deviceName = defaultDeviceName()
        )
        if (res.isFailure) {
            revertFailedConnectionState()
            return Result.failure(res.exceptionOrNull() ?: IllegalStateException(S.wireless.errConnectionFailedFallback))
        }
        val (assignedRole, _) = res.getOrThrow()
        _isProjectHost.value = false
        _isHostingWaiting.value = false
        _activeRole.value = assignedRole
        syncRecorderStandbyState()
        transport.sendJson(JSONObject().put("type", "REQUEST_SNAPSHOT"))
        flushPendingSyncQueue()
        return Result.success(assignedRole)
    }

    /**
     * Joins an existing session hosted by another device at [ip]:[port] using [pin] (empty string for 1-tap LAN pair).
     */
    suspend fun joinPeerSession(ip: String, port: Int, pin: String = ""): Result<LinkRole> =
        runTrackedConnect { joinPeerSessionInternal(ip = ip, port = port, pin = pin) }

    /**
     * Connects to an auto-discovered peer authenticated by its 6-digit [pin].
     * If this device holds the wordlists while the waiting peer (e.g. a blank tablet in Prompt Display mode)
     * has no projects, automatically hosts on this device and invites the peer to reverse-join using [pin].
     */
    suspend fun connectToDiscoveredPeer(
        peer: DiscoveredPeer,
        localHasProjects: Boolean,
        preferredLocalRole: LinkRole? = null,
        pin: String = ""
    ): Result<LinkRole> = runTrackedConnect {
        val normalizedPin = pin.trim()
        if (localHasProjects && !peer.hasActiveProject) {
            val hostRole = preferredLocalRole?.takeIf { it != LinkRole.STANDALONE } ?: peer.peerExpectedRole
            val myPort = startHostingSessionAsync(
                hostRole = hostRole,
                initialMicOwner = _activeMicOwner.value
            )
            if (myPort > 0) {
                val acked = transport.sendReverseJoinInvite(
                    targetIp = peer.ipAddress,
                    targetPort = peer.tcpPort,
                    myHostingPort = myPort,
                    targetPin = normalizedPin,
                    inviterPin = _pairingPin.value
                )
                if (acked) {
                    var elapsed = 0L
                    while (elapsed < 3500L && !_isConnected.value) {
                        delay(80L)
                        elapsed += 80L
                    }
                    if (_isConnected.value) {
                        return@runTrackedConnect Result.success(_activeRole.value)
                    }
                }
            }
        }
        joinPeerSessionInternal(ip = peer.ipAddress, port = peer.tcpPort, pin = normalizedPin)
    }

    @JvmOverloads
    fun cancelOrDisconnect(notifyPeer: Boolean = true) {
        val wasProjectHost = _isProjectHost.value
        cancelActiveHostStartJob()
        cancelActiveConnectJob()
        stopRemoteAudition()
        earMonitor.setMonitoringEnabled(false)
        auxiliaryRecorder.setStandbyPreRollActive(false)
        bridge.sharedRecorder.setStandbyPreRollActive(false)
        if (wasProjectHost && bridge.sharedRecorder.isRecording.value) {
            if (scope.isActive) {
                runOnMainImmediate {
                    if (bridge.sharedRecorder.isRecording.value) {
                        bridge.performLocalStopRecording()
                    }
                }
            } else {
                val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                cleanupScope.launch {
                    try {
                        bridge.sharedRecorder.stopRecording(0L)
                    } finally {
                        cleanupScope.cancel()
                    }
                }
            }
        }
        val auxToken = synchronized(auxCaptureLock) {
            activeAuxCaptureGeneration++
            val t = activeAuxCaptureToken
            activeAuxCaptureToken = 0L
            activeAuxCaptureMeta = null
            activeAuxCaptureFile = null
            t
        }
        if (auxiliaryRecorder.isRecording.value) {
            if (auxToken != 0L) {
                auxiliaryRecorder.markStoppingImmediate(auxToken)
            }
            if (scope.isActive) {
                scope.launch(Dispatchers.IO) {
                    auxiliaryRecorder.stopRecording(0L, expectedToken = auxToken)
                }
            } else {
                // Safe teardown when called from ViewModel.onCleared() after viewModelScope is cancelled
                val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                cleanupScope.launch {
                    try {
                        auxiliaryRecorder.stopRecording(0L, expectedToken = auxToken)
                    } finally {
                        cleanupScope.cancel()
                    }
                }
            }
        }
        transport.disconnect(notifyPeer = notifyPeer && scope.isActive)
        _isProjectHost.value = false
        _isHostingWaiting.value = false
        _hostingTcpPort.value = 0
        _isConnected.value = false
        _connectionEpoch.value = 0
        connectedPeerRole = LinkRole.STANDALONE
        latestCoachingState = null
        peerCaptureActive = false
        _peerDeviceName.value = ""
        _rttMs.value = 0
        _activeRole.value = LinkRole.STANDALONE
        _remoteDbfs.value = -60f
        _remoteIsClipping.value = false
        synchronized(waveformLock) {
            waveformRing.fill(0f)
            waveformRingCount = 0
            waveformRingWriteIdx = 0
        }
        _remoteWaveform.value = WaveformSnapshot.EMPTY
        _sessionSnapshot.value = RemoteSessionSnapshot(hasSnapshotArrived = false, policy = _promptPolicy.value)
        requestedImageKeys.clear()
        unavailableImageKeys.clear()
        latestLocalNoteEditSeqByWord.clear()
        lastAppliedWordDeltaSeqByWord.clear()
        if (scope.isActive) {
            scope.launch(Dispatchers.IO) {
                pendingSyncMutex.withLock {
                    inFlightSyncFiles.retainAll(sendingSyncFiles)
                }
            }
        }
    }

    // =========================================================================
    // Policy & Mic Routing Updates
    // =========================================================================

    fun updatePromptPolicy(transform: (PromptDisplayPolicy) -> PromptDisplayPolicy) {
        var next = _promptPolicy.value
        _promptPolicy.update { cur ->
            transform(cur).also { next = it }
        }
        next.saveToPrefs(prefs)
        _sessionSnapshot.update { it.copy(policy = next) }
        if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "POLICY_UPDATE")
                    put("policy", next.toJson())
                }
            )
        }
    }

    fun resetPromptPolicyToDefault() {
        val def = PromptDisplayPolicy()
        _promptPolicy.value = def
        def.saveToPrefs(prefs)
        _sessionSnapshot.update { it.copy(policy = def) }
        if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "POLICY_UPDATE")
                    put("policy", def.toJson())
                }
            )
        }
    }

    fun toggleIntermissionBreak() {
        updatePromptPolicy { it.copy(isIntermissionBreak = !it.isIntermissionBreak) }
    }

    fun toggleTemporaryRemarkForCurrentWord() {
        updatePromptPolicy {
            it.copy(revealRemarkTemporaryForCurrentWord = !it.revealRemarkTemporaryForCurrentWord)
        }
    }

    fun toggleTemporaryTextVisibilityForCurrentWord() {
        updatePromptPolicy {
            it.copy(toggleTextTemporaryForCurrentWord = !it.toggleTextTemporaryForCurrentWord)
        }
    }

    private fun remoteImageCacheFile(projectId: Long, imageToken: String): File {
        val safeToken = imageToken
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "img" }
        return File(WordImageManager.getLinkImageCacheDir(context), "p${projectId}_$safeToken")
    }

    fun isRemoteWordImageUnavailable(projectId: Long, imageToken: String): Boolean {
        if (projectId <= 0L || imageToken.isBlank()) return false
        return "${projectId}:${imageToken}" in unavailableImageKeys
    }

    private fun requestWordImageFromHostIfNeeded(projectId: Long, wordId: Long, imageToken: String) {
        if (_isProjectHost.value || !_isConnected.value || projectId <= 0L || imageToken.isBlank()) return
        val cached = remoteImageCacheFile(projectId, imageToken)
        if (cached.exists() && cached.length() > 0L) return
        val reqKey = "${projectId}:${imageToken}"
        if (reqKey in unavailableImageKeys) return
        val now = monotonicMillis()
        val prevTs = requestedImageKeys[reqKey]
        if (prevTs != null && (now - prevTs) < IMAGE_REQUEST_RETRY_TIMEOUT_MS) return
        val claimed = if (prevTs == null) {
            requestedImageKeys.putIfAbsent(reqKey, now) == null
        } else {
            requestedImageKeys.replace(reqKey, prevTs, now)
        }
        if (!claimed) return
        transport.sendJson(
            JSONObject().apply {
                put("type", "CMD_REQUEST_WORD_IMAGE")
                put("projectId", projectId)
                put("wordId", wordId)
                put("imageToken", imageToken)
            }
        )
    }

    private fun prefetchSnapshotImages(snap: RemoteSessionSnapshot) {
        if (_isProjectHost.value || !_isConnected.value || snap.projectId <= 0L || snap.words.isEmpty()) return
        val cur = snap.currentSeqPos
        val candidatePositions = listOf(cur, cur + 1, cur - 1, cur + 2)
        for (pos in candidatePositions) {
            val w = snap.words.getOrNull(pos) ?: continue
            if (w.imageToken.isNotBlank()) {
                requestWordImageFromHostIfNeeded(snap.projectId, w.wordId, w.imageToken)
            }
        }
    }

    /**
     * Resolves the local or peer-cached image [File] for a [RemoteWordItem], automatically requesting
     * missing images over TCP from the Project Host when acting as a secondary client.
     */
    fun resolveRemoteWordImageFile(projectId: Long, word: RemoteWordItem?): File? {
        if (word == null || projectId <= 0L || word.imageToken.isBlank()) return null
        if (_isProjectHost.value) {
            return bridge.resolveWordImageFile(projectId, word.wordId, word.imageToken)
        }
        val cached = remoteImageCacheFile(projectId, word.imageToken)
        if (cached.exists() && cached.length() > 0L) {
            return cached
        }
        if (_isConnected.value) {
            requestWordImageFromHostIfNeeded(projectId, word.wordId, word.imageToken)
        }
        return null
    }

    fun setActiveMicOwner(owner: ActiveMicOwner) {
        if (_activeMicOwner.value == owner) return
        _activeMicOwner.value = owner
        _sessionSnapshot.update { it.copy(activeMicOwner = owner) }
        syncRecorderStandbyState()
        if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "MIC_OWNER_UPDATE")
                    put("activeMicOwner", owner.name)
                }
            )
        }
    }

    // =========================================================================
    // Synchronized Actions (Invoked from either 遥控端 or permitted 看读端)
    // =========================================================================

    fun requestToggleRecording(initiatedByRole: LinkRole = _activeRole.value) {
        if (_sessionSnapshot.value.isRecording ||
            bridge.sharedRecorder.isRecording.value ||
            auxiliaryRecorder.isRecording.value
        ) {
            requestStopRecording(fromHoldRelease = false, initiatedByRole = initiatedByRole)
        } else {
            requestStartRecording()
        }
    }

    fun requestStartRecording() {
        stopRemoteAudition()
        latestCoachingState = null
        _sessionSnapshot.update { it.copy(latestCoaching = null) }

        val micRole = if (_activeMicOwner.value == ActiveMicOwner.PROMPT_DISPLAY_MIC) {
            LinkRole.PROMPT_DISPLAY
        } else {
            LinkRole.CONTROLLER
        }

        if (_activeRole.value == micRole) {
            startCaptureOnThisDevice()
        } else if (_isConnected.value) {
            val snap = currentAuthoritativeSnapshot()
            val curWord = snap.currentWord ?: return
            val spk = snap.currentSpeakerSummary
            peerCaptureActive = true
            _sessionSnapshot.update { it.copy(isRecording = true, latestCoaching = null) }
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_START_CAPTURE")
                    put("sessionCode", snap.sessionCode.ifBlank { currentSessionCode })
                    put("projectId", snap.projectId)
                    put("projectName", snap.projectName)
                    put("wordId", curWord.wordId)
                    put("wordText", curWord.text)
                    put("wordRemark", curWord.remark)
                    put("wordGroup", curWord.groupName)
                    put("speakerNote", curWord.speakerNote)
                    put("speakerId", snap.speakerId)
                    put("speakerName", snap.speakerName)
                    put("speakerGender", spk?.gender ?: "")
                    put("speakerAge", spk?.age ?: 0)
                    put("speakerDialect", spk?.dialect ?: "")
                    put("seqPos", snap.currentSeqPos)
                    put("originalIndex", curWord.originalIndex)
                }
            )
        }
    }

    fun requestStopRecording(
        fromHoldRelease: Boolean = false,
        initiatedByRole: LinkRole = _activeRole.value,
        immediateForNavigation: Boolean = false
    ) {
        val recordedByPromptSelfControl =
            initiatedByRole == LinkRole.PROMPT_DISPLAY && _promptPolicy.value.allowPromptStartStopRecord

        val micRole = if (_activeMicOwner.value == ActiveMicOwner.PROMPT_DISPLAY_MIC) {
            LinkRole.PROMPT_DISPLAY
        } else {
            LinkRole.CONTROLLER
        }

        if (_activeRole.value == micRole) {
            stopCaptureOnThisDevice(
                fromHoldRelease = fromHoldRelease,
                recordedByPromptSelfControl = recordedByPromptSelfControl,
                tailHangoverMs = if (immediateForNavigation) 0L else 115L
            )
        } else if (_isConnected.value) {
            peerCaptureActive = false
            _sessionSnapshot.update { it.copy(isRecording = false) }
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_STOP_CAPTURE")
                    put("fromHoldRelease", fromHoldRelease)
                    put("recordedByPromptSelfControl", recordedByPromptSelfControl)
                    put("immediateForNavigation", immediateForNavigation)
                }
            )
        }
    }

    private fun stopActiveCaptureBeforeWordNavigation() {
        if (_sessionSnapshot.value.isRecording ||
            bridge.sharedRecorder.isRecording.value ||
            auxiliaryRecorder.isRecording.value
        ) {
            requestStopRecording(
                fromHoldRelease = false,
                immediateForNavigation = true
            )
        }
    }

    fun requestNextWord() {
        stopActiveCaptureBeforeWordNavigation()
        latestCoachingState = null
        resetTemporaryRemarkOnTurn()
        if (_isProjectHost.value) {
            bridge.performLocalNextWord()
            broadcastSnapshotFromProjectHost(includeWordList = false)
        } else if (_isConnected.value) {
            _sessionSnapshot.update { it.copy(latestCoaching = null) }
            transport.sendJson(JSONObject().put("type", "CMD_NAV").put("op", "NEXT"))
        }
    }

    fun requestPrevWord() {
        stopActiveCaptureBeforeWordNavigation()
        latestCoachingState = null
        resetTemporaryRemarkOnTurn()
        if (_isProjectHost.value) {
            bridge.performLocalPrevWord()
            broadcastSnapshotFromProjectHost(includeWordList = false)
        } else if (_isConnected.value) {
            _sessionSnapshot.update { it.copy(latestCoaching = null) }
            transport.sendJson(JSONObject().put("type", "CMD_NAV").put("op", "PREV"))
        }
    }

    fun requestJumpNextUnrecorded() {
        stopActiveCaptureBeforeWordNavigation()
        latestCoachingState = null
        resetTemporaryRemarkOnTurn()
        if (_isProjectHost.value) {
            bridge.performLocalJumpNextUnrecorded()
            broadcastSnapshotFromProjectHost(includeWordList = false)
        } else if (_isConnected.value) {
            _sessionSnapshot.update { it.copy(latestCoaching = null) }
            transport.sendJson(JSONObject().put("type", "CMD_NAV").put("op", "NEXT_UNRECORDED"))
        }
    }

    fun requestSelectWordSeqPos(seqPos: Int) {
        stopActiveCaptureBeforeWordNavigation()
        latestCoachingState = null
        resetTemporaryRemarkOnTurn()
        if (_isProjectHost.value) {
            bridge.performLocalSelectSeqPos(seqPos)
            broadcastSnapshotFromProjectHost(includeWordList = false)
        } else if (_isConnected.value) {
            _sessionSnapshot.update { it.copy(latestCoaching = null) }
            transport.sendJson(
                JSONObject().put("type", "CMD_NAV").put("op", "SELECT").put("seqPos", seqPos)
            )
        }
    }

    private fun prepareForShuffleChange() {
        stopRemoteAudition()
        latestCoachingState = null
        if (_sessionSnapshot.value.isRecording || bridge.sharedRecorder.isRecording.value || auxiliaryRecorder.isRecording.value) {
            requestStopRecording(fromHoldRelease = false)
        }
        resetTemporaryRemarkOnTurn()
    }

    fun requestToggleShuffle(): Boolean {
        prepareForShuffleChange()
        val currentEnabled = if (_isProjectHost.value || !_isConnected.value) {
            currentAuthoritativeSnapshot().isShuffleEnabled
        } else {
            _sessionSnapshot.value.isShuffleEnabled
        }
        val targetEnabled = !currentEnabled
        if (_isProjectHost.value) {
            bridge.performLocalToggleShuffle()
            broadcastSnapshotFromProjectHost(includeWordList = true)
        } else if (_isConnected.value) {
            _sessionSnapshot.update {
                it.copy(
                    isShuffleEnabled = targetEnabled,
                    latestCoaching = null
                )
            }
            transport.sendJson(
                JSONObject().put("type", "CMD_SHUFFLE").put("op", "SET_ENABLED").put("enabled", targetEnabled)
            )
        } else {
            bridge.performLocalToggleShuffle()
        }
        return targetEnabled
    }

    fun requestSetShuffleEnabled(enabled: Boolean) {
        prepareForShuffleChange()
        if (_isProjectHost.value) {
            bridge.performLocalSetShuffleEnabled(enabled)
            broadcastSnapshotFromProjectHost(includeWordList = true)
        } else if (_isConnected.value) {
            _sessionSnapshot.update {
                it.copy(
                    isShuffleEnabled = enabled,
                    latestCoaching = null
                )
            }
            transport.sendJson(
                JSONObject().put("type", "CMD_SHUFFLE").put("op", "SET_ENABLED").put("enabled", enabled)
            )
        } else {
            bridge.performLocalSetShuffleEnabled(enabled)
        }
    }

    fun requestSetShufflingMode(modeName: String) {
        prepareForShuffleChange()
        if (_isProjectHost.value) {
            bridge.performLocalSetShufflingMode(modeName)
            broadcastSnapshotFromProjectHost(includeWordList = true)
        } else if (_isConnected.value) {
            _sessionSnapshot.update {
                it.copy(
                    isShuffleEnabled = true,
                    shufflingMode = modeName,
                    latestCoaching = null
                )
            }
            transport.sendJson(
                JSONObject().put("type", "CMD_SHUFFLE").put("op", "SET_MODE").put("mode", modeName)
            )
        } else {
            bridge.performLocalSetShufflingMode(modeName)
        }
    }

    fun requestReshuffle() {
        prepareForShuffleChange()
        if (_isProjectHost.value) {
            bridge.performLocalReshuffle()
            broadcastSnapshotFromProjectHost(includeWordList = true)
        } else if (_isConnected.value) {
            _sessionSnapshot.update {
                it.copy(
                    isShuffleEnabled = true,
                    latestCoaching = null
                )
            }
            transport.sendJson(
                JSONObject().put("type", "CMD_SHUFFLE").put("op", "RESHUFFLE")
            )
        } else {
            bridge.performLocalReshuffle()
        }
    }

    fun requestUpdateSpeakerNote(wordId: Long, newNote: String) {
        val seq = noteEditSeqGenerator.incrementAndGet()
        latestLocalNoteEditSeqByWord[wordId] = seq

        // Optimistic update on local snapshot
        _sessionSnapshot.update { snap ->
            val updatedWords = snap.words.map {
                if (it.wordId == wordId) it.copy(speakerNote = newNote) else it
            }
            snap.copy(words = updatedWords)
        }

        if (_isProjectHost.value) {
            scope.launch(Dispatchers.IO) {
                bridge.performLocalUpdateSpeakerNoteAwait(wordId, newNote)
                val snapNow = currentAuthoritativeSnapshot()
                broadcastWordDeltaFromProjectHost(
                    RemoteWordDeltaUpdate(
                        projectId = snapNow.projectId,
                        speakerId = snapNow.speakerId,
                        wordId = wordId,
                        editSeq = seq,
                        speakerNote = newNote.trim()
                    )
                )
            }
        } else if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_UPDATE_NOTE")
                    put("wordId", wordId)
                    put("note", newNote)
                    put("editSeq", seq)
                }
            )
        }
    }

    fun requestToggleQualityFlag(wordId: Long) {
        if (_isProjectHost.value) {
            scope.launch(Dispatchers.IO) {
                val beforeSnap = currentAuthoritativeSnapshot()
                val beforeWord = beforeSnap.words.find { it.wordId == wordId }
                bridge.performLocalToggleQualityFlagAwait(wordId)
                if (beforeWord != null && beforeWord.isRecorded) {
                    val afterSnap = currentAuthoritativeSnapshot()
                    val afterWord = afterSnap.words.find { it.wordId == wordId }
                    val nextStatus = afterWord?.qualityStatus?.takeIf { it != beforeWord.qualityStatus }
                        ?: if ((beforeWord.qualityStatus ?: "正常") == "正常") "人工标重录" else "正常"
                    val seq = noteEditSeqGenerator.incrementAndGet()
                    broadcastWordDeltaFromProjectHost(
                        RemoteWordDeltaUpdate(
                            projectId = afterSnap.projectId,
                            speakerId = afterSnap.speakerId,
                            wordId = wordId,
                            editSeq = seq,
                            qualityStatus = nextStatus
                        )
                    )
                }
            }
        } else if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_TOGGLE_FLAG")
                    put("wordId", wordId)
                }
            )
        }
    }

    fun requestSelectProject(projectId: Long) {
        if (projectId <= 0L) return
        stopRemoteAudition()
        latestCoachingState = null
        if (_sessionSnapshot.value.isRecording || bridge.sharedRecorder.isRecording.value || auxiliaryRecorder.isRecording.value) {
            requestStopRecording(fromHoldRelease = false)
        }
        resetTemporaryRemarkOnTurn()
        if (_isProjectHost.value) {
            scope.launch(Dispatchers.IO) {
                bridge.performLocalSelectProjectAwait(projectId)
                val snapNow = currentAuthoritativeSnapshot()
                if (snapNow.projectId == projectId) {
                    broadcastSnapshotFromProjectHost(includeWordList = true)
                }
            }
        } else if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_SELECT_PROJECT")
                    put("projectId", projectId)
                }
            )
        }
    }

    fun requestSelectSpeaker(speakerId: Long) {
        if (speakerId <= 0L) return
        stopRemoteAudition()
        latestCoachingState = null
        if (_sessionSnapshot.value.isRecording || bridge.sharedRecorder.isRecording.value || auxiliaryRecorder.isRecording.value) {
            requestStopRecording(fromHoldRelease = false)
        }
        resetTemporaryRemarkOnTurn()
        if (_isProjectHost.value) {
            scope.launch(Dispatchers.IO) {
                bridge.performLocalSelectSpeakerAwait(speakerId)
                val snapNow = currentAuthoritativeSnapshot()
                if (snapNow.speakerId == speakerId) {
                    broadcastSnapshotFromProjectHost(includeWordList = true)
                }
            }
        } else if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_SELECT_SPEAKER")
                    put("speakerId", speakerId)
                }
            )
        }
    }

    fun requestCreateSpeaker(name: String, gender: String, age: Int, dialect: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        stopRemoteAudition()
        if (_isProjectHost.value) {
            scope.launch(Dispatchers.IO) {
                bridge.performLocalCreateSpeakerAwait(cleanName, gender, age, dialect.trim())
                val snapNow = currentAuthoritativeSnapshot()
                if (snapNow.speakerName == cleanName || snapNow.availableSpeakers.any { it.name == cleanName }) {
                    broadcastSnapshotFromProjectHost(includeWordList = true)
                }
            }
        } else if (_isConnected.value) {
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_CREATE_SPEAKER")
                    put("name", cleanName)
                    put("gender", gender)
                    put("age", age)
                    put("dialect", dialect.trim())
                }
            )
        }
    }

    /**
     * Plays the recorded `.wav` of the current word ONLY on the calling device (typically 遥控端 headphones)
     * without making any sound on the speaker's 看读端.
     */
    fun requestAuditionCurrentWordOnThisDevice() {
        if (_isRemoteAuditionPlaying.value) {
            stopRemoteAudition()
            return
        }
        val snap = currentAuthoritativeSnapshot()
        val word = snap.currentWord ?: return
        if (!word.isRecorded) {
            _statusBanner.value = S.wireless.wordHasNoRecording
            return
        }

        if (_isProjectHost.value) {
            val wav = bridge.resolveRecordedWavFile(snap.projectId, word.wordId, snap.speakerId)
            if (wav != null && wav.exists()) {
                playLocalAuditionFile(wav)
            } else {
                _statusBanner.value = S.wireless.syncInProgressWait
            }
        } else if (_isConnected.value) {
            _statusBanner.value = S.wireless.loadingAudition
            transport.sendJson(
                JSONObject().apply {
                    put("type", "CMD_REQUEST_AUDITION_WAV")
                    put("projectId", snap.projectId)
                    put("wordId", word.wordId)
                    put("speakerId", snap.speakerId)
                }
            )
        }
    }

    fun stopRemoteAudition() {
        val (playerToRelease, oldTemp) = synchronized(auditionLock) {
            val p = auditionPlayer
            val f = currentAuditionTempFile
            auditionPlayer = null
            currentAuditionTempFile = null
            p to f
        }
        if (playerToRelease != null) {
            try { playerToRelease.stop() } catch (_: Exception) {}
            try { playerToRelease.release() } catch (_: Exception) {}
        }
        if (oldTemp != null) {
            runCatching { oldTemp.delete() }
        }
        _isRemoteAuditionPlaying.value = false
    }

    private fun playLocalAuditionFile(file: File, deleteFileOnStop: Boolean = false) {
        stopRemoteAudition()
        var createdPlayer: MediaPlayer? = null
        try {
            val mp = MediaPlayer().apply {
                createdPlayer = this
                setDataSource(file.absolutePath)
                setOnCompletionListener { player ->
                    _isRemoteAuditionPlaying.value = false
                    val finishedTemp = synchronized(auditionLock) {
                        if (auditionPlayer === player) {
                            auditionPlayer = null
                            val f = currentAuditionTempFile
                            currentAuditionTempFile = null
                            f
                        } else {
                            null
                        }
                    }
                    try { player.release() } catch (_: Exception) {}
                    if (finishedTemp != null) {
                        runCatching { finishedTemp.delete() }
                    }
                }
                setOnErrorListener { player, _, _ ->
                    _isRemoteAuditionPlaying.value = false
                    val failedTemp = synchronized(auditionLock) {
                        if (auditionPlayer === player) {
                            auditionPlayer = null
                            val f = currentAuditionTempFile
                            currentAuditionTempFile = null
                            f
                        } else {
                            null
                        }
                    }
                    try { player.release() } catch (_: Exception) {}
                    if (failedTemp != null) {
                        runCatching { failedTemp.delete() }
                    }
                    true
                }
                prepare()
                start()
            }
            synchronized(auditionLock) {
                auditionPlayer = mp
                currentAuditionTempFile = if (deleteFileOnStop) file else null
            }
            _isRemoteAuditionPlaying.value = true
            _statusBanner.value = null
        } catch (_: Exception) {
            try { createdPlayer?.release() } catch (_: Exception) {}
            if (deleteFileOnStop) {
                runCatching { file.delete() }
            }
            _isRemoteAuditionPlaying.value = false
        }
    }

    private fun resetTemporaryRemarkOnTurn() {
        val pol = _promptPolicy.value
        if (pol.revealRemarkTemporaryForCurrentWord || pol.toggleTextTemporaryForCurrentWord) {
            updatePromptPolicy {
                it.copy(
                    revealRemarkTemporaryForCurrentWord = false,
                    toggleTextTemporaryForCurrentWord = false
                )
            }
        }
    }

    /**
     * Called by RecordingViewModel whenever project/speaker/words/recording state changes on Project Host.
     */
    fun notifyProjectHostStateChanged(includeWordList: Boolean = true) {
        if (_activeRole.value == LinkRole.STANDALONE || !_isProjectHost.value) return
        broadcastSnapshotFromProjectHost(includeWordList = includeWordList)
    }

    private fun currentAuthoritativeSnapshot(includeWordList: Boolean = true): RemoteSessionSnapshot {
        return if (_isProjectHost.value) {
            bridge.buildCurrentSessionSnapshot(
                activeMicOwner = _activeMicOwner.value,
                policy = _promptPolicy.value,
                sessionCode = currentSessionCode,
                latestCoaching = latestCoachingState,
                includeWordList = includeWordList
            )
        } else {
            _sessionSnapshot.value
        }
    }

    private fun broadcastWordDeltaFromProjectHost(delta: RemoteWordDeltaUpdate) {
        if (!_isProjectHost.value) return
        _sessionSnapshot.update { it.applyWordDelta(delta) }
        if (_isConnected.value) {
            transport.sendJson(delta.toJson())
        }
    }

    internal var testJsonSender: ((JSONObject) -> Unit)? = null

    private fun sendControlJson(json: JSONObject) {
        val customSender = testJsonSender
        if (customSender != null) {
            customSender(json)
        } else {
            transport.sendJson(json)
        }
    }

    internal fun setHostConnectionStateForTest(
        isHost: Boolean,
        isConnected: Boolean,
        role: LinkRole = if (isHost) LinkRole.CONTROLLER else LinkRole.PROMPT_DISPLAY,
        initialSnapshot: RemoteSessionSnapshot? = null
    ) {
        _activeRole.value = role
        _isProjectHost.value = isHost
        _isConnected.value = isConnected
        if (initialSnapshot != null) {
            _sessionSnapshot.value = initialSnapshot
        }
    }

    internal fun handleIncomingJsonForTest(json: JSONObject) {
        handleIncomingJson(json)
    }

    internal sealed class SnapshotWordDiff {
        object Identical : SnapshotWordDiff()
        data class SingleWordDelta(val delta: RemoteWordDeltaUpdate) : SnapshotWordDiff()
        object RequiresFullSnapshot : SnapshotWordDiff()
    }

    internal fun classifyWordListDiff(
        prev: RemoteSessionSnapshot,
        next: RemoteSessionSnapshot
    ): SnapshotWordDiff {
        if (!prev.hasSnapshotArrived) return SnapshotWordDiff.RequiresFullSnapshot
        if (prev.projectId != next.projectId ||
            prev.speakerId != next.speakerId ||
            prev.isShuffleEnabled != next.isShuffleEnabled ||
            prev.shufflingMode != next.shufflingMode ||
            prev.words.size != next.words.size
        ) {
            return SnapshotWordDiff.RequiresFullSnapshot
        }

        var changedIdx = -1
        for (i in prev.words.indices) {
            val pw = prev.words[i]
            val nw = next.words[i]
            if (pw == nw) continue
            if (pw.wordId != nw.wordId ||
                pw.seqPos != nw.seqPos ||
                pw.text != nw.text ||
                pw.remark != nw.remark ||
                pw.groupName != nw.groupName ||
                pw.imageToken != nw.imageToken ||
                pw.originalIndex != nw.originalIndex
            ) {
                return SnapshotWordDiff.RequiresFullSnapshot
            }
            if (changedIdx >= 0) {
                return SnapshotWordDiff.RequiresFullSnapshot
            }
            changedIdx = i
        }

        if (changedIdx < 0) return SnapshotWordDiff.Identical
        val pw = prev.words[changedIdx]
        val nw = next.words[changedIdx]
        val noteChanged = pw.speakerNote != nw.speakerNote
        val statusChanged = pw.qualityStatus != nw.qualityStatus
        val recChanged = pw.isRecorded != nw.isRecorded
        val durChanged = pw.durationMs != nw.durationMs
        val seq = noteEditSeqGenerator.incrementAndGet()
        return SnapshotWordDiff.SingleWordDelta(
            RemoteWordDeltaUpdate(
                projectId = next.projectId,
                speakerId = next.speakerId,
                wordId = nw.wordId,
                editSeq = seq,
                speakerNote = if (noteChanged) nw.speakerNote else null,
                qualityStatus = if (statusChanged) nw.qualityStatus else null,
                clearQualityStatus = statusChanged && nw.qualityStatus == null,
                isRecorded = if (recChanged) nw.isRecorded else null,
                durationMs = if (durChanged) nw.durationMs else null,
                recordedCount = if (recChanged) next.recordedCount else null
            )
        )
    }

    internal fun hasHeaderMetadataChanged(
        prev: RemoteSessionSnapshot,
        next: RemoteSessionSnapshot
    ): Boolean {
        return prev.sessionCode != next.sessionCode ||
            prev.projectId != next.projectId ||
            prev.projectName != next.projectName ||
            prev.speakerId != next.speakerId ||
            prev.speakerName != next.speakerName ||
            prev.currentSeqPos != next.currentSeqPos ||
            prev.totalWords != next.totalWords ||
            prev.recordedCount != next.recordedCount ||
            prev.isRecording != next.isRecording ||
            prev.isShuffleEnabled != next.isShuffleEnabled ||
            prev.shufflingMode != next.shufflingMode ||
            prev.activeMicOwner != next.activeMicOwner ||
            prev.carrierSentenceEnabled != next.carrierSentenceEnabled ||
            prev.carrierSentenceTemplate != next.carrierSentenceTemplate ||
            prev.quickToneSymbols != next.quickToneSymbols ||
            prev.quickIpaInitials != next.quickIpaInitials ||
            prev.quickIpaFinals != next.quickIpaFinals ||
            prev.quickFieldTags != next.quickFieldTags ||
            prev.availableProjects != next.availableProjects ||
            prev.availableSpeakers != next.availableSpeakers ||
            prev.policy != next.policy ||
            prev.latestCoaching != next.latestCoaching
    }

    internal fun broadcastSnapshotFromProjectHost(
        includeWordList: Boolean = true,
        overrideIsRecording: Boolean? = null,
        forceFullSnapshot: Boolean = false
    ) {
        if (!_isProjectHost.value) return
        val prev = _sessionSnapshot.value
        val effectiveOverride = overrideIsRecording ?: if (peerCaptureActive) true else null
        var effectiveIncludeWordList = includeWordList
        var effectiveForceFull = forceFullSnapshot
        var builtSnap = bridge.buildCurrentSessionSnapshot(
            activeMicOwner = _activeMicOwner.value,
            policy = _promptPolicy.value,
            overrideIsRecording = effectiveOverride,
            sessionCode = currentSessionCode,
            latestCoaching = latestCoachingState,
            includeWordList = effectiveIncludeWordList
        )
        val snap = if (!effectiveIncludeWordList &&
            prev.projectId == builtSnap.projectId &&
            prev.speakerId == builtSnap.speakerId
        ) {
            builtSnap.copy(words = prev.words)
        } else if (!effectiveIncludeWordList && builtSnap.projectId > 0L) {
            // Project or speaker changed: upgrade to a full snapshot so the host cache is never wiped to emptyList().
            effectiveIncludeWordList = true
            effectiveForceFull = true
            builtSnap = bridge.buildCurrentSessionSnapshot(
                activeMicOwner = _activeMicOwner.value,
                policy = _promptPolicy.value,
                overrideIsRecording = effectiveOverride,
                sessionCode = currentSessionCode,
                latestCoaching = latestCoachingState,
                includeWordList = true
            )
            builtSnap
        } else if (!effectiveIncludeWordList) {
            builtSnap.copy(words = prev.words)
        } else {
            builtSnap
        }
        _sessionSnapshot.value = snap
        if (!_isConnected.value) return

        if (effectiveIncludeWordList && !effectiveForceFull) {
            when (val diff = classifyWordListDiff(prev, snap)) {
                is SnapshotWordDiff.Identical -> {
                    if (hasHeaderMetadataChanged(prev, snap)) {
                        sendControlJson(
                            JSONObject().apply {
                                put("type", "SESSION_SNAPSHOT")
                                put("snapshot", snap.toJson(includeWordList = false))
                            }
                        )
                    }
                    return
                }
                is SnapshotWordDiff.SingleWordDelta -> {
                    sendControlJson(diff.delta.toJson())
                    if (hasHeaderMetadataChanged(prev, snap)) {
                        sendControlJson(
                            JSONObject().apply {
                                put("type", "SESSION_SNAPSHOT")
                                put("snapshot", snap.toJson(includeWordList = false))
                            }
                        )
                    }
                    return
                }
                is SnapshotWordDiff.RequiresFullSnapshot -> Unit
            }
        }
        sendControlJson(
            JSONObject().apply {
                put("type", "SESSION_SNAPSHOT")
                put("snapshot", snap.toJson(includeWordList = effectiveIncludeWordList))
            }
        )
    }

    private fun buildCoachingFeedbackForTake(
        wordId: Long,
        seqPos: Int,
        finalStatus: String,
        recordedByPromptSelfControl: Boolean
    ): PromptCoachingFeedback? {
        val messages = NaturalAudioCoach.fromStatus(
            qualityStatus = finalStatus,
            recordedByPromptSelfControl = recordedByPromptSelfControl
        ) ?: return null
        return PromptCoachingFeedback(
            wordId = wordId,
            seqPos = seqPos,
            qualityStatus = finalStatus,
            speakerHint = messages.speakerNaturalHint,
            controllerHint = messages.controllerTechnicalHint,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun shouldBlockAutoAdvanceForStatus(pol: PromptDisplayPolicy, finalStatus: String): Boolean {
        val holdGuardActive = pol.holdOnQualityIssueWhenAutoAdvance ||
            pol.audioCoachingMode == PromptAudioCoachingMode.GENTLE_AND_HOLD
        return holdGuardActive && SpeechQualityEvaluator.isBlockingForAutoAdvance(finalStatus)
    }

    // =========================================================================
    // Local / Auxiliary Audio Capture Execution
    // =========================================================================

    private fun startCaptureOnThisDevice(explicitMeta: JSONObject? = null) {
        latestCoachingState = null
        if (_isProjectHost.value) {
            bridge.performLocalStartRecording()
            broadcastSnapshotFromProjectHost(includeWordList = false, overrideIsRecording = true)
        } else {
            // Non-Project-Host device captures lossless 44.1/48kHz WAV into pending sync folder
            val snap = _sessionSnapshot.value
            val word = snap.currentWord
            val spk = snap.currentSpeakerSummary
            val projectId = explicitMeta?.optLong("projectId", snap.projectId) ?: snap.projectId
            val wordId = explicitMeta?.optLong("wordId", word?.wordId ?: 0L) ?: (word?.wordId ?: 0L)
            val speakerId = explicitMeta?.optLong("speakerId", snap.speakerId) ?: snap.speakerId
            val seqPos = explicitMeta?.optInt("seqPos", snap.currentSeqPos) ?: snap.currentSeqPos
            val origIdx = explicitMeta?.optInt("originalIndex", word?.originalIndex ?: seqPos)
                ?: (word?.originalIndex ?: seqPos)
            if (projectId <= 0L || wordId <= 0L) return

            val ts = System.currentTimeMillis()
            val outWav = File(pendingSyncDir, "sync_p${projectId}_w${wordId}_s${speakerId}_$ts.wav")
            val meta = JSONObject().apply {
                put("purpose", "RECORDED_TAKE_SYNC")
                put("sessionCode", explicitMeta?.optString("sessionCode", snap.sessionCode) ?: snap.sessionCode)
                put("projectId", projectId)
                put("projectName", explicitMeta?.optString("projectName", snap.projectName) ?: snap.projectName)
                put("wordId", wordId)
                put("wordText", explicitMeta?.optString("wordText", word?.text ?: "") ?: (word?.text ?: ""))
                put("wordRemark", explicitMeta?.optString("wordRemark", word?.remark ?: "") ?: (word?.remark ?: ""))
                put("wordGroup", explicitMeta?.optString("wordGroup", word?.groupName ?: "") ?: (word?.groupName ?: ""))
                put("speakerNote", explicitMeta?.optString("speakerNote", word?.speakerNote ?: "") ?: (word?.speakerNote ?: ""))
                put("speakerId", speakerId)
                put("speakerName", explicitMeta?.optString("speakerName", snap.speakerName) ?: snap.speakerName)
                put("speakerGender", explicitMeta?.optString("speakerGender", spk?.gender ?: "") ?: (spk?.gender ?: ""))
                put("speakerAge", explicitMeta?.optInt("speakerAge", spk?.age ?: 0) ?: (spk?.age ?: 0))
                put("speakerDialect", explicitMeta?.optString("speakerDialect", spk?.dialect ?: "") ?: (spk?.dialect ?: ""))
                put("seqPos", seqPos)
                put("originalIndex", origIdx)
                put("localFileName", outWav.name)
            }

            val started = synchronized(auxCaptureLock) {
                if (activeAuxCaptureToken != 0L || auxiliaryRecorder.isRecording.value) {
                    return@synchronized false
                }
                auxiliaryRecorder.setLowVolumeThreshold(prefs.getFloat("low_volume", 250f))
                auxiliaryRecorder.configureHardware(
                    targetSampleRate = prefs.getInt("sample_rate_hz", 44100),
                    sourceStrategy = prefs.getString("audio_source_strategy", "VOICE_RECOGNITION") ?: "VOICE_RECOGNITION",
                    enablePreRoll = prefs.getBoolean("pre_roll_enabled", true)
                )
                val token = auxiliaryRecorder.startRecording(
                    outputFile = outWav,
                    autoNextEnabled = false,
                    vadThreshold = 1200f,
                    silenceDurationMs = 1000L,
                    onAutoNextTriggered = {}
                )
                if (token == 0L) {
                    return@synchronized false
                }
                activeAuxCaptureGeneration++
                activeAuxCaptureToken = token
                activeAuxCaptureMeta = meta
                activeAuxCaptureFile = outWav
                true
            }
            if (!started) return

            _sessionSnapshot.update { it.copy(isRecording = true, latestCoaching = null) }
            transport.sendJson(
                JSONObject().apply {
                    put("type", "REMOTE_CAPTURE_STATE")
                    put("isRecording", true)
                }
            )
        }
    }

    private fun stopCaptureOnThisDevice(
        fromHoldRelease: Boolean = false,
        recordedByPromptSelfControl: Boolean = false,
        tailHangoverMs: Long = 115L
    ) {
        if (_isProjectHost.value) {
            scope.launch(Dispatchers.IO) {
                val completed = bridge.performLocalStopRecordingAwait(tailHangoverMs = tailHangoverMs)
                val pol = _promptPolicy.value

                if (completed != null) {
                    val coaching = buildCoachingFeedbackForTake(
                        wordId = completed.wordId,
                        seqPos = completed.seqPos,
                        finalStatus = completed.finalStatus,
                        recordedByPromptSelfControl = recordedByPromptSelfControl
                    )
                    latestCoachingState = coaching

                    var advancedToNext = false
                    if (fromHoldRelease && pol.autoAdvanceOnHoldRelease) {
                        if (shouldBlockAutoAdvanceForStatus(pol, completed.finalStatus)) {
                            _statusBanner.value = S.wireless.holdQualityNoticeStay.withArgs("status" to S.quality.displayStatus(completed.finalStatus))
                        } else {
                            withContext(Dispatchers.Main) {
                                resetTemporaryRemarkOnTurn()
                                advancedToNext = bridge.performLocalNextWord()
                            }
                            if (advancedToNext) {
                                latestCoachingState = null
                            }
                        }
                    }

                    broadcastSnapshotFromProjectHost(includeWordList = true, overrideIsRecording = false)

                    // In DUAL_FULL_MIRROR mode, mirror Host-captured WAV to the peer's Session Capsule
                    if (pol.storageMode == WirelessStorageMode.DUAL_FULL_MIRROR &&
                        _isConnected.value &&
                        completed.wavFile.exists() &&
                        completed.wavFile.length() > 44L
                    ) {
                        val snapNow = currentAuthoritativeSnapshot()
                        val spk = snapNow.currentSpeakerSummary
                        val mirrorMeta = JSONObject().apply {
                            put("purpose", "HOST_WAV_MIRROR_SYNC")
                            put("sessionCode", currentSessionCode)
                            put("projectName", snapNow.projectName)
                            put("speakerName", snapNow.speakerName)
                            put("speakerGender", spk?.gender ?: "")
                            put("speakerAge", spk?.age ?: 0)
                            put("speakerDialect", spk?.dialect ?: "")
                            put("seqPos", completed.seqPos)
                            put("originalIndex", completed.originalIndex)
                            put("wordText", completed.wordText)
                            put("wordRemark", completed.wordRemark)
                            put("wordGroup", completed.wordGroup)
                            put("speakerNote", completed.speakerNote)
                        }
                        transport.sendWavFileAsync(mirrorMeta, completed.wavFile)
                    }
                } else {
                    broadcastSnapshotFromProjectHost(includeWordList = true, overrideIsRecording = false)
                }
            }
        } else {
            val captured = synchronized(auxCaptureLock) {
                val tokenSnap = activeAuxCaptureToken
                val meta = activeAuxCaptureMeta
                val wavFile = activeAuxCaptureFile
                val genSnap = activeAuxCaptureGeneration
                activeAuxCaptureToken = 0L
                activeAuxCaptureMeta = null
                activeAuxCaptureFile = null
                if (tokenSnap == 0L && meta == null && wavFile == null) {
                    null
                } else {
                    AuxStopSnapshot(genSnap, tokenSnap, meta, wavFile)
                }
            } ?: return

            if (tailHangoverMs == 0L && captured.token != 0L) {
                auxiliaryRecorder.markStoppingImmediate(captured.token)
            }
            scope.launch(Dispatchers.IO) {
                val localQual = auxiliaryRecorder.stopRecording(
                    tailHangoverMs = tailHangoverMs,
                    expectedToken = captured.token,
                    expectedOutputFile = captured.wavFile
                )
                val stillCurrentCapture = synchronized(auxCaptureLock) {
                    activeAuxCaptureGeneration == captured.generation &&
                        activeAuxCaptureToken == 0L &&
                        !auxiliaryRecorder.isRecording.value
                }
                if (stillCurrentCapture) {
                    _sessionSnapshot.update { it.copy(isRecording = false) }
                    transport.sendJson(
                        JSONObject().apply {
                            put("type", "REMOTE_CAPTURE_STATE")
                            put("isRecording", false)
                        }
                    )
                }
                val meta = captured.meta
                val wavFile = captured.wavFile
                if (meta != null && wavFile != null && wavFile.exists() && wavFile.length() > 44L) {
                    meta.put("fromHoldRelease", fromHoldRelease)
                    meta.put("recordedByPromptSelfControl", recordedByPromptSelfControl)

                    val wavName = wavFile.name
                    val shouldSend = pendingSyncMutex.withLock {
                        // Save sidecar .json in pendingSyncDir until Project Host acknowledges with WAV_SYNC_ACK
                        val metaFile = File(pendingSyncDir, "$wavName.json")
                        metaFile.writeText(meta.toString(), Charsets.UTF_8)
                        refreshPendingSyncCountLocked()
                        if (_isConnected.value && wavFile.exists() && wavFile.length() > 44L && inFlightSyncFiles.add(wavName)) {
                            sendingSyncFiles.add(wavName)
                            true
                        } else {
                            false
                        }
                    }

                    val sent = if (shouldSend) {
                        val ok = try {
                            transport.sendWavFileAsync(meta, wavFile)
                        } finally {
                            withContext(NonCancellable) {
                                pendingSyncMutex.withLock {
                                    sendingSyncFiles.remove(wavName)
                                }
                            }
                        }
                        pendingSyncMutex.withLock {
                            if (!ok) {
                                inFlightSyncFiles.remove(wavName)
                                deferredAckFiles.remove(wavName)
                            } else if (deferredAckFiles.remove(wavName)) {
                                completeWavSyncAckLocked(wavName)
                            }
                        }
                        ok
                    } else {
                        false
                    }

                    if (!sent && (!_isConnected.value || shouldSend)) {
                        // Offline fallback: still surface local natural coaching on 看读端 even during a Wi-Fi blip
                        val offlineCoaching = buildCoachingFeedbackForTake(
                            wordId = meta.optLong("wordId", 0L),
                            seqPos = meta.optInt("seqPos", 0),
                            finalStatus = localQual.status,
                            recordedByPromptSelfControl = recordedByPromptSelfControl
                        )
                        _sessionSnapshot.update { it.copy(latestCoaching = offlineCoaching) }
                        _statusBanner.value = S.wireless.disconnectedSavedLocally
                    }
                }
            }
        }
    }

    private data class AuxStopSnapshot(
        val generation: Long,
        val token: Long,
        val meta: JSONObject?,
        val wavFile: File?
    )

    private fun archiveSyncFileIntoLocalCapsule(
        meta: JSONObject,
        sourceWav: File,
        deleteSourceAfterCopy: Boolean
    ) {
        if (!sourceWav.exists() || sourceWav.length() <= 44L) return
        val snap = _sessionSnapshot.value
        val spk = snap.currentSpeakerSummary
        val sessionCode = meta.optString("sessionCode", snap.sessionCode).ifBlank { currentSessionCode }
        val projName = meta.optString("projectName", snap.projectName).ifBlank { S.wireless.linkedWordlistFallback }
        val spkName = meta.optString("speakerName", snap.speakerName).ifBlank { S.common.defaultSpeakerFallback }
        val spkGender = meta.optString("speakerGender", spk?.gender ?: "")
        val spkAge = meta.optInt("speakerAge", spk?.age ?: 0)
        val spkDialect = meta.optString("speakerDialect", spk?.dialect ?: "")
        val seqPos = meta.optInt("seqPos", 0)
        val wordId = meta.optLong("wordId", 0L)
        val matchedWord = snap.words.find { it.wordId > 0L && it.wordId == wordId }
            ?: snap.words.getOrNull(seqPos)
        val canonicalSlot = meta.optInt("originalIndex", matchedWord?.originalIndex ?: seqPos).coerceAtLeast(0)

        val wordText = meta.optString("wordText", matchedWord?.text ?: "").ifBlank { matchedWord?.text.orEmpty() }
        val wordRemark = meta.optString("wordRemark", matchedWord?.remark ?: "").ifBlank { matchedWord?.remark.orEmpty() }
        val wordGroup = meta.optString("wordGroup", matchedWord?.groupName ?: "").ifBlank { matchedWord?.groupName.orEmpty() }
        val speakerNote = meta.optString("speakerNote", matchedWord?.speakerNote ?: "").ifBlank { matchedWord?.speakerNote.orEmpty() }

        WirelessSessionArchiveManager.archiveTakeIntoCapsule(
            context = context,
            sessionCode = sessionCode,
            projectName = projName,
            speakerName = spkName,
            speakerGender = spkGender,
            speakerAge = spkAge,
            speakerDialect = spkDialect,
            allSnapshotWords = snap.words,
            seqPos = canonicalSlot,
            wordText = wordText,
            wordRemark = wordRemark,
            wordGroup = wordGroup,
            speakerNote = speakerNote,
            sourceWavFile = sourceWav,
            deleteSourceAfterCopy = deleteSourceAfterCopy,
            lowVolumeRmsThreshold = prefs.getFloat("low_volume", 250f)
        )
        _capsulesRefreshVersion.update { it + 1 }
    }

    /**
     * Rescues any unsynced offline WAV files in `pendingSyncDir` into a local self-contained
     * Wireless Session Capsule (`wireless_archives/`) so zero field audio is ever stranded if
     * the Project Host device becomes unavailable.
     */
    suspend fun rescuePendingSyncToLocalCapsule(): Int = withContext(Dispatchers.IO) {
        pendingSyncMutex.withLock {
            val metaFiles = pendingSyncDir.listFiles { _, name -> name.endsWith(".wav.json") }.orEmpty()
            var rescued = 0
            for (mf in metaFiles) {
                val wavName = mf.name.removeSuffix(".json")
                if (wavName in sendingSyncFiles) continue
                val wf = File(pendingSyncDir, wavName)
                if (!wf.exists() || wf.length() <= 44L) {
                    mf.delete()
                    wf.delete()
                    inFlightSyncFiles.remove(wavName)
                    deferredAckFiles.remove(wavName)
                    continue
                }
                val meta = runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
                archiveSyncFileIntoLocalCapsule(meta, wf, deleteSourceAfterCopy = true)
                mf.delete()
                inFlightSyncFiles.remove(wavName)
                deferredAckFiles.remove(wavName)
                rescued++
            }
            refreshPendingSyncCountLocked()
            rescued
        }
    }

    fun notifyCapsulesChanged() {
        _capsulesRefreshVersion.update { it + 1 }
    }

    // =========================================================================
    // Incoming Transport Handlers
    // =========================================================================

    private fun handlePeerConnected(peerName: String, peerRole: LinkRole) {
        requestedImageKeys.clear()
        unavailableImageKeys.clear()
        connectedPeerRole = peerRole
        _peerDeviceName.value = peerName
        _isConnected.value = true
        _isHostingWaiting.value = false
        _connectionEpoch.update { it + 1 }
        syncRecorderStandbyState()

        val msg = S.wireless.connectedToPeer.withArgs("name" to peerName)
        _statusBanner.value = msg
        scope.launch {
            delay(3600L)
            if (_statusBanner.value == msg) {
                _statusBanner.value = null
            }
        }
        if (_isProjectHost.value) {
            broadcastSnapshotFromProjectHost(includeWordList = true, forceFullSnapshot = true)
        }
    }

    private fun handlePeerDisconnected(reason: String) {
        _isConnected.value = false
        _connectionEpoch.value = 0
        connectedPeerRole = LinkRole.STANDALONE
        peerCaptureActive = false
        _rttMs.value = 0
        earMonitor.setMonitoringEnabled(false)
        syncRecorderStandbyState()
        if (scope.isActive) {
            scope.launch(Dispatchers.IO) {
                pendingSyncMutex.withLock {
                    inFlightSyncFiles.retainAll(sendingSyncFiles)
                }
            }
        }
        if (_isProjectHost.value) {
            _statusBanner.value = reason
        } else {
            _statusBanner.value = if (_pendingSyncCount.value > 0) {
                S.wireless.disconnectedPendingSync.withArgs("reason" to reason, "count" to _pendingSyncCount.value)
            } else {
                reason
            }
        }
    }

    private fun handleIncomingUdpTelemetry(dbfs: Float, isClipping: Boolean, pcm16k: ShortArray) {
        if (_activeRole.value == LinkRole.CONTROLLER) {
            earMonitor.feed16kHzPcmFrame(pcm16k)
        }
        pushUiAudioTelemetryThrottled(dbfs, isClipping)
    }

    private fun handleIncomingJson(json: JSONObject) {
        when (json.optString("type")) {
            "REQUEST_SNAPSHOT" -> {
                if (_isProjectHost.value) {
                    broadcastSnapshotFromProjectHost(includeWordList = true, forceFullSnapshot = true)
                }
            }
            "SESSION_SNAPSHOT" -> {
                // Only secondary clients accept SESSION_SNAPSHOT; never allow a peer to overwrite Project Host state/policy.
                if (_isProjectHost.value) return
                val snapObj = json.optJSONObject("snapshot") ?: return
                val incomingProjId = snapObj.optLong("projectId", 0L)
                val hasWordList = snapObj.optBoolean("hasWordList", true) && snapObj.has("words")
                var committedSameProject = false
                var committedSameSpeaker = false
                var committedSnap: RemoteSessionSnapshot? = null
                _sessionSnapshot.update { prev ->
                    val sameProject = incomingProjId > 0L && incomingProjId == prev.projectId
                    val parsedBase = RemoteSessionSnapshot.fromJson(
                        snapObj,
                        fallbackWords = if (sameProject) prev.words else emptyList(),
                        fallbackProjects = prev.availableProjects,
                        fallbackSpeakers = prev.availableSpeakers,
                        fallbackProjectId = prev.projectId
                    )
                    val sameSpeaker = sameProject && parsedBase.speakerId == prev.speakerId
                    committedSameProject = sameProject
                    committedSameSpeaker = sameSpeaker
                    // Preserve any unacknowledged optimistic local note edits so stale snapshots never overwrite user typing.
                    val merged = if (sameSpeaker && latestLocalNoteEditSeqByWord.isNotEmpty() && parsedBase.words.isNotEmpty()) {
                        val prevNotesByWord = prev.words.associateBy({ it.wordId }, { it.speakerNote })
                        val mergedWords = parsedBase.words.map { w ->
                            val pendingLocalSeq = latestLocalNoteEditSeqByWord[w.wordId] ?: 0L
                            val ackedSeq = lastAppliedWordDeltaSeqByWord[w.wordId] ?: 0L
                            if (pendingLocalSeq > ackedSeq) {
                                val localNote = prevNotesByWord[w.wordId]
                                if (localNote != null) w.copy(speakerNote = localNote) else w
                            } else {
                                w
                            }
                        }
                        parsedBase.copy(words = mergedWords)
                    } else {
                        parsedBase
                    }
                    committedSnap = merged
                    merged
                }
                val parsed = committedSnap ?: return
                if (!committedSameProject) {
                    unavailableImageKeys.clear()
                }
                if (!committedSameSpeaker) {
                    latestLocalNoteEditSeqByWord.clear()
                    lastAppliedWordDeltaSeqByWord.clear()
                }
                if (parsed.sessionCode.isNotBlank()) {
                    currentSessionCode = parsed.sessionCode
                }
                val micChanged = _activeMicOwner.value != parsed.activeMicOwner
                _activeMicOwner.value = parsed.activeMicOwner
                _promptPolicy.value = parsed.policy
                if (micChanged) {
                    syncRecorderStandbyState()
                }
                if (incomingProjId > 0L && (!committedSameProject || !committedSameSpeaker) && !hasWordList) {
                    transport.sendJson(JSONObject().put("type", "REQUEST_SNAPSHOT"))
                }
                prefetchSnapshotImages(parsed)
            }
            "WORD_DELTA_UPDATE" -> {
                if (_isProjectHost.value) return
                val delta = RemoteWordDeltaUpdate.fromJson(json) ?: return
                val prevAppliedSeq = lastAppliedWordDeltaSeqByWord[delta.wordId] ?: 0L
                if (delta.editSeq > 0L && delta.editSeq < prevAppliedSeq) {
                    return
                }
                if (delta.editSeq > 0L) {
                    lastAppliedWordDeltaSeqByWord[delta.wordId] = delta.editSeq
                }
                val pendingLocalSeq = latestLocalNoteEditSeqByWord[delta.wordId] ?: 0L
                val effectiveDelta = if (delta.speakerNote != null && delta.editSeq in 1L until pendingLocalSeq) {
                    delta.copy(speakerNote = null)
                } else {
                    delta
                }
                _sessionSnapshot.update { it.applyWordDelta(effectiveDelta) }
            }
            "POLICY_UPDATE" -> {
                val incoming = PromptDisplayPolicy.fromJson(json.optJSONObject("policy"))
                val peerIsController = isPeerController()
                val peerIsPrompt = isPeerPromptDisplay()
                if (!peerIsController && !peerIsPrompt) return
                var nextPol = incoming
                _promptPolicy.update { cur ->
                    val updated = if (peerIsController) {
                        incoming
                    } else {
                        // Prompt Display may only toggle purely visual text visibility on image cards;
                        // never allow privilege escalation on page-turn, recording, replay, or storage policies.
                        cur.copy(
                            hideTextWhenImagePresent = incoming.hideTextWhenImagePresent,
                            toggleTextTemporaryForCurrentWord = incoming.toggleTextTemporaryForCurrentWord
                        )
                    }
                    nextPol = updated
                    updated
                }
                _sessionSnapshot.update { it.copy(policy = nextPol) }
                if (_isProjectHost.value && peerIsController) nextPol.saveToPrefs(prefs)
            }
            "MIC_OWNER_UPDATE" -> {
                if (!isPeerController()) return
                val owner = runCatching {
                    ActiveMicOwner.valueOf(json.optString("activeMicOwner"))
                }.getOrDefault(ActiveMicOwner.PROMPT_DISPLAY_MIC)
                _activeMicOwner.value = owner
                _sessionSnapshot.update { it.copy(activeMicOwner = owner) }
                syncRecorderStandbyState()
            }
            "REMOTE_CAPTURE_STATE" -> {
                val rec = json.optBoolean("isRecording", false)
                if (rec && !_activeMicOwner.value.isActiveOnRole(connectedPeerRole)) return
                peerCaptureActive = rec
                if (rec) {
                    latestCoachingState = null
                }
                _sessionSnapshot.update {
                    it.copy(
                        isRecording = rec,
                        latestCoaching = if (rec) null else it.latestCoaching
                    )
                }
                if (_isProjectHost.value) {
                    broadcastSnapshotFromProjectHost(includeWordList = false, overrideIsRecording = rec)
                }
            }
            "CMD_START_CAPTURE" -> {
                val allowedByRole = isPeerController() ||
                    (isPeerPromptDisplay() && _promptPolicy.value.allowPromptStartStopRecord)
                if (!allowedByRole) return
                if (!_activeMicOwner.value.isActiveOnRole(_activeRole.value)) return
                if (_isProjectHost.value) {
                    runOnMainImmediate { startCaptureOnThisDevice(explicitMeta = json) }
                } else {
                    startCaptureOnThisDevice(explicitMeta = json)
                }
            }
            "CMD_STOP_CAPTURE" -> {
                val allowedByRole = isPeerController() ||
                    (isPeerPromptDisplay() && _promptPolicy.value.allowPromptStartStopRecord)
                if (!allowedByRole) return
                val fromHold = json.optBoolean("fromHoldRelease", false)
                val byPromptSelf = isPeerPromptDisplay() &&
                    json.optBoolean("recordedByPromptSelfControl", false)
                val immediateNav = json.optBoolean("immediateForNavigation", false)
                stopCaptureOnThisDevice(
                    fromHoldRelease = fromHold,
                    recordedByPromptSelfControl = byPromptSelf,
                    tailHangoverMs = if (immediateNav) 0L else 115L
                )
            }
            "CMD_NAV" -> {
                if (!_isProjectHost.value) return
                val op = json.optString("op")
                val seqPos = json.optInt("seqPos", 0)
                if (!isPeerController()) {
                    if (!isPeerPromptDisplay()) return
                    val allowedOp = when (_promptPolicy.value.pageTurnPolicy) {
                        PromptPageTurnPolicy.LOCKED_BY_CONTROLLER -> false
                        PromptPageTurnPolicy.NEXT_ONLY -> op == "NEXT"
                        PromptPageTurnPolicy.FREE_PREV_NEXT -> op == "NEXT" || op == "PREV"
                    }
                    if (!allowedOp) return
                }
                runOnMainImmediate {
                    if (!_isProjectHost.value) return@runOnMainImmediate
                    stopActiveCaptureBeforeWordNavigation()
                    latestCoachingState = null
                    resetTemporaryRemarkOnTurn()
                    when (op) {
                        "NEXT" -> bridge.performLocalNextWord()
                        "PREV" -> bridge.performLocalPrevWord()
                        "NEXT_UNRECORDED" -> bridge.performLocalJumpNextUnrecorded()
                        "SELECT" -> bridge.performLocalSelectSeqPos(seqPos)
                    }
                    broadcastSnapshotFromProjectHost(includeWordList = false)
                }
            }
            "CMD_SHUFFLE" -> {
                if (!_isProjectHost.value || !isPeerController()) return
                val op = json.optString("op")
                val enabled = json.optBoolean("enabled", false)
                val mode = json.optString("mode", "RANDOM_ALL")
                runOnMainImmediate {
                    if (!_isProjectHost.value) return@runOnMainImmediate
                    latestCoachingState = null
                    resetTemporaryRemarkOnTurn()
                    when (op) {
                        "TOGGLE" -> bridge.performLocalToggleShuffle()
                        "SET_ENABLED" -> bridge.performLocalSetShuffleEnabled(enabled)
                        "SET_MODE" -> bridge.performLocalSetShufflingMode(mode)
                        "RESHUFFLE" -> bridge.performLocalReshuffle()
                    }
                    broadcastSnapshotFromProjectHost(includeWordList = true)
                }
            }
            "CMD_SELECT_PROJECT" -> {
                if (!_isProjectHost.value || !isPeerController()) return
                val projectId = json.optLong("projectId", 0L)
                if (projectId > 0L) {
                    latestCoachingState = null
                    resetTemporaryRemarkOnTurn()
                    scope.launch(Dispatchers.IO) {
                        bridge.performLocalSelectProjectAwait(projectId)
                        val snapNow = currentAuthoritativeSnapshot()
                        if (snapNow.projectId == projectId) {
                            broadcastSnapshotFromProjectHost(includeWordList = true)
                        }
                    }
                }
            }
            "CMD_SELECT_SPEAKER" -> {
                if (!_isProjectHost.value || !isPeerController()) return
                val speakerId = json.optLong("speakerId", 0L)
                if (speakerId > 0L) {
                    latestCoachingState = null
                    resetTemporaryRemarkOnTurn()
                    scope.launch(Dispatchers.IO) {
                        bridge.performLocalSelectSpeakerAwait(speakerId)
                        val snapNow = currentAuthoritativeSnapshot()
                        if (snapNow.speakerId == speakerId) {
                            broadcastSnapshotFromProjectHost(includeWordList = true)
                        }
                    }
                }
            }
            "CMD_CREATE_SPEAKER" -> {
                if (!_isProjectHost.value || !isPeerController()) return
                val spkName = json.optString("name", "").trim()
                val gender = json.optString("gender", "男")
                val age = json.optInt("age", 30)
                val dialect = json.optString("dialect", "")
                if (spkName.isNotEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        bridge.performLocalCreateSpeakerAwait(spkName, gender, age, dialect)
                        val snapNow = currentAuthoritativeSnapshot()
                        if (snapNow.speakerName == spkName || snapNow.availableSpeakers.any { it.name == spkName }) {
                            broadcastSnapshotFromProjectHost(includeWordList = true)
                        }
                    }
                }
            }
            "CMD_UPDATE_NOTE" -> {
                if (!_isProjectHost.value || !isPeerController()) return
                val wordId = json.optLong("wordId", 0L)
                val note = json.optString("note", "")
                val incomingEditSeq = json.optLong("editSeq", 0L)
                if (wordId > 0L) {
                    if (incomingEditSeq > 0L) {
                        val prevSeq = lastAppliedWordDeltaSeqByWord[wordId] ?: 0L
                        if (incomingEditSeq < prevSeq) return
                        lastAppliedWordDeltaSeqByWord[wordId] = incomingEditSeq
                    }
                    scope.launch(Dispatchers.IO) {
                        bridge.performLocalUpdateSpeakerNoteAwait(wordId, note)
                        val snapNow = currentAuthoritativeSnapshot()
                        val effectiveSeq = if (incomingEditSeq > 0L) incomingEditSeq else noteEditSeqGenerator.incrementAndGet()
                        broadcastWordDeltaFromProjectHost(
                            RemoteWordDeltaUpdate(
                                projectId = snapNow.projectId,
                                speakerId = snapNow.speakerId,
                                wordId = wordId,
                                editSeq = effectiveSeq,
                                speakerNote = note.trim()
                            )
                        )
                    }
                }
            }
            "CMD_TOGGLE_FLAG" -> {
                if (!_isProjectHost.value || !isPeerController()) return
                val wordId = json.optLong("wordId", 0L)
                if (wordId > 0L) {
                    scope.launch(Dispatchers.IO) {
                        val beforeSnap = currentAuthoritativeSnapshot()
                        val beforeWord = beforeSnap.words.find { it.wordId == wordId }
                        bridge.performLocalToggleQualityFlagAwait(wordId)
                        if (beforeWord != null && beforeWord.isRecorded) {
                            val afterSnap = currentAuthoritativeSnapshot()
                            val afterWord = afterSnap.words.find { it.wordId == wordId }
                            val nextStatus = afterWord?.qualityStatus?.takeIf { it != beforeWord.qualityStatus }
                                ?: if ((beforeWord.qualityStatus ?: "正常") == "正常") "人工标重录" else "正常"
                            val seq = noteEditSeqGenerator.incrementAndGet()
                            broadcastWordDeltaFromProjectHost(
                                RemoteWordDeltaUpdate(
                                    projectId = afterSnap.projectId,
                                    speakerId = afterSnap.speakerId,
                                    wordId = wordId,
                                    editSeq = seq,
                                    qualityStatus = nextStatus
                                )
                            )
                        }
                    }
                }
            }
            "CMD_REQUEST_AUDITION_WAV" -> {
                if (!_isProjectHost.value) return
                val projectId = json.optLong("projectId", 0L)
                val wordId = json.optLong("wordId", 0L)
                val speakerId = json.optLong("speakerId", 0L)
                if (!isPeerController()) {
                    if (!isPeerPromptDisplay() || !_promptPolicy.value.allowPromptReplayAndRetake) return
                    val curSnap = currentAuthoritativeSnapshot()
                    if (projectId != curSnap.projectId ||
                        speakerId != curSnap.speakerId ||
                        wordId != curSnap.currentWord?.wordId
                    ) {
                        return
                    }
                }
                val wav = bridge.resolveRecordedWavFile(projectId, wordId, speakerId)
                if (wav != null && wav.exists()) {
                    scope.launch(Dispatchers.IO) {
                        val meta = JSONObject().apply {
                            put("purpose", "AUDITION_PLAYBACK")
                            put("wordId", wordId)
                        }
                        transport.sendWavFileAsync(meta, wav)
                    }
                } else {
                    transport.sendJson(
                        JSONObject().put("type", "AUDITION_UNAVAILABLE")
                    )
                }
            }
            "CMD_REQUEST_WORD_IMAGE" -> {
                if (!_isProjectHost.value) return
                if (!isPeerController() && !isPeerPromptDisplay()) return
                val projectId = json.optLong("projectId", 0L)
                val wordId = json.optLong("wordId", 0L)
                val imageToken = json.optString("imageToken", "")
                if (projectId <= 0L || imageToken.isBlank()) return
                val curSnap = currentAuthoritativeSnapshot()
                if (projectId != curSnap.projectId ||
                    curSnap.words.none { it.wordId == wordId && it.imageToken == imageToken }
                ) {
                    sendWordImageUnavailable(projectId, wordId, imageToken, reason = "MISSING")
                    return
                }
                val imgFile = bridge.resolveWordImageFile(projectId, wordId, imageToken)
                if (imgFile != null && imgFile.exists() && imgFile.length() > 0L) {
                    scope.launch(Dispatchers.IO) {
                        val meta = JSONObject().apply {
                            put("purpose", "WORD_IMAGE_SYNC")
                            put("projectId", projectId)
                            put("wordId", wordId)
                            put("imageToken", imageToken)
                        }
                        val sent = transport.sendWavFileAsync(meta, imgFile)
                        if (!sent) {
                            sendWordImageUnavailable(projectId, wordId, imageToken, reason = "SEND_FAILED")
                        }
                    }
                } else {
                    sendWordImageUnavailable(projectId, wordId, imageToken, reason = "MISSING")
                }
            }
            "WORD_IMAGE_UNAVAILABLE" -> {
                val projectId = json.optLong("projectId", 0L)
                val imageToken = json.optString("imageToken", "")
                val reason = json.optString("reason", "MISSING")
                if (projectId > 0L && imageToken.isNotBlank()) {
                    val reqKey = "${projectId}:${imageToken}"
                    requestedImageKeys.remove(reqKey)
                    if (reason != "SEND_FAILED") {
                        unavailableImageKeys.add(reqKey)
                        _imageCacheVersion.update { it + 1 }
                    }
                }
            }
            "AUDITION_UNAVAILABLE" -> {
                _statusBanner.value = S.wireless.wordHasNoRecording
            }
            "WAV_SYNC_ACK" -> {
                val ackName = json.optString("localFileName", "")
                val safeName = File(ackName).name
                if (ackName.isNotBlank() &&
                    safeName == ackName &&
                    safeName.endsWith(".wav") &&
                    !ackName.contains('/') &&
                    !ackName.contains('\\') &&
                    !ackName.contains("..")
                ) {
                    scope.launch(Dispatchers.IO) {
                        pendingSyncMutex.withLock {
                            if (safeName in sendingSyncFiles) {
                                deferredAckFiles.add(safeName)
                            } else {
                                completeWavSyncAckLocked(safeName)
                            }
                        }
                    }
                }
            }
            "WAV_SYNC_REJECT" -> {
                val rejectName = json.optString("localFileName", "")
                val safeName = File(rejectName).name
                if (rejectName.isNotBlank() &&
                    safeName == rejectName &&
                    safeName.endsWith(".wav") &&
                    !rejectName.contains('/') &&
                    !rejectName.contains('\\') &&
                    !rejectName.contains("..")
                ) {
                    scope.launch(Dispatchers.IO) {
                        pendingSyncMutex.withLock {
                            sendingSyncFiles.remove(safeName)
                            deferredAckFiles.remove(safeName)
                            inFlightSyncFiles.remove(safeName)
                            val pendingCanon = pendingSyncDir.canonicalFile
                            val wf = File(pendingCanon, safeName).canonicalFile
                            val mf = File(pendingCanon, "$safeName.json").canonicalFile
                            if (wf.parentFile == pendingCanon && mf.parentFile == pendingCanon) {
                                if (wf.exists() && wf.length() > 44L) {
                                    val metaObj = if (mf.exists()) {
                                        runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
                                    } else {
                                        JSONObject()
                                    }
                                    archiveSyncFileIntoLocalCapsule(metaObj, wf, deleteSourceAfterCopy = true)
                                } else {
                                    wf.delete()
                                }
                                mf.delete()
                                refreshPendingSyncCountLocked()
                            }
                        }
                    }
                }
            }
            "BYE" -> {
                val wasProjectHost = _isProjectHost.value
                val prevRole = _activeRole.value
                val prevMicOwner = _activeMicOwner.value
                val prevPort = _hostingTcpPort.value
                transport.disconnect(notifyPeer = false)
                handlePeerDisconnected(S.wireless.peerDisconnected)
                if (!wasProjectHost) {
                    _activeRole.value = LinkRole.STANDALONE
                    _sessionSnapshot.value = RemoteSessionSnapshot(hasSnapshotArrived = false, policy = _promptPolicy.value)
                } else if (prevRole != LinkRole.STANDALONE && scope.isActive) {
                    scope.launch(Dispatchers.IO) {
                        if (!_isProjectHost.value || _isConnected.value || _activeRole.value == LinkRole.STANDALONE) {
                            return@launch
                        }
                        val resumedPort = startHostingSessionAsync(
                            hostRole = prevRole,
                            initialMicOwner = prevMicOwner,
                            preferredPort = prevPort
                        )
                        if (resumedPort > 0) {
                            _statusBanner.value = S.wireless.peerDisconnected
                        }
                    }
                } else {
                    _isProjectHost.value = false
                    _isHostingWaiting.value = false
                    _hostingTcpPort.value = 0
                    _activeRole.value = LinkRole.STANDALONE
                    _sessionSnapshot.value = RemoteSessionSnapshot(hasSnapshotArrived = false, policy = _promptPolicy.value)
                }
            }
        }
    }

    private fun completeWavSyncAckLocked(safeName: String) {
        val pendingCanon = pendingSyncDir.canonicalFile
        val wf = File(pendingCanon, safeName).canonicalFile
        val mf = File(pendingCanon, "$safeName.json").canonicalFile
        if (wf.parentFile != pendingCanon || mf.parentFile != pendingCanon) {
            inFlightSyncFiles.remove(safeName)
            return
        }
        val storageMode = _promptPolicy.value.storageMode
        if ((storageMode == WirelessStorageMode.HOST_AND_CAPTURE_BACKUP ||
                storageMode == WirelessStorageMode.DUAL_FULL_MIRROR) &&
            wf.exists() && wf.length() > 44L
        ) {
            val metaObj = if (mf.exists()) {
                runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            } else {
                JSONObject()
            }
            archiveSyncFileIntoLocalCapsule(metaObj, wf, deleteSourceAfterCopy = true)
        } else {
            wf.delete()
        }
        mf.delete()
        inFlightSyncFiles.remove(safeName)
        refreshPendingSyncCountLocked()
    }

    private fun sendWordImageUnavailable(
        projectId: Long,
        wordId: Long,
        imageToken: String,
        reason: String = "MISSING"
    ) {
        if (!_isConnected.value) return
        transport.sendJson(
            JSONObject().apply {
                put("type", "WORD_IMAGE_UNAVAILABLE")
                put("projectId", projectId)
                put("wordId", wordId)
                put("imageToken", imageToken)
                put("reason", reason)
            }
        )
    }

    private fun moveTempFileAtomically(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        // Same-filesystem POSIX rename(2) atomically replaces dst without pre-deleting dst (safe on API 24-25).
        if (src.renameTo(dst)) return
        val staged = File.createTempFile("img_", ".tmp", dst.parentFile)
        try {
            src.copyTo(staged, overwrite = true)
            if (!staged.renameTo(dst)) {
                // Fallback only for platforms where renameTo cannot replace an existing target (e.g., Windows desktop).
                staged.copyTo(dst, overwrite = true)
                staged.delete()
            }
        } finally {
            if (staged.exists()) runCatching { staged.delete() }
            if (src.exists()) runCatching { src.delete() }
        }
    }

    private suspend fun processIncomingBinaryFile(meta: JSONObject, tempFile: File, crcValid: Boolean) {
        val purpose = meta.optString("purpose")
        val fileLen = if (tempFile.exists()) tempFile.length() else 0L
        if (purpose == "WORD_IMAGE_SYNC") {
            val projectId = meta.optLong("projectId", 0L)
            val imageToken = meta.optString("imageToken", "")
            val reqKey = "${projectId}:${imageToken}"
            if (!crcValid || fileLen <= 0L || projectId <= 0L || imageToken.isBlank()) {
                requestedImageKeys.remove(reqKey)
                return
            }
            val moved = runCatching {
                val dst = remoteImageCacheFile(projectId, imageToken)
                moveTempFileAtomically(tempFile, dst)
                true
            }.getOrDefault(false)
            requestedImageKeys.remove(reqKey)
            if (moved) {
                unavailableImageKeys.remove(reqKey)
                _imageCacheVersion.update { it + 1 }
            }
            return
        }

        if (!crcValid || fileLen <= 44L) {
            _statusBanner.value = S.wireless.syncRetryBanner
            return
        }
        when (purpose) {
            "RECORDED_TAKE_SYNC" -> {
                if (!_isProjectHost.value) {
                    runCatching { tempFile.delete() }
                    return
                }
                val projectId = meta.optLong("projectId", 0L)
                val wordId = meta.optLong("wordId", 0L)
                val speakerId = meta.optLong("speakerId", 0L)
                val seqPos = meta.optInt("seqPos", _sessionSnapshot.value.currentSeqPos)
                val remoteFileName = meta.optString("localFileName", "")
                val fromHoldRelease = meta.optBoolean("fromHoldRelease", false)
                val recordedByPromptSelfControl = meta.optBoolean("recordedByPromptSelfControl", false)
                fun sendTerminalReject(reason: String) {
                    if (remoteFileName.isNotBlank()) {
                        transport.sendJson(
                            JSONObject().apply {
                                put("type", "WAV_SYNC_REJECT")
                                put("localFileName", remoteFileName)
                                put("reason", reason)
                            }
                        )
                    }
                }
                if (projectId <= 0L || wordId <= 0L) {
                    runCatching { tempFile.delete() }
                    sendTerminalReject("INVALID_REQUEST")
                    return
                }

                val peerRole = connectedPeerRole
                val peerAuthorizedToUpload =
                    (peerRole == LinkRole.CONTROLLER || peerRole == LinkRole.PROMPT_DISPLAY) &&
                        _activeMicOwner.value.isActiveOnRole(peerRole) &&
                        (!recordedByPromptSelfControl || (peerRole == LinkRole.PROMPT_DISPLAY && _promptPolicy.value.allowPromptStartStopRecord))
                if (!peerAuthorizedToUpload) {
                    runCatching { tempFile.delete() }
                    sendTerminalReject("UNAUTHORIZED_ROLE")
                    return
                }

                val preIngestHeader = currentAuthoritativeSnapshot(includeWordList = false)
                if (preIngestHeader.projectId <= 0L || projectId != preIngestHeader.projectId) {
                    runCatching { tempFile.delete() }
                    sendTerminalReject("PROJECT_MISMATCH")
                    return
                }
                val cachedHostSnap = _sessionSnapshot.value
                val wordInScope = if (cachedHostSnap.projectId == preIngestHeader.projectId && cachedHostSnap.words.isNotEmpty()) {
                    cachedHostSnap.words.any { it.wordId == wordId }
                } else {
                    currentAuthoritativeSnapshot(includeWordList = true).words.any { it.wordId == wordId }
                }
                if (!wordInScope) {
                    runCatching { tempFile.delete() }
                    sendTerminalReject("WORD_OUT_OF_SCOPE")
                    return
                }
                val speakerInScope = speakerId == 0L || (
                    speakerId > 0L && (
                        speakerId == preIngestHeader.speakerId ||
                            preIngestHeader.availableSpeakers.any { it.id == speakerId }
                        )
                    )
                if (!speakerInScope) {
                    runCatching { tempFile.delete() }
                    sendTerminalReject("SPEAKER_OUT_OF_SCOPE")
                    return
                }

                val finalStatus = bridge.ingestRemoteRecordedWav(projectId, wordId, speakerId, tempFile)
                runCatching { tempFile.delete() }
                if (finalStatus.isBlank() || finalStatus == REMOTE_INGEST_SCOPE_REJECTED) {
                    sendTerminalReject("INGEST_SCOPE_REJECTED")
                    return
                }

                transport.sendJson(
                    JSONObject().apply {
                        put("type", "WAV_SYNC_ACK")
                        put("localFileName", remoteFileName)
                        put("qualityStatus", finalStatus)
                    }
                )

                peerCaptureActive = false
                val pol = _promptPolicy.value
                // Only emit coaching / auto-advance if this synced WAV belongs to the currently active word
                val curHeader = currentAuthoritativeSnapshot(includeWordList = false)
                val postCachedSnap = _sessionSnapshot.value
                val curWordId = if (postCachedSnap.projectId == curHeader.projectId && postCachedSnap.words.isNotEmpty()) {
                    postCachedSnap.words.getOrNull(curHeader.currentSeqPos)?.wordId
                } else {
                    currentAuthoritativeSnapshot(includeWordList = true).currentWord?.wordId
                }
                val isCurrentWordTake = curWordId == wordId

                if (isCurrentWordTake) {
                    latestCoachingState = buildCoachingFeedbackForTake(
                        wordId = wordId,
                        seqPos = seqPos,
                        finalStatus = finalStatus,
                        recordedByPromptSelfControl = recordedByPromptSelfControl
                    )
                    if (fromHoldRelease && pol.autoAdvanceOnHoldRelease) {
                        if (shouldBlockAutoAdvanceForStatus(pol, finalStatus)) {
                            _statusBanner.value = S.wireless.holdQualityNoticeStay.withArgs("status" to S.quality.displayStatus(finalStatus))
                        } else {
                            var advanced = false
                            withContext(Dispatchers.Main) {
                                resetTemporaryRemarkOnTurn()
                                advanced = bridge.performLocalNextWord()
                            }
                            if (advanced) {
                                latestCoachingState = null
                            }
                        }
                    }
                }

                broadcastSnapshotFromProjectHost(includeWordList = true, overrideIsRecording = false)
            }
            "HOST_WAV_MIRROR_SYNC" -> {
                if (_isProjectHost.value) return
                archiveSyncFileIntoLocalCapsule(meta, tempFile, deleteSourceAfterCopy = true)
            }
            "AUDITION_PLAYBACK" -> {
                val uniqueAudition = File(
                    context.cacheDir,
                    "remote_audition_${System.currentTimeMillis()}_${secureRandom.nextInt(10000)}.wav"
                )
                moveTempFileAtomically(tempFile, uniqueAudition)
                withContext(Dispatchers.Main.immediate) {
                    playLocalAuditionFile(uniqueAudition, deleteFileOnStop = true)
                }
            }
        }
    }

    private fun flushPendingSyncQueue() {
        scope.launch(Dispatchers.IO) {
            val candidates = pendingSyncMutex.withLock {
                val metaFiles = pendingSyncDir.listFiles { _, name -> name.endsWith(".wav.json") }.orEmpty()
                val list = mutableListOf<Triple<String, File, JSONObject>>()
                for (mf in metaFiles) {
                    val wavName = mf.name.removeSuffix(".json")
                    if (wavName in inFlightSyncFiles || wavName in sendingSyncFiles) continue
                    val wf = File(pendingSyncDir, wavName)
                    if (!wf.exists() || wf.length() <= 44L) {
                        mf.delete()
                        wf.delete()
                        continue
                    }
                    val meta = runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
                    // Never trigger surprise auto-advance from old queued takes flushed upon reconnect
                    meta.put("fromHoldRelease", false)
                    inFlightSyncFiles.add(wavName)
                    sendingSyncFiles.add(wavName)
                    list.add(Triple(wavName, wf, meta))
                }
                refreshPendingSyncCountLocked()
                list
            }

            for ((wavName, wf, meta) in candidates) {
                if (!_isConnected.value) {
                    pendingSyncMutex.withLock {
                        sendingSyncFiles.remove(wavName)
                        inFlightSyncFiles.remove(wavName)
                        deferredAckFiles.remove(wavName)
                    }
                    continue
                }
                val sent = try {
                    transport.sendWavFileAsync(meta, wf)
                } finally {
                    withContext(NonCancellable) {
                        pendingSyncMutex.withLock {
                            sendingSyncFiles.remove(wavName)
                        }
                    }
                }
                pendingSyncMutex.withLock {
                    if (!sent) {
                        inFlightSyncFiles.remove(wavName)
                        deferredAckFiles.remove(wavName)
                    } else if (deferredAckFiles.remove(wavName)) {
                        completeWavSyncAckLocked(wavName)
                    }
                }
            }
            pendingSyncMutex.withLock {
                refreshPendingSyncCountLocked()
            }
        }
    }

    private fun refreshPendingSyncCountLocked() {
        val count = pendingSyncDir.listFiles { _, name -> name.endsWith(".wav.json") }?.size ?: 0
        _pendingSyncCount.value = count
    }

    private fun refreshPendingSyncCount() {
        if (scope.isActive) {
            scope.launch(Dispatchers.IO) {
                pendingSyncMutex.withLock {
                    refreshPendingSyncCountLocked()
                }
            }
        } else {
            refreshPendingSyncCountLocked()
        }
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun release() {
        stopDiscoveryScan()
        cancelOrDisconnect(notifyPeer = false)
        livePcmConsumerJob?.cancel()
        livePcmConsumerJob = null
        livePcmChannel.close()
        incomingBinaryConsumerJob?.cancel()
        incomingBinaryConsumerJob = null
        incomingBinaryChannel.close()
        earMonitor.release()
    }
}
