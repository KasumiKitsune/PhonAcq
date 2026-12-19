package com.example.link

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioRecorder
import com.example.data.Project
import com.example.data.ProjectCountPair
import com.example.data.ShufflingMode
import com.example.data.Speaker
import com.example.data.Word
import com.example.viewmodel.buildSessionSnapshotFromState
import com.example.viewmodel.observeProjectHostState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SnapshotGatingAndWordDeltaTest {

    private fun testContext(): Context = ApplicationProvider.getApplicationContext()

    private class CountingWordList(
        private val backing: List<Word>
    ) : AbstractList<Word>() {
        val elementAccessCount = AtomicInteger(0)
        val iteratorCreateCount = AtomicInteger(0)

        override val size: Int get() = backing.size

        override fun get(index: Int): Word {
            elementAccessCount.incrementAndGet()
            return backing[index]
        }

        override fun iterator(): MutableIterator<Word> {
            iteratorCreateCount.incrementAndGet()
            val delegate = backing.iterator()
            return object : MutableIterator<Word> {
                override fun hasNext(): Boolean = delegate.hasNext()
                override fun next(): Word {
                    elementAccessCount.incrementAndGet()
                    return delegate.next()
                }
                override fun remove() = throw UnsupportedOperationException()
            }
        }
    }

    private fun sampleWords(count: Int, projectId: Long = 1L, recordedPrefix: Int = 0): List<Word> =
        List(count) { idx ->
            Word(
                id = (idx + 1).toLong(),
                projectId = projectId,
                text = "word_$idx",
                originalIndex = idx,
                isRecorded = idx < recordedPrefix,
                durationMs = if (idx < recordedPrefix) 850L else 0L,
                qualityStatus = if (idx < recordedPrefix) "正常" else null,
                remark = "r_$idx",
                groupName = "G${idx % 5}",
                speakerNote = if (idx % 10 == 0) "note_$idx" else ""
            )
        }

    private fun sampleRemoteWords(count: Int, recordedPrefix: Int = 0): List<RemoteWordItem> =
        List(count) { idx ->
            RemoteWordItem(
                seqPos = idx,
                wordId = (idx + 1).toLong(),
                text = "word_$idx",
                remark = "r_$idx",
                groupName = "G${idx % 5}",
                speakerNote = if (idx % 10 == 0) "note_$idx" else "",
                isRecorded = idx < recordedPrefix,
                qualityStatus = if (idx < recordedPrefix) "正常" else null,
                durationMs = if (idx < recordedPrefix) 850L else 0L,
                originalIndex = idx
            )
        }

    private class RecordingStubBridge(
        var snapshotProvider: (includeWordList: Boolean, overrideIsRecording: Boolean?) -> RemoteSessionSnapshot
    ) : WirelessLinkHostBridge {
        override val sharedRecorder = AudioRecorder()
        val includeWordListCalls = CopyOnWriteArrayList<Boolean>()

        override fun buildCurrentSessionSnapshot(
            activeMicOwner: ActiveMicOwner,
            policy: PromptDisplayPolicy,
            overrideIsRecording: Boolean?,
            sessionCode: String,
            latestCoaching: PromptCoachingFeedback?,
            includeWordList: Boolean
        ): RemoteSessionSnapshot {
            includeWordListCalls.add(includeWordList)
            return snapshotProvider(includeWordList, overrideIsRecording)
        }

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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun standaloneObserver_performsZeroWordIterationsDuringNavigation() = runTest(UnconfinedTestDispatcher()) {
        val activeRole = MutableStateFlow(LinkRole.STANDALONE)
        val isProjectHost = MutableStateFlow(false)
        val proj = Project(id = 1L, name = "LargeList")
        val spk = Speaker(id = 10L, name = "S1", gender = "F", age = 30, dialect = "Wu")
        val countedWords = CountingWordList(sampleWords(2000))

        val currentProject = MutableStateFlow<Project?>(proj)
        val currentSpeaker = MutableStateFlow<Speaker?>(spk)
        val allProjects = MutableStateFlow(listOf(proj))
        val allSpeakers = MutableStateFlow(listOf(spk))
        val isShuffleEnabled = MutableStateFlow(false)
        val shufflingMode = MutableStateFlow(ShufflingMode.RANDOM_ALL)
        val currentWords = MutableStateFlow<List<Word>>(countedWords)
        val wordSequence = MutableStateFlow((0 until 2000).toList())
        val currentSeqIndex = MutableStateFlow(0)

        val notifications = mutableListOf<Boolean>()
        val job = launch {
            observeProjectHostState(
                activeRole = activeRole,
                isProjectHost = isProjectHost,
                currentProject = currentProject,
                currentSpeaker = currentSpeaker,
                allProjects = allProjects,
                allSpeakers = allSpeakers,
                isShuffleEnabled = isShuffleEnabled,
                shufflingMode = shufflingMode,
                currentWords = currentWords,
                wordSequence = wordSequence,
                currentSeqIndex = currentSeqIndex,
                onNotifyHostStateChanged = { includeWords -> notifications.add(includeWords) }
            )
        }

        // Step through 50 words in STANDALONE mode
        for (i in 1..50) {
            currentSeqIndex.value = i
        }
        assertEquals("Standalone mode must not iterate over _currentWords", 0, countedWords.elementAccessCount.get())
        assertEquals("Standalone mode must not create iterators over _currentWords", 0, countedWords.iteratorCreateCount.get())
        assertTrue("Standalone mode must not notify host state", notifications.isEmpty())

        // Even if role is PROMPT_DISPLAY but isProjectHost is false, still zero iterations
        activeRole.value = LinkRole.PROMPT_DISPLAY
        isProjectHost.value = false
        for (i in 51..70) {
            currentSeqIndex.value = i
        }
        assertEquals("Non-host peer must not iterate over _currentWords", 0, countedWords.elementAccessCount.get())
        assertTrue("Non-host peer must not notify host state", notifications.isEmpty())

        // Becoming active Project Host hashes once on activation, then cursor stepping does not re-hash words
        activeRole.value = LinkRole.CONTROLLER
        isProjectHost.value = true
        assertEquals(1, notifications.size)
        assertTrue(notifications[0])
        val accessesAfterHostActivation = countedWords.elementAccessCount.get()
        assertEquals(2000, accessesAfterHostActivation)

        currentSeqIndex.value = 71
        currentSeqIndex.value = 72
        assertEquals(3, notifications.size)
        assertFalse(notifications[1])
        assertFalse(notifications[2])
        assertEquals(
            "Cursor navigation as active host should not re-iterate _currentWords",
            accessesAfterHostActivation,
            countedWords.elementAccessCount.get()
        )

        job.cancel()
    }

    @Test
    fun buildSessionSnapshotFromState_includeWordListFalseSkipsWordAllocationAndMatchesCounts() {
        val proj = Project(id = 7L, name = "BenchProject")
        val spk = Speaker(id = 3L, name = "SpeakerA", gender = "M", age = 40, dialect = "Yue")
        val words = sampleWords(2000, projectId = 7L, recordedPrefix = 345) +
            sampleWords(25, projectId = 99L, recordedPrefix = 10)
        val seq = (1999 downTo 0).toList()

        val fullWithSeq = buildSessionSnapshotFromState(
            proj = proj,
            spk = spk,
            countsMap = mapOf(7L to ProjectCountPair(2000, 345)),
            allProjects = listOf(proj),
            allSpeakers = listOf(spk),
            currentWords = words,
            wordSequence = seq,
            currentSeqIndex = 123,
            isRecording = false,
            isShuffleEnabled = true,
            shufflingModeName = ShufflingMode.RANDOM_ALL.name,
            activeMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
            carrierSentenceEnabled = false,
            carrierSentenceTemplate = "",
            quickToneSymbols = emptyList(),
            quickIpaInitials = emptyList(),
            quickIpaFinals = emptyList(),
            quickFieldTags = emptyList(),
            policy = PromptDisplayPolicy(),
            sessionCode = "S1",
            latestCoaching = null,
            includeWordList = true
        )

        val headerWithSeq = buildSessionSnapshotFromState(
            proj = proj,
            spk = spk,
            countsMap = mapOf(7L to ProjectCountPair(2000, 345)),
            allProjects = listOf(proj),
            allSpeakers = listOf(spk),
            currentWords = words,
            wordSequence = seq,
            currentSeqIndex = 123,
            isRecording = false,
            isShuffleEnabled = true,
            shufflingModeName = ShufflingMode.RANDOM_ALL.name,
            activeMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
            carrierSentenceEnabled = false,
            carrierSentenceTemplate = "",
            quickToneSymbols = emptyList(),
            quickIpaInitials = emptyList(),
            quickIpaFinals = emptyList(),
            quickFieldTags = emptyList(),
            policy = PromptDisplayPolicy(),
            sessionCode = "S1",
            latestCoaching = null,
            includeWordList = false
        )

        assertEquals(2000, fullWithSeq.words.size)
        assertTrue("includeWordList=false must return empty words list", headerWithSeq.words.isEmpty())
        assertEquals(fullWithSeq.totalWords, headerWithSeq.totalWords)
        assertEquals(fullWithSeq.recordedCount, headerWithSeq.recordedCount)
        assertEquals(fullWithSeq.currentSeqPos, headerWithSeq.currentSeqPos)

        // Also check empty wordSequence branch + out-of-bounds currentSeqIndex clamping
        val fullNoSeq = buildSessionSnapshotFromState(
            proj = proj,
            spk = spk,
            countsMap = mapOf(7L to ProjectCountPair(2000, 345)),
            allProjects = listOf(proj),
            allSpeakers = listOf(spk),
            currentWords = words,
            wordSequence = emptyList(),
            currentSeqIndex = 5000,
            isRecording = true,
            isShuffleEnabled = false,
            shufflingModeName = ShufflingMode.STANDARD.name,
            activeMicOwner = ActiveMicOwner.CONTROLLER_MIC,
            carrierSentenceEnabled = false,
            carrierSentenceTemplate = "",
            quickToneSymbols = emptyList(),
            quickIpaInitials = emptyList(),
            quickIpaFinals = emptyList(),
            quickFieldTags = emptyList(),
            policy = PromptDisplayPolicy(),
            sessionCode = "S1",
            latestCoaching = null,
            includeWordList = true
        )
        val headerNoSeq = buildSessionSnapshotFromState(
            proj = proj,
            spk = spk,
            countsMap = mapOf(7L to ProjectCountPair(2000, 345)),
            allProjects = listOf(proj),
            allSpeakers = listOf(spk),
            currentWords = words,
            wordSequence = emptyList(),
            currentSeqIndex = 5000,
            isRecording = true,
            isShuffleEnabled = false,
            shufflingModeName = ShufflingMode.STANDARD.name,
            activeMicOwner = ActiveMicOwner.CONTROLLER_MIC,
            carrierSentenceEnabled = false,
            carrierSentenceTemplate = "",
            quickToneSymbols = emptyList(),
            quickIpaInitials = emptyList(),
            quickIpaFinals = emptyList(),
            quickFieldTags = emptyList(),
            policy = PromptDisplayPolicy(),
            sessionCode = "S1",
            latestCoaching = null,
            includeWordList = false
        )
        assertTrue(headerNoSeq.words.isEmpty())
        assertEquals(2000, headerNoSeq.totalWords)
        assertEquals(345, headerNoSeq.recordedCount)
        assertEquals(1999, headerNoSeq.currentSeqPos)
        assertEquals(fullNoSeq.totalWords, headerNoSeq.totalWords)
        assertEquals(fullNoSeq.recordedCount, headerNoSeq.recordedCount)
        assertEquals(fullNoSeq.currentSeqPos, headerNoSeq.currentSeqPos)
    }

    @Test
    fun broadcastHeaderOnly_forwardsIncludeWordListFalseAndRetainsCachedWords() {
        val ctx = testContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val initialWords = sampleRemoteWords(50, recordedPrefix = 5)
        val initialSnap = RemoteSessionSnapshot(
            hasSnapshotArrived = true,
            projectId = 1L,
            projectName = "P1",
            speakerId = 2L,
            speakerName = "S2",
            currentSeqPos = 5,
            totalWords = 50,
            recordedCount = 5,
            isRecording = false,
            words = initialWords
        )

        val stubBridge = RecordingStubBridge { includeWordList, overrideRec ->
            RemoteSessionSnapshot(
                hasSnapshotArrived = true,
                projectId = 1L,
                projectName = "P1",
                speakerId = 2L,
                speakerName = "S2",
                currentSeqPos = 6,
                totalWords = 50,
                recordedCount = 5,
                isRecording = overrideRec ?: true,
                words = if (includeWordList) initialWords else emptyList()
            )
        }

        val sent = mutableListOf<JSONObject>()
        val coordinator = WirelessLinkCoordinator(ctx, stubBridge, scope)
        try {
            coordinator.testJsonSender = { sent.add(it) }
            coordinator.setHostConnectionStateForTest(
                isHost = true,
                isConnected = true,
                initialSnapshot = initialSnap
            )

            coordinator.broadcastSnapshotFromProjectHost(includeWordList = false, overrideIsRecording = true)

            assertEquals(listOf(false), stubBridge.includeWordListCalls.toList())
            assertEquals("Host _sessionSnapshot must retain prev.words", 50, coordinator.sessionSnapshot.value.words.size)
            assertEquals(6, coordinator.sessionSnapshot.value.currentSeqPos)
            assertTrue(coordinator.sessionSnapshot.value.isRecording)

            assertEquals(1, sent.size)
            assertEquals("SESSION_SNAPSHOT", sent[0].getString("type"))
            val snapJson = sent[0].getJSONObject("snapshot")
            assertFalse(snapJson.getBoolean("hasWordList"))
            assertFalse("Header-only snapshot must omit words array", snapJson.has("words"))
        } finally {
            coordinator.release()
            scope.cancel()
        }
    }

    @Test
    fun completedRecording_sendsWordDeltaPlusHeaderOnlySnapshotAndSyncsPeer() {
        val ctx = testContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val wordsBefore = sampleRemoteWords(100, recordedPrefix = 10)
        val wordsAfter = wordsBefore.mapIndexed { idx, w ->
            if (idx == 10) w.copy(isRecorded = true, durationMs = 920L, qualityStatus = "正常") else w
        }
        val prevSnap = RemoteSessionSnapshot(
            hasSnapshotArrived = true,
            projectId = 1L,
            projectName = "P1",
            speakerId = 2L,
            speakerName = "S2",
            currentSeqPos = 10,
            totalWords = 100,
            recordedCount = 10,
            isRecording = true,
            availableProjects = listOf(RemoteProjectSummary(1L, "P1", 100, 10)),
            words = wordsBefore,
            latestCoaching = null
        )
        val coaching = PromptCoachingFeedback(
            wordId = 11L,
            seqPos = 10,
            qualityStatus = "正常",
            speakerHint = "清晰自然",
            controllerHint = "通过",
            timestampMs = 123456L
        )
        val nextSnap = prevSnap.copy(
            currentSeqPos = 11,
            recordedCount = 11,
            isRecording = false,
            availableProjects = listOf(RemoteProjectSummary(1L, "P1", 100, 11)),
            words = wordsAfter,
            latestCoaching = coaching
        )

        val stubBridge = RecordingStubBridge { includeWordList, _ ->
            if (includeWordList) nextSnap else nextSnap.copy(words = emptyList())
        }

        val sent = mutableListOf<JSONObject>()
        val host = WirelessLinkCoordinator(ctx, stubBridge, scope)
        val peer = WirelessLinkCoordinator(ctx, stubBridge, scope)
        try {
            host.testJsonSender = { sent.add(it) }
            host.setHostConnectionStateForTest(isHost = true, isConnected = true, initialSnapshot = prevSnap)
            peer.setHostConnectionStateForTest(isHost = false, isConnected = true, initialSnapshot = prevSnap)

            host.broadcastSnapshotFromProjectHost(includeWordList = true, overrideIsRecording = false)

            assertEquals("Expected WORD_DELTA_UPDATE + header-only SESSION_SNAPSHOT", 2, sent.size)
            assertEquals("WORD_DELTA_UPDATE", sent[0].getString("type"))
            assertEquals(11L, sent[0].getLong("wordId"))
            assertTrue(sent[0].getBoolean("isRecorded"))
            assertEquals(920L, sent[0].getLong("durationMs"))
            assertEquals("正常", sent[0].getString("qualityStatus"))
            assertEquals(11, sent[0].getInt("recordedCount"))

            assertEquals("SESSION_SNAPSHOT", sent[1].getString("type"))
            val headerJson = sent[1].getJSONObject("snapshot")
            assertFalse("Second message must be header-only", headerJson.getBoolean("hasWordList"))
            assertFalse("Header-only message must not include words array", headerJson.has("words"))
            assertFalse(headerJson.getBoolean("isRecording"))
            assertEquals(11, headerJson.getInt("currentSeqPos"))

            // Apply both messages to the peer and verify peer state matches host state
            sent.forEach { peer.handleIncomingJsonForTest(it) }
            val peerSnap = peer.sessionSnapshot.value
            assertEquals(100, peerSnap.words.size)
            assertTrue(peerSnap.words[10].isRecorded)
            assertEquals(920L, peerSnap.words[10].durationMs)
            assertEquals("正常", peerSnap.words[10].qualityStatus)
            assertEquals(11, peerSnap.recordedCount)
            assertEquals(11, peerSnap.currentSeqPos)
            assertFalse(peerSnap.isRecording)
            assertEquals(11, peerSnap.availableProjects.first().recordedCount)
            assertNotNull(peerSnap.latestCoaching)
            assertEquals("正常", peerSnap.latestCoaching?.qualityStatus)
        } finally {
            host.release()
            peer.release()
            scope.cancel()
        }
    }

    @Test
    fun identicalAndSingleWordWithoutHeaderChange_avoidRedundantMessages() {
        val ctx = testContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val baseWords = sampleRemoteWords(20, recordedPrefix = 2)
        val baseSnap = RemoteSessionSnapshot(
            hasSnapshotArrived = true,
            projectId = 1L,
            projectName = "P1",
            speakerId = 2L,
            speakerName = "S2",
            currentSeqPos = 2,
            totalWords = 20,
            recordedCount = 2,
            isRecording = false,
            words = baseWords
        )

        var currentSnap = baseSnap
        val stubBridge = RecordingStubBridge { _, _ -> currentSnap }
        val sent = mutableListOf<JSONObject>()
        val host = WirelessLinkCoordinator(ctx, stubBridge, scope)
        try {
            host.testJsonSender = { sent.add(it) }
            host.setHostConnectionStateForTest(isHost = true, isConnected = true, initialSnapshot = baseSnap)

            // 1. Identical words + identical header => sends nothing
            host.broadcastSnapshotFromProjectHost(includeWordList = true)
            assertTrue("Identical snapshot should send zero messages", sent.isEmpty())

            // 2. Identical words + header metadata changed => sends header-only SESSION_SNAPSHOT
            currentSnap = baseSnap.copy(currentSeqPos = 3, isRecording = true)
            host.broadcastSnapshotFromProjectHost(includeWordList = true)
            assertEquals(1, sent.size)
            assertEquals("SESSION_SNAPSHOT", sent[0].getString("type"))
            assertFalse(sent[0].getJSONObject("snapshot").getBoolean("hasWordList"))
            assertFalse(sent[0].getJSONObject("snapshot").has("words"))
            sent.clear()

            // 3. Single word note edit + no header change => sends only WORD_DELTA_UPDATE
            val noteEditedWords = baseWords.mapIndexed { idx, w ->
                if (idx == 3) w.copy(speakerNote = "aspirated") else w
            }
            currentSnap = currentSnap.copy(words = noteEditedWords)
            host.broadcastSnapshotFromProjectHost(includeWordList = true)
            assertEquals(1, sent.size)
            assertEquals("WORD_DELTA_UPDATE", sent[0].getString("type"))
            assertEquals("aspirated", sent[0].getString("speakerNote"))
            sent.clear()

            // 4. forceFullSnapshot = true => sends full SESSION_SNAPSHOT with hasWordList = true
            host.broadcastSnapshotFromProjectHost(includeWordList = true, forceFullSnapshot = true)
            assertEquals(1, sent.size)
            assertEquals("SESSION_SNAPSHOT", sent[0].getString("type"))
            assertTrue(sent[0].getJSONObject("snapshot").getBoolean("hasWordList"))
            assertEquals(20, sent[0].getJSONObject("snapshot").getJSONArray("words").length())
        } finally {
            host.release()
            scope.cancel()
        }
    }

    @Test
    fun structuralChanges_stillSendFullSnapshotWithWordList() {
        val ctx = testContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val baseWords = sampleRemoteWords(10, recordedPrefix = 1)
        val baseSnap = RemoteSessionSnapshot(
            hasSnapshotArrived = true,
            projectId = 1L,
            projectName = "P1",
            speakerId = 2L,
            speakerName = "S2",
            currentSeqPos = 1,
            totalWords = 10,
            recordedCount = 1,
            isShuffleEnabled = false,
            shufflingMode = "RANDOM_ALL",
            words = baseWords
        )

        val stubBridge = RecordingStubBridge { _, _ -> baseSnap }
        val coordinator = WirelessLinkCoordinator(ctx, stubBridge, scope)
        try {
            // Project switch
            assertTrue(
                coordinator.classifyWordListDiff(baseSnap, baseSnap.copy(projectId = 2L))
                    is WirelessLinkCoordinator.SnapshotWordDiff.RequiresFullSnapshot
            )
            // Speaker switch
            assertTrue(
                coordinator.classifyWordListDiff(baseSnap, baseSnap.copy(speakerId = 3L))
                    is WirelessLinkCoordinator.SnapshotWordDiff.RequiresFullSnapshot
            )
            // Shuffle toggle
            assertTrue(
                coordinator.classifyWordListDiff(baseSnap, baseSnap.copy(isShuffleEnabled = true))
                    is WirelessLinkCoordinator.SnapshotWordDiff.RequiresFullSnapshot
            )
            // Word count change
            assertTrue(
                coordinator.classifyWordListDiff(baseSnap, baseSnap.copy(words = baseWords.dropLast(1)))
                    is WirelessLinkCoordinator.SnapshotWordDiff.RequiresFullSnapshot
            )
            // Multi-word edit
            val twoEdited = baseWords.mapIndexed { idx, w ->
                if (idx == 1 || idx == 2) w.copy(isRecorded = true) else w
            }
            assertTrue(
                coordinator.classifyWordListDiff(baseSnap, baseSnap.copy(words = twoEdited))
                    is WirelessLinkCoordinator.SnapshotWordDiff.RequiresFullSnapshot
            )
        } finally {
            coordinator.release()
            scope.cancel()
        }
    }

    @Test
    fun benchmark2000Words_headerOnlyAndSingleWordDeltaReduceCpuAndPayloadBytes() {
        val proj = Project(id = 1L, name = "FieldCorpus2000")
        val spk = Speaker(id = 1L, name = "ConsultantA", gender = "F", age = 52, dialect = "Min")
        val words2000 = sampleWords(2000, projectId = 1L, recordedPrefix = 500)
        val seq = (0 until 2000).toList()
        val countsMap = mapOf(1L to ProjectCountPair(2000, 500))

        val prevFullSnap = buildSessionSnapshotFromState(
            proj = proj,
            spk = spk,
            countsMap = countsMap,
            allProjects = listOf(proj),
            allSpeakers = listOf(spk),
            currentWords = words2000,
            wordSequence = seq,
            currentSeqIndex = 500,
            isRecording = true,
            isShuffleEnabled = false,
            shufflingModeName = ShufflingMode.STANDARD.name,
            activeMicOwner = ActiveMicOwner.PROMPT_DISPLAY_MIC,
            carrierSentenceEnabled = false,
            carrierSentenceTemplate = "",
            quickToneSymbols = emptyList(),
            quickIpaInitials = emptyList(),
            quickIpaFinals = emptyList(),
            quickFieldTags = emptyList(),
            policy = PromptDisplayPolicy(),
            sessionCode = "BENCH",
            latestCoaching = null,
            includeWordList = true
        )

        val updatedWords2000 = words2000.mapIndexed { idx, w ->
            if (idx == 500) w.copy(isRecorded = true, durationMs = 880L, qualityStatus = "正常") else w
        }
        val nextFullSnap = prevFullSnap.copy(
            currentSeqPos = 501,
            recordedCount = 501,
            isRecording = false,
            availableProjects = listOf(RemoteProjectSummary(1L, "FieldCorpus2000", 2000, 501)),
            words = prevFullSnap.words.mapIndexed { idx, w ->
                if (idx == 500) w.copy(isRecorded = true, durationMs = 880L, qualityStatus = "正常") else w
            }
        )

        // Warmup
        repeat(5) {
            buildSessionSnapshotFromState(
                proj, spk, countsMap, listOf(proj), listOf(spk), updatedWords2000, seq, 501,
                false, false, ShufflingMode.STANDARD.name, ActiveMicOwner.PROMPT_DISPLAY_MIC,
                false, "", emptyList(), emptyList(), emptyList(), emptyList(),
                PromptDisplayPolicy(), "BENCH", null, includeWordList = true
            ).toJson(includeWordList = true).toString()
            buildSessionSnapshotFromState(
                proj, spk, countsMap, listOf(proj), listOf(spk), updatedWords2000, seq, 501,
                false, false, ShufflingMode.STANDARD.name, ActiveMicOwner.PROMPT_DISPLAY_MIC,
                false, "", emptyList(), emptyList(), emptyList(), emptyList(),
                PromptDisplayPolicy(), "BENCH", null, includeWordList = false
            ).toJson(includeWordList = false).toString()
        }

        val iterations = 25
        var fullBytesTotal = 0L
        val t0 = System.nanoTime()
        repeat(iterations) {
            val s = buildSessionSnapshotFromState(
                proj, spk, countsMap, listOf(proj), listOf(spk), updatedWords2000, seq, 501,
                false, false, ShufflingMode.STANDARD.name, ActiveMicOwner.PROMPT_DISPLAY_MIC,
                false, "", emptyList(), emptyList(), emptyList(), emptyList(),
                PromptDisplayPolicy(), "BENCH", null, includeWordList = true
            )
            fullBytesTotal += JSONObject().apply {
                put("type", "SESSION_SNAPSHOT")
                put("snapshot", s.toJson(includeWordList = true))
            }.toString().toByteArray().size
        }
        val fullElapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        val ctx = testContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val stubBridge = RecordingStubBridge { _, _ -> nextFullSnap }
        val coordinator = WirelessLinkCoordinator(ctx, stubBridge, scope)
        try {
            var deltaBytesTotal = 0L
            val t1 = System.nanoTime()
            repeat(iterations) {
                val diff = coordinator.classifyWordListDiff(prevFullSnap, nextFullSnap)
                assertTrue(diff is WirelessLinkCoordinator.SnapshotWordDiff.SingleWordDelta)
                val deltaJson = (diff as WirelessLinkCoordinator.SnapshotWordDiff.SingleWordDelta).delta.toJson()
                val headerSnap = buildSessionSnapshotFromState(
                    proj, spk, countsMap, listOf(proj), listOf(spk), updatedWords2000, seq, 501,
                    false, false, ShufflingMode.STANDARD.name, ActiveMicOwner.PROMPT_DISPLAY_MIC,
                    false, "", emptyList(), emptyList(), emptyList(), emptyList(),
                    PromptDisplayPolicy(), "BENCH", null, includeWordList = false
                )
                val headerJson = JSONObject().apply {
                    put("type", "SESSION_SNAPSHOT")
                    put("snapshot", headerSnap.toJson(includeWordList = false))
                }
                deltaBytesTotal += deltaJson.toString().toByteArray().size + headerJson.toString().toByteArray().size
            }
            val deltaElapsedMs = (System.nanoTime() - t1) / 1_000_000.0

            val avgFullBytes = fullBytesTotal / iterations
            val avgDeltaBytes = deltaBytesTotal / iterations
            println(
                "BENCHMARK_2000_WORDS: full_avg_ms=${"%.2f".format(fullElapsedMs / iterations)}, " +
                    "delta_plus_header_avg_ms=${"%.2f".format(deltaElapsedMs / iterations)}, " +
                    "full_bytes=$avgFullBytes, delta_plus_header_bytes=$avgDeltaBytes"
            )

            assertTrue(
                "Delta + header payload ($avgDeltaBytes B) must be dramatically smaller than full snapshot ($avgFullBytes B)",
                avgDeltaBytes * 20 < avgFullBytes
            )
            assertTrue(
                "Delta + header CPU time ($deltaElapsedMs ms) must be faster than full snapshot ($fullElapsedMs ms)",
                deltaElapsedMs < fullElapsedMs
            )
        } finally {
            coordinator.release()
            scope.cancel()
        }
    }
}
