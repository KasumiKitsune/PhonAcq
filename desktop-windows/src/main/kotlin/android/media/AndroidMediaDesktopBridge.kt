@file:Suppress("PackageDirectoryMismatch")

package android.media

import android.content.Context
import android.net.Uri
import android.os.Handler
import com.example.i18n.S
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import javax.swing.SwingUtilities
import javax.sound.sampled.AudioFormat as JavaAudioFormat

/**
 * Global Windows microphone / soundcard selector state for Desktop.
 * Allows users on Windows to pick a specific external USB audio interface, headset, or built-in mic.
 */
object DesktopAudioDeviceSelector {
    private val _availableInputDevices = MutableStateFlow<List<String>>(emptyList())
    val availableInputDevices = _availableInputDevices.asStateFlow()

    private val _selectedInputDevice = MutableStateFlow<String?>(null)
    val selectedInputDevice = _selectedInputDevice.asStateFlow()

    private val _isMicAvailable = MutableStateFlow(false)
    val isMicAvailable = _isMicAvailable.asStateFlow()

    private val probeFormats: List<JavaAudioFormat> = listOf(
        JavaAudioFormat(48000f, 16, 1, true, false),
        JavaAudioFormat(48000f, 16, 2, true, false),
        JavaAudioFormat(44100f, 16, 1, true, false),
        JavaAudioFormat(44100f, 16, 2, true, false),
        JavaAudioFormat(22050f, 16, 1, true, false)
    )

    private const val DEVICE_CACHE_TTL_MS = 2_000L

    private val deviceCallbacks = CopyOnWriteArraySet<AudioDeviceCallback>()
    private val scanLock = Any()
    private val asyncScanInFlight = AtomicBoolean(false)
    @Volatile
    private var lastInputScanAtMs: Long = 0L

    internal val deviceScanExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PhonAcq-AudioDeviceScan-IO").apply { isDaemon = true }
    }

    init {
        refreshDevicesAsync(force = true)
    }

    private fun isMixerSupportingAnyInput(mixer: Mixer): Boolean {
        for (fmt in probeFormats) {
            try {
                if (mixer.isLineSupported(DataLine.Info(TargetDataLine::class.java, fmt))) {
                    return true
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun refreshDevices(force: Boolean = false): List<String> {
        val now = System.currentTimeMillis()
        if (!force && lastInputScanAtMs > 0L && (now - lastInputScanAtMs) < DEVICE_CACHE_TTL_MS) {
            return _availableInputDevices.value
        }
        synchronized(scanLock) {
            val lockedNow = System.currentTimeMillis()
            if (!force && lastInputScanAtMs > 0L && (lockedNow - lastInputScanAtMs) < DEVICE_CACHE_TTL_MS) {
                return _availableInputDevices.value
            }
            val names = try {
                AudioSystem.getMixerInfo()
                    .filter { info ->
                        try {
                            isMixerSupportingAnyInput(AudioSystem.getMixer(info))
                        } catch (_: Exception) {
                            false
                        }
                    }
                    .map { it.name }
                    .distinct()
            } catch (_: Exception) {
                emptyList()
            }
            val fallbackSupported = names.isNotEmpty() || probeFormats.any { fmt ->
                try {
                    AudioSystem.isLineSupported(DataLine.Info(TargetDataLine::class.java, fmt))
                } catch (_: Exception) {
                    false
                }
            }
            _availableInputDevices.value = names
            _isMicAvailable.value = fallbackSupported
            if (_selectedInputDevice.value != null && _selectedInputDevice.value !in names) {
                _selectedInputDevice.value = names.firstOrNull()
            }
            lastInputScanAtMs = System.currentTimeMillis()
            return names
        }
    }

    fun refreshDevicesAsync(force: Boolean = false, onComplete: ((List<String>) -> Unit)? = null) {
        val now = System.currentTimeMillis()
        if (!force && lastInputScanAtMs > 0L && (now - lastInputScanAtMs) < DEVICE_CACHE_TTL_MS) {
            onComplete?.invoke(_availableInputDevices.value)
            return
        }
        if (onComplete == null && !asyncScanInFlight.compareAndSet(false, true)) {
            return
        }
        deviceScanExecutor.execute {
            try {
                val list = refreshDevices(force = force)
                onComplete?.invoke(list)
            } catch (_: Exception) {
            } finally {
                if (onComplete == null) {
                    asyncScanInFlight.set(false)
                }
            }
        }
    }

    internal fun getCachedInputDevicesAndRefreshIfStale(): List<String> {
        val now = System.currentTimeMillis()
        if (lastInputScanAtMs == 0L || (now - lastInputScanAtMs) >= DEVICE_CACHE_TTL_MS) {
            refreshDevicesAsync(force = false)
        }
        return _availableInputDevices.value
    }

    internal fun addDeviceCallback(cb: AudioDeviceCallback) {
        deviceCallbacks.add(cb)
    }

    internal fun removeDeviceCallback(cb: AudioDeviceCallback) {
        deviceCallbacks.remove(cb)
    }

    private fun notifyDeviceCallbacks() {
        deviceScanExecutor.execute {
            val current = AudioManager.instance.getDevices(AudioManager.GET_DEVICES_INPUTS)
            deviceCallbacks.forEach { cb ->
                try {
                    cb.onAudioDevicesAdded(current)
                } catch (_: Exception) {}
            }
        }
    }

    fun selectDevice(deviceName: String?) {
        _selectedInputDevice.value = deviceName
        notifyDeviceCallbacks()
    }

    fun openTargetDataLine(sampleRate: Int, bufferSizeInBytes: Int): TargetDataLine? {
        val candidateRates = listOf(sampleRate, 48000, 44100, 22050).distinct()
        val candidateChannels = listOf(1, 2)
        val preferredName = _selectedInputDevice.value

        // First try the explicitly selected mixer across mono & stereo formats
        if (!preferredName.isNullOrBlank()) {
            val matchedMixerInfo = try {
                AudioSystem.getMixerInfo().firstOrNull { it.name == preferredName }
            } catch (_: Exception) {
                null
            }
            if (matchedMixerInfo != null) {
                val mixer: Mixer = AudioSystem.getMixer(matchedMixerInfo)
                for (rate in candidateRates) {
                    for (channels in candidateChannels) {
                        val format = JavaAudioFormat(rate.toFloat(), 16, channels, true, false)
                        val info = DataLine.Info(TargetDataLine::class.java, format)
                        try {
                            if (mixer.isLineSupported(info)) {
                                val line = mixer.getLine(info) as TargetDataLine
                                val frameAlignedBuf = (bufferSizeInBytes * channels).coerceAtLeast(4096 * channels)
                                line.open(format, frameAlignedBuf)
                                line.flush()
                                _isMicAvailable.value = true
                                return line
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        // Fallback to OS default line across mono & stereo formats
        for (rate in candidateRates) {
            for (channels in candidateChannels) {
                val format = JavaAudioFormat(rate.toFloat(), 16, channels, true, false)
                val info = DataLine.Info(TargetDataLine::class.java, format)
                try {
                    if (AudioSystem.isLineSupported(info)) {
                        val line = AudioSystem.getLine(info) as TargetDataLine
                        val frameAlignedBuf = (bufferSizeInBytes * channels).coerceAtLeast(4096 * channels)
                        line.open(format, frameAlignedBuf)
                        line.flush()
                        _isMicAvailable.value = true
                        return line
                    }
                } catch (_: Exception) {}
            }
        }
        _isMicAvailable.value = false
        return null
    }
}

class AudioFormat(
    val sampleRate: Int = 16000,
    val encoding: Int = ENCODING_PCM_16BIT,
    val channelMask: Int = CHANNEL_OUT_MONO
) {
    companion object {
        const val CHANNEL_IN_MONO = 16
        const val CHANNEL_OUT_MONO = 4
        const val ENCODING_PCM_16BIT = 2
    }

    class Builder {
        private var sampleRate = 16000
        private var encoding = ENCODING_PCM_16BIT
        private var channelMask = CHANNEL_OUT_MONO

        fun setSampleRate(rate: Int) = apply { sampleRate = rate }
        fun setEncoding(enc: Int) = apply { encoding = enc }
        fun setChannelMask(mask: Int) = apply { channelMask = mask }
        fun build(): AudioFormat = AudioFormat(sampleRate, encoding, channelMask)
    }
}

class AudioAttributes private constructor(val usage: Int, val contentType: Int) {
    companion object {
        const val USAGE_MEDIA = 1
        const val CONTENT_TYPE_SPEECH = 1
    }

    class Builder {
        private var usage = USAGE_MEDIA
        private var contentType = CONTENT_TYPE_SPEECH
        fun setUsage(u: Int) = apply { usage = u }
        fun setContentType(c: Int) = apply { contentType = c }
        fun build(): AudioAttributes = AudioAttributes(usage, contentType)
    }
}

class AudioTrack private constructor(
    private val sampleRate: Int,
    private val bufferSizeInBytes: Int
) {
    companion object {
        const val MODE_STREAM = 1
        const val STATE_UNINITIALIZED = 0
        const val STATE_INITIALIZED = 1
        const val WRITE_NON_BLOCKING = 1
        const val PERFORMANCE_MODE_NONE = 0
        const val PERFORMANCE_MODE_LOW_LATENCY = 1

        fun getMinBufferSize(sampleRateInHz: Int, channelConfig: Int, audioFormat: Int): Int {
            return (sampleRateInHz * 2 / 12).coerceAtLeast(2048)
        }
    }

    class Builder {
        private var sampleRate = 16000
        private var bufferSize = 4096

        fun setAudioAttributes(attrs: AudioAttributes) = apply {}
        fun setAudioFormat(fmt: AudioFormat) = apply { sampleRate = fmt.sampleRate }
        fun setBufferSizeInBytes(size: Int) = apply { bufferSize = size }
        fun setTransferMode(mode: Int) = apply {}
        fun setPerformanceMode(mode: Int) = apply {}
        fun build(): AudioTrack = AudioTrack(sampleRate, bufferSize)
    }

    private val lineLock = Any()
    private val writeLock = Any()
    private var sourceLine: SourceDataLine? = null
    private var openedSampleRate: Int = sampleRate
    private var openedChannels: Int = 1
    private var lineGeneration: Long = 0L
    private var lastWriteGeneration: Long = -1L
    private var lastInputSample: Short = 0
    private var resamplePos: Double = 0.0
    private var writeByteBuffer = ByteArray(8192)
    @Volatile
    var state: Int = STATE_UNINITIALIZED
        private set

    init {
        val candidates = buildList {
            add(sampleRate to 1)
            if (sampleRate != 16000) add(sampleRate to 2)
            add(48000 to 2)
            add(44100 to 2)
            add(48000 to 1)
            add(44100 to 1)
        }.distinct()

        for ((candRate, candCh) in candidates) {
            val fmt = JavaAudioFormat(candRate.toFloat(), 16, candCh, true, false)
            val info = DataLine.Info(SourceDataLine::class.java, fmt)
            try {
                if (AudioSystem.isLineSupported(info)) {
                    val line = AudioSystem.getLine(info) as SourceDataLine
                    val frameBytes = candCh * 2
                    val scaledBytes = (bufferSizeInBytes.toDouble() *
                        (candRate.toDouble() / sampleRate.coerceAtLeast(1).toDouble()) *
                        candCh.toDouble()).toInt()
                    val alignedBuf = ((scaledBytes.coerceAtLeast(2048 * candCh) + frameBytes - 1) / frameBytes) * frameBytes
                    line.open(fmt, alignedBuf)
                    sourceLine = line
                    openedSampleRate = candRate
                    openedChannels = candCh
                    state = STATE_INITIALIZED
                    break
                }
            } catch (_: Exception) {
            }
        }
    }

    fun play() {
        synchronized(lineLock) {
            try {
                sourceLine?.start()
            } catch (_: Exception) {}
        }
    }

    fun pause() {
        synchronized(lineLock) {
            try {
                sourceLine?.stop()
            } catch (_: Exception) {}
        }
    }

    fun flush() {
        synchronized(lineLock) {
            lineGeneration++
            try {
                sourceLine?.flush()
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        synchronized(lineLock) {
            lineGeneration++
            try {
                sourceLine?.stop()
            } catch (_: Exception) {}
        }
    }

    fun release() {
        val lineToClose: SourceDataLine?
        synchronized(lineLock) {
            lineGeneration++
            lineToClose = sourceLine
            sourceLine = null
            state = STATE_UNINITIALIZED
        }
        try {
            lineToClose?.stop()
            lineToClose?.flush()
            lineToClose?.close()
        } catch (_: Exception) {}
    }

    fun write(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int): Int {
        if (sizeInShorts <= 0) return 0
        if (offsetInShorts < 0 || offsetInShorts + sizeInShorts > audioData.size) return -1

        val line: SourceDataLine
        val outRate: Int
        val outCh: Int
        val currentGen: Long
        synchronized(lineLock) {
            line = sourceLine ?: return -1
            if (state != STATE_INITIALIZED) return -1
            outRate = openedSampleRate
            outCh = openedChannels
            currentGen = lineGeneration
        }

        return try {
            val outBytesToWrite: Int
            synchronized(writeLock) {
                if (lastWriteGeneration != currentGen) {
                    lastWriteGeneration = currentGen
                    resamplePos = 0.0
                    lastInputSample = 0
                }
                outBytesToWrite = if (outRate == sampleRate) {
                    val neededBytes = sizeInShorts * outCh * 2
                    if (writeByteBuffer.size < neededBytes) {
                        writeByteBuffer = ByteArray(neededBytes)
                    }
                    val sb = ByteBuffer.wrap(writeByteBuffer, 0, neededBytes)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                    if (outCh == 1) {
                        sb.put(audioData, offsetInShorts, sizeInShorts)
                    } else {
                        for (i in 0 until sizeInShorts) {
                            val s = audioData[offsetInShorts + i]
                            sb.put(s)
                            sb.put(s)
                        }
                    }
                    lastInputSample = audioData[offsetInShorts + sizeInShorts - 1]
                    neededBytes
                } else {
                    val maxOutFrames = kotlin.math.ceil(
                        (sizeInShorts + 2).toDouble() * outRate.toDouble() / sampleRate.coerceAtLeast(1).toDouble()
                    ).toInt() + 4
                    val maxBytes = maxOutFrames * outCh * 2
                    if (writeByteBuffer.size < maxBytes) {
                        writeByteBuffer = ByteArray(maxBytes)
                    }
                    val sb = ByteBuffer.wrap(writeByteBuffer, 0, maxBytes)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                    val ratio = sampleRate.toDouble() / outRate.toDouble()
                    var pos = resamplePos
                    var emittedFrames = 0
                    val limit = (sizeInShorts - 1).toDouble()
                    while (pos < limit && emittedFrames < maxOutFrames) {
                        val interp: Short = if (pos < 0.0) {
                            val frac = pos + 1.0
                            val s0 = lastInputSample.toDouble()
                            val s1 = audioData[offsetInShorts].toDouble()
                            (s0 + (s1 - s0) * frac).toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        } else {
                            val idx0 = pos.toInt().coerceIn(0, sizeInShorts - 1)
                            val idx1 = (idx0 + 1).coerceIn(0, sizeInShorts - 1)
                            val frac = pos - idx0.toDouble()
                            val s0 = audioData[offsetInShorts + idx0].toDouble()
                            val s1 = audioData[offsetInShorts + idx1].toDouble()
                            (s0 + (s1 - s0) * frac).toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        }
                        if (outCh == 1) {
                            sb.put(interp)
                        } else {
                            sb.put(interp)
                            sb.put(interp)
                        }
                        emittedFrames++
                        pos += ratio
                    }
                    resamplePos = pos - sizeInShorts.toDouble()
                    lastInputSample = audioData[offsetInShorts + sizeInShorts - 1]
                    emittedFrames * outCh * 2
                }
            }
            if (outBytesToWrite > 0) {
                line.write(writeByteBuffer, 0, outBytesToWrite)
            }
            synchronized(lineLock) {
                if (sourceLine !== line || state != STATE_INITIALIZED) return -1
            }
            sizeInShorts
        } catch (_: Exception) {
            -1
        }
    }
}

object MediaRecorder {
    object AudioSource {
        const val DEFAULT = 0
        const val MIC = 1
        const val VOICE_RECOGNITION = 6
        const val UNPROCESSED = 9
    }
}

class AudioRecord(
    val audioSource: Int,
    val sampleRateInHz: Int,
    val channelConfig: Int,
    val audioFormat: Int,
    val bufferSizeInBytes: Int
) {
    companion object {
        const val STATE_UNINITIALIZED = 0
        const val STATE_INITIALIZED = 1
        const val RECORDSTATE_STOPPED = 1
        const val RECORDSTATE_RECORDING = 3
        const val READ_BLOCKING = 0
        const val READ_NON_BLOCKING = 1

        fun getMinBufferSize(sampleRateInHz: Int, channelConfig: Int, audioFormat: Int): Int {
            return (sampleRateInHz * 2 / 12).coerceAtLeast(4096)
        }
    }

    private val lineLock = Any()
    private val readLock = Any()

    @Volatile
    private var targetLine: TargetDataLine? = null
    private var rawByteBuffer = ByteArray(bufferSizeInBytes.coerceAtLeast(4096))
    private var leftChannelBuf = ShortArray(0)
    private var rightChannelBuf = ShortArray(0)

    @Volatile
    var state: Int = STATE_UNINITIALIZED
        private set

    @Volatile
    var recordingState: Int = RECORDSTATE_STOPPED
        private set

    val sampleRate: Int
        get() = targetLine?.format?.sampleRate?.toInt()?.takeIf { it in 8000..192000 } ?: sampleRateInHz

    init {
        try {
            val line = DesktopAudioDeviceSelector.openTargetDataLine(sampleRateInHz, bufferSizeInBytes)
            if (line != null) {
                targetLine = line
                state = STATE_INITIALIZED
            }
        } catch (_: Exception) {
            state = STATE_UNINITIALIZED
        }
    }

    fun startRecording() {
        synchronized(lineLock) {
            val line = targetLine ?: return
            try {
                line.flush()
                line.start()
                recordingState = RECORDSTATE_RECORDING
            } catch (_: Exception) {
                recordingState = RECORDSTATE_STOPPED
            }
        }
    }

    fun read(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int): Int {
        return read(audioData, offsetInShorts, sizeInShorts, READ_BLOCKING)
    }

    private var smoothedLeftEnergy = 0.0
    private var smoothedRightEnergy = 0.0

    fun read(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, readMode: Int): Int {
        if (recordingState != RECORDSTATE_RECORDING) return -1
        if (sizeInShorts <= 0) return 0

        synchronized(readLock) {
            val line = targetLine ?: return -1
            if (recordingState != RECORDSTATE_RECORDING) return -1

            val hwChannels = line.format?.channels?.coerceAtLeast(1) ?: 1
            val frameBytes = 2 * hwChannels
            val requestedBytes = sizeInShorts * frameBytes
            val bytesToRead = if (readMode == READ_NON_BLOCKING) {
                val avail = (line.available() / frameBytes) * frameBytes
                if (avail <= 0) return 0
                minOf(requestedBytes, avail)
            } else {
                requestedBytes
            }

            if (rawByteBuffer.size < bytesToRead) {
                rawByteBuffer = ByteArray(bytesToRead)
            }
            return try {
                val bytesRead = line.read(rawByteBuffer, 0, bytesToRead)
                if (recordingState != RECORDSTATE_RECORDING || bytesRead <= 0) {
                    return if (recordingState != RECORDSTATE_RECORDING) -1 else bytesRead
                }
                val framesRead = bytesRead / frameBytes
                val bb = ByteBuffer.wrap(rawByteBuffer, 0, framesRead * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
                if (hwChannels == 1) {
                    for (i in 0 until framesRead) {
                        audioData[offsetInShorts + i] = bb.short
                    }
                } else {
                    // Transparently convert stereo-only USB interfaces (e.g. 2-channel XLR soundcards
                    // where Ch1 has the mic and Ch2 is silent) into full-level mono without -6 dB loss.
                    var sumL = 0L
                    var sumR = 0L
                    if (leftChannelBuf.size < framesRead) {
                        leftChannelBuf = ShortArray(framesRead)
                    }
                    if (rightChannelBuf.size < framesRead) {
                        rightChannelBuf = ShortArray(framesRead)
                    }
                    val leftBuf = leftChannelBuf
                    val rightBuf = rightChannelBuf
                    for (i in 0 until framesRead) {
                        val l = bb.short
                        val r = bb.short
                        for (extra in 2 until hwChannels) {
                            bb.short
                        }
                        leftBuf[i] = l
                        rightBuf[i] = r
                        sumL += kotlin.math.abs(l.toInt())
                        sumR += kotlin.math.abs(r.toInt())
                    }
                    val avgL = sumL.toDouble() / framesRead.coerceAtLeast(1)
                    val avgR = sumR.toDouble() / framesRead.coerceAtLeast(1)
                    smoothedLeftEnergy = smoothedLeftEnergy * 0.85 + avgL * 0.15
                    smoothedRightEnergy = smoothedRightEnergy * 0.85 + avgR * 0.15

                    val useLeftOnly = smoothedLeftEnergy > 120.0 && smoothedRightEnergy < smoothedLeftEnergy * 0.15
                    val useRightOnly = smoothedRightEnergy > 120.0 && smoothedLeftEnergy < smoothedRightEnergy * 0.15

                    when {
                        useLeftOnly -> {
                            for (i in 0 until framesRead) audioData[offsetInShorts + i] = leftBuf[i]
                        }
                        useRightOnly -> {
                            for (i in 0 until framesRead) audioData[offsetInShorts + i] = rightBuf[i]
                        }
                        else -> {
                            for (i in 0 until framesRead) {
                                val mixed = (leftBuf[i].toInt() + rightBuf[i].toInt()) / 2
                                audioData[offsetInShorts + i] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            }
                        }
                    }
                }
                framesRead
            } catch (_: Exception) {
                -1
            }
        }
    }

    fun stop() {
        val lineToStop: TargetDataLine?
        synchronized(lineLock) {
            recordingState = RECORDSTATE_STOPPED
            lineToStop = targetLine
        }
        try {
            // Stop/flush outside readLock so any blocking line.read() unblocks promptly
            lineToStop?.stop()
            lineToStop?.flush()
        } catch (_: Exception) {}
    }

    fun release() {
        stop()
        // Wait for any in-flight read() to exit before closing and clearing targetLine
        synchronized(readLock) {
            val lineToClose: TargetDataLine?
            synchronized(lineLock) {
                lineToClose = targetLine
                targetLine = null
                state = STATE_UNINITIALIZED
                recordingState = RECORDSTATE_STOPPED
            }
            try {
                lineToClose?.close()
            } catch (_: Exception) {}
        }
    }
}

class PlaybackParams {
    private var _speed: Float = 1.0f
    private var _pitch: Float = 1.0f

    val speed: Float
        get() = _speed

    val pitch: Float
        get() = _pitch

    fun setSpeed(speed: Float): PlaybackParams {
        if (speed.isFinite() && speed > 0f) {
            _speed = speed.coerceIn(0.25f, 4.0f)
        }
        return this
    }

    fun setPitch(pitch: Float): PlaybackParams {
        if (pitch.isFinite() && pitch > 0f) {
            _pitch = pitch.coerceIn(0.25f, 4.0f)
        }
        return this
    }

    fun allowDefaults(): PlaybackParams = this
}

class MediaPlayer {
    fun interface OnCompletionListener {
        fun onCompletion(mp: MediaPlayer)
    }

    fun interface OnErrorListener {
        fun onError(mp: MediaPlayer, what: Int, extra: Int): Boolean
    }

    companion object {
        const val MEDIA_ERROR_UNKNOWN = 1
        const val MEDIA_ERROR_IO = -1004

        private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "DesktopMediaPlayer-Callback").apply { isDaemon = true }
        }
    }

    private data class PreparedAudioMeta(
        val file: File,
        val pcmFormat: JavaAudioFormat,
        val totalFrames: Long,
        val durationUs: Long,
        val outputRate: Int,
        val outputChannels: Int
    )

    private class OpenedPcmStream(
        private val bis: BufferedInputStream,
        private val rawStream: AudioInputStream,
        val pcmStream: AudioInputStream
    ) : Closeable {
        override fun close() {
            runCatching {
                if (pcmStream !== rawStream) pcmStream.close()
            }
            runCatching { rawStream.close() }
            runCatching { bis.close() }
        }
    }

    /**
     * Streaming Waveform Similarity Overlap-Add (WSOLA) time-stretcher that preserves pitch
     * across arbitrary speech speeds without loading the full recording into memory.
     */
    private class StreamingWsolaProcessor(
        private val sampleRate: Int,
        private val channels: Int,
        startFrame: Long
    ) {
        private val winSize: Int = (((sampleRate * 0.030).toInt()).coerceIn(256, 4096) / 2) * 2
        private val hopSyn: Int = winSize / 2
        private val searchRadius: Int = (sampleRate * 0.012).toInt().coerceIn(32, winSize)
        private val corrStride: Int = (sampleRate / 8000).coerceAtLeast(1)
        private val offsetStride: Int = if (searchRadius > 240) 2 else 1
        private val hann = FloatArray(winSize) { i ->
            (0.5 * (1.0 - kotlin.math.cos((2.0 * Math.PI * i) / winSize))).toFloat()
        }

        private var inBuf = ShortArray((winSize + searchRadius * 2 + 8192) * channels)
        private var inBufFrames: Int = 0
        private var bufBaseFrame: Long = startFrame
        private var prevAbsStart: Long = startFrame
        private var nominalAbsPos: Double = startFrame.toDouble()
        private var firstFrame: Boolean = true
        private var eofReached: Boolean = false
        private var tailFlushed: Boolean = false
        private val olaBuf = FloatArray(winSize * channels)
        private val readByteBuf = ByteArray(8192 * channels * 2)
        private var outHopBuf = ShortArray(winSize * channels)

        var lastConsumedSourceFrame: Long = startFrame
            private set

        private fun ensureInputCapacity(minFrames: Int) {
            val neededShorts = minFrames * channels
            if (inBuf.size < neededShorts) {
                inBuf = inBuf.copyOf(maxOf(neededShorts, inBuf.size * 2))
            }
        }

        private fun fillUntil(stream: AudioInputStream, targetEndAbs: Long) {
            if (eofReached) return
            val frameBytes = channels * 2
            while (!eofReached && (bufBaseFrame + inBufFrames) < targetEndAbs) {
                val maxBytes = (readByteBuf.size / frameBytes) * frameBytes
                val n = stream.read(readByteBuf, 0, maxBytes)
                if (n <= 0) {
                    eofReached = true
                    break
                }
                val usableBytes = (n / frameBytes) * frameBytes
                if (usableBytes <= 0) continue
                val readFrames = usableBytes / frameBytes
                ensureInputCapacity(inBufFrames + readFrames)
                val sb = ByteBuffer.wrap(readByteBuf, 0, usableBytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                sb.get(inBuf, inBufFrames * channels, readFrames * channels)
                inBufFrames += readFrames
            }
        }

        private fun discardBefore(keepAbsFrame: Long) {
            val clampedKeep = keepAbsFrame.coerceAtLeast(bufBaseFrame)
            val dropFrames = (clampedKeep - bufBaseFrame).toInt().coerceAtMost(inBufFrames)
            if (dropFrames > 0) {
                val remainFrames = inBufFrames - dropFrames
                if (remainFrames > 0) {
                    System.arraycopy(inBuf, dropFrames * channels, inBuf, 0, remainFrames * channels)
                }
                inBufFrames = remainFrames
                bufBaseFrame += dropFrames
            }
        }

        private fun monoSampleAt(localFrame: Int): Float {
            val base = localFrame * channels
            return if (channels == 1) {
                inBuf[base].toFloat()
            } else {
                (inBuf[base].toInt() + inBuf[base + 1].toInt()) * 0.5f
            }
        }

        private fun findBestOverlapStart(natLocal: Int, targetLocal: Int): Int {
            val minCand = maxOf(0, targetLocal - searchRadius)
            val maxCand = minOf(inBufFrames - winSize, targetLocal + searchRadius)
            if (minCand >= maxCand) return minCand.coerceIn(0, (inBufFrames - winSize).coerceAtLeast(0))
            if (natLocal < 0 || natLocal + hopSyn > inBufFrames) {
                return targetLocal.coerceIn(minCand, maxCand)
            }

            var refEnergy = 0.0
            var k = 0
            while (k < hopSyn) {
                val r = monoSampleAt(natLocal + k).toDouble()
                refEnergy += r * r
                k += corrStride
            }
            if (refEnergy < 1.0) {
                return targetLocal.coerceIn(minCand, maxCand)
            }

            var bestCand = targetLocal.coerceIn(minCand, maxCand)
            var bestScore = Double.NEGATIVE_INFINITY
            var cand = minCand
            while (cand <= maxCand) {
                var dot = 0.0
                var candEnergy = 0.0
                var idx = 0
                while (idx < hopSyn) {
                    val r = monoSampleAt(natLocal + idx).toDouble()
                    val c = monoSampleAt(cand + idx).toDouble()
                    dot += r * c
                    candEnergy += c * c
                    idx += corrStride
                }
                val denom = kotlin.math.sqrt(refEnergy * candEnergy)
                val score = if (denom > 1e-6) dot / denom else 0.0
                if (score > bestScore) {
                    bestScore = score
                    bestCand = cand
                }
                cand += offsetStride
            }
            return bestCand
        }

        private fun emitFloatRange(floatCount: Int): ShortArray {
            if (outHopBuf.size < floatCount) {
                outHopBuf = ShortArray(floatCount)
            }
            for (i in 0 until floatCount) {
                outHopBuf[i] = olaBuf[i].toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            return outHopBuf
        }

        /**
         * Produces the next chunk of time-stretched PCM shorts (written into the returned array;
         * only `[0, returnedCount)` is valid). Returns `0` when EOF has been completely flushed.
         */
        fun nextBlock(stream: AudioInputStream, stretchFactor: Float, outCountHolder: IntArray): ShortArray? {
            if (tailFlushed) {
                outCountHolder[0] = 0
                return null
            }
            val safeStretch = stretchFactor.toDouble().coerceIn(0.15, 6.0)
            if (firstFrame) {
                fillUntil(stream, bufBaseFrame + winSize + searchRadius)
                if (inBufFrames <= 0) {
                    tailFlushed = true
                    outCountHolder[0] = 0
                    return null
                }
                if (inBufFrames < winSize) {
                    val count = inBufFrames * channels
                    if (outHopBuf.size < count) outHopBuf = ShortArray(count)
                    System.arraycopy(inBuf, 0, outHopBuf, 0, count)
                    lastConsumedSourceFrame = bufBaseFrame + inBufFrames
                    inBufFrames = 0
                    firstFrame = false
                    tailFlushed = true
                    outCountHolder[0] = count
                    return outHopBuf
                }
                for (i in 0 until hopSyn) {
                    val base = i * channels
                    for (ch in 0 until channels) {
                        olaBuf[base + ch] = inBuf[base + ch].toFloat()
                    }
                }
                for (i in hopSyn until winSize) {
                    val w = hann[i]
                    val base = i * channels
                    for (ch in 0 until channels) {
                        olaBuf[base + ch] = inBuf[base + ch].toFloat() * w
                    }
                }
                val emitCount = hopSyn * channels
                val res = emitFloatRange(emitCount)
                System.arraycopy(olaBuf, emitCount, olaBuf, 0, emitCount)
                java.util.Arrays.fill(olaBuf, emitCount, winSize * channels, 0f)
                prevAbsStart = bufBaseFrame
                nominalAbsPos = bufBaseFrame.toDouble() + hopSyn.toDouble() * safeStretch
                lastConsumedSourceFrame = bufBaseFrame + hopSyn
                firstFrame = false
                outCountHolder[0] = emitCount
                return res
            }

            val natAbs = prevAbsStart + hopSyn
            val targetAbs = kotlin.math.round(nominalAbsPos).toLong()
            val keepFrom = minOf(natAbs, targetAbs - searchRadius).coerceAtLeast(bufBaseFrame)
            discardBefore(keepFrom)
            val needEnd = maxOf(natAbs + winSize, targetAbs + searchRadius + winSize)
            fillUntil(stream, needEnd)

            val natLocal = (natAbs - bufBaseFrame).toInt()
            val targetLocal = (targetAbs - bufBaseFrame).toInt()

            if (inBufFrames >= winSize && targetLocal + winSize <= inBufFrames) {
                val candLocal = findBestOverlapStart(natLocal, targetLocal)
                for (i in 0 until winSize) {
                    val w = hann[i]
                    val dst = i * channels
                    val src = (candLocal + i) * channels
                    for (ch in 0 until channels) {
                        olaBuf[dst + ch] += inBuf[src + ch].toFloat() * w
                    }
                }
                val emitCount = hopSyn * channels
                val res = emitFloatRange(emitCount)
                System.arraycopy(olaBuf, emitCount, olaBuf, 0, emitCount)
                java.util.Arrays.fill(olaBuf, emitCount, winSize * channels, 0f)
                prevAbsStart = bufBaseFrame + candLocal
                nominalAbsPos += hopSyn.toDouble() * safeStretch
                lastConsumedSourceFrame = (prevAbsStart + hopSyn).coerceAtLeast(lastConsumedSourceFrame)
                outCountHolder[0] = emitCount
                return res
            }

            // Clean EOF tail flush: overlap remaining natural frames then emit any dry tail
            tailFlushed = true
            val remainFromNat = (inBufFrames - natLocal).coerceAtLeast(0)
            if (remainFromNat <= 0) {
                val emitCount = hopSyn * channels
                val res = emitFloatRange(emitCount)
                java.util.Arrays.fill(olaBuf, 0f)
                inBufFrames = 0
                outCountHolder[0] = emitCount
                return res
            }

            val overlapFrames = minOf(hopSyn, remainFromNat)
            for (i in 0 until overlapFrames) {
                val w = hann[i]
                val dst = i * channels
                val src = (natLocal + i) * channels
                for (ch in 0 until channels) {
                    olaBuf[dst + ch] += inBuf[src + ch].toFloat() * w
                }
            }
            val tailFrames = remainFromNat - overlapFrames
            val totalFlushFrames = overlapFrames + tailFrames
            val totalFlushShorts = totalFlushFrames * channels
            if (outHopBuf.size < totalFlushShorts) {
                outHopBuf = ShortArray(totalFlushShorts)
            }
            for (i in 0 until overlapFrames * channels) {
                outHopBuf[i] = olaBuf[i].toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            if (tailFrames > 0) {
                System.arraycopy(
                    inBuf,
                    (natLocal + overlapFrames) * channels,
                    outHopBuf,
                    overlapFrames * channels,
                    tailFrames * channels
                )
            }
            java.util.Arrays.fill(olaBuf, 0f)
            lastConsumedSourceFrame = bufBaseFrame + inBufFrames
            inBufFrames = 0
            outCountHolder[0] = totalFlushShorts
            return outHopBuf
        }
    }

    private val stateLock = Any()
    private val playbackGen = AtomicLong(0L)

    private var sourceFile: File? = null
    private var preparedMeta: PreparedAudioMeta? = null
    @Volatile private var completionListener: OnCompletionListener? = null
    @Volatile private var errorListener: OnErrorListener? = null
    @Volatile private var originalDurationUs: Long = 0L
    @Volatile private var _playbackParams: PlaybackParams = PlaybackParams()
    @Volatile private var targetSpeed: Float = 1.0f
    @Volatile private var targetPitch: Float = 1.0f
    @Volatile var isLooping: Boolean = false

    @Volatile private var isStarted: Boolean = false
    @Volatile private var isReleased: Boolean = false
    @Volatile private var playbackCompleted: Boolean = false
    @Volatile private var currentLogicalFrame: Long = 0L
    @Volatile private var pendingSeekMicros: Long? = null
    @Volatile private var activeLine: SourceDataLine? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var seekRequestedFrame: Long = -1L

    // Audible DAC position tracking (updated on worker thread, read from UI thread)
    @Volatile private var activeLineOutRate: Int = 44100
    @Volatile private var activeBaseLineFramePos: Long = 0L
    @Volatile private var activeWrittenOutFrames: Long = 0L
    @Volatile private var activeWrittenSourceFrame: Long = 0L
    @Volatile private var activeEffectiveSpeed: Float = 1.0f

    var playbackParams: PlaybackParams
        get() = PlaybackParams().setSpeed(_playbackParams.speed).setPitch(_playbackParams.pitch)
        set(value) {
            val newSpeed = value.speed.coerceIn(0.25f, 4.0f)
            val newPitch = value.pitch.coerceIn(0.25f, 4.0f)
            _playbackParams = PlaybackParams().setSpeed(newSpeed).setPitch(newPitch)
            targetSpeed = newSpeed
            targetPitch = newPitch
        }

    fun setDataSource(path: String) {
        synchronized(stateLock) {
            sourceFile = File(path)
            preparedMeta = null
            playbackCompleted = false
            currentLogicalFrame = 0L
        }
    }

    fun setDataSource(context: Context, uri: Uri) {
        val file = uri.toFile() ?: throw IOException("Unsupported data source URI: $uri")
        setDataSource(file.absolutePath)
    }

    fun reset() {
        stopActivePlaybackLocked(markReleased = false)
        synchronized(stateLock) {
            sourceFile = null
            preparedMeta = null
            originalDurationUs = 0L
            _playbackParams = PlaybackParams()
            targetSpeed = 1.0f
            targetPitch = 1.0f
            isLooping = false
            playbackCompleted = false
            currentLogicalFrame = 0L
            pendingSeekMicros = null
            seekRequestedFrame = -1L
        }
    }

    private fun probeOutputFormat(preferredFmt: JavaAudioFormat): Pair<Int, Int> {
        val prefRate = preferredFmt.sampleRate.toInt().coerceAtLeast(8000)
        val prefCh = preferredFmt.channels.coerceIn(1, 2)
        val candidates = listOf(
            prefRate to prefCh,
            prefRate to 2,
            48000 to 2,
            44100 to 2,
            48000 to 1,
            44100 to 1
        ).distinct()
        for ((rate, ch) in candidates) {
            val fmt = JavaAudioFormat(rate.toFloat(), 16, ch, true, false)
            val info = DataLine.Info(SourceDataLine::class.java, fmt)
            try {
                if (AudioSystem.isLineSupported(info)) {
                    return rate to ch
                }
            } catch (_: Exception) {
            }
        }
        return prefRate to prefCh
    }

    fun prepare() {
        val file = synchronized(stateLock) { sourceFile }
            ?: throw IOException("No data source set")
        if (!file.exists() || file.length() <= 44L) {
            dispatchError(MEDIA_ERROR_IO, 0)
            throw IOException("Audio file missing or empty: ${file.absolutePath}")
        }

        stopActivePlaybackLocked(markReleased = false)

        try {
            val meta = BufferedInputStream(FileInputStream(file)).use { bis ->
                AudioSystem.getAudioInputStream(bis).use { rawStream ->
                    val baseFmt = rawStream.format
                    val targetRate = if (baseFmt.sampleRate > 0f) baseFmt.sampleRate else 44100f
                    val channels = baseFmt.channels.coerceIn(1, 2)
                    val pcmFmt = JavaAudioFormat(
                        JavaAudioFormat.Encoding.PCM_SIGNED,
                        targetRate,
                        16,
                        channels,
                        channels * 2,
                        targetRate,
                        false
                    )
                    val totalFrames = if (
                        rawStream.frameLength != AudioSystem.NOT_SPECIFIED.toLong() &&
                        rawStream.frameLength > 0L &&
                        baseFmt.sampleRate == targetRate
                    ) {
                        rawStream.frameLength
                    } else {
                        val pcmStream = if (baseFmt.matches(pcmFmt)) {
                            rawStream
                        } else {
                            AudioSystem.getAudioInputStream(pcmFmt, rawStream)
                        }
                        var totalBytes = 0L
                        val scratch = ByteArray(8192)
                        if (pcmStream !== rawStream) {
                            pcmStream.use { ps ->
                                while (true) {
                                    val n = ps.read(scratch)
                                    if (n <= 0) break
                                    totalBytes += n
                                }
                            }
                        } else {
                            while (true) {
                                val n = pcmStream.read(scratch)
                                if (n <= 0) break
                                totalBytes += n
                            }
                        }
                        totalBytes / pcmFmt.frameSize.coerceAtLeast(2)
                    }
                    val durationUs = ((totalFrames.toDouble() / targetRate.toDouble()) * 1_000_000.0)
                        .toLong().coerceAtLeast(0L)
                    val (outRate, outCh) = probeOutputFormat(pcmFmt)
                    PreparedAudioMeta(
                        file = file,
                        pcmFormat = pcmFmt,
                        totalFrames = totalFrames,
                        durationUs = durationUs,
                        outputRate = outRate,
                        outputChannels = outCh
                    )
                }
            }

            synchronized(stateLock) {
                isReleased = false
                preparedMeta = meta
                originalDurationUs = meta.durationUs
                playbackCompleted = false
                val initUs = (pendingSeekMicros ?: 0L).coerceIn(0L, meta.durationUs)
                currentLogicalFrame = ((initUs.toDouble() / 1_000_000.0) * meta.pcmFormat.sampleRate.toDouble())
                    .toLong().coerceIn(0L, meta.totalFrames.coerceAtLeast(0L))
            }
        } catch (e: Exception) {
            dispatchError(MEDIA_ERROR_IO, 0)
            if (e is IOException) throw e
            throw IOException("Failed to prepare audio: ${e.message}", e)
        }
    }

    private fun openStreamAtFrame(meta: PreparedAudioMeta, startFrame: Long): OpenedPcmStream {
        val bis = BufferedInputStream(FileInputStream(meta.file))
        var rawStream: AudioInputStream? = null
        var pcmStream: AudioInputStream? = null
        try {
            rawStream = AudioSystem.getAudioInputStream(bis)
            val baseFmt = rawStream.format
            pcmStream = if (baseFmt.matches(meta.pcmFormat)) {
                rawStream
            } else {
                AudioSystem.getAudioInputStream(meta.pcmFormat, rawStream)
            }
            val frameBytes = meta.pcmFormat.frameSize.coerceAtLeast(2)
            var bytesRemaining = startFrame.coerceAtLeast(0L) * frameBytes
            val skipScratch = ByteArray(4096)
            while (bytesRemaining > 0L) {
                val skipped = pcmStream.skip(bytesRemaining)
                if (skipped > 0L) {
                    bytesRemaining -= skipped
                } else {
                    val toRead = minOf(bytesRemaining, skipScratch.size.toLong()).toInt()
                    val n = pcmStream.read(skipScratch, 0, toRead)
                    if (n <= 0) break
                    bytesRemaining -= n
                }
            }
            return OpenedPcmStream(bis, rawStream, pcmStream)
        } catch (t: Throwable) {
            runCatching { if (pcmStream !== rawStream) pcmStream?.close() }
            runCatching { rawStream?.close() }
            runCatching { bis.close() }
            throw t
        }
    }

    private fun openSourceDataLine(meta: PreparedAudioMeta): SourceDataLine {
        val candidates = listOf(
            meta.outputRate to meta.outputChannels,
            meta.pcmFormat.sampleRate.toInt().coerceAtLeast(8000) to meta.pcmFormat.channels.coerceIn(1, 2),
            48000 to 2,
            44100 to 2,
            48000 to 1,
            44100 to 1
        ).distinct()
        var lastError: Exception? = null
        for ((rate, ch) in candidates) {
            val fmt = JavaAudioFormat(rate.toFloat(), 16, ch, true, false)
            val info = DataLine.Info(SourceDataLine::class.java, fmt)
            try {
                if (AudioSystem.isLineSupported(info)) {
                    val line = AudioSystem.getLine(info) as SourceDataLine
                    val frameBytes = ch * 2
                    val bufFrames = (rate * 0.08).toInt().coerceIn(2048, 8192)
                    line.open(fmt, bufFrames * frameBytes)
                    line.start()
                    return line
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("No supported SourceDataLine output format available")
    }

    private fun dispatchCompletion() {
        val listener = completionListener ?: return
        if (isReleased) return
        val task = Runnable {
            if (!isReleased) {
                try {
                    listener.onCompletion(this)
                } catch (_: Exception) {}
            }
        }
        try {
            SwingUtilities.invokeLater(task)
        } catch (_: Exception) {
            callbackExecutor.execute(task)
        }
    }

    private fun dispatchError(what: Int, extra: Int) {
        val listener = errorListener ?: return
        if (isReleased) return
        val task = Runnable {
            if (!isReleased) {
                try {
                    listener.onError(this, what, extra)
                } catch (_: Exception) {}
            }
        }
        try {
            SwingUtilities.invokeLater(task)
        } catch (_: Exception) {
            callbackExecutor.execute(task)
        }
    }

    fun seekTo(msec: Int) {
        val logicalUs = (msec.toLong() * 1000L).coerceAtLeast(0L)
        synchronized(stateLock) {
            pendingSeekMicros = logicalUs
            val meta = preparedMeta ?: return
            val clampedUs = logicalUs.coerceIn(0L, meta.durationUs.coerceAtLeast(0L))
            val targetFrame = ((clampedUs.toDouble() / 1_000_000.0) * meta.pcmFormat.sampleRate.toDouble())
                .toLong().coerceIn(0L, meta.totalFrames.coerceAtLeast(0L))
            currentLogicalFrame = targetFrame
            playbackCompleted = false
            if (isStarted) {
                seekRequestedFrame = targetFrame
            }
        }
    }

    fun start() {
        val meta: PreparedAudioMeta
        val startFrame: Long
        val myGen: Long
        synchronized(stateLock) {
            if (isReleased) return
            meta = preparedMeta ?: return
            if (isStarted) return

            if (playbackCompleted || (meta.totalFrames > 0L && currentLogicalFrame >= meta.totalFrames - 1L)) {
                currentLogicalFrame = 0L
                pendingSeekMicros = 0L
                playbackCompleted = false
            }
            startFrame = currentLogicalFrame.coerceIn(0L, meta.totalFrames.coerceAtLeast(0L))
            seekRequestedFrame = -1L
            isStarted = true
            myGen = playbackGen.incrementAndGet()
            val worker = Thread({
                runStreamingPlayback(myGen, meta, startFrame)
            }, "DesktopMediaPlayer-$myGen").apply {
                isDaemon = true
            }
            playbackThread = worker
            worker.start()
        }
    }

    private fun runStreamingPlayback(myGen: Long, meta: PreparedAudioMeta, initialStartFrame: Long) {
        var line: SourceDataLine? = null
        var openedStream: OpenedPcmStream? = null
        try {
            val openedLine = openSourceDataLine(meta)
            synchronized(stateLock) {
                if (playbackGen.get() != myGen || !isStarted || isReleased) {
                    runCatching { openedLine.stop(); openedLine.close() }
                    return
                }
                activeLine = openedLine
            }
            line = openedLine

            val lineFmt = openedLine.format
            val lineRate = lineFmt.sampleRate.toInt().coerceAtLeast(8000)
            val lineCh = lineFmt.channels.coerceIn(1, 2)
            val srcRate = meta.pcmFormat.sampleRate.toInt().coerceAtLeast(8000)
            val srcCh = meta.pcmFormat.channels.coerceIn(1, 2)

            activeLineOutRate = lineRate
            activeBaseLineFramePos = openedLine.longFramePosition
            activeWrittenOutFrames = 0L
            activeWrittenSourceFrame = initialStartFrame
            activeEffectiveSpeed = targetSpeed

            var sessionStartFrame = initialStartFrame
            var currentOpened = openStreamAtFrame(meta, sessionStartFrame)
            openedStream = currentOpened

            var wsola: StreamingWsolaProcessor? = null
            var wsolaForSpeed = targetSpeed
            var wsolaForPitch = targetPitch
            var resamplerPhase = 0.0
            val prevSrcSamples = ShortArray(srcCh)
            var hasPrevSample = false
            val rawReadBytes = ByteArray(2048 * srcCh * 2)
            var rawShortsBuf = ShortArray(2048 * srcCh)
            var outBytesBuf = ByteArray(16384)
            val countHolder = IntArray(1)

            while (playbackGen.get() == myGen && isStarted && !isReleased) {
                val requestedSeek = seekRequestedFrame
                if (requestedSeek >= 0L) {
                    seekRequestedFrame = -1L
                    runCatching { openedLine.flush() }
                    runCatching { currentOpened.close() }
                    sessionStartFrame = requestedSeek.coerceIn(0L, meta.totalFrames.coerceAtLeast(0L))
                    currentOpened = openStreamAtFrame(meta, sessionStartFrame)
                    openedStream = currentOpened
                    wsola = null
                    resamplerPhase = 0.0
                    hasPrevSample = false
                    activeBaseLineFramePos = openedLine.longFramePosition
                    activeWrittenOutFrames = 0L
                    activeWrittenSourceFrame = sessionStartFrame
                    currentLogicalFrame = sessionStartFrame
                }

                val curSpeed = targetSpeed.coerceIn(0.25f, 4.0f)
                val curPitch = targetPitch.coerceIn(0.25f, 4.0f)
                val stretchFactor = curSpeed / curPitch
                val useWsola = kotlin.math.abs(stretchFactor - 1.0f) > 0.005f

                if (useWsola && (wsola == null || kotlin.math.abs(curSpeed - wsolaForSpeed) > 0.005f || kotlin.math.abs(curPitch - wsolaForPitch) > 0.005f)) {
                    // Re-anchor WSOLA seamlessly at current logical source frame when speed changes dynamically
                    val anchorFrame = wsola?.lastConsumedSourceFrame ?: activeWrittenSourceFrame
                    if (wsola == null) {
                        wsola = StreamingWsolaProcessor(srcRate, srcCh, anchorFrame)
                    }
                    wsolaForSpeed = curSpeed
                    wsolaForPitch = curPitch
                } else if (!useWsola && wsola != null) {
                    val resumeFrame = wsola.lastConsumedSourceFrame
                    wsola = null
                    runCatching { currentOpened.close() }
                    currentOpened = openStreamAtFrame(meta, resumeFrame)
                    openedStream = currentOpened
                    activeWrittenSourceFrame = resumeFrame
                }

                val pcmShorts: ShortArray
                val pcmShortCount: Int
                val newSourceFrame: Long

                if (useWsola && wsola != null) {
                    val block = wsola.nextBlock(currentOpened.pcmStream, stretchFactor, countHolder)
                    pcmShortCount = countHolder[0]
                    if (block == null || pcmShortCount <= 0) {
                        pcmShorts = rawShortsBuf
                        newSourceFrame = meta.totalFrames
                    } else {
                        pcmShorts = block
                        newSourceFrame = wsola.lastConsumedSourceFrame
                    }
                } else {
                    val frameBytes = srcCh * 2
                    val maxRead = (rawReadBytes.size / frameBytes) * frameBytes
                    val bytesRead = currentOpened.pcmStream.read(rawReadBytes, 0, maxRead)
                    if (bytesRead <= 0) {
                        pcmShorts = rawShortsBuf
                        pcmShortCount = 0
                        newSourceFrame = meta.totalFrames
                    } else {
                        val usable = (bytesRead / frameBytes) * frameBytes
                        val framesRead = usable / frameBytes
                        pcmShortCount = framesRead * srcCh
                        if (rawShortsBuf.size < pcmShortCount) rawShortsBuf = ShortArray(pcmShortCount)
                        ByteBuffer.wrap(rawReadBytes, 0, usable)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer()
                            .get(rawShortsBuf, 0, pcmShortCount)
                        pcmShorts = rawShortsBuf
                        newSourceFrame = (activeWrittenSourceFrame + framesRead).coerceAtMost(meta.totalFrames)
                    }
                }

                if (pcmShortCount <= 0) {
                    if (playbackGen.get() != myGen || !isStarted || isReleased || seekRequestedFrame >= 0L) {
                        continue
                    }
                    // Wait for hardware line buffer to play out cleanly
                    runCatching { openedLine.drain() }
                    if (playbackGen.get() != myGen || !isStarted || isReleased || seekRequestedFrame >= 0L) {
                        continue
                    }
                    if (isLooping) {
                        runCatching { currentOpened.close() }
                        sessionStartFrame = 0L
                        currentOpened = openStreamAtFrame(meta, 0L)
                        openedStream = currentOpened
                        wsola = null
                        resamplerPhase = 0.0
                        hasPrevSample = false
                        activeBaseLineFramePos = openedLine.longFramePosition
                        activeWrittenOutFrames = 0L
                        activeWrittenSourceFrame = 0L
                        currentLogicalFrame = 0L
                        continue
                    } else {
                        synchronized(stateLock) {
                            if (playbackGen.get() == myGen && !isReleased) {
                                isStarted = false
                                playbackCompleted = true
                                currentLogicalFrame = meta.totalFrames
                                activeLine = null
                            }
                        }
                        dispatchCompletion()
                        break
                    }
                }

                // Convert channels (mono<->stereo) and resample if pitch != 1.0f or output rate differs
                val inFrames = pcmShortCount / srcCh
                val pitchRatio = (srcRate.toDouble() / lineRate.toDouble()) * curPitch.toDouble()
                val needsResample = kotlin.math.abs(pitchRatio - 1.0) > 1e-4

                val outBytesCount: Int
                val outFramesCount: Int
                if (!needsResample && srcCh == lineCh) {
                    outFramesCount = inFrames
                    outBytesCount = pcmShortCount * 2
                    if (outBytesBuf.size < outBytesCount) outBytesBuf = ByteArray(outBytesCount)
                    ByteBuffer.wrap(outBytesBuf, 0, outBytesCount)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .put(pcmShorts, 0, pcmShortCount)
                    for (c in 0 until srcCh) {
                        prevSrcSamples[c] = pcmShorts[(inFrames - 1) * srcCh + c]
                    }
                    hasPrevSample = true
                } else if (!needsResample) {
                    outFramesCount = inFrames
                    outBytesCount = inFrames * lineCh * 2
                    if (outBytesBuf.size < outBytesCount) outBytesBuf = ByteArray(outBytesCount)
                    val sb = ByteBuffer.wrap(outBytesBuf, 0, outBytesCount)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                    for (f in 0 until inFrames) {
                        if (srcCh == 1 && lineCh == 2) {
                            val s = pcmShorts[f]
                            sb.put(s)
                            sb.put(s)
                        } else {
                            val s = ((pcmShorts[f * 2].toInt() + pcmShorts[f * 2 + 1].toInt()) / 2).toShort()
                            sb.put(s)
                        }
                    }
                    for (c in 0 until srcCh) {
                        prevSrcSamples[c] = pcmShorts[(inFrames - 1) * srcCh + c]
                    }
                    hasPrevSample = true
                } else {
                    val maxOutFrames = kotlin.math.ceil((inFrames + 2).toDouble() / pitchRatio).toInt() + 4
                    val maxBytes = maxOutFrames * lineCh * 2
                    if (outBytesBuf.size < maxBytes) outBytesBuf = ByteArray(maxBytes)
                    val sb = ByteBuffer.wrap(outBytesBuf, 0, maxBytes)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                    var pos = resamplerPhase
                    var emitted = 0
                    val limit = (inFrames - 1).toDouble()
                    while (pos < limit && emitted < maxOutFrames) {
                        val idx0: Int
                        val idx1: Int
                        val frac: Double
                        val usePrev = pos < 0.0 && hasPrevSample
                        if (usePrev) {
                            idx0 = -1
                            idx1 = 0
                            frac = pos + 1.0
                        } else {
                            idx0 = pos.toInt().coerceIn(0, inFrames - 1)
                            idx1 = (idx0 + 1).coerceIn(0, inFrames - 1)
                            frac = pos - idx0.toDouble()
                        }

                        if (srcCh == lineCh) {
                            for (c in 0 until lineCh) {
                                val s0 = if (idx0 < 0) prevSrcSamples[c].toDouble() else pcmShorts[idx0 * srcCh + c].toDouble()
                                val s1 = pcmShorts[idx1 * srcCh + c].toDouble()
                                val v = (s0 + (s1 - s0) * frac).toInt()
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                                sb.put(v)
                            }
                        } else if (srcCh == 1 && lineCh == 2) {
                            val s0 = if (idx0 < 0) prevSrcSamples[0].toDouble() else pcmShorts[idx0].toDouble()
                            val s1 = pcmShorts[idx1].toDouble()
                            val v = (s0 + (s1 - s0) * frac).toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            sb.put(v)
                            sb.put(v)
                        } else {
                            val l0 = if (idx0 < 0) prevSrcSamples[0].toDouble() else pcmShorts[idx0 * 2].toDouble()
                            val r0 = if (idx0 < 0) prevSrcSamples[1].toDouble() else pcmShorts[idx0 * 2 + 1].toDouble()
                            val l1 = pcmShorts[idx1 * 2].toDouble()
                            val r1 = pcmShorts[idx1 * 2 + 1].toDouble()
                            val m0 = (l0 + r0) * 0.5
                            val m1 = (l1 + r1) * 0.5
                            val v = (m0 + (m1 - m0) * frac).toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            sb.put(v)
                        }
                        emitted++
                        pos += pitchRatio
                    }
                    resamplerPhase = pos - inFrames.toDouble()
                    for (c in 0 until srcCh) {
                        prevSrcSamples[c] = pcmShorts[(inFrames - 1) * srcCh + c]
                    }
                    hasPrevSample = true
                    outFramesCount = emitted
                    outBytesCount = emitted * lineCh * 2
                }

                if (outBytesCount > 0 && playbackGen.get() == myGen && isStarted && !isReleased) {
                    openedLine.write(outBytesBuf, 0, outBytesCount)
                    activeWrittenOutFrames += outFramesCount
                    activeWrittenSourceFrame = newSourceFrame
                    activeEffectiveSpeed = curSpeed
                    currentLogicalFrame = currentAudibleFrameLocked(openedLine, meta)
                }
            }
        } catch (e: Exception) {
            val wasSuperseded = playbackGen.get() != myGen || !isStarted || isReleased
            if (!wasSuperseded) {
                synchronized(stateLock) {
                    if (playbackGen.get() == myGen) {
                        isStarted = false
                        activeLine = null
                    }
                }
                dispatchError(MEDIA_ERROR_UNKNOWN, 0)
            }
        } finally {
            runCatching { openedStream?.close() }
            runCatching {
                line?.stop()
                line?.flush()
                line?.close()
            }
            synchronized(stateLock) {
                if (activeLine === line) {
                    activeLine = null
                }
                if (playbackThread === Thread.currentThread()) {
                    playbackThread = null
                }
            }
        }
    }

    private fun currentAudibleFrameLocked(line: SourceDataLine, meta: PreparedAudioMeta): Long {
        val playedOut = (line.longFramePosition - activeBaseLineFramePos).coerceAtLeast(0L)
        val bufferedOut = (activeWrittenOutFrames - playedOut).coerceAtLeast(0L)
        val outRate = activeLineOutRate.coerceAtLeast(8000).toDouble()
        val srcRate = meta.pcmFormat.sampleRate.toDouble()
        val bufferedSrc = (bufferedOut.toDouble() * (srcRate / outRate) * activeEffectiveSpeed.toDouble()).toLong()
        return (activeWrittenSourceFrame - bufferedSrc).coerceIn(0L, meta.totalFrames.coerceAtLeast(0L))
    }

    private fun stopActivePlaybackLocked(markReleased: Boolean) {
        val lineToClose: SourceDataLine?
        synchronized(stateLock) {
            if (markReleased) {
                isReleased = true
            }
            val meta = preparedMeta
            val curLine = activeLine
            if (isStarted && meta != null && curLine != null && !playbackCompleted) {
                currentLogicalFrame = runCatching { currentAudibleFrameLocked(curLine, meta) }
                    .getOrDefault(currentLogicalFrame)
            }
            isStarted = false
            playbackGen.incrementAndGet()
            lineToClose = activeLine
            activeLine = null
        }
        runCatching {
            lineToClose?.stop()
            lineToClose?.flush()
            lineToClose?.close()
        }
    }

    fun pause() {
        stopActivePlaybackLocked(markReleased = false)
    }

    fun stop() {
        stopActivePlaybackLocked(markReleased = false)
        synchronized(stateLock) {
            currentLogicalFrame = 0L
            playbackCompleted = false
            pendingSeekMicros = 0L
        }
    }

    fun release() {
        stopActivePlaybackLocked(markReleased = true)
        synchronized(stateLock) {
            preparedMeta = null
            sourceFile = null
            completionListener = null
            errorListener = null
            pendingSeekMicros = null
            currentLogicalFrame = 0L
            playbackCompleted = false
        }
    }

    val isPlaying: Boolean
        get() = isStarted && !playbackCompleted && !isReleased

    val duration: Int
        get() {
            val orig = originalDurationUs
            return if (orig > 0L) (orig / 1000L).toInt() else 0
        }

    val currentPosition: Int
        get() {
            val meta = preparedMeta ?: return 0
            val srcRate = meta.pcmFormat.sampleRate.toDouble().coerceAtLeast(1.0)
            val line = activeLine
            val frame = if (isStarted && line != null) {
                runCatching { currentAudibleFrameLocked(line, meta) }.getOrDefault(currentLogicalFrame)
            } else {
                currentLogicalFrame
            }
            val ms = ((frame.toDouble() / srcRate) * 1000.0).toInt()
            val dur = duration
            return if (dur > 0) ms.coerceIn(0, dur) else ms.coerceAtLeast(0)
        }

    fun setOnCompletionListener(listener: OnCompletionListener?) {
        completionListener = listener
    }

    fun setOnErrorListener(listener: OnErrorListener?) {
        errorListener = listener
    }
}

class AudioDeviceInfo(
    val productName: CharSequence?,
    val type: Int
) {
    companion object {
        const val TYPE_BUILTIN_SPEAKER = 2
        const val TYPE_WIRED_HEADSET = 3
        const val TYPE_WIRED_HEADPHONES = 4
        const val TYPE_BLUETOOTH_SCO = 7
        const val TYPE_BLUETOOTH_A2DP = 8
        const val TYPE_USB_DEVICE = 11
        const val TYPE_USB_ACCESSORY = 12
        const val TYPE_BUILTIN_MIC = 15
        const val TYPE_USB_HEADSET = 22
        const val TYPE_BLE_HEADSET = 26
    }
}

open class AudioDeviceCallback {
    open fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {}
    open fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {}
}

class AudioManager {
    companion object {
        const val GET_DEVICES_INPUTS = 1
        const val GET_DEVICES_OUTPUTS = 2
        const val ACTION_AUDIO_BECOMING_NOISY = "android.media.AUDIO_BECOMING_NOISY"
        val instance = AudioManager()
    }

    fun registerAudioDeviceCallback(callback: AudioDeviceCallback?, handler: Handler? = null) {
        if (callback != null) {
            DesktopAudioDeviceSelector.addDeviceCallback(callback)
        }
    }

    fun unregisterAudioDeviceCallback(callback: AudioDeviceCallback?) {
        if (callback != null) {
            DesktopAudioDeviceSelector.removeDeviceCallback(callback)
        }
    }

    @Volatile
    private var cachedOutputDevices: Array<AudioDeviceInfo>? = null
    @Volatile
    private var lastOutputScanAtMs: Long = 0L
    private val outputScanInFlight = AtomicBoolean(false)

    private fun scanOutputDevicesBlocking(): Array<AudioDeviceInfo> {
        val outFormats = listOf(
            JavaAudioFormat(48000f, 16, 2, true, false),
            JavaAudioFormat(44100f, 16, 2, true, false),
            JavaAudioFormat(16000f, 16, 1, true, false)
        )
        val outputs = try {
            AudioSystem.getMixerInfo().filter { info ->
                val lower = info.name.lowercase()
                // Exclude pure capture-only microphones so a USB mic never triggers false headphone detection
                val looksLikeCaptureOnly = (lower.contains("microphone") || lower.contains("麦克风") || lower.contains("line in")) &&
                    !lower.contains("headset") && !lower.contains("headphone") && !lower.contains("耳机") && !lower.contains("playback")
                if (looksLikeCaptureOnly) return@filter false
                try {
                    val mixer = AudioSystem.getMixer(info)
                    outFormats.any { fmt -> mixer.isLineSupported(DataLine.Info(SourceDataLine::class.java, fmt)) }
                } catch (_: Exception) {
                    false
                }
            }.map { info ->
                val lower = info.name.lowercase()
                val t = when {
                    lower.contains("headphone") || lower.contains("headset") || lower.contains("耳机") || lower.contains("earphone") ->
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    lower.contains("scarlett") || lower.contains("dac") || lower.contains("usb audio") || lower.contains("usb headphone") ->
                        AudioDeviceInfo.TYPE_USB_HEADSET
                    lower.contains("bluetooth") || lower.contains("airpods") ->
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    else -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                AudioDeviceInfo(info.name, t)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val resolved = if (outputs.isNotEmpty()) outputs.toTypedArray() else arrayOf(
            AudioDeviceInfo(S.desktop.bridgeDefaultSpeakerOut, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        )
        cachedOutputDevices = resolved
        lastOutputScanAtMs = System.currentTimeMillis()
        return resolved
    }

    private fun triggerOutputScanAsyncIfNeeded() {
        val now = System.currentTimeMillis()
        if (lastOutputScanAtMs > 0L && (now - lastOutputScanAtMs) < 2_000L) return
        if (!outputScanInFlight.compareAndSet(false, true)) return
        DesktopAudioDeviceSelector.deviceScanExecutor.execute {
            try {
                scanOutputDevicesBlocking()
            } catch (_: Exception) {
            } finally {
                outputScanInFlight.set(false)
            }
        }
    }

    fun getDevices(flags: Int): Array<AudioDeviceInfo> {
        if (flags == GET_DEVICES_OUTPUTS) {
            val cached = cachedOutputDevices
            triggerOutputScanAsyncIfNeeded()
            if (cached != null) {
                return cached
            }
            return arrayOf(
                AudioDeviceInfo(S.desktop.bridgeDefaultSpeakerOut, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            )
        }

        val names = DesktopAudioDeviceSelector.getCachedInputDevicesAndRefreshIfStale()
        val chosen = DesktopAudioDeviceSelector.selectedInputDevice.value ?: names.firstOrNull()
        if (chosen == null) {
            return arrayOf(AudioDeviceInfo(S.desktop.bridgeDefaultMicIn, AudioDeviceInfo.TYPE_BUILTIN_MIC))
        }
        val lower = chosen.lowercase()
        val type = when {
            lower.contains("bluetooth") || lower.contains("hands-free") || lower.contains("airpods") ->
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            lower.contains("usb") || lower.contains("scarlett") || lower.contains("shure") ||
                lower.contains("rodecaster") || lower.contains("zoom") || lower.contains("external") ->
                AudioDeviceInfo.TYPE_USB_HEADSET
            lower.contains("headset") || lower.contains("耳机") ->
                AudioDeviceInfo.TYPE_WIRED_HEADSET
            else ->
                AudioDeviceInfo.TYPE_USB_DEVICE
        }
        return arrayOf(AudioDeviceInfo(chosen, type))
    }
}

/**
 * Zero-dependency Desktop bridge for `android.media.ExifInterface` parsing JPEG APP1 (`Exif\0\0`)
 * TIFF IFD0 Tag `0x0112` (Orientation) for both file-path and `InputStream` constructors.
 */
class ExifInterface {
    private var parsedOrientation: Int = ORIENTATION_UNDEFINED

    constructor(filename: String) {
        parsedOrientation = runCatching {
            FileInputStream(filename).use { parseJpegExifOrientation(BufferedInputStream(it, 8192)) }
        }.getOrDefault(ORIENTATION_UNDEFINED)
    }

    constructor(inputStream: java.io.InputStream) {
        parsedOrientation = runCatching {
            parseJpegExifOrientation(inputStream)
        }.getOrDefault(ORIENTATION_UNDEFINED)
    }

    fun getAttributeInt(tag: String, defaultValue: Int): Int {
        if (tag == TAG_ORIENTATION && parsedOrientation != ORIENTATION_UNDEFINED) {
            return parsedOrientation
        }
        return defaultValue
    }

    companion object {
        const val TAG_ORIENTATION = "Orientation"
        const val ORIENTATION_UNDEFINED = 0
        const val ORIENTATION_NORMAL = 1
        const val ORIENTATION_FLIP_HORIZONTAL = 2
        const val ORIENTATION_ROTATE_180 = 3
        const val ORIENTATION_FLIP_VERTICAL = 4
        const val ORIENTATION_TRANSPOSE = 5
        const val ORIENTATION_ROTATE_90 = 6
        const val ORIENTATION_TRANSVERSE = 7
        const val ORIENTATION_ROTATE_270 = 8

        private fun readFully(input: java.io.InputStream, buf: ByteArray): Boolean {
            var offset = 0
            while (offset < buf.size) {
                val n = input.read(buf, offset, buf.size - offset)
                if (n <= 0) return false
                offset += n
            }
            return true
        }

        private fun skipFully(input: java.io.InputStream, count: Long): Boolean {
            var remaining = count
            val scratch = ByteArray(1024)
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                    val n = input.read(scratch, 0, toRead)
                    if (n <= 0) return false
                    remaining -= n.toLong()
                }
            }
            return true
        }

        private fun parseJpegExifOrientation(input: java.io.InputStream): Int {
            val b0 = input.read()
            val b1 = input.read()
            if (b0 != 0xFF || b1 != 0xD8) return ORIENTATION_UNDEFINED

            while (true) {
                var prefix = input.read()
                if (prefix < 0) return ORIENTATION_UNDEFINED
                while (prefix != 0xFF) {
                    prefix = input.read()
                    if (prefix < 0) return ORIENTATION_UNDEFINED
                }
                var marker = input.read()
                while (marker == 0xFF) {
                    marker = input.read()
                }
                if (marker < 0 || marker == 0xD9 || marker == 0xDA) {
                    return ORIENTATION_UNDEFINED
                }
                // Standalone markers without length
                if (marker == 0x01 || (marker in 0xD0..0xD8)) {
                    continue
                }
                val lenHi = input.read()
                val lenLo = input.read()
                if (lenHi < 0 || lenLo < 0) return ORIENTATION_UNDEFINED
                val segLen = (lenHi shl 8) or lenLo
                if (segLen < 2) return ORIENTATION_UNDEFINED
                val payloadLen = segLen - 2

                if (marker == 0xE1 && payloadLen >= 14) {
                    val payload = ByteArray(payloadLen)
                    if (!readFully(input, payload)) return ORIENTATION_UNDEFINED
                    val orient = parseApp1ExifPayload(payload)
                    if (orient != ORIENTATION_UNDEFINED) return orient
                } else {
                    if (!skipFully(input, payloadLen.toLong())) return ORIENTATION_UNDEFINED
                }
            }
        }

        private fun parseApp1ExifPayload(buf: ByteArray): Int {
            if (buf.size < 14) return ORIENTATION_UNDEFINED
            // Match "Exif  "
            if (buf[0].toInt() != 0x45 || buf[1].toInt() != 0x78 ||
                buf[2].toInt() != 0x69 || buf[3].toInt() != 0x66 ||
                buf[4].toInt() != 0x00 || buf[5].toInt() != 0x00
            ) {
                return ORIENTATION_UNDEFINED
            }

            val tiffStart = 6
            val littleEndian = when {
                buf[tiffStart].toInt() == 0x49 && buf[tiffStart + 1].toInt() == 0x49 -> true
                buf[tiffStart].toInt() == 0x4D && buf[tiffStart + 1].toInt() == 0x4D -> false
                else -> return ORIENTATION_UNDEFINED
            }

            fun u16(pos: Int): Int {
                if (pos < 0 || pos + 2 > buf.size) return -1
                val a = buf[pos].toInt() and 0xFF
                val b = buf[pos + 1].toInt() and 0xFF
                return if (littleEndian) (b shl 8) or a else (a shl 8) or b
            }

            fun u32(pos: Int): Long {
                if (pos < 0 || pos + 4 > buf.size) return -1L
                val a = (buf[pos].toInt() and 0xFF).toLong()
                val b = (buf[pos + 1].toInt() and 0xFF).toLong()
                val c = (buf[pos + 2].toInt() and 0xFF).toLong()
                val d = (buf[pos + 3].toInt() and 0xFF).toLong()
                return if (littleEndian) {
                    (d shl 24) or (c shl 16) or (b shl 8) or a
                } else {
                    (a shl 24) or (b shl 16) or (c shl 8) or d
                }
            }

            if (u16(tiffStart + 2) != 0x002A) return ORIENTATION_UNDEFINED
            val ifd0Rel = u32(tiffStart + 4)
            if (ifd0Rel < 8L || tiffStart + ifd0Rel + 2L > buf.size.toLong()) return ORIENTATION_UNDEFINED
            val ifd0Pos = tiffStart + ifd0Rel.toInt()
            val entryCount = u16(ifd0Pos)
            if (entryCount <= 0) return ORIENTATION_UNDEFINED

            for (i in 0 until entryCount) {
                val entryPos = ifd0Pos + 2 + i * 12
                if (entryPos + 12 > buf.size) break
                val tag = u16(entryPos)
                if (tag == 0x0112) {
                    val format = u16(entryPos + 2)
                    val count = u32(entryPos + 4)
                    if (count < 1L) return ORIENTATION_UNDEFINED
                    val value = when (format) {
                        1 -> buf[entryPos + 8].toInt() and 0xFF
                        3 -> u16(entryPos + 8)
                        4 -> u32(entryPos + 8).toInt()
                        else -> u16(entryPos + 8)
                    }
                    return if (value in 1..8) value else ORIENTATION_UNDEFINED
                }
            }
            return ORIENTATION_UNDEFINED
        }
    }
}

