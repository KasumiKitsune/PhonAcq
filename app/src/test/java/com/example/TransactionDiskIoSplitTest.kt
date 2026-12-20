package com.example

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ParsedWord
import com.example.data.ProjectRepository
import com.example.utils.WordImageManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TransactionDiskIoSplitTest {

    private fun buildMono16WavBytes(sampleRate: Int = 16000, durationMs: Int = 200, freqHz: Double = 220.0): ByteArray {
        val frames = (sampleRate * durationMs) / 1000
        val dataSize = frames * 2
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
        for (i in 0 until frames) {
            val s = (12000.0 * sin(2.0 * PI * freqHz * i / sampleRate)).toInt().toShort()
            buf.putShort(s)
        }
        return buf.array()
    }

    @Test
    fun `WordImageManager commitImageToProjectSync respects deleteStagedSource false and deleteStagedImageSync cleans up`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val stagingDir = WordImageManager.getDraftStagingDir(app)
        val fileName = "android_stage_${System.nanoTime()}.jpg"
        val stagedFile = File(stagingDir, fileName).apply { writeBytes(ByteArray(2048) { 0x5A }) }
        val token = "${WordImageManager.STAGED_PREFIX}$fileName"
        val projectId = 987654L
        val projDir = File(app.getExternalFilesDir(null), "project_$projectId")
        try {
            val committed = WordImageManager.commitImageToProjectSync(
                context = app,
                projectId = projectId,
                rawImagePath = token,
                deleteStagedSource = false
            )
            assertEquals(fileName, committed)
            assertTrue("Staged source must remain intact when deleteStagedSource=false", stagedFile.exists())
            val dstFile = File(WordImageManager.getProjectImagesDir(app, projectId), fileName)
            assertTrue("Destination image must exist", dstFile.exists() && dstFile.length() == 2048L)

            WordImageManager.deleteStagedImageSync(app, token)
            assertFalse("Staged source must be deleted by deleteStagedImageSync", stagedFile.exists())
        } finally {
            stagedFile.delete()
            projDir.deleteRecursively()
        }
    }

    @Test
    fun `createProjectWithParsedWords and insertVariantWordAfter succeed with split transactions on Android Room`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val stagingDir = WordImageManager.getDraftStagingDir(app)
        val tmpDir = File(app.cacheDir, "android_tx_split_${System.nanoTime()}").apply { mkdirs() }
        var createdProjId: Long? = null
        try {
            val repo = ProjectRepository(db)
            val spkId = repo.createSpeaker("安卓测试人", "女", 29, "杭州", "", "")
            val stagedNames = (0 until 10).map { idx ->
                val name = "android_img_${System.nanoTime()}_%02d.jpg".format(Locale.US, idx)
                File(stagingDir, name).writeBytes(ByteArray(4096) { (it and 0xFF).toByte() })
                name
            }
            val parsedWords = stagedNames.mapIndexed { idx, name ->
                ParsedWord(
                    text = "图$idx",
                    remark = "r$idx",
                    groupName = "G",
                    imagePath = "${WordImageManager.STAGED_PREFIX}$name"
                )
            }

            createdProjId = repo.createProjectWithParsedWords(
                name = "安卓图片项目",
                description = "desc",
                parsedWords = parsedWords,
                speakerId = spkId,
                enablePicturePrompts = true,
                context = app
            )

            val words = repo.getWordsForProjectSync(createdProjId).sortedBy { it.originalIndex }
            assertEquals(10, words.size)
            assertEquals(stagedNames[0], words[0].imagePath)
            assertTrue(stagedNames.all { name -> !File(stagingDir, name).exists() })
            assertTrue(
                stagedNames.all { name ->
                    File(WordImageManager.getProjectImagesDir(app, createdProjId), name).exists()
                }
            )

            val srcWav = File(tmpDir, "source.wav").apply { writeBytes(buildMono16WavBytes()) }
            val variant = repo.insertVariantWordAfter(
                baseWord = words[0],
                variantText = "图0 (白读)",
                variantRemark = "白读备注",
                copyFromWavFile = srcWav,
                speakerId = spkId,
                speakerNote = "白读记音",
                context = app
            )
            assertNotNull(variant)
            assertEquals(1, variant!!.originalIndex)
            assertEquals("白读记音", variant.speakerNote)
            assertTrue(variant.isRecorded)
            assertTrue(File(File(app.getExternalFilesDir(null), "project_$createdProjId"), variant.recordingFile!!).exists())
        } finally {
            createdProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            tmpDir.deleteRecursively()
            db.close()
        }
    }
}
