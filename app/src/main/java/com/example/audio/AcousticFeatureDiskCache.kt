package com.example.audio

import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private object Api26AtomicMove {
    fun move(tmp: File, target: File) {
        val src = tmp.toPath()
        val dst = target.toPath()
        try {
            java.nio.file.Files.move(
                src,
                dst,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            java.nio.file.Files.move(
                src,
                dst,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}

private fun tryReflectiveNioMove(tmp: File, target: File): Boolean {
    return try {
        val fileToPath = File::class.java.getMethod("toPath")
        val srcPath = fileToPath.invoke(tmp)
        val dstPath = fileToPath.invoke(target)
        val pathClass = Class.forName("java.nio.file.Path")
        val copyOptionClass = Class.forName("java.nio.file.CopyOption")
        val stdCopyOptionClass = Class.forName("java.nio.file.StandardCopyOption")
        val replaceExisting = java.lang.Enum.valueOf(stdCopyOptionClass.asSubclass(Enum::class.java), "REPLACE_EXISTING")
        val atomicMove = java.lang.Enum.valueOf(stdCopyOptionClass.asSubclass(Enum::class.java), "ATOMIC_MOVE")
        val filesClass = Class.forName("java.nio.file.Files")
        val copyOptionArrayClass = java.lang.reflect.Array.newInstance(copyOptionClass, 0).javaClass
        val moveMethod = filesClass.getMethod("move", pathClass, pathClass, copyOptionArrayClass)
        val atomicOpts = java.lang.reflect.Array.newInstance(copyOptionClass, 2)
        java.lang.reflect.Array.set(atomicOpts, 0, replaceExisting)
        java.lang.reflect.Array.set(atomicOpts, 1, atomicMove)
        try {
            moveMethod.invoke(null, srcPath, dstPath, atomicOpts)
        } catch (_: Exception) {
            val replaceOpts = java.lang.reflect.Array.newInstance(copyOptionClass, 1)
            java.lang.reflect.Array.set(replaceOpts, 0, replaceExisting)
            moveMethod.invoke(null, srcPath, dstPath, replaceOpts)
        }
        true
    } catch (_: Exception) {
        false
    }
}

/**
 * Replaces [target] with [tmp] atomically while remaining safe on Android minSdk 24-25
 * (where `java.nio.file.Files` does not exist) as well as API 26+ and Desktop JVM.
 */
internal fun atomicWriteFile(target: File, tmp: File) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Api26AtomicMove.move(tmp, target)
        return
    }
    // POSIX rename(2) on Android 7.x atomically replaces target without deleting target first.
    if (tmp.renameTo(target)) {
        return
    }
    // Host JVM unit tests run with mock android.jar (SDK_INT == 0), where Windows File.renameTo fails if target exists.
    if (Build.VERSION.SDK_INT == 0 && tryReflectiveNioMove(tmp, target)) {
        return
    }
    tmp.copyTo(target, overwrite = true)
    tmp.delete()
}

/**
 * Cross-platform (Android + Windows/macOS Desktop) project-scoped binary disk cache for
 * [AcousticAnalyzer.AnalysisResult] and [AcousticAnalyzer.QuickPitchSummary].
 *
 * Stored as a hidden sidecar file inside each project directory (`.phonacq_acoustic_cache_v1.bin`)
 * so it never interferes with `.wav` scanning, Room DB schema migrations, or project exports,
 * and is automatically removed when a project folder is deleted.
 *
 * Every entry key encodes filename, byte length, lastModified timestamp, speaker gender,
 * segment count/labels, and pitch calibration bucket — guaranteeing instant invalidation
 * whenever a word is re-recorded or pitch calibration changes.
 */
object AcousticFeatureDiskCache {

    private const val MAGIC = 0x50414348 // "PACH"
    private const val SCHEMA_VERSION = 6
    private const val CACHE_FILE_NAME = ".phonacq_acoustic_cache_v1.bin"
    private const val MAX_ANALYSIS_ENTRIES_PER_PROJECT = 5000
    private const val MAX_QUICK_PITCH_ENTRIES_PER_PROJECT = 5000
    private const val MAX_CACHED_PROJECT_STORES = 8
    private const val AUTO_FLUSH_DIRTY_THRESHOLD = 24L
    private const val FLUSH_RETRY_BASE_BACKOFF_MS = 2_000L
    private const val FLUSH_RETRY_MAX_BACKOFF_MS = 60_000L

    // Symmetric serialization/deserialization bounds (prevents stream misalignment & OOM on corrupt files)
    private const val MAX_FLOAT_LIST_SIZE = 1_000_000
    private const val MAX_INT_LIST_SIZE = 262_144
    private const val MAX_BOOL_LIST_SIZE = 65_536
    private const val MAX_STRING_LIST_SIZE = 65_536
    private const val MAX_SEGMENTS_SIZE = 65_536
    private const val MAX_TRAJECTORIES_SIZE = 65_536
    private const val MAX_ANCHORS_SIZE = 4_096
    private const val MAX_STRING_BYTES = 16 * 1024 * 1024

    private class ProjectCacheStore(val projDir: File) {
        val analysisMap = ConcurrentHashMap<String, AcousticAnalyzer.AnalysisResult>()
        val quickPitchMap = ConcurrentHashMap<String, AcousticAnalyzer.QuickPitchSummary>()
        val loaded = AtomicBoolean(false)
        val writeVersion = AtomicLong(0L)
        @Volatile
        var flushedVersion: Long = 0L
        @Volatile
        var deleted: Boolean = false
        val flushScheduled = AtomicBoolean(false)
        @Volatile
        var consecutiveFlushFailures: Int = 0
        @Volatile
        var nextFlushRetryAtMs: Long = 0L
        val mapLock = Any()
        val ioLock = Any()
    }

    private val storesLock = Any()
    private val storesByDir = LinkedHashMap<String, ProjectCacheStore>(16, 0.75f, true)
    private val flushThreadSeq = AtomicInteger(1)
    private val flushExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PhonAcq-DiskCacheFlush-${flushThreadSeq.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    internal val diskFlushCountForTest = AtomicLong(0L)
    @Volatile
    internal var beforeFlushWriteHookForTest: ((File) -> Unit)? = null

    internal fun resetTestStats() {
        diskFlushCountForTest.set(0L)
        beforeFlushWriteHookForTest = null
    }

    internal fun awaitIdleForTest(timeoutMs: Long = 5_000L) {
        flushExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    internal fun hasLoadedStoreForTest(projDir: File): Boolean {
        return synchronized(storesLock) {
            storesByDir.containsKey(projDir.absolutePath)
        }
    }

    internal fun analysisEntryCountForTest(projDir: File): Int {
        val store = synchronized(storesLock) { storesByDir[projDir.absolutePath] } ?: return 0
        return store.analysisMap.size
    }

    internal fun quickPitchEntryCountForTest(projDir: File): Int {
        val store = synchronized(storesLock) { storesByDir[projDir.absolutePath] } ?: return 0
        return store.quickPitchMap.size
    }

    fun buildAnalysisKey(
        file: File,
        normGender: String,
        segmentCount: Int,
        pitchMin: Int,
        pitchMax: Int,
        medianDurMs: Int,
        labelSig: String
    ): String {
        return "${file.name}|${file.length()}|${file.lastModified()}|$normGender|$segmentCount|$pitchMin|$pitchMax|$medianDurMs|$labelSig"
    }

    fun buildQuickPitchKey(file: File, normGender: String): String {
        return "${file.name}|${file.length()}|${file.lastModified()}|$normGender"
    }

    fun getAnalysis(file: File, key: String): AcousticAnalyzer.AnalysisResult? {
        val dir = file.parentFile ?: return null
        val store = getLoadedStore(dir) ?: return null
        return store.analysisMap[key]
    }

    fun putAnalysis(file: File, key: String, result: AcousticAnalyzer.AnalysisResult, deferFlush: Boolean = false) {
        val dir = file.parentFile ?: return
        val store = getLoadedStore(dir) ?: return
        if (store.deleted) return
        synchronized(store.mapLock) {
            if (store.deleted) return
            if (store.analysisMap.size >= MAX_ANALYSIS_ENTRIES_PER_PROJECT && !store.analysisMap.containsKey(key)) {
                val evictKey = store.analysisMap.keys.firstOrNull()
                if (evictKey != null) store.analysisMap.remove(evictKey)
            }
            store.analysisMap[key] = result
        }
        val newVer = store.writeVersion.incrementAndGet()
        if (!deferFlush && !store.deleted && (newVer - store.flushedVersion) >= AUTO_FLUSH_DIRTY_THRESHOLD) {
            scheduleAsyncFlush(store)
        }
    }

    internal fun getQuickPitch(file: File, key: String): AcousticAnalyzer.QuickPitchSummary? {
        val dir = file.parentFile ?: return null
        val store = getLoadedStore(dir) ?: return null
        return store.quickPitchMap[key]
    }

    internal fun putQuickPitch(
        file: File,
        key: String,
        summary: AcousticAnalyzer.QuickPitchSummary,
        deferFlush: Boolean = false
    ) {
        val dir = file.parentFile ?: return
        val store = getLoadedStore(dir) ?: return
        if (store.deleted) return
        synchronized(store.mapLock) {
            if (store.deleted) return
            if (store.quickPitchMap.size >= MAX_QUICK_PITCH_ENTRIES_PER_PROJECT && !store.quickPitchMap.containsKey(key)) {
                val evictKey = store.quickPitchMap.keys.firstOrNull()
                if (evictKey != null) store.quickPitchMap.remove(evictKey)
            }
            store.quickPitchMap[key] = summary
        }
        val newVer = store.writeVersion.incrementAndGet()
        if (!deferFlush && !store.deleted && (newVer - store.flushedVersion) >= AUTO_FLUSH_DIRTY_THRESHOLD) {
            scheduleAsyncFlush(store)
        }
    }

    private fun scheduleAsyncFlush(store: ProjectCacheStore) {
        if (store.deleted) return
        if (System.currentTimeMillis() < store.nextFlushRetryAtMs) return
        if (!store.flushScheduled.compareAndSet(false, true)) return
        try {
            flushExecutor.execute {
                runCoalescedAsyncFlush(store)
            }
        } catch (_: Throwable) {
            store.flushScheduled.set(false)
        }
    }

    private fun runCoalescedAsyncFlush(store: ProjectCacheStore) {
        var ownsToken = true
        try {
            while (true) {
                while (!store.deleted && store.writeVersion.get() > store.flushedVersion) {
                    val prevFlushed = store.flushedVersion
                    flushStore(store)
                    if (store.flushedVersion <= prevFlushed) {
                        return
                    }
                }
                ownsToken = false
                store.flushScheduled.set(false)
                if (store.deleted || store.writeVersion.get() <= store.flushedVersion) {
                    return
                }
                if (!store.flushScheduled.compareAndSet(false, true)) {
                    return
                }
                ownsToken = true
            }
        } finally {
            if (ownsToken) {
                store.flushScheduled.set(false)
            }
        }
    }

    /**
     * Atomically flushes any pending entries for [projDir] to disk (write temp -> atomic replace).
     */
    fun flushProject(projDir: File?) {
        if (projDir == null || !projDir.exists() || !projDir.isDirectory) return
        val store = synchronized(storesLock) { storesByDir[projDir.absolutePath] } ?: return
        flushStore(store)
    }

    private fun flushStore(store: ProjectCacheStore) {
        val projDir = store.projDir
        if (!projDir.exists() || !projDir.isDirectory) return
        if (store.deleted || store.writeVersion.get() <= store.flushedVersion) return

        synchronized(store.ioLock) {
            if (store.deleted) return
            val snapVersion = store.writeVersion.get()
            if (snapVersion <= store.flushedVersion) return

            val analysisSnapshot: List<Pair<String, AcousticAnalyzer.AnalysisResult>>
            val qpSnapshot: List<Pair<String, AcousticAnalyzer.QuickPitchSummary>>
            synchronized(store.mapLock) {
                analysisSnapshot = store.analysisMap.entries
                    .asSequence()
                    .take(MAX_ANALYSIS_ENTRIES_PER_PROJECT)
                    .map { it.key to it.value }
                    .toList()
                qpSnapshot = store.quickPitchMap.entries
                    .asSequence()
                    .take(MAX_QUICK_PITCH_ENTRIES_PER_PROJECT)
                    .map { it.key to it.value }
                    .toList()
            }

            val targetFile = File(projDir, CACHE_FILE_NAME)
            val tmpFile = File(projDir, "$CACHE_FILE_NAME.tmp")
            try {
                beforeFlushWriteHookForTest?.invoke(projDir)
                if (store.deleted) return
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), 32768)).use { out ->
                    out.writeInt(MAGIC)
                    out.writeInt(SCHEMA_VERSION)

                    out.writeInt(analysisSnapshot.size)
                    for ((k, v) in analysisSnapshot) {
                        writeString(out, k)
                        writeAnalysisResult(out, v)
                    }

                    out.writeInt(qpSnapshot.size)
                    for ((k, v) in qpSnapshot) {
                        writeString(out, k)
                        writeQuickPitchSummary(out, v)
                    }
                }
                atomicWriteFile(targetFile, tmpFile)
                store.flushedVersion = snapVersion
                store.consecutiveFlushFailures = 0
                store.nextFlushRetryAtMs = 0L
                diskFlushCountForTest.incrementAndGet()
            } catch (_: Exception) {
                val failures = (store.consecutiveFlushFailures + 1).coerceAtMost(30)
                store.consecutiveFlushFailures = failures
                val backoffMs = minOf(
                    FLUSH_RETRY_MAX_BACKOFF_MS,
                    FLUSH_RETRY_BASE_BACKOFF_MS shl (failures - 1).coerceAtMost(5)
                )
                store.nextFlushRetryAtMs = System.currentTimeMillis() + backoffMs
                try {
                    tmpFile.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun clearMemoryIndex() {
        synchronized(storesLock) {
            storesByDir.clear()
        }
    }

    fun deleteProjectCache(projDir: File?) {
        if (projDir == null) return
        val store = synchronized(storesLock) {
            storesByDir.remove(projDir.absolutePath)
        }
        val lock = store?.ioLock ?: Any()
        synchronized(lock) {
            if (store != null) {
                store.deleted = true
                synchronized(store.mapLock) {
                    store.analysisMap.clear()
                    store.quickPitchMap.clear()
                }
                store.flushedVersion = store.writeVersion.get()
            }
            try {
                File(projDir, CACHE_FILE_NAME).delete()
                File(projDir, "$CACHE_FILE_NAME.tmp").delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun getLoadedStore(projDir: File): ProjectCacheStore? {
        if (!projDir.exists() || !projDir.isDirectory) return null
        var evicted: ProjectCacheStore? = null
        val store = synchronized(storesLock) {
            val key = projDir.absolutePath
            val existing = storesByDir[key]
            if (existing != null) {
                existing
            } else {
                val created = ProjectCacheStore(projDir)
                storesByDir[key] = created
                if (storesByDir.size > MAX_CACHED_PROJECT_STORES) {
                    val it = storesByDir.entries.iterator()
                    if (it.hasNext()) {
                        evicted = it.next().value
                        it.remove()
                    }
                }
                created
            }
        }
        val evictedStore = evicted
        if (evictedStore != null && !evictedStore.deleted && evictedStore.writeVersion.get() > evictedStore.flushedVersion) {
            flushStore(evictedStore)
        }
        if (store.loaded.get()) return store
        synchronized(store.ioLock) {
            if (store.loaded.get()) return store
            loadFromDiskLocked(store)
            store.loaded.set(true)
        }
        return store
    }

    private fun loadFromDiskLocked(store: ProjectCacheStore) {
        val file = File(store.projDir, CACHE_FILE_NAME)
        if (!file.exists() || file.length() < 12L) return
        try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 32768)).use { inp ->
                val magic = inp.readInt()
                val version = inp.readInt()
                if (magic != MAGIC || version != SCHEMA_VERSION) {
                    file.delete()
                    return
                }
                val analysisCount = readBoundedCount(inp, MAX_ANALYSIS_ENTRIES_PER_PROJECT, "analysisCount")
                for (i in 0 until analysisCount) {
                    val key = readString(inp)
                    val res = readAnalysisResult(inp)
                    store.analysisMap[key] = res
                }
                val qpCount = readBoundedCount(inp, MAX_QUICK_PITCH_ENTRIES_PER_PROJECT, "qpCount")
                for (i in 0 until qpCount) {
                    val key = readString(inp)
                    val qp = readQuickPitchSummary(inp)
                    store.quickPitchMap[key] = qp
                }
            }
        } catch (_: Exception) {
            // Corrupt or truncated cache: silently drop and recompute on demand
            synchronized(store.mapLock) {
                store.analysisMap.clear()
                store.quickPitchMap.clear()
            }
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun readBoundedCount(inp: DataInputStream, maxCount: Int, fieldName: String): Int {
        val count = inp.readInt()
        if (count < 0 || count > maxCount) {
            throw IOException("Corrupt cached count for $fieldName: $count (max=$maxCount)")
        }
        return count
    }

    private fun writeString(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val writeLen = minOf(bytes.size, MAX_STRING_BYTES)
        out.writeInt(writeLen)
        if (writeLen > 0) {
            out.write(bytes, 0, writeLen)
        }
    }

    private fun readString(inp: DataInputStream): String {
        val len = readBoundedCount(inp, MAX_STRING_BYTES, "stringBytes")
        if (len == 0) return ""
        val bytes = ByteArray(len)
        inp.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun writeFloatList(out: DataOutputStream, list: List<Float>) {
        val count = minOf(list.size, MAX_FLOAT_LIST_SIZE)
        out.writeInt(count)
        for (i in 0 until count) out.writeFloat(list[i])
    }

    private fun readFloatList(inp: DataInputStream): List<Float> {
        val n = readBoundedCount(inp, MAX_FLOAT_LIST_SIZE, "floatList")
        return List(n) { inp.readFloat() }
    }

    private fun writeIntList(out: DataOutputStream, list: List<Int>) {
        val count = minOf(list.size, MAX_INT_LIST_SIZE)
        out.writeInt(count)
        for (i in 0 until count) out.writeInt(list[i])
    }

    private fun readIntList(inp: DataInputStream): List<Int> {
        val n = readBoundedCount(inp, MAX_INT_LIST_SIZE, "intList")
        return List(n) { inp.readInt() }
    }

    private fun writeBoolList(out: DataOutputStream, list: List<Boolean>) {
        val count = minOf(list.size, MAX_BOOL_LIST_SIZE)
        out.writeInt(count)
        for (i in 0 until count) out.writeBoolean(list[i])
    }

    private fun readBoolList(inp: DataInputStream): List<Boolean> {
        val n = readBoundedCount(inp, MAX_BOOL_LIST_SIZE, "boolList")
        return List(n) { inp.readBoolean() }
    }

    private fun writeStringList(out: DataOutputStream, list: List<String>) {
        val count = minOf(list.size, MAX_STRING_LIST_SIZE)
        out.writeInt(count)
        for (i in 0 until count) writeString(out, list[i])
    }

    private fun readStringList(inp: DataInputStream): List<String> {
        val n = readBoundedCount(inp, MAX_STRING_LIST_SIZE, "stringList")
        return List(n) { readString(inp) }
    }

    private fun writeQuickPitchSummary(out: DataOutputStream, summary: AcousticAnalyzer.QuickPitchSummary) {
        out.writeBoolean(summary.isValidVoiced)
        out.writeInt(summary.perSyllableVoicedMs)
        val count = minOf(summary.interiorCorePitches.size, MAX_FLOAT_LIST_SIZE)
        out.writeInt(count)
        for (i in 0 until count) {
            out.writeFloat(summary.interiorCorePitches[i])
        }
    }

    private fun readQuickPitchSummary(inp: DataInputStream): AcousticAnalyzer.QuickPitchSummary {
        val isValid = inp.readBoolean()
        val durMs = inp.readInt()
        val n = readBoundedCount(inp, MAX_FLOAT_LIST_SIZE, "interiorCorePitches")
        val arr = FloatArray(n) { inp.readFloat() }
        return AcousticAnalyzer.QuickPitchSummary(isValid, durMs, arr)
    }

    private fun writeAnalysisResult(out: DataOutputStream, r: AcousticAnalyzer.AnalysisResult) {
        out.writeBoolean(r.isValidVoiced)
        out.writeFloat(r.intensityDbfs)
        out.writeFloat(r.peakDbfs)
        out.writeFloat(r.snrDb)
        out.writeFloat(r.jitterPercent)
        out.writeFloat(r.shimmerPercent)
        out.writeFloat(r.pitchMean)
        out.writeFloat(r.pitchMin)
        out.writeFloat(r.pitchMax)
        writeString(out, r.pitchRange)
        out.writeBoolean(r.isPitchCalibrated)
        writeString(out, r.chaoToneNumbers)
        writeString(out, r.toneCode)
        writeString(out, r.toneDesc)
        writeString(out, r.toneTrajectory)
        writeFloatList(out, r.contourPoints)
        writeFloatList(out, r.rawVoicedPitches)
        writeIntList(out, r.speakerF1)
        writeIntList(out, r.speakerF2)
        out.writeInt(r.segmentCount)
        val segWriteCount = minOf(r.segments.size, MAX_SEGMENTS_SIZE)
        out.writeInt(segWriteCount)
        for (i in 0 until segWriteCount) {
            val seg = r.segments[i]
            out.writeDouble(seg.startSec)
            out.writeDouble(seg.endSec)
            writeString(out, seg.label)
        }
        out.writeInt(r.creakyBreaks)
        out.writeInt(r.voicedDurationMs)
        out.writeInt(r.totalDurationMs)
        writeStringList(out, r.syllableToneNumbers)
        writeIntList(out, r.speakerF3)
        val trajWriteCount = minOf(r.formantTrajectories.size, MAX_TRAJECTORIES_SIZE)
        out.writeInt(trajWriteCount)
        for (ti in 0 until trajWriteCount) {
            val traj = r.formantTrajectories[ti]
            out.writeInt(traj.syllableIndex)
            writeString(out, traj.syllableLabel)
            out.writeInt(traj.vowelType.ordinal)
            val anchorWriteCount = minOf(traj.anchors.size, MAX_ANCHORS_SIZE)
            out.writeInt(anchorWriteCount)
            for (ai in 0 until anchorWriteCount) {
                val a = traj.anchors[ai]
                out.writeFloat(a.normPos)
                out.writeFloat(a.timeSec)
                out.writeInt(a.f1Hz)
                out.writeInt(a.f2Hz)
                out.writeInt(a.f3Hz)
                out.writeFloat(a.confidence)
            }
            out.writeInt(traj.onsetF1)
            out.writeInt(traj.onsetF2)
            out.writeInt(traj.nucleusF1)
            out.writeInt(traj.nucleusF2)
            out.writeInt(traj.nucleusF3)
            out.writeInt(traj.targetF1)
            out.writeInt(traj.targetF2)
            out.writeFloat(traj.barkGlideSpan)
            out.writeFloat(traj.trajectoryAngleDeg)
            writeString(out, traj.trajectorySummary)
        }
        out.writeBoolean(r.isCheckedTone)
        out.writeFloat(r.checkedToneRatio)
        writeBoolList(out, r.syllableCheckedFlags)
        writeBoolList(out, r.syllableNeutralFlags)
        writeIntList(out, r.syllableVoicedMs)
        out.writeBoolean(r.usedAuxDenoiseForF0)
    }

    private fun readAnalysisResult(inp: DataInputStream): AcousticAnalyzer.AnalysisResult {
        val isValidVoiced = inp.readBoolean()
        val intensityDbfs = inp.readFloat()
        val peakDbfs = inp.readFloat()
        val snrDb = inp.readFloat()
        val jitterPercent = inp.readFloat()
        val shimmerPercent = inp.readFloat()
        val pitchMean = inp.readFloat()
        val pitchMin = inp.readFloat()
        val pitchMax = inp.readFloat()
        val pitchRange = readString(inp)
        val isPitchCalibrated = inp.readBoolean()
        val chaoToneNumbers = readString(inp)
        val toneCode = readString(inp)
        val toneDesc = readString(inp)
        val toneTrajectory = readString(inp)
        val contourPoints = readFloatList(inp)
        val rawVoicedPitches = readFloatList(inp)
        val speakerF1 = readIntList(inp)
        val speakerF2 = readIntList(inp)
        val segmentCount = inp.readInt()
        val segCount = readBoundedCount(inp, MAX_SEGMENTS_SIZE, "segments")
        val segments = List(segCount) {
            AcousticAnalyzer.SegmentInterval(
                startSec = inp.readDouble(),
                endSec = inp.readDouble(),
                label = readString(inp)
            )
        }
        val creakyBreaks = inp.readInt()
        val voicedDurationMs = inp.readInt()
        val totalDurationMs = inp.readInt()
        val syllableToneNumbers = readStringList(inp)
        val speakerF3 = readIntList(inp)
        val trajCount = readBoundedCount(inp, MAX_TRAJECTORIES_SIZE, "formantTrajectories")
        val vowelTypes = VowelGlideType.entries
        val formantTrajectories = List(trajCount) {
            val syllableIndex = inp.readInt()
            val syllableLabel = readString(inp)
            val vowelTypeOrd = inp.readInt()
            if (vowelTypeOrd !in vowelTypes.indices) {
                throw IOException("Corrupt cached vowelTypeOrd: $vowelTypeOrd")
            }
            val anchorCount = readBoundedCount(inp, MAX_ANCHORS_SIZE, "anchors")
            val anchors = List(anchorCount) {
                FormantAnchorFrame(
                    normPos = inp.readFloat(),
                    timeSec = inp.readFloat(),
                    f1Hz = inp.readInt(),
                    f2Hz = inp.readInt(),
                    f3Hz = inp.readInt(),
                    confidence = inp.readFloat()
                )
            }
            SyllableFormantTrajectory(
                syllableIndex = syllableIndex,
                syllableLabel = syllableLabel,
                vowelType = vowelTypes[vowelTypeOrd],
                anchors = anchors,
                onsetF1 = inp.readInt(),
                onsetF2 = inp.readInt(),
                nucleusF1 = inp.readInt(),
                nucleusF2 = inp.readInt(),
                nucleusF3 = inp.readInt(),
                targetF1 = inp.readInt(),
                targetF2 = inp.readInt(),
                barkGlideSpan = inp.readFloat(),
                trajectoryAngleDeg = inp.readFloat(),
                trajectorySummary = readString(inp)
            )
        }
        val isCheckedTone = inp.readBoolean()
        val checkedToneRatio = inp.readFloat()
        val syllableCheckedFlags = readBoolList(inp)
        val syllableNeutralFlags = readBoolList(inp)
        val syllableVoicedMs = readIntList(inp)
        val usedAuxDenoiseForF0 = inp.readBoolean()

        return AcousticAnalyzer.AnalysisResult(
            isValidVoiced = isValidVoiced,
            intensityDbfs = intensityDbfs,
            peakDbfs = peakDbfs,
            snrDb = snrDb,
            jitterPercent = jitterPercent,
            shimmerPercent = shimmerPercent,
            pitchMean = pitchMean,
            pitchMin = pitchMin,
            pitchMax = pitchMax,
            pitchRange = pitchRange,
            isPitchCalibrated = isPitchCalibrated,
            chaoToneNumbers = chaoToneNumbers,
            toneCode = toneCode,
            toneDesc = toneDesc,
            toneTrajectory = toneTrajectory,
            contourPoints = contourPoints,
            rawVoicedPitches = rawVoicedPitches,
            speakerF1 = speakerF1,
            speakerF2 = speakerF2,
            segmentCount = segmentCount,
            segments = segments,
            creakyBreaks = creakyBreaks,
            voicedDurationMs = voicedDurationMs,
            totalDurationMs = totalDurationMs,
            syllableToneNumbers = syllableToneNumbers,
            speakerF3 = speakerF3,
            formantTrajectories = formantTrajectories,
            isCheckedTone = isCheckedTone,
            checkedToneRatio = checkedToneRatio,
            syllableCheckedFlags = syllableCheckedFlags,
            syllableNeutralFlags = syllableNeutralFlags,
            syllableVoicedMs = syllableVoicedMs,
            usedAuxDenoiseForF0 = usedAuxDenoiseForF0
        )
    }
}
