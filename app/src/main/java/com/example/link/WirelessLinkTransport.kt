package com.example.link

import com.example.i18n.S
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32

/**
 * Pure JDK 17 LAN / Hotspot transport for PhonAcq Multi-Device Collaboration.
 * Works identically on Android, Windows Desktop, and local JVM loopback tests:
 *  - UDP Discovery Beacons (port 41728)
 *  - TCP Framed Control + Lossless WAV Sync + Heartbeat RTT
 *  - UDP Real-Time 16kHz Ear-Monitor + dBFS Telemetry Stream
 */
class WirelessLinkTransport(
    private val scope: CoroutineScope,
    private val onJsonMessage: (JSONObject) -> Unit,
    private val onBinaryWavReceived: (meta: JSONObject, wavBytes: ByteArray, crcValid: Boolean) -> Unit = { _, _, _ -> },
    private val onUdpAudioTelemetry: (dbfs: Float, isClipping: Boolean, pcm16k: ShortArray) -> Unit,
    private val onPeerConnected: (peerName: String, peerRole: LinkRole) -> Unit,
    private val onPeerDisconnected: (reason: String) -> Unit,
    private val onRttUpdated: (rttMs: Int) -> Unit,
    private val onReverseJoinInvited: ((inviterIp: String, inviterPort: Int) -> Unit)? = null,
    private val onReverseJoinInvitedWithPin: ((inviterIp: String, inviterPort: Int, inviterPin: String) -> Unit)? = null,
    private val canAcceptReverseInvite: (() -> Boolean)? = null,
    @Volatile var requirePinAuth: Boolean = true,
    private val onBinaryFileReceived: ((meta: JSONObject, tempFile: File, crcValid: Boolean) -> Unit)? = null,
    private val incomingTempDir: File? = null,
    private val onLocalRoleAssigned: ((LinkRole) -> Unit)? = null
) {
    companion object {
        const val DISCOVERY_UDP_PORT = 41728
        const val DEFAULT_TCP_PORT = 41730
        private const val BEACON_MAGIC = "PHONACQ_LINK_V1"

        private const val FRAME_JSON: Byte = 0x01
        private const val FRAME_WAV: Byte = 0x02
        private const val FRAME_PING: Byte = 0x04
        private const val FRAME_PONG: Byte = 0x05

        private const val UDP_AUDIO_MAGIC: Short = 0x5041 // 'PA'

        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val HOST_ACCEPT_HANDSHAKE_TIMEOUT_MS = 3_000
        private const val MAX_CONCURRENT_HOST_HANDSHAKES = 4
        private const val HANDSHAKE_MAX_FRAME_BYTES = 65_536
        internal const val MAX_CONSECUTIVE_PIN_FAILURES = 5
        internal const val PIN_LOCKOUT_DURATION_MS = 30_000L
        private const val MAX_TRACKED_PIN_FAILURE_IPS = 256
        internal const val UDP_AUDIO_HEADER_BYTES = 9
        internal const val UDP_AUDIO_MAX_PACKET_BYTES = 1400
        internal const val UDP_AUDIO_MAX_SINGLE_PACKET_SAMPLES = 640
        internal const val UDP_AUDIO_CHUNK_SAMPLES = 320
        private const val SOCKET_READ_TIMEOUT_MS = 10_000
        private const val HEARTBEAT_INTERVAL_MS = 2_500L
        private const val HEARTBEAT_TIMEOUT_MS = 10_000L
        private const val OUTBOUND_CHANNEL_CAPACITY = 256
        private const val OUTBOUND_BINARY_CHANNEL_CAPACITY = 16
        private const val STREAM_CHUNK_BYTES = 32 * 1024
        private const val MAX_BINARY_FRAME_BYTES = 80_000_000L

        private val cleanupExecutor: ExecutorService = ThreadPoolExecutor(
            2,
            4,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue<Runnable>(32),
            ThreadFactory { runnable ->
                Thread(runnable, "PhonAcq-LinkCleanup").apply { isDaemon = true }
            }
        ).apply { allowCoreThreadTimeOut(true) }

        private val connectExecutor: ExecutorService = ThreadPoolExecutor(
            2,
            8,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue<Runnable>(32),
            ThreadFactory { runnable ->
                Thread(runnable, "PhonAcq-LinkConnect").apply { isDaemon = true }
            }
        ).apply { allowCoreThreadTimeOut(true) }

        fun listLocalIpv4Addresses(): List<String> {
            val candidates = mutableListOf<Pair<String, String>>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                    val nifName = nif.name.orEmpty()
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            addr.hostAddress?.let { candidates.add(nifName to it) }
                        }
                    }
                }
            } catch (_: Exception) {}
            return rankLocalIpv4Candidates(candidates)
        }

        internal fun rankLocalIpv4Candidates(candidates: List<Pair<String, String>>): List<String> {
            if (candidates.isEmpty()) return emptyList()
            val bestScoreByIp = LinkedHashMap<String, Int>()
            for ((nifName, ip) in candidates) {
                val trimmed = ip.trim()
                if (trimmed.isEmpty()) continue
                val score = scoreIpv4Candidate(nifName, trimmed)
                val prev = bestScoreByIp[trimmed]
                if (prev == null || score > prev) {
                    bestScoreByIp[trimmed] = score
                }
            }
            return bestScoreByIp.entries
                .sortedByDescending { it.value }
                .map { it.key }
        }

        private fun scoreIpv4Candidate(nifName: String, ip: String): Int {
            var score = 0
            val name = nifName.lowercase(Locale.US)
            val isDeprioritizedIface = name.startsWith("tun") ||
                name.startsWith("tap") ||
                name.startsWith("ppp") ||
                name.startsWith("rmnet") ||
                name.startsWith("v4-rmnet") ||
                name.startsWith("ccmni") ||
                name.startsWith("tailscale") ||
                name.startsWith("wg") ||
                name.startsWith("utun") ||
                name.startsWith("ipsec") ||
                name.startsWith("clat") ||
                name.startsWith("dummy") ||
                name.startsWith("docker") ||
                name.startsWith("virbr") ||
                name.startsWith("br-")
            val isPreferredLanIface = !isDeprioritizedIface && (
                name.startsWith("wlan") ||
                    name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("softap") ||
                    name.startsWith("eth") ||
                    name.startsWith("en") ||
                    name.startsWith("wl")
                )
            if (isDeprioritizedIface) {
                score -= 100
            } else if (isPreferredLanIface) {
                score += 40
            }

            val parts = ip.split('.')
            if (parts.size == 4) {
                val o1 = parts[0].toIntOrNull()
                val o2 = parts[1].toIntOrNull()
                if (o1 != null && o2 != null) {
                    score += when {
                        o1 == 192 && o2 == 168 -> 30
                        o1 == 10 -> 25
                        o1 == 172 && o2 in 16..31 -> 25
                        o1 == 169 && o2 == 254 -> -40
                        o1 == 100 && o2 in 64..127 -> -30
                        else -> 0
                    }
                }
            }
            return score
        }

        private fun listBroadcastTargets(): List<InetAddress> {
            val targets = linkedSetOf<InetAddress>()
            try {
                targets.add(InetAddress.getByName("255.255.255.255"))
                val interfaces = NetworkInterface.getNetworkInterfaces()
                if (interfaces != null) {
                    while (interfaces.hasMoreElements()) {
                        val nif = interfaces.nextElement()
                        if (!nif.isUp || nif.isLoopback) continue
                        for (ia in nif.interfaceAddresses) {
                            ia.broadcast?.let { targets.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {}
            return targets.toList()
        }

        fun computeCrc32(bytes: ByteArray): Long {
            val crc = CRC32()
            crc.update(bytes)
            return crc.value
        }

        fun computeCrc32Streaming(file: File): Pair<Long, Long> {
            val crc = CRC32()
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            var total = 0L
            FileInputStream(file).use { fis ->
                while (true) {
                    val read = fis.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        crc.update(buf, 0, read)
                        total += read
                    }
                }
            }
            return crc.value to total
        }
    }

    val hostId: String = UUID.randomUUID().toString().take(8)

    private val _discoveredPeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val discoveredPeers = _discoveredPeers.asStateFlow()

    @Volatile
    var boundTcpPort: Int = 0
        private set

    @Volatile
    var boundUdpAudioPort: Int = 0
        private set

    @Volatile
    private var peerIpAddress: InetAddress? = null
    @Volatile
    private var peerUdpAudioPort: Int = 0

    private val sessionLock = Any()
    private val sessionGen = AtomicLong(0L)
    private val lastInboundElapsedMs = AtomicLong(0L)

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var activeSocket: Socket? = null
    @Volatile
    private var dataOut: DataOutputStream? = null
    private val writeLock = ReentrantLock()

    @Volatile
    private var udpAudioSocket: DatagramSocket? = null
    private val udpSendLock = Any()
    private val udpSendBuffer = ByteArray(UDP_AUDIO_MAX_PACKET_BYTES)
    private val udpSendByteBuffer: ByteBuffer = ByteBuffer.wrap(udpSendBuffer).order(ByteOrder.LITTLE_ENDIAN)
    private val udpSendPacket = DatagramPacket(udpSendBuffer, UDP_AUDIO_MAX_PACKET_BYTES)
    @Volatile
    private var discoveryListenSocket: DatagramSocket? = null

    private var hostAcceptJob: Job? = null
    private var beaconBroadcastJob: Job? = null
    private var discoveryListenJob: Job? = null
    private var tcpReaderJob: Job? = null
    private var tcpWriterJob: Job? = null
    @Volatile
    private var outboundChannel: Channel<ByteArray>? = null
    @Volatile
    private var binaryOutboundChannel: Channel<OutboundBinaryTransfer>? = null
    private var udpAudioReaderJob: Job? = null
    private var heartbeatJob: Job? = null

    @Volatile
    private var expectedPin: String = ""
    @Volatile
    private var localDeviceName: String = "PhonAcq"
    @Volatile
    private var localRole: LinkRole = LinkRole.STANDALONE

    private data class PeerPinFailureState(
        var failures: Int = 0,
        var lockoutUntilMs: Long = 0L,
        var lastAttemptMs: Long = 0L
    )

    private val pinAuthLock = Any()
    private val pinFailuresByIp = LinkedHashMap<String, PeerPinFailureState>(32, 0.75f, true)

    @Volatile
    internal var pinLockoutDurationMs: Long = PIN_LOCKOUT_DURATION_MS

    @Volatile
    internal var clockMillisProvider: () -> Long = { monotonicMillis() }

    internal enum class PinAttemptResult {
        ACCEPTED,
        REJECTED,
        LOCKED_OUT
    }

    private fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

    private class OutboundBinaryTransfer(
        val metaBytes: ByteArray,
        val file: File,
        val byteLength: Int,
        val result: CompletableDeferred<Boolean> = CompletableDeferred()
    ) {
        @Volatile
        var ioFailed: Boolean = false
    }

    private data class DetachedSessionHandles(
        val hadActiveSocket: Boolean,
        val dataOut: DataOutputStream?,
        val activeSocket: Socket?,
        val serverSocket: ServerSocket?,
        val udpAudioSocket: DatagramSocket?,
        val binaryChannel: Channel<OutboundBinaryTransfer>?
    )

    fun startDiscoveryListener() {
        if (discoveryListenJob?.isActive == true) return
        discoveryListenJob = scope.launch(Dispatchers.IO) {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1500
                    bind(InetSocketAddress(DISCOVERY_UDP_PORT))
                }
                discoveryListenSocket = sock
                val buf = ByteArray(2048)
                while (isActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val json = JSONObject(text)
                        if (json.optString("magic") != BEACON_MAGIC) continue
                        val remoteHostId = json.optString("hostId", "")
                        if (remoteHostId.isBlank() || remoteHostId == hostId) continue

                        val senderIp = packet.address?.hostAddress ?: continue
                        val role = runCatching {
                            LinkRole.valueOf(json.optString("hostRole", LinkRole.CONTROLLER.name))
                        }.getOrDefault(LinkRole.CONTROLLER)

                        val peer = DiscoveredPeer(
                            hostId = remoteHostId,
                            deviceName = json.optString("deviceName", S.wireless.transportLanPeerFallback),
                            ipAddress = senderIp,
                            tcpPort = json.optInt("tcpPort", DEFAULT_TCP_PORT),
                            hostRole = role,
                            projectName = json.optString("projectName", S.wireless.transportProjectFallback),
                            hasActiveProject = json.optBoolean("hasActiveProject", true),
                            lastSeenMs = System.currentTimeMillis()
                        )
                        updateDiscoveredPeer(peer)
                    } catch (_: SocketTimeoutException) {
                        pruneStalePeers()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (!isActive) break
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Port may already be bound by another instance on desktop; manual IP still works
            } finally {
                try {
                    sock?.close()
                } catch (_: Exception) {}
                discoveryListenSocket = null
            }
        }
    }

    fun stopDiscoveryListener() {
        discoveryListenJob?.cancel()
        discoveryListenJob = null
        val sockToClose = discoveryListenSocket
        discoveryListenSocket = null
        if (sockToClose != null) {
            try {
                cleanupExecutor.execute {
                    try { sockToClose.close() } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                try { sockToClose.close() } catch (_: Exception) {}
            }
        }
    }

    private fun updateDiscoveredPeer(peer: DiscoveredPeer) {
        val now = System.currentTimeMillis()
        val updated = _discoveredPeers.value
            .filter { it.hostId != peer.hostId && (now - it.lastSeenMs) < 9000L } + peer
        _discoveredPeers.value = updated.sortedBy { it.deviceName }
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        val filtered = _discoveredPeers.value.filter { (now - it.lastSeenMs) < 9000L }
        if (filtered.size != _discoveredPeers.value.size) {
            _discoveredPeers.value = filtered
        }
    }

    private fun bindReusableServerSocket(preferredPort: Int): ServerSocket {
        fun tryBind(port: Int): ServerSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        return try {
            if (preferredPort > 0) {
                tryBind(preferredPort)
            } else {
                try {
                    tryBind(DEFAULT_TCP_PORT)
                } catch (_: Exception) {
                    tryBind(0)
                }
            }
        } catch (_: Exception) {
            tryBind(0)
        }
    }

    /**
     * Starts hosting a wireless session on an available TCP port + UDP audio port,
     * broadcasting discovery beacons until a peer authenticates with [pin].
     * Always executes socket cleanup and ServerSocket binding on [Dispatchers.IO]
     * so calling from Android's Main thread never triggers NetworkOnMainThreadException.
     */
    fun startHosting(
        deviceName: String,
        role: LinkRole,
        pin: String,
        projectNameProvider: () -> String,
        preferredPort: Int = 0,
        hasActiveProjectProvider: () -> Boolean = { true }
    ): Int = runBlocking(Dispatchers.IO) {
        startHostingOnIo(
            deviceName = deviceName,
            role = role,
            pin = pin,
            projectNameProvider = projectNameProvider,
            preferredPort = preferredPort,
            hasActiveProjectProvider = hasActiveProjectProvider
        )
    }

    suspend fun startHostingAsync(
        deviceName: String,
        role: LinkRole,
        pin: String,
        projectNameProvider: () -> String,
        preferredPort: Int = 0,
        hasActiveProjectProvider: () -> Boolean = { true },
        shouldCancel: () -> Boolean = { false }
    ): Int = withContext(Dispatchers.IO) {
        startHostingOnIo(
            deviceName = deviceName,
            role = role,
            pin = pin,
            projectNameProvider = projectNameProvider,
            preferredPort = preferredPort,
            hasActiveProjectProvider = hasActiveProjectProvider,
            shouldCancel = shouldCancel
        )
    }

    private fun startHostingOnIo(
        deviceName: String,
        role: LinkRole,
        pin: String,
        projectNameProvider: () -> String,
        preferredPort: Int = 0,
        hasActiveProjectProvider: () -> Boolean = { true },
        shouldCancel: () -> Boolean = { false }
    ): Int {
        if (shouldCancel()) return 0
        closeSessionSilentlyOnIo()
        val hostGen = sessionGen.get()
        if (shouldCancel()) return 0
        localDeviceName = deviceName
        localRole = role
        expectedPin = pin.trim()
        resetPinFailures()

        val srv = try {
            bindReusableServerSocket(preferredPort)
        } catch (_: Exception) {
            return 0
        }
        val listeningPort = srv.localPort
        synchronized(sessionLock) {
            if (sessionGen.get() != hostGen || shouldCancel()) {
                try { srv.close() } catch (_: Exception) {}
                return 0
            }
            boundTcpPort = listeningPort
            serverSocket = srv
        }

        ensureUdpAudioSocketOpen(expectedGen = hostGen)

        // Broadcast UDP discovery beacons every 1.2s across all LAN / Hotspot subnets
        val bcastJob = scope.launch(Dispatchers.IO) {
            var bcastSock: DatagramSocket? = null
            try {
                bcastSock = DatagramSocket().apply { broadcast = true }
                while (isActive && sessionGen.get() == hostGen && activeSocket == null) {
                    val payload = JSONObject().apply {
                        put("magic", BEACON_MAGIC)
                        put("hostId", hostId)
                        put("deviceName", localDeviceName)
                        put("tcpPort", boundTcpPort)
                        put("hostRole", localRole.name)
                        put("projectName", projectNameProvider())
                        put("hasActiveProject", hasActiveProjectProvider())
                    }.toString().toByteArray(Charsets.UTF_8)

                    for (target in listBroadcastTargets()) {
                        try {
                            bcastSock.send(DatagramPacket(payload, payload.size, target, DISCOVERY_UDP_PORT))
                        } catch (_: Exception) {}
                    }
                    delay(1200L)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                try {
                    bcastSock?.close()
                } catch (_: Exception) {}
            }
        }

        val sessionClaimed = AtomicBoolean(false)
        val handshakePermits = Semaphore(MAX_CONCURRENT_HOST_HANDSHAKES)
        val pendingClients = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

        val acceptJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && sessionGen.get() == hostGen && !sessionClaimed.get()) {
                    val client = srv.accept()
                    if (sessionClaimed.get() || sessionGen.get() != hostGen) {
                        runCatching { client.close() }
                        break
                    }
                    if (!handshakePermits.tryAcquire()) {
                        runCatching { client.close() }
                        continue
                    }
                    client.tcpNoDelay = true
                    client.keepAlive = true
                    pendingClients.add(client)
                    launch(Dispatchers.IO) {
                        var wonSession = false
                        try {
                            wonSession = handleIncomingHandshake(
                                client = client,
                                hostGen = hostGen,
                                sessionClaimed = sessionClaimed,
                                pendingClients = pendingClients
                            )
                        } finally {
                            pendingClients.remove(client)
                            handshakePermits.release()
                            if (!wonSession) {
                                runCatching { client.close() }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                pendingClients.forEach { sock -> runCatching { sock.close() } }
                pendingClients.clear()
            }
        }

        var abortedAfterBind = false
        synchronized(sessionLock) {
            if (sessionGen.get() != hostGen || shouldCancel()) {
                bcastJob.cancel()
                acceptJob.cancel()
                abortedAfterBind = true
            } else {
                beaconBroadcastJob = bcastJob
                hostAcceptJob = acceptJob
            }
        }
        if (abortedAfterBind) {
            closeSessionSilentlyOnIo(expectedGen = hostGen)
            return 0
        }

        return listeningPort
    }

    private fun resetPinFailures() {
        synchronized(pinAuthLock) {
            pinFailuresByIp.clear()
        }
    }

    private fun pruneExpiredPinFailuresLocked(nowMs: Long) {
        val it = pinFailuresByIp.entries.iterator()
        while (it.hasNext()) {
            val state = it.next().value
            if (state.lockoutUntilMs > 0L && nowMs >= state.lockoutUntilMs) {
                it.remove()
            } else if (state.lockoutUntilMs <= 0L && (nowMs - state.lastAttemptMs) > pinLockoutDurationMs) {
                it.remove()
            }
        }
        while (pinFailuresByIp.size > MAX_TRACKED_PIN_FAILURE_IPS) {
            val oldest = pinFailuresByIp.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else {
                break
            }
        }
    }

    internal fun isPinAuthLockedOut(
        peerIp: String? = null,
        nowMs: Long = clockMillisProvider()
    ): Boolean {
        synchronized(pinAuthLock) {
            if (peerIp == null) {
                pruneExpiredPinFailuresLocked(nowMs)
                return pinFailuresByIp.values.any { it.lockoutUntilMs > nowMs }
            }
            val key = peerIp.ifBlank { "unknown" }
            val state = pinFailuresByIp[key] ?: return false
            if (state.lockoutUntilMs <= 0L) return false
            if (nowMs < state.lockoutUntilMs) return true
            pinFailuresByIp.remove(key)
            return false
        }
    }

    internal fun evaluatePinAttempt(
        submittedPin: String,
        peerIp: String = "unknown",
        nowMs: Long = clockMillisProvider()
    ): PinAttemptResult {
        val key = peerIp.ifBlank { "unknown" }
        synchronized(pinAuthLock) {
            pruneExpiredPinFailuresLocked(nowMs)
            val existing = pinFailuresByIp[key]
            if (existing != null && existing.lockoutUntilMs > 0L) {
                if (nowMs < existing.lockoutUntilMs) {
                    existing.lastAttemptMs = nowMs
                    return PinAttemptResult.LOCKED_OUT
                }
                pinFailuresByIp.remove(key)
            }
            if (isPinValid(submittedPin)) {
                pinFailuresByIp.remove(key)
                return PinAttemptResult.ACCEPTED
            }
            val state = pinFailuresByIp.getOrPut(key) { PeerPinFailureState() }
            state.failures++
            state.lastAttemptMs = nowMs
            if (state.failures >= MAX_CONSECUTIVE_PIN_FAILURES) {
                state.lockoutUntilMs = nowMs + pinLockoutDurationMs
                return PinAttemptResult.LOCKED_OUT
            }
            return PinAttemptResult.REJECTED
        }
    }

    private fun isValidSixDigitPinFormat(pin: String): Boolean =
        pin.length == 6 && pin.all { it in '0'..'9' }

    internal fun isPinValid(submittedPin: String): Boolean {
        val expected = expectedPin.trim()
        val submitted = submittedPin.trim()
        if (requirePinAuth) {
            if (expected.isEmpty() || submitted.isEmpty()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                submitted.toByteArray(Charsets.UTF_8)
            )
        }
        if (expected.isEmpty() || submitted.isEmpty()) return true
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            submitted.toByteArray(Charsets.UTF_8)
        )
    }

    private fun sendHandshakeReject(dos: DataOutputStream, reason: String) {
        val rejectBytes = JSONObject().apply {
            put("type", "HELLO_REJECT")
            put("reason", reason)
        }.toString().toByteArray(Charsets.UTF_8)
        dos.writeByte(FRAME_JSON.toInt())
        dos.writeInt(rejectBytes.size)
        dos.write(rejectBytes)
        dos.flush()
    }

    private fun handleIncomingHandshake(
        client: Socket,
        hostGen: Long,
        sessionClaimed: AtomicBoolean,
        pendingClients: MutableSet<Socket>
    ): Boolean {
        return try {
            client.soTimeout = HOST_ACCEPT_HANDSHAKE_TIMEOUT_MS
            val dis = DataInputStream(BufferedInputStream(client.getInputStream()))
            val dos = DataOutputStream(BufferedOutputStream(client.getOutputStream()))

            val frameType = dis.readByte()
            if (frameType != FRAME_JSON) return false
            val len = dis.readInt()
            if (len <= 0 || len > HANDSHAKE_MAX_FRAME_BYTES) return false
            val bytes = ByteArray(len)
            dis.readFully(bytes)
            val hello = JSONObject(String(bytes, Charsets.UTF_8))
            val msgType = hello.optString("type")
            if (msgType == "HELLO_INVITE_JOIN") {
                if (canAcceptReverseInvite?.invoke() != true) {
                    sendHandshakeReject(dos, S.wireless.pinMismatchReason)
                    return false
                }
                val inviterPort = hello.optInt("inviterPort", 0)
                // Always trust real TCP peer address; ignore untrusted JSON inviterIp to prevent SSRF/hijack.
                val peerIp = client.inetAddress?.hostAddress.orEmpty()
                if (inviterPort !in 1024..65535 || peerIp.isBlank()) {
                    sendHandshakeReject(dos, S.wireless.handshakeInvalidFormat)
                    return false
                }
                val submittedPin = hello.optString("pin", "").trim()
                when (evaluatePinAttempt(submittedPin, peerIp = peerIp)) {
                    PinAttemptResult.ACCEPTED -> Unit
                    PinAttemptResult.LOCKED_OUT -> {
                        sendHandshakeReject(dos, S.wireless.pinLockedOutReason)
                        return false
                    }
                    PinAttemptResult.REJECTED -> {
                        sendHandshakeReject(dos, S.wireless.pinMismatchReason)
                        return false
                    }
                }
                val inviterPin = hello.optString("inviterPin", "").trim()
                if (requirePinAuth && !isValidSixDigitPinFormat(inviterPin)) {
                    sendHandshakeReject(dos, S.wireless.handshakeInvalidFormat)
                    return false
                }
                val ackBytes = JSONObject().apply {
                    put("type", "INVITE_ACK")
                }.toString().toByteArray(Charsets.UTF_8)
                dos.writeByte(FRAME_JSON.toInt())
                dos.writeInt(ackBytes.size)
                dos.write(ackBytes)
                dos.flush()
                if (onReverseJoinInvitedWithPin != null) {
                    onReverseJoinInvitedWithPin.invoke(peerIp, inviterPort, inviterPin)
                } else {
                    onReverseJoinInvited?.invoke(peerIp, inviterPort)
                }
                return false
            }
            if (msgType != "HELLO_AUTH") return false

            val submittedPin = hello.optString("pin", "").trim()
            val peerIp = client.inetAddress?.hostAddress.orEmpty()
            when (evaluatePinAttempt(submittedPin, peerIp = peerIp)) {
                PinAttemptResult.ACCEPTED -> Unit
                PinAttemptResult.LOCKED_OUT -> {
                    sendHandshakeReject(dos, S.wireless.pinLockedOutReason)
                    return false
                }
                PinAttemptResult.REJECTED -> {
                    sendHandshakeReject(dos, S.wireless.pinMismatchReason)
                    return false
                }
            }

            if (sessionGen.get() != hostGen) return false
            if (!sessionClaimed.compareAndSet(false, true)) {
                runCatching { sendHandshakeReject(dos, S.wireless.pinWrongOrCancelled) }
                return false
            }

            var installed = false
            try {
                if (sessionGen.get() != hostGen) return false

                val peerName = hello.optString("deviceName", S.wireless.transportGenericPeerFallback)
                val peerUdpPort = hello.optInt("udpAudioPort", 0)
                val assignedPeerRole = if (localRole == LinkRole.CONTROLLER) {
                    LinkRole.PROMPT_DISPLAY
                } else {
                    LinkRole.CONTROLLER
                }

                val acceptBytes = JSONObject().apply {
                    put("type", "HELLO_ACCEPT")
                    put("hostDeviceName", localDeviceName)
                    put("hostRole", localRole.name)
                    put("assignedRole", assignedPeerRole.name)
                    put("udpAudioPort", boundUdpAudioPort)
                }.toString().toByteArray(Charsets.UTF_8)

                dos.writeByte(FRAME_JSON.toInt())
                dos.writeInt(acceptBytes.size)
                dos.write(acceptBytes)
                dos.flush()

                client.soTimeout = SOCKET_READ_TIMEOUT_MS
                lastInboundElapsedMs.set(monotonicMillis())

                val myGen: Long
                val srvToClose: ServerSocket?
                synchronized(sessionLock) {
                    if (sessionGen.get() != hostGen) return false
                    myGen = sessionGen.incrementAndGet()
                    peerIpAddress = client.inetAddress
                    peerUdpAudioPort = peerUdpPort
                    activeSocket = client
                    dataOut = dos
                    beaconBroadcastJob?.cancel()
                    beaconBroadcastJob = null
                    srvToClose = serverSocket
                    serverSocket = null
                    startOutboundWriterLocked(myGen)
                    installed = true
                }
                pendingClients.remove(client)
                pendingClients.forEach { other ->
                    if (other !== client) {
                        runCatching { other.close() }
                    }
                }
                try {
                    srvToClose?.close()
                } catch (_: Exception) {}

                onPeerConnected(peerName, assignedPeerRole)
                synchronized(sessionLock) {
                    if (sessionGen.get() == myGen) {
                        startInboundAndHeartbeatLocked(dis, myGen)
                    }
                }
                true
            } finally {
                if (!installed && sessionGen.get() == hostGen) {
                    sessionClaimed.set(false)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    /**
     * Connects as a joining client to [ip]:[port] using the 6-digit [pin].
     * Properly cancellable: coroutine cancellation immediately closes the underlying [Socket]
     * so no handshake completes in the background or strands a zombie session.
     * Returns `Result.success(assignedLocalRole to hostDeviceName)` or `Result.failure`.
     */
    suspend fun connectToHost(
        ip: String,
        port: Int,
        pin: String,
        deviceName: String
    ): Result<Pair<LinkRole, String>> = withContext(Dispatchers.IO) {
        closeSessionSilentlyOnIo()
        val attemptGen = sessionGen.get()
        localDeviceName = deviceName
        ensureUdpAudioSocketOpen()

        val sock = Socket()
        val cancelled = AtomicBoolean(false)
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                cancelled.set(true)
                runCatching { sock.close() }
                try {
                    cleanupExecutor.execute {
                        runCatching { sock.close() }
                    }
                } catch (_: Exception) {}
            }

            try {
                connectExecutor.execute {
                    if (cancelled.get() || !cont.isActive) {
                        runCatching { sock.close() }
                        return@execute
                    }
                    var installedGen: Long? = null
                    val result: Result<Pair<LinkRole, String>> = try {
                        sock.connect(InetSocketAddress(ip.trim(), port), 6000)
                        if (cancelled.get() || !cont.isActive) {
                            runCatching { sock.close() }
                            return@execute
                        }
                        sock.tcpNoDelay = true
                        sock.keepAlive = true
                        sock.soTimeout = HANDSHAKE_TIMEOUT_MS

                        val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
                        val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

                        val helloBytes = JSONObject().apply {
                            put("type", "HELLO_AUTH")
                            put("pin", pin.trim())
                            put("deviceName", deviceName)
                            put("udpAudioPort", boundUdpAudioPort)
                        }.toString().toByteArray(Charsets.UTF_8)

                        dos.writeByte(FRAME_JSON.toInt())
                        dos.writeInt(helloBytes.size)
                        dos.write(helloBytes)
                        dos.flush()

                        val respType = dis.readByte()
                        if (respType != FRAME_JSON) {
                            runCatching { sock.close() }
                            Result.failure(IllegalStateException(S.wireless.handshakeInvalidFormat))
                        } else {
                            val respLen = dis.readInt()
                            if (respLen <= 0 || respLen > HANDSHAKE_MAX_FRAME_BYTES) {
                                runCatching { sock.close() }
                                Result.failure(IllegalStateException(S.wireless.handshakeInvalidFormat))
                            } else {
                                val respBytes = ByteArray(respLen)
                                dis.readFully(respBytes)
                                val resp = JSONObject(String(respBytes, Charsets.UTF_8))

                                if (resp.optString("type") != "HELLO_ACCEPT") {
                                    val reason = resp.optString("reason", S.wireless.pinWrongOrCancelled)
                                    runCatching { sock.close() }
                                    Result.failure(IllegalArgumentException(reason))
                                } else {
                                    val assignedRole = LinkRole.valueOf(resp.getString("assignedRole"))
                                    val hostRole = LinkRole.valueOf(resp.getString("hostRole"))
                                    val hostName = resp.optString("hostDeviceName", S.wireless.hostDeviceFallback)
                                    val hostUdpPort = resp.optInt("udpAudioPort", 0)

                                    sock.soTimeout = SOCKET_READ_TIMEOUT_MS
                                    lastInboundElapsedMs.set(monotonicMillis())

                                    synchronized(sessionLock) {
                                        if (!cancelled.get() && cont.isActive && sessionGen.get() == attemptGen) {
                                            val myGen = sessionGen.incrementAndGet()
                                            peerIpAddress = sock.inetAddress
                                            peerUdpAudioPort = hostUdpPort
                                            localRole = assignedRole
                                            activeSocket = sock
                                            dataOut = dos
                                            startOutboundWriterLocked(myGen)
                                            installedGen = myGen
                                        }
                                    }

                                    val myGen = installedGen
                                    if (myGen == null) {
                                        runCatching { sock.close() }
                                        if (cancelled.get() || !cont.isActive) {
                                            return@execute
                                        }
                                        Result.failure(CancellationException("Connection cancelled"))
                                    } else {
                                        onLocalRoleAssigned?.invoke(assignedRole)
                                        onPeerConnected(hostName, hostRole)
                                        synchronized(sessionLock) {
                                            if (sessionGen.get() == myGen) {
                                                startInboundAndHeartbeatLocked(dis, myGen)
                                            }
                                        }
                                        Result.success(assignedRole to hostName)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        runCatching { sock.close() }
                        if (e is CancellationException) {
                            if (cont.isActive) {
                                cont.resumeWith(Result.failure(e))
                            }
                            return@execute
                        }
                        if (cancelled.get() || !cont.isActive) {
                            return@execute
                        }
                        Result.failure(e)
                    }

                    if (!cancelled.get() && cont.isActive) {
                        if (installedGen == null && result.isFailure) {
                            closeSessionSilentlyOnIo(expectedGen = attemptGen)
                        }
                        cont.resumeWith(Result.success(result))
                    } else if (installedGen != null) {
                        closeSessionSilentlyOnIo(expectedGen = installedGen)
                    } else {
                        closeSessionSilentlyOnIo(expectedGen = attemptGen)
                    }
                }
            } catch (e: Exception) {
                runCatching { sock.close() }
                if (e is CancellationException) throw e
                if (cont.isActive) {
                    cont.resumeWith(Result.success(Result.failure(e)))
                }
            }
        }
    }

    /**
     * Invites a waiting peer (e.g., an empty Prompt Display tablet) to reverse-join this device
     * when this device holds the authoritative wordlist projects.
     */
    suspend fun sendReverseJoinInvite(
        targetIp: String,
        targetPort: Int,
        myHostingPort: Int,
        targetPin: String = "",
        inviterPin: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val sock = Socket()
        val cancelled = AtomicBoolean(false)
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                cancelled.set(true)
                runCatching { sock.close() }
            }
            try {
                connectExecutor.execute {
                    if (cancelled.get() || !cont.isActive) {
                        runCatching { sock.close() }
                        return@execute
                    }
                    val ok = try {
                        sock.connect(InetSocketAddress(targetIp.trim(), targetPort), 3500)
                        sock.tcpNoDelay = true
                        sock.soTimeout = 3500
                        val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
                        val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                        val reqBytes = JSONObject().apply {
                            put("type", "HELLO_INVITE_JOIN")
                            put("inviterPort", myHostingPort)
                            put("deviceName", localDeviceName)
                            if (targetPin.isNotBlank()) put("pin", targetPin.trim())
                            if (inviterPin.isNotBlank()) put("inviterPin", inviterPin.trim())
                        }.toString().toByteArray(Charsets.UTF_8)
                        dos.writeByte(FRAME_JSON.toInt())
                        dos.writeInt(reqBytes.size)
                        dos.write(reqBytes)
                        dos.flush()

                        val respType = dis.readByte()
                        if (respType != FRAME_JSON) {
                            false
                        } else {
                            val respLen = dis.readInt()
                            if (respLen <= 0 || respLen > HANDSHAKE_MAX_FRAME_BYTES) {
                                false
                            } else {
                                val respBytes = ByteArray(respLen)
                                dis.readFully(respBytes)
                                val resp = JSONObject(String(respBytes, Charsets.UTF_8))
                                resp.optString("type") == "INVITE_ACK"
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) {
                            if (cont.isActive) {
                                cont.resumeWith(Result.failure(e))
                            }
                            return@execute
                        }
                        false
                    } finally {
                        try {
                            sock.close()
                        } catch (_: Exception) {}
                    }
                    if (!cancelled.get() && cont.isActive) {
                        cont.resumeWith(Result.success(ok))
                    }
                }
            } catch (e: Exception) {
                runCatching { sock.close() }
                if (e is CancellationException) throw e
                if (cont.isActive) {
                    cont.resumeWith(Result.success(false))
                }
            }
        }
    }

    private fun ensureUdpAudioSocketOpen(expectedGen: Long? = null) {
        synchronized(sessionLock) {
            if (expectedGen != null && sessionGen.get() != expectedGen) return
            if (udpAudioSocket != null && udpAudioSocket?.isClosed == false) return
            try {
                val sock = DatagramSocket(0).apply {
                    soTimeout = 1500
                }
                boundUdpAudioPort = sock.localPort
                udpAudioSocket = sock
                udpAudioReaderJob?.cancel()
                udpAudioReaderJob = scope.launch(Dispatchers.IO) {
                    val buf = ByteArray(4096)
                    val pkt = DatagramPacket(buf, buf.size)
                    val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                    while (isActive && !sock.isClosed) {
                        try {
                            pkt.setData(buf, 0, buf.size)
                            sock.receive(pkt)
                            val activePeerIp = peerIpAddress?.hostAddress
                            val senderIp = pkt.address?.hostAddress
                            if (activePeerIp.isNullOrBlank() || senderIp != activePeerIp) continue
                            if (pkt.length < UDP_AUDIO_HEADER_BYTES) continue
                            bb.clear()
                            bb.limit(pkt.length)
                            val magic = bb.short
                            if (magic != UDP_AUDIO_MAGIC) continue
                            val dbfs = bb.float
                            val clipFlag = bb.get().toInt() != 0
                            val sampleCount = bb.short.toInt().coerceAtLeast(0)
                            val availableShorts = (pkt.length - UDP_AUDIO_HEADER_BYTES) / 2
                            val actualShorts = minOf(sampleCount, availableShorts)
                            val shorts = ShortArray(actualShorts)
                            for (i in 0 until actualShorts) {
                                shorts[i] = bb.short
                            }
                            onUdpAudioTelemetry(dbfs, clipFlag, shorts)
                        } catch (_: SocketTimeoutException) {
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            if (!isActive || sock.isClosed) break
                        }
                    }
                }
            } catch (_: Exception) {
                boundUdpAudioPort = 0
            }
        }
    }

    private fun handleUnexpectedSessionDrop(
        expectedGen: Long,
        reason: String = S.wireless.linkDisconnectedReason
    ) {
        val wasActive = closeSessionSilentlyOnIo(expectedGen = expectedGen)
        if (wasActive) {
            onPeerDisconnected(reason)
        }
    }

    private fun readFullyRefreshingInbound(dis: DataInputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val chunk = minOf(STREAM_CHUNK_BYTES, target.size - offset)
            val read = dis.read(target, offset, chunk)
            if (read < 0) throw EOFException("Unexpected EOF while reading frame payload")
            offset += read
            lastInboundElapsedMs.set(monotonicMillis())
        }
    }

    private fun resolveIncomingTempDir(): File {
        val dir = incomingTempDir ?: File(System.getProperty("java.io.tmpdir", "."))
        if (!dir.exists()) {
            runCatching { dir.mkdirs() }
        }
        return dir
    }

    private fun readWavToTempFileStreaming(
        dis: DataInputStream,
        wavLen: Int,
        streamBuf: ByteArray
    ): Pair<File, Long> {
        val tempFile = File.createTempFile("phonacq_rx_", ".tmp", resolveIncomingTempDir())
        val crc = CRC32()
        try {
            FileOutputStream(tempFile).use { fos ->
                var remaining = wavLen
                while (remaining > 0) {
                    val toRead = minOf(streamBuf.size, remaining)
                    val read = dis.read(streamBuf, 0, toRead)
                    if (read < 0) throw EOFException("Unexpected EOF while streaming FRAME_WAV payload")
                    if (read > 0) {
                        fos.write(streamBuf, 0, read)
                        crc.update(streamBuf, 0, read)
                        remaining -= read
                        lastInboundElapsedMs.set(monotonicMillis())
                    }
                }
                fos.flush()
            }
            return tempFile to crc.value
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }
    }

    private fun writeRawFrameBytes(myGen: Long, framedBytes: ByteArray): Boolean {
        writeLock.lock()
        try {
            if (sessionGen.get() != myGen) return false
            val out = dataOut ?: return false
            return try {
                out.write(framedBytes)
                out.flush()
                true
            } catch (_: Exception) {
                false
            }
        } finally {
            writeLock.unlock()
        }
    }

    private fun streamBinaryTransfer(
        myGen: Long,
        transfer: OutboundBinaryTransfer,
        streamBuf: ByteArray
    ): Boolean {
        if (sessionGen.get() != myGen) return false
        if (!transfer.file.exists() || transfer.file.length() < transfer.byteLength.toLong()) {
            return false
        }
        writeLock.lock()
        try {
            if (sessionGen.get() != myGen) return false
            val out = dataOut ?: return false
            return try {
                FileInputStream(transfer.file).use { fis ->
                    out.writeByte(FRAME_WAV.toInt())
                    out.writeInt(transfer.metaBytes.size)
                    out.write(transfer.metaBytes)
                    out.writeInt(transfer.byteLength)

                    var remaining = transfer.byteLength
                    while (remaining > 0) {
                        if (sessionGen.get() != myGen) {
                            transfer.ioFailed = true
                            return false
                        }
                        val toRead = minOf(streamBuf.size, remaining)
                        val read = fis.read(streamBuf, 0, toRead)
                        if (read <= 0) {
                            // Partial frame already written on the wire; fail socket to prevent framing desync.
                            transfer.ioFailed = true
                            return false
                        }
                        out.write(streamBuf, 0, read)
                        remaining -= read
                    }
                    out.flush()
                    true
                }
            } catch (_: Exception) {
                transfer.ioFailed = true
                false
            }
        } finally {
            writeLock.unlock()
        }
    }

    private fun failPendingBinaryTransfers(binCh: Channel<OutboundBinaryTransfer>?) {
        if (binCh == null) return
        binCh.close()
        while (true) {
            val pending = binCh.tryReceive().getOrNull() ?: break
            pending.result.complete(false)
        }
    }

    private fun startOutboundWriterLocked(myGen: Long) {
        outboundChannel?.close()
        failPendingBinaryTransfers(binaryOutboundChannel)

        val ctrlCh = Channel<ByteArray>(capacity = OUTBOUND_CHANNEL_CAPACITY)
        val binCh = Channel<OutboundBinaryTransfer>(capacity = OUTBOUND_BINARY_CHANNEL_CAPACITY)
        outboundChannel = ctrlCh
        binaryOutboundChannel = binCh

        tcpWriterJob?.cancel()
        tcpWriterJob = scope.launch(Dispatchers.IO) {
            val streamBuf = ByteArray(STREAM_CHUNK_BYTES)
            var failed = false
            try {
                while (isActive && sessionGen.get() == myGen) {
                    // 1. Always prioritize control/heartbeat frames so queued binary transfers never invert order or starve control.
                    val urgentCtrl = ctrlCh.tryReceive().getOrNull()
                    if (urgentCtrl != null) {
                        if (!writeRawFrameBytes(myGen, urgentCtrl)) {
                            failed = true
                            break
                        }
                        continue
                    }

                    // 2. Only start a queued binary transfer after all pending control frames are drained.
                    val queuedTransfer = binCh.tryReceive().getOrNull()
                    if (queuedTransfer != null) {
                        val ok = streamBinaryTransfer(myGen, queuedTransfer, streamBuf)
                        queuedTransfer.result.complete(ok)
                        if (!ok && queuedTransfer.ioFailed && sessionGen.get() == myGen) {
                            failed = true
                            break
                        }
                        continue
                    }

                    // 3. Both channels are empty: suspend until either control or binary arrives (control biased first).
                    val shouldStop = select<Boolean> {
                        ctrlCh.onReceiveCatching { res ->
                            val framedBytes = res.getOrNull() ?: return@onReceiveCatching true
                            if (!writeRawFrameBytes(myGen, framedBytes)) {
                                failed = true
                                return@onReceiveCatching true
                            }
                            false
                        }
                        binCh.onReceiveCatching { res ->
                            val transfer = res.getOrNull() ?: return@onReceiveCatching true
                            // Drain any control frame that raced in before starting binary streaming.
                            while (true) {
                                val racedCtrl = ctrlCh.tryReceive().getOrNull() ?: break
                                if (!writeRawFrameBytes(myGen, racedCtrl)) {
                                    transfer.result.complete(false)
                                    failed = true
                                    return@onReceiveCatching true
                                }
                            }
                            val ok = streamBinaryTransfer(myGen, transfer, streamBuf)
                            transfer.result.complete(ok)
                            if (!ok && transfer.ioFailed && sessionGen.get() == myGen) {
                                failed = true
                                return@onReceiveCatching true
                            }
                            false
                        }
                    }
                    if (shouldStop) break
                }
            } finally {
                ctrlCh.close()
                failPendingBinaryTransfers(binCh)
                if (failed && sessionGen.get() == myGen) {
                    handleUnexpectedSessionDrop(myGen)
                }
            }
        }
    }

    private fun startInboundAndHeartbeatLocked(dis: DataInputStream, myGen: Long) {
        tcpReaderJob?.cancel()
        tcpReaderJob = scope.launch(Dispatchers.IO) {
            val streamBuf = ByteArray(STREAM_CHUNK_BYTES)
            try {
                while (isActive && sessionGen.get() == myGen) {
                    val frameType = try {
                        dis.readByte()
                    } catch (_: SocketTimeoutException) {
                        val idleMs = monotonicMillis() - lastInboundElapsedMs.get()
                        if (idleMs >= HEARTBEAT_TIMEOUT_MS - 250L) {
                            break
                        }
                        continue
                    }
                    lastInboundElapsedMs.set(monotonicMillis())
                    when (frameType) {
                        FRAME_JSON -> {
                            val len = dis.readInt()
                            if (len <= 0 || len > 8_000_000) break
                            val payload = ByteArray(len)
                            readFullyRefreshingInbound(dis, payload)
                            lastInboundElapsedMs.set(monotonicMillis())
                            val json = try {
                                JSONObject(String(payload, Charsets.UTF_8))
                            } catch (_: JSONException) {
                                continue
                            }
                            try {
                                onJsonMessage(json)
                            } catch (_: JSONException) {
                                // Drop malformed JSON frame without tearing down active session
                            }
                        }
                        FRAME_WAV -> {
                            val metaLen = dis.readInt()
                            if (metaLen <= 0 || metaLen > 512_000) break
                            val metaBytes = ByteArray(metaLen)
                            readFullyRefreshingInbound(dis, metaBytes)
                            val meta = try {
                                JSONObject(String(metaBytes, Charsets.UTF_8))
                            } catch (_: JSONException) {
                                null
                            }
                            val wavLen = dis.readInt()
                            if (wavLen < 0 || wavLen.toLong() > MAX_BINARY_FRAME_BYTES) break
                            val (tempFile, actualCrc) = readWavToTempFileStreaming(dis, wavLen, streamBuf)
                            lastInboundElapsedMs.set(monotonicMillis())
                            if (meta == null) {
                                runCatching { tempFile.delete() }
                                continue
                            }
                            val expectedCrc = meta.optLong("crc32", -1L)
                            val crcValid = expectedCrc >= 0L && expectedCrc == actualCrc
                            val fileCallback = onBinaryFileReceived
                            if (fileCallback != null) {
                                try {
                                    fileCallback(meta, tempFile, crcValid)
                                } catch (e: Exception) {
                                    runCatching { tempFile.delete() }
                                    if (e is CancellationException) throw e
                                }
                            } else {
                                try {
                                    val wavBytes = tempFile.readBytes()
                                    onBinaryWavReceived(meta, wavBytes, crcValid)
                                } catch (_: JSONException) {
                                    // Drop malformed WAV metadata handling error without tearing down session
                                } finally {
                                    runCatching { tempFile.delete() }
                                }
                            }
                        }
                        FRAME_PING -> {
                            val sentTs = dis.readLong()
                            lastInboundElapsedMs.set(monotonicMillis())
                            sendRawPong(sentTs)
                        }
                        FRAME_PONG -> {
                            val sentTs = dis.readLong()
                            lastInboundElapsedMs.set(monotonicMillis())
                            val rtt = (System.currentTimeMillis() - sentTs).toInt().coerceIn(1, 9999)
                            onRttUpdated(rtt)
                        }
                        else -> break
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                handleUnexpectedSessionDrop(myGen)
            }
        }

        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && sessionGen.get() == myGen) {
                if (monotonicMillis() - lastInboundElapsedMs.get() > HEARTBEAT_TIMEOUT_MS) {
                    handleUnexpectedSessionDrop(myGen)
                    break
                }
                sendRawPing()
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    fun sendJson(json: JSONObject): Boolean {
        val ch = outboundChannel ?: return false
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        val framed = ByteBuffer.allocate(5 + payload.size).apply {
            put(FRAME_JSON)
            putInt(payload.size)
            put(payload)
        }.array()
        return ch.trySend(framed).isSuccess
    }

    /**
     * Streams [wavFile] in 32 KB chunks through the unified single-writer loop (after draining any
     * earlier control frames), computing CRC32 on the fly without loading the file into heap RAM.
     */
    suspend fun sendWavFileAsync(meta: JSONObject, wavFile: File): Boolean = withContext(Dispatchers.IO) {
        val minBytes = if (meta.optString("purpose") == "WORD_IMAGE_SYNC") 1L else 45L
        if (!wavFile.exists() || wavFile.length() < minBytes || wavFile.length() > MAX_BINARY_FRAME_BYTES) {
            return@withContext false
        }
        val (crc, byteLengthLong) = try {
            computeCrc32Streaming(wavFile)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return@withContext false
        }
        if (byteLengthLong < minBytes || byteLengthLong > MAX_BINARY_FRAME_BYTES) {
            return@withContext false
        }
        val binCh = binaryOutboundChannel ?: return@withContext false
        val enrichedMeta = JSONObject(meta.toString()).apply {
            put("crc32", crc)
            put("byteLength", byteLengthLong)
        }
        val metaBytes = enrichedMeta.toString().toByteArray(Charsets.UTF_8)
        val transfer = OutboundBinaryTransfer(
            metaBytes = metaBytes,
            file = wavFile,
            byteLength = byteLengthLong.toInt()
        )
        try {
            binCh.send(transfer)
        } catch (_: ClosedSendChannelException) {
            transfer.result.complete(false)
            return@withContext false
        } catch (e: CancellationException) {
            transfer.result.complete(false)
            throw e
        } catch (_: Exception) {
            transfer.result.complete(false)
            return@withContext false
        }
        transfer.result.await()
    }

    fun sendWavFile(meta: JSONObject, wavFile: File): Boolean = runBlocking(Dispatchers.IO) {
        sendWavFileAsync(meta, wavFile)
    }

    fun sendUdpAudioTelemetry(dbfs: Float, isClipping: Boolean, pcm16k: ShortArray) {
        val sock = udpAudioSocket ?: return
        val addr = peerIpAddress ?: return
        val port = peerUdpAudioPort
        if (port <= 0) return

        val safeDbfs = if (dbfs.isFinite()) dbfs else -90f
        val clipByte = if (isClipping) 1.toByte() else 0.toByte()

        synchronized(udpSendLock) {
            if (pcm16k.size <= UDP_AUDIO_MAX_SINGLE_PACKET_SAMPLES) {
                sendUdpAudioChunkLocked(sock, addr, port, safeDbfs, clipByte, pcm16k, 0, pcm16k.size)
            } else {
                var offset = 0
                while (offset < pcm16k.size) {
                    val count = minOf(UDP_AUDIO_CHUNK_SAMPLES, pcm16k.size - offset)
                    sendUdpAudioChunkLocked(sock, addr, port, safeDbfs, clipByte, pcm16k, offset, count)
                    offset += count
                }
            }
        }
    }

    private fun sendUdpAudioChunkLocked(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        dbfs: Float,
        clipByte: Byte,
        pcm16k: ShortArray,
        offset: Int,
        count: Int
    ) {
        val totalLen = UDP_AUDIO_HEADER_BYTES + count * 2
        udpSendByteBuffer.clear()
        udpSendByteBuffer.putShort(UDP_AUDIO_MAGIC)
        udpSendByteBuffer.putFloat(dbfs)
        udpSendByteBuffer.put(clipByte)
        udpSendByteBuffer.putShort(count.toShort())
        for (i in 0 until count) {
            udpSendByteBuffer.putShort(pcm16k[offset + i])
        }
        udpSendPacket.address = addr
        udpSendPacket.port = port
        udpSendPacket.setData(udpSendBuffer, 0, totalLen)
        try {
            sock.send(udpSendPacket)
        } catch (_: Exception) {}
    }

    private fun sendRawPing() {
        val ch = outboundChannel ?: return
        val framed = ByteBuffer.allocate(9).apply {
            put(FRAME_PING)
            putLong(System.currentTimeMillis())
        }.array()
        ch.trySend(framed)
    }

    private fun sendRawPong(ts: Long) {
        val ch = outboundChannel ?: return
        val framed = ByteBuffer.allocate(9).apply {
            put(FRAME_PONG)
            putLong(ts)
        }.array()
        ch.trySend(framed)
    }

    private fun detachSessionHandlesLocked(expectedGen: Long?): DetachedSessionHandles? {
        if (expectedGen != null && sessionGen.get() != expectedGen) {
            return null
        }
        sessionGen.incrementAndGet()
        val hadActive = activeSocket != null
        outboundChannel?.close()
        outboundChannel = null
        val binToClose = binaryOutboundChannel
        binaryOutboundChannel = null
        binToClose?.close()
        tcpWriterJob?.cancel()
        tcpWriterJob = null
        hostAcceptJob?.cancel()
        hostAcceptJob = null
        beaconBroadcastJob?.cancel()
        beaconBroadcastJob = null
        tcpReaderJob?.cancel()
        tcpReaderJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        udpAudioReaderJob?.cancel()
        udpAudioReaderJob = null

        val outToClose = dataOut
        dataOut = null
        val sockToClose = activeSocket
        activeSocket = null
        val srvToClose = serverSocket
        serverSocket = null
        val udpToClose = udpAudioSocket
        udpAudioSocket = null

        peerIpAddress = null
        peerUdpAudioPort = 0
        boundTcpPort = 0
        boundUdpAudioPort = 0
        lastInboundElapsedMs.set(0L)

        return DetachedSessionHandles(
            hadActiveSocket = hadActive,
            dataOut = outToClose,
            activeSocket = sockToClose,
            serverSocket = srvToClose,
            udpAudioSocket = udpToClose,
            binaryChannel = binToClose
        )
    }

    private fun closeDetachedHandlesSync(detached: DetachedSessionHandles) {
        failPendingBinaryTransfers(detached.binaryChannel)
        try { detached.activeSocket?.close() } catch (_: Exception) {}
        try { detached.dataOut?.close() } catch (_: Exception) {}
        try { detached.serverSocket?.close() } catch (_: Exception) {}
        try { detached.udpAudioSocket?.close() } catch (_: Exception) {}
    }

    fun disconnect(notifyPeer: Boolean = true) {
        val detached = synchronized(sessionLock) {
            detachSessionHandlesLocked(expectedGen = null)
        } ?: return

        failPendingBinaryTransfers(detached.binaryChannel)

        val outToNotify = detached.dataOut
        val sockToClose = detached.activeSocket
        val srvToClose = detached.serverSocket
        val udpToClose = detached.udpAudioSocket
        val sendBye = notifyPeer && outToNotify != null && scope.isActive

        // Always perform socket/stream close & optional BYE flush off the Main thread via daemon cleanupExecutor
        // (independent of viewModelScope so ViewModel.onCleared() never leaks sockets!).
        try {
            cleanupExecutor.execute {
                try { srvToClose?.close() } catch (_: Exception) {}
                try { udpToClose?.close() } catch (_: Exception) {}
                if (sendBye && outToNotify != null) {
                    if (writeLock.tryLock()) {
                        try {
                            val payload = JSONObject().put("type", "BYE").toString().toByteArray(Charsets.UTF_8)
                            outToNotify.writeByte(FRAME_JSON.toInt())
                            outToNotify.writeInt(payload.size)
                            outToNotify.write(payload)
                            outToNotify.flush()
                        } catch (_: Exception) {
                        } finally {
                            writeLock.unlock()
                        }
                    }
                }
                try { sockToClose?.close() } catch (_: Exception) {}
                try { outToNotify?.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            closeDetachedHandlesSync(detached)
        }
    }

    private fun closeSessionSilentlyOnIo(expectedGen: Long? = null): Boolean {
        val detached = synchronized(sessionLock) {
            detachSessionHandlesLocked(expectedGen = expectedGen)
        } ?: return false

        closeDetachedHandlesSync(detached)
        return detached.hadActiveSocket
    }
}
