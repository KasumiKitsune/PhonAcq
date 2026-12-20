package com.example.utils

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.Composable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

data class PlatformScannedDocument(
    val uri: Uri,
    val displayName: String,
    val relativeFolder: String,
    val rootFolderName: String,
    val sizeBytes: Long
)

/**
 * Android implementation of cross-platform directory tree scanning (zero-permission SAF
 * `DocumentsContract` traversal) and hardware/software `MediaExtractor` + `MediaCodec`
 * audio transcoding to canonical 16-bit mono PCM WAV.
 */
object SmartImportPlatformBridge {

    fun isDirectoryUri(context: Context, uri: Uri): Boolean {
        return runCatching {
            DocumentsContract.isTreeUri(uri)
        }.getOrDefault(false)
    }

    fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = ""
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx).orEmpty().trim()
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        if (name.isBlank()) {
            name = WordImageManager.getUriDisplayName(context, uri)
        }
        return name to size.coerceAtLeast(0L)
    }

    fun copyUriToTempFile(context: Context, uri: Uri, destFile: File): Boolean {
        return runCatching {
            destFile.parentFile?.mkdirs()
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, bufferSize = 65536)
                }
                true
            } ?: false
        }.getOrDefault(false)
    }

    /**
     * Recursively enumerates all files inside an Android SAF `OpenDocumentTree` URI without
     * requesting any storage permissions.
     */
    fun scanDirectoryTree(
        context: Context,
        treeUri: Uri,
        maxFiles: Int = 2500
    ): List<PlatformScannedDocument> {
        val results = ArrayList<PlatformScannedDocument>()
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val rootFolderName = queryDocumentName(context, rootDocUri)
                .ifBlank { rootDocId.substringAfterLast(':').substringAfterLast('/') }
                .trim()

            fun walk(parentDocId: String, relativePrefix: String, depth: Int) {
                if (depth > 8 || results.size >= maxFiles) return
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                )
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

                    while (cursor.moveToNext() && results.size < maxFiles) {
                        val childId = if (idCol >= 0) cursor.getString(idCol) else null
                        val childName = (if (nameCol >= 0) cursor.getString(nameCol) else null)?.trim().orEmpty()
                        val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                        val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L

                        if (childId.isNullOrBlank() || childName.isEmpty()) continue
                        if (childName.startsWith(".") || childName.equals("__MACOSX", ignoreCase = true)) continue

                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            val nextRel = if (relativePrefix.isEmpty()) childName else "$relativePrefix/$childName"
                            walk(childId, nextRel, depth + 1)
                        } else {
                            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                            results.add(
                                PlatformScannedDocument(
                                    uri = childUri,
                                    displayName = childName,
                                    relativeFolder = relativePrefix,
                                    rootFolderName = rootFolderName,
                                    sizeBytes = size.coerceAtLeast(0L)
                                )
                            )
                        }
                    }
                }
            }

            walk(rootDocId, "", 0)
        }
        return results
    }

    private fun queryDocumentName(context: Context, docUri: Uri): String {
        return runCatching {
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        }.getOrDefault("")
    }

    // API 31+ AudioFormat PCM constants defined explicitly for minSdk = 24 compatibility
    private const val PCM_ENCODING_24BIT_PACKED = 21 // AudioFormat.ENCODING_PCM_24BIT_PACKED
    private const val PCM_ENCODING_32BIT = 22        // AudioFormat.ENCODING_PCM_32BIT
    private const val STREAM_CHUNK_FRAMES = 4096
    private const val MAX_CODEC_OUTPUT_BUFFER_BYTES = 8 * 1024 * 1024
    private const val MAX_CONSECUTIVE_TRY_AGAIN_AFTER_EOS = 200
    private const val MAX_CONSECUTIVE_IDLE_LOOPS = 500

    @Volatile
    internal var compressedTranscodeHookForTesting: ((File, File) -> Boolean)? = null

    /**
     * Normalizes or transcodes any supported audio file (`.wav`, `.mp3`, `.m4a`, `.aac`, `.flac`, `.ogg`, `.aiff`)
     * into a canonical 44-byte 16-bit mono PCM `.wav` file on Android.
     */
    fun transcodeAudioToMono16Wav(
        context: Context,
        inputFile: File,
        outputWavFile: File
    ): Boolean {
        if (!inputFile.exists() || inputFile.length() <= 16L) return false

        // 1. Try pure-Kotlin RIFF/WAVE or AIFF/AIFC PCM/Float normalizer first (instantaneous, uses full CPU pool)
        if (AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(inputFile, outputWavFile)) {
            return true
        }

        val sameFile = runCatching {
            inputFile.canonicalPath == outputWavFile.canonicalPath
        }.getOrDefault(false)
        if (sameFile) return false

        // 2. Decode compressed formats (MP3, M4A/AAC, FLAC, OGG/Opus, AMR) via Android MediaExtractor + MediaCodec
        //    bounded by a lower concurrency cap so device MediaCodec slots are not exhausted.
        return try {
            AudioBatchWorkerPool.withCompressedTranscodePermit {
                if (Thread.currentThread().isInterrupted) {
                    runCatching { outputWavFile.delete() }
                    return@withCompressedTranscodePermit false
                }
                compressedTranscodeHookForTesting?.let { hook ->
                    return@withCompressedTranscodePermit hook(inputFile, outputWavFile)
                }
                transcodeCompressedWithMediaCodec(inputFile, outputWavFile)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { outputWavFile.delete() }
            false
        }
    }

    private fun transcodeCompressedWithMediaCodec(
        inputFile: File,
        outputWavFile: File
    ): Boolean {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var writer: AudioWavNormalizer.StreamingMono16WavWriter? = null
        var succeeded = false

        return try {
            extractor = MediaExtractor()
            extractor.setDataSource(inputFile.absolutePath)

            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) return false

            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return false
            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100
            var channelCount = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 64)
            } else 1
            var pcmEncoding = if (trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else AudioFormat.ENCODING_PCM_16BIT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var scratchRawBuf = ByteArray(32768)
            var scratchBb = ByteBuffer.wrap(scratchRawBuf).order(ByteOrder.LITTLE_ENDIAN)
            val monoChunk = FloatArray(STREAM_CHUNK_FRAMES)

            var inputDone = false
            var outputDone = false
            var stalledBeforeEos = false
            var consecutiveNoOutputAfterEos = 0
            var consecutiveIdleLoops = 0

            while (!outputDone && !Thread.currentThread().isInterrupted) {
                if (writer != null && !writer.canAcceptMore()) break

                var madeProgress = false
                if (!inputDone) {
                    val inBufIdx = codec.dequeueInputBuffer(10_000L)
                    if (inBufIdx >= 0) {
                        madeProgress = true
                        val inBuf = codec.getInputBuffer(inBufIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inBufIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inBufIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        } else {
                            codec.queueInputBuffer(inBufIdx, 0, 0, 0L, 0)
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 64)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        consecutiveNoOutputAfterEos = 0
                    }
                    outIdx >= 0 -> {
                        madeProgress = true
                        consecutiveNoOutputAfterEos = 0
                        var streamOk = true
                        try {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val sizeBytes = bufferInfo.size
                            val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (outBuf != null && sizeBytes > 0 && !isCodecConfig) {
                                val bytesPerSample = pcmBytesPerSample(pcmEncoding)
                                if (bytesPerSample <= 0 ||
                                    sizeBytes > MAX_CODEC_OUTPUT_BUFFER_BYTES ||
                                    sampleRate !in AudioWavNormalizer.MIN_INPUT_SAMPLE_RATE..AudioWavNormalizer.MAX_INPUT_SAMPLE_RATE
                                ) {
                                    streamOk = false
                                } else {
                                    val activeBufWriter = writer ?: AudioWavNormalizer.StreamingMono16WavWriter(
                                        outputWavFile,
                                        sampleRate
                                    ).also { writer = it }
                                    if (sizeBytes > scratchRawBuf.size) {
                                        scratchRawBuf = ByteArray(sizeBytes)
                                        scratchBb = ByteBuffer.wrap(scratchRawBuf).order(ByteOrder.LITTLE_ENDIAN)
                                    }
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + sizeBytes)
                                    outBuf.get(scratchRawBuf, 0, sizeBytes)

                                    streamOk = streamDecodedBufferToWriter(
                                        rawBytes = scratchRawBuf,
                                        sizeBytes = sizeBytes,
                                        channels = channelCount,
                                        pcmEncoding = pcmEncoding,
                                        bb = scratchBb,
                                        monoChunk = monoChunk,
                                        writer = activeBufWriter
                                    )
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        if (!streamOk) return false
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    else -> {
                        if (inputDone) {
                            consecutiveNoOutputAfterEos++
                            if (consecutiveNoOutputAfterEos >= MAX_CONSECUTIVE_TRY_AGAIN_AFTER_EOS) {
                                break
                            }
                        }
                    }
                }

                if (madeProgress) {
                    consecutiveIdleLoops = 0
                } else {
                    consecutiveIdleLoops++
                    if (consecutiveIdleLoops >= MAX_CONSECUTIVE_IDLE_LOOPS) {
                        if (!inputDone) stalledBeforeEos = true
                        break
                    }
                }
            }

            if (stalledBeforeEos || Thread.currentThread().isInterrupted) return false
            val activeWriter = writer ?: return false
            if (activeWriter.totalDataBytes < 4L) return false
            succeeded = activeWriter.finish()
            succeeded
        } catch (_: Exception) {
            false
        } finally {
            runCatching { writer?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            if (!succeeded) {
                runCatching { outputWavFile.delete() }
            }
        }
    }

    internal fun pcmBytesPerSample(pcmEncoding: Int): Int = when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        PCM_ENCODING_24BIT_PACKED -> 3
        PCM_ENCODING_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> -1
    }

    internal fun downmixInterleavedPcmChunkToMonoFloats(
        rawBytes: ByteArray,
        byteOffset: Int,
        frameOffset: Int,
        framesToDecode: Int,
        channels: Int,
        pcmEncoding: Int,
        bb: ByteBuffer,
        monoOut: FloatArray
    ): Boolean {
        val bytesPerSample = pcmBytesPerSample(pcmEncoding)
        if (bytesPerSample <= 0 || channels <= 0 || framesToDecode <= 0) return false
        val frameSize = channels * bytesPerSample
        val invChannels = 1f / channels.toFloat()
        for (f in 0 until framesToDecode) {
            val frameBase = byteOffset + (frameOffset + f) * frameSize
            var sum = 0f
            for (ch in 0 until channels) {
                val base = frameBase + ch * bytesPerSample
                val sampleVal = when (pcmEncoding) {
                    AudioFormat.ENCODING_PCM_8BIT -> {
                        val u = rawBytes[base].toInt() and 0xFF
                        (u - 128) / 128f
                    }
                    AudioFormat.ENCODING_PCM_16BIT -> bb.getShort(base).toFloat() / 32768f
                    PCM_ENCODING_24BIT_PACKED -> {
                        val b0 = rawBytes[base].toInt() and 0xFF
                        val b1 = rawBytes[base + 1].toInt() and 0xFF
                        val b2 = rawBytes[base + 2].toInt() // sign-extended
                        val v24 = (b2 shl 16) or (b1 shl 8) or b0
                        v24.toFloat() / 8388608f
                    }
                    PCM_ENCODING_32BIT -> (bb.getInt(base).toDouble() / 2147483648.0).toFloat()
                    AudioFormat.ENCODING_PCM_FLOAT -> bb.getFloat(base)
                    else -> return false
                }
                sum += if (sampleVal.isFinite()) sampleVal else 0f
            }
            monoOut[f] = (sum * invChannels).coerceIn(-1f, 1f)
        }
        return true
    }

    private fun streamDecodedBufferToWriter(
        rawBytes: ByteArray,
        sizeBytes: Int,
        channels: Int,
        pcmEncoding: Int,
        bb: ByteBuffer,
        monoChunk: FloatArray,
        writer: AudioWavNormalizer.StreamingMono16WavWriter
    ): Boolean {
        val bytesPerSample = pcmBytesPerSample(pcmEncoding)
        if (bytesPerSample <= 0 || channels <= 0) return false
        val frameSize = channels * bytesPerSample
        val totalFrames = sizeBytes / frameSize
        if (totalFrames <= 0) return true

        if (channels == 1 && pcmEncoding == AudioFormat.ENCODING_PCM_16BIT && !writer.needsResample) {
            writer.writeRawMono16Le(rawBytes, 0, totalFrames * 2)
            return true
        }

        var processedFrames = 0
        while (processedFrames < totalFrames && writer.canAcceptMore()) {
            val batchFrames = min(monoChunk.size, totalFrames - processedFrames)
            val ok = downmixInterleavedPcmChunkToMonoFloats(
                rawBytes = rawBytes,
                byteOffset = 0,
                frameOffset = processedFrames,
                framesToDecode = batchFrames,
                channels = channels,
                pcmEncoding = pcmEncoding,
                bb = bb,
                monoOut = monoChunk
            )
            if (!ok) return false
            writer.writeMonoFloats(monoChunk, batchFrames)
            processedFrames += batchFrames
        }
        return true
    }
}

/**
 * On Android, external OS window drag-and-drop is a no-op (users pick files/folders via SAF buttons).
 */
@Composable
fun SmartImportDesktopDropEffect(
    enabled: Boolean,
    onHoverChanged: (Boolean) -> Unit,
    onDroppedUris: (List<Uri>) -> Unit
) {
    // No-op on Android
}
