package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.link.CapsuleWordEntry
import com.example.link.RemoteWordItem
import com.example.link.WirelessSessionArchiveManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WirelessManifestJournalTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        tempDir = File(ctx.cacheDir, "manifest_journal_tests_${System.nanoTime()}").apply { mkdirs() }
        WirelessSessionArchiveManager.archivesRootDir(ctx).deleteRecursively()
        WirelessSessionArchiveManager.clearStateCacheForTesting()
        WirelessSessionArchiveManager.resetMetricsForTesting()
    }

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        tempDir.deleteRecursively()
        WirelessSessionArchiveManager.archivesRootDir(ctx).deleteRecursively()
        WirelessSessionArchiveManager.clearStateCacheForTesting()
        WirelessSessionArchiveManager.resetMetricsForTesting()
    }

    private fun writePcmWav(file: File, samples: ShortArray, sampleRate: Int = 44100) {
        file.parentFile?.mkdirs()
        val dataSize = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        val pcmBytes = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (s in samples) putShort(s)
        }.array()

        FileOutputStream(file).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
        }
    }

    private fun createCleanSpeechWav(name: String): File {
        val sampleRate = 44100
        val rng = Random(42)
        val lead = ShortArray((sampleRate * 120) / 1000) { rng.nextInt(-30, 31).toShort() }
        val nVowel = (sampleRate * 280) / 1000
        val fade = ((sampleRate * 15) / 1000).coerceAtMost(nVowel / 4)
        val vowel = ShortArray(nVowel) { i ->
            val t = i.toDouble() / sampleRate
            val wave = 0.65 * sin(2.0 * PI * 165.0 * t) + 0.25 * sin(2.0 * PI * 330.0 * t)
            val env = when {
                i < fade -> i.toDouble() / fade
                i > nVowel - fade -> (nVowel - i).toDouble() / fade
                else -> 1.0
            }
            (wave * 8500.0 * env).toInt().coerceIn(-32767, 32767).toShort()
        }
        val trail = ShortArray((sampleRate * 120) / 1000) { rng.nextInt(-30, 31).toShort() }
        return File(tempDir, name).also { writePcmWav(it, lead + vowel + trail, sampleRate) }
    }

    private fun buildWordlist(count: Int): List<RemoteWordItem> = List(count) { i ->
        RemoteWordItem(
            seqPos = i,
            wordId = 10_000L + i,
            text = "词${i + 1}",
            remark = "调${(i % 4) + 1}",
            groupName = "组${(i / 50) + 1}",
            speakerNote = "",
            originalIndex = i
        )
    }

    @Test
    fun `regression - archiveTakeIntoCapsule appends journal instead of rewriting full manifest per take`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val wav = createCleanSpeechWav("reg_take.wav")
        val words = buildWordlist(50)

        var capsuleDir: File? = null
        for (i in 0 until 20) {
            val dest = WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "REG001",
                projectName = "回归测试字表",
                speakerName = "发音人甲",
                speakerGender = "女",
                speakerAge = 45,
                speakerDialect = "苏州",
                allSnapshotWords = words,
                seqPos = i,
                wordText = words[i].text,
                wordRemark = words[i].remark,
                wordGroup = words[i].groupName,
                speakerNote = "[note_$i]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )
            assertNotNull(dest)
            capsuleDir = dest!!.parentFile!!.parentFile!!
        }

        val dir = capsuleDir!!
        val manifestFile = File(dir, "session_manifest.json")
        val journalFile = File(dir, ".manifest.journal.jsonl")
        assertTrue("Base session_manifest.json should exist", manifestFile.exists())
        assertTrue("Append-only journal should exist for uncompacted takes", journalFile.exists())

        // Regression assertion: only 1 full manifest write at initialization, 19 journal appends
        assertEquals(
            "archiveTakeIntoCapsule must not rewrite full session_manifest.json on every take",
            1L,
            WirelessSessionArchiveManager.manifestFullWriteCount.get()
        )
        assertEquals(19L, WirelessSessionArchiveManager.journalAppendCount.get())

        // listCapsules reads accurate counts without forcing a full manifest rewrite
        val summaries = WirelessSessionArchiveManager.listCapsules(app)
        assertEquals(1, summaries.size)
        assertEquals(20, summaries[0].recordedTakeCount)
        assertEquals(50, summaries[0].totalWordsInSnapshot)
        assertEquals(
            "listCapsules must not force a full session_manifest.json rewrite",
            1L,
            WirelessSessionArchiveManager.manifestFullWriteCount.get()
        )
        assertTrue("Journal should remain uncompacted after listCapsules", journalFile.exists())

        // Verify totalBytes excludes internal journal file
        val expectedVisibleBytes = dir.walkTopDown()
            .filter { it.isFile && it.name != ".manifest.journal.jsonl" && it.name != ".xlsx.dirty" && !it.name.endsWith(".tmp") }
            .sumOf { it.length() }
        assertEquals(expectedVisibleBytes, summaries[0].totalBytes)

        // exportCapsuleToZip compacts journal into sorted version-1 session_manifest.json and excludes internal files
        val zipOut = ByteArrayOutputStream()
        val exportedCount = WirelessSessionArchiveManager.exportCapsuleToZip(dir, zipOut)
        assertEquals(22, exportedCount) // 20 wav + 1 xlsx + 1 session_manifest.json
        assertFalse("Journal must be removed after export compaction", journalFile.exists())
        assertEquals(2L, WirelessSessionArchiveManager.manifestFullWriteCount.get())

        val zipEntries = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipOut.toByteArray())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                zipEntries.add(entry.name)
                entry = zis.nextEntry
            }
        }
        assertTrue(zipEntries.any { it.endsWith("/session_manifest.json") })
        assertTrue(zipEntries.any { it.endsWith(".xlsx") })
        assertEquals(20, zipEntries.count { it.endsWith(".wav") })
        assertTrue("ZIP must contain zero .manifest.journal.jsonl entries", zipEntries.none { it.contains(".manifest.journal.jsonl") })
        assertTrue("ZIP must contain zero .tmp entries", zipEntries.none { it.endsWith(".tmp") })

        // Verify compacted manifest schema and seqPos sort order
        val manifestJson = JSONObject(manifestFile.readText(Charsets.UTF_8))
        assertEquals(1, manifestJson.getInt("version"))
        assertEquals("REG001", manifestJson.getString("sessionCode"))
        assertEquals("回归测试字表", manifestJson.getString("projectName"))
        assertEquals("发音人甲", manifestJson.getString("speakerName"))
        val arr = manifestJson.getJSONArray("words")
        assertEquals(50, arr.length())
        for (i in 0 until arr.length()) {
            val w = arr.getJSONObject(i)
            assertEquals(i, w.getInt("seqPos"))
            if (i < 20) {
                assertEquals("[note_$i]", w.getString("speakerNote"))
                assertTrue(w.getString("wavFileName").endsWith(".wav"))
            } else {
                assertEquals("", w.getString("wavFileName"))
            }
        }
    }

    @Test
    fun `crash recovery replays valid journal entries and ignores truncated trailing line`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val createdProjectAudioDirs = mutableListOf<File>()
        try {
            val repo = ProjectRepository(db)
            val wav = createCleanSpeechWav("crash_take.wav")
            val words = listOf(
                RemoteWordItem(seqPos = 0, wordId = 1L, text = "天", remark = "阴平", groupName = "天文", originalIndex = 0),
                RemoteWordItem(seqPos = 1, wordId = 2L, text = "地", remark = "去声", groupName = "地理", originalIndex = 1),
                RemoteWordItem(seqPos = 2, wordId = 3L, text = "人", remark = "阳平", groupName = "人事", originalIndex = 2),
                RemoteWordItem(seqPos = 3, wordId = 4L, text = "和", remark = "阳平", groupName = "人事", originalIndex = 3)
            )

            // Take 0 -> base manifest
            val dest0 = WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "CRSH01",
                projectName = "崩溃恢复测试",
                speakerName = "张阿伯",
                speakerGender = "男",
                speakerAge = 68,
                speakerDialect = "吴语",
                allSnapshotWords = words,
                seqPos = 0,
                wordText = "天",
                wordRemark = "阴平",
                wordGroup = "天文",
                speakerNote = "[tʰiɛ55]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )!!
            // Takes 1 and 2 -> appended to .manifest.journal.jsonl
            WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "CRSH01",
                projectName = "崩溃恢复测试",
                speakerName = "张阿伯",
                speakerGender = "男",
                speakerAge = 68,
                speakerDialect = "吴语",
                allSnapshotWords = words,
                seqPos = 1,
                wordText = "地",
                wordRemark = "去声",
                wordGroup = "地理",
                speakerNote = "[di231]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )!!
            WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "CRSH01",
                projectName = "崩溃恢复测试",
                speakerName = "张阿伯",
                speakerGender = "男",
                speakerAge = 68,
                speakerDialect = "吴语",
                allSnapshotWords = words,
                seqPos = 2,
                wordText = "人",
                wordRemark = "阳平",
                wordGroup = "人事",
                speakerNote = "[zən13]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )!!

            val capsuleDir = dest0.parentFile!!.parentFile!!
            val journalFile = File(capsuleDir, ".manifest.journal.jsonl")
            assertTrue(journalFile.exists())

            // Simulate mid-append power loss / app crash with a truncated trailing JSON line (no newline)
            FileOutputStream(journalFile, true).use { fos ->
                fos.write("{\"op\":\"take\",\"updatedAtMs\":1731402019,\"entry\":{\"seqPos\":3,\"text\":\"和\",\"speakerNote\":\"[ɦo".toByteArray(Charsets.UTF_8))
                fos.flush()
            }

            // Simulate cold app restart by clearing in-memory cache
            WirelessSessionArchiveManager.clearStateCacheForTesting()

            // 1. listCapsules should restore all 3 complete takes and ignore the truncated trailing line
            val summaries = WirelessSessionArchiveManager.listCapsules(app)
            assertEquals(1, summaries.size)
            assertEquals(3, summaries[0].recordedTakeCount)
            assertEquals(4, summaries[0].totalWordsInSnapshot)

            // 2. Importing the crashed capsule should compact and preserve exact speakerNote, groupName, and quality metrics
            val importRes = WirelessSessionArchiveManager.importCapsuleAsLocalProject(app, repo, capsuleDir)
            assertTrue("Import after crash recovery failed: ${importRes.exceptionOrNull()}", importRes.isSuccess)
            val importedProjId = importRes.getOrThrow()
            createdProjectAudioDirs.add(File(app.getExternalFilesDir(null), "project_$importedProjId"))

            val importedProj = repo.getProjectById(importedProjId)!!
            val importedWords = repo.getWordsForProjectWithSpeakerSync(importedProjId, importedProj.speakerId)
                .sortedBy { it.originalIndex }
            assertEquals(4, importedWords.size)

            assertEquals("天", importedWords[0].text)
            assertEquals("天文", importedWords[0].groupName)
            assertEquals("[tʰiɛ55]", importedWords[0].speakerNote)
            assertTrue(importedWords[0].isRecorded)
            assertEquals("正常", importedWords[0].qualityStatus)

            assertEquals("地", importedWords[1].text)
            assertEquals("地理", importedWords[1].groupName)
            assertEquals("[di231]", importedWords[1].speakerNote)
            assertTrue(importedWords[1].isRecorded)
            assertEquals("正常", importedWords[1].qualityStatus)

            assertEquals("人", importedWords[2].text)
            assertEquals("人事", importedWords[2].groupName)
            assertEquals("[zən13]", importedWords[2].speakerNote)
            assertTrue(importedWords[2].isRecorded)
            assertEquals("正常", importedWords[2].qualityStatus)

            assertEquals("和", importedWords[3].text)
            assertFalse("Truncated trailing take must not be marked recorded", importedWords[3].isRecorded)
            assertFalse("Journal must be compacted and removed after import", journalFile.exists())

            // 3. Verify archiving another take on top of a truncated journal also heals cleanly
            WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "CRSH01",
                projectName = "崩溃恢复测试",
                speakerName = "张阿伯",
                allSnapshotWords = words,
                seqPos = 3,
                wordText = "和",
                wordRemark = "阳平",
                wordGroup = "人事",
                speakerNote = "[ɦo13]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )
            FileOutputStream(journalFile, true).use { fos ->
                fos.write("{\"op\":\"take\",\"broken".toByteArray(Charsets.UTF_8))
            }
            WirelessSessionArchiveManager.clearStateCacheForTesting()
            WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "CRSH01",
                projectName = "崩溃恢复测试",
                speakerName = "张阿伯",
                allSnapshotWords = words,
                seqPos = 3,
                wordText = "和",
                wordRemark = "阳平",
                wordGroup = "人事",
                speakerNote = "[ɦo13_fixed]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )
            assertFalse("Corrupt journal should be compacted on next write", journalFile.exists())
            val healedManifest = JSONObject(File(capsuleDir, "session_manifest.json").readText(Charsets.UTF_8))
            assertEquals("[ɦo13_fixed]", healedManifest.getJSONArray("words").getJSONObject(3).getString("speakerNote"))
        } finally {
            createdProjectAudioDirs.forEach { it.deleteRecursively() }
            db.close()
        }
    }

    @Test
    fun `cached WAV pruning keeps newest 2 takes per seqPos and flush and deleteCapsule clean up state`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val wav = createCleanSpeechWav("prune_take.wav")
        val words = buildWordlist(5)

        val archivedWavs = mutableListOf<File>()
        for (attempt in 1..4) {
            val dest = WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "PRUNE1",
                projectName = "裁剪测试",
                speakerName = "李老师",
                allSnapshotWords = words,
                seqPos = 0,
                wordText = words[0].text,
                wordRemark = words[0].remark,
                wordGroup = words[0].groupName,
                speakerNote = "attempt_$attempt",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )!!
            archivedWavs.add(dest)
        }

        val capsuleDir = archivedWavs.first().parentFile!!.parentFile!!
        val wavDir = File(capsuleDir, "wav")
        val remainingWavs = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }.orEmpty().map { it.name }.toSet()
        assertEquals("Expected newest 2 takes retained for seqPos 0", 2, remainingWavs.size)
        assertTrue(archivedWavs[2].name in remainingWavs)
        assertTrue(archivedWavs[3].name in remainingWavs)

        // flushCapsuleChecklist compacts journal and writes xlsx
        assertTrue(File(capsuleDir, ".manifest.journal.jsonl").exists())
        assertTrue(WirelessSessionArchiveManager.flushCapsuleChecklist(capsuleDir))
        assertFalse(File(capsuleDir, ".manifest.journal.jsonl").exists())
        assertTrue(File(capsuleDir, "录音核对清单.xlsx").exists())

        // flushAllDirtyChecklists compacts any pending journal across capsules
        WirelessSessionArchiveManager.archiveTakeIntoCapsule(
            context = app,
            sessionCode = "PRUNE1",
            projectName = "裁剪测试",
            speakerName = "李老师",
            allSnapshotWords = words,
            seqPos = 1,
            wordText = words[1].text,
            sourceWavFile = wav,
            deleteSourceAfterCopy = false
        )
        assertTrue(File(capsuleDir, ".manifest.journal.jsonl").exists())
        val flushed = WirelessSessionArchiveManager.flushAllDirtyChecklists(app)
        assertEquals(1, flushed)
        assertFalse(File(capsuleDir, ".manifest.journal.jsonl").exists())

        // deleteCapsule removes directory and clears cached state
        assertTrue(WirelessSessionArchiveManager.deleteCapsule(capsuleDir))
        assertFalse(capsuleDir.exists())
        assertTrue(WirelessSessionArchiveManager.listCapsules(app).isEmpty())
    }

    @Test
    fun `threshold compaction triggers at 200 journal entries and resets journal cleanly`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val wav = createCleanSpeechWav("threshold_take.wav")
        val words = buildWordlist(210)

        var capsuleDir: File? = null
        // Take 0 writes base manifest (1 full write, 0 journal entries)
        // Takes 1..199 append 199 journal entries
        for (i in 0 until 200) {
            val dest = WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "THRS01",
                projectName = "阈值压缩测试",
                speakerName = "测试人",
                allSnapshotWords = words,
                seqPos = i,
                wordText = words[i].text,
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )!!
            if (capsuleDir == null) capsuleDir = dest.parentFile!!.parentFile!!
        }

        val dir = capsuleDir!!
        val journalFile = File(dir, ".manifest.journal.jsonl")
        assertEquals(1L, WirelessSessionArchiveManager.manifestFullWriteCount.get())
        assertEquals(199L, WirelessSessionArchiveManager.journalAppendCount.get())
        assertTrue("Journal should exist before hitting 200-entry threshold", journalFile.exists())

        // Take 200 is the 200th journal entry -> triggers automatic compaction
        WirelessSessionArchiveManager.archiveTakeIntoCapsule(
            context = app,
            sessionCode = "THRS01",
            projectName = "阈值压缩测试",
            speakerName = "测试人",
            allSnapshotWords = words,
            seqPos = 200,
            wordText = words[200].text,
            sourceWavFile = wav,
            deleteSourceAfterCopy = false
        )
        assertEquals(2L, WirelessSessionArchiveManager.manifestFullWriteCount.get())
        assertFalse("Journal must be removed right after threshold compaction", journalFile.exists())

        // Verify compacted manifest has all 201 recorded takes in sorted seqPos order
        val manifestJson = JSONObject(File(dir, "session_manifest.json").readText(Charsets.UTF_8))
        val arr = manifestJson.getJSONArray("words")
        assertEquals(210, arr.length())
        for (i in 0..200) {
            assertTrue("Expected word $i to have wavFileName after compaction", arr.getJSONObject(i).getString("wavFileName").endsWith(".wav"))
        }
    }

    @Test
    fun `benchmark - 1000 takes into 1000-word capsule cuts manifest bytes written by at least 90 percent with clear speedup`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val wav = createCleanSpeechWav("bench_take.wav")
        val wordCount = 1000
        val takeCount = 1000
        val words = buildWordlist(wordCount)

        // 1. Measure AFTER (append-only manifest journal with threshold compaction + staged WAV + cached pruning)
        WirelessSessionArchiveManager.resetMetricsForTesting()
        WirelessSessionArchiveManager.clearStateCacheForTesting()
        val afterStartNs = System.nanoTime()
        var capsuleDir: File? = null
        for (i in 0 until takeCount) {
            val dest = WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                context = app,
                sessionCode = "BENCH1",
                projectName = "千词田野调查基准",
                speakerName = "基准发音人",
                speakerGender = "男",
                speakerAge = 55,
                speakerDialect = "方言点A",
                allSnapshotWords = words,
                seqPos = i,
                wordText = words[i].text,
                wordRemark = words[i].remark,
                wordGroup = words[i].groupName,
                speakerNote = "[ipa_$i]",
                sourceWavFile = wav,
                deleteSourceAfterCopy = false
            )
            assertNotNull(dest)
            if (capsuleDir == null) capsuleDir = dest!!.parentFile!!.parentFile!!
        }
        val afterElapsedMs = (System.nanoTime() - afterStartNs) / 1_000_000.0
        val afterFullWrites = WirelessSessionArchiveManager.manifestFullWriteCount.get()
        val afterManifestBytes = WirelessSessionArchiveManager.manifestFullBytesWritten.get()
        val afterJournalBytes = WirelessSessionArchiveManager.journalBytesWritten.get()
        val afterTotalManifestBytes = afterManifestBytes + afterJournalBytes

        // 2. Measure BEFORE baseline (apples-to-apples simulation of previous archiveTakeIntoCapsule:
        //    evaluate WAV + atomic WAV copy with fsync + full manifest read/merge/sort/pretty-print/rewrite with fsync + wavDir.listFiles)
        val baselineDir = File(tempDir, "baseline_manifest_bench").apply { mkdirs() }
        val baselineWavDir = File(baselineDir, "wav").apply { mkdirs() }
        val baselineManifest = File(baselineDir, "session_manifest.json")
        var baselineTotalManifestBytes = 0L
        val wavCopyBuf = ByteArray(16 * 1024)
        val beforeStartNs = System.nanoTime()
        for (i in 0 until takeCount) {
            val eval = com.example.audio.SpeechQualityEvaluator.evaluate(wav, 250f)
            val seqOneBased = i + 1
            val wavName = String.format("%04d_take_%06d.wav", seqOneBased, seqOneBased)
            val tmpWav = File(baselineWavDir, ".$wavName.${System.nanoTime()}.tmp")
            wav.inputStream().use { fis ->
                FileOutputStream(tmpWav).use { fos ->
                    while (true) {
                        val n = fis.read(wavCopyBuf)
                        if (n <= 0) break
                        fos.write(wavCopyBuf, 0, n)
                    }
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }
            tmpWav.renameTo(File(baselineWavDir, wavName))

            val existingJson = if (baselineManifest.exists()) {
                JSONObject(baselineManifest.readText(Charsets.UTF_8))
            } else null
            val entriesBySeq = LinkedHashMap<Int, CapsuleWordEntry>()
            existingJson?.optJSONArray("words")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val obj = arr.optJSONObject(j) ?: continue
                    val e = CapsuleWordEntry.fromJson(obj)
                    entriesBySeq[e.seqPos] = e
                }
            }
            for (sw in words) {
                val slot = sw.originalIndex.coerceAtLeast(0)
                val prev = entriesBySeq[slot]
                if (prev == null) {
                    entriesBySeq[slot] = CapsuleWordEntry(
                        seqPos = slot,
                        text = sw.text,
                        remark = sw.remark,
                        groupName = sw.groupName,
                        speakerNote = sw.speakerNote
                    )
                } else {
                    entriesBySeq[slot] = prev.copy(
                        text = sw.text.ifBlank { prev.text },
                        remark = sw.remark.ifBlank { prev.remark },
                        groupName = sw.groupName.ifBlank { prev.groupName },
                        speakerNote = sw.speakerNote.ifBlank { prev.speakerNote }
                    )
                }
            }
            val prevEntry = entriesBySeq[i]
            entriesBySeq[i] = CapsuleWordEntry(
                seqPos = i,
                text = words[i].text.ifBlank { prevEntry?.text.orEmpty() },
                remark = words[i].remark.ifBlank { prevEntry?.remark.orEmpty() },
                groupName = words[i].groupName.ifBlank { prevEntry?.groupName.orEmpty() },
                speakerNote = "[ipa_$i]",
                wavFileName = wavName,
                durationMs = eval.totalDurationMs.toLong().coerceAtLeast(100L),
                qualityStatus = eval.primaryStatus,
                avgRms = eval.avgSpeechRms,
                peakAmplitude = eval.peakAmplitude,
                recordedAtMs = 1_731_402_000_000L + i
            )
            val wordsJson = JSONArray()
            entriesBySeq.values.sortedBy { it.seqPos }.forEach { wordsJson.put(it.toJson()) }
            val manifestOut = JSONObject().apply {
                put("version", 1)
                put("sessionCode", "BENCH1")
                put("projectName", "千词田野调查基准")
                put("speakerName", "基准发音人")
                put("speakerGender", "男")
                put("speakerAge", 55)
                put("speakerDialect", "方言点A")
                put("createdAtMs", 1_731_402_000_000L)
                put("updatedAtMs", 1_731_402_000_000L + i)
                put("words", wordsJson)
            }
            val bytes = manifestOut.toString(2).toByteArray(Charsets.UTF_8)
            val tmp = File(baselineDir, ".session_manifest.json.${System.nanoTime()}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            tmp.renameTo(baselineManifest)
            baselineTotalManifestBytes += bytes.size.toLong()

            val prefix = String.format("%04d_", seqOneBased)
            baselineWavDir.listFiles { _, name -> name.startsWith(prefix) && name.endsWith(".wav") }
                ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
                ?.drop(2)
                ?.forEach { it.delete() }
        }
        val beforeElapsedMs = (System.nanoTime() - beforeStartNs) / 1_000_000.0

        val byteReductionPct = (1.0 - afterTotalManifestBytes.toDouble() / baselineTotalManifestBytes.toDouble()) * 100.0
        val speedup = beforeElapsedMs / afterElapsedMs.coerceAtLeast(1.0)
        println(
            "ManifestJournalBenchmark (N=$wordCount, K=$takeCount): " +
                "before=${"%.1f".format(beforeElapsedMs)}ms (${baselineTotalManifestBytes / 1024} KB manifest bytes), " +
                "after=${"%.1f".format(afterElapsedMs)}ms (${afterTotalManifestBytes / 1024} KB total = " +
                "${afterManifestBytes / 1024} KB manifest + ${afterJournalBytes / 1024} KB journal, " +
                "fullWrites=$afterFullWrites), " +
                "speedup=${"%.2f".format(speedup)}x, byteReduction=${"%.2f".format(byteReductionPct)}%"
        )

        // O(1) initialization + O(K / threshold) compactions (for K=1000, threshold=200 => <= 10 full writes)
        assertTrue("Expected <= 10 full manifest writes, got $afterFullWrites", afterFullWrites <= 10L)
        assertTrue(
            "Expected >= 90% reduction in total manifest bytes written, got ${"%.2f".format(byteReductionPct)}%",
            byteReductionPct >= 90.0
        )
        assertTrue(
            "Expected append-only journal archival (${"%.1f".format(afterElapsedMs)}ms) to be faster than baseline full-manifest rewrite (${"%.1f".format(beforeElapsedMs)}ms)",
            afterElapsedMs < beforeElapsedMs
        )

        // Verify final capsule summary matches all 1,000 takes
        val summary = WirelessSessionArchiveManager.listCapsules(app).first { it.capsuleDir == capsuleDir }
        assertEquals(takeCount, summary.recordedTakeCount)
        assertEquals(wordCount, summary.totalWordsInSnapshot)
    }
}
