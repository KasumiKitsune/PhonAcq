//! Non-destructive in-memory auxiliary speech denoiser backed by pure-Rust `nnnoiseless` (RNNoise, BSD-3).
//!
//! Safety invariants:
//! 1. **Memory-only API**: never accepts file paths — raw archival WAV files cannot be overwritten.
//! 2. **RNNoise scale guard**: `nnnoiseless` expects 16-bit PCM magnitude (`[-32768.0, 32767.0]`),
//!    whereas PhonAcq/tg-core use normalized `[-1.0, 1.0]`. All entrypoints multiply by `32768.0`
//!    on input and divide by `32768.0` on output internally.
//! 3. **Offline warm-up**: prepends 2 silent frames (960 samples = 20 ms @ 48 kHz) before processing
//!    and trims them off afterwards so frame-0 attenuation does not clip speech onset.
//! 4. **Zero extra crate dependencies for resampling**: uses a lightweight 12-zero-crossing
//!    Blackman-windowed Sinc resampler for 44.1/22.05/16 kHz <-> 48 kHz conversion.

use nnnoiseless::{DenoiseState, FRAME_SIZE};
use std::collections::HashMap;
use std::f64::consts::PI;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

type StreamEntry = Arc<Mutex<Box<DenoiseState<'static>>>>;

static NEXT_STREAM_HANDLE: AtomicI64 = AtomicI64::new(1);
static STREAM_REGISTRY: OnceLock<Mutex<HashMap<i64, StreamEntry>>> = OnceLock::new();

fn stream_registry() -> &'static Mutex<HashMap<i64, StreamEntry>> {
    STREAM_REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

pub const DENOISE_SAMPLE_RATE: u32 = 48_000;
pub const DENOISE_FRAME_SIZE: usize = FRAME_SIZE; // 480 samples = 10.0 ms @ 48 kHz
const RNNOISE_SCALE: f32 = 32_768.0;
const INV_RNNOISE_SCALE: f32 = 1.0 / 32_768.0;
const WARMUP_FRAMES: usize = 2; // 20 ms @ 48 kHz

const SINC_ZC: usize = 12; // 12-tap half-width Blackman-Sinc (within 8..12 spec, -58 dB stopband)
const SINC_LUT_PER_ZC: usize = 256;
const SINC_LUT_LEN: usize = SINC_ZC * SINC_LUT_PER_ZC;

fn build_windowed_sinc_lut() -> Vec<f32> {
    let mut lut = vec![0.0f32; SINC_LUT_LEN + 2];
    let n_zc = SINC_ZC as f64;
    for i in 0..=SINC_LUT_LEN {
        let r = (i as f64) / (SINC_LUT_LEN as f64);
        let u = n_zc * r;
        let sinc = if u < 1e-12 {
            1.0
        } else {
            let pu = PI * u;
            pu.sin() / pu
        };
        // Exact Blackman window (half-symmetric on r in [0, 1]): -58 dB sidelobe suppression
        let win = 0.42 + 0.50 * (PI * r).cos() + 0.08 * (2.0 * PI * r).cos();
        lut[i] = (sinc * win) as f32;
    }
    lut[SINC_LUT_LEN + 1] = 0.0;
    lut
}

fn windowed_sinc_lut() -> &'static [f32] {
    static LUT: OnceLock<Vec<f32>> = OnceLock::new();
    LUT.get_or_init(build_windowed_sinc_lut)
}

/// Band-limited Blackman-windowed Sinc resampler from `src_sr` to `dst_sr`, producing `out_len` samples.
pub fn resample_windowed_sinc(samples: &[f32], src_sr: u32, dst_sr: u32, out_len: usize) -> Vec<f32> {
    if samples.is_empty() || out_len == 0 || src_sr == 0 || dst_sr == 0 {
        return Vec::new();
    }
    if src_sr == dst_sr && samples.len() == out_len {
        return samples
            .iter()
            .map(|&s| if s.is_finite() { s } else { 0.0 })
            .collect();
    }

    let n_in = samples.len();
    let fs_in = src_sr as f64;
    let fs_out = dst_sr as f64;
    let fc = (0.42 * fs_in).min(0.45 * fs_out);
    let two_fc_norm = (2.0 * fc / fs_in).clamp(1e-4, 1.0);
    let half_r = (SINC_ZC as f64) / two_fc_norm;
    let half_r_ceil = half_r.ceil() as isize;
    let inv_half_r_lut = (SINC_LUT_LEN as f64) / half_r;
    let step_in = fs_in / fs_out;

    let lut = windowed_sinc_lut();
    let mut out = vec![0.0f32; out_len];

    for (i, slot) in out.iter_mut().enumerate() {
        let src_pos = (i as f64) * step_in;
        let center = src_pos.floor() as isize;
        let start = (center - half_r_ceil).max(0);
        let end = (center + half_r_ceil).min((n_in as isize) - 1);

        let mut acc = 0.0f64;
        let mut w_sum = 0.0f64;
        for idx in start..=end {
            let s = samples[idx as usize];
            if !s.is_finite() {
                continue;
            }
            let dist = (src_pos - (idx as f64)).abs();
            if dist >= half_r {
                continue;
            }
            let lut_pos = dist * inv_half_r_lut;
            let li = lut_pos as usize;
            let frac = lut_pos - (li as f64);
            let w = (lut[li] as f64) * (1.0 - frac) + (lut[li + 1] as f64) * frac;
            acc += (s as f64) * w;
            w_sum += w;
        }
        *slot = if w_sum.abs() > 1e-9 {
            (acc / w_sum) as f32
        } else {
            0.0
        };
    }

    out
}

/// Offline in-memory auxiliary denoise for normalized `[-1.0, 1.0]` mono PCM at arbitrary sample rate.
///
/// Internally resamples to 48 kHz (when needed), prepends 2 silent warm-up frames (20 ms),
/// scales by `32768.0`, runs `nnnoiseless::DenoiseState`, rescales by `1/32768.0`, trims
/// warm-up/padding, and resamples back to the exact original length and sample rate.
pub fn denoise_aux_pcm(samples: &[f32], sample_rate: u32) -> Option<Vec<f32>> {
    if samples.is_empty() || !(4_000..=192_000).contains(&sample_rate) {
        return None;
    }

    let orig_len = samples.len();
    let pcm_48k: Vec<f32> = if sample_rate == DENOISE_SAMPLE_RATE {
        samples
            .iter()
            .map(|&s| if s.is_finite() { s.clamp(-1.0, 1.0) } else { 0.0 })
            .collect()
    } else {
        let len_48k = ((orig_len as f64) * (DENOISE_SAMPLE_RATE as f64) / (sample_rate as f64))
            .round()
            .max(1.0) as usize;
        let mut r = resample_windowed_sinc(samples, sample_rate, DENOISE_SAMPLE_RATE, len_48k);
        for s in &mut r {
            *s = if s.is_finite() { s.clamp(-1.0, 1.0) } else { 0.0 };
        }
        r
    };

    let n48 = pcm_48k.len();
    let warmup_samples = WARMUP_FRAMES * DENOISE_FRAME_SIZE;
    // RNNoise has a 1-frame (480-sample / 10 ms) overlap-add synthesis delay; append 1 flush
    // frame so trimming `[warmup + FRAME_SIZE .. warmup + FRAME_SIZE + n48]` stays time-aligned
    // with the input signal (zero 10 ms lag relative to RawFieldPcm).
    let total_raw = warmup_samples + n48 + DENOISE_FRAME_SIZE;
    let num_frames = total_raw.div_ceil(DENOISE_FRAME_SIZE);
    let padded_len = num_frames * DENOISE_FRAME_SIZE;

    let mut state = DenoiseState::new();
    let mut in_frame = [0.0f32; DENOISE_FRAME_SIZE];
    let mut out_frame = [0.0f32; DENOISE_FRAME_SIZE];
    let mut denoised_padded = vec![0.0f32; padded_len];

    for f in 0..num_frames {
        let base = f * DENOISE_FRAME_SIZE;
        for i in 0..DENOISE_FRAME_SIZE {
            let pos = base + i;
            let sample = if pos >= warmup_samples && pos < warmup_samples + n48 {
                pcm_48k[pos - warmup_samples]
            } else {
                0.0
            };
            in_frame[i] = sample * RNNOISE_SCALE;
        }
        let _vad_prob = state.process_frame(&mut out_frame, &in_frame);
        let dst = &mut denoised_padded[base..base + DENOISE_FRAME_SIZE];
        for i in 0..DENOISE_FRAME_SIZE {
            let v = out_frame[i] * INV_RNNOISE_SCALE;
            dst[i] = if v.is_finite() { v.clamp(-1.0, 1.0) } else { 0.0 };
        }
    }

    drop(pcm_48k);

    let aligned_start = warmup_samples + DENOISE_FRAME_SIZE;
    if sample_rate == DENOISE_SAMPLE_RATE {
        denoised_padded.copy_within(aligned_start..aligned_start + n48, 0);
        denoised_padded.truncate(n48);
        Some(denoised_padded)
    } else {
        let trimmed_48k = &denoised_padded[aligned_start..aligned_start + n48];
        let mut back = resample_windowed_sinc(trimmed_48k, DENOISE_SAMPLE_RATE, sample_rate, orig_len);
        for s in &mut back {
            *s = if s.is_finite() { s.clamp(-1.0, 1.0) } else { 0.0 };
        }
        Some(back)
    }
}

/// Allocate an opaque persistent 48 kHz streaming `DenoiseState` handle (`jlong`).
///
/// Returns a monotonically increasing positive integer ID (`1, 2, 3, ...`) backed by an
/// internal safe registry rather than a raw heap pointer (avoiding Android 11+ ARM64 Scudo
/// TBI tagged-pointer sign-bit truncation, cross-thread `&mut` aliasing UB, and UAF).
/// Must be freed via [`destroy_stream_48k`].
pub fn create_stream_48k() -> i64 {
    let id = NEXT_STREAM_HANDLE.fetch_add(1, Ordering::Relaxed);
    if id <= 0 {
        return 0;
    }
    let entry: StreamEntry = Arc::new(Mutex::new(DenoiseState::new()));
    let mut map = stream_registry().lock().unwrap_or_else(|e| e.into_inner());
    map.insert(id, entry);
    id
}

/// Process a single 480-sample (10 ms @ 48 kHz) normalized `[-1.0, 1.0]` frame into `out480`
/// on an active stream. Returns `false` if `handle <= 0`, unknown/destroyed, or `frame480.len() != 480`.
pub fn process_stream_frame_48k_into(
    handle: i64,
    frame480: &[f32],
    out480: &mut [f32; DENOISE_FRAME_SIZE],
) -> bool {
    if handle <= 0 || frame480.len() != DENOISE_FRAME_SIZE {
        return false;
    }
    let entry = {
        let map = stream_registry().lock().unwrap_or_else(|e| e.into_inner());
        match map.get(&handle) {
            Some(e) => Arc::clone(e),
            None => return false,
        }
    };

    let mut in_frame = [0.0f32; DENOISE_FRAME_SIZE];
    for (dst, &s) in in_frame.iter_mut().zip(frame480.iter()) {
        *dst = if s.is_finite() {
            s.clamp(-1.0, 1.0) * RNNOISE_SCALE
        } else {
            0.0
        };
    }
    let mut raw_out = [0.0f32; DENOISE_FRAME_SIZE];
    {
        let mut guard = entry.lock().unwrap_or_else(|e| e.into_inner());
        let _vad_prob = guard.process_frame(&mut raw_out, &in_frame);
    }

    for (dst, &y) in out480.iter_mut().zip(raw_out.iter()) {
        let v = y * INV_RNNOISE_SCALE;
        *dst = if v.is_finite() { v.clamp(-1.0, 1.0) } else { 0.0 };
    }
    true
}

/// Process a single 480-sample (10 ms @ 48 kHz) normalized `[-1.0, 1.0]` frame on an active stream.
/// Returns `None` if `handle <= 0`, unknown/destroyed, or `frame480.len() != 480`.
pub fn process_stream_frame_48k(handle: i64, frame480: &[f32]) -> Option<Vec<f32>> {
    let mut out480 = [0.0f32; DENOISE_FRAME_SIZE];
    if process_stream_frame_48k_into(handle, frame480, &mut out480) {
        Some(out480.to_vec())
    } else {
        None
    }
}

/// Destroy a streaming `DenoiseState` handle created by [`create_stream_48k`].
/// Safe no-op on `handle <= 0`, unknown handles, or repeated destruction.
/// Any in-flight [`process_stream_frame_48k_into`] call safely finishes via `Arc` before drop.
pub fn destroy_stream_48k(handle: i64) {
    if handle <= 0 {
        return;
    }
    let removed = {
        let mut map = stream_registry().lock().unwrap_or_else(|e| e.into_inner());
        map.remove(&handle)
    };
    drop(removed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::TAU;

    fn make_noisy_speech_like(sample_rate: u32, duration_sec: f64) -> (Vec<f32>, Vec<f32>) {
        let n = (sample_rate as f64 * duration_sec).round() as usize;
        let mut clean = vec![0.0f32; n];
        let mut noisy = vec![0.0f32; n];
        let mut state: u32 = 0xCAFE_BABE;
        let speech_lo = (0.35 * sample_rate as f64) as usize;
        let speech_hi = (0.85 * sample_rate as f64) as usize;

        // Formant-weighted vowel-like harmonic spectrum + sample-rate-invariant 1.5 kHz ambient noise
        let mut lp_noise = 0.0f64;
        let alpha = 1.0 - (-TAU * 1500.0 / (sample_rate as f64)).exp();
        let noise_gain = 0.042 / alpha.sqrt();
        for i in 0..n {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            let u1 = (state as f64 / 4294967296.0) * 2.0 - 1.0;
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            let u2 = (state as f64 / 4294967296.0) * 2.0 - 1.0;
            let white = noise_gain * (u1 + u2);
            lp_noise = (1.0 - alpha) * lp_noise + alpha * white;
            let noise = lp_noise;

            let sig = if i >= speech_lo && i < speech_hi {
                let t = (i as f64) / (sample_rate as f64);
                let env = ((i - speech_lo) as f64 / (0.03 * sample_rate as f64))
                    .min(1.0)
                    .min(((speech_hi - i) as f64) / (0.03 * sample_rate as f64));
                let f0 = 140.0 + 18.0 * (TAU * 2.5 * t).sin();
                let mut acc = 0.0f64;
                for h in 1..=18 {
                    let freq = f0 * (h as f64);
                    // Broad vowel-like formant envelope around F1=650 Hz, F2=1450 Hz, F3=2600 Hz
                    let g1 = (-((freq - 650.0) / 260.0).powi(2)).exp();
                    let g2 = 0.65 * (-((freq - 1450.0) / 360.0).powi(2)).exp();
                    let g3 = 0.35 * (-((freq - 2600.0) / 480.0).powi(2)).exp();
                    let amp = (0.18 + g1 + g2 + g3) / ((h as f64).powf(0.7));
                    acc += amp * (TAU * freq * t).sin();
                }
                env * 0.14 * acc
            } else {
                0.0
            };
            clean[i] = sig as f32;
            noisy[i] = (sig + noise).clamp(-1.0, 1.0) as f32;
        }
        (clean, noisy)
    }

    fn rms(slice: &[f32]) -> f64 {
        if slice.is_empty() {
            return 0.0;
        }
        let sum: f64 = slice.iter().map(|&x| (x as f64) * (x as f64)).sum();
        (sum / (slice.len() as f64)).sqrt()
    }

    fn snr_db(samples: &[f32], sample_rate: u32) -> f64 {
        // Measure steady-state noise after initial 120 ms RNNoise adaptation window
        let noise_seg =
            &samples[(0.12 * sample_rate as f64) as usize..(0.32 * sample_rate as f64) as usize];
        let speech_seg =
            &samples[(0.42 * sample_rate as f64) as usize..(0.78 * sample_rate as f64) as usize];
        let n_rms = rms(noise_seg).max(1e-9);
        let s_rms = rms(speech_seg).max(1e-9);
        20.0 * (s_rms / n_rms).log10()
    }

    #[test]
    fn denoise_48k_improves_snr_and_preserves_amplitude() {
        let (clean, noisy) = make_noisy_speech_like(48_000, 1.1);
        let snr_in = snr_db(&noisy, 48_000);
        let out = denoise_aux_pcm(&noisy, 48_000).expect("denoise 48k");
        assert_eq!(out.len(), noisy.len());
        assert!(out.iter().all(|x| x.is_finite()));

        // Speech segment must retain real amplitude (catches [-1, 1] RNNoise scaling bug!)
        let clean_rms = rms(&clean[20_160..37_440]);
        let speech_rms = rms(&out[20_160..37_440]);
        assert!(
            speech_rms > clean_rms * 0.50,
            "speech RMS collapsed to {speech_rms:.5} vs clean {clean_rms:.5} (check RNNoise 32768 scaling!)"
        );

        let snr_out = snr_db(&out, 48_000);
        assert!(
            snr_out > snr_in + 4.0,
            "expected >= +4 dB SNR gain at 48kHz, got in={snr_in:.2} dB -> out={snr_out:.2} dB"
        );
    }

    #[test]
    fn denoise_44100_and_16000_resample_cleanly_and_improve_snr() {
        for sr in [44_100u32, 16_000u32] {
            let (clean, noisy) = make_noisy_speech_like(sr, 1.1);
            let snr_in = snr_db(&noisy, sr);
            let out = denoise_aux_pcm(&noisy, sr).expect("denoise resampled");
            assert_eq!(out.len(), noisy.len());
            assert!(out.iter().all(|x| x.is_finite()));

            let lo = (0.42 * sr as f64) as usize;
            let hi = (0.78 * sr as f64) as usize;
            let clean_rms = rms(&clean[lo..hi]);
            let speech_rms = rms(&out[lo..hi]);
            assert!(
                speech_rms > clean_rms * 0.50,
                "{sr} Hz speech RMS too low: {speech_rms:.5} vs clean {clean_rms:.5}"
            );

            let snr_out = snr_db(&out, sr);
            assert!(
                snr_out > snr_in + 4.0,
                "expected >= +4 dB SNR gain at {sr} Hz, got in={snr_in:.2} dB -> out={snr_out:.2} dB"
            );
        }
    }

    #[test]
    fn streaming_handle_lifecycle_and_guards() {
        // Invalid handles & bad lengths must safely return None / no-op
        assert!(process_stream_frame_48k(0, &[0.0f32; DENOISE_FRAME_SIZE]).is_none());
        assert!(process_stream_frame_48k(-1, &[0.0f32; DENOISE_FRAME_SIZE]).is_none());
        destroy_stream_48k(0);
        destroy_stream_48k(-42);

        let handle = create_stream_48k();
        assert!(handle > 0);
        assert!(process_stream_frame_48k(handle, &[0.0f32; 160]).is_none());

        let (clean, noisy) = make_noisy_speech_like(48_000, 1.0);
        let mut streamed = Vec::with_capacity(noisy.len());
        for chunk in noisy.chunks_exact(DENOISE_FRAME_SIZE) {
            let out = process_stream_frame_48k(handle, chunk).expect("stream frame");
            assert_eq!(out.len(), DENOISE_FRAME_SIZE);
            streamed.extend_from_slice(&out);
        }
        destroy_stream_48k(handle);

        let clean_rms = rms(&clean[20_160..37_440]);
        let speech_rms = rms(&streamed[20_160..37_440]);
        assert!(
            speech_rms > clean_rms * 0.50,
            "stream speech RMS collapsed: {speech_rms:.5} vs clean {clean_rms:.5}"
        );
        let snr_in = snr_db(&noisy, 48_000);
        let snr_out = snr_db(&streamed, 48_000);
        assert!(
            snr_out > snr_in + 4.0,
            "streaming SNR gain insufficient: in={snr_in:.2} -> out={snr_out:.2}"
        );
    }

    #[test]
    fn streaming_handle_registry_monotonic_double_destroy_invalid_and_concurrent_safety() {
        use std::sync::Barrier;
        use std::thread;

        // 1. Monotonic positive integer handles (never raw heap pointers / negative TBI addresses)
        let h1 = create_stream_48k();
        let h2 = create_stream_48k();
        let h3 = create_stream_48k();
        assert!(h1 > 0 && h2 > h1 && h3 > h2, "expected strictly increasing positive handles: {h1}, {h2}, {h3}");
        assert!(h3 < 1_000_000, "handle should be a small monotonic registry ID, got {h3}");

        // 2. Invalid / unregistered handles are cleanly rejected without panicking
        let frame = [0.125f32; DENOISE_FRAME_SIZE];
        let mut out = [0.0f32; DENOISE_FRAME_SIZE];
        for bad in [0i64, -1, i64::MIN, 999_999_999] {
            assert!(!process_stream_frame_48k_into(bad, &frame, &mut out));
            assert!(process_stream_frame_48k(bad, &frame).is_none());
            destroy_stream_48k(bad);
        }

        // 3. Valid process + double-destroy safety + post-destroy rejection
        assert!(process_stream_frame_48k_into(h1, &frame, &mut out));
        assert!(out.iter().all(|v| v.is_finite()));
        destroy_stream_48k(h1);
        destroy_stream_48k(h1); // double-destroy must be a safe no-op
        assert!(!process_stream_frame_48k_into(h1, &frame, &mut out));
        assert!(process_stream_frame_48k(h1, &frame).is_none());

        destroy_stream_48k(h2);
        destroy_stream_48k(h3);

        // 4. Multi-thread concurrent process + destroy stress test (zero UAF / &mut aliasing UB / panic)
        let rounds = 40usize;
        let current_handle = Arc::new(AtomicI64::new(0));
        let barrier = Arc::new(Barrier::new(3));

        let mut workers = Vec::with_capacity(2);
        for worker_idx in 0..2 {
            let h_ref = Arc::clone(&current_handle);
            let b_ref = Arc::clone(&barrier);
            workers.push(thread::spawn(move || {
                let in_buf = [if worker_idx == 0 { 0.05f32 } else { -0.05f32 }; DENOISE_FRAME_SIZE];
                let mut out_buf = [0.0f32; DENOISE_FRAME_SIZE];
                for _ in 0..rounds {
                    b_ref.wait();
                    let h = h_ref.load(Ordering::Acquire);
                    for _ in 0..8 {
                        if process_stream_frame_48k_into(h, &in_buf, &mut out_buf) {
                            assert!(out_buf.iter().all(|v| v.is_finite()));
                        }
                    }
                    b_ref.wait();
                }
            }));
        }

        let mut destroyed_ids = Vec::with_capacity(rounds);
        for r in 0..rounds {
            let h = create_stream_48k();
            assert!(h > 0);
            destroyed_ids.push(h);
            current_handle.store(h, Ordering::Release);
            barrier.wait();
            if r % 2 == 0 {
                let mut out_buf = [0.0f32; DENOISE_FRAME_SIZE];
                let _ = process_stream_frame_48k_into(h, &frame, &mut out_buf);
            }
            // Destroy while worker threads are actively calling process_stream_frame_48k_into
            destroy_stream_48k(h);
            destroy_stream_48k(h);
            barrier.wait();
        }

        for w in workers {
            w.join().expect("concurrent process/destroy worker must not panic");
        }
        for h in destroyed_ids {
            assert!(!process_stream_frame_48k_into(h, &frame, &mut out));
        }
    }
}
