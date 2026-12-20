package com.example.data

import android.content.Context
import androidx.room.*
import com.example.i18n.S
import com.example.utils.WordImageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import java.io.File

class ProjectRepository(private val database: AppDatabase) {
    private val projectDao = database.projectDao()
    private val wordDao = database.wordDao()
    private val speakerDao = database.speakerDao()
    private val speakerRecordingDao = database.speakerRecordingDao()
    private val speakerWordNoteDao = database.speakerWordNoteDao()

    val allProjects: Flow<List<Project>> = projectDao.getAllProjects()
    val allSpeakers: Flow<List<Speaker>> = speakerDao.getAllSpeakers()

    suspend fun <R> runInTransaction(block: suspend () -> R): R = database.withTransaction(block)

    fun getWordsForProject(projectId: Long): Flow<List<Word>> {
        return wordDao.getWordsForProject(projectId)
    }

    fun getWordsForProjectWithSpeaker(projectId: Long, speakerId: Long): Flow<List<Word>> {
        return wordDao.getWordsForProjectWithSpeaker(projectId, speakerId)
    }

    suspend fun getWordsForProjectWithSpeakerSync(projectId: Long, speakerId: Long): List<Word> {
        return wordDao.getWordsForProjectWithSpeakerSync(projectId, speakerId)
    }

    suspend fun getWordsForProjectSync(projectId: Long): List<Word> {
        return wordDao.getWordsForProjectSync(projectId)
    }

    fun getProjectWordCounts(projectId: Long): Flow<ProjectCountPair> {
        return combine(
            wordDao.getWordCountFlow(projectId),
            wordDao.getRecordedCountFlow(projectId, 1L)
        ) { total, recorded ->
            ProjectCountPair(totalWords = total, recordedWords = recorded)
        }
    }

    fun getProjectWordCountsForSpeaker(projectId: Long, speakerId: Long): Flow<ProjectCountPair> {
        return combine(
            wordDao.getWordCountFlow(projectId),
            wordDao.getRecordedCountFlow(projectId, speakerId)
        ) { total, recorded ->
            ProjectCountPair(totalWords = total, recordedWords = recorded)
        }
    }

    suspend fun getProjectWordCountsSync(projectId: Long): ProjectCountPair {
        return ProjectCountPair(
            totalWords = wordDao.getWordCount(projectId),
            recordedWords = wordDao.getRecordedCount(projectId, 1L)
        )
    }

    suspend fun getProjectWordCountsForSpeakerSync(projectId: Long, speakerId: Long): ProjectCountPair {
        return ProjectCountPair(
            totalWords = wordDao.getWordCount(projectId),
            recordedWords = wordDao.getRecordedCount(projectId, speakerId)
        )
    }

    suspend fun getRecordedSpeakerIdsInProjectSync(projectId: Long): Set<Long> {
        return LinkedHashSet(speakerRecordingDao.getRecordedSpeakerIdsForProject(projectId))
    }

    /**
     * Batch-loads all recorded speakers' word lists for a project in at most 3 SQLite queries
     * (base words, project recordings, project speaker notes) instead of S+1 per-speaker joins.
     * Preserves exact field values, `originalIndex ASC` word ordering, `speakers` ordering,
     * non-empty `recordingFile` filtering, and explicit clearing of recording fields for
     * unrecorded words to match [WordDao.getWordsForProjectWithSpeakerSync].
     */
    suspend fun getMultiSpeakerWordPairsForProjectSync(
        projectId: Long,
        speakers: List<Speaker>
    ): List<Pair<Speaker, List<Word>>> {
        if (speakers.isEmpty()) return emptyList()

        val baseWords = wordDao.getWordsForProjectSync(projectId)
        if (baseWords.isEmpty()) return emptyList()

        val recordings = speakerRecordingDao.getRecordingsForProject(projectId)
        if (recordings.isEmpty()) return emptyList()

        val recordingsBySpeaker = HashMap<Long, HashMap<Long, SpeakerRecording>>()
        for (rec in recordings) {
            val byWord = recordingsBySpeaker.getOrPut(rec.speakerId) { HashMap() }
            byWord[rec.wordId] = rec
        }

        val qualifyingSpeakers = ArrayList<Speaker>(speakers.size)
        for (spk in speakers) {
            val spkRecs = recordingsBySpeaker[spk.id] ?: continue
            if (spkRecs.values.any { it.recordingFile.isNotEmpty() }) {
                qualifyingSpeakers.add(spk)
            }
        }
        if (qualifyingSpeakers.isEmpty()) return emptyList()

        val notes = speakerWordNoteDao.getNotesForProject(projectId)
        val notesBySpeaker = HashMap<Long, HashMap<Long, String>>()
        for (note in notes) {
            val byWord = notesBySpeaker.getOrPut(note.speakerId) { HashMap() }
            byWord[note.wordId] = note.note
        }

        val result = ArrayList<Pair<Speaker, List<Word>>>(qualifyingSpeakers.size)
        for (spk in qualifyingSpeakers) {
            val spkRecs = recordingsBySpeaker[spk.id]!!
            val spkNotes = notesBySpeaker[spk.id]
            val spkWords = ArrayList<Word>(baseWords.size)
            for (baseWord in baseWords) {
                val rec = spkRecs[baseWord.id]
                val spkNote = spkNotes?.get(baseWord.id) ?: ""
                if (rec != null) {
                    spkWords.add(
                        baseWord.copy(
                            isRecorded = true,
                            recordingFile = rec.recordingFile,
                            recordedAt = rec.recordedAt,
                            durationMs = rec.durationMs,
                            qualityStatus = rec.qualityStatus,
                            avgRms = rec.avgRms,
                            peakAmplitude = rec.peakAmplitude,
                            speakerNote = spkNote
                        )
                    )
                } else {
                    spkWords.add(
                        baseWord.copy(
                            isRecorded = false,
                            recordingFile = null,
                            recordedAt = null,
                            durationMs = 0L,
                            qualityStatus = null,
                            avgRms = 0f,
                            peakAmplitude = 0,
                            speakerNote = spkNote
                        )
                    )
                }
            }
            result.add(spk to spkWords)
        }
        return result
    }

    suspend fun getRecordedSpeakerCountsByWordSync(projectId: Long): Map<Long, Int> {
        val tuples = wordDao.getRecordedSpeakerCountsByWord(projectId)
        if (tuples.isEmpty()) return emptyMap()
        val result = HashMap<Long, Int>(tuples.size * 2)
        for (t in tuples) {
            result[t.wordId] = t.speakerCount
        }
        return result
    }

    suspend fun getRecordedSpeakerCountsForProjectSync(
        projectId: Long,
        speakers: List<Speaker>
    ): List<Pair<Speaker, Int>> {
        if (speakers.isEmpty()) return emptyList()
        val countTuples = wordDao.getSpeakerRecordingCountsForProject(projectId)
        if (countTuples.isEmpty()) return emptyList()
        val countBySpeakerId = HashMap<Long, Int>(countTuples.size * 2)
        for (t in countTuples) {
            if (t.recordedCount > 0) {
                countBySpeakerId[t.speakerId] = t.recordedCount
            }
        }
        if (countBySpeakerId.isEmpty()) return emptyList()
        val result = ArrayList<Pair<Speaker, Int>>(countBySpeakerId.size)
        for (spk in speakers) {
            val count = countBySpeakerId[spk.id] ?: 0
            if (count > 0) {
                result.add(spk to count)
            }
        }
        return result
    }

    suspend fun getProjectMultiSpeakerSummarySync(
        project: Project,
        allSpeakers: List<Speaker>,
        ignoreSpeakerGroups: Boolean = false
    ): ProjectMultiSpeakerSummary {
        val totalWords = wordDao.getWordCount(project.id)
        val countTuples = wordDao.getSpeakerRecordingCountsForProject(project.id)
        val recCountBySpeaker = HashMap<Long, Int>(countTuples.size * 2)
        var totalRecs = 0
        for (t in countTuples) {
            recCountBySpeaker[t.speakerId] = t.recordedCount
            totalRecs += t.recordedCount
        }
        val progressList = mutableListOf<SpeakerProgressInfo>()
        val assignedSet = project.assignedSpeakerIdSet

        for (spk in allSpeakers) {
            val recCount = recCountBySpeaker[spk.id] ?: 0
            if (project.isSpeakerCandidate(spk, recCount, ignoreSpeakerGroups, assignedSet)) {
                progressList.add(
                    SpeakerProgressInfo(
                        speaker = spk,
                        recordedCount = recCount,
                        totalWords = totalWords
                    )
                )
            }
        }
        return ProjectMultiSpeakerSummary(
            totalWords = totalWords,
            totalRecordingsAllSpeakers = totalRecs,
            speakerProgressList = progressList
        )
    }

    /**
     * Batch-computes counts and multi-speaker summaries for ALL projects in just 2 SQL queries
     * instead of O(Projects * Speakers) individual synchronous Room queries.
     */
    suspend fun getAllProjectsDashboardBatchSync(
        projects: List<Project>,
        allSpeakers: List<Speaker>,
        activeSpeakerId: Long?,
        ignoreSpeakerGroups: Boolean = false
    ): Pair<Map<Long, ProjectCountPair>, Map<Long, ProjectMultiSpeakerSummary>> {
        if (projects.isEmpty()) return emptyMap<Long, ProjectCountPair>() to emptyMap()

        val wordCountsByProject = wordDao.getAllProjectWordCounts()
            .associate { it.projectId to it.wordCount }

        val recTuples = wordDao.getAllProjectSpeakerRecordingCounts()
        val recByProjectAndSpeaker = HashMap<Pair<Long, Long>, Int>(recTuples.size * 2)
        val totalRecsByProject = HashMap<Long, Int>()
        for (t in recTuples) {
            recByProjectAndSpeaker[t.projectId to t.speakerId] = t.recordedCount
            totalRecsByProject[t.projectId] = (totalRecsByProject[t.projectId] ?: 0) + t.recordedCount
        }

        val fallbackSpkId = activeSpeakerId ?: 1L
        val countsMap = HashMap<Long, ProjectCountPair>(projects.size * 2)
        val summariesMap = HashMap<Long, ProjectMultiSpeakerSummary>(projects.size * 2)

        for (p in projects) {
            val totalWords = wordCountsByProject[p.id] ?: 0
            val activeRecorded = recByProjectAndSpeaker[p.id to fallbackSpkId] ?: 0
            countsMap[p.id] = ProjectCountPair(totalWords = totalWords, recordedWords = activeRecorded)

            val totalRecs = totalRecsByProject[p.id] ?: 0
            val assignedSet = p.assignedSpeakerIdSet
            val progressList = ArrayList<SpeakerProgressInfo>(allSpeakers.size)
            for (spk in allSpeakers) {
                val recCount = recByProjectAndSpeaker[p.id to spk.id] ?: 0
                if (p.isSpeakerCandidate(spk, recCount, ignoreSpeakerGroups, assignedSet)) {
                    progressList.add(
                        SpeakerProgressInfo(
                            speaker = spk,
                            recordedCount = recCount,
                            totalWords = totalWords
                        )
                    )
                }
            }
            summariesMap[p.id] = ProjectMultiSpeakerSummary(
                totalWords = totalWords,
                totalRecordingsAllSpeakers = totalRecs,
                speakerProgressList = progressList
            )
        }
        return countsMap to summariesMap
    }

    suspend fun getProjectById(id: Long): Project? {
        return projectDao.getProjectById(id)
    }

    suspend fun getAllProjectIdsSync(): List<Long> {
        return projectDao.getAllProjectIdsSync()
    }

    suspend fun getWordById(id: Long): Word? {
        return wordDao.getWordById(id)
    }

    suspend fun getWordByIdWithSpeaker(id: Long, speakerId: Long): Word? {
        return wordDao.getWordByIdWithSpeaker(id, speakerId)
    }

    private val bracketRegex = """^([^\s(（]+)\s*[((（]([^)）]+)[)）]""".toRegex()
    private val whitespaceSplitRegex = Regex("\\s+")

    fun parseWordAndRemark(line: String): Pair<String, String> {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return "" to ""

        val matchResult = bracketRegex.find(trimmed)
        if (matchResult != null) {
            val word = matchResult.groupValues[1].trim()
            val remark = matchResult.groupValues[2].trim()
            return word to remark
        }

        val separators = listOf(",", "，", ":", "：", "-", "/", "\t")
        for (sep in separators) {
            if (trimmed.contains(sep)) {
                val parts = trimmed.split(sep, limit = 2)
                val w = parts[0].trim()
                val r = parts[1].trim()
                if (w.isNotEmpty()) {
                    return w to r
                }
            }
        }

        val spaceParts = trimmed.split(whitespaceSplitRegex, limit = 2)
        if (spaceParts.size == 2) {
            return spaceParts[0].trim() to spaceParts[1].trim()
        }

        return trimmed to ""
    }

    suspend fun createProjectWithParsedWords(
        name: String,
        description: String,
        parsedWords: List<ParsedWord>,
        speakerId: Long = 1L,
        speakerGroupName: String = "",
        enablePicturePrompts: Boolean = false,
        context: Context? = null,
        assignedSpeakerIds: String = ""
    ): Long {
        val normalizedAssigned = formatAssignedSpeakerIds(parseAssignedSpeakerIds(assignedSpeakerIds))
        val project = Project(
            name = name,
            description = description,
            speakerId = speakerId,
            speakerGroupName = if (normalizedAssigned.isNotBlank()) "" else speakerGroupName.trim(),
            enablePicturePrompts = enablePicturePrompts,
            assignedSpeakerIds = normalizedAssigned
        )
        var projectId = -1L
        val stagedTokensToDelete = LinkedHashSet<String>()
        val writtenDestFiles = LinkedHashSet<File>()
        try {
            database.withTransaction {
                projectId = projectDao.insertProject(project)
            }
            if (parsedWords.isEmpty()) {
                return projectId
            }

            val words = withContext(Dispatchers.IO) {
                val projImgDir = context?.let { WordImageManager.getProjectImagesDir(it, projectId) }
                parsedWords.mapIndexed { index, parsed ->
                    val rawPath = parsed.imagePath.trim()
                    val committedImg = if (context != null && rawPath.isNotBlank()) {
                        val committed = WordImageManager.commitImageToProjectSync(
                            context = context,
                            projectId = projectId,
                            rawImagePath = rawPath,
                            deleteStagedSource = false
                        )
                        if (committed.isNotBlank()) {
                            if (rawPath.startsWith(WordImageManager.STAGED_PREFIX)) {
                                stagedTokensToDelete.add(rawPath)
                            }
                            if (projImgDir != null) {
                                writtenDestFiles.add(File(projImgDir, committed))
                            }
                        }
                        committed
                    } else {
                        rawPath
                    }
                    Word(
                        projectId = projectId,
                        text = parsed.text,
                        originalIndex = index,
                        remark = parsed.remark,
                        groupName = parsed.groupName,
                        imagePath = committedImg
                    )
                }
            }

            database.withTransaction {
                wordDao.insertWords(words)
            }
        } catch (t: Throwable) {
            if (projectId > 0L) {
                withContext(NonCancellable) {
                    runCatching { projectDao.deleteProjectById(projectId) }
                    if (context != null) {
                        withContext(Dispatchers.IO) {
                            val projImgDir = WordImageManager.getProjectImagesDir(context, projectId)
                            writtenDestFiles.forEach { f ->
                                if (runCatching { f.delete() }.getOrDefault(false)) {
                                    WordImageManager.invalidatePath(f.absolutePath)
                                }
                            }
                            if (projImgDir.exists() && projImgDir.isDirectory) {
                                projImgDir.listFiles()?.forEach { f ->
                                    if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) {
                                        WordImageManager.invalidatePath(f.absolutePath)
                                    }
                                }
                                if (projImgDir.listFiles().isNullOrEmpty()) {
                                    runCatching { projImgDir.delete() }
                                }
                            }
                            val projDir = projImgDir.parentFile
                            if (projDir != null && projDir.exists() && projDir.isDirectory && projDir.listFiles().isNullOrEmpty()) {
                                runCatching { projDir.delete() }
                            }
                        }
                    }
                }
            }
            throw t
        }

        if (context != null && stagedTokensToDelete.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                stagedTokensToDelete.forEach { token ->
                    WordImageManager.deleteStagedImageSync(context, token)
                }
            }
        }
        return projectId
    }

    suspend fun createProject(
        name: String,
        description: String,
        wordTexts: List<String>,
        speakerId: Long = 1L,
        speakerGroupName: String = "",
        enablePicturePrompts: Boolean = false,
        context: Context? = null,
        assignedSpeakerIds: String = ""
    ): Long {
        val parsed = wordTexts.map { text ->
            val (wText, wRemark) = parseWordAndRemark(text)
            ParsedWord(text = wText, remark = wRemark, groupName = "")
        }
        return createProjectWithParsedWords(
            name = name,
            description = description,
            parsedWords = parsed,
            speakerId = speakerId,
            speakerGroupName = speakerGroupName,
            enablePicturePrompts = enablePicturePrompts,
            context = context,
            assignedSpeakerIds = assignedSpeakerIds
        )
    }

    suspend fun updateProject(project: Project) {
        projectDao.updateProject(project)
    }

    suspend fun updateWord(word: Word) {
        wordDao.updateWord(word)
    }

    suspend fun updateWords(words: List<Word>) {
        if (words.isEmpty()) return
        wordDao.updateWords(words)
    }

    suspend fun insertWords(words: List<Word>) {
        if (words.isEmpty()) return
        wordDao.insertWords(words)
    }

    suspend fun addWordToProject(
        projectId: Long,
        text: String,
        remark: String,
        groupName: String = "",
        imagePath: String = "",
        context: Context? = null
    ): Long {
        val nextIndex = wordDao.getMaxOriginalIndex(projectId) + 1
        val committedImg = if (context != null && imagePath.isNotBlank()) {
            WordImageManager.commitImageToProjectSync(context, projectId, imagePath)
        } else {
            imagePath.trim()
        }
        val newWord = Word(
            projectId = projectId,
            text = text.trim(),
            originalIndex = nextIndex,
            remark = remark.trim(),
            groupName = groupName.trim(),
            imagePath = committedImg
        )
        return wordDao.insertWord(newWord)
    }

    /**
     * Inserts a literary/colloquial or multi-pronunciation variant word immediately after [baseWord],
     * optionally copying [copyFromWavFile] into a fresh recording for [speakerId].
     */
    suspend fun insertVariantWordAfter(
        baseWord: Word,
        variantText: String,
        variantRemark: String,
        copyFromWavFile: File?,
        speakerId: Long?,
        speakerNote: String = "",
        qualityStatus: String? = "正常",
        context: Context
    ): Word? {
        val cleanText = variantText.trim()
        if (cleanText.isEmpty()) return null

        val sourceWav = if (speakerId != null && copyFromWavFile != null) copyFromWavFile else null
        val preEvaluatedCopy = if (sourceWav != null) {
            withContext(Dispatchers.IO) {
                if (sourceWav.exists() && sourceWav.length() > 44L) {
                    com.example.audio.SpeechQualityEvaluator.evaluate(sourceWav)
                } else {
                    null
                }
            }
        } else {
            null
        }

        if (preEvaluatedCopy == null || speakerId == null || sourceWav == null) {
            return database.withTransaction {
                wordDao.shiftOriginalIndicesAfter(baseWord.projectId, baseWord.originalIndex)
                val insertedId = wordDao.insertWord(
                    Word(
                        projectId = baseWord.projectId,
                        text = cleanText,
                        originalIndex = baseWord.originalIndex + 1,
                        remark = variantRemark.trim(),
                        groupName = baseWord.groupName.trim(),
                        imagePath = baseWord.imagePath.trim()
                    )
                )
                if (speakerId != null) {
                    if (speakerNote.isNotBlank()) {
                        saveSpeakerWordNote(insertedId, speakerId, speakerNote)
                    }
                    wordDao.getWordByIdWithSpeaker(insertedId, speakerId) ?: wordDao.getWordById(insertedId)
                } else {
                    wordDao.getWordById(insertedId)
                }
            }
        }

        var insertedId = -1L
        var copiedDestFile: File? = null
        return try {
            database.withTransaction {
                wordDao.shiftOriginalIndicesAfter(baseWord.projectId, baseWord.originalIndex)
                val id = wordDao.insertWord(
                    Word(
                        projectId = baseWord.projectId,
                        text = cleanText,
                        originalIndex = baseWord.originalIndex + 1,
                        remark = variantRemark.trim(),
                        groupName = baseWord.groupName.trim(),
                        imagePath = baseWord.imagePath.trim()
                    )
                )
                if (speakerNote.isNotBlank()) {
                    saveSpeakerWordNote(id, speakerId, speakerNote)
                }
                insertedId = id
            }

            val destName = withContext(Dispatchers.IO) {
                val projDir = File(context.getExternalFilesDir(null), "project_${baseWord.projectId}").apply { mkdirs() }
                val fileName = "word_${insertedId}_speaker_${speakerId}_${System.currentTimeMillis()}.wav"
                val destFile = File(projDir, fileName)
                copiedDestFile = destFile
                sourceWav.copyTo(destFile, overwrite = true)
                fileName
            }

            val durMs = preEvaluatedCopy.totalDurationMs.toLong().coerceAtLeast(100L)
            database.withTransaction {
                saveSpeakerRecording(
                    wordId = insertedId,
                    speakerId = speakerId,
                    recordingFile = destName,
                    durationMs = durMs,
                    qualityStatus = qualityStatus ?: preEvaluatedCopy.primaryStatus,
                    avgRms = preEvaluatedCopy.avgSpeechRms.coerceAtLeast(0f),
                    peakAmplitude = preEvaluatedCopy.peakAmplitude.coerceIn(0, 32767)
                )
                wordDao.getWordByIdWithSpeaker(insertedId, speakerId) ?: wordDao.getWordById(insertedId)
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    runCatching { copiedDestFile?.delete() }
                }
                if (insertedId > 0L) {
                    runCatching {
                        database.withTransaction {
                            wordDao.deleteWordById(insertedId)
                        }
                    }
                }
            }
            throw t
        }
    }

    private fun extractWordIdFromFileName(fileName: String): Long? {
        if (!fileName.startsWith("word_")) return null
        val endIdx = fileName.indexOf('_', startIndex = 5)
        if (endIdx <= 5) return null
        return fileName.substring(5, endIdx).toLongOrNull()
    }

    suspend fun deleteWordFromProject(word: Word, context: Context) {
        val remainingRefs: Set<String>? = database.withTransaction {
            wordDao.deleteWordById(word.id)
            if (word.imagePath.isNotBlank()) {
                wordDao.getWordsForProjectSync(word.projectId)
                    .mapNotNull { it.imagePath.takeIf { p -> p.isNotBlank() } }
                    .toSet()
            } else {
                null
            }
        }
        val projDir = File(context.getExternalFilesDir(null), "project_${word.projectId}")
        if (projDir.exists()) {
            projDir.listFiles()?.forEach { file ->
                if (file.isFile && extractWordIdFromFileName(file.name) == word.id) {
                    runCatching { file.delete() }
                }
            }
        }
        if (remainingRefs != null) {
            WordImageManager.pruneUnreferencedProjectImages(context, word.projectId, remainingRefs)
        }
    }

    suspend fun saveEditedProjectWords(
        project: Project,
        name: String,
        description: String,
        speakerGroupName: String,
        drafts: List<EditableWordDraft>,
        context: Context,
        enablePicturePrompts: Boolean = project.enablePicturePrompts,
        assignedSpeakerIds: String = project.assignedSpeakerIds
    ): Project {
        val normalizedAssigned = formatAssignedSpeakerIds(parseAssignedSpeakerIds(assignedSpeakerIds))
        val updatedProject = project.copy(
            name = name.trim(),
            description = description.trim(),
            speakerGroupName = if (normalizedAssigned.isNotBlank()) "" else speakerGroupName.trim(),
            enablePicturePrompts = enablePicturePrompts,
            assignedSpeakerIds = normalizedAssigned
        )

        val validDrafts = drafts.filter { it.text.isNotBlank() }
        val existingWords = wordDao.getWordsForProjectSync(project.id)
        val existingById = existingWords.associateBy { it.id }
        val claimedExistingIds = HashSet<Long>(existingWords.size * 2)

        validDrafts.forEach { draft ->
            val id = draft.existingWordId
            if (id != null && existingById.containsKey(id)) {
                claimedExistingIds.add(id)
            }
        }

        // Pre-index unclaimed existing words by (group, text) and by (text) for O(1) lookup
        val unclaimedByGroupAndText = HashMap<Pair<String, String>, ArrayDeque<Word>>()
        val unclaimedByText = HashMap<String, ArrayDeque<Word>>()
        for (w in existingWords) {
            if (w.id !in claimedExistingIds) {
                val keyGT = w.groupName.trim() to w.text.trim()
                unclaimedByGroupAndText.getOrPut(keyGT) { ArrayDeque() }.addLast(w)
                unclaimedByText.getOrPut(w.text.trim()) { ArrayDeque() }.addLast(w)
            }
        }

        val resolvedDrafts = validDrafts.map { draft ->
            val cleanText = draft.text.trim()
            val cleanRemark = draft.remark.trim()
            val cleanGroup = draft.groupName.trim()
            val explicitId = draft.existingWordId
            if (explicitId != null && existingById.containsKey(explicitId)) {
                draft.copy(
                    text = cleanText,
                    remark = cleanRemark,
                    groupName = cleanGroup,
                    imagePath = draft.imagePath.trim()
                )
            } else {
                var matchedWord: Word? = null
                val gtQueue = unclaimedByGroupAndText[cleanGroup to cleanText]
                while (gtQueue != null && gtQueue.isNotEmpty()) {
                    val candidate = gtQueue.removeFirst()
                    if (candidate.id !in claimedExistingIds) {
                        matchedWord = candidate
                        break
                    }
                }
                if (matchedWord == null) {
                    val tQueue = unclaimedByText[cleanText]
                    while (tQueue != null && tQueue.isNotEmpty()) {
                        val candidate = tQueue.removeFirst()
                        if (candidate.id !in claimedExistingIds) {
                            matchedWord = candidate
                            break
                        }
                    }
                }
                if (matchedWord != null) {
                    claimedExistingIds.add(matchedWord.id)
                    val mergedImg = draft.imagePath.trim().ifEmpty { matchedWord.imagePath }
                    EditableWordDraft(
                        existingWordId = matchedWord.id,
                        text = cleanText,
                        remark = cleanRemark,
                        groupName = cleanGroup,
                        imagePath = mergedImg
                    )
                } else {
                    EditableWordDraft(
                        existingWordId = null,
                        text = cleanText,
                        remark = cleanRemark,
                        groupName = cleanGroup,
                        imagePath = draft.imagePath.trim()
                    )
                }
            }
        }

        val removedWords = existingWords.filter { it.id !in claimedExistingIds }
        val removedIds = removedWords.map { it.id }

        val wordsToUpdate = ArrayList<Word>(resolvedDrafts.size)
        val wordsToInsert = ArrayList<Word>()
        val activeImageNames = HashSet<String>()

        resolvedDrafts.forEachIndexed { index, draft ->
            val committedImg = if (draft.imagePath.isNotBlank()) {
                WordImageManager.commitImageToProjectSync(context, project.id, draft.imagePath)
            } else {
                ""
            }
            if (committedImg.isNotBlank()) {
                activeImageNames.add(committedImg)
            }
            val existing = draft.existingWordId?.let { existingById[it] }
            if (existing != null) {
                if (existing.text != draft.text ||
                    existing.originalIndex != index ||
                    existing.remark != draft.remark ||
                    existing.groupName != draft.groupName ||
                    existing.imagePath != committedImg
                ) {
                    wordsToUpdate.add(
                        existing.copy(
                            text = draft.text,
                            originalIndex = index,
                            remark = draft.remark,
                            groupName = draft.groupName,
                            imagePath = committedImg
                        )
                    )
                }
            } else {
                wordsToInsert.add(
                    Word(
                        projectId = project.id,
                        text = draft.text,
                        originalIndex = index,
                        remark = draft.remark,
                        groupName = draft.groupName,
                        imagePath = committedImg
                    )
                )
            }
        }

        database.withTransaction {
            projectDao.updateProject(updatedProject)
            if (removedIds.isNotEmpty()) {
                removedIds.chunked(900).forEach { chunk ->
                    wordDao.deleteWordsByIds(chunk)
                }
            }
            if (wordsToUpdate.isNotEmpty()) {
                wordDao.updateWords(wordsToUpdate)
            }
            if (wordsToInsert.isNotEmpty()) {
                wordDao.insertWords(wordsToInsert)
            }
        }

        // Delete removed words' WAV and companion .TextGrid files ONLY AFTER DB commit succeeds
        if (removedIds.isNotEmpty()) {
            val projDir = File(context.getExternalFilesDir(null), "project_${project.id}")
            if (projDir.exists()) {
                val removedIdSet = removedIds.toHashSet()
                projDir.listFiles()?.forEach { file ->
                    val wid = if (file.isFile) extractWordIdFromFileName(file.name) else null
                    if (wid != null && wid in removedIdSet) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
        WordImageManager.pruneUnreferencedProjectImages(context, project.id, activeImageNames)

        return updatedProject
    }

    // Speakers management with groupName support
    suspend fun createSpeaker(
        name: String,
        gender: String,
        age: Int,
        dialect: String,
        notes: String,
        groupName: String = ""
    ): Long {
        val speaker = Speaker(
            name = name,
            gender = gender,
            age = age,
            dialect = dialect,
            notes = notes,
            groupName = normalizeSpeakerGroupsString(groupName)
        )
        return speakerDao.insertSpeaker(speaker)
    }

    suspend fun deleteSpeaker(speakerId: Long) {
        database.withTransaction {
            speakerDao.deleteSpeakerById(speakerId)
            val fallbackSpeakerId = speakerDao.getAllSpeakersSync().firstOrNull()?.id ?: 1L
            val allProjs = projectDao.getAllProjectsSync()
            for (proj in allProjs) {
                val assignedSet = proj.assignedSpeakerIdSet
                val hadAssigned = speakerId in assignedSet
                val hadDefault = proj.speakerId == speakerId
                if (hadAssigned || hadDefault) {
                    val cleanedAssigned = if (hadAssigned) {
                        formatAssignedSpeakerIds(assignedSet.filter { it != speakerId })
                    } else {
                        proj.assignedSpeakerIds
                    }
                    val nextSpeakerId = if (hadDefault) {
                        parseAssignedSpeakerIds(cleanedAssigned).firstOrNull() ?: fallbackSpeakerId
                    } else {
                        proj.speakerId
                    }
                    projectDao.updateProject(
                        proj.copy(
                            assignedSpeakerIds = cleanedAssigned,
                            speakerId = nextSpeakerId
                        )
                    )
                }
            }
        }
    }

    suspend fun deleteSpeakerWithCleanup(speakerId: Long, context: Context) {
        val recordedEntries = speakerRecordingDao.getRecordingEntriesForSpeaker(speakerId)
        deleteSpeaker(speakerId)

        val rootDir = context.getExternalFilesDir(null) ?: return
        for (entry in recordedEntries) {
            val fileName = entry.recordingFile.trim()
            if (fileName.isEmpty()) continue
            val projDir = File(rootDir, "project_${entry.projectId}")
            val wavFile = File(projDir, fileName)
            runCatching { if (wavFile.isFile) wavFile.delete() }
            val stem = fileName.substringBeforeLast('.', fileName)
            val tgFile = File(projDir, "$stem.TextGrid")
            runCatching { if (tgFile.isFile) tgFile.delete() }
        }
        // Also remove any backup takes or sidecars following standard naming for this speaker
        rootDir.listFiles { _, name -> name.startsWith("project_") }?.forEach { projDir ->
            projDir.listFiles { _, name -> name.contains("_speaker_${speakerId}_") }?.forEach { f ->
                runCatching { if (f.isFile) f.delete() }
            }
        }
    }

    suspend fun updateSpeaker(speaker: Speaker) {
        speakerDao.updateSpeaker(speaker)
    }

    suspend fun getSpeakerById(id: Long): Speaker? {
        return speakerDao.getSpeakerById(id)
    }

    // Speaker Recording operations
    suspend fun saveSpeakerRecording(
        wordId: Long,
        speakerId: Long,
        recordingFile: String,
        durationMs: Long,
        qualityStatus: String?,
        avgRms: Float,
        peakAmplitude: Int
    ) {
        val rec = SpeakerRecording(
            wordId = wordId,
            speakerId = speakerId,
            recordingFile = recordingFile,
            durationMs = durationMs,
            qualityStatus = qualityStatus,
            avgRms = avgRms,
            peakAmplitude = peakAmplitude
        )
        speakerRecordingDao.insertRecording(rec)
    }

    suspend fun saveSpeakerRecordingsAndNotesBatch(
        recordings: List<SpeakerRecording>,
        notes: List<SpeakerWordNote> = emptyList()
    ) {
        val cleanedNotes = notes.mapNotNull { note ->
            val clean = note.note.trim()
            if (clean.isEmpty()) {
                null
            } else if (clean == note.note) {
                note
            } else {
                note.copy(note = clean)
            }
        }
        if (recordings.isEmpty() && cleanedNotes.isEmpty()) return
        database.withTransaction {
            if (recordings.isNotEmpty()) {
                speakerRecordingDao.insertRecordings(recordings)
            }
            if (cleanedNotes.isNotEmpty()) {
                speakerWordNoteDao.upsertNotes(cleanedNotes)
            }
        }
    }

    suspend fun deleteSpeakerRecording(wordId: Long, speakerId: Long) {
        speakerRecordingDao.deleteRecording(wordId, speakerId)
    }

    suspend fun deleteSpeakerRecordingsInProject(projectId: Long, speakerId: Long) {
        speakerRecordingDao.deleteRecordingsForSpeakerInProject(projectId, speakerId)
    }

    suspend fun getRecordingFilesForSpeakerInProject(projectId: Long, speakerId: Long): List<String> {
        return speakerRecordingDao.getRecordingFilesForSpeakerInProject(projectId, speakerId)
    }

    suspend fun getRecordingEntriesForSpeaker(speakerId: Long): List<ProjectRecordingEntryTuple> {
        return speakerRecordingDao.getRecordingEntriesForSpeaker(speakerId)
    }

    suspend fun getSpeakerRecording(wordId: Long, speakerId: Long): SpeakerRecording? {
        return speakerRecordingDao.getRecording(wordId, speakerId)
    }

    suspend fun getRecordingsForWord(wordId: Long): List<SpeakerRecording> {
        return speakerRecordingDao.getRecordingsForWord(wordId)
    }

    suspend fun getRecordingsForProject(projectId: Long): List<SpeakerRecording> {
        return speakerRecordingDao.getRecordingsForProject(projectId)
    }

    suspend fun insertRecordings(recordings: List<SpeakerRecording>) {
        if (recordings.isEmpty()) return
        speakerRecordingDao.insertRecordings(recordings)
    }

    suspend fun saveSpeakerWordNote(wordId: Long, speakerId: Long, note: String) {
        val clean = note.trim()
        if (clean.isEmpty()) {
            speakerWordNoteDao.deleteNote(wordId, speakerId)
        } else {
            speakerWordNoteDao.upsertNote(
                SpeakerWordNote(
                    wordId = wordId,
                    speakerId = speakerId,
                    note = clean,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun getSpeakerWordNote(wordId: Long, speakerId: Long): String {
        return speakerWordNoteDao.getNote(wordId, speakerId)?.note ?: ""
    }

    suspend fun getSpeakerNotesMapForWord(wordId: Long): Map<Long, String> {
        return speakerWordNoteDao.getNotesForWord(wordId).associate { it.speakerId to it.note }
    }

    suspend fun getAllProjectRecordingEntries(): List<ProjectRecordingEntryTuple> {
        return speakerRecordingDao.getAllProjectRecordingEntries()
    }

    suspend fun resetProjectRecordings(projectId: Long, context: Context) {
        wordDao.resetProjectRecordings(projectId)
        val projectDir = File(context.getExternalFilesDir(null), "project_$projectId")
        if (projectDir.exists()) {
            projectDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".wav", ignoreCase = true) ||
                        f.name.endsWith(".textgrid", ignoreCase = true))
                ) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    suspend fun deleteProject(projectId: Long, context: Context) {
        val projectDir = File(context.getExternalFilesDir(null), "project_$projectId")
        if (projectDir.exists()) {
            projectDir.deleteRecursively()
        }
        projectDao.deleteProjectById(projectId)
    }

    suspend fun bootstrapDefaultProjectIfNeeded() {
        val existingSpeakers = database.speakerDao().getAllSpeakers().firstOrNull()
        if (existingSpeakers.isNullOrEmpty()) {
            createSpeaker(
                name = S.project.seedSpeakerName,
                gender = S.project.seedSpeakerGender,
                age = 25,
                dialect = S.project.seedSpeakerDialect,
                notes = S.project.seedSpeakerNotes,
                groupName = S.project.seedSpeakerGroup
            )
        }

        val existing = getFirstProjectSync()
        if (existing == null) {
            createProject(
                name = S.project.seedProjectName,
                description = S.project.seedProjectDescription,
                wordTexts = S.project.seedProjectWords,
                speakerGroupName = S.project.seedProjectGroup
            )
        }
    }

    private suspend fun getFirstProjectSync(): Project? {
        val list = database.projectDao().getAllProjects().firstOrNull()
        return list?.firstOrNull()
    }
}
