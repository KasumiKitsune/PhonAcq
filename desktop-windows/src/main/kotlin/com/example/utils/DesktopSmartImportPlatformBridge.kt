@file:Suppress("PackageDirectoryMismatch")

package com.example.utils

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import com.example.ui.filepicker.DesktopFilePickerController
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.swing.SwingUtilities

data class PlatformScannedDocument(
    val uri: Uri,
    val displayName: String,
    val relativeFolder: String,
    val rootFolderName: String,
    val sizeBytes: Long
)

/**
 * Desktop JVM implementation of cross-platform directory tree scanning, OS window drag-and-drop,
 * and zero-bloat audio transcoding (pure-JVM RIFF/AIFF + Java Sound + macOS `afconvert` +
 * Windows 10/11 MediaFoundation `IMFSourceReader` + `ffmpeg` fallback) to canonical 16-bit mono WAV.
 */
object SmartImportPlatformBridge {

    fun isDirectoryUri(context: Context, uri: Uri): Boolean {
        val f = uri.toFile() ?: return false
        return f.exists() && f.isDirectory
    }

    fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        val f = uri.toFile()
        if (f != null && f.exists()) {
            return f.name to (if (f.isFile) f.length().coerceAtLeast(0L) else 0L)
        }
        return WordImageManager.getUriDisplayName(context, uri) to 0L
    }

    fun copyUriToTempFile(context: Context, uri: Uri, destFile: File): Boolean {
        val src = uri.toFile() ?: return false
        if (!src.exists() || !src.isFile) return false
        return runCatching {
            destFile.parentFile?.mkdirs()
            src.copyTo(destFile, overwrite = true)
            destFile.exists() && destFile.length() > 0L
        }.getOrDefault(false)
    }

    fun scanDirectoryTree(
        context: Context,
        treeUri: Uri,
        maxFiles: Int = 2500
    ): List<PlatformScannedDocument> {
        val rootDir = treeUri.toFile() ?: return emptyList()
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()

        val rootName = rootDir.name.ifBlank { rootDir.absolutePath }
        val results = ArrayList<PlatformScannedDocument>()
        val visitedRealDirs = HashSet<java.nio.file.Path>()
        runCatching { rootDir.toPath().toRealPath() }.getOrNull()?.let { visitedRealDirs.add(it) }

        fun walk(dir: File, relPrefix: String, depth: Int) {
            if (depth > 8 || results.size >= maxFiles) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            val sorted = children.sortedWith(
                compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
            )
            for (child in sorted) {
                if (results.size >= maxFiles) break
                val name = child.name
                if (name.startsWith(".") ||
                    name.equals("__MACOSX", ignoreCase = true) ||
                    name.equals("\$RECYCLE.BIN", ignoreCase = true) ||
                    name.equals("System Volume Information", ignoreCase = true)
                ) {
                    continue
                }
                if (child.isDirectory) {
                    val childPath = child.toPath()
                    val realChildPath = runCatching { childPath.toRealPath() }.getOrNull()
                    if (java.nio.file.Files.isSymbolicLink(childPath) && realChildPath == null) {
                        continue
                    }
                    if (realChildPath != null && !visitedRealDirs.add(realChildPath)) {
                        continue
                    }
                    val nextRel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                    walk(child, nextRel, depth + 1)
                } else if (child.isFile && child.length() > 0L) {
                    results.add(
                        PlatformScannedDocument(
                            uri = Uri.fromFile(child),
                            displayName = name,
                            relativeFolder = relPrefix,
                            rootFolderName = rootName,
                            sizeBytes = child.length()
                        )
                    )
                }
            }
        }

        walk(rootDir, "", 0)
        return results
    }

    fun transcodeAudioToMono16Wav(
        context: Context,
        inputFile: File,
        outputWavFile: File
    ): Boolean {
        if (!inputFile.exists() || !inputFile.isFile || inputFile.length() <= 16L) return false

        // 1. Pure-Kotlin RIFF/WAVE & AIFF/AIFC PCM/Float normalizer (instantaneous, uses full CPU pool)
        if (AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(inputFile, outputWavFile)) {
            return true
        }

        // 2. Compressed / OS-native decoders bounded by lower codec concurrency cap so subprocesses/codecs stay bounded
        return try {
            AudioBatchWorkerPool.withCompressedTranscodePermit {
                if (Thread.currentThread().isInterrupted) {
                    runCatching { outputWavFile.delete() }
                    return@withCompressedTranscodePermit false
                }

                // Java Sound SPI (AudioSystem) if format plugin or uncompressed codec handles it
                if (tryJavaSoundDecode(inputFile, outputWavFile)) {
                    return@withCompressedTranscodePermit true
                }

                // OS-native zero-bloat decoders (afconvert on macOS, ffmpeg if present, or Windows MediaFoundation)
                val osName = System.getProperty("os.name", "").lowercase()
                outputWavFile.parentFile?.mkdirs()

                if (osName.contains("mac") || osName.contains("darwin")) {
                    if (tryMacAfconvert(inputFile, outputWavFile)) return@withCompressedTranscodePermit true
                    if (tryFfmpegCli(inputFile, outputWavFile)) return@withCompressedTranscodePermit true
                } else if (osName.contains("win")) {
                    if (tryFfmpegCli(inputFile, outputWavFile)) return@withCompressedTranscodePermit true
                    if (tryWindowsMediaFoundationTranscode(inputFile, outputWavFile)) return@withCompressedTranscodePermit true
                } else {
                    if (tryFfmpegCli(inputFile, outputWavFile)) return@withCompressedTranscodePermit true
                }

                false
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { outputWavFile.delete() }
            false
        }
    }

    private const val CLI_TRANSCODE_TIMEOUT_MS = 45_000L
    private const val MF_TRANSCODE_TIMEOUT_MS = 60_000L
    private const val MAX_TRANSCODE_PIPE_BYTES = 64 * 1024

    private val ffmpegUnavailable = AtomicBoolean(false)
    private val mfTranscodeLock = Any()

    private fun startBoundedStreamDrain(
        stream: InputStream,
        maxBytes: Int,
        threadName: String
    ): Thread {
        return Thread({
            try {
                val chunk = ByteArray(4096)
                var captured = 0
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (n > 0 && captured < maxBytes) {
                        captured += minOf(n, maxBytes - captured)
                    }
                }
            } catch (_: Exception) {
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    private fun runTranscodeProcessBounded(
        pb: ProcessBuilder,
        timeoutMs: Long,
        name: String,
        onExecutableMissing: (() -> Unit)? = null
    ): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        var proc: Process? = null
        var outDrain: Thread? = null
        var errDrain: Thread? = null
        return try {
            val started = try {
                pb.start()
            } catch (ioe: IOException) {
                onExecutableMissing?.invoke()
                return false
            }
            proc = started
            runCatching { started.outputStream.close() }
            outDrain = startBoundedStreamDrain(started.inputStream, MAX_TRANSCODE_PIPE_BYTES, "$name-stdout")
            errDrain = startBoundedStreamDrain(started.errorStream, MAX_TRANSCODE_PIPE_BYTES, "$name-stderr")

            val finished = started.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                started.destroyForcibly()
                runCatching { started.waitFor(500L, TimeUnit.MILLISECONDS) }
                false
            } else {
                started.exitValue() == 0
            }
        } catch (_: InterruptedException) {
            proc?.destroyForcibly()
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            proc?.destroyForcibly()
            false
        } finally {
            runCatching { proc?.inputStream?.close() }
            runCatching { proc?.errorStream?.close() }
            runCatching { outDrain?.join(300L) }
            runCatching { errDrain?.join(300L) }
        }
    }

    private fun tryJavaSoundDecode(inputFile: File, outputWavFile: File): Boolean {
        var tempWav: File? = null
        return try {
            AudioSystem.getAudioInputStream(inputFile).use { srcStream ->
                val baseFormat = srcStream.format
                val rawSampleRate = baseFormat.sampleRate
                val sampleRate = if (rawSampleRate == AudioSystem.NOT_SPECIFIED.toFloat()) {
                    44100f
                } else {
                    if (!rawSampleRate.isFinite() ||
                        rawSampleRate < AudioWavNormalizer.MIN_INPUT_SAMPLE_RATE.toFloat() ||
                        rawSampleRate > AudioWavNormalizer.MAX_INPUT_SAMPLE_RATE.toFloat()
                    ) {
                        return false
                    }
                    rawSampleRate
                }
                val pcmMonoFormat = AudioFormat(
                    AudioFormat.Encoding.PCM_SIGNED,
                    sampleRate,
                    16,
                    1,
                    2,
                    sampleRate,
                    false
                )
                AudioSystem.getAudioInputStream(pcmMonoFormat, srcStream).use { pcmStream ->
                    val baos = ByteArrayOutputStream(256 * 1024)
                    val buf = ByteArray(16384)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) return false
                        val n = pcmStream.read(buf)
                        if (n < 0) break
                        if (n > 0) baos.write(buf, 0, n)
                    }
                    val raw = baos.toByteArray()
                    if (raw.size < 4) return false
                    val rateInt = sampleRate.toInt()
                    if (rateInt !in AudioWavNormalizer.MIN_INPUT_SAMPLE_RATE..AudioWavNormalizer.MAX_INPUT_SAMPLE_RATE) {
                        return false
                    }
                    val parent = outputWavFile.parentFile
                    parent?.mkdirs()
                    val tmp = File.createTempFile("phonacq_js_", ".wav", parent)
                    tempWav = tmp
                    FileOutputStream(tmp).use { fos ->
                        fos.write(AudioWavNormalizer.buildCanonicalWavHeader(raw.size, rateInt))
                        fos.write(raw)
                    }
                    AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(tmp, outputWavFile)
                }
            }
        } catch (_: Exception) {
            false
        } finally {
            tempWav?.let { runCatching { it.delete() } }
        }
    }

    private fun tryMacAfconvert(inputFile: File, outputWavFile: File): Boolean {
        val afconvert = File("/usr/bin/afconvert")
        if (!afconvert.canExecute()) return false
        var tempWav: File? = null
        return try {
            val parent = outputWavFile.parentFile
            parent?.mkdirs()
            val tmp = File.createTempFile("phonacq_af_", ".wav", parent)
            tempWav = tmp
            val pb = ProcessBuilder(
                afconvert.absolutePath,
                "-f", "WAVE",
                "-d", "LEI16@44100",
                "-c", "1",
                inputFile.absolutePath,
                tmp.absolutePath
            )
            val ok = runTranscodeProcessBounded(pb, CLI_TRANSCODE_TIMEOUT_MS, "PhonAcq-Afconvert")
            ok && AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(tmp, outputWavFile)
        } catch (_: Exception) {
            false
        } finally {
            tempWav?.let { runCatching { it.delete() } }
        }
    }

    private fun tryFfmpegCli(inputFile: File, outputWavFile: File): Boolean {
        if (ffmpegUnavailable.get()) return false
        var tempWav: File? = null
        return try {
            val parent = outputWavFile.parentFile
            parent?.mkdirs()
            val tmp = File.createTempFile("phonacq_ff_", ".wav", parent)
            tempWav = tmp
            val pb = ProcessBuilder(
                "ffmpeg",
                "-y",
                "-v", "error",
                "-i", inputFile.absolutePath,
                "-vn",
                "-ac", "1",
                "-ar", "44100",
                "-acodec", "pcm_s16le",
                tmp.absolutePath
            )
            val ok = runTranscodeProcessBounded(
                pb = pb,
                timeoutMs = CLI_TRANSCODE_TIMEOUT_MS,
                name = "PhonAcq-Ffmpeg",
                onExecutableMissing = { ffmpegUnavailable.set(true) }
            )
            ok && AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(tmp, outputWavFile)
        } catch (_: Exception) {
            false
        } finally {
            tempWav?.let { runCatching { it.delete() } }
        }
    }

    private val WINDOWS_MF_TRANSCODE_ENCODED_CMD: String by lazy {
        val psScript = """
            |${'$'}ErrorActionPreference = 'Stop'
            |Add-Type -TypeDefinition @"
            |using System;
            |using System.IO;
            |using System.Runtime.InteropServices;
            |
            |public static class PhonAcqMfDecoder {
            |    private const int MF_VERSION = 0x00020070;
            |    private const uint MF_SOURCE_READER_FIRST_AUDIO_STREAM = 0xFFFFFFFC;
            |    private static readonly Guid MF_MT_MAJOR_TYPE = new Guid("48eba18e-f8c9-4687-bf11-0a74c9f96a8f");
            |    private static readonly Guid MF_MT_SUBTYPE = new Guid("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
            |    private static readonly Guid MF_MT_AUDIO_NUM_CHANNELS = new Guid("37e48bf5-645e-4c5b-89de-ada9e29b696a");
            |    private static readonly Guid MF_MT_AUDIO_SAMPLES_PER_SECOND = new Guid("5faeeae7-0290-4c31-9e8a-c534f68d9dba");
            |    private static readonly Guid MF_MT_AUDIO_BITS_PER_SAMPLE = new Guid("f2deb57f-40fa-4764-aa33-ed4f2d1ff669");
            |    private static readonly Guid MFMediaType_Audio = new Guid("73647561-0000-0010-8000-00aa00389b71");
            |    private static readonly Guid MFAudioFormat_PCM = new Guid("00000001-0000-0010-8000-00aa00389b71");
            |
            |    [DllImport("mfplat.dll", ExactSpelling = true)]
            |    private static extern int MFStartup(int version, int flags);
            |    [DllImport("mfplat.dll", ExactSpelling = true)]
            |    private static extern int MFShutdown();
            |    [DllImport("mfplat.dll", ExactSpelling = true)]
            |    private static extern int MFCreateMediaType(out IntPtr ppMFType);
            |    [DllImport("mfreadwrite.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
            |    private static extern int MFCreateSourceReaderFromURL(string pwszURL, IntPtr pAttributes, out IntPtr ppSourceReader);
            |
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int SetGuidDelegate(IntPtr pThis, ref Guid key, ref Guid val);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int SetUINT32Delegate(IntPtr pThis, ref Guid key, uint val);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int GetUINT32Delegate(IntPtr pThis, ref Guid key, out uint val);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int GetCurrentMediaTypeDelegate(IntPtr pReader, uint streamIdx, out IntPtr ppType);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int SetCurrentMediaTypeDelegate(IntPtr pReader, uint streamIdx, IntPtr reserved, IntPtr pType);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int ReadSampleDelegate(IntPtr pReader, uint streamIdx, uint ctrlFlags, out uint actualIdx, out uint streamFlags, out long timestamp, out IntPtr ppSample);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int ConvertToContiguousBufferDelegate(IntPtr pSample, out IntPtr ppBuffer);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int LockBufferDelegate(IntPtr pBuffer, out IntPtr ppbBuffer, out uint maxLen, out uint curLen);
            |    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
            |    private delegate int UnlockBufferDelegate(IntPtr pBuffer);
            |
            |    private static T Vtbl<T>(IntPtr comObj, int slot) where T : class {
            |        IntPtr vtbl = Marshal.ReadIntPtr(comObj);
            |        IntPtr fn = Marshal.ReadIntPtr(vtbl, slot * IntPtr.Size);
            |        return Marshal.GetDelegateForFunctionPointer(fn, typeof(T)) as T;
            |    }
            |
            |    public static void ConvertToWav(string inPath, string outPath) {
            |        int hr = MFStartup(MF_VERSION, 0);
            |        if (hr < 0) Marshal.ThrowExceptionForHR(hr);
            |        IntPtr reader = IntPtr.Zero;
            |        try {
            |            hr = MFCreateSourceReaderFromURL(inPath, IntPtr.Zero, out reader);
            |            if (hr < 0) Marshal.ThrowExceptionForHR(hr);
            |
            |            IntPtr partialType;
            |            Marshal.ThrowExceptionForHR(MFCreateMediaType(out partialType));
            |            try {
            |                Guid kMajor = MF_MT_MAJOR_TYPE, vAudio = MFMediaType_Audio;
            |                Guid kSub = MF_MT_SUBTYPE, vPcm = MFAudioFormat_PCM;
            |                Guid kBits = MF_MT_AUDIO_BITS_PER_SAMPLE;
            |                Marshal.ThrowExceptionForHR(Vtbl<SetGuidDelegate>(partialType, 24)(partialType, ref kMajor, ref vAudio));
            |                Marshal.ThrowExceptionForHR(Vtbl<SetGuidDelegate>(partialType, 24)(partialType, ref kSub, ref vPcm));
            |                Vtbl<SetUINT32Delegate>(partialType, 21)(partialType, ref kBits, 16);
            |                Marshal.ThrowExceptionForHR(Vtbl<SetCurrentMediaTypeDelegate>(reader, 7)(reader, MF_SOURCE_READER_FIRST_AUDIO_STREAM, IntPtr.Zero, partialType));
            |            } finally {
            |                Marshal.Release(partialType);
            |            }
            |
            |            IntPtr actualType;
            |            Marshal.ThrowExceptionForHR(Vtbl<GetCurrentMediaTypeDelegate>(reader, 6)(reader, MF_SOURCE_READER_FIRST_AUDIO_STREAM, out actualType));
            |            uint channels = 1, sampleRate = 44100, bits = 16;
            |            try {
            |                // IMFAttributes::GetUINT32 is vtable slot 7
            |                var getU32 = Vtbl<GetUINT32Delegate>(actualType, 7);
            |                Guid kc = MF_MT_AUDIO_NUM_CHANNELS, kr = MF_MT_AUDIO_SAMPLES_PER_SECOND, kb = MF_MT_AUDIO_BITS_PER_SAMPLE;
            |                if (getU32(actualType, ref kc, out channels) < 0 || channels == 0) channels = 1;
            |                if (getU32(actualType, ref kr, out sampleRate) < 0 || sampleRate == 0) sampleRate = 44100;
            |                if (getU32(actualType, ref kb, out bits) < 0 || bits == 0) bits = 16;
            |            } finally {
            |                Marshal.Release(actualType);
            |            }
            |
            |            var readSample = Vtbl<ReadSampleDelegate>(reader, 9);
            |            using (var ms = new MemoryStream(512 * 1024)) {
            |                while (true) {
            |                    uint actualIdx, flags;
            |                    long ts;
            |                    IntPtr sample;
            |                    hr = readSample(reader, MF_SOURCE_READER_FIRST_AUDIO_STREAM, 0, out actualIdx, out flags, out ts, out sample);
            |                    if (hr < 0) Marshal.ThrowExceptionForHR(hr);
            |                    if ((flags & 0x00000002) != 0) {
            |                        if (sample != IntPtr.Zero) Marshal.Release(sample);
            |                        break;
            |                    }
            |                    if (sample != IntPtr.Zero) {
            |                        try {
            |                            IntPtr mediaBuf;
            |                            // IMFSample::ConvertToContiguousBuffer is vtable slot 41
            |                            if (Vtbl<ConvertToContiguousBufferDelegate>(sample, 41)(sample, out mediaBuf) >= 0 && mediaBuf != IntPtr.Zero) {
            |                                try {
            |                                    IntPtr ptr; uint maxL, curL;
            |                                    if (Vtbl<LockBufferDelegate>(mediaBuf, 3)(mediaBuf, out ptr, out maxL, out curL) >= 0) {
            |                                        try {
            |                                            if (curL > 0) {
            |                                                byte[] tmp = new byte[curL];
            |                                                Marshal.Copy(ptr, tmp, 0, (int)curL);
            |                                                ms.Write(tmp, 0, tmp.Length);
            |                                            }
            |                                        } finally {
            |                                            Vtbl<UnlockBufferDelegate>(mediaBuf, 4)(mediaBuf);
            |                                        }
            |                                    }
            |                                } finally {
            |                                    Marshal.Release(mediaBuf);
            |                                }
            |                            }
            |                        } finally {
            |                            Marshal.Release(sample);
            |                        }
            |                    }
            |                }
            |                byte[] pcm = ms.ToArray();
            |                using (var fs = new FileStream(outPath, FileMode.Create, FileAccess.Write))
            |                using (var bw = new BinaryWriter(fs)) {
            |                    ushort ch = (ushort)Math.Max(1u, channels);
            |                    ushort bps = (ushort)Math.Max(8u, bits);
            |                    ushort align = (ushort)(ch * (bps / 8));
            |                    uint byteRate = sampleRate * align;
            |                    bw.Write(System.Text.Encoding.ASCII.GetBytes("RIFF"));
            |                    bw.Write((int)(36 + pcm.Length));
            |                    bw.Write(System.Text.Encoding.ASCII.GetBytes("WAVEfmt "));
            |                    bw.Write(16);
            |                    bw.Write((ushort)1);
            |                    bw.Write(ch);
            |                    bw.Write((int)sampleRate);
            |                    bw.Write((int)byteRate);
            |                    bw.Write(align);
            |                    bw.Write(bps);
            |                    bw.Write(System.Text.Encoding.ASCII.GetBytes("data"));
            |                    bw.Write(pcm.Length);
            |                    bw.Write(pcm);
            |                }
            |            }
            |        } finally {
            |            if (reader != IntPtr.Zero) Marshal.Release(reader);
            |            MFShutdown();
            |        }
            |    }
            |}
            |"@
            |[PhonAcqMfDecoder]::ConvertToWav(${'$'}env:PHONACQ_IN_PATH, ${'$'}env:PHONACQ_OUT_PATH)
        """.trimMargin()
        Base64.getEncoder().encodeToString(psScript.toByteArray(StandardCharsets.UTF_16LE))
    }

    /**
     * Uses built-in Windows 10/11 Media Foundation (`mfplat.dll` + `mfreadwrite.dll`) via a tiny
     * in-memory C# `IMFSourceReader` P/Invoke helper to decode `.mp3`, `.m4a`, `.aac`, `.flac`, `.wma`
     * into PCM `.wav` with zero external libraries or installer bloat.
     * Dynamic file paths are passed strictly via `PHONACQ_*` environment variables (zero script interpolation).
     */
    private fun tryWindowsMediaFoundationTranscode(inputFile: File, outputWavFile: File): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        return synchronized(mfTranscodeLock) {
            if (Thread.currentThread().isInterrupted) return@synchronized false
            var tempWav: File? = null
            try {
                val parent = outputWavFile.parentFile
                parent?.mkdirs()
                val tmp = File.createTempFile("phonacq_mf_", ".wav", parent)
                tempWav = tmp
                val pb = ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-WindowStyle", "Hidden",
                    "-EncodedCommand", WINDOWS_MF_TRANSCODE_ENCODED_CMD
                )
                val env = pb.environment()
                env["PHONACQ_IN_PATH"] = inputFile.absolutePath
                env["PHONACQ_OUT_PATH"] = tmp.absolutePath

                val ok = runTranscodeProcessBounded(pb, MF_TRANSCODE_TIMEOUT_MS, "PhonAcq-MFTranscode")
                ok && AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(tmp, outputWavFile)
            } catch (_: Exception) {
                false
            } finally {
                tempWav?.let { runCatching { it.delete() } }
            }
        }
    }
}

/**
 * Attaches an OS-level AWT `DropTarget` to the active `ComposeWindow` when [enabled] is true,
 * supporting stacked drop targets (restoring `previousDropTarget` cleanly on dispose).
 */
@Composable
fun SmartImportDesktopDropEffect(
    enabled: Boolean,
    onHoverChanged: (Boolean) -> Unit,
    onDroppedUris: (List<Uri>) -> Unit
) {
    val currentOnHover by rememberUpdatedState(onHoverChanged)
    val currentOnDropped by rememberUpdatedState(onDroppedUris)

    val win = DesktopFilePickerController.mainWindow
    DisposableEffect(enabled, win) {
        if (!enabled) {
            return@DisposableEffect onDispose { }
        }
        var previousDropTarget: DropTarget? = null
        var installedDropTarget: DropTarget? = null
        if (win != null) {
            val installDropTarget = {
                previousDropTarget = win.dropTarget
                val newDropTarget = DropTarget(
                    win,
                    DnDConstants.ACTION_COPY_OR_MOVE,
                    object : DropTargetAdapter() {
                        override fun dragEnter(dtde: DropTargetDragEvent) {
                            if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                                dtde.acceptDrag(DnDConstants.ACTION_COPY)
                                currentOnHover(true)
                            } else {
                                dtde.rejectDrag()
                            }
                        }

                        override fun dragOver(dtde: DropTargetDragEvent) {
                            if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                                dtde.acceptDrag(DnDConstants.ACTION_COPY)
                                currentOnHover(true)
                            }
                        }

                        override fun dragExit(dte: DropTargetEvent) {
                            currentOnHover(false)
                        }

                        override fun drop(dtde: DropTargetDropEvent) {
                            currentOnHover(false)
                            try {
                                if (!dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                                    dtde.rejectDrop()
                                    return
                                }
                                dtde.acceptDrop(DnDConstants.ACTION_COPY)
                                @Suppress("UNCHECKED_CAST")
                                val files = (dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>)
                                    .orEmpty()
                                dtde.dropComplete(true)
                                if (files.isNotEmpty()) {
                                    currentOnDropped(files.map { Uri.fromFile(it) })
                                }
                            } catch (_: Exception) {
                                runCatching { dtde.dropComplete(false) }
                            }
                        }
                    },
                    true
                )
                installedDropTarget = newDropTarget
                win.dropTarget = newDropTarget
            }
            if (SwingUtilities.isEventDispatchThread()) {
                installDropTarget()
            } else {
                SwingUtilities.invokeLater(installDropTarget)
            }
        }
        onDispose {
            currentOnHover(false)
            if (win != null) {
                val restoreDropTarget = {
                    if (installedDropTarget == null || win.dropTarget === installedDropTarget) {
                        win.dropTarget = previousDropTarget
                    }
                }
                if (SwingUtilities.isEventDispatchThread()) {
                    restoreDropTarget()
                } else {
                    SwingUtilities.invokeLater(restoreDropTarget)
                }
            }
        }
    }
}
