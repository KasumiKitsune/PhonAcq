package com.example.audio

/**
 * Non-destructive in-memory auxiliary denoiser for severe field-noise F0 recovery.
 *
 * Zero-destruction archive invariants:
 * - Strictly converts in-memory [RawFieldPcm] to an in-memory [AuxDenoisedPcm] copy.
 * - NEVER performs disk I/O, NEVER overwrites or modifies original lossless archive WAV files,
 *   and NEVER mutates the caller's [RawFieldPcm.samples] array in place.
 * - [AuxDenoisedPcm] cannot be implicitly converted to [RawFieldPcm], physically isolating
 *   formant trajectories (F1-F3), wideband spectrograms, Jitter/Shimmer, and creaky-voice
 *   detection from spectral-masking or pitch-comb-filter distortion.
 */
object AuxiliaryDenoiser {

    const val DEFAULT_ENGINE_TAG = "rnnoise-0.5.2"

    /**
     * Optional JVM unit-test hook to supply a deterministic in-memory denoiser when native
     * `tg_jni` is absent. Production builds leave this `null`.
     */
    @Volatile
    internal var testBackendOverride: ((samples: FloatArray, sampleRate: Int) -> FloatArray?)? = null

    fun isAvailable(): Boolean {
        if (testBackendOverride != null) return true
        return runCatching { AcousticAlignPlatformBridge.hasDenoiser() }.getOrDefault(false)
    }

    /**
     * Creates an in-memory [AuxDenoisedPcm] copy of [raw] using native `nnnoiseless` (or
     * returns `null` when unavailable, disabled, or failed).
     */
    fun createInMemoryOrNull(
        raw: RawFieldPcm,
        sampleRate: Int,
        snrDb: Float
    ): AuxDenoisedPcm? {
        val src = raw.samples
        if (src.isEmpty() || sampleRate < 4000) return null

        val override = testBackendOverride
        val denoised = if (override != null) {
            runCatching { override.invoke(src.copyOf(), sampleRate) }.getOrNull()
        } else {
            if (!runCatching { AcousticAlignPlatformBridge.hasDenoiser() }.getOrDefault(false)) {
                return null
            }
            runCatching { AcousticAlignPlatformBridge.denoiseAuxPcm(src, sampleRate) }.getOrNull()
        } ?: return null

        if (denoised.isEmpty()) return null
        val safeCopy = if (denoised === src) denoised.copyOf() else denoised
        for (i in safeCopy.indices) {
            if (!safeCopy[i].isFinite()) return null
        }

        return AuxDenoisedPcm(
            samples = safeCopy,
            sourceSnrDb = snrDb,
            engineTag = DEFAULT_ENGINE_TAG
        )
    }
}
