package com.example.audio

import android.content.Context
import com.example.data.Speaker
import com.example.data.Word
import com.example.i18n.S
import com.example.i18n.withArgs
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.*

data class CorpusAnalysisProgress(
    val completed: Int,
    val total: Int,
    val cacheHits: Int = 0
)

object CorpusPhonologyAnalyzer {

    private val corpusWorkerCount: Int by lazy {
        Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    }

    private val corpusExecutor by lazy {
        Executors.newFixedThreadPool(corpusWorkerCount) { runnable ->
            Thread(runnable, "PhonAcq-Corpus-Worker").apply { isDaemon = true }
        }
    }

    private const val MAX_REPORT_CACHE_ENTRIES = 12

    private data class ReportCacheKey(
        val projectId: Long,
        val speakerId: Long,
        val recordedCount: Int,
        val speakerGender: String,
        val manualMinHz: Int,
        val manualMaxHz: Int,
        val engineMode: String,
        val sigHash: Long
    )

    private fun <K, V> createBoundedLruMap(maxEntries: Int): MutableMap<K, V> {
        return Collections.synchronizedMap(
            object : LinkedHashMap<K, V>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
                    return size > maxEntries
                }
            }
        )
    }

    private val reportCache = createBoundedLruMap<ReportCacheKey, SpeakerCorpusPhonologyReport>(MAX_REPORT_CACHE_ENTRIES)
    private val latestReportByProjectSpeaker = createBoundedLruMap<String, SpeakerCorpusPhonologyReport>(MAX_REPORT_CACHE_ENTRIES)

    private val singleFlightExecutor by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "PhonAcq-Corpus-Coordinator").apply { isDaemon = true }
        }
    }

    private class InFlightReportTask(
        val cacheKey: ReportCacheKey,
        val projectSpeakerKey: String,
        val requestSeq: Long
    ) {
        val latch = CountDownLatch(1)
        private val progressListeners = ConcurrentHashMap<Long, (CorpusAnalysisProgress) -> Unit>()
        @Volatile var result: SpeakerCorpusPhonologyReport? = null
        @Volatile var aborted: Boolean = false
        @Volatile var finished: Boolean = false
        private var waiters: Int = 1

        @Synchronized
        fun tryJoin(listenerId: Long, onProgress: ((CorpusAnalysisProgress) -> Unit)?): Boolean {
            if (finished || aborted || waiters <= 0) return false
            waiters++
            if (onProgress != null) {
                progressListeners[listenerId] = onProgress
            }
            return true
        }

        @Synchronized
        fun registerInitialListener(listenerId: Long, onProgress: ((CorpusAnalysisProgress) -> Unit)?) {
            if (onProgress != null) {
                progressListeners[listenerId] = onProgress
            }
        }

        @Synchronized
        fun releaseWaiter(listenerId: Long) {
            progressListeners.remove(listenerId)
            waiters--
            if (waiters <= 0 && !finished) {
                aborted = true
            }
        }

        @Synchronized
        fun markFinished(report: SpeakerCorpusPhonologyReport?) {
            result = report
            finished = true
            progressListeners.clear()
            latch.countDown()
        }

        fun isTaskCancelled(): Boolean = aborted || waiters <= 0

        fun dispatchProgress(progress: CorpusAnalysisProgress) {
            if (aborted || finished) return
            for (listener in progressListeners.values) {
                runCatching { listener.invoke(progress) }
            }
        }
    }

    private val inFlightReportTasks = ConcurrentHashMap<ReportCacheKey, InFlightReportTask>()
    private val inFlightProjectSpeakerSeq = ConcurrentHashMap<String, AtomicLong>()
    private val waiterIdGenerator = AtomicLong(0L)
    private val cacheEpoch = AtomicLong(0L)

    private fun mixHash64(acc: Long, value: Long): Long {
        return (acc xor value) * 0x100000001b3L
    }

    private fun mixString64(acc: Long, value: String?): Long {
        var h = mixHash64(acc, (value?.length ?: -1).toLong())
        if (value != null) {
            for (i in 0 until value.length) {
                h = mixHash64(h, value[i].code.toLong())
            }
        }
        return h
    }

    private fun emptyReportStub(
        speakerId: Long,
        speakerName: String,
        medianVoicedDurationMs: Int = 280,
        calibratedPitchRangeHz: Pair<Float, Float>? = null
    ): SpeakerCorpusPhonologyReport {
        return SpeakerCorpusPhonologyReport(
            speakerId = speakerId,
            speakerName = speakerName,
            analyzedCount = 0,
            medianVoicedDurationMs = medianVoicedDurationMs,
            calibratedPitchRangeHz = calibratedPitchRangeHz,
            hasCustomWordGroups = false,
            mergedToneClusters = emptyList(),
            pureAcousticToneClusters = emptyList(),
            wordIdToCanonicalMember = emptyMap(),
            vowelTokens = emptyList(),
            vowelEllipses = emptyList(),
            lobanovValid = false
        )
    }

    private val TONE_GROUP_KEYWORDS = listOf("平", "上", "去", "入", "调", "舒", "促", "阴", "阳", "tone", "Tone")
    private val VOWEL_GROUP_KEYWORDS = listOf("元音", "韵", "摄", "开", "齐", "合", "撮", "鼻", "vowel", "rime")

    fun clearCache() {
        cacheEpoch.incrementAndGet()
        reportCache.clear()
        latestReportByProjectSpeaker.clear()
    }

    fun lookupCachedCanonicalMember(
        projectId: Long,
        speakerId: Long,
        wordId: Long
    ): CanonicalToneMember? {
        val report = latestReportByProjectSpeaker["${projectId}_${speakerId}"] ?: return null
        return report.wordIdToCanonicalMember[wordId]
    }

    fun lookupCachedSpeakerReport(
        projectId: Long,
        speakerId: Long
    ): SpeakerCorpusPhonologyReport? {
        return latestReportByProjectSpeaker["${projectId}_${speakerId}"]
    }

    /**
     * Builds (or retrieves from cache) the complete corpus-level phonology report for one speaker:
     * - Robust speaker pitch range & median duration calibration
     * - Unsupervised agglomerative tone clustering (eliminating one-word-one-tone fragmentation)
     * - Group-guided tone summaries (with automatic detection of whether groups are tone vs rime groups)
     * - +/- 1 sigma tone ribbons & 2 sigma sandhi/misread outlier flags
     * - Dynamic vowel tokens (monophthongs + diphthong/triphthong trajectories), Lobanov Z-scores, and 1 sigma ellipses
     */
    fun buildSpeakerPhonologyReport(
        context: Context,
        projectId: Long,
        speaker: Speaker?,
        words: List<Word>,
        onProgress: ((CorpusAnalysisProgress) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): SpeakerCorpusPhonologyReport {
        val speakerId = speaker?.id ?: -1L
        val speakerName = speaker?.name?.ifBlank { S.common.defaultSpeakerFallback } ?: S.common.defaultSpeakerFallback
        val speakerGender = speaker?.gender
        val normGender = speakerGender?.trim() ?: ""

        val recordedWords = words
            .filter { it.isRecorded && !it.recordingFile.isNullOrEmpty() }
            .sortedBy { it.originalIndex }

        val projDir = File(context.getExternalFilesDir(null), "project_$projectId")
        val sp = context.getSharedPreferences("speaker_prefs", Context.MODE_PRIVATE)
        val pMin = sp.getFloat("pitch_min_$speakerId", -1f)
        val pMax = sp.getFloat("pitch_max_$speakerId", -1f)
        val manualRange = if (pMin > 40f && pMax > pMin + 15f) Pair(pMin, pMax) else null
        val manualMinHz = manualRange?.first?.toInt() ?: -1
        val manualMaxHz = manualRange?.second?.toInt() ?: -1
        val engineMode = AcousticAnalyzer.defaultEngineMode
        val engineModeName = engineMode.name

        val startEpoch = cacheEpoch.get()
        val overrideRev = VowelGlideOverrideStore.overrideRevision.value
        var sigHash = -3750763034362895579L // FNV-1a 64-bit offset basis
        sigHash = mixHash64(sigHash, overrideRev.toLong())
        for (w in recordedWords) {
            val fn = w.recordingFile
            val wavFile = if (!fn.isNullOrEmpty()) File(projDir, fn) else null
            val fileLen = wavFile?.length() ?: 0L
            val fileMod = wavFile?.lastModified() ?: 0L
            sigHash = mixHash64(sigHash, w.id)
            sigHash = mixString64(sigHash, w.text)
            sigHash = mixString64(sigHash, fn)
            sigHash = mixString64(sigHash, w.groupName)
            sigHash = mixHash64(sigHash, fileLen)
            sigHash = mixHash64(sigHash, fileMod)
        }
        val cacheKey = ReportCacheKey(
            projectId = projectId,
            speakerId = speakerId,
            recordedCount = recordedWords.size,
            speakerGender = normGender,
            manualMinHz = manualMinHz,
            manualMaxHz = manualMaxHz,
            engineMode = engineModeName,
            sigHash = sigHash
        )
        val psKey = "${projectId}_${speakerId}"
        reportCache[cacheKey]?.let { cached ->
            if (!isCancelled()) {
                latestReportByProjectSpeaker[psKey] = cached
                onProgress?.invoke(CorpusAnalysisProgress(recordedWords.size, recordedWords.size, recordedWords.size))
            }
            return cached
        }
        if (isCancelled()) {
            return emptyReportStub(speakerId, speakerName, calibratedPitchRangeHz = manualRange)
        }

        val seqGen = inFlightProjectSpeakerSeq.computeIfAbsent(psKey) { AtomicLong(0L) }
        val myListenerId = waiterIdGenerator.incrementAndGet()
        var isOwner = false
        val task = inFlightReportTasks.compute(cacheKey) { _, existing ->
            if (existing != null && existing.tryJoin(myListenerId, onProgress)) {
                existing
            } else {
                isOwner = true
                val created = InFlightReportTask(cacheKey, psKey, seqGen.incrementAndGet())
                created.registerInitialListener(myListenerId, onProgress)
                created
            }
        }!!

        if (isOwner) {
            try {
                singleFlightExecutor.execute {
                    var computed: SpeakerCorpusPhonologyReport? = null
                    try {
                        computed = computeSpeakerPhonologyReportInternal(
                            context = context,
                            projectId = projectId,
                            speakerId = speakerId,
                            speakerName = speakerName,
                            speakerGender = speakerGender,
                            recordedWords = recordedWords,
                            projDir = projDir,
                            manualRange = manualRange,
                            engineMode = engineMode,
                            cacheKey = cacheKey,
                            psKey = psKey,
                            startEpoch = startEpoch,
                            requestSeq = task.requestSeq,
                            seqGen = seqGen,
                            onProgress = { progress -> task.dispatchProgress(progress) },
                            isCancelled = { task.isTaskCancelled() }
                        )
                    } catch (t: Throwable) {
                        if (t is Error) throw t
                    } finally {
                        inFlightReportTasks.remove(cacheKey, task)
                        task.markFinished(computed)
                    }
                }
            } catch (t: Throwable) {
                inFlightReportTasks.remove(cacheKey, task)
                task.markFinished(null)
                if (t is Error) throw t
            }
        }

        var released = false
        try {
            while (!task.latch.await(25L, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) {
                    task.releaseWaiter(myListenerId)
                    released = true
                    return emptyReportStub(speakerId, speakerName, calibratedPitchRangeHz = manualRange)
                }
            }
            if (isCancelled()) {
                task.releaseWaiter(myListenerId)
                released = true
                return emptyReportStub(speakerId, speakerName, calibratedPitchRangeHz = manualRange)
            }
            return task.result ?: emptyReportStub(speakerId, speakerName, calibratedPitchRangeHz = manualRange)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!released) {
                task.releaseWaiter(myListenerId)
                released = true
            }
            return emptyReportStub(speakerId, speakerName, calibratedPitchRangeHz = manualRange)
        } finally {
            if (!released) {
                task.releaseWaiter(myListenerId)
            }
        }
    }

    private fun computeSpeakerPhonologyReportInternal(
        context: Context,
        projectId: Long,
        speakerId: Long,
        speakerName: String,
        speakerGender: String?,
        recordedWords: List<Word>,
        projDir: File,
        manualRange: Pair<Float, Float>?,
        engineMode: AcousticEngineMode,
        cacheKey: ReportCacheKey,
        psKey: String,
        startEpoch: Long,
        requestSeq: Long,
        seqGen: AtomicLong,
        onProgress: (CorpusAnalysisProgress) -> Unit,
        isCancelled: () -> Boolean
    ): SpeakerCorpusPhonologyReport {
        val wasCancelled = AtomicBoolean(false)
        fun checkCancelled(): Boolean {
            if (wasCancelled.get()) return true
            if (isCancelled()) {
                wasCancelled.set(true)
                return true
            }
            return false
        }

        if (checkCancelled()) {
            return emptyReportStub(speakerId, speakerName, calibratedPitchRangeHz = manualRange)
        }

        onProgress.invoke(CorpusAnalysisProgress(0, recordedWords.size, 0))

        val corpusStats = AcousticAnalyzer.resolveSpeakerCorpusStats(
            projDir = projDir,
            speakerId = speakerId,
            speakerGender = speakerGender,
            manualRange = manualRange
        )
        val effectivePitchRange = corpusStats?.pitchRange ?: manualRange
        val medianVoicedMs = corpusStats?.medianVoicedDurationMs ?: 280

        data class AnalyzedToken(
            val word: Word,
            val result: AcousticAnalyzer.AnalysisResult
        )

        val totalCount = recordedWords.size
        val completedCounter = AtomicInteger(0)
        val cacheHitCounter = AtomicInteger(0)
        val lastReportedStep = AtomicInteger(0)
        val reportStride = (totalCount / 24).coerceIn(1, 16)

        fun analyzeSingleWord(w: Word): AnalyzedToken? {
            if (checkCancelled()) return null
            val fn = w.recordingFile ?: return null
            val f = File(projDir, fn)
            if (!f.exists() || f.length() <= 44L) return null
            val parts = AcousticAnalyzer.extractSyllableUnits(w.text)
            val segCount = parts.size.coerceAtLeast(1)
            val wasCached = AcousticAnalyzer.isAnalysisCached(
                file = f,
                speakerGender = speakerGender,
                segmentCount = segCount,
                pitchRange = effectivePitchRange,
                segmentLabels = parts,
                speakerMedianVoicedMs = medianVoicedMs,
                engineMode = engineMode
            )
            if (wasCached) {
                cacheHitCounter.incrementAndGet()
            }
            val res = AcousticAnalyzer.analyzeByGender(
                file = f,
                speakerGender = speakerGender,
                segmentCount = segCount,
                pitchRange = effectivePitchRange,
                segmentLabels = parts,
                speakerMedianVoicedMs = medianVoicedMs,
                engineMode = engineMode,
                deferFlush = true
            )
            if (checkCancelled()) return null
            val done = completedCounter.incrementAndGet()
            if (onProgress != null && (done == totalCount || done - lastReportedStep.get() >= reportStride)) {
                lastReportedStep.set(done)
                onProgress.invoke(CorpusAnalysisProgress(done, totalCount, cacheHitCounter.get()))
            }
            return if (res != null && res.isValidVoiced) AnalyzedToken(w, res) else null
        }

        val analyzedTokens: List<AnalyzedToken> = if (totalCount >= 8 && corpusWorkerCount >= 2) {
            val futures = recordedWords.map { w ->
                corpusExecutor.submit<AnalyzedToken?> { analyzeSingleWord(w) }
            }
            futures.mapNotNull { fut ->
                if (checkCancelled()) {
                    fut.cancel(false)
                    null
                } else {
                    try {
                        fut.get()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        wasCancelled.set(true)
                        null
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        } else {
            val tokens = ArrayList<AnalyzedToken>(totalCount)
            for (w in recordedWords) {
                val tok = analyzeSingleWord(w)
                if (wasCancelled.get()) break
                if (tok != null) tokens.add(tok)
            }
            tokens
        }
        AcousticFeatureDiskCache.flushProject(projDir)
        if (checkCancelled()) {
            return emptyReportStub(speakerId, speakerName, medianVoicedMs, effectivePitchRange)
        }
        onProgress?.invoke(CorpusAnalysisProgress(totalCount, totalCount, cacheHitCounter.get()))

        if (analyzedTokens.isEmpty()) {
            val emptyReport = emptyReportStub(speakerId, speakerName, medianVoicedMs, effectivePitchRange)
            if (!checkCancelled() && cacheEpoch.get() == startEpoch) {
                reportCache[cacheKey] = emptyReport
            }
            return emptyReport
        }

        // For tone system discovery, focus primarily on monosyllabic tokens (or cleanly sliced initial syllable when all tokens are polysyllabic)
        val monosyllabicTokens = analyzedTokens.filter { it.result.segmentCount == 1 && it.result.contourPoints.size >= 5 }
        val toneSourceTokens = monosyllabicTokens.ifEmpty {
            analyzedTokens.filter { it.result.contourPoints.size >= 5 }
        }

        val tokenContourPairs = toneSourceTokens.map { tok ->
            val first5 = tok.result.contourPoints.take(5)
            if (tok.result.segmentCount > 1) {
                val syl1Dur = tok.result.syllableVoicedMs.firstOrNull()?.takeIf { it > 0 }
                    ?: (tok.result.voicedDurationMs / tok.result.segmentCount.coerceAtLeast(1))
                val syl1Chao = tok.result.syllableToneNumbers.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?: tok.result.chaoToneNumbers
                val syl1Checked = tok.result.syllableCheckedFlags.firstOrNull() ?: false
                val syl1MeanHz = if (effectivePitchRange != null && effectivePitchRange.second > effectivePitchRange.first + 10f) {
                    val lMin = log10(effectivePitchRange.first.toDouble().coerceAtLeast(40.0))
                    val lSpan = (log10(effectivePitchRange.second.toDouble()) - lMin).coerceAtLeast(0.08)
                    val avgNorm = first5.average()
                    10.0.pow(lMin + avgNorm * lSpan).toFloat()
                } else {
                    tok.result.pitchMean
                }
                tok.word to tok.result.copy(
                    contourPoints = first5,
                    voicedDurationMs = syl1Dur,
                    pitchMean = syl1MeanHz,
                    chaoToneNumbers = syl1Chao,
                    isCheckedTone = syl1Checked
                )
            } else {
                tok.word to tok.result.copy(contourPoints = first5)
            }
        }

        // 1. Unsupervised Acoustic Phonological Clustering (3..8 canonical tone classes, Smooth vs Checked separated)
        val pureAcousticClusters = clusterToneContoursUnsupervised(
            tokens = tokenContourPairs,
            medianSmoothDurationMs = medianVoicedMs,
            isCalibrated = effectivePitchRange != null,
            isCancelled = ::checkCancelled
        )
        if (checkCancelled()) {
            return emptyReportStub(speakerId, speakerName, medianVoicedMs, effectivePitchRange)
        }

        // 2. Group-Guided Tone Summaries (when custom groups exist)
        val nonBlankGroupCount = tokenContourPairs.count {
            val g = it.first.groupName.trim()
            g.isNotEmpty() && g != "默认组" && g != "未分组" && g != S.common.defaultGroupFallback
        }
        val hasCustomGroups = nonBlankGroupCount >= (tokenContourPairs.size * 0.4f).toInt().coerceAtLeast(1) &&
            tokenContourPairs.map { it.first.groupName.trim().ifEmpty { S.common.defaultGroupFallback } }.distinct().size >= 2

        val byGroupClusters = if (hasCustomGroups) {
            buildGroupToneClusters(
                tokens = tokenContourPairs,
                medianSmoothDurationMs = medianVoicedMs,
                isCalibrated = effectivePitchRange != null
            )
        } else {
            emptyList()
        }

        // Determine whether custom groups actually represent TONE categories (vs RIME/semantic groups)
        val groupsAreToneCoherent = if (byGroupClusters.isNotEmpty()) {
            val namedAsTone = byGroupClusters.count { c ->
                TONE_GROUP_KEYWORDS.any { kw -> c.categoryName.contains(kw) }
            } >= (byGroupClusters.size + 1) / 2
            val avgInternalSpread = byGroupClusters.map { c ->
                c.upperBand1Sigma.zip(c.lowerBand1Sigma).map { (u, l) -> (u - l) * 0.5f }.average()
            }.average()
            namedAsTone || avgInternalSpread <= 0.19
        } else {
            false
        }

        val preferredCanonicalClusters = if (groupsAreToneCoherent && byGroupClusters.isNotEmpty()) {
            byGroupClusters
        } else {
            pureAcousticClusters
        }

        val wordIdToMember = HashMap<Long, CanonicalToneMember>(analyzedTokens.size * 2)
        for (cluster in preferredCanonicalClusters) {
            for (m in cluster.members) {
                wordIdToMember[m.word.id] = m
            }
        }

        // 2B. Polysyllabic Tone Sandhi / Connected Pattern Summary (kept strictly separate from monosyllabic citation tone clusters)
        val polysyllabicTokens = analyzedTokens
            .filter { it.result.segmentCount >= 2 && it.result.contourPoints.size >= 10 }
            .map { it.word to it.result }
        val polysyllabicPatterns = buildPolysyllabicTonePatterns(polysyllabicTokens)

        if (checkCancelled()) {
            return emptyReportStub(speakerId, speakerName, medianVoicedMs, effectivePitchRange)
        }

        // 3. Vowel Space Tokens, Lobanov Z-score Normalization, and 1-Sigma Confidence Ellipses
        val (vowelTokens, vowelEllipses, lobanovValid) = buildNormalizedVowelSpaceAndEllipses(
            context = context,
            projectId = projectId,
            tokens = analyzedTokens.map { it.word to it.result },
            speakerId = speakerId,
            speakerName = speakerName,
            hasCustomGroups = hasCustomGroups
        )

        if (checkCancelled()) {
            return emptyReportStub(speakerId, speakerName, medianVoicedMs, effectivePitchRange)
        }

        val report = SpeakerCorpusPhonologyReport(
            speakerId = speakerId,
            speakerName = speakerName,
            analyzedCount = analyzedTokens.size,
            medianVoicedDurationMs = medianVoicedMs,
            calibratedPitchRangeHz = effectivePitchRange,
            hasCustomWordGroups = hasCustomGroups,
            mergedToneClusters = if (byGroupClusters.isNotEmpty()) byGroupClusters else pureAcousticClusters,
            pureAcousticToneClusters = pureAcousticClusters,
            wordIdToCanonicalMember = wordIdToMember,
            vowelTokens = vowelTokens,
            vowelEllipses = vowelEllipses,
            lobanovValid = lobanovValid,
            polysyllabicTonePatterns = polysyllabicPatterns
        )

        if (!checkCancelled() && cacheEpoch.get() == startEpoch) {
            reportCache[cacheKey] = report
            if (seqGen.get() == requestSeq || !latestReportByProjectSpeaker.containsKey(psKey)) {
                latestReportByProjectSpeaker[psKey] = report
            }
        }
        return report
    }

    private fun toSubscriptIndex(idx1Based: Int): String {
        val subs = charArrayOf('₀', '₁', '₂', '₃', '₄', '₅', '₆', '₇', '₈', '₉')
        return idx1Based.toString().map { ch ->
            if (ch in '0'..'9') subs[ch - '0'] else ch
        }.joinToString("")
    }

    private fun buildPolysyllabicTonePatterns(
        rawTokens: List<Pair<Word, AcousticAnalyzer.AnalysisResult>>
    ): List<PolysyllabicTonePatternGroup> {
        if (rawTokens.isEmpty()) return emptyList()
        val grouped = rawTokens.groupBy { (_, res) ->
            "${res.segmentCount}_${res.chaoToneNumbers.ifBlank { "--" }}"
        }
        return grouped.entries.mapIndexedNotNull { idx, (_, pairs) ->
            if (pairs.isEmpty()) return@mapIndexedNotNull null
            val firstRes = pairs.first().second
            val sylCount = firstRes.segmentCount.coerceAtLeast(2)
            val patternChao = firstRes.chaoToneNumbers.ifBlank {
                firstRes.syllableToneNumbers.joinToString("-")
            }
            val sylMeanContours = ArrayList<List<Float>>(sylCount)
            val sylNeutralFlags = ArrayList<Boolean>(sylCount)
            val sylCheckedFlags = ArrayList<Boolean>(sylCount)

            for (s in 0 until sylCount) {
                val offset = s * 5
                val mean5 = (0..4).map { pt ->
                    val vals = pairs.mapNotNull { (_, r) ->
                        r.contourPoints.getOrNull(offset + pt)
                    }
                    if (vals.isNotEmpty()) vals.average().toFloat().coerceIn(0.02f, 0.98f) else 0.5f
                }
                sylMeanContours.add(mean5)
                val neutralMaj = pairs.count { (_, r) -> r.syllableNeutralFlags.getOrElse(s) { false } } * 2 > pairs.size
                val checkedMaj = !neutralMaj && pairs.count { (_, r) -> r.syllableCheckedFlags.getOrElse(s) { false } } * 2 > pairs.size
                sylNeutralFlags.add(neutralMaj)
                sylCheckedFlags.add(checkedMaj)
            }

            val patternLabel = buildString {
                append(
                    when (sylCount) {
                        2 -> S.acoustics.sandhiPatternDisyllabic
                        3 -> S.acoustics.sandhiPatternTrisyllabic
                        else -> S.acoustics.sandhiPatternPolysyllabic.withArgs("count" to sylCount)
                    }
                )
                if (sylNeutralFlags.any { it }) append(S.acoustics.withNeutralSuffix)
                else if (sylCheckedFlags.any { it }) append(S.acoustics.withCheckedSuffix)
            }

            val members = pairs.map { (w, r) ->
                val labels = r.segments.mapIndexed { sIdx, seg ->
                    seg.label.ifBlank { S.common.syllableFallback.withArgs("index" to sIdx + 1) }
                }
                PolysyllabicTonePatternMember(
                    word = w,
                    patternChao = r.chaoToneNumbers,
                    syllableCount = r.segmentCount,
                    syllableLabels = labels,
                    syllableTones = r.syllableToneNumbers,
                    syllableNeutralFlags = r.syllableNeutralFlags,
                    syllableCheckedFlags = r.syllableCheckedFlags,
                    contourPoints = r.contourPoints,
                    meanF0Hz = r.pitchMean,
                    voicedDurationMs = r.voicedDurationMs
                )
            }.sortedBy { it.word.originalIndex }

            PolysyllabicTonePatternGroup(
                patternKey = "poly_tone_$idx",
                patternChao = patternChao,
                syllableCount = sylCount,
                patternLabel = patternLabel,
                sampleCount = members.size,
                meanSyllableContours = sylMeanContours,
                syllableNeutralFlags = sylNeutralFlags,
                syllableCheckedFlags = sylCheckedFlags,
                exampleWords = members.take(5).map { it.word.text },
                members = members
            )
        }.sortedWith(
            compareByDescending<PolysyllabicTonePatternGroup> { it.sampleCount }
                .thenBy { it.syllableCount }
                .thenBy { it.patternChao }
        )
    }

    /**
     * Builds a cross-speaker normalized vowel comparison report across all recorded speakers of a project.
     */
    fun buildMultiSpeakerComparisonReport(
        context: Context,
        projectId: Long,
        speakerWordPairs: List<Pair<Speaker, List<Word>>>,
        onProgress: ((CorpusAnalysisProgress) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): MultiSpeakerVowelComparisonReport {
        val totalWordsAcrossSpeakers = speakerWordPairs.sumOf { (_, wList) ->
            wList.count { it.isRecorded && !it.recordingFile.isNullOrEmpty() }
        }
        var cumulativeDone = 0
        var cumulativeHits = 0
        val reports = speakerWordPairs.mapNotNull { (spk, wList) ->
            if (isCancelled()) return@mapNotNull null
            val spkRecorded = wList.count { it.isRecorded && !it.recordingFile.isNullOrEmpty() }
            val baseDone = cumulativeDone
            val baseHits = cumulativeHits
            var lastSpkHits = 0
            val r = buildSpeakerPhonologyReport(
                context = context,
                projectId = projectId,
                speaker = spk,
                words = wList,
                onProgress = { p ->
                    lastSpkHits = p.cacheHits
                    onProgress?.invoke(
                        CorpusAnalysisProgress(
                            completed = (baseDone + p.completed).coerceAtMost(totalWordsAcrossSpeakers),
                            total = totalWordsAcrossSpeakers,
                            cacheHits = baseHits + p.cacheHits
                        )
                    )
                },
                isCancelled = isCancelled
            )
            cumulativeDone += spkRecorded
            cumulativeHits += lastSpkHits
            if (r.vowelTokens.isNotEmpty()) r else null
        }
        onProgress?.invoke(CorpusAnalysisProgress(totalWordsAcrossSpeakers, totalWordsAcrossSpeakers, cumulativeHits))
        val allTokens = reports.flatMap { it.vowelTokens }
        // Also compute overall per-speaker vowel space hull/ellipse + per-group ellipses
        val allEllipses = reports.flatMap { it.vowelEllipses }
        val spkMap = speakerWordPairs.associate { it.first.id to it.first }
        return MultiSpeakerVowelComparisonReport(
            speakerReports = reports,
            allNormalizedTokens = allTokens,
            speakerEllipses = allEllipses,
            speakersById = spkMap
        )
    }

    private data class ToneFeatureVec(
        val word: Word,
        val res: AcousticAnalyzer.AnalysisResult,
        val pts: FloatArray,
        val meanLevel: Float,
        val slope: Float,
        val curvature: Float,
        val isChecked: Boolean
    )

    private fun extractToneFeature(
        word: Word,
        res: AcousticAnalyzer.AnalysisResult
    ): ToneFeatureVec {
        val p = FloatArray(5) { idx -> res.contourPoints[idx.coerceAtMost(res.contourPoints.lastIndex)] }
        val meanLvl = 0.12f * p[0] + 0.28f * p[1] + 0.30f * p[2] + 0.22f * p[3] + 0.08f * p[4]
        val slope = ((-2f * p[0]) - p[1] + p[3] + (2f * p[4])) / 10f * 2f
        val curv = ((2f * p[0]) - p[1] - 2f * p[2] - p[3] + (2f * p[4])) / 14f * 2f
        return ToneFeatureVec(
            word = word,
            res = res,
            pts = p,
            meanLevel = meanLvl,
            slope = slope,
            curvature = curv,
            isChecked = res.isCheckedTone
        )
    }

    private fun toneFeatureArray(f: ToneFeatureVec): FloatArray = floatArrayOf(
        f.pts[0], f.pts[1], f.pts[2], f.pts[3], f.pts[4],
        0.85f * f.slope,
        0.55f * f.curvature
    )

    private fun toneFeatureDistance(a: ToneFeatureVec, b: ToneFeatureVec): Float {
        val va = toneFeatureArray(a)
        val vb = toneFeatureArray(b)
        var sq = 0f
        for (i in va.indices) {
            val d = va[i] - vb[i]
            sq += d * d
        }
        return sqrt(sq)
    }

    private fun clusterToneContoursUnsupervised(
        tokens: List<Pair<Word, AcousticAnalyzer.AnalysisResult>>,
        medianSmoothDurationMs: Int,
        isCalibrated: Boolean,
        isCancelled: () -> Boolean = { false }
    ): List<CanonicalToneCluster> {
        if (tokens.isEmpty() || isCancelled()) return emptyList()
        val features = tokens.map { (w, r) -> extractToneFeature(w, r) }
        val featureByWordId = HashMap<Long, ToneFeatureVec>(features.size * 2)
        for (f in features) {
            if (!featureByWordId.containsKey(f.word.id)) {
                featureByWordId[f.word.id] = f
            }
        }

        val smoothFeats = features.filter { !it.isChecked }
        val checkedFeats = features.filter { it.isChecked }

        val smoothPartition = runAgglomerativePartition(
            items = smoothFeats,
            baseMergeDist = 0.42f,
            maxClusters = 6,
            isCancelled = isCancelled
        )
        if (isCancelled()) return emptyList()
        val checkedPartition = runAgglomerativePartition(
            items = checkedFeats,
            baseMergeDist = 0.46f,
            maxClusters = 3,
            isCancelled = isCancelled
        )
        if (isCancelled()) return emptyList()

        val rawClusters = ArrayList<CanonicalToneCluster>()
        smoothPartition.forEachIndexed { idx, group ->
            buildCanonicalClusterFromGroup(
                clusterId = "auto_smooth_$idx",
                explicitCategoryName = null,
                feats = group,
                isCheckedCategory = false,
                medianSmoothDurationMs = medianSmoothDurationMs,
                isCalibrated = isCalibrated
            )?.let { rawClusters.add(it) }
        }
        checkedPartition.forEachIndexed { idx, group ->
            buildCanonicalClusterFromGroup(
                clusterId = "auto_checked_$idx",
                explicitCategoryName = null,
                feats = group,
                isCheckedCategory = true,
                medianSmoothDurationMs = medianSmoothDurationMs,
                isCalibrated = isCalibrated
            )?.let { rawClusters.add(it) }
        }

        // Consolidate any clusters that map to the identical (isCheckedCategory, canonicalChao) toneme
        val mergedByChao = rawClusters.groupBy { "${it.isCheckedCategory}_${it.canonicalChao}" }
        val consolidated = mergedByChao.entries.mapIndexedNotNull { idx, (_, sameClusters) ->
            if (sameClusters.size == 1) {
                sameClusters.first()
            } else {
                val combinedFeats = sameClusters.flatMap { cl ->
                    cl.members.mapNotNull { m -> featureByWordId[m.word.id] }
                }
                buildCanonicalClusterFromGroup(
                    clusterId = "auto_merged_$idx",
                    explicitCategoryName = null,
                    feats = combinedFeats,
                    isCheckedCategory = sameClusters.first().isCheckedCategory,
                    medianSmoothDurationMs = medianSmoothDurationMs,
                    isCalibrated = isCalibrated
                )
            }
        }

        return consolidated.sortedWith(
            compareBy<CanonicalToneCluster> { it.isCheckedCategory }
                .thenByDescending { it.sampleCount }
                .thenByDescending { it.meanF0Hz }
        )
    }

    /**
     * Ward's Minimum-Variance Agglomerative Clustering via exact Nearest-Neighbor Chain (O(N^2) time,
     * O(N) memory) with Penalized Silhouette Auto-K selection.
     * Naturally discovers the true number of tone categories (e.g. 4 in Mandarin, 6 in Cantonese)
     * without fragmenting coarticulated allophones into noisy singleton clusters.
     */
    private fun runAgglomerativePartition(
        items: List<ToneFeatureVec>,
        baseMergeDist: Float,
        maxClusters: Int,
        isCancelled: () -> Boolean = { false }
    ): List<List<ToneFeatureVec>> {
        val n = items.size
        if (n == 0 || isCancelled()) return emptyList()
        if (n == 1) return listOf(items)

        val dim = 7
        val vecs = Array(n) { toneFeatureArray(items[it]) }

        fun euclideanDist(aIdx: Int, bIdx: Int): Float {
            val va = vecs[aIdx]
            val vb = vecs[bIdx]
            var sq = 0f
            for (d in 0 until dim) {
                val diff = va[d] - vb[d]
                sq += diff * diff
            }
            return sqrt(sq)
        }

        // For very small corpora (n < 6), use simple centroid-threshold merging
        if (n < 6) {
            val clusters = MutableList(n) { mutableListOf(it) }
            while (clusters.size > 1) {
                if (isCancelled()) return emptyList()
                var bestI = -1
                var bestJ = -1
                var minD = Float.MAX_VALUE
                for (i in 0 until clusters.size) {
                    for (j in i + 1 until clusters.size) {
                        var sum = 0f
                        for (a in clusters[i]) for (b in clusters[j]) sum += euclideanDist(a, b)
                        val avg = sum / (clusters[i].size * clusters[j].size)
                        if (avg < minD) {
                            minD = avg; bestI = i; bestJ = j
                        }
                    }
                }
                if (bestI >= 0 && (minD <= baseMergeDist || clusters.size > maxClusters)) {
                    clusters[bestI].addAll(clusters[bestJ])
                    clusters.removeAt(bestJ)
                } else {
                    break
                }
            }
            return clusters.map { idxs -> idxs.map { items[it] } }
        }

        // Check if all tokens form a single homogeneous tone class (e.g. a 1-tone practice list)
        val homoThresh = baseMergeDist * 1.15f
        val homoThreshSq = homoThresh * homoThresh
        val globalMean = DoubleArray(dim)
        for (i in 0 until n) {
            val v = vecs[i]
            for (d in 0 until dim) globalMean[d] += v[d].toDouble()
        }
        val invN = 1.0 / n.toDouble()
        for (d in 0 until dim) globalMean[d] *= invN
        var maxRadiusSq = 0.0
        for (i in 0 until n) {
            val v = vecs[i]
            var sq = 0.0
            for (d in 0 until dim) {
                val diff = v[d].toDouble() - globalMean[d]
                sq += diff * diff
            }
            if (sq > maxRadiusSq) maxRadiusSq = sq
        }
        val maxRadius = sqrt(maxRadiusSq)
        var isHomogeneousSingleCluster = maxRadius * 2.0 <= homoThresh.toDouble()
        if (!isHomogeneousSingleCluster && maxRadius <= homoThresh.toDouble()) {
            isHomogeneousSingleCluster = true
            outer@ for (i in 0 until n) {
                if ((i and 63) == 0 && isCancelled()) return emptyList()
                val vi = vecs[i]
                for (j in i + 1 until n) {
                    val vj = vecs[j]
                    var sq = 0f
                    for (d in 0 until dim) {
                        val diff = vi[d] - vj[d]
                        sq += diff * diff
                    }
                    if (sq > homoThreshSq) {
                        isHomogeneousSingleCluster = false
                        break@outer
                    }
                }
            }
        }
        if (isHomogeneousSingleCluster) {
            return listOf(items)
        }

        val upperK = minOf(maxClusters, maxOf(2, n / 2))
        val candidatePartitions = LinkedHashMap<Int, List<List<Int>>>()

        // Exact Nearest-Neighbor Chain Ward Clustering: O(N^2) time, O(N) memory
        val counts = IntArray(n) { 1 }
        val means = DoubleArray(n * dim)
        for (i in 0 until n) {
            val v = vecs[i]
            val base = i * dim
            for (d in 0 until dim) means[base + d] = v[d].toDouble()
        }

        val headMember = IntArray(n) { it }
        val tailMember = IntArray(n) { it }
        val nextMember = IntArray(n) { -1 }

        val activeIds = IntArray(n) { it }
        val activePos = IntArray(n) { it }
        var activeCount = n

        val chain = IntArray(n)
        var chainLen = 0

        fun wardDistSq(a: Int, b: Int): Double {
            val aBase = a * dim
            val bBase = b * dim
            val d0 = means[aBase] - means[bBase]
            val d1 = means[aBase + 1] - means[bBase + 1]
            val d2 = means[aBase + 2] - means[bBase + 2]
            val d3 = means[aBase + 3] - means[bBase + 3]
            val d4 = means[aBase + 4] - means[bBase + 4]
            val d5 = means[aBase + 5] - means[bBase + 5]
            val d6 = means[aBase + 6] - means[bBase + 6]
            val dist2 = d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4 + d5 * d5 + d6 * d6
            val na = counts[a].toDouble()
            val nb = counts[b].toDouble()
            return (na * nb / (na + nb)) * dist2
        }

        fun snapshotActiveClusters(): List<List<Int>> {
            val part = ArrayList<List<Int>>(activeCount)
            for (k in 0 until activeCount) {
                val cid = activeIds[k]
                val list = ArrayList<Int>(counts[cid])
                var cur = headMember[cid]
                while (cur != -1) {
                    list.add(cur)
                    cur = nextMember[cur]
                }
                part.add(list)
            }
            return part
        }

        while (activeCount > 1) {
            if ((activeCount and 31) == 0 && isCancelled()) return emptyList()
            if (activeCount in 2..upperK) {
                candidatePartitions[activeCount] = snapshotActiveClusters()
            }
            if (chainLen == 0) {
                chain[0] = activeIds[0]
                chainLen = 1
            }
            val u = chain[chainLen - 1]
            val prev = if (chainLen >= 2) chain[chainLen - 2] else -1
            var bestId = prev
            var bestDist = if (prev >= 0) wardDistSq(u, prev) else Double.POSITIVE_INFINITY

            for (k in 0 until activeCount) {
                val cand = activeIds[k]
                if (cand == u || cand == prev) continue
                val d = wardDistSq(u, cand)
                if (d < bestDist) {
                    bestDist = d
                    bestId = cand
                }
            }

            if (bestId < 0) break
            if (chainLen >= 2 && bestId == prev) {
                chainLen -= 2
                val keep = minOf(u, prev)
                val drop = maxOf(u, prev)

                val nk = counts[keep].toDouble()
                val nd = counts[drop].toDouble()
                val newCount = counts[keep] + counts[drop]
                val invNew = 1.0 / newCount.toDouble()
                val kBase = keep * dim
                val dBase = drop * dim
                for (d in 0 until dim) {
                    means[kBase + d] = (nk * means[kBase + d] + nd * means[dBase + d]) * invNew
                }
                counts[keep] = newCount

                nextMember[tailMember[keep]] = headMember[drop]
                tailMember[keep] = tailMember[drop]

                val dropPos = activePos[drop]
                val lastId = activeIds[activeCount - 1]
                activeIds[dropPos] = lastId
                activePos[lastId] = dropPos
                activeCount--
            } else {
                chain[chainLen++] = bestId
            }
        }
        if (isCancelled()) return emptyList()

        val maxSilhouetteSamples = 400
        fun penalizedSilhouette(part: List<List<Int>>): Float {
            if (part.size < 2) return -1f
            val sampledClusters: List<IntArray> = if (n <= maxSilhouetteSamples) {
                part.map { it.toIntArray() }
            } else {
                part.map { c ->
                    val target = maxOf(1, kotlin.math.ceil(c.size.toDouble() * maxSilhouetteSamples / n.toDouble()).toInt())
                        .coerceAtMost(c.size)
                    if (target >= c.size) {
                        c.toIntArray()
                    } else {
                        IntArray(target) { sIdx ->
                            val pos = ((sIdx.toLong() * c.size) / target).toInt().coerceIn(0, c.lastIndex)
                            c[pos]
                        }
                    }
                }
            }
            var totalSampled = 0
            for (sc in sampledClusters) totalSampled += sc.size
            if (totalSampled <= 0) return -1f

            var sSum = 0f
            for (ci in sampledClusters.indices) {
                val c = sampledClusters[ci]
                for (idx in c) {
                    val a = if (c.size > 1) {
                        var sumA = 0f
                        for (other in c) if (other != idx) sumA += euclideanDist(idx, other)
                        sumA / (c.size - 1)
                    } else {
                        0f
                    }
                    var b = Float.MAX_VALUE
                    for (cj in sampledClusters.indices) {
                        if (cj == ci) continue
                        val otherC = sampledClusters[cj]
                        var sumB = 0f
                        for (other in otherC) sumB += euclideanDist(idx, other)
                        val avgB = sumB / otherC.size
                        if (avgB < b) b = avgB
                    }
                    val denom = maxOf(a, b, 1e-6f)
                    sSum += (b - a) / denom
                }
            }
            val tinyCount = part.count { c -> (n >= 12 && c.size <= 2) || (n >= 8 && c.size == 1) }
            return (sSum / totalSampled) - 0.06f * tinyCount
        }

        val bestPart = candidatePartitions.values.maxByOrNull { penalizedSilhouette(it) }
            ?: listOf(items.indices.toList())
        return bestPart.map { idxs -> idxs.map { items[it] } }
    }

    private fun buildGroupToneClusters(
        tokens: List<Pair<Word, AcousticAnalyzer.AnalysisResult>>,
        medianSmoothDurationMs: Int,
        isCalibrated: Boolean
    ): List<CanonicalToneCluster> {
        val grouped = tokens.groupBy { it.first.groupName.trim().ifEmpty { S.common.defaultGroupFallback } }
        return grouped.entries.mapIndexedNotNull { idx, (groupName, pairs) ->
            val feats = pairs.map { (w, r) -> extractToneFeature(w, r) }
            val checkedMajority = feats.count { it.isChecked } > feats.size / 2
            buildCanonicalClusterFromGroup(
                clusterId = "group_$idx",
                explicitCategoryName = groupName,
                feats = feats,
                isCheckedCategory = checkedMajority || groupName.contains("入") || groupName.contains("促"),
                medianSmoothDurationMs = medianSmoothDurationMs,
                isCalibrated = isCalibrated
            )
        }
    }

    private fun buildCanonicalClusterFromGroup(
        clusterId: String,
        explicitCategoryName: String?,
        feats: List<ToneFeatureVec>,
        isCheckedCategory: Boolean,
        medianSmoothDurationMs: Int,
        isCalibrated: Boolean
    ): CanonicalToneCluster? {
        if (feats.isEmpty()) return null

        // Compute 15% trimmed mean contour & 1-sigma band so single misread tokens don't distort canonical value
        val meanContour = ArrayList<Float>(5)
        val sdContour = ArrayList<Float>(5)

        for (ptIdx in 0..4) {
            val vals = feats.map { it.pts[ptIdx] }.sorted()
            val trimCnt = if (vals.size >= 7) (vals.size * 0.15f).toInt().coerceAtLeast(1) else 0
            val coreVals = if (vals.size - 2 * trimCnt >= 2) {
                vals.subList(trimCnt, vals.size - trimCnt)
            } else {
                vals
            }
            val avg = coreVals.average().toFloat()
            val variance = vals.map { (it - avg) * (it - avg) }.average().toFloat()
            val sd = sqrt(variance).coerceIn(0.025f, 0.28f)
            meanContour.add(avg)
            sdContour.add(sd)
        }

        val upper1Sigma = (0..4).map { (meanContour[it] + sdContour[it]).coerceIn(0.02f, 0.99f) }
        val lower1Sigma = (0..4).map { (meanContour[it] - sdContour[it]).coerceIn(0.01f, 0.98f) }

        val canonicalQuad = AcousticAnalyzer.classifyContourRobust(
            contourPoints = meanContour,
            isValidVoiced = true,
            isCalibrated = isCalibrated,
            isCheckedTone = isCheckedCategory
        )
        val canonicalChao = canonicalQuad.chaoDigits

        val shapeLabel = describeCanonicalCategoryTitle(canonicalChao, isCheckedCategory)
        val finalCatName = explicitCategoryName ?: "$shapeLabel [$canonicalChao]"

        val avgClusterSd = sdContour.average().toFloat().coerceAtLeast(0.075f)
        val meanF0 = feats.map { it.res.pitchMean }.average().toFloat()
        val avgDurRaw = feats.map { it.res.voicedDurationMs }.average()
        val meanDurMs = (if (avgDurRaw.isFinite()) avgDurRaw.roundToInt() else 180).coerceAtLeast(40)
        val relDurRatio = if (isCheckedCategory) {
            (meanDurMs.toFloat() / medianSmoothDurationMs.coerceAtLeast(180).toFloat()).coerceIn(0.36f, 0.62f)
        } else {
            1.0f
        }

        val members = feats.map { f ->
            var sqSum = 0f
            for (i in 0..4) {
                val diff = f.pts[i] - meanContour[i]
                sqSum += diff * diff
            }
            val rmse = sqrt(sqSum / 5f)
            val devSigma = rmse / avgClusterSd
            val isOutlier = feats.size >= 4 && rmse >= 0.175f && devSigma >= 1.90f
            CanonicalToneMember(
                word = f.word,
                rawChao = f.res.chaoToneNumbers,
                rawToneCode = f.res.toneCode,
                canonicalChao = canonicalChao,
                canonicalCategoryName = finalCatName,
                contourPoints = f.pts.toList(),
                meanF0Hz = f.res.pitchMean,
                voicedDurationMs = f.res.voicedDurationMs,
                isCheckedTone = f.isChecked,
                deviationSigma = devSigma,
                isOutlier = isOutlier
            )
        }.sortedBy { it.deviationSigma }

        // Representative words: pick tokens closest to cluster medoid/mean first!
        val repExamples = members.filter { !it.isOutlier }.ifEmpty { members }
            .take(5)
            .map { it.word.text }

        return CanonicalToneCluster(
            clusterId = clusterId,
            categoryName = finalCatName,
            canonicalChao = canonicalChao,
            toneShapeLabel = shapeLabel,
            isCheckedCategory = isCheckedCategory,
            sampleCount = members.size,
            meanF0Hz = meanF0,
            meanDurationMs = meanDurMs,
            relativeDurationRatio = relDurRatio,
            meanContour = meanContour,
            upperBand1Sigma = upper1Sigma,
            lowerBand1Sigma = lower1Sigma,
            exampleWords = repExamples,
            outlierCount = members.count { it.isOutlier },
            members = members.sortedBy { it.word.originalIndex }
        )
    }

    private fun describeCanonicalCategoryTitle(chao: String, isChecked: Boolean): String {
        if (isChecked) {
            return when {
                chao.length == 1 -> {
                    val d = chao[0].digitToIntOrNull() ?: 3
                    when {
                        d >= 4 -> S.acoustics.checkedHighCat
                        d == 3 -> S.acoustics.checkedMidCat
                        else -> S.acoustics.checkedLowCat
                    }
                }
                chao.first() > chao.last() -> S.acoustics.checkedShortFallCat
                else -> S.acoustics.checkedShortRiseCat
            }
        }
        if (chao.length == 3) {
            val d0 = chao[0].digitToIntOrNull() ?: 3
            val d1 = chao[1].digitToIntOrNull() ?: 2
            return if (d1 < d0) S.acoustics.concaveToneCat else S.acoustics.convexToneCat
        }
        if (chao.length == 2) {
            val d0 = chao[0].digitToIntOrNull() ?: 3
            val d1 = chao[1].digitToIntOrNull() ?: 3
            return when {
                d0 == d1 -> when (d0) {
                    5 -> S.acoustics.highLevelCat
                    4 -> S.acoustics.halfHighLevelCat
                    3 -> S.acoustics.midLevelCat
                    2 -> S.acoustics.halfLowLevelCat
                    else -> S.acoustics.lowLevelCat
                }
                d1 > d0 -> if (d1 >= 4 && d0 >= 3) S.acoustics.highRiseCat else if (d0 <= 2 && d1 <= 3) S.acoustics.lowRiseCat else S.acoustics.riseCat
                else -> if (d0 >= 4 && d1 <= 2) S.acoustics.fullFallCat else if (d0 >= 4) S.acoustics.highFallCat else S.acoustics.lowFallCat
            }
        }
        return S.acoustics.genericToneCat
    }

    private fun buildNormalizedVowelSpaceAndEllipses(
        context: Context,
        projectId: Long,
        tokens: List<Pair<Word, AcousticAnalyzer.AnalysisResult>>,
        speakerId: Long,
        speakerName: String,
        hasCustomGroups: Boolean
    ): Triple<List<NormalizedVowelToken>, List<VowelConfidenceEllipse>, Boolean> {
        data class RawVowelEntry(
            val word: Word,
            val traj: SyllableFormantTrajectory,
            val syllableIndex: Int,
            val wordSyllableCount: Int,
            val isNeutralSyllable: Boolean
        )

        val entries = ArrayList<RawVowelEntry>(tokens.size * 2)
        for ((w, r) in tokens) {
            if (r.formantTrajectories.isNotEmpty()) {
                val totalSyls = maxOf(r.segmentCount, r.formantTrajectories.size)
                r.formantTrajectories.forEachIndexed { idx, traj ->
                    if (traj.nucleusF1 in 180..1080 && traj.nucleusF2 in 500..2950) {
                        val isNeutral = r.syllableNeutralFlags.getOrElse(idx) { false }
                        entries.add(
                            RawVowelEntry(
                                word = w,
                                traj = traj,
                                syllableIndex = idx,
                                wordSyllableCount = totalSyls,
                                isNeutralSyllable = isNeutral
                            )
                        )
                    }
                }
            } else {
                val totalSyls = maxOf(r.segmentCount, r.speakerF1.size)
                val sylUnits = AcousticAnalyzer.extractSyllableUnits(w.text)
                for (idx in 0 until totalSyls) {
                    val f1 = r.speakerF1.getOrNull(idx) ?: 0
                    val f2 = r.speakerF2.getOrNull(idx) ?: 0
                    if (f1 in 180..1080 && f2 in 500..2950) {
                        val sylLbl = r.segments.getOrNull(idx)?.label?.ifBlank { null }
                            ?: sylUnits.getOrNull(idx)
                            ?: w.text.take(2)
                        val isNeutral = r.syllableNeutralFlags.getOrElse(idx) { false }
                        entries.add(
                            RawVowelEntry(
                                word = w,
                                traj = SyllableFormantTrajectory(
                                    syllableIndex = idx,
                                    syllableLabel = sylLbl,
                                    vowelType = VowelGlideType.MONOPHTHONG,
                                    anchors = emptyList(),
                                    onsetF1 = f1,
                                    onsetF2 = f2,
                                    nucleusF1 = f1,
                                    nucleusF2 = f2,
                                    nucleusF3 = r.speakerF3.getOrNull(idx) ?: 0,
                                    targetF1 = f1,
                                    targetF2 = f2,
                                    barkGlideSpan = 0f,
                                    trajectoryAngleDeg = 0f,
                                    trajectorySummary = S.acoustics.monophthongSteadyNucleusSummary.withArgs(
                                        "f1" to f1,
                                        "f2" to f2
                                    )
                                ),
                                syllableIndex = idx,
                                wordSyllableCount = totalSyls,
                                isNeutralSyllable = isNeutral
                            )
                        )
                    }
                }
            }
        }

        if (entries.isEmpty()) return Triple(emptyList(), emptyList(), false)

        // Check whether custom word groups represent VOWEL/RIME groups (tight Bark spread) vs TONE groups
        val useWordGroupsForVowels = if (hasCustomGroups && entries.none { it.wordSyllableCount > 1 }) {
            val byWordGrp = entries.groupBy { it.word.groupName.trim().ifEmpty { S.common.defaultGroupFallback } }
            val namedAsVowel = byWordGrp.keys.count { g ->
                VOWEL_GROUP_KEYWORDS.any { kw -> g.contains(kw) }
            } >= (byWordGrp.size + 1) / 2
            val namedAsTone = byWordGrp.keys.count { g ->
                TONE_GROUP_KEYWORDS.any { kw -> g.contains(kw) }
            } >= (byWordGrp.size + 1) / 2
            val avgBarkSpread = byWordGrp.values.filter { it.size >= 2 }.map { list ->
                val b1m = list.map { PhoneticScaleUtils.hzToBark(it.traj.nucleusF1.toFloat()) }.average()
                val b2m = list.map { PhoneticScaleUtils.hzToBark(it.traj.nucleusF2.toFloat()) }.average()
                sqrt(list.map {
                    val d1 = PhoneticScaleUtils.hzToBark(it.traj.nucleusF1.toFloat()) - b1m
                    val d2 = PhoneticScaleUtils.hzToBark(it.traj.nucleusF2.toFloat()) - b2m
                    d1 * d1 + d2 * d2
                }.average())
            }.average().let { if (it.isNaN()) 99.0 else it }

            namedAsVowel || (!namedAsTone && avgBarkSpread <= 1.75)
        } else {
            false
        }

        // Apply any user-specified Word/Syllable or Rime-Group VowelGlideType overrides using real measured anchors
        val resolvedEntries = entries.map { e ->
            val candidateGroupName = if (useWordGroupsForVowels) {
                e.word.groupName.trim().ifEmpty { S.acoustics.defaultRimeGroupFallback }
            } else {
                assignArticulatoryVowelGroup(e.traj).first
            }
            val forcedType = VowelGlideOverrideStore.resolveEffectiveOverride(
                context = context,
                projectId = projectId,
                wordId = e.word.id,
                syllableIndex = e.syllableIndex,
                groupKeyOrName = candidateGroupName
            )
            if (forcedType != null) {
                e.copy(traj = VowelGlideOverrideStore.applyOverrideToTrajectory(e.traj, forcedType))
            } else {
                e
            }
        }

        // Compute equal-syllable-weighted, 8%-Winsorized speaker Lobanov F1/F2 mean & SD
        // (eliminates 3x diphthong overweighting & protects against single-token LPC outliers without clipping multimodal corners)
        val f1Vals = ArrayList<Float>(resolvedEntries.size * 2)
        val f2Vals = ArrayList<Float>(resolvedEntries.size * 2)
        val wVals = ArrayList<Float>(resolvedEntries.size * 2)
        for (e in resolvedEntries) {
            if (e.isNeutralSyllable && resolvedEntries.size >= 4) continue
            if (e.traj.vowelType == VowelGlideType.MONOPHTHONG) {
                f1Vals.add(e.traj.nucleusF1.toFloat()); f2Vals.add(e.traj.nucleusF2.toFloat()); wVals.add(1.0f)
            } else {
                f1Vals.add(e.traj.nucleusF1.toFloat()); f2Vals.add(e.traj.nucleusF2.toFloat()); wVals.add(0.50f)
                f1Vals.add(e.traj.onsetF1.toFloat());   f2Vals.add(e.traj.onsetF2.toFloat());   wVals.add(0.25f)
                f1Vals.add(e.traj.targetF1.toFloat());  f2Vals.add(e.traj.targetF2.toFloat());  wVals.add(0.25f)
            }
        }
        if (f1Vals.isEmpty()) {
            for (e in resolvedEntries) {
                f1Vals.add(e.traj.nucleusF1.toFloat()); f2Vals.add(e.traj.nucleusF2.toFloat()); wVals.add(1.0f)
            }
        }

        val (meanF1, rawSdF1, meanF2, rawSdF2) = computeWinsorizedWeightedLobanov(f1Vals, f2Vals, wVals)

        val lobanovValid = resolvedEntries.size >= 6 && rawSdF1 >= 45f && rawSdF2 >= 140f
        val sdF1 = if (lobanovValid) rawSdF1 else maxOf(rawSdF1, 130f)
        val sdF2 = if (lobanovValid) rawSdF2 else maxOf(rawSdF2, 420f)

        fun toZ1(f1: Int): Float = ((f1 - meanF1) / sdF1).coerceIn(-2.8f, 2.8f)
        fun toZ2(f2: Int): Float = ((f2 - meanF2) / sdF2).coerceIn(-2.8f, 2.8f)

        // Check broad articulatory coverage (>= 2 corners) before using Lobanov-equivalent Hz for zone assignment
        val hasFrontHighCorner = resolvedEntries.any { toZ1(it.traj.nucleusF1) < -0.35f && toZ2(it.traj.nucleusF2) > 0.35f }
        val hasBackCorner = resolvedEntries.any { toZ2(it.traj.nucleusF2) < -0.45f }
        val hasLowCorner = resolvedEntries.any { toZ1(it.traj.nucleusF1) > 0.45f }
        val useLobanovZones = lobanovValid && ((if (hasFrontHighCorner) 1 else 0) + (if (hasBackCorner) 1 else 0) + (if (hasLowCorner) 1 else 0) >= 2)

        val normalizedTokens = resolvedEntries.map { e ->
            val t = e.traj
            val (grpKey, grpLabel) = if (useWordGroupsForVowels) {
                val g = e.word.groupName.trim().ifEmpty { S.acoustics.defaultRimeGroupFallback }
                "wg_$g" to g
            } else if (useLobanovZones) {
                assignArticulatoryVowelGroup(t, toZ1(t.nucleusF1), toZ2(t.nucleusF2), toZ1(t.onsetF1), toZ2(t.onsetF2))
            } else {
                assignArticulatoryVowelGroup(t)
            }

            val anchorsHz = if (t.anchors.isNotEmpty()) {
                t.anchors.map { it.f1Hz to it.f2Hz }
            } else {
                listOf(t.onsetF1 to t.onsetF2, t.nucleusF1 to t.nucleusF2, t.targetF1 to t.targetF2)
            }
            val anchorsLob = anchorsHz.map { (f1, f2) -> toZ1(f1) to toZ2(f2) }
            val rawSylLbl = t.syllableLabel.ifBlank { e.word.text.take(2) }
            val dispLbl = if (e.wordSyllableCount > 1) {
                "${rawSylLbl.take(2)}${toSubscriptIndex(e.syllableIndex + 1)}"
            } else {
                e.word.text.take(2)
            }

            NormalizedVowelToken(
                word = e.word,
                speakerId = speakerId,
                speakerName = speakerName,
                groupKey = grpKey,
                groupLabel = grpLabel,
                displayLabel = dispLbl,
                vowelType = t.vowelType,
                onsetF1Hz = t.onsetF1,
                onsetF2Hz = t.onsetF2,
                nucleusF1Hz = t.nucleusF1,
                nucleusF2Hz = t.nucleusF2,
                nucleusF3Hz = t.nucleusF3,
                targetF1Hz = t.targetF1,
                targetF2Hz = t.targetF2,
                barkGlideSpan = t.barkGlideSpan,
                trajectorySummary = t.trajectorySummary,
                anchorsHz = anchorsHz,
                z1Onset = toZ1(t.onsetF1),
                z2Onset = toZ2(t.onsetF2),
                z1Nucleus = toZ1(t.nucleusF1),
                z2Nucleus = toZ2(t.nucleusF2),
                z1Target = toZ1(t.targetF1),
                z2Target = toZ2(t.targetF2),
                anchorsLobanov = anchorsLob,
                syllableIndex = e.syllableIndex,
                wordSyllableCount = e.wordSyllableCount,
                syllableLabel = rawSylLbl
            )
        }

        // Fit 1-sigma confidence ellipses primarily for non-neutral steady monophthong clusters (or custom rime groups)
        val nonNeutralIds = resolvedEntries.filter { !it.isNeutralSyllable }
            .map { "${it.word.id}_${it.syllableIndex}" }
            .toHashSet()
        val ellipsePool = normalizedTokens.filter { "${it.word.id}_${it.syllableIndex}" in nonNeutralIds }
            .ifEmpty { normalizedTokens }
        val ellipseSource = if (useWordGroupsForVowels) {
            ellipsePool.groupBy { it.groupKey }
        } else {
            ellipsePool.filter { it.vowelType == VowelGlideType.MONOPHTHONG }.groupBy { it.groupKey }
        }

        val ellipses = ellipseSource.entries.mapNotNull { (gKey, list) ->
            if (list.isEmpty()) return@mapNotNull null
            val gLabel = list.first().groupLabel
            val cF1 = list.map { it.nucleusF1Hz }.average().toFloat()
            val cF2 = list.map { it.nucleusF2Hz }.average().toFloat()

            val barkPts = list.map {
                // X = -Bark(F2) oriented left-front, Y = Bark(F1) oriented top-close
                PhoneticScaleUtils.hzToBark(it.nucleusF2Hz.toFloat()) to
                    PhoneticScaleUtils.hzToBark(it.nucleusF1Hz.toFloat())
            }
            val (cB2, cB1, majBark, minBark, angBark) = computeRobust2DEllipse(barkPts, minAxis = 0.22f, maxAxis = 1.65f)

            val lobPts = list.map { it.z2Nucleus to it.z1Nucleus }
            val (cZ2, cZ1, majLob, minLob, angLob) = computeRobust2DEllipse(lobPts, minAxis = 0.16f, maxAxis = 1.15f)

            // Representative word closest to centroid in Bark space
            val repWord = list.minByOrNull { tok ->
                val d1 = PhoneticScaleUtils.hzToBark(tok.nucleusF1Hz.toFloat()) - cB1
                val d2 = PhoneticScaleUtils.hzToBark(tok.nucleusF2Hz.toFloat()) - cB2
                d1 * d1 + d2 * d2
            }?.word?.text?.take(2) ?: list.first().displayLabel

            VowelConfidenceEllipse(
                groupKey = gKey,
                groupLabel = gLabel,
                speakerId = speakerId,
                speakerName = speakerName,
                sampleCount = list.size,
                representativeWord = repWord,
                centerF1Hz = cF1,
                centerF2Hz = cF2,
                centerBarkF1 = cB1,
                centerBarkF2 = cB2,
                semiMajorBark = majBark,
                semiMinorBark = minBark,
                angleRadBark = angBark,
                centerLobanovZ1 = cZ1,
                centerLobanovZ2 = cZ2,
                semiMajorLobanov = majLob,
                semiMinorLobanov = minLob,
                angleRadLobanov = angLob
            )
        }.sortedByDescending { it.sampleCount }

        return Triple(normalizedTokens, ellipses, lobanovValid)
    }

    private data class LobanovStats4(val meanF1: Float, val sdF1: Float, val meanF2: Float, val sdF2: Float)
    private data class RobustEllipse5(val cx: Float, val cy: Float, val major: Float, val minor: Float, val angleRad: Float)

    private fun computeWinsorizedWeightedLobanov(
        f1Vals: List<Float>,
        f2Vals: List<Float>,
        weights: List<Float>
    ): LobanovStats4 {
        val n = f1Vals.size
        if (n == 0) return LobanovStats4(500f, 130f, 1520f, 420f)
        val a1 = FloatArray(n) { f1Vals[it] }
        val a2 = FloatArray(n) { f2Vals[it] }
        if (n >= 10) {
            val s1 = a1.sortedArray()
            val s2 = a2.sortedArray()
            val loIdx = (n * 0.08).toInt().coerceIn(0, n - 1)
            val hiIdx = (n * 0.92).toInt().coerceIn(loIdx, n - 1)
            val lo1 = s1[loIdx]; val hi1 = s1[hiIdx]
            val lo2 = s2[loIdx]; val hi2 = s2[hiIdx]
            for (i in 0 until n) {
                a1[i] = a1[i].coerceIn(lo1, hi1)
                a2[i] = a2[i].coerceIn(lo2, hi2)
            }
        }
        var wSum = 0.0
        var sum1 = 0.0
        var sum2 = 0.0
        for (i in 0 until n) {
            val w = weights[i].toDouble().coerceAtLeast(1e-6)
            wSum += w
            sum1 += w * a1[i]
            sum2 += w * a2[i]
        }
        val m1 = if (wSum > 0.0 && sum1.isFinite()) (sum1 / wSum).toFloat() else 500f
        val m2 = if (wSum > 0.0 && sum2.isFinite()) (sum2 / wSum).toFloat() else 1520f
        var var1 = 0.0
        var var2 = 0.0
        for (i in 0 until n) {
            val w = weights[i].toDouble().coerceAtLeast(1e-6)
            val d1 = a1[i] - m1
            val d2 = a2[i] - m2
            var1 += w * d1 * d1
            var2 += w * d2 * d2
        }
        val sd1 = if (wSum > 0.0 && var1.isFinite() && var1 >= 0.0) sqrt(var1 / wSum).toFloat() else 130f
        val sd2 = if (wSum > 0.0 && var2.isFinite() && var2 >= 0.0) sqrt(var2 / wSum).toFloat() else 420f
        return LobanovStats4(
            if (m1.isFinite()) m1 else 500f,
            if (sd1.isFinite()) sd1 else 130f,
            if (m2.isFinite()) m2 else 1520f,
            if (sd2.isFinite()) sd2 else 420f
        )
    }

    private fun assignArticulatoryVowelGroup(
        traj: SyllableFormantTrajectory,
        z1Nucleus: Float? = null,
        z2Nucleus: Float? = null,
        z1Onset: Float? = null,
        z2Onset: Float? = null
    ): Pair<String, String> {
        if (traj.vowelType == VowelGlideType.TRIPHTHONG) {
            return "auto_tri" to S.acoustics.vowelAutoTri
        }
        // Vocal-tract-invariant Equivalent Hz when calibrated Lobanov Z-scores are available
        val f1 = if (z1Nucleus != null && z1Nucleus.isFinite()) (500f + z1Nucleus * 175f).coerceIn(200f, 980f).roundToInt() else traj.nucleusF1
        val f2 = if (z2Nucleus != null && z2Nucleus.isFinite()) (1520f + z2Nucleus * 480f).coerceIn(580f, 2700f).roundToInt() else traj.nucleusF2
        val onF1 = if (z1Onset != null && z1Onset.isFinite()) (500f + z1Onset * 175f).coerceIn(200f, 980f).roundToInt() else traj.onsetF1
        val onF2 = if (z2Onset != null && z2Onset.isFinite()) (1520f + z2Onset * 480f).coerceIn(580f, 2700f).roundToInt() else traj.onsetF2

        if (traj.vowelType == VowelGlideType.DIPHTHONG) {
            val dB2 = PhoneticScaleUtils.hzToBark(traj.targetF2.toFloat()) - PhoneticScaleUtils.hzToBark(traj.onsetF2.toFloat())
            val dB1 = PhoneticScaleUtils.hzToBark(traj.targetF1.toFloat()) - PhoneticScaleUtils.hzToBark(traj.onsetF1.toFloat())
            val endFront = dB2 >= 0.65f || traj.targetF2 >= traj.onsetF2 + 180
            val endHigh = dB1 <= -0.50f || traj.targetF1 <= traj.onsetF1 - 90
            return when {
                endHigh && endFront -> "auto_diph_front_up" to S.acoustics.vowelAutoDiphFrontUp
                endHigh && !endFront -> "auto_diph_back_up" to S.acoustics.vowelAutoDiphBackUp
                onF1 < 420 && onF2 >= 1750 -> "auto_diph_ia" to S.acoustics.vowelAutoDiphFrontRising
                onF1 < 440 && onF2 <= 1180 -> "auto_diph_ua" to S.acoustics.vowelAutoDiphBackRising
                else -> "auto_diph_other" to S.acoustics.vowelAutoDiphOther
            }
        }
        return when {
            f1 < 410 && f2 >= 1780 -> "auto_mono_i" to S.acoustics.vowelAutoMonoI
            f1 < 430 && f2 <= 1160 -> "auto_mono_u" to S.acoustics.vowelAutoMonoU
            f1 < 430 -> "auto_mono_high_mid" to S.acoustics.vowelAutoMonoHighMid
            f1 in 410..635 && f2 >= 1720 -> "auto_mono_e" to S.acoustics.vowelAutoMonoE
            f1 in 430..645 && f2 <= 1160 -> "auto_mono_o" to S.acoustics.vowelAutoMonoO
            f1 <= 645 -> "auto_mono_schwa" to S.acoustics.vowelAutoMonoSchwa
            else -> "auto_mono_a" to S.acoustics.vowelAutoMonoA
        }
    }

    /**
     * Huber Iteratively Reweighted (IRLS) robust 2D centroid & 1-sigma covariance ellipse.
     * Prevents single formant-tracking outliers from dragging the cluster centroid or exploding the ellipse area,
     * while remaining identical to classical 2D eigendecomposition on clean clusters.
     */
    private fun computeRobust2DEllipse(
        pts: List<Pair<Float, Float>>,
        minAxis: Float,
        maxAxis: Float
    ): RobustEllipse5 {
        val n = pts.size
        if (n == 0) return RobustEllipse5(0f, 0f, minAxis * 1.25f, minAxis, 0f)
        if (n == 1) return RobustEllipse5(pts[0].first, pts[0].second, minAxis * 1.25f, minAxis, 0f)

        val xs = DoubleArray(n) { pts[it].first.toDouble() }
        val ys = DoubleArray(n) { pts[it].second.toDouble() }
        var cx: Double
        var cy: Double
        var vxx: Double
        var vyy: Double
        var vxy: Double

        if (n < 4) {
            cx = xs.average()
            cy = ys.average()
            var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            for (i in 0 until n) {
                val dx = xs[i] - cx; val dy = ys[i] - cy
                sxx += dx * dx; syy += dy * dy; sxy += dx * dy
            }
            val den = (n - 1).coerceAtLeast(1).toDouble()
            vxx = sxx / den; vyy = syy / den; vxy = sxy / den
        } else {
            val sxs = xs.sortedArray(); val sys = ys.sortedArray()
            cx = sxs[n / 2]; cy = sys[n / 2]
            val madX = xs.map { abs(it - cx) }.sorted()[n / 2] * 1.4826
            val madY = ys.map { abs(it - cy) }.sorted()[n / 2] * 1.4826
            val sx0 = maxOf(0.08, madX)
            val sy0 = maxOf(0.08, madY)
            vxx = sx0 * sx0; vyy = sy0 * sy0; vxy = 0.0
            val cHuber = 1.8
            val w = DoubleArray(n) { 1.0 }

            for (iter in 0 until 4) {
                val det = maxOf(1e-8, vxx * vyy - vxy * vxy)
                val invXX = vyy / det
                val invYY = vxx / det
                val invXY = -vxy / det
                var wSum = 0.0
                var wSqSum = 0.0
                var newCx = 0.0
                var newCy = 0.0
                for (i in 0 until n) {
                    val dx = xs[i] - cx
                    val dy = ys[i] - cy
                    val dm = sqrt(maxOf(0.0, invXX * dx * dx + 2.0 * invXY * dx * dy + invYY * dy * dy))
                    val wi = if (dm <= cHuber) 1.0 else (cHuber / maxOf(dm, 1e-6)).pow(2)
                    w[i] = wi
                    wSum += wi
                    wSqSum += wi * wi
                    newCx += wi * xs[i]
                    newCy += wi * ys[i]
                }
                if (wSum <= 1e-6) break
                cx = newCx / wSum
                cy = newCy / wSum
                val effN = maxOf(1.5, (wSum * wSum) / maxOf(1e-6, wSqSum) - 1.0)
                val scaleDen = maxOf(1e-6, wSum * (effN / (effN + 1.0)))
                var sxx = 0.0; var syy = 0.0; var sxy = 0.0
                for (i in 0 until n) {
                    val dx = xs[i] - cx
                    val dy = ys[i] - cy
                    sxx += w[i] * dx * dx
                    syy += w[i] * dy * dy
                    sxy += w[i] * dx * dy
                }
                vxx = sxx / scaleDen
                vyy = syy / scaleDen
                vxy = sxy / scaleDen
            }
        }

        val trace = vxx + vyy
        val diff = vxx - vyy
        val disc = sqrt((diff * diff + 4.0 * vxy * vxy).coerceAtLeast(0.0))
        val lambda1 = ((trace + disc) * 0.5).coerceAtLeast(0.0)
        val lambda2 = ((trace - disc) * 0.5).coerceAtLeast(0.0)

        // 1.18x corresponds to ~1-sigma 2D coverage halo
        val major = (sqrt(lambda1).toFloat() * 1.18f).coerceIn(minAxis, maxAxis)
        val minor = (sqrt(lambda2).toFloat() * 1.18f).coerceIn(minAxis * 0.85f, major)
        val angle = (0.5 * atan2(2.0 * vxy, diff)).toFloat()
        return RobustEllipse5(cx.toFloat(), cy.toFloat(), major, minor, if (angle.isFinite()) angle else 0f)
    }
}
