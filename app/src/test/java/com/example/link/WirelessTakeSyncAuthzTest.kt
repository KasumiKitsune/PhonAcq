package com.example.link

import android.app.Application
import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.Project
import com.example.data.ProjectRepository
import com.example.data.Speaker
import com.example.data.Word
import com.example.viewmodel.RecordingViewModel
import com.example.viewmodel.createWirelessHostBridge
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WirelessTakeSyncAuthzTest {

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var repo: ProjectRepository
    private lateinit var vm: RecordingViewModel

    private var project1Id: Long = 0L
    private var project2Id: Long = 0L
    private var p1Word1Id: Long = 0L
    private var p1Word2Id: Long = 0L
    private var p2Word1Id: Long = 0L
    private var speaker1Id: Long = 0L

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("app_settings", Context.MODE_PRIVATE).edit().clear().commit()
        cleanProjectDirs()

        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = ProjectRepository(db)

        speaker1Id = db.speakerDao().insertSpeaker(
            Speaker(name = "SpeakerA", gender = "女", age = 28, dialect = "北京")
        )
        project1Id = db.projectDao().insertProject(
            Project(name = "SharedProject1", description = "shared")
        )
        project2Id = db.projectDao().insertProject(
            Project(name = "UnsharedProject2", description = "private")
        )
        p1Word1Id = db.wordDao().insertWord(
            Word(projectId = project1Id, text = "巴", remark = "pa55", groupName = "G1", originalIndex = 0)
        )
        p1Word2Id = db.wordDao().insertWord(
            Word(projectId = project1Id, text = "坡", remark = "pho55", groupName = "G1", originalIndex = 1)
        )
        p2Word1Id = db.wordDao().insertWord(
            Word(projectId = project2Id, text = "私密词", remark = "secret", groupName = "G2", originalIndex = 0)
        )

        vm = RecordingViewModel(app, repo)
        val p1 = db.projectDao().getProjectById(project1Id)!!
        val s1 = db.speakerDao().getSpeakerById(speaker1Id)!!
        vm.selectProjectAndSpeaker(p1, s1)
        waitUntil(timeoutMs = 5_000L) {
            Shadows.shadowOf(app.mainLooper).idle()
            vm.currentProject.value?.id == project1Id &&
                vm.currentSpeaker.value?.id == speaker1Id &&
                vm.currentWords.value.size == 2
        }
    }

    @After
    fun tearDown() {
        runCatching { vm.wirelessLink.release() }
        runCatching { vm.viewModelScope.cancel() }
        runCatching { db.close() }
        cleanProjectDirs()
    }

    private fun cleanProjectDirs() {
        val extDir = app.getExternalFilesDir(null) ?: return
        extDir.listFiles { f -> f.isDirectory && f.name.startsWith("project_") }?.forEach {
            it.deleteRecursively()
        }
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25L)
        }
        assertTrue("Condition did not become true within ${timeoutMs}ms", predicate())
    }

    private fun buildValidWavBytes(sampleRate: Int = 44100, durationMs: Int = 350): ByteArray {
        val numSamples = (sampleRate * durationMs) / 1000
        val dataSize = numSamples * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val sample = (sin(2.0 * PI * 180.0 * t) * 8000.0).toInt().coerceIn(-32767, 32767).toShort()
            buf.putShort(sample)
        }
        return buf.array()
    }

    private class RawTcpPeer(port: Int, pin: String) : AutoCloseable {
        val socket = Socket(InetAddress.getByName("127.0.0.1"), port).apply {
            tcpNoDelay = true
            soTimeout = 1_500
        }
        val dis = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val assignedRole: String

        init {
            val hello = JSONObject().apply {
                put("type", "HELLO_AUTH")
                put("pin", pin)
                put("deviceName", "TestPeer")
                put("udpAudioPort", 0)
            }
            sendJson(hello)
            val accept = readNextJson()
            assertEquals("HELLO_ACCEPT", accept?.optString("type"))
            assignedRole = accept?.optString("assignedRole") ?: ""
        }

        fun sendJson(obj: JSONObject) {
            val bytes = obj.toString().toByteArray(Charsets.UTF_8)
            dos.writeByte(0x01)
            dos.writeInt(bytes.size)
            dos.write(bytes)
            dos.flush()
        }

        fun sendRecordedTakeSync(
            projectId: Long,
            wordId: Long,
            speakerId: Long,
            localFileName: String,
            wavBytes: ByteArray,
            recordedByPromptSelfControl: Boolean = false
        ) {
            val crc = CRC32().apply { update(wavBytes) }
            val meta = JSONObject().apply {
                put("purpose", "RECORDED_TAKE_SYNC")
                put("projectId", projectId)
                put("wordId", wordId)
                put("speakerId", speakerId)
                put("localFileName", localFileName)
                put("recordedByPromptSelfControl", recordedByPromptSelfControl)
                put("crc32", crc.value)
            }
            val metaBytes = meta.toString().toByteArray(Charsets.UTF_8)
            dos.writeByte(0x02) // FRAME_WAV
            dos.writeInt(metaBytes.size)
            dos.write(metaBytes)
            dos.writeInt(wavBytes.size)
            dos.write(wavBytes)
            dos.flush()
        }

        fun readNextJson(timeoutMs: Int = 1_500): JSONObject? {
            socket.soTimeout = timeoutMs
            try {
                while (true) {
                    val frameType = dis.readByte().toInt()
                    when (frameType) {
                        0x01 -> {
                            val len = dis.readInt()
                            val bytes = ByteArray(len)
                            dis.readFully(bytes)
                            return JSONObject(String(bytes, Charsets.UTF_8))
                        }
                        0x03, 0x04 -> {
                            dis.readLong() // PING/PONG
                        }
                        else -> return null
                    }
                }
            } catch (_: SocketTimeoutException) {
                return null
            }
        }

        fun waitForWavSyncAck(localFileName: String, timeoutMs: Long = 1_200L): JSONObject? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(100)
                val msg = readNextJson(timeoutMs = remaining) ?: return null
                if (msg.optString("type") == "WAV_SYNC_ACK" &&
                    msg.optString("localFileName") == localFileName
                ) {
                    return msg
                }
            }
            return null
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    @Test
    fun `prompt display peer with CONTROLLER_MIC cannot inject take into unshared project or active project`() = runBlocking {
        val coordinator = vm.wirelessLink
        coordinator.updatePromptPolicy {
            it.copy(allowPromptStartStopRecord = false)
        }
        val port = coordinator.startHostingSession(
            hostRole = LinkRole.CONTROLLER,
            initialMicOwner = ActiveMicOwner.CONTROLLER_MIC,
            preferredPort = 0
        )
        assertTrue("Host must bind a valid TCP port", port > 0)

        val wavBytes = buildValidWavBytes()
        RawTcpPeer(port = port, pin = coordinator.pairingPin.value).use { peer ->
            assertEquals("PROMPT_DISPLAY", peer.assignedRole)
            waitUntil { coordinator.isConnected.value }

            // 1. Cross-project attack targeting unshared project 2
            peer.sendRecordedTakeSync(
                projectId = project2Id,
                wordId = p2Word1Id,
                speakerId = speaker1Id,
                localFileName = "inert_canary_p2.wav",
                wavBytes = wavBytes
            )
            val ackP2 = peer.waitForWavSyncAck("inert_canary_p2.wav", timeoutMs = 800L)
            assertNull("Host must NOT send WAV_SYNC_ACK for unauthorized cross-project upload", ackP2)

            // 2. Unauthorized upload targeting active project 1 while CONTROLLER owns mic
            peer.sendRecordedTakeSync(
                projectId = project1Id,
                wordId = p1Word1Id,
                speakerId = speaker1Id,
                localFileName = "inert_canary_p1.wav",
                wavBytes = wavBytes
            )
            val ackP1 = peer.waitForWavSyncAck("inert_canary_p1.wav", timeoutMs = 800L)
            assertNull("Host must NOT send WAV_SYNC_ACK when peer does not own active mic", ackP1)
        }

        val proj2Dir = File(app.getExternalFilesDir(null), "project_$project2Id")
        assertFalse("project_2 directory must not contain any WAV files", proj2Dir.listFiles()?.isNotEmpty() == true)
        val proj1Dir = File(app.getExternalFilesDir(null), "project_$project1Id")
        assertFalse("project_1 directory must not contain any WAV files", proj1Dir.listFiles()?.isNotEmpty() == true)
        assertNull(repo.getSpeakerRecording(p2Word1Id, speaker1Id))
        assertNull(repo.getSpeakerRecording(p1Word1Id, speaker1Id))
    }

    @Test
    fun `prompt display peer owning mic still cannot write to unshared project or claim disallowed self-control`() = runBlocking {
        val coordinator = vm.wirelessLink
        coordinator.updatePromptPolicy {
            it.copy(allowPromptStartStopRecord = false)
        }
        val port = coordinator.startHostingSession(
            hostRole = LinkRole.CONTROLLER,
            initialMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
            preferredPort = 0
        )
        assertTrue(port > 0)

        val wavBytes = buildValidWavBytes()
        RawTcpPeer(port = port, pin = coordinator.pairingPin.value).use { peer ->
            assertEquals("PROMPT_DISPLAY", peer.assignedRole)
            waitUntil { coordinator.isConnected.value }

            // Cross-project upload targeting unshared project 2
            peer.sendRecordedTakeSync(
                projectId = project2Id,
                wordId = p2Word1Id,
                speakerId = speaker1Id,
                localFileName = "cross_proj_attack.wav",
                wavBytes = wavBytes
            )
            assertNull(peer.waitForWavSyncAck("cross_proj_attack.wav", timeoutMs = 800L))

            // Active projectId with wordId belonging to project 2
            peer.sendRecordedTakeSync(
                projectId = project1Id,
                wordId = p2Word1Id,
                speakerId = speaker1Id,
                localFileName = "cross_word_attack.wav",
                wavBytes = wavBytes
            )
            assertNull(peer.waitForWavSyncAck("cross_word_attack.wav", timeoutMs = 800L))

            // Active project/word but claiming prompt self-control when allowPromptStartStopRecord=false
            peer.sendRecordedTakeSync(
                projectId = project1Id,
                wordId = p1Word1Id,
                speakerId = speaker1Id,
                localFileName = "forged_self_control.wav",
                wavBytes = wavBytes,
                recordedByPromptSelfControl = true
            )
            assertNull(peer.waitForWavSyncAck("forged_self_control.wav", timeoutMs = 800L))
        }

        val proj2Dir = File(app.getExternalFilesDir(null), "project_$project2Id")
        assertFalse(proj2Dir.listFiles()?.isNotEmpty() == true)
        assertNull(repo.getSpeakerRecording(p2Word1Id, speaker1Id))
        assertNull(repo.getSpeakerRecording(p1Word1Id, speaker1Id))
    }

    @Test
    fun `legitimate prompt display peer owning mic succeeds for current and queued word in active project`() = runBlocking {
        val coordinator = vm.wirelessLink
        coordinator.updatePromptPolicy {
            it.copy(allowPromptStartStopRecord = false)
        }
        val port = coordinator.startHostingSession(
            hostRole = LinkRole.CONTROLLER,
            initialMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
            preferredPort = 0
        )
        assertTrue(port > 0)

        val wavBytes = buildValidWavBytes()
        RawTcpPeer(port = port, pin = coordinator.pairingPin.value).use { peer ->
            assertEquals("PROMPT_DISPLAY", peer.assignedRole)
            waitUntil { coordinator.isConnected.value }

            // Upload for a non-current word (p1Word2Id) in the same active project (simulating queued sync flush)
            peer.sendRecordedTakeSync(
                projectId = project1Id,
                wordId = p1Word2Id,
                speakerId = speaker1Id,
                localFileName = "legit_queued_take.wav",
                wavBytes = wavBytes,
                recordedByPromptSelfControl = false
            )
            val ack = peer.waitForWavSyncAck("legit_queued_take.wav", timeoutMs = 3_000L)
            assertNotNull("Legitimate remote-mic take in active project must receive WAV_SYNC_ACK", ack)
        }

        val proj1Dir = File(app.getExternalFilesDir(null), "project_$project1Id")
        val savedWavs = proj1Dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty()
        assertTrue("Expected WAV file in project_1/", savedWavs.isNotEmpty())
        val dbRow = repo.getSpeakerRecording(p1Word2Id, speaker1Id)
        assertNotNull("Expected speaker_recordings row for legitimate take", dbRow)
    }

    @Test
    fun `ingestRemoteRecordedWav directly rejects inactive project, nonexistent word, and cross-project word`() = runBlocking {
        val bridge = vm.createWirelessHostBridge()
        val tempWav = File(app.cacheDir, "direct_bridge_test_${System.nanoTime()}.wav")
        FileOutputStream(tempWav).use { it.write(buildValidWavBytes()) }
        try {
            // 1. Inactive project (project 2)
            val resInactiveProj = bridge.ingestRemoteRecordedWav(project2Id, p2Word1Id, speaker1Id, tempWav)
            assertEquals("跨项目词条不匹配", resInactiveProj)
            assertFalse(File(app.getExternalFilesDir(null), "project_$project2Id").exists())
            assertNull(repo.getSpeakerRecording(p2Word1Id, speaker1Id))

            // 2. Nonexistent wordId in active project 1
            val resMissingWord = bridge.ingestRemoteRecordedWav(project1Id, 999_999L, speaker1Id, tempWav)
            assertEquals("跨项目词条不匹配", resMissingWord)
            assertNull(repo.getSpeakerRecording(999_999L, speaker1Id))

            // 3. Cross-project wordId (word from project 2 passed with active project1Id)
            val resCrossWord = bridge.ingestRemoteRecordedWav(project1Id, p2Word1Id, speaker1Id, tempWav)
            assertEquals("跨项目词条不匹配", resCrossWord)
            assertNull(repo.getSpeakerRecording(p2Word1Id, speaker1Id))

            // 4. Unknown speakerId
            val resUnknownSpeaker = bridge.ingestRemoteRecordedWav(project1Id, p1Word1Id, 888_888L, tempWav)
            assertEquals("跨项目词条不匹配", resUnknownSpeaker)
            assertNull(repo.getSpeakerRecording(p1Word1Id, 888_888L))
        } finally {
            tempWav.delete()
        }
    }
}
