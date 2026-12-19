package com.example.link

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WirelessLinkNonBlockingTeardownTest {

    private fun createTempPayloadFile(sizeBytes: Int): File {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val file = File(ctx.cacheDir, "stalled_wav_${System.nanoTime()}.wav")
        val chunk = ByteArray(64 * 1024) { 0x5A }
        FileOutputStream(file).use { fos ->
            var remaining = sizeBytes
            while (remaining > 0) {
                val n = minOf(chunk.size, remaining)
                fos.write(chunk, 0, n)
                remaining -= n
            }
        }
        return file
    }

    private fun stubBridge(): WirelessLinkHostBridge = object : WirelessLinkHostBridge {
        override val sharedRecorder = AudioRecorder()
        override fun buildCurrentSessionSnapshot(
            activeMicOwner: ActiveMicOwner,
            policy: PromptDisplayPolicy,
            overrideIsRecording: Boolean?,
            sessionCode: String,
            latestCoaching: PromptCoachingFeedback?,
            includeWordList: Boolean
        ): RemoteSessionSnapshot = RemoteSessionSnapshot(policy = policy)

        override fun performLocalStartRecording() {}
        override fun performLocalStopRecording() {}
        override suspend fun performLocalStopRecordingAwait(tailHangoverMs: Long): CompletedHostTakeInfo? = null
        override fun performLocalSelectSeqPos(seqPos: Int) {}
        override fun performLocalNextWord(): Boolean = false
        override fun performLocalPrevWord(): Boolean = false
        override fun performLocalJumpNextUnrecorded(): Boolean = false
        override fun performLocalToggleShuffle() {}
        override fun performLocalSetShuffleEnabled(enabled: Boolean) {}
        override fun performLocalSetShufflingMode(modeName: String) {}
        override fun performLocalReshuffle() {}
        override fun performLocalSelectProject(projectId: Long) {}
        override fun performLocalSelectSpeaker(speakerId: Long) {}
        override fun performLocalCreateSpeaker(name: String, gender: String, age: Int, dialect: String) {}
        override fun performLocalToggleQualityFlag(wordId: Long) {}
        override fun performLocalUpdateSpeakerNote(wordId: Long, newNote: String) {}
        override fun resolveRecordedWavFile(projectId: Long, wordId: Long, speakerId: Long): File? = null
        override suspend fun ingestRemoteRecordedWav(
            projectId: Long,
            wordId: Long,
            speakerId: Long,
            tempWavFile: File
        ): String = "正常"
    }

    private fun acceptAndHandshake(server: ServerSocket, receiveBufferBytes: Int = 64 * 1024): Triple<Socket, DataInputStream, DataOutputStream> {
        val sock = server.accept()
        sock.receiveBufferSize = receiveBufferBytes
        val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
        val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
        val frameType = dis.readByte()
        assertEquals(0x01.toByte(), frameType)
        val len = dis.readInt()
        val buf = ByteArray(len)
        dis.readFully(buf)
        val acceptBytes = JSONObject().apply {
            put("type", "HELLO_ACCEPT")
            put("hostDeviceName", "TestPeer")
            put("hostRole", LinkRole.CONTROLLER.name)
            put("assignedRole", LinkRole.PROMPT_DISPLAY.name)
            put("udpAudioPort", 0)
        }.toString().toByteArray(Charsets.UTF_8)
        dos.writeByte(0x01)
        dos.writeInt(acceptBytes.size)
        dos.write(acceptBytes)
        dos.flush()
        return Triple(sock, dis, dos)
    }

    @Test
    fun disconnect_duringStalledBinaryTransfer_returnsImmediatelyAndAbortsWriter() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val peerAccepted = CountDownLatch(1)
        val releasePeer = CountDownLatch(1)
        var peerSocket: Socket? = null
        val serverThread = Thread {
            try {
                val (sock, _, _) = acceptAndHandshake(server, receiveBufferBytes = 16 * 1024)
                peerSocket = sock
                peerAccepted.countDown()
                // Intentionally stop reading until test completes so TCP send/recv buffers stay full.
                releasePeer.await(5, TimeUnit.SECONDS)
            } catch (_: Exception) {
            } finally {
                runCatching { peerSocket?.close() }
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }

        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = {},
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> },
            onPeerDisconnected = {},
            onRttUpdated = {}
        )
        val payload = createTempPayloadFile(32 * 1024 * 1024)
        try {
            val res = transport.connectToHost("127.0.0.1", server.localPort, "", "Client")
            assertTrue("Expected connectToHost to succeed", res.isSuccess)
            assertTrue("Peer should complete handshake", peerAccepted.await(3, TimeUnit.SECONDS))

            val sendJob = async(Dispatchers.IO) {
                transport.sendWavFileAsync(
                    JSONObject().put("purpose", "WORD_IMAGE_SYNC"),
                    payload
                )
            }
            // Wait long enough for streamBinaryTransfer to fill TCP buffers and block in DataOutputStream.write.
            Thread.sleep(250L)
            assertTrue("Expected binary transfer to be actively stalled on full TCP buffer", sendJob.isActive)

            val disconnectMs = measureNanoTime {
                transport.disconnect(notifyPeer = true)
            } / 1_000_000.0
            println("BENCHMARK_AFTER_STALLED_DISCONNECT_MS=$disconnectMs")
            assertTrue("disconnect() should return in < 100 ms even during stalled write, took ${disconnectMs}ms", disconnectMs < 100.0)

            // Closing activeSocket on cleanupExecutor must unblock DataOutputStream.write and abort the transfer.
            val sendResult = withTimeout(3000L) { sendJob.await() }
            assertFalse("Stalled binary transfer should fail cleanly after disconnect", sendResult)
        } finally {
            releasePeer.countDown()
            runCatching { peerSocket?.close() }
            runCatching { server.close() }
            serverThread.join(2000L)
            payload.delete()
            scope.cancel()
        }
    }

    @Test
    fun disconnect_whenWriteLockUncontended_deliversByeFrame() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val peerAccepted = CountDownLatch(1)
        val byeReceived = CountDownLatch(1)
        var peerSocket: Socket? = null
        val serverThread = Thread {
            try {
                val (sock, dis, _) = acceptAndHandshake(server)
                peerSocket = sock
                sock.soTimeout = 3000
                peerAccepted.countDown()
                while (true) {
                    val frameType = dis.readByte()
                    when (frameType) {
                        0x01.toByte() -> {
                            val len = dis.readInt()
                            val payload = ByteArray(len)
                            dis.readFully(payload)
                            val json = JSONObject(String(payload, Charsets.UTF_8))
                            if (json.optString("type") == "BYE") {
                                byeReceived.countDown()
                                break
                            }
                        }
                        0x04.toByte(), 0x05.toByte() -> dis.readLong()
                        else -> break
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { peerSocket?.close() }
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }

        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = {},
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> },
            onPeerDisconnected = {},
            onRttUpdated = {}
        )
        try {
            val res = transport.connectToHost("127.0.0.1", server.localPort, "", "Client")
            assertTrue("Expected connectToHost to succeed", res.isSuccess)
            assertTrue(peerAccepted.await(3, TimeUnit.SECONDS))

            transport.disconnect(notifyPeer = true)
            assertTrue("Peer should receive BYE frame when writeLock is uncontended", byeReceived.await(3, TimeUnit.SECONDS))
        } finally {
            runCatching { peerSocket?.close() }
            runCatching { server.close() }
            serverThread.join(2000L)
            scope.cancel()
        }
    }

    @Test
    fun launchHostingSession_immediateCancelOrDisconnect_leavesNoOpenServerSocketOrStaleState() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val coordinator = WirelessLinkCoordinator(ctx, stubBridge(), scope)
        try {
            var maxLaunchMs = 0.0
            var maxCancelMs = 0.0
            repeat(15) {
                val launchMs = measureNanoTime {
                    coordinator.launchHostingSession(
                        hostRole = LinkRole.CONTROLLER,
                        initialMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
                        preferredPort = 0
                    )
                } / 1_000_000.0
                if (launchMs > maxLaunchMs) maxLaunchMs = launchMs

                val cancelMs = measureNanoTime {
                    coordinator.cancelOrDisconnect(notifyPeer = false)
                } / 1_000_000.0
                if (cancelMs > maxCancelMs) maxCancelMs = cancelMs
            }
            println("BENCHMARK_AFTER_LAUNCH_HOST_MAX_MS=$maxLaunchMs")
            println("BENCHMARK_AFTER_CANCEL_HOST_MAX_MS=$maxCancelMs")
            assertTrue("launchHostingSession should return in < 100 ms, max was ${maxLaunchMs}ms", maxLaunchMs < 100.0)
            assertTrue("cancelOrDisconnect should return in < 100 ms, max was ${maxCancelMs}ms", maxCancelMs < 100.0)

            // Wait for any in-flight IO socket bind / cleanupExecutor work to finish.
            Thread.sleep(300L)

            assertFalse("isProjectHost must be false after cancel", coordinator.isProjectHost.value)
            assertFalse("isHostingWaiting must be false after cancel", coordinator.isHostingWaiting.value)
            assertEquals("hostingTcpPort must be 0 after cancel", 0, coordinator.hostingTcpPort.value)
            assertEquals("activeRole must be STANDALONE after cancel", LinkRole.STANDALONE, coordinator.activeRole.value)

            val transportField = WirelessLinkCoordinator::class.java.getDeclaredField("transport").apply { isAccessible = true }
            val transport = transportField.get(coordinator) as WirelessLinkTransport
            val serverSocketField = WirelessLinkTransport::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
            val leakedServerSocket = serverSocketField.get(transport) as? ServerSocket
            assertNull("No ServerSocket should remain open after immediate cancelOrDisconnect", leakedServerSocket)
            assertEquals("boundTcpPort must be 0 after cancel", 0, transport.boundTcpPort)
            assertEquals("boundUdpAudioPort must be 0 after cancel", 0, transport.boundUdpAudioPort)
        } finally {
            coordinator.release()
            scope.cancel()
        }
    }

    @Test
    fun launchHostingSession_setsWaitingImmediatelyAndBindsAsynchronously() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val coordinator = WirelessLinkCoordinator(ctx, stubBridge(), scope)
        try {
            val launchMs = measureNanoTime {
                coordinator.launchHostingSession(
                    hostRole = LinkRole.PROMPT_DISPLAY,
                    initialMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
                    preferredPort = 0
                )
            } / 1_000_000.0
            println("BENCHMARK_AFTER_NONBLOCKING_HOST_START_MS=$launchMs")
            assertTrue("launchHostingSession should be non-blocking (< 100 ms), took ${launchMs}ms", launchMs < 100.0)
            assertTrue("isProjectHost should be true immediately", coordinator.isProjectHost.value)
            assertTrue("isHostingWaiting should be true immediately", coordinator.isHostingWaiting.value)

            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline && coordinator.hostingTcpPort.value <= 0) {
                Thread.sleep(10L)
            }
            assertTrue("Expected hostingTcpPort > 0 after async bind", coordinator.hostingTcpPort.value > 0)
            assertEquals(LinkRole.PROMPT_DISPLAY, coordinator.activeRole.value)
        } finally {
            coordinator.cancelOrDisconnect(notifyPeer = false)
            coordinator.release()
            scope.cancel()
        }
    }
}
