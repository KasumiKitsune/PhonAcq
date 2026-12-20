package com.example.link

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import androidx.compose.runtime.Immutable
import com.example.audio.SpeechQualityEvaluator
import com.example.data.ParsedWord
import com.example.data.ProjectRepository
import com.example.data.SpeakerRecording
import com.example.data.SpeakerWordNote
import com.example.i18n.S
import com.example.i18n.withArgs
import com.example.utils.XlsxSpreadsheetWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.withLock

/**
 * Summary of a self-contained Wireless Session Capsule stored on a device (`wireless_archives/`).
 * Completely decoupled from local Room auto-increment IDs so two heterogeneous devices never collide.
 */
@Immutable
data class WirelessSessionCapsuleSummary(
    val folderName: String,
    val capsuleDir: File,
    val sessionCode: String,
    val projectName: String,
    val speakerName: String,
    val speakerGender: String,
    val speakerAge: Int,
    val speakerDialect: String,
    val totalWordsInSnapshot: Int,
    val recordedTakeCount: Int,
    val totalBytes: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

/**
 * Self-contained metadata for a single word entry inside `session_manifest.json`.
 */
data class CapsuleWordEntry(
    val seqPos: Int,
    val text: String,
    val remark: String = "",
    val groupName: String = "",
    val speakerNote: String = "",
    val wavFileName: String = "",
    val durationMs: Long = 0L,
    val qualityStatus: String? = null,
    val avgRms: Float = 0f,
    val peakAmplitude: Int = 0,
    val recordedAtMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("seqPos", seqPos)
        put("text", text)
        put("remark", remark)
        put("groupName", groupName)
        put("speakerNote", speakerNote)
        put("wavFileName", wavFileName)
        put("durationMs", durationMs)
        put("qualityStatus", qualityStatus ?: "")
        put("avgRms", if (avgRms.isFinite()) avgRms.toDouble() else 0.0)
        put("peakAmplitude", peakAmplitude)
        put("recordedAtMs", recordedAtMs)
    }

    companion object {
        fun fromJson(j: JSONObject): CapsuleWordEntry = CapsuleWordEntry(
            seqPos = j.optInt("seqPos", 0),
            text = j.optString("text", ""),
            remark = j.optString("remark", ""),
            groupName = j.optString("groupName", ""),
            speakerNote = j.optString("speakerNote", ""),
            wavFileName = j.optString("wavFileName", ""),
            durationMs = j.optLong("durationMs", 0L),
            qualityStatus = j.optString("qualityStatus", "").takeIf { it.isNotBlank() },
            avgRms = j.optDouble("avgRms", 0.0).let { if (it.isFinite()) it.toFloat() else 0f },
            peakAmplitude = j.optInt("peakAmplitude", 0),
            recordedAtMs = j.optLong("recordedAtMs", 0L)
        )
    }
}

/**
 * Manages self-contained Wireless Session Capsules (`wireless_archives/`) on secondary/peer devices.
 *
 * Structure of each capsule:
 * ```
 * wireless_archives/20261112_1530_苏州方言_张阿婆_S8F2A/
 *   ├── session_manifest.json
 *   ├── 录音核对清单.csv          (UTF-8 with BOM for Excel)
 *   └── wav/
 *         ├── 0001_东_阴平_1731402012.wav
 *         └── ...
 * ```
 * Allows dual-device backup & full mirroring even when the two devices have completely independent
 * wordlists and speaker databases, with 1-click ZIP export or on-demand import as a fresh local Project.
 */
object WirelessSessionArchiveManager {

    private const val ROOT_FOLDER_NAME = "wireless_archives"
    private const val MANIFEST_FILE_NAME = "session_manifest.json"
    private const val MANIFEST_JOURNAL_FILE_NAME = ".manifest.journal.jsonl"
    private const val XLSX_DIRTY_MARKER = ".xlsx.dirty"
    private const val JOURNAL_COMPACT_ENTRY_THRESHOLD = 200
    private const val JOURNAL_COMPACT_BYTES_THRESHOLD = 128L * 1024L
    private val CSV_FILE_NAME: String get() = S.wireless.capsuleCsvName

    private class CapsuleMemoryState(
        var sessionCode: String,
        var projectName: String,
        var speakerName: String,
        var speakerGender: String,
        var speakerAge: Int,
        var speakerDialect: String,
        var createdAtMs: Long,
        var updatedAtMs: Long,
        val entriesBySeq: LinkedHashMap<Int, CapsuleWordEntry> = LinkedHashMap(),
        var snapshotFingerprint: Long = 0L,
        var hasSnapshotFingerprint: Boolean = false,
        val wavFilesBySeqOneBased: HashMap<Int, ArrayDeque<String>> = HashMap(),
        var hasBaseManifestOnDisk: Boolean = false,
        var baseManifestLength: Long = -1L,
        var baseManifestLastModified: Long = -1L,
        var journalEntryCount: Int = 0,
        var journalByteSize: Long = 0L,
        var journalLastModified: Long = 0L,
        var journalHadCorruptLine: Boolean = false
    )

    private val wavSeqCounter = AtomicLong(0L)
    private val rootCreateLock = ReentrantLock()
    private val capsuleLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val capsuleStates = ConcurrentHashMap<String, CapsuleMemoryState>()
    private val dirtyXlsxCapsules = ConcurrentHashMap.newKeySet<String>()

    // Internal observability counters for unit tests and benchmarks (no public API impact)
    internal val manifestFullWriteCount = AtomicLong(0L)
    internal val manifestFullBytesWritten = AtomicLong(0L)
    internal val journalAppendCount = AtomicLong(0L)
    internal val journalBytesWritten = AtomicLong(0L)

    internal fun resetMetricsForTesting() {
        manifestFullWriteCount.set(0L)
        manifestFullBytesWritten.set(0L)
        journalAppendCount.set(0L)
        journalBytesWritten.set(0L)
    }

    internal fun clearStateCacheForTesting() {
        capsuleStates.clear()
    }

    private fun capsuleKey(capsuleDir: File): String =
        runCatching { capsuleDir.canonicalPath }.getOrElse { capsuleDir.absolutePath }

    private fun lockForCapsule(capsuleDir: File): ReentrantReadWriteLock =
        capsuleLocks.computeIfAbsent(capsuleKey(capsuleDir)) { ReentrantReadWriteLock() }

    private fun isInternalTempOrMarkerFile(f: File): Boolean =
        f.name == XLSX_DIRTY_MARKER ||
            f.name == MANIFEST_JOURNAL_FILE_NAME ||
            f.name.endsWith(".tmp")

    private fun hasPendingJournal(capsuleDir: File): Boolean =
        File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME).exists()

    private fun computeSnapshotFingerprint(words: List<RemoteWordItem>): Long {
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        val prime = 1099511628211L
        fun mixInt(v: Int) {
            hash = (hash xor v.toLong()) * prime
        }
        fun mixString(s: String) {
            mixInt(s.length)
            for (i in s.indices) {
                hash = (hash xor s[i].code.toLong()) * prime
            }
        }
        mixInt(words.size)
        for (sw in words) {
            mixInt(sw.originalIndex.coerceAtLeast(0))
            mixString(sw.text)
            mixString(sw.remark)
            mixString(sw.groupName)
            mixString(sw.speakerNote)
        }
        return hash
    }

    private fun isCachedStateFresh(capsuleDir: File, state: CapsuleMemoryState): Boolean {
        val manifestFile = File(capsuleDir, MANIFEST_FILE_NAME)
        val journalFile = File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME)
        val manifestExists = manifestFile.exists()
        if (manifestExists != state.hasBaseManifestOnDisk) return false
        if (manifestExists) {
            if (manifestFile.length() != state.baseManifestLength ||
                manifestFile.lastModified() != state.baseManifestLastModified
            ) {
                return false
            }
        }
        val journalExists = journalFile.exists()
        if (!journalExists) {
            if (state.journalByteSize != 0L || state.journalEntryCount != 0) return false
        } else {
            if (journalFile.length() != state.journalByteSize ||
                journalFile.lastModified() != state.journalLastModified
            ) {
                return false
            }
        }
        return true
    }

    private fun loadStateFromDisk(
        capsuleDir: File,
        defaultNow: Long = System.currentTimeMillis(),
        populateWavCache: Boolean = false
    ): CapsuleMemoryState? {
        val manifestFile = File(capsuleDir, MANIFEST_FILE_NAME)
        val journalFile = File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME)
        val manifestExists = manifestFile.exists()
        val journalExists = journalFile.exists()
        if (!manifestExists && !journalExists) return null

        val existingJson = if (manifestExists) {
            runCatching { JSONObject(manifestFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else null

        val fallbackTime = capsuleDir.lastModified().takeIf { it > 0L } ?: defaultNow
        val state = CapsuleMemoryState(
            sessionCode = existingJson?.optString("sessionCode", "") ?: "",
            projectName = existingJson?.optString("projectName", capsuleDir.name) ?: capsuleDir.name,
            speakerName = existingJson?.optString("speakerName", S.common.defaultSpeakerFallback)
                ?: S.common.defaultSpeakerFallback,
            speakerGender = existingJson?.optString("speakerGender", "") ?: "",
            speakerAge = existingJson?.optInt("speakerAge", 0) ?: 0,
            speakerDialect = existingJson?.optString("speakerDialect", "") ?: "",
            createdAtMs = existingJson?.optLong("createdAtMs", fallbackTime) ?: fallbackTime,
            updatedAtMs = existingJson?.optLong("updatedAtMs", fallbackTime) ?: fallbackTime,
            hasBaseManifestOnDisk = manifestExists,
            baseManifestLength = if (manifestExists) manifestFile.length() else -1L,
            baseManifestLastModified = if (manifestExists) manifestFile.lastModified() else -1L
        )

        existingJson?.optJSONArray("words")?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val e = CapsuleWordEntry.fromJson(obj)
                state.entriesBySeq[e.seqPos] = e
            }
        }

        if (journalExists) {
            replayJournalIntoState(journalFile, state)
        }

        if (populateWavCache) {
            populateWavCacheFromDir(File(capsuleDir, "wav"), state)
        }
        return state
    }

    private fun replayJournalIntoState(journalFile: File, state: CapsuleMemoryState) {
        var entryCount = 0
        var hadCorrupt = false
        runCatching {
            val rawBytes = journalFile.readBytes()
            state.journalByteSize = rawBytes.size.toLong()
            state.journalLastModified = journalFile.lastModified()
            if (rawBytes.isNotEmpty() && rawBytes[rawBytes.size - 1] != '\n'.code.toByte()) {
                hadCorrupt = true
            }
            val text = String(rawBytes, Charsets.UTF_8)
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj == null) {
                    hadCorrupt = true
                    continue
                }
                if (obj.has("sessionCode")) {
                    val sc = obj.optString("sessionCode", "")
                    if (sc.isNotBlank()) state.sessionCode = sc
                }
                if (obj.has("projectName")) {
                    val pn = obj.optString("projectName", "")
                    if (pn.isNotBlank()) state.projectName = pn
                }
                if (obj.has("speakerName")) {
                    val sn = obj.optString("speakerName", "")
                    if (sn.isNotBlank()) state.speakerName = sn
                }
                if (obj.has("speakerGender")) {
                    state.speakerGender = obj.optString("speakerGender", state.speakerGender)
                }
                if (obj.has("speakerAge")) {
                    state.speakerAge = obj.optInt("speakerAge", state.speakerAge)
                }
                if (obj.has("speakerDialect")) {
                    state.speakerDialect = obj.optString("speakerDialect", state.speakerDialect)
                }
                if (obj.has("createdAtMs")) {
                    val c = obj.optLong("createdAtMs", 0L)
                    if (c > 0L && state.createdAtMs <= 0L) state.createdAtMs = c
                }
                if (obj.has("updatedAtMs")) {
                    val u = obj.optLong("updatedAtMs", 0L)
                    if (u > 0L) state.updatedAtMs = u
                }
                obj.optJSONObject("entry")?.let { entryObj ->
                    val entry = CapsuleWordEntry.fromJson(entryObj)
                    state.entriesBySeq[entry.seqPos] = entry
                }
                entryCount++
            }
        }.onFailure {
            hadCorrupt = true
        }
        state.journalEntryCount = entryCount
        state.journalHadCorruptLine = hadCorrupt
    }

    private fun populateWavCacheFromDir(wavDir: File, state: CapsuleMemoryState) {
        state.wavFilesBySeqOneBased.clear()
        val files = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }.orEmpty()
        if (files.isEmpty()) return
        val grouped = HashMap<Int, MutableList<File>>()
        for (f in files) {
            val prefixNum = f.name.substringBefore('_').toIntOrNull() ?: continue
            if (prefixNum >= 1) {
                grouped.getOrPut(prefixNum) { ArrayList() }.add(f)
            }
        }
        val order = compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }
        for ((seqOneBased, list) in grouped) {
            list.sortWith(order)
            val deque = ArrayDeque<String>(list.size)
            for (f in list) deque.addLast(f.name)
            state.wavFilesBySeqOneBased[seqOneBased] = deque
        }
    }

    private fun getOrLoadStateForWriteLocked(
        capsuleDir: File,
        defaultNow: Long
    ): CapsuleMemoryState {
        val key = capsuleKey(capsuleDir)
        val cached = capsuleStates[key]
        if (cached != null && isCachedStateFresh(capsuleDir, cached)) {
            return cached
        }
        val loaded = loadStateFromDisk(capsuleDir, defaultNow = defaultNow, populateWavCache = true)
            ?: CapsuleMemoryState(
                sessionCode = "",
                projectName = capsuleDir.name,
                speakerName = S.common.defaultSpeakerFallback,
                speakerGender = "",
                speakerAge = 0,
                speakerDialect = "",
                createdAtMs = defaultNow,
                updatedAtMs = defaultNow,
                hasBaseManifestOnDisk = false
            ).also {
                populateWavCacheFromDir(File(capsuleDir, "wav"), it)
            }
        capsuleStates[key] = loaded
        return loaded
    }

    private fun getOrLoadStateReadOnlyLocked(capsuleDir: File): CapsuleMemoryState? {
        val key = capsuleKey(capsuleDir)
        val cached = capsuleStates[key]
        if (cached != null && isCachedStateFresh(capsuleDir, cached)) {
            return cached
        }
        return loadStateFromDisk(capsuleDir, populateWavCache = false)
    }

    private fun writeFullManifestAndClearJournalLocked(
        capsuleDir: File,
        state: CapsuleMemoryState
    ) {
        val manifestFile = File(capsuleDir, MANIFEST_FILE_NAME)
        val journalFile = File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME)
        val sortedEntries = state.entriesBySeq.values.sortedBy { it.seqPos }
        val wordsJson = JSONArray()
        sortedEntries.forEach { wordsJson.put(it.toJson()) }

        val manifestOut = JSONObject().apply {
            put("version", 1)
            put("sessionCode", state.sessionCode)
            put("projectName", state.projectName)
            put("speakerName", state.speakerName)
            put("speakerGender", state.speakerGender)
            put("speakerAge", state.speakerAge)
            put("speakerDialect", state.speakerDialect)
            put("createdAtMs", state.createdAtMs)
            put("updatedAtMs", state.updatedAtMs)
            put("words", wordsJson)
        }
        val bytes = manifestOut.toString(2).toByteArray(Charsets.UTF_8)
        writeBytesAtomically(manifestFile, bytes)
        manifestFullWriteCount.incrementAndGet()
        manifestFullBytesWritten.addAndGet(bytes.size.toLong())

        if (journalFile.exists()) {
            runCatching { journalFile.delete() }
        }
        state.hasBaseManifestOnDisk = true
        state.baseManifestLength = manifestFile.length()
        state.baseManifestLastModified = manifestFile.lastModified()
        state.journalEntryCount = 0
        state.journalByteSize = 0L
        state.journalLastModified = 0L
        state.journalHadCorruptLine = false
    }

    private fun appendJournalRecordLocked(
        capsuleDir: File,
        state: CapsuleMemoryState,
        entry: CapsuleWordEntry
    ) {
        val journalFile = File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME)
        val record = JSONObject().apply {
            put("op", "take")
            put("sessionCode", state.sessionCode)
            put("projectName", state.projectName)
            put("speakerName", state.speakerName)
            put("speakerGender", state.speakerGender)
            put("speakerAge", state.speakerAge)
            put("speakerDialect", state.speakerDialect)
            put("updatedAtMs", state.updatedAtMs)
            put("entry", entry.toJson())
        }
        val lineBytes = (record.toString() + "\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(journalFile, true).use { fos ->
            fos.write(lineBytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        journalAppendCount.incrementAndGet()
        journalBytesWritten.addAndGet(lineBytes.size.toLong())
        state.journalEntryCount += 1
        state.journalByteSize = journalFile.length()
        state.journalLastModified = journalFile.lastModified()
        state.journalHadCorruptLine = false
    }

    private fun compactJournalIfPresentLocked(capsuleDir: File): Boolean {
        val journalFile = File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME)
        if (!journalFile.exists()) return false
        val state = getOrLoadStateForWriteLocked(capsuleDir, System.currentTimeMillis())
        writeFullManifestAndClearJournalLocked(capsuleDir, state)
        return true
    }

    private fun resolveSafeWavInDir(wavDir: File, fileName: String): File? {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        return runCatching {
            val dirCanon = wavDir.canonicalFile
            val target = File(dirCanon, fileName).canonicalFile
            target.takeIf { it.parentFile == dirCanon && it.isFile }
        }.getOrNull()
    }

    private fun atomicMoveFile(tmp: File, target: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            moveWithNioApi26(tmp, target)
        } else {
            // API 24-25: java.nio.file.Files is unavailable; POSIX File.renameTo atomically
            // replaces target in the same directory without deleting target first.
            if (!tmp.renameTo(target)) {
                throw IOException("Failed to rename ${tmp.name} to ${target.name}")
            }
        }
    }

    @SuppressLint("NewApi")
    private fun moveWithNioApi26(tmp: File, target: File) {
        val srcPath = tmp.toPath()
        val dstPath = target.toPath()
        try {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Missing parent dir for ${target.path}")
        parent.mkdirs()
        val tmp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            atomicMoveFile(tmp, target)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun stageFileCopyToTemp(source: File, parentDir: File, targetName: String): File {
        parentDir.mkdirs()
        val tmp = File(parentDir, ".${targetName}.${System.nanoTime()}.tmp")
        try {
            FileInputStream(source).use { fis ->
                FileOutputStream(tmp).use { fos ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }
            return tmp
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun copyFileAtomically(source: File, target: File) {
        val parent = target.parentFile ?: throw IOException("Missing parent dir for ${target.path}")
        val tmp = stageFileCopyToTemp(source, parent, target.name)
        try {
            atomicMoveFile(tmp, target)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    fun archivesRootDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, ROOT_FOLDER_NAME).apply { mkdirs() }
    }

    fun archiveTakeIntoCapsule(
        context: Context,
        sessionCode: String,
        projectName: String,
        speakerName: String,
        speakerGender: String = "",
        speakerAge: Int = 0,
        speakerDialect: String = "",
        allSnapshotWords: List<RemoteWordItem> = emptyList(),
        seqPos: Int,
        wordText: String,
        wordRemark: String = "",
        wordGroup: String = "",
        speakerNote: String = "",
        sourceWavFile: File,
        deleteSourceAfterCopy: Boolean,
        lowVolumeRmsThreshold: Float = 250f
    ): File? {
        if (!sourceWavFile.exists() || sourceWavFile.length() <= 44L) return null

        val safeCode = sanitizeSegment(sessionCode).ifBlank { "LINK" }.take(12)
        val safeProj = sanitizeSegment(projectName).ifBlank { S.wireless.capsuleUnnamedProject }.take(24)
        val safeSpk = sanitizeSegment(speakerName).ifBlank { S.common.defaultSpeakerFallback }.take(18)

        // Evaluate WAV acoustically before acquiring capsule directory write lock
        val eval = SpeechQualityEvaluator.evaluate(sourceWavFile, lowVolumeRmsThreshold)
        val now = System.currentTimeMillis()
        val suffixKey = "_${safeProj}_${safeSpk}_${safeCode}"

        val capsuleDir = rootCreateLock.withLock {
            val root = archivesRootDir(context)
            val existingDir = root.listFiles { f -> f.isDirectory && f.name.endsWith(suffixKey) }
                ?.maxByOrNull { it.lastModified() }
            existingDir ?: run {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date(now))
                File(root, "${stamp}${suffixKey}").apply { mkdirs() }
            }
        }

        val wavDir = File(capsuleDir, "wav").apply { mkdirs() }
        val seqOneBased = (seqPos + 1).coerceAtLeast(1)
        val safeWord = sanitizeSegment(wordText)
            .ifBlank { S.wireless.capsuleWordFallback.withArgs("index" to seqOneBased) }
            .take(20)
        val safeRem = sanitizeSegment(wordRemark).take(12)
        val seqSuffix = wavSeqCounter.incrementAndGet()
        val wavName = buildString {
            append(String.format(Locale.US, "%04d", seqOneBased))
            append("_")
            append(safeWord)
            if (safeRem.isNotEmpty()) {
                append("_")
                append(safeRem)
            }
            append("_")
            append(now)
            append("-")
            append(String.format(Locale.US, "%06d", seqSuffix))
            append(".wav")
        }
        val targetWav = File(wavDir, wavName)

        // Compute snapshot fingerprint and stage WAV copy outside rwLock.writeLock()
        val incomingFingerprint = if (allSnapshotWords.isNotEmpty()) {
            computeSnapshotFingerprint(allSnapshotWords)
        } else {
            null
        }
        val stagedTmpWav = stageFileCopyToTemp(sourceWavFile, wavDir, targetWav.name)

        val rwLock = lockForCapsule(capsuleDir)
        val destWav = try {
            rwLock.writeLock().withLock {
                capsuleDir.mkdirs()
                wavDir.mkdirs()
                if (stagedTmpWav.exists()) {
                    atomicMoveFile(stagedTmpWav, targetWav)
                } else {
                    copyFileAtomically(sourceWavFile, targetWav)
                }

                val state = getOrLoadStateForWriteLocked(capsuleDir, defaultNow = now)
                val snapshotChanged = incomingFingerprint != null &&
                    (!state.hasSnapshotFingerprint || state.snapshotFingerprint != incomingFingerprint)
                val needsBaseWrite = !state.hasBaseManifestOnDisk || snapshotChanged || state.journalHadCorruptLine

                if (snapshotChanged || (!state.hasBaseManifestOnDisk && allSnapshotWords.isNotEmpty())) {
                    // Merge full snapshot word skeleton by canonical originalIndex so mid-session shuffling never collides
                    for (sw in allSnapshotWords) {
                        val canonicalSlot = sw.originalIndex.coerceAtLeast(0)
                        val prev = state.entriesBySeq[canonicalSlot]
                        if (prev == null) {
                            state.entriesBySeq[canonicalSlot] = CapsuleWordEntry(
                                seqPos = canonicalSlot,
                                text = sw.text,
                                remark = sw.remark,
                                groupName = sw.groupName,
                                speakerNote = sw.speakerNote
                            )
                        } else {
                            state.entriesBySeq[canonicalSlot] = prev.copy(
                                text = sw.text.ifBlank { prev.text },
                                remark = sw.remark.ifBlank { prev.remark },
                                groupName = sw.groupName.ifBlank { prev.groupName },
                                speakerNote = sw.speakerNote.ifBlank { prev.speakerNote }
                            )
                        }
                    }
                    if (incomingFingerprint != null) {
                        state.snapshotFingerprint = incomingFingerprint
                        state.hasSnapshotFingerprint = true
                    }
                }

                val prevEntry = state.entriesBySeq[seqPos]
                val newEntry = CapsuleWordEntry(
                    seqPos = seqPos,
                    text = wordText.ifBlank { prevEntry?.text.orEmpty() },
                    remark = wordRemark.ifBlank { prevEntry?.remark.orEmpty() },
                    groupName = wordGroup.ifBlank { prevEntry?.groupName.orEmpty() },
                    speakerNote = speakerNote.ifBlank { prevEntry?.speakerNote.orEmpty() },
                    wavFileName = targetWav.name,
                    durationMs = eval.totalDurationMs.toLong().coerceAtLeast(100L),
                    qualityStatus = eval.primaryStatus,
                    avgRms = eval.avgSpeechRms,
                    peakAmplitude = eval.peakAmplitude,
                    recordedAtMs = now
                )
                state.entriesBySeq[seqPos] = newEntry
                state.sessionCode = safeCode
                state.projectName = projectName.ifBlank { S.wireless.capsuleUnnamedProject }
                state.speakerName = speakerName.ifBlank { S.common.defaultSpeakerFallback }
                state.speakerGender = speakerGender
                state.speakerAge = speakerAge
                state.speakerDialect = speakerDialect
                state.updatedAtMs = now

                if (needsBaseWrite) {
                    writeFullManifestAndClearJournalLocked(capsuleDir, state)
                } else {
                    appendJournalRecordLocked(capsuleDir, state, newEntry)
                    if (state.journalEntryCount >= JOURNAL_COMPACT_ENTRY_THRESHOLD ||
                        state.journalByteSize >= JOURNAL_COMPACT_BYTES_THRESHOLD
                    ) {
                        writeFullManifestAndClearJournalLocked(capsuleDir, state)
                    }
                }

                // Mark XLSX dirty instead of rebuilding on every single word (avoids O(N^2) I/O amplification)
                markXlsxDirtyLocked(capsuleDir)
                File(capsuleDir, CSV_FILE_NAME).takeIf { it.exists() }?.delete()

                // Prune older superseded WAV files for this seqPos using cached per-seqPos list (keeping newest 2 takes)
                val seqQueue = state.wavFilesBySeqOneBased.getOrPut(seqOneBased) { ArrayDeque() }
                seqQueue.remove(targetWav.name)
                seqQueue.addFirst(targetWav.name)
                while (seqQueue.size > 2) {
                    val oldName = seqQueue.removeLast()
                    if (oldName != targetWav.name) {
                        runCatching { File(wavDir, oldName).delete() }
                    }
                }

                targetWav
            }
        } catch (t: Throwable) {
            runCatching { stagedTmpWav.delete() }
            throw t
        }

        if (deleteSourceAfterCopy) {
            runCatching { sourceWavFile.delete() }
        }
        return destWav
    }

    private fun markXlsxDirtyLocked(capsuleDir: File) {
        dirtyXlsxCapsules.add(capsuleKey(capsuleDir))
        runCatching { File(capsuleDir, XLSX_DIRTY_MARKER).writeText("1", Charsets.UTF_8) }
    }

    private fun needsXlsxRefresh(capsuleDir: File): Boolean {
        if (!capsuleDir.exists()) return false
        val manifestFile = File(capsuleDir, MANIFEST_FILE_NAME)
        val journalFile = File(capsuleDir, MANIFEST_JOURNAL_FILE_NAME)
        if (!manifestFile.exists() && !journalFile.exists()) return false
        if (dirtyXlsxCapsules.contains(capsuleKey(capsuleDir))) return true
        if (File(capsuleDir, XLSX_DIRTY_MARKER).exists()) return true
        val xlsxFile = File(capsuleDir, S.wireless.capsuleXlsxName)
        return !xlsxFile.exists()
    }

    private fun ensureChecklistXlsxLocked(capsuleDir: File): Boolean {
        val state = getOrLoadStateReadOnlyLocked(capsuleDir)
        if (state == null) {
            dirtyXlsxCapsules.remove(capsuleKey(capsuleDir))
            runCatching { File(capsuleDir, XLSX_DIRTY_MARKER).delete() }
            return false
        }
        val entries = state.entriesBySeq.values.sortedBy { it.seqPos }
        File(capsuleDir, CSV_FILE_NAME).takeIf { it.exists() }?.delete()
        writeChecklistXlsx(File(capsuleDir, S.wireless.capsuleXlsxName), entries)
        dirtyXlsxCapsules.remove(capsuleKey(capsuleDir))
        runCatching { File(capsuleDir, XLSX_DIRTY_MARKER).delete() }
        return true
    }

    suspend fun flushCapsuleChecklist(capsuleDir: File): Boolean = withContext(Dispatchers.IO) {
        if (!capsuleDir.exists()) return@withContext false
        val rwLock = lockForCapsule(capsuleDir)
        rwLock.writeLock().withLock {
            compactJournalIfPresentLocked(capsuleDir)
            if (needsXlsxRefresh(capsuleDir)) {
                ensureChecklistXlsxLocked(capsuleDir)
            } else {
                File(capsuleDir, S.wireless.capsuleXlsxName).exists()
            }
        }
    }

    suspend fun flushAllDirtyChecklists(context: Context): Int = withContext(Dispatchers.IO) {
        val root = archivesRootDir(context)
        val dirs = root.listFiles { f -> f.isDirectory }.orEmpty()
        var flushed = 0
        for (dir in dirs) {
            if (needsXlsxRefresh(dir) || hasPendingJournal(dir)) {
                val rwLock = lockForCapsule(dir)
                rwLock.writeLock().withLock {
                    compactJournalIfPresentLocked(dir)
                    if (needsXlsxRefresh(dir) && ensureChecklistXlsxLocked(dir)) {
                        flushed++
                    }
                }
            }
        }
        flushed
    }

    private fun writeChecklistXlsx(xlsxFile: File, entries: List<CapsuleWordEntry>) {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val headers = S.wireless.capsuleCsvHeader.split(",").map { it.trim() }
        val rows = entries.map { e ->
            val timeStr = if (e.recordedAtMs > 0L) fmt.format(Date(e.recordedAtMs)) else ""
            val displayQuality = if (e.qualityStatus != null) {
                S.quality.displayStatus(e.qualityStatus)
            } else if (e.wavFileName.isNotBlank()) {
                S.quality.statusNormalDisplay
            } else {
                S.archive.unrecordedPlaceholder
            }
            listOf<Any?>(
                e.seqPos + 1,
                e.text,
                e.groupName,
                e.remark,
                e.speakerNote,
                e.wavFileName,
                if (e.wavFileName.isNotBlank()) e.durationMs else "",
                displayQuality,
                timeStr
            )
        }
        val bytes = XlsxSpreadsheetWriter.toByteArray(
            listOf(
                XlsxSpreadsheetWriter.SheetSpec(
                    name = S.wireless.capsuleXlsxName.substringBeforeLast('.'),
                    headers = headers,
                    rows = rows
                )
            )
        )
        writeBytesAtomically(xlsxFile, bytes)
    }

    private fun writeChecklistCsv(csvFile: File, entries: List<CapsuleWordEntry>) {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append('\uFEFF') // UTF-8 BOM for Excel
        sb.appendLine(S.wireless.capsuleCsvHeader)
        for (e in entries) {
            val timeStr = if (e.recordedAtMs > 0L) fmt.format(Date(e.recordedAtMs)) else ""
            sb.append(e.seqPos + 1).append(',')
            sb.append(escapeCsv(e.text)).append(',')
            sb.append(escapeCsv(e.groupName)).append(',')
            sb.append(escapeCsv(e.remark)).append(',')
            sb.append(escapeCsv(e.speakerNote)).append(',')
            sb.append(escapeCsv(e.wavFileName)).append(',')
            sb.append(if (e.wavFileName.isNotBlank()) e.durationMs else "").append(',')
            val displayQuality = if (e.qualityStatus != null) {
                S.quality.displayStatus(e.qualityStatus)
            } else if (e.wavFileName.isNotBlank()) {
                S.quality.statusNormalDisplay
            } else {
                S.archive.unrecordedPlaceholder
            }
            sb.append(escapeCsv(displayQuality)).append(',')
            sb.appendLine(escapeCsv(timeStr))
        }
        csvFile.writeText(sb.toString(), Charsets.UTF_8)
    }

    suspend fun listCapsules(context: Context): List<WirelessSessionCapsuleSummary> =
        withContext(Dispatchers.IO) {
            val root = archivesRootDir(context)
            val dirs = root.listFiles { f -> f.isDirectory }.orEmpty()
            dirs.mapNotNull { dir ->
                val rwLock = lockForCapsule(dir)
                if (needsXlsxRefresh(dir)) {
                    rwLock.writeLock().withLock {
                        if (needsXlsxRefresh(dir)) {
                            runCatching { ensureChecklistXlsxLocked(dir) }
                        }
                    }
                }
                rwLock.readLock().withLock {
                    readCapsuleSummaryLocked(dir)
                }
            }.sortedByDescending { it.updatedAtMs }
        }

    private fun readCapsuleSummaryLocked(dir: File): WirelessSessionCapsuleSummary? {
        if (!dir.exists()) return null
        val mf = File(dir, MANIFEST_FILE_NAME)
        val jf = File(dir, MANIFEST_JOURNAL_FILE_NAME)
        val wavDir = File(dir, "wav")
        val wavFiles = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav", true) }.orEmpty()
        if (!mf.exists() && !jf.exists() && wavFiles.isEmpty()) return null

        val state = getOrLoadStateReadOnlyLocked(dir)

        val totalBytes = dir.walkTopDown()
            .filter { it.isFile && !isInternalTempOrMarkerFile(it) }
            .sumOf { it.length() }
        var recordedInManifest = 0
        val totalWords = state?.entriesBySeq?.size ?: wavFiles.size
        if (state != null) {
            for (entry in state.entriesBySeq.values) {
                if (entry.wavFileName.isNotBlank() && resolveSafeWavInDir(wavDir, entry.wavFileName) != null) {
                    recordedInManifest++
                }
            }
        }
        val recCount = if (recordedInManifest > 0) recordedInManifest else wavFiles.size

        return WirelessSessionCapsuleSummary(
            folderName = dir.name,
            capsuleDir = dir,
            sessionCode = state?.sessionCode ?: "",
            projectName = state?.projectName ?: dir.name,
            speakerName = state?.speakerName ?: S.common.defaultSpeakerFallback,
            speakerGender = state?.speakerGender ?: "",
            speakerAge = state?.speakerAge ?: 0,
            speakerDialect = state?.speakerDialect ?: "",
            totalWordsInSnapshot = totalWords.coerceAtLeast(recCount),
            recordedTakeCount = recCount,
            totalBytes = totalBytes,
            createdAtMs = state?.createdAtMs ?: dir.lastModified(),
            updatedAtMs = state?.updatedAtMs ?: dir.lastModified()
        )
    }

    suspend fun exportCapsuleToZip(capsuleDir: File, outputStream: OutputStream): Int =
        withContext(Dispatchers.IO) {
            val rwLock = lockForCapsule(capsuleDir)
            var readLocked = false
            rwLock.writeLock().lock()
            try {
                if (!capsuleDir.exists()) return@withContext 0
                compactJournalIfPresentLocked(capsuleDir)
                if (needsXlsxRefresh(capsuleDir)) {
                    ensureChecklistXlsxLocked(capsuleDir)
                }
                rwLock.readLock().lock()
                readLocked = true
            } finally {
                rwLock.writeLock().unlock()
            }
            try {
                if (!capsuleDir.exists()) return@withContext 0
                var fileCount = 0
                val buf = ByteArray(16 * 1024)
                ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
                    capsuleDir.walkTopDown()
                        .filter { it.isFile && !isInternalTempOrMarkerFile(it) }
                        .forEach { f ->
                            val relPath = f.relativeTo(capsuleDir).path.replace('\\', '/')
                            val entry = ZipEntry("${capsuleDir.name}/$relPath")
                            entry.time = f.lastModified()
                            zos.putNextEntry(entry)
                            FileInputStream(f).use { fis ->
                                while (true) {
                                    val n = fis.read(buf)
                                    if (n <= 0) break
                                    zos.write(buf, 0, n)
                                }
                            }
                            zos.closeEntry()
                            fileCount++
                        }
                }
                fileCount
            } finally {
                if (readLocked) rwLock.readLock().unlock()
            }
        }

    /**
     * Imports a self-contained Wireless Session Capsule as a brand-new, independent local [com.example.data.Project]
     * with freshly assigned Room primary keys so zero existing local projects or speakers are overwritten.
     */
    suspend fun importCapsuleAsLocalProject(
        context: Context,
        repository: ProjectRepository,
        capsuleDir: File
    ): Result<Long> = withContext(Dispatchers.IO) {
        try {
            val rwLock = lockForCapsule(capsuleDir)
            val wavDir = File(capsuleDir, "wav")

            data class CapsuleReadSnapshot(
                val origProjName: String,
                val origSpkName: String,
                val spkGender: String,
                val spkAge: Int,
                val spkDialect: String,
                val updatedAt: Long,
                val entries: List<CapsuleWordEntry>
            )

            // Compact pending journal atomically before reading snapshot
            if (hasPendingJournal(capsuleDir)) {
                rwLock.writeLock().withLock {
                    compactJournalIfPresentLocked(capsuleDir)
                }
            }

            // Read manifest and WAV metadata under readLock (never across suspend calls)
            val snap = rwLock.readLock().withLock {
                val mf = File(capsuleDir, MANIFEST_FILE_NAME)
                val wavFiles = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav", true) }
                    ?.sortedBy { it.name }
                    .orEmpty()
                if (!mf.exists() && wavFiles.isEmpty()) error(S.wireless.capsuleIncompleteError)

                val json = if (mf.exists()) {
                    runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
                } else {
                    JSONObject()
                }
                val origProjName = json.optString("projectName", capsuleDir.name).trim().ifEmpty { S.wireless.linkedWordlistFallback }
                val origSpkName = json.optString("speakerName", S.wireless.linkedSpeakerFallback).trim().ifEmpty { S.wireless.linkedSpeakerFallback }
                val spkGender = json.optString("speakerGender", "男").ifBlank { "男" }
                val spkAge = json.optInt("speakerAge", 30).takeIf { it > 0 } ?: 30
                val spkDialect = json.optString("speakerDialect", "")
                val updatedAt = json.optLong("updatedAtMs", capsuleDir.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis())

                val arr = json.optJSONArray("words")
                val manifestEntries = if (arr != null && arr.length() > 0) {
                    buildList(arr.length()) {
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { add(CapsuleWordEntry.fromJson(it)) }
                        }
                    }.sortedBy { it.seqPos }
                } else {
                    emptyList()
                }
                val entries = manifestEntries.ifEmpty {
                    wavFiles.mapIndexed { idx, wf ->
                        val stem = wf.nameWithoutExtension
                        val parts = stem.split("_")
                        val parsedSeq = parts.firstOrNull()?.toIntOrNull()?.let { (it - 1).coerceAtLeast(0) } ?: idx
                        val wordText = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                            ?: S.wireless.capsuleWordFallback.withArgs("index" to (parsedSeq + 1))
                        val remark = if (parts.size >= 4) parts.subList(2, parts.size - 1).joinToString("_") else ""
                        val eval = SpeechQualityEvaluator.evaluate(wf, 250f)
                        CapsuleWordEntry(
                            seqPos = parsedSeq,
                            text = wordText,
                            remark = remark,
                            wavFileName = wf.name,
                            durationMs = eval.totalDurationMs.toLong().coerceAtLeast(100L),
                            qualityStatus = eval.primaryStatus,
                            avgRms = eval.avgSpeechRms,
                            peakAmplitude = eval.peakAmplitude,
                            recordedAtMs = wf.lastModified()
                        )
                    }.sortedBy { it.seqPos }
                }
                if (entries.isEmpty()) error(S.wireless.capsuleNoEntriesError)

                CapsuleReadSnapshot(
                    origProjName = origProjName,
                    origSpkName = origSpkName,
                    spkGender = spkGender,
                    spkAge = spkAge,
                    spkDialect = spkDialect,
                    updatedAt = updatedAt,
                    entries = entries
                )
            }

            // Reuse exact matching local speaker if present, otherwise create an independent speaker profile
            val existingSpeakers = repository.allSpeakers.firstOrNull().orEmpty()
            val targetSpeakerId = existingSpeakers.find {
                it.name == snap.origSpkName && (snap.spkDialect.isBlank() || it.dialect == snap.spkDialect)
            }?.id ?: repository.createSpeaker(
                name = snap.origSpkName,
                gender = snap.spkGender,
                age = snap.spkAge,
                dialect = snap.spkDialect,
                notes = S.wireless.capsuleImportSourceDesc,
                groupName = ""
            )

            val dateBadge = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(snap.updatedAt))
            val newProjectName = "${snap.origProjName} ($dateBadge)"
            val parsedWords = snap.entries.map { e ->
                ParsedWord(
                    text = e.text.ifBlank { S.wireless.capsuleWordFallback.withArgs("index" to (e.seqPos + 1)) },
                    remark = e.remark,
                    groupName = e.groupName
                )
            }

            val newProjectId = repository.createProjectWithParsedWords(
                name = newProjectName,
                description = S.wireless.capsuleImportSourceDesc,
                parsedWords = parsedWords,
                speakerId = targetSpeakerId,
                context = context
            )

            val createdWords = repository.getWordsForProjectSync(newProjectId).sortedBy { it.originalIndex }
            val projectAudioDir = File(context.getExternalFilesDir(null), "project_$newProjectId").apply { mkdirs() }

            data class CopiedRecording(
                val wordId: Long,
                val dstName: String,
                val durationMs: Long,
                val qualityStatus: String,
                val avgRms: Float,
                val peakAmplitude: Int
            )

            // Copy capsule WAV files into projectAudioDir under readLock (synchronously, before DB suspend writes)
            val copiedRecordings = rwLock.readLock().withLock {
                val list = ArrayList<CopiedRecording>()
                snap.entries.forEachIndexed { idx, entry ->
                    val wordEntity = createdWords.getOrNull(idx) ?: return@forEachIndexed
                    if (entry.wavFileName.isNotBlank()) {
                        val srcWav = resolveSafeWavInDir(wavDir, entry.wavFileName)
                        if (srcWav != null && srcWav.length() > 44L) {
                            val ts = if (entry.recordedAtMs > 0L) entry.recordedAtMs else System.currentTimeMillis()
                            val dstName = "word_${wordEntity.id}_speaker_${targetSpeakerId}_$ts.wav"
                            val dstWav = File(projectAudioDir, dstName)
                            srcWav.copyTo(dstWav, overwrite = true)
                            list.add(
                                CopiedRecording(
                                    wordId = wordEntity.id,
                                    dstName = dstName,
                                    durationMs = entry.durationMs.coerceAtLeast(100L),
                                    qualityStatus = entry.qualityStatus ?: "正常",
                                    avgRms = entry.avgRms,
                                    peakAmplitude = entry.peakAmplitude
                                )
                            )
                        }
                    }
                }
                list
            }

            val now = System.currentTimeMillis()
            val stagedNotes = ArrayList<SpeakerWordNote>()
            snap.entries.forEachIndexed { idx, entry ->
                val wordEntity = createdWords.getOrNull(idx) ?: return@forEachIndexed
                val cleanNote = entry.speakerNote.trim()
                if (cleanNote.isNotEmpty()) {
                    stagedNotes.add(
                        SpeakerWordNote(
                            wordId = wordEntity.id,
                            speakerId = targetSpeakerId,
                            note = cleanNote,
                            updatedAt = now
                        )
                    )
                }
            }
            val stagedRecordings = copiedRecordings.map { rec ->
                SpeakerRecording(
                    wordId = rec.wordId,
                    speakerId = targetSpeakerId,
                    recordingFile = rec.dstName,
                    durationMs = rec.durationMs,
                    qualityStatus = rec.qualityStatus,
                    avgRms = rec.avgRms,
                    peakAmplitude = rec.peakAmplitude
                )
            }
            if (stagedRecordings.isNotEmpty() || stagedNotes.isNotEmpty()) {
                repository.runInTransaction {
                    repository.saveSpeakerRecordingsAndNotesBatch(stagedRecordings, stagedNotes)
                }
            }

            Result.success(newProjectId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun deleteCapsule(capsuleDir: File): Boolean = withContext(Dispatchers.IO) {
        val rwLock = lockForCapsule(capsuleDir)
        rwLock.writeLock().withLock {
            val key = capsuleKey(capsuleDir)
            dirtyXlsxCapsules.remove(key)
            capsuleStates.remove(key)
            if (!capsuleDir.exists()) return@withContext false
            capsuleDir.deleteRecursively()
        }
    }

    private fun sanitizeSegment(raw: String): String {
        return raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('_')
    }

    private fun escapeCsv(value: String): String {
        if (value.isEmpty()) return ""
        val needsQuotes = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        return if (needsQuotes) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }
}
