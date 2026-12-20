package com.example.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.example.data.ParsedWord
import com.example.i18n.S
import com.example.i18n.withArgs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLDecoder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Cross-platform (Android + Windows Desktop) image storage, normalization, LRU memory cache,
 * and filename-to-word parser for Picture Wordlists ("图片词卡 / 看图发音").
 *
 * Storage conventions:
 * - Draft (unsaved editor) images: `cacheDir/draft_word_images/<fileName>` -> referenced as `"staged:<fileName>"`
 * - Wireless Link cached images:   `cacheDir/link_word_images/<fileName>`  -> referenced as `"link:<fileName>"`
 * - Committed project images:      `externalFilesDir/project_<id>/images/<fileName>` -> stored in `Word.imagePath` as `"<fileName>"`
 */
object WordImageManager {

    const val STAGED_PREFIX = "staged:"
    const val LINK_PREFIX = "link:"
    const val IMAGES_SUBDIR = "images"
    private const val DRAFT_CACHE_SUBDIR = "draft_word_images"
    private const val CAMERA_CAPTURE_SUBDIR = "camera_capture"
    private const val LINK_CACHE_SUBDIR = "link_word_images"
    private const val MAX_DIMENSION_PX = 1280
    private const val JPEG_QUALITY = 85
    private const val MAX_MEMORY_CACHE_BYTES = 48L * 1024L * 1024L // 48 MB hard ceiling
    private const val MIN_MEMORY_CACHE_BYTES = 8L * 1024L * 1024L
    private const val MAX_SOURCE_IMAGE_BYTES = 25 * 1024 * 1024 // 25 MB

    private data class CachedImageEntry(
        val bitmap: ImageBitmap,
        val byteCount: Int
    )

    private val maxMemoryCacheBytes: Int = min(
        MAX_MEMORY_CACHE_BYTES,
        (Runtime.getRuntime().maxMemory() / 6L).coerceAtLeast(MIN_MEMORY_CACHE_BYTES)
    ).toInt()

    private val memoryCacheLock = Any()
    private val memoryCache = object : LruCache<String, CachedImageEntry>(maxMemoryCacheBytes) {
        override fun sizeOf(key: String, value: CachedImageEntry): Int = value.byteCount
    }
    private val cachedKeysByPath = HashMap<String, MutableSet<String>>()
    private val _cacheVersion = MutableStateFlow(0L)
    val cacheVersion: StateFlow<Long> = _cacheVersion.asStateFlow()

    private val LEADING_SEQ_PREFIX_REGEX = Regex(
        """^(?:[(（\[]?\d{1,4}[)）\]]?\s*[-_.、:：\s]+\s*)+"""
    )
    private val GROUP_PREFIX_REGEX = Regex(
        """^(?:【([^】]+)】|\[([^\]]+)])\s*[-_.\s]*"""
    )
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    fun isSupportedImageFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun getDraftStagingDir(context: Context): File =
        File(context.cacheDir, DRAFT_CACHE_SUBDIR).apply { mkdirs() }

    fun getCameraCaptureCacheDir(context: Context): File =
        File(context.cacheDir, CAMERA_CAPTURE_SUBDIR)

    fun getCameraCaptureTempFile(context: Context): File {
        val dir = getCameraCaptureCacheDir(context).apply { mkdirs() }
        return File(dir, "cam_${System.currentTimeMillis()}_${Random.nextInt(1000, 9999)}.jpg")
    }

    fun getLinkImageCacheDir(context: Context): File =
        File(context.cacheDir, LINK_CACHE_SUBDIR).apply { mkdirs() }

    fun getProjectImagesDir(context: Context, projectId: Long): File =
        File(File(context.getExternalFilesDir(null), "project_$projectId"), IMAGES_SUBDIR)

    /**
     * Pure zero-I/O path builder for a stored or staged `imagePath` token.
     * Safe to invoke from main-thread Compose composition without triggering disk `stat()` calls.
     */
    fun buildWordImageFilePath(context: Context, projectId: Long, imagePath: String): File? {
        val clean = imagePath.trim()
        if (clean.isEmpty()) return null
        return when {
            clean.startsWith(STAGED_PREFIX) -> {
                val name = clean.removePrefix(STAGED_PREFIX).substringAfterLast('/').substringAfterLast('\\')
                if (name.isEmpty()) null else File(File(context.cacheDir, DRAFT_CACHE_SUBDIR), name)
            }
            clean.startsWith(LINK_PREFIX) -> {
                val name = clean.removePrefix(LINK_PREFIX).substringAfterLast('/').substringAfterLast('\\')
                if (name.isEmpty()) null else File(File(context.cacheDir, LINK_CACHE_SUBDIR), name)
            }
            else -> {
                val safeName = clean.substringAfterLast('/').substringAfterLast('\\')
                if (safeName.isEmpty()) {
                    null
                } else if (projectId > 0L) {
                    File(getProjectImagesDir(context, projectId), safeName)
                } else {
                    File(File(context.cacheDir, DRAFT_CACHE_SUBDIR), safeName)
                }
            }
        }
    }

    /**
     * Resolves a stored or staged `imagePath` token to an existing physical [File], or `null` if blank/missing.
     * Performs disk `stat()` checks; prefer [buildWordImageFilePath] on the UI thread.
     */
    fun resolveWordImageFile(context: Context, projectId: Long, imagePath: String): File? {
        val file = buildWordImageFilePath(context, projectId, imagePath) ?: return null
        return file.takeIf { it.exists() && it.isFile && it.length() > 0L }
    }

    /**
     * Reads the original human-readable filename from a picker [Uri] (supporting Android `content://`
     * OpenableColumns and Desktop file paths).
     */
    fun getUriDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).coerceAtLeast(0)
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name.trim()
                }
            }
        }
        val uriText = uri.toString()
        val raw = runCatching { URLDecoder.decode(uriText.replace("+", "%2B"), "UTF-8") }.getOrDefault(uriText)
        return raw.substringAfterLast('/').substringAfterLast('\\').substringBefore('?').trim()
    }

    /**
     * Parses a picture filename (e.g. `001_日头(太阳).jpg`, `【天文】02-月光.png`, `板凳.webp`)
     * into a clean [ParsedWord] ready for matching or creating a wordlist entry.
     */
    fun parseWordFromImageFileName(
        rawFileName: String,
        fallbackIndex: Int = 1,
        wordAndRemarkParser: ((String) -> Pair<String, String>)? = null
    ): ParsedWord {
        val base = rawFileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
            .trim()

        var working = base
        var groupName = ""

        val grpMatch = GROUP_PREFIX_REGEX.find(working)
        if (grpMatch != null) {
            groupName = (grpMatch.groupValues[1].ifBlank { grpMatch.groupValues[2] }).trim()
            working = working.removeRange(grpMatch.range).trim()
        }

        val strippedSeq = working.replaceFirst(LEADING_SEQ_PREFIX_REGEX, "").trim()
        if (strippedSeq.isNotEmpty()) {
            working = strippedSeq
        }

        // Check group again in case filename was `01_【天文】日头.jpg`
        if (groupName.isEmpty()) {
            val grpAfterSeq = GROUP_PREFIX_REGEX.find(working)
            if (grpAfterSeq != null) {
                groupName = (grpAfterSeq.groupValues[1].ifBlank { grpAfterSeq.groupValues[2] }).trim()
                working = working.removeRange(grpAfterSeq.range).trim()
            }
        }

        // Normalize common underscore separator `日头_太阳` -> `日头 (太阳)` when not purely digits
        if (!working.contains('(') && !working.contains('（') && working.count { it == '_' } == 1) {
            val parts = working.split('_', limit = 2).map { it.trim() }
            if (parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                return ParsedWord(text = parts[0], remark = parts[1], groupName = groupName)
            }
        }

        if (wordAndRemarkParser != null) {
            val (w, r) = wordAndRemarkParser(working)
            if (w.isNotBlank()) {
                return ParsedWord(text = w.trim(), remark = r.trim(), groupName = groupName)
            }
        }

        val finalText = working.ifBlank { S.wordEditor.pictureWordFallback.withArgs("index" to fallbackIndex) }
        return ParsedWord(text = finalText, remark = "", groupName = groupName)
    }

    /**
     * Ingests an image from [uri], enforcing a 25 MB bounded stream read, normalizing EXIF orientation,
     * downscaling longest edge to <= 1280px, flattening alpha onto warm white, writing compressed JPEG
     * into `cacheDir/draft_word_images/`, and returning a `"staged:<fileName>"` token.
     */
    suspend fun stageImageFromUri(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val rawBytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                readStreamBounded(input, MAX_SOURCE_IMAGE_BYTES)
            }
        }.getOrNull() ?: return@withContext null
        stageImageFromBytes(context, rawBytes)
    }

    /**
     * Ingests an image from a local [file] into `cacheDir/draft_word_images/` by streaming
     * directly from disk (with a 25 MB source size cap), returning `"staged:<fileName>"`.
     */
    suspend fun stageImageFromFile(context: Context, file: File): String? = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_SOURCE_IMAGE_BYTES.toLong()) {
            return@withContext null
        }
        runCatching {
            val outName = "wimg_${System.currentTimeMillis()}_${Random.nextInt(10000, 99999)}.jpg"
            val outFile = File(getDraftStagingDir(context), outName)
            val written = normalizeAndWriteJpegFromFile(file, outFile)
            if (written && outFile.exists() && outFile.length() > 0L) {
                invalidatePath(outFile.absolutePath)
                "$STAGED_PREFIX$outName"
            } else {
                null
            }
        }.getOrNull()
    }

    fun stageImageFromBytesSync(context: Context, rawBytes: ByteArray): String? {
        if (rawBytes.isEmpty() || rawBytes.size > MAX_SOURCE_IMAGE_BYTES) return null
        return runCatching {
            val outName = "wimg_${System.currentTimeMillis()}_${Random.nextInt(10000, 99999)}.jpg"
            val outFile = File(getDraftStagingDir(context), outName)
            val written = normalizeAndWriteJpeg(rawBytes, outFile)
            if (written && outFile.exists() && outFile.length() > 0L) {
                invalidatePath(outFile.absolutePath)
                "$STAGED_PREFIX$outName"
            } else {
                null
            }
        }.getOrNull()
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val baos = ByteArrayOutputStream(minOf(maxBytes, 65536))
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            baos.write(buf, 0, n)
        }
        return baos.toByteArray()
    }

    suspend fun stageImageFromBytes(context: Context, rawBytes: ByteArray): String? = withContext(Dispatchers.IO) {
        stageImageFromBytesSync(context, rawBytes)
    }

    /**
     * Commits a draft/staged or existing `rawImagePath` into `project_<projectId>/images/<fileName>`
     * and returns the clean `<fileName>` to persist in `Word.imagePath`.
     *
     * @param deleteStagedSource When `false`, keeps the staged source file under `draft_word_images/`
     * intact so callers can commit DB rows first and clean up staged files via [deleteStagedImageSync]
     * only after the transaction succeeds.
     */
    fun commitImageToProjectSync(
        context: Context,
        projectId: Long,
        rawImagePath: String,
        deleteStagedSource: Boolean = true
    ): String {
        val clean = rawImagePath.trim()
        if (clean.isEmpty() || projectId <= 0L) return ""
        val projImgDir = getProjectImagesDir(context, projectId).apply { mkdirs() }

        return if (clean.startsWith(STAGED_PREFIX)) {
            val fileName = clean.removePrefix(STAGED_PREFIX).substringAfterLast('/').substringAfterLast('\\')
            if (fileName.isBlank()) return ""
            val src = File(getDraftStagingDir(context), fileName)
            val dst = File(projImgDir, fileName)
            if (src.exists() && src.isFile) {
                runCatching {
                    src.copyTo(dst, overwrite = true)
                    if (deleteStagedSource) {
                        src.delete()
                    }
                }
                if (deleteStagedSource) {
                    invalidatePath(src.absolutePath)
                }
            }
            if (dst.exists() && dst.length() > 0L) {
                invalidatePath(dst.absolutePath)
                fileName
            } else ""
        } else {
            val fileName = clean.substringAfterLast('/').substringAfterLast('\\')
            val dst = File(projImgDir, fileName)
            if (dst.exists() && dst.length() > 0L) {
                fileName
            } else {
                // Fallback if copied from staging without prefix
                val stagedCandidate = File(getDraftStagingDir(context), fileName)
                if (stagedCandidate.exists() && stagedCandidate.isFile) {
                    runCatching { stagedCandidate.copyTo(dst, overwrite = true) }
                    if (dst.exists() && dst.length() > 0L) {
                        invalidatePath(dst.absolutePath)
                        fileName
                    } else ""
                } else {
                    clean
                }
            }
        }
    }

    /**
     * Deletes a staged draft image file after its project commit transaction has succeeded.
     */
    fun deleteStagedImageSync(context: Context, rawImagePath: String) {
        val clean = rawImagePath.trim()
        if (!clean.startsWith(STAGED_PREFIX)) return
        val fileName = clean.removePrefix(STAGED_PREFIX).substringAfterLast('/').substringAfterLast('\\')
        if (fileName.isBlank()) return
        val src = File(getDraftStagingDir(context), fileName)
        if (src.exists() && src.isFile) {
            runCatching { src.delete() }
            invalidatePath(src.absolutePath)
        }
    }

    /**
     * Deletes any image files in `project_<projectId>/images/` not referenced by [activeImageNames].
     * Returns `(freedBytes, deletedCount)`.
     */
    fun pruneUnreferencedProjectImages(
        context: Context,
        projectId: Long,
        activeImageNames: Set<String>
    ): Pair<Long, Int> {
        val dir = getProjectImagesDir(context, projectId)
        if (!dir.exists() || !dir.isDirectory) return 0L to 0
        var freed = 0L
        var count = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name !in activeImageNames) {
                val len = f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    evictCachedPath(f.absolutePath)
                    freed += len
                    count++
                }
            }
        }
        return freed to count
    }

    private fun computeInSampleSize(rawW: Int, rawH: Int): Int {
        var sampleSize = 1
        while ((rawW / sampleSize) > MAX_DIMENSION_PX * 2 || (rawH / sampleSize) > MAX_DIMENSION_PX * 2) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun normalizeAndWriteJpeg(rawBytes: ByteArray, destFile: File): Boolean {
        val rotationDeg = readExifRotationDegrees(rawBytes)

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ByteArrayInputStream(rawBytes).use { BitmapFactory.decodeStream(it, null, boundsOpts) }
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) return false

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(rawW, rawH)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = ByteArrayInputStream(rawBytes).use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return false
        return processAndWriteBitmap(bitmap, rotationDeg, destFile)
    }

    private fun normalizeAndWriteJpegFromFile(sourceFile: File, destFile: File): Boolean {
        val rotationDeg = readExifRotationDegreesFromFile(sourceFile)

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) return false

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(rawW, rawH)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts) ?: return false
        return processAndWriteBitmap(bitmap, rotationDeg, destFile)
    }

    private fun processAndWriteBitmap(initialBitmap: Bitmap, rotationDeg: Int, destFile: File): Boolean {
        var bitmap = initialBitmap
        if (rotationDeg != 0) {
            val matrix = Matrix().apply { postRotate(rotationDeg.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) {
                bitmap.recycle()
                bitmap = rotated
            }
        }

        val longest = max(bitmap.width, bitmap.height)
        if (longest > MAX_DIMENSION_PX) {
            val ratio = MAX_DIMENSION_PX.toFloat() / longest.toFloat()
            val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
            val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }

        val opaqueBitmap = flattenAlphaOntoWarmWhiteIfNeeded(bitmap)
        if (opaqueBitmap !== bitmap) {
            bitmap.recycle()
            bitmap = opaqueBitmap
        }

        destFile.parentFile?.mkdirs()
        val ok = FileOutputStream(destFile).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
        }
        bitmap.recycle()
        return ok
    }

    private fun flattenAlphaOntoWarmWhiteIfNeeded(src: Bitmap): Bitmap {
        if (!src.hasAlpha()) return src
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        var anyTranslucent = false
        for (i in pixels.indices) {
            val a = (pixels[i] ushr 24) and 0xFF
            if (a < 252) {
                anyTranslucent = true
                val c = pixels[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val invA = 255 - a
                val outR = (r * a + 250 * invA) / 255
                val outG = (g * a + 249 * invA) / 255
                val outB = (b * a + 246 * invA) / 255
                pixels[i] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }
        return if (!anyTranslucent) {
            src
        } else {
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        }
    }

    private fun readExifRotationDegrees(rawBytes: ByteArray): Int {
        return runCatching {
            val exif = ExifInterface(ByteArrayInputStream(rawBytes))
            extractExifRotationDegrees(exif)
        }.getOrDefault(0)
    }

    private fun readExifRotationDegreesFromFile(sourceFile: File): Int {
        return runCatching {
            val exif = ExifInterface(sourceFile.absolutePath)
            extractExifRotationDegrees(exif)
        }.getOrDefault(0)
    }

    private fun extractExifRotationDegrees(exif: ExifInterface): Int {
        return when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }

    private fun buildCacheKey(absPath: String, maxEdgePx: Int): String = "$absPath:$maxEdgePx"

    private fun isOpaqueThumbnailSafe(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext == "jpg" || ext == "jpeg" || ext == "bmp"
    }

    fun loadImageBitmapSync(file: File?, maxEdgePx: Int = MAX_DIMENSION_PX): ImageBitmap? {
        if (file == null || !file.exists() || !file.isFile || file.length() <= 0L) return null
        val targetMaxEdge = maxEdgePx.coerceAtLeast(64)
        val absPath = file.absolutePath
        val cacheKey = buildCacheKey(absPath, targetMaxEdge)
        synchronized(memoryCacheLock) {
            memoryCache.get(cacheKey)?.let { return it.bitmap }
        }
        val decodedEntry = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(absPath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetMaxEdge || bounds.outHeight / (sample * 2) >= targetMaxEdge) {
                sample *= 2
            }
            val preferredConfig = if (targetMaxEdge <= 512 && isOpaqueThumbnailSafe(file)) {
                Bitmap.Config.RGB_565
            } else {
                Bitmap.Config.ARGB_8888
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = preferredConfig
            }
            val rawBmp = BitmapFactory.decodeFile(absPath, opts) ?: return@runCatching null
            val longest = max(rawBmp.width, rawBmp.height)
            val finalBmp = if (longest > targetMaxEdge) {
                val ratio = targetMaxEdge.toFloat() / longest.toFloat()
                val scaledW = (rawBmp.width * ratio).roundToInt().coerceAtLeast(1)
                val scaledH = (rawBmp.height * ratio).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(rawBmp, scaledW, scaledH, true)
                if (scaled !== rawBmp) {
                    rawBmp.recycle()
                }
                scaled
            } else {
                rawBmp
            }
            val bytesPerPixel = when (finalBmp.config) {
                Bitmap.Config.RGB_565 -> 2
                Bitmap.Config.ALPHA_8 -> 1
                else -> 4
            }
            val byteCount = (finalBmp.width.toLong() * finalBmp.height.toLong() * bytesPerPixel)
                .coerceIn(1L, Int.MAX_VALUE.toLong())
                .toInt()
            CachedImageEntry(bitmap = finalBmp.asImageBitmap(), byteCount = byteCount)
        }.getOrNull() ?: return null

        synchronized(memoryCacheLock) {
            memoryCache.put(cacheKey, decodedEntry)
            cachedKeysByPath.getOrPut(absPath) { HashSet(4) }.add(cacheKey)
        }
        return decodedEntry.bitmap
    }

    fun peekCachedBitmap(file: File?, maxEdgePx: Int = MAX_DIMENSION_PX): ImageBitmap? {
        if (file == null) return null
        val targetMaxEdge = maxEdgePx.coerceAtLeast(64)
        val cacheKey = buildCacheKey(file.absolutePath, targetMaxEdge)
        synchronized(memoryCacheLock) {
            return memoryCache.get(cacheKey)?.bitmap
        }
    }

    fun invalidatePath(absPath: String) {
        if (absPath.isEmpty()) return
        synchronized(memoryCacheLock) {
            cachedKeysByPath.remove(absPath)?.forEach { key ->
                memoryCache.remove(key)
            }
        }
        _cacheVersion.update { it + 1L }
    }

    private fun evictCachedPath(absPath: String) {
        invalidatePath(absPath)
    }

    fun clearMemoryCache(bumpRevision: Boolean = false) {
        synchronized(memoryCacheLock) {
            memoryCache.evictAll()
            cachedKeysByPath.clear()
        }
        if (bumpRevision) {
            _cacheVersion.update { it + 1L }
        }
    }

    /**
     * Releases cached bitmaps under memory pressure or UI backgrounding.
     * Threshold 10 matches Android's `ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW` (and covers
     * `RUNNING_CRITICAL` = 15, `UI_HIDDEN` = 20, `BACKGROUND` = 40, `MODERATE` = 60, `COMPLETE` = 80).
     */
    fun onTrimMemory(level: Int) {
        if (level >= 10) {
            clearMemoryCache(bumpRevision = false)
        }
    }
}

/**
 * Explicit image decode state for picture prompts, separating no-image, async-loading,
 * decoded, and missing/unreadable states without performing disk I/O on the main thread.
 */
sealed interface WordImageLoadState {
    data object None : WordImageLoadState
    data object Loading : WordImageLoadState
    data class Loaded(val bitmap: ImageBitmap) : WordImageLoadState
    data object MissingOrError : WordImageLoadState
}

/**
 * Main-thread-safe Composable image loader that preserves an explicit [WordImageLoadState]
 * so callers can reserve image layout slots during async decode and fall back on missing/corrupt files.
 */
@Composable
fun rememberWordImageLoadState(
    file: File?,
    maxEdgePx: Int = 1280,
    extraKey: Any? = null
): State<WordImageLoadState> {
    val cacheVersion by WordImageManager.cacheVersion.collectAsState()
    val filePath = file?.absolutePath ?: ""
    val state = remember(filePath, maxEdgePx, extraKey, cacheVersion) {
        val initial = if (file == null) {
            WordImageLoadState.None
        } else {
            val hit = WordImageManager.peekCachedBitmap(file, maxEdgePx)
            if (hit != null) WordImageLoadState.Loaded(hit) else WordImageLoadState.Loading
        }
        mutableStateOf<WordImageLoadState>(initial)
    }
    LaunchedEffect(filePath, maxEdgePx, extraKey, cacheVersion) {
        if (file == null) {
            state.value = WordImageLoadState.None
        } else {
            val hit = WordImageManager.peekCachedBitmap(file, maxEdgePx)
            if (hit != null) {
                state.value = WordImageLoadState.Loaded(hit)
            } else {
                state.value = WordImageLoadState.Loading
                val decoded = withContext(Dispatchers.IO) {
                    WordImageManager.loadImageBitmapSync(file, maxEdgePx)
                }
                state.value = if (decoded != null) {
                    WordImageLoadState.Loaded(decoded)
                } else {
                    WordImageLoadState.MissingOrError
                }
            }
        }
    }
    return state
}

/**
 * Smooth, main-thread-safe Composable image loader backed by [WordImageManager]'s byte-budgeted LRU cache.
 * Performs zero disk `stat()` calls on the main thread and loads/verifies files asynchronously on [Dispatchers.IO].
 */
@Composable
fun rememberWordImageBitmap(
    file: File?,
    maxEdgePx: Int = 1280,
    extraKey: Any? = null
): State<ImageBitmap?> {
    val cacheVersion by WordImageManager.cacheVersion.collectAsState()
    val filePath = file?.absolutePath ?: ""
    val initial = remember(filePath, maxEdgePx, cacheVersion) {
        WordImageManager.peekCachedBitmap(file, maxEdgePx)
    }
    return produceState(initialValue = initial, key1 = filePath, key2 = maxEdgePx, key3 = Pair(extraKey, cacheVersion)) {
        if (file == null) {
            value = null
        } else {
            val hit = WordImageManager.peekCachedBitmap(file, maxEdgePx)
            value = hit ?: withContext(Dispatchers.IO) {
                WordImageManager.loadImageBitmapSync(file, maxEdgePx)
            }
        }
    }
}
