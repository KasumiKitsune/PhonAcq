use crate::denoise;
use crate::wav::{read_wav_metadata, read_wav_mono_all, read_wav_mono_window, WavMetadata};
use serde::{Deserialize, Serialize};
use std::path::Path;
use std::sync::{Arc, OnceLock};
use tg_core::acoustic_split::{AcousticClass, AcousticSplitInput, SplitGranularity};
use tg_core::nn::hybrid::decode_vad_segments_from_track_no_zc;
use tg_core::nn::{
    active_models_info, active_seg2_net, active_vad2_net, align_split_with_profile_seg_v2,
    builtin_swift_f0_net, decode_vad_segments_from_track, detect_speech_segments_vad_v2,
    extract_seg_v2_acoustic_profile, extract_vad_posteriors_v2_window_with_model,
    extract_vad_posteriors_v2_with_model, prescan_global_energy_profile,
    snap_boundary_to_acoustic_edge_seg_v2, GlobalEnergyProfile, SegNetV2, SwiftF0Net, VadNetV2,
    VadParams, VadPosteriorTrack, VadSegment, BUILTIN_SEG2_BYTES, BUILTIN_SWIFTF0_BYTES,
    BUILTIN_VAD2_BYTES,
};

const SEG_CONTEXT_PAD_SEC: f64 = 0.70;

const B64_TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn base64_encode(input: &[u8]) -> String {
    if input.is_empty() {
        return String::new();
    }
    let out_len = input.len().div_ceil(3) * 4;
    let mut out = Vec::with_capacity(out_len);
    let mut i = 0usize;
    while i + 3 <= input.len() {
        let n = ((input[i] as u32) << 16) | ((input[i + 1] as u32) << 8) | (input[i + 2] as u32);
        out.push(B64_TABLE[((n >> 18) & 0x3F) as usize]);
        out.push(B64_TABLE[((n >> 12) & 0x3F) as usize]);
        out.push(B64_TABLE[((n >> 6) & 0x3F) as usize]);
        out.push(B64_TABLE[(n & 0x3F) as usize]);
        i += 3;
    }
    let rem = input.len() - i;
    if rem == 1 {
        let n = (input[i] as u32) << 16;
        out.push(B64_TABLE[((n >> 18) & 0x3F) as usize]);
        out.push(B64_TABLE[((n >> 12) & 0x3F) as usize]);
        out.push(b'=');
        out.push(b'=');
    } else if rem == 2 {
        let n = ((input[i] as u32) << 16) | ((input[i + 1] as u32) << 8);
        out.push(B64_TABLE[((n >> 18) & 0x3F) as usize]);
        out.push(B64_TABLE[((n >> 12) & 0x3F) as usize]);
        out.push(B64_TABLE[((n >> 6) & 0x3F) as usize]);
        out.push(b'=');
    }
    // SAFETY: B64_TABLE and '=' are strictly ASCII.
    unsafe { String::from_utf8_unchecked(out) }
}

static SWIFT_F0_SINGLETON: OnceLock<&'static SwiftF0Net> = OnceLock::new();

#[inline]
fn vad2_active() -> Arc<VadNetV2> {
    active_vad2_net()
}

#[inline]
fn seg2_active() -> Arc<SegNetV2> {
    active_seg2_net()
}

#[inline]
fn swift_f0_singleton() -> &'static SwiftF0Net {
    *SWIFT_F0_SINGLETON.get_or_init(builtin_swift_f0_net)
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ErrorResponse {
    ok: bool,
    error: String,
}

pub fn error_json(msg: impl Into<String>) -> String {
    let resp = ErrorResponse {
        ok: false,
        error: msg.into(),
    };
    serde_json::to_string(&resp)
        .unwrap_or_else(|_| r#"{"ok":false,"error":"serialization_failed"}"#.to_string())
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct VersionResponse {
    ok: bool,
    crate_name: &'static str,
    version: &'static str,
    tg_core_version: String,
    vad_model_tag: String,
    seg_model_tag: String,
    swift_f0_model_tag: String,
    has_swift_f0: bool,
    has_denoiser: bool,
    denoiser_tag: &'static str,
}

pub fn version_json() -> String {
    let info = tg_core::engine_info("jni");
    let models = active_models_info();
    let sf0_tag = swift_f0_singleton().header.model_tag.clone();
    let resp = VersionResponse {
        ok: true,
        crate_name: "tg-jni",
        version: env!("CARGO_PKG_VERSION"),
        tg_core_version: info.version,
        vad_model_tag: models.vad_tag,
        seg_model_tag: models.seg_tag,
        swift_f0_model_tag: sf0_tag,
        has_swift_f0: true,
        has_denoiser: true,
        denoiser_tag: "rnnoise-0.5.2",
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ModelsInfoResponse {
    ok: bool,
    seg_id: String,
    seg_tag: String,
    vad_id: String,
    vad_tag: String,
    vad_bytes: usize,
    seg_bytes: usize,
    swift_f0_tag: String,
    swift_f0_bytes: usize,
    has_swift_f0: bool,
    has_denoiser: bool,
    denoiser_tag: &'static str,
}

pub fn models_info_json() -> String {
    let _ = vad2_active();
    let _ = seg2_active();
    let sf0 = swift_f0_singleton();
    let models = active_models_info();
    let resp = ModelsInfoResponse {
        ok: true,
        seg_id: models.seg_id,
        seg_tag: models.seg_tag,
        vad_id: models.vad_id,
        vad_tag: models.vad_tag,
        vad_bytes: BUILTIN_VAD2_BYTES.len(),
        seg_bytes: BUILTIN_SEG2_BYTES.len(),
        swift_f0_tag: sf0.header.model_tag.clone(),
        swift_f0_bytes: BUILTIN_SWIFTF0_BYTES.len(),
        has_swift_f0: true,
        has_denoiser: true,
        denoiser_tag: "rnnoise-0.5.2",
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct VadOptionsRequest {
    min_speech_sec: Option<f64>,
    min_silence_sec: Option<f64>,
    pad_sec: Option<f64>,
    snap_zero_crossing: Option<bool>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct VadSegmentDto {
    start_sec: f64,
    end_sec: f64,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct VadResponse {
    ok: bool,
    segments: Vec<VadSegmentDto>,
    duration_sec: f64,
    used_neural: bool,
    model_tag: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct VadPosteriorsResponse {
    ok: bool,
    hop_ms: u32,
    num_frames: usize,
    duration_sec: f64,
    p_vad_b64: String,
    p_obstruent_b64: String,
    p_stop_cl_b64: String,
    raw_segments: Vec<VadSegmentDto>,
    segments: Vec<VadSegmentDto>,
    global_noise_floor_db: f64,
    model_tag: String,
}

fn parse_vad_params(options_json: &str) -> Result<VadParams, String> {
    let trimmed = options_json.trim();
    let req: VadOptionsRequest = if trimmed.is_empty() {
        VadOptionsRequest::default()
    } else {
        serde_json::from_str(trimmed).map_err(|e| format!("Invalid VAD options JSON: {e}"))?
    };

    let mut params = VadParams::default();
    if let Some(min_sp) = req.min_speech_sec {
        if min_sp.is_finite() && min_sp > 0.0 {
            params.min_speech_ms = (min_sp * 1000.0).clamp(10.0, 5000.0);
        }
    }
    if let Some(min_sil) = req.min_silence_sec {
        if min_sil.is_finite() && min_sil > 0.0 {
            let ms = (min_sil * 1000.0).clamp(20.0, 5000.0);
            params.merge_gap_ms = ms;
            params.split_gap_ms = ms;
        }
    }
    if let Some(pad) = req.pad_sec {
        if pad.is_finite() && pad >= 0.0 {
            params.pad_ms = (pad * 1000.0).clamp(0.0, 500.0);
        }
    }
    if let Some(snap_zc) = req.snap_zero_crossing {
        params.snap_zero_crossing = snap_zc;
    }
    Ok(params)
}

pub fn detect_speech_vad_v2_from_pcm_json(
    samples: &[f32],
    sample_rate: u32,
    options_json: &str,
) -> String {
    if samples.is_empty() || sample_rate < 4000 {
        return error_json(format!(
            "Invalid PCM input for VAD (len={}, sampleRate={sample_rate})",
            samples.len()
        ));
    }
    let params = match parse_vad_params(options_json) {
        Ok(p) => p,
        Err(e) => return error_json(e),
    };

    let model = vad2_active();
    let duration_sec = (samples.len() as f64) / (sample_rate as f64);
    let raw_segs = detect_speech_segments_vad_v2(samples, sample_rate, &params, model.as_ref());
    let segments: Vec<VadSegmentDto> = raw_segs
        .into_iter()
        .filter(|s| s.start.is_finite() && s.end.is_finite() && s.end > s.start)
        .map(|s| VadSegmentDto {
            start_sec: s.start.clamp(0.0, duration_sec),
            end_sec: s.end.clamp(0.0, duration_sec),
        })
        .collect();

    let resp = VadResponse {
        ok: true,
        segments,
        duration_sec,
        used_neural: true,
        model_tag: model.header.model_tag.clone(),
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

const STREAMING_VAD_DIRECT_MAX_SEC: f64 = 36.0;
const STREAMING_VAD_CHUNK_SEC: f64 = 30.0;
const STREAMING_VAD_OVERLAP_SEC: f64 = 2.0;

fn percentile_sorted_f64(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return -100.0;
    }
    let n = sorted.len();
    if n == 1 {
        return sorted[0];
    }
    let pos = p.clamp(0.0, 1.0) * ((n - 1) as f64);
    let lo = pos.floor() as usize;
    let hi = pos.ceil() as usize;
    let frac = pos - (lo as f64);
    sorted[lo] * (1.0 - frac) + sorted[hi] * frac
}

fn prescan_wav_global_energy_profile(
    path: &Path,
    sample_rate: u32,
    duration_sec: f64,
) -> Result<GlobalEnergyProfile, String> {
    if sample_rate == 0 || !duration_sec.is_finite() || duration_sec <= 0.0 {
        return Ok(GlobalEnergyProfile {
            noise_floor_db: -100.0,
            peak_ref_db: -55.0,
            dynamic_range_db: 0.0,
        });
    }
    let fs = sample_rate as f64;
    let win = ((0.020 * fs).round() as usize).max(16);
    let hop = ((0.050 * fs).round() as usize).max(8);
    let stride = (sample_rate / 16_000).max(1) as usize;

    let mut frame_db: Vec<f64> = Vec::new();
    let mut t_start = 0.0f64;
    while t_start < duration_sec - 1e-6 {
        let t_end = (t_start + STREAMING_VAD_CHUNK_SEC).min(duration_sec);
        let chunk = read_wav_mono_window(path, t_start, t_end)?;
        let samples = &chunk.samples;
        if samples.len() >= win {
            let n_frames = (samples.len() - win) / hop + 1;
            frame_db.reserve(n_frames);
            for f in 0..n_frames {
                let base = f * hop;
                let end = base + win;
                let mut sum = 0.0f64;
                let mut sum_sq = 0.0f64;
                let mut cnt = 0usize;
                let mut idx = base;
                while idx < end {
                    let s = samples[idx];
                    if s.is_finite() {
                        let v = s as f64;
                        sum += v;
                        sum_sq += v * v;
                        cnt += 1;
                    }
                    idx += stride;
                }
                let var = if cnt > 0 {
                    let inv = 1.0 / (cnt as f64);
                    let mean = sum * inv;
                    (sum_sq * inv - mean * mean).max(0.0)
                } else {
                    0.0
                };
                frame_db.push(10.0 * (var + 1e-10).log10());
            }
        }
        t_start = t_end;
    }

    if frame_db.is_empty() {
        return Ok(GlobalEnergyProfile {
            noise_floor_db: -100.0,
            peak_ref_db: -55.0,
            dynamic_range_db: 0.0,
        });
    }
    frame_db.sort_by(|a, b| a.total_cmp(b));
    let noise_floor_db = percentile_sorted_f64(&frame_db, 0.10).clamp(-100.0, 0.0);
    let peak_ref_db = percentile_sorted_f64(&frame_db, 0.95).clamp(-55.0, 0.0);
    let dynamic_range_db = (peak_ref_db - noise_floor_db).max(0.0);
    Ok(GlobalEnergyProfile {
        noise_floor_db,
        peak_ref_db,
        dynamic_range_db,
    })
}

fn extract_vad_posteriors_v2_streaming_wav(
    path: &Path,
    meta: WavMetadata,
    model: &VadNetV2,
) -> Result<(VadPosteriorTrack, GlobalEnergyProfile), String> {
    let duration_sec = meta.duration_sec();
    let global_profile = prescan_wav_global_energy_profile(path, meta.sample_rate, duration_sec)?;
    let total_frames = ((duration_sec * 100.0).round() as usize).max(1);
    let mut p_vad = vec![0u8; total_frames];
    let mut p_obstruent = vec![0u8; total_frames];
    let mut p_stop_cl = vec![0u8; total_frames];

    let mut t_start = 0.0f64;
    while t_start < duration_sec - 1e-6 {
        let t_end = (t_start + STREAMING_VAD_CHUNK_SEC).min(duration_sec);
        let pad_l = (t_start - STREAMING_VAD_OVERLAP_SEC).max(0.0);
        let pad_r = (t_end + STREAMING_VAD_OVERLAP_SEC).min(duration_sec);
        let win = read_wav_mono_window(path, pad_l, pad_r)?;
        if !win.samples.is_empty() {
            let chunk_track = extract_vad_posteriors_v2_window_with_model(
                &win.samples,
                win.sample_rate,
                win.samples_origin_sec,
                t_start,
                t_end,
                Some(global_profile),
                model,
            );
            let f_base = (chunk_track.origin_sec * 100.0).round() as usize;
            let count = chunk_track
                .num_frames
                .min(chunk_track.p_vad.len())
                .min(chunk_track.p_obstruent.len())
                .min(chunk_track.p_stop_cl.len());
            for i in 0..count {
                let dst = f_base + i;
                if dst < total_frames {
                    p_vad[dst] = chunk_track.p_vad[i];
                    p_obstruent[dst] = chunk_track.p_obstruent[i];
                    p_stop_cl[dst] = chunk_track.p_stop_cl[i];
                }
            }
        }
        t_start = t_end;
    }

    let track = VadPosteriorTrack {
        hop_ms: 10,
        origin_sec: 0.0,
        num_frames: total_frames,
        p_vad,
        p_obstruent,
        p_stop_cl,
    };
    Ok((track, global_profile))
}

fn find_zero_crossing_window(path: &Path, t_sec: f64, duration_sec: f64) -> f64 {
    let win_lo = (t_sec - 0.015).max(0.0);
    let win_hi = (t_sec + 0.015).min(duration_sec);
    let Ok(win) = read_wav_mono_window(path, win_lo, win_hi) else {
        return t_sec;
    };
    if win.samples.len() < 2 || win.sample_rate == 0 {
        return t_sec;
    }
    let fs = win.sample_rate as f64;
    let rel_t = (t_sec - win.samples_origin_sec).max(0.0);
    let center = (rel_t * fs).round() as isize;
    let search_rad = ((0.008 * fs).round() as isize).max(8);
    let lo = (center - search_rad).max(1) as usize;
    let hi = (center + search_rad).min((win.samples.len() as isize) - 1) as usize;
    let mut best_idx = center.clamp(0, (win.samples.len() - 1) as isize) as usize;
    let mut best_dist = usize::MAX;
    for i in lo..=hi {
        let prev = win.samples[i - 1];
        let cur = win.samples[i];
        if (prev <= 0.0 && cur >= 0.0) || (prev >= 0.0 && cur <= 0.0) {
            let d = i.abs_diff(center.max(0) as usize);
            if d < best_dist {
                best_dist = d;
                best_idx = i;
            }
        }
    }
    win.samples_origin_sec + (best_idx as f64) / fs
}

fn snap_segments_zero_crossing_wav(
    path: &Path,
    duration_sec: f64,
    segs: Vec<VadSegment>,
) -> Vec<VadSegment> {
    if segs.is_empty() {
        return segs;
    }
    let mut out: Vec<VadSegment> = Vec::with_capacity(segs.len());
    for i in 0..segs.len() {
        let seg = segs[i];
        let lo = out.last().map(|p| p.end).unwrap_or(0.0);
        let hi = if i + 1 < segs.len() {
            segs[i + 1].start
        } else {
            duration_sec
        };
        let s = find_zero_crossing_window(path, seg.start, duration_sec).clamp(lo, seg.end);
        let e = find_zero_crossing_window(path, seg.end, duration_sec).clamp(s, hi);
        if e - s > 0.005 {
            out.push(VadSegment { start: s, end: e });
        }
    }
    out
}

pub fn detect_speech_vad_v2_from_wav_json(wav_path: &str, options_json: &str) -> String {
    if wav_path.trim().is_empty() {
        return error_json("Empty WAV path");
    }
    let path = Path::new(wav_path);
    let meta = match read_wav_metadata(path) {
        Ok(m) => m,
        Err(e) => return error_json(e),
    };
    if meta.total_frames == 0 || meta.sample_rate < 4000 {
        return error_json(format!(
            "Invalid WAV input for VAD (frames={}, sampleRate={})",
            meta.total_frames, meta.sample_rate
        ));
    }
    if meta.duration_sec() <= STREAMING_VAD_DIRECT_MAX_SEC {
        let wav = match read_wav_mono_all(path) {
            Ok(w) => w,
            Err(e) => return error_json(e),
        };
        return detect_speech_vad_v2_from_pcm_json(&wav.samples, wav.sample_rate, options_json);
    }

    let params = match parse_vad_params(options_json) {
        Ok(p) => p,
        Err(e) => return error_json(e),
    };
    let model = vad2_active();
    let duration_sec = meta.duration_sec();
    let (track, _) = match extract_vad_posteriors_v2_streaming_wav(path, meta, model.as_ref()) {
        Ok(v) => v,
        Err(e) => return error_json(e),
    };
    let mut raw_segs = decode_vad_segments_from_track_no_zc(&track, duration_sec, &params);
    if params.snap_zero_crossing {
        raw_segs = snap_segments_zero_crossing_wav(path, duration_sec, raw_segs);
    }
    let segments = clamp_vad_segments(raw_segs, duration_sec);
    let resp = VadResponse {
        ok: true,
        segments,
        duration_sec,
        used_neural: true,
        model_tag: model.header.model_tag.clone(),
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

fn clamp_vad_segments(
    segs: Vec<tg_core::nn::VadSegment>,
    duration_sec: f64,
) -> Vec<VadSegmentDto> {
    segs.into_iter()
        .filter(|s| s.start.is_finite() && s.end.is_finite() && s.end > s.start)
        .map(|s| VadSegmentDto {
            start_sec: s.start.clamp(0.0, duration_sec),
            end_sec: s.end.clamp(0.0, duration_sec),
        })
        .collect()
}

pub fn extract_vad_posteriors_v2_from_pcm_json(
    samples: &[f32],
    sample_rate: u32,
    options_json: &str,
) -> String {
    if samples.is_empty() || sample_rate < 4000 {
        return error_json(format!(
            "Invalid PCM input for VAD posteriors (len={}, sampleRate={sample_rate})",
            samples.len()
        ));
    }
    let params = match parse_vad_params(options_json) {
        Ok(p) => p,
        Err(e) => return error_json(e),
    };

    let model = vad2_active();
    let duration_sec = (samples.len() as f64) / (sample_rate as f64);
    let global_profile = prescan_global_energy_profile(samples, sample_rate);
    let track = extract_vad_posteriors_v2_with_model(
        samples,
        sample_rate,
        0.0,
        Some(global_profile),
        model.as_ref(),
    );

    // Strictly unpadded raw hysteresis segments (pad_ms = 0, no zero-crossing jitter)
    let raw_params = VadParams {
        pad_ms: 0.0,
        snap_zero_crossing: false,
        ..params
    };
    let raw_segments = clamp_vad_segments(
        decode_vad_segments_from_track(samples, sample_rate, &track, &raw_params),
        duration_sec,
    );
    // Compatible segments honoring default/requested pad_ms
    let segments = clamp_vad_segments(
        decode_vad_segments_from_track(samples, sample_rate, &track, &params),
        duration_sec,
    );

    let resp = VadPosteriorsResponse {
        ok: true,
        hop_ms: track.hop_ms,
        num_frames: track.num_frames,
        duration_sec,
        p_vad_b64: base64_encode(&track.p_vad),
        p_obstruent_b64: base64_encode(&track.p_obstruent),
        p_stop_cl_b64: base64_encode(&track.p_stop_cl),
        raw_segments,
        segments,
        global_noise_floor_db: global_profile.noise_floor_db,
        model_tag: model.header.model_tag.clone(),
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

pub fn extract_vad_posteriors_v2_from_wav_json(wav_path: &str, options_json: &str) -> String {
    if wav_path.trim().is_empty() {
        return error_json("Empty WAV path");
    }
    let path = Path::new(wav_path);
    let meta = match read_wav_metadata(path) {
        Ok(m) => m,
        Err(e) => return error_json(e),
    };
    if meta.total_frames == 0 || meta.sample_rate < 4000 {
        return error_json(format!(
            "Invalid WAV input for VAD posteriors (frames={}, sampleRate={})",
            meta.total_frames, meta.sample_rate
        ));
    }
    if meta.duration_sec() <= STREAMING_VAD_DIRECT_MAX_SEC {
        let wav = match read_wav_mono_all(path) {
            Ok(w) => w,
            Err(e) => return error_json(e),
        };
        return extract_vad_posteriors_v2_from_pcm_json(
            &wav.samples,
            wav.sample_rate,
            options_json,
        );
    }

    let params = match parse_vad_params(options_json) {
        Ok(p) => p,
        Err(e) => return error_json(e),
    };
    let model = vad2_active();
    let duration_sec = meta.duration_sec();
    let (track, global_profile) =
        match extract_vad_posteriors_v2_streaming_wav(path, meta, model.as_ref()) {
            Ok(v) => v,
            Err(e) => return error_json(e),
        };

    let raw_params = VadParams {
        pad_ms: 0.0,
        snap_zero_crossing: false,
        ..params
    };
    let raw_segments = clamp_vad_segments(
        decode_vad_segments_from_track_no_zc(&track, duration_sec, &raw_params),
        duration_sec,
    );
    let mut compat_segs = decode_vad_segments_from_track_no_zc(&track, duration_sec, &params);
    if params.snap_zero_crossing {
        compat_segs = snap_segments_zero_crossing_wav(path, duration_sec, compat_segs);
    }
    let segments = clamp_vad_segments(compat_segs, duration_sec);

    let resp = VadPosteriorsResponse {
        ok: true,
        hop_ms: track.hop_ms,
        num_frames: track.num_frames,
        duration_sec,
        p_vad_b64: base64_encode(&track.p_vad),
        p_obstruent_b64: base64_encode(&track.p_obstruent),
        p_stop_cl_b64: base64_encode(&track.p_stop_cl),
        raw_segments,
        segments,
        global_noise_floor_db: global_profile.noise_floor_db,
        model_tag: model.header.model_tag.clone(),
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AlignSplitRequest {
    start_sec: f64,
    end_sec: f64,
    #[serde(default)]
    samples_origin_sec: f64,
    unit_count: usize,
    #[serde(default)]
    duration_weights: Option<Vec<f64>>,
    #[serde(default)]
    acoustic_classes: Option<Vec<String>>,
    #[serde(default)]
    granularity: Option<String>,
    #[serde(default)]
    include_acoustic_profile: bool,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct AlignSplitResponse {
    ok: bool,
    boundaries_sec: Vec<f64>,
    unit_bounds_sec: Vec<[f64; 2]>,
    confidence: f64,
    used_neural: bool,
    fallback_reason: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    acoustic_profile_b64: Option<String>,
}

fn parse_granularity(raw: Option<&str>) -> SplitGranularity {
    match raw.unwrap_or("syllable").trim().to_ascii_lowercase().as_str() {
        "phone" | "phoneme" => SplitGranularity::Phone,
        "onset-rime" | "onset_rime" | "onsetrime" => SplitGranularity::OnsetRime,
        "word" => SplitGranularity::Word,
        "delimiter" => SplitGranularity::Delimiter,
        "tone-split" | "tone_split" => SplitGranularity::ToneSplit,
        _ => SplitGranularity::Syllable,
    }
}

fn parse_acoustic_class(raw: &str, default_cls: AcousticClass) -> AcousticClass {
    match raw.trim().to_ascii_lowercase().as_str() {
        "voiceless-obs" | "voiceless_obs" | "voiceless" => AcousticClass::VoicelessObs,
        "voiced-obs" | "voiced_obs" | "voiced" => AcousticClass::VoicedObs,
        "nasal-liquid" | "nasal_liquid" | "sonorant" | "nasal" | "liquid" => {
            AcousticClass::NasalLiquid
        }
        "vowel" => AcousticClass::Vowel,
        "syllable" => AcousticClass::Syllable,
        "other" => AcousticClass::Other,
        _ => default_cls,
    }
}

fn build_unit_bounds(start_sec: f64, end_sec: f64, cuts: &[f64]) -> Vec<[f64; 2]> {
    let mut bounds = Vec::with_capacity(cuts.len() + 1);
    let mut prev = start_sec;
    for &c in cuts {
        let clamped = c.clamp(prev, end_sec);
        bounds.push([prev, clamped]);
        prev = clamped;
    }
    bounds.push([prev, end_sec]);
    bounds
}

fn run_align_split_seg_v2(
    samples: &[f32],
    sample_rate: u32,
    samples_origin_sec: f64,
    req: &AlignSplitRequest,
) -> String {
    if !req.start_sec.is_finite() || !req.end_sec.is_finite() || req.end_sec <= req.start_sec {
        return error_json(format!(
            "Invalid align range [{}, {}]",
            req.start_sec, req.end_sec
        ));
    }
    if req.unit_count == 0 {
        return error_json("unitCount must be >= 1");
    }
    if req.unit_count == 1 {
        let acoustic_profile_b64 = if req.include_acoustic_profile
            && !samples.is_empty()
            && sample_rate >= 4000
        {
            let prof = extract_seg_v2_acoustic_profile(
                samples,
                sample_rate,
                samples_origin_sec,
                req.start_sec,
                req.end_sec,
                seg2_active().as_ref(),
            );
            if prof.num_frames > 0 {
                Some(base64_encode(&prof.encode_tgap()))
            } else {
                None
            }
        } else {
            None
        };
        let resp = AlignSplitResponse {
            ok: true,
            boundaries_sec: Vec::new(),
            unit_bounds_sec: vec![[req.start_sec, req.end_sec]],
            confidence: 1.0,
            used_neural: false,
            fallback_reason: Some("single_unit".to_string()),
            acoustic_profile_b64,
        };
        return serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()));
    }
    if samples.is_empty() || sample_rate < 4000 {
        return error_json(format!(
            "Invalid PCM input for SegV2 (len={}, sampleRate={sample_rate})",
            samples.len()
        ));
    }

    let granularity = parse_granularity(req.granularity.as_deref());
    let default_cls = match granularity {
        SplitGranularity::Syllable | SplitGranularity::Word => AcousticClass::Syllable,
        _ => AcousticClass::Other,
    };

    let mut weights: Vec<f64> = match req.duration_weights.as_ref() {
        Some(w) if !w.is_empty() => w
            .iter()
            .take(req.unit_count)
            .map(|&v| if v.is_finite() && v > 0.0 { v } else { 1.0 })
            .collect(),
        _ => vec![1.0; req.unit_count],
    };
    while weights.len() < req.unit_count {
        weights.push(1.0);
    }

    let mut classes: Vec<AcousticClass> = match req.acoustic_classes.as_ref() {
        Some(c) if !c.is_empty() => c
            .iter()
            .take(req.unit_count)
            .map(|s| parse_acoustic_class(s, default_cls))
            .collect(),
        _ => vec![default_cls; req.unit_count],
    };
    while classes.len() < req.unit_count {
        classes.push(default_cls);
    }

    let input = AcousticSplitInput {
        samples,
        sample_rate,
        samples_origin_sec,
        xmin: req.start_sec,
        xmax: req.end_sec,
        granularity,
        duration_weights: &weights,
        acoustic_classes: &classes,
        f0_frames: None,
        pause_after_indices: &[],
        pinned_cuts: &[],
    };

    let model = seg2_active();
    let (out, profile_opt) =
        align_split_with_profile_seg_v2(&input, model.as_ref(), req.include_acoustic_profile);
    let used_neural = !out.fallback_to_equal;
    let fallback_reason = if out.fallback_to_equal {
        Some("seg_v2_fallback_equal".to_string())
    } else {
        None
    };

    let mut boundaries = out.cuts;
    if boundaries.len() != req.unit_count - 1 {
        let dur = req.end_sec - req.start_sec;
        boundaries = (1..req.unit_count)
            .map(|i| req.start_sec + dur * (i as f64) / (req.unit_count as f64))
            .collect();
    }
    let unit_bounds_sec = build_unit_bounds(req.start_sec, req.end_sec, &boundaries);
    let confidence = if out.confidence.is_finite() {
        out.confidence.clamp(0.0, 1.0)
    } else {
        0.0
    };
    let acoustic_profile_b64 = profile_opt
        .filter(|p| p.num_frames > 0)
        .map(|p| base64_encode(&p.encode_tgap()));

    let resp = AlignSplitResponse {
        ok: true,
        boundaries_sec: boundaries,
        unit_bounds_sec,
        confidence,
        used_neural,
        fallback_reason,
        acoustic_profile_b64,
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

pub fn extract_acoustic_profile_seg_v2_from_pcm(
    samples: &[f32],
    sample_rate: u32,
    samples_origin_sec: f64,
    start_sec: f64,
    end_sec: f64,
) -> Option<Vec<u8>> {
    if samples.is_empty()
        || sample_rate < 4000
        || !start_sec.is_finite()
        || !end_sec.is_finite()
        || end_sec <= start_sec
    {
        return None;
    }
    let origin = if samples_origin_sec.is_finite() {
        samples_origin_sec
    } else {
        0.0
    };
    let prof = extract_seg_v2_acoustic_profile(
        samples,
        sample_rate,
        origin,
        start_sec,
        end_sec,
        seg2_active().as_ref(),
    );
    if prof.num_frames == 0 {
        return None;
    }
    Some(prof.encode_tgap())
}

pub fn extract_acoustic_profile_seg_v2_from_wav(
    wav_path: &str,
    start_sec: f64,
    end_sec: f64,
) -> Option<Vec<u8>> {
    if wav_path.trim().is_empty()
        || !start_sec.is_finite()
        || !end_sec.is_finite()
        || end_sec <= start_sec
    {
        return None;
    }
    let win_start = (start_sec - SEG_CONTEXT_PAD_SEC).max(0.0);
    let win_end = end_sec + SEG_CONTEXT_PAD_SEC;
    let wav_win = read_wav_mono_window(Path::new(wav_path), win_start, win_end).ok()?;
    let clamped_start = start_sec.clamp(0.0, wav_win.total_duration_sec);
    let clamped_end = end_sec.clamp(clamped_start, wav_win.total_duration_sec);
    if clamped_end <= clamped_start {
        return None;
    }
    extract_acoustic_profile_seg_v2_from_pcm(
        &wav_win.samples,
        wav_win.sample_rate,
        wav_win.samples_origin_sec,
        clamped_start,
        clamped_end,
    )
}

pub fn align_split_seg_v2_from_pcm_json(
    samples: &[f32],
    sample_rate: u32,
    request_json: &str,
) -> String {
    let req: AlignSplitRequest = match serde_json::from_str(request_json) {
        Ok(r) => r,
        Err(e) => return error_json(format!("Invalid align request JSON: {e}")),
    };
    let origin = if req.samples_origin_sec.is_finite() {
        req.samples_origin_sec
    } else {
        0.0
    };
    run_align_split_seg_v2(samples, sample_rate, origin, &req)
}

pub fn align_split_seg_v2_from_wav_json(wav_path: &str, request_json: &str) -> String {
    if wav_path.trim().is_empty() {
        return error_json("Empty WAV path");
    }
    let mut req: AlignSplitRequest = match serde_json::from_str(request_json) {
        Ok(r) => r,
        Err(e) => return error_json(format!("Invalid align request JSON: {e}")),
    };
    if !req.start_sec.is_finite() || !req.end_sec.is_finite() || req.end_sec <= req.start_sec {
        return error_json(format!(
            "Invalid align range [{}, {}]",
            req.start_sec, req.end_sec
        ));
    }

    let win_start = (req.start_sec - SEG_CONTEXT_PAD_SEC).max(0.0);
    let win_end = req.end_sec + SEG_CONTEXT_PAD_SEC;
    let wav_win = match read_wav_mono_window(Path::new(wav_path), win_start, win_end) {
        Ok(w) => w,
        Err(e) => return error_json(e),
    };

    req.start_sec = req.start_sec.clamp(0.0, wav_win.total_duration_sec);
    req.end_sec = req.end_sec.clamp(req.start_sec, wav_win.total_duration_sec);
    if req.end_sec <= req.start_sec {
        return error_json("Requested align range lies outside WAV duration");
    }

    run_align_split_seg_v2(
        &wav_win.samples,
        wav_win.sample_rate,
        wav_win.samples_origin_sec,
        &req,
    )
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SnapBoundaryRequest {
    target_time_sec: f64,
    min_time_sec: f64,
    max_time_sec: f64,
    #[serde(default = "default_max_snap_sec")]
    max_snap_sec: f64,
    #[serde(default)]
    samples_origin_sec: f64,
}

fn default_max_snap_sec() -> f64 {
    0.08
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct SnapBoundaryResponse {
    ok: bool,
    snapped_time_sec: f64,
    original_time_sec: f64,
    delta_ms: f64,
    confidence: f64,
    snapped: bool,
}

pub fn snap_boundary_seg_v2_from_pcm_json(
    samples: &[f32],
    sample_rate: u32,
    request_json: &str,
) -> String {
    if samples.is_empty() || sample_rate < 4000 {
        return error_json(format!(
            "Invalid PCM input for snap (len={}, sampleRate={sample_rate})",
            samples.len()
        ));
    }
    let req: SnapBoundaryRequest = match serde_json::from_str(request_json) {
        Ok(r) => r,
        Err(e) => return error_json(format!("Invalid snap request JSON: {e}")),
    };
    if !req.target_time_sec.is_finite()
        || !req.min_time_sec.is_finite()
        || !req.max_time_sec.is_finite()
        || req.max_time_sec <= req.min_time_sec
    {
        return error_json("Invalid snap time bounds");
    }

    let origin = if req.samples_origin_sec.is_finite() {
        req.samples_origin_sec
    } else {
        0.0
    };
    let max_snap = if req.max_snap_sec.is_finite() && req.max_snap_sec > 0.0 {
        req.max_snap_sec.clamp(0.005, 0.50)
    } else {
        0.08
    };

    let model = seg2_active();
    let res = snap_boundary_to_acoustic_edge_seg_v2(
        samples,
        sample_rate,
        origin,
        req.target_time_sec,
        max_snap,
        model.as_ref(),
    );

    let within_bounds = res.found
        && res.snapped_time_sec.is_finite()
        && res.snapped_time_sec >= req.min_time_sec
        && res.snapped_time_sec <= req.max_time_sec
        && (res.snapped_time_sec - req.target_time_sec).abs() <= max_snap + 1e-6;

    let (snapped_time_sec, confidence, snapped) = if within_bounds {
        (
            res.snapped_time_sec,
            (res.confidence as f64).clamp(0.0, 1.0),
            true,
        )
    } else {
        (req.target_time_sec, 0.0, false)
    };
    let delta_ms = (snapped_time_sec - req.target_time_sec) * 1000.0;

    let resp = SnapBoundaryResponse {
        ok: true,
        snapped_time_sec,
        original_time_sec: req.target_time_sec,
        delta_ms,
        confidence,
        snapped,
    };
    serde_json::to_string(&resp).unwrap_or_else(|e| error_json(e.to_string()))
}

/// Estimate F0 and voicing confidence via embedded `SwiftF0` (`.tgnn v3` FP16).
///
/// Compact flat wire format (`FloatArray`, zero JSON overhead):
/// `[hopSec, startOffsetSec, f0_0, conf_0, f0_1, conf_1, ...]`
pub fn estimate_pitch_swift_f0_from_pcm(samples: &[f32], sample_rate: u32) -> Option<Vec<f32>> {
    if samples.is_empty() || sample_rate < 4000 {
        return None;
    }
    let model = swift_f0_singleton();
    let track = model.forward_pcm(samples, sample_rate, 0.0);
    let n = track.f0_hz.len().min(track.confidence.len());
    if n == 0 {
        return None;
    }
    let mut flat = Vec::with_capacity(2 + n * 2);
    flat.push(track.hop_sec as f32);
    flat.push(track.start_offset_sec as f32);
    for i in 0..n {
        flat.push(track.f0_hz[i]);
        flat.push(track.confidence[i]);
    }
    Some(flat)
}

/// Non-destructive in-memory offline denoise via `nnnoiseless` (RNNoise).
/// Never accepts file paths; input and output are normalized `[-1.0, 1.0]` mono PCM.
pub fn denoise_aux_pcm(samples: &[f32], sample_rate: u32) -> Option<Vec<f32>> {
    denoise::denoise_aux_pcm(samples, sample_rate)
}

pub fn denoise_stream_create_48k() -> i64 {
    denoise::create_stream_48k()
}

pub fn denoise_stream_process_48k(handle: i64, frame480: &[f32]) -> Option<Vec<f32>> {
    denoise::process_stream_frame_48k(handle, frame480)
}

pub fn denoise_stream_destroy_48k(handle: i64) {
    denoise::destroy_stream_48k(handle);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::TAU;
    use std::fs;
    use std::io::Write;
    use std::path::PathBuf;

    fn temp_wav_path(name: &str) -> PathBuf {
        let mut p = std::env::temp_dir();
        p.push(format!("tg_jni_test_{}_{}.wav", std::process::id(), name));
        p
    }

    fn write_wav_bytes(
        path: &Path,
        format_tag: u16,
        channels: u16,
        sample_rate: u32,
        bits_per_sample: u16,
        data: &[u8],
        extensible: bool,
    ) {
        let mut f = fs::File::create(path).expect("create wav");
        let block_align = channels * (bits_per_sample / 8);
        let byte_rate = sample_rate * (block_align as u32);
        let fmt_chunk_size: u32 = if extensible { 40 } else { 16 };
        let riff_size: u32 = 4 + (8 + fmt_chunk_size) + (8 + data.len() as u32);

        f.write_all(b"RIFF").unwrap();
        f.write_all(&riff_size.to_le_bytes()).unwrap();
        f.write_all(b"WAVE").unwrap();

        f.write_all(b"fmt ").unwrap();
        f.write_all(&fmt_chunk_size.to_le_bytes()).unwrap();
        let tag = if extensible { 0xFFFE } else { format_tag };
        f.write_all(&tag.to_le_bytes()).unwrap();
        f.write_all(&channels.to_le_bytes()).unwrap();
        f.write_all(&sample_rate.to_le_bytes()).unwrap();
        f.write_all(&byte_rate.to_le_bytes()).unwrap();
        f.write_all(&block_align.to_le_bytes()).unwrap();
        f.write_all(&bits_per_sample.to_le_bytes()).unwrap();
        if extensible {
            f.write_all(&22u16.to_le_bytes()).unwrap(); // cbSize
            f.write_all(&bits_per_sample.to_le_bytes()).unwrap(); // valid bits
            f.write_all(&0u32.to_le_bytes()).unwrap(); // channel mask
            let mut guid = [0u8; 16];
            guid[0..2].copy_from_slice(&format_tag.to_le_bytes());
            f.write_all(&guid).unwrap();
        }

        f.write_all(b"data").unwrap();
        f.write_all(&(data.len() as u32).to_le_bytes()).unwrap();
        f.write_all(data).unwrap();
    }

    /// Generate a realistic 2-syllable synthetic speech-like signal (harmonic pulse train + sibilant).
    fn synth_two_syllable_pcm(sample_rate: u32) -> Vec<f32> {
        let total = (sample_rate as usize) * 2; // 2.0 sec
        let mut out = vec![0.0f32; total];
        let fs = sample_rate as f64;
        for (i, slot) in out.iter_mut().enumerate() {
            let t = (i as f64) / fs;
            // Syllable 1: [0.35, 0.85], Syllable 2: [1.05, 1.60]
            let in_s1 = (0.35..0.85).contains(&t);
            let in_s2 = (1.05..1.60).contains(&t);
            if in_s1 || in_s2 {
                let local_t = if in_s1 { t - 0.35 } else { t - 1.05 };
                let dur = if in_s1 { 0.50 } else { 0.55 };
                let env = ((local_t / 0.04).min(1.0) * (((dur - local_t) / 0.04).min(1.0))) as f64;
                // Harmonic stack (F0 = 160 Hz + formants around 480 Hz, 1120 Hz, 2400 Hz)
                let f0 = if in_s1 { 160.0 } else { 195.0 };
                let sig = 0.45 * (TAU * f0 * t).sin()
                    + 0.35 * (TAU * (3.0 * f0) * t).sin()
                    + 0.22 * (TAU * (7.0 * f0) * t).sin()
                    + 0.10 * (TAU * (15.0 * f0) * t).sin();
                *slot = (sig * env * 0.65) as f32;
            }
        }
        out
    }

    #[test]
    fn version_and_models_info_return_valid_json() {
        let v: serde_json::Value = serde_json::from_str(&version_json()).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["crateName"], "tg-jni");
        assert!(!v["vadModelTag"].as_str().unwrap().is_empty());
        assert!(!v["segModelTag"].as_str().unwrap().is_empty());

        let m: serde_json::Value = serde_json::from_str(&models_info_json()).unwrap();
        assert_eq!(m["ok"], true);
        assert_eq!(m["segId"], "builtin");
        assert_eq!(m["vadId"], "builtin");
        assert!(m["vadBytes"].as_u64().unwrap() > 100_000);
        assert!(m["segBytes"].as_u64().unwrap() > 500_000);
    }

    #[test]
    fn wav_decoder_supports_all_pcm_and_float_formats() {
        let sr = 16_000u32;
        let expected = [0.0f32, 0.5, -0.5, 0.25, -0.25];

        // PCM 8-bit unsigned
        let p8 = temp_wav_path("pcm8");
        let b8: Vec<u8> = expected
            .iter()
            .map(|&v| ((v * 128.0) + 128.0).round().clamp(0.0, 255.0) as u8)
            .collect();
        write_wav_bytes(&p8, 1, 1, sr, 8, &b8, false);
        let d8 = read_wav_mono_all(&p8).unwrap();
        assert_eq!(d8.samples.len(), expected.len());
        for (a, b) in d8.samples.iter().zip(expected.iter()) {
            assert!((a - b).abs() < 0.02);
        }
        let _ = fs::remove_file(&p8);

        // PCM 16-bit stereo downmix (L = x, R = 0 -> mono = x/2)
        let p16 = temp_wav_path("pcm16_stereo");
        let mut b16 = Vec::new();
        for &v in &expected {
            let s = (v * 32768.0).round().clamp(-32768.0, 32767.0) as i16;
            b16.extend_from_slice(&s.to_le_bytes());
            b16.extend_from_slice(&0i16.to_le_bytes());
        }
        write_wav_bytes(&p16, 1, 2, sr, 16, &b16, false);
        let d16 = read_wav_mono_all(&p16).unwrap();
        for (a, b) in d16.samples.iter().zip(expected.iter()) {
            assert!((a - b * 0.5).abs() < 1e-3);
        }
        let _ = fs::remove_file(&p16);

        // PCM 24-bit
        let p24 = temp_wav_path("pcm24");
        let mut b24 = Vec::new();
        for &v in &expected {
            let s = (v * 8_388_608.0).round() as i32;
            let bytes = s.to_le_bytes();
            b24.extend_from_slice(&bytes[0..3]);
        }
        write_wav_bytes(&p24, 1, 1, sr, 24, &b24, false);
        let d24 = read_wav_mono_all(&p24).unwrap();
        for (a, b) in d24.samples.iter().zip(expected.iter()) {
            assert!((a - b).abs() < 1e-4);
        }
        let _ = fs::remove_file(&p24);

        // PCM 32-bit
        let p32 = temp_wav_path("pcm32");
        let mut b32 = Vec::new();
        for &v in &expected {
            let s = ((v as f64) * 2_147_483_648.0).round() as i32;
            b32.extend_from_slice(&s.to_le_bytes());
        }
        write_wav_bytes(&p32, 1, 1, sr, 32, &b32, false);
        let d32 = read_wav_mono_all(&p32).unwrap();
        for (a, b) in d32.samples.iter().zip(expected.iter()) {
            assert!((a - b).abs() < 1e-5);
        }
        let _ = fs::remove_file(&p32);

        // IEEE Float 32-bit (WAVE_FORMAT_EXTENSIBLE)
        let pf32 = temp_wav_path("f32_ext");
        let mut bf32 = Vec::new();
        for &v in &expected {
            bf32.extend_from_slice(&v.to_le_bytes());
        }
        write_wav_bytes(&pf32, 3, 1, sr, 32, &bf32, true);
        let df32 = read_wav_mono_all(&pf32).unwrap();
        for (a, b) in df32.samples.iter().zip(expected.iter()) {
            assert!((a - b).abs() < 1e-6);
        }
        let _ = fs::remove_file(&pf32);

        // IEEE Float 64-bit
        let pf64 = temp_wav_path("f64");
        let mut bf64 = Vec::new();
        for &v in &expected {
            bf64.extend_from_slice(&(v as f64).to_le_bytes());
        }
        write_wav_bytes(&pf64, 3, 1, sr, 64, &bf64, false);
        let df64 = read_wav_mono_all(&pf64).unwrap();
        for (a, b) in df64.samples.iter().zip(expected.iter()) {
            assert!((a - b).abs() < 1e-6);
        }
        let _ = fs::remove_file(&pf64);
    }

    #[test]
    fn wav_window_read_crops_only_requested_range() {
        let sr = 16_000u32;
        let total_sec = 5usize;
        let mut b16 = Vec::with_capacity(sr as usize * total_sec * 2);
        for i in 0..(sr as usize * total_sec) {
            let v = if i >= sr as usize * 2 && i < sr as usize * 3 {
                16384i16
            } else {
                0i16
            };
            b16.extend_from_slice(&v.to_le_bytes());
        }
        let path = temp_wav_path("window_crop");
        write_wav_bytes(&path, 1, 1, sr, 16, &b16, false);

        let win = read_wav_mono_window(&path, 1.30, 3.70).unwrap();
        let _ = fs::remove_file(&path);
        assert_eq!(win.sample_rate, sr);
        assert!((win.total_duration_sec - 5.0).abs() < 1e-4);
        assert!((win.samples_origin_sec - 1.30).abs() < 1e-3);
        assert!(win.samples.len() < sr as usize * 3);
        // Sample at 2.5s should be ~0.5
        let idx = ((2.5 - win.samples_origin_sec) * (sr as f64)).round() as usize;
        assert!((win.samples[idx] - 0.5).abs() < 1e-3);
    }

    #[test]
    fn vad_align_and_snap_end_to_end_work_on_pcm_and_wav() {
        let sr = 16_000u32;
        let pcm = synth_two_syllable_pcm(sr);

        // 1. VAD from PCM
        let vad_json = detect_speech_vad_v2_from_pcm_json(
            &pcm,
            sr,
            r#"{"minSpeechSec":0.06,"minSilenceSec":0.12}"#,
        );
        let vad_val: serde_json::Value = serde_json::from_str(&vad_json).unwrap();
        assert_eq!(vad_val["ok"], true);
        assert_eq!(vad_val["usedNeural"], true);
        assert!((vad_val["durationSec"].as_f64().unwrap() - 2.0).abs() < 1e-3);

        // 2. Align from PCM
        let align_req = r#"{
            "startSec": 0.30,
            "endSec": 1.65,
            "unitCount": 2,
            "durationWeights": [1.0, 1.1],
            "acousticClasses": ["syllable", "syllable"],
            "granularity": "syllable"
        }"#;
        let align_json = align_split_seg_v2_from_pcm_json(&pcm, sr, align_req);
        let align_val: serde_json::Value = serde_json::from_str(&align_json).unwrap();
        assert_eq!(align_val["ok"], true);
        assert_eq!(align_val["boundariesSec"].as_array().unwrap().len(), 1);
        assert_eq!(align_val["unitBoundsSec"].as_array().unwrap().len(), 2);
        let cut = align_val["boundariesSec"][0].as_f64().unwrap();
        assert!(cut > 0.30 && cut < 1.65);

        // 3. WAV roundtrip for VAD + windowed Align
        let mut b16 = Vec::with_capacity(pcm.len() * 2);
        for &s in &pcm {
            let v = (s * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
            b16.extend_from_slice(&v.to_le_bytes());
        }
        let wav_path = temp_wav_path("e2e_speech");
        write_wav_bytes(&wav_path, 1, 1, sr, 16, &b16, false);

        let wav_vad_json =
            detect_speech_vad_v2_from_wav_json(wav_path.to_str().unwrap(), "{}");
        let wav_vad: serde_json::Value = serde_json::from_str(&wav_vad_json).unwrap();
        assert_eq!(wav_vad["ok"], true);

        let wav_align_json =
            align_split_seg_v2_from_wav_json(wav_path.to_str().unwrap(), align_req);
        let wav_align: serde_json::Value = serde_json::from_str(&wav_align_json).unwrap();
        assert_eq!(wav_align["ok"], true);
        assert_eq!(wav_align["boundariesSec"].as_array().unwrap().len(), 1);
        let _ = fs::remove_file(&wav_path);

        // 4. Snap boundary
        let snap_req = r#"{
            "targetTimeSec": 0.95,
            "minTimeSec": 0.50,
            "maxTimeSec": 1.40,
            "maxSnapSec": 0.08
        }"#;
        let snap_json = snap_boundary_seg_v2_from_pcm_json(&pcm, sr, snap_req);
        let snap_val: serde_json::Value = serde_json::from_str(&snap_json).unwrap();
        assert_eq!(snap_val["ok"], true);
        let snapped_t = snap_val["snappedTimeSec"].as_f64().unwrap();
        assert!((0.50..=1.40).contains(&snapped_t));
    }

    #[test]
    fn invalid_inputs_return_structured_error_json() {
        let bad_wav: serde_json::Value = serde_json::from_str(
            &detect_speech_vad_v2_from_wav_json("Z:/definitely/missing/file.wav", "{}"),
        )
        .unwrap();
        assert_eq!(bad_wav["ok"], false);

        let bad_json: serde_json::Value = serde_json::from_str(
            &align_split_seg_v2_from_pcm_json(&[0.0; 1600], 16000, "{not json"),
        )
        .unwrap();
        assert_eq!(bad_json["ok"], false);

        let bad_vad_post: serde_json::Value =
            serde_json::from_str(&extract_vad_posteriors_v2_from_pcm_json(&[], 16000, "{}"))
                .unwrap();
        assert_eq!(bad_vad_post["ok"], false);

        assert!(extract_acoustic_profile_seg_v2_from_pcm(&[], 16000, 0.0, 0.1, 0.5).is_none());
        assert!(extract_acoustic_profile_seg_v2_from_wav("Z:/missing.wav", 0.1, 0.5).is_none());
    }

    fn base64_decode_test(input: &str) -> Option<Vec<u8>> {
        fn val(b: u8) -> Option<u8> {
            match b {
                b'A'..=b'Z' => Some(b - b'A'),
                b'a'..=b'z' => Some(b - b'a' + 26),
                b'0'..=b'9' => Some(b - b'0' + 52),
                b'+' => Some(62),
                b'/' => Some(63),
                _ => None,
            }
        }
        let bytes = input.as_bytes();
        if bytes.len() % 4 != 0 {
            return None;
        }
        let mut out = Vec::with_capacity(bytes.len() / 4 * 3);
        let mut i = 0;
        while i < bytes.len() {
            let a = val(bytes[i])? as u32;
            let b = val(bytes[i + 1])? as u32;
            let pad_c = bytes[i + 2] == b'=';
            let pad_d = bytes[i + 3] == b'=';
            let c = if pad_c { 0 } else { val(bytes[i + 2])? as u32 };
            let d = if pad_d { 0 } else { val(bytes[i + 3])? as u32 };
            let n = (a << 18) | (b << 12) | (c << 6) | d;
            out.push(((n >> 16) & 0xFF) as u8);
            if !pad_c {
                out.push(((n >> 8) & 0xFF) as u8);
            }
            if !pad_d {
                out.push((n & 0xFF) as u8);
            }
            i += 4;
        }
        Some(out)
    }

    #[test]
    fn tgap_protocol_roundtrip_and_frame_alignment() {
        use tg_core::nn::{
            build_seg_v2_acoustic_profile, SegV2AcousticProfile, SegV2Posteriors, SEG_V2_ATTR_DIM,
            TGAP_HEADER_BYTES,
        };

        let n_frames = 100usize;
        let mut manner_probs = vec![0.0f32; n_frames * 8];
        let mut articulatory_attrs = vec![0.0f32; n_frames * SEG_V2_ATTR_DIM];
        for f in 0..n_frames {
            manner_probs[f * 8 + 7] = 0.80; // VOWEL
            manner_probs[f * 8 + 5] = 0.10; // NASAL
            manner_probs[f * 8 + 2] = 0.02; // BURST_ASP
            manner_probs[f * 8 + 3] = 0.03; // FRIC_VL
            manner_probs[f * 8 + 4] = 0.04; // OBS_VD -> sum = 0.09
            manner_probs[f * 8 + 1] = 0.01; // STOP_CL
            manner_probs[f * 8 + 6] = 0.05; // LIQUID_GLIDE
            articulatory_attrs[f * SEG_V2_ATTR_DIM + 0] = 0.90; // voicing
            articulatory_attrs[f * SEG_V2_ATTR_DIM + 3] = 0.25; // nasality
            articulatory_attrs[f * SEG_V2_ATTR_DIM + 4] = 0.85; // sonority
        }
        let post = SegV2Posteriors {
            num_frames: n_frames,
            logits: Vec::new(),
            phone_bnd_5ms: Vec::new(),
            syl_bnd_10ms: Vec::new(),
            manner_probs,
            articulatory_attrs,
        };

        let slice_origin = 0.123f64;
        let xmin = 0.300f64;
        let xmax = 0.800f64;
        let prof = build_seg_v2_acoustic_profile(&post, slice_origin, xmin, xmax);
        assert_eq!(prof.hop_ms, 10);
        // f_lo = floor((0.300 - 0.123 - 0.005) / 0.010) = floor(17.2) = 17
        // f_hi = ceil((0.800 - 0.123 - 0.005) / 0.010) = ceil(67.2) = 68
        assert_eq!(prof.num_frames, 68 - 17 + 1);
        let expected_origin = slice_origin + 17.0 * 0.010 + 0.005;
        assert!((prof.origin_sec - expected_origin).abs() < 1e-12);
        // Frame 0 center <= xmin and last frame center >= xmax
        assert!(prof.origin_sec <= xmin + 1e-9);
        assert!(prof.origin_sec + ((prof.num_frames - 1) as f64) * 0.010 >= xmax - 1e-9);

        let encoded = prof.encode_tgap();
        assert_eq!(encoded.len(), TGAP_HEADER_BYTES + prof.num_frames * 8);
        assert_eq!(&encoded[0..4], b"TGAP");
        assert_eq!(u16::from_le_bytes([encoded[4], encoded[5]]), 1);
        assert_eq!(u16::from_le_bytes([encoded[6], encoded[7]]), 8);
        assert_eq!(u16::from_le_bytes([encoded[8], encoded[9]]), 10);
        assert_eq!(u16::from_le_bytes([encoded[10], encoded[11]]), 0);
        assert_eq!(
            u32::from_le_bytes([encoded[12], encoded[13], encoded[14], encoded[15]]) as usize,
            prof.num_frames
        );

        let decoded = SegV2AcousticProfile::decode_tgap(&encoded).expect("valid TGAP");
        assert_eq!(decoded, prof);
        assert_eq!(decoded.data[0], (0.80f32 * 255.0).round() as u8); // VOWEL
        assert_eq!(decoded.data[1], (0.10f32 * 255.0).round() as u8); // NASAL
        assert_eq!(decoded.data[2], (0.09f32 * 255.0).round() as u8); // OBSTRUENT
        assert_eq!(decoded.data[3], (0.01f32 * 255.0).round() as u8); // STOP_CL
        assert_eq!(decoded.data[4], (0.05f32 * 255.0).round() as u8); // LIQUID_GLIDE
        assert_eq!(decoded.data[5], (0.90f32 * 255.0).round() as u8); // VOICING
        assert_eq!(decoded.data[6], (0.25f32 * 255.0).round() as u8); // NASALITY
        assert_eq!(decoded.data[7], (0.85f32 * 255.0).round() as u8); // SONORITY

        // Corrupted header / truncated payload rejected
        assert!(SegV2AcousticProfile::decode_tgap(&encoded[..20]).is_none());
        let mut bad_magic = encoded.clone();
        bad_magic[0] = b'X';
        assert!(SegV2AcousticProfile::decode_tgap(&bad_magic).is_none());
    }

    #[test]
    fn seg_v2_align_with_profile_and_standalone_single_syllable_match() {
        use tg_core::nn::SegV2AcousticProfile;

        let sr = 16_000u32;
        let pcm = synth_two_syllable_pcm(sr);

        let req_no_prof = r#"{
            "startSec": 0.30,
            "endSec": 1.65,
            "unitCount": 2,
            "durationWeights": [1.0, 1.1],
            "acousticClasses": ["syllable", "syllable"],
            "granularity": "syllable",
            "includeAcousticProfile": false
        }"#;
        let req_with_prof = r#"{
            "startSec": 0.30,
            "endSec": 1.65,
            "unitCount": 2,
            "durationWeights": [1.0, 1.1],
            "acousticClasses": ["syllable", "syllable"],
            "granularity": "syllable",
            "includeAcousticProfile": true
        }"#;

        let v_no: serde_json::Value =
            serde_json::from_str(&align_split_seg_v2_from_pcm_json(&pcm, sr, req_no_prof)).unwrap();
        let v_yes: serde_json::Value =
            serde_json::from_str(&align_split_seg_v2_from_pcm_json(&pcm, sr, req_with_prof))
                .unwrap();

        assert_eq!(v_no["ok"], true);
        assert_eq!(v_yes["ok"], true);
        assert!(v_no.get("acousticProfileB64").is_none());
        assert_eq!(v_no["boundariesSec"], v_yes["boundariesSec"]);

        let b64 = v_yes["acousticProfileB64"].as_str().expect("profile b64");
        let tgap_from_align = base64_decode_test(b64).expect("valid base64");
        let prof_align = SegV2AcousticProfile::decode_tgap(&tgap_from_align).expect("valid TGAP");
        assert!(prof_align.num_frames >= 130);
        assert_eq!(prof_align.hop_ms, 10);

        // Standalone single-forward profile must be byte-for-byte identical for the same range
        let tgap_standalone =
            extract_acoustic_profile_seg_v2_from_pcm(&pcm, sr, 0.0, 0.30, 1.65)
                .expect("standalone profile");
        assert_eq!(tgap_from_align, tgap_standalone);

        // Single-syllable cropped slice with non-zero samples_origin_sec
        let origin_idx = (0.10 * sr as f64) as usize;
        let tgap_single = extract_acoustic_profile_seg_v2_from_pcm(
            &pcm[origin_idx..],
            sr,
            0.10,
            0.35,
            0.85,
        )
        .expect("single syllable profile");
        let prof_single = SegV2AcousticProfile::decode_tgap(&tgap_single).expect("valid TGAP");
        assert!(prof_single.num_frames >= 48 && prof_single.num_frames <= 55);
        assert!(prof_single.origin_sec <= 0.35 + 1e-6);

        // WAV window overload
        let mut b16 = Vec::with_capacity(pcm.len() * 2);
        for &s in &pcm {
            let v = (s * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
            b16.extend_from_slice(&v.to_le_bytes());
        }
        let wav_path = temp_wav_path("seg_profile_wav");
        write_wav_bytes(&wav_path, 1, 1, sr, 16, &b16, false);
        let tgap_wav =
            extract_acoustic_profile_seg_v2_from_wav(wav_path.to_str().unwrap(), 0.35, 0.85)
                .expect("wav profile");
        let _ = fs::remove_file(&wav_path);
        let prof_wav = SegV2AcousticProfile::decode_tgap(&tgap_wav).expect("valid wav TGAP");
        assert_eq!(prof_wav.hop_ms, 10);
        assert!(prof_wav.num_frames >= 48);
    }

    #[test]
    fn vad_posteriors_v2_returns_100hz_tracks_and_unpadded_raw_segments() {
        use tg_core::nn::{decode_vad_segments_from_track, VadParams, VadPosteriorTrack};

        let sr = 16_000u32;
        // Synthesize realistic speech-like signal (quiet noise floor + glottal pulse train with
        // F0 contour + fricative burst + 3 formant resonances) so VadNetV2 triggers robustly.
        let total = (sr as usize) * 2;
        let mut pcm = vec![0.0f32; total];
        let fs = sr as f64;
        let mut rng_state: u64 = 0x1234_5678_9ABC_DEF0;
        let mut next_noise = || -> f64 {
            rng_state ^= rng_state << 13;
            rng_state ^= rng_state >> 7;
            rng_state ^= rng_state << 17;
            let u = (rng_state >> 11) as f64 / ((1u64 << 53) as f64);
            2.0 * u - 1.0
        };
        let mut phase = 0.0f64;
        let mut prev_n = 0.0f64;
        for (i, slot) in pcm.iter_mut().enumerate() {
            let t = (i as f64) / fs;
            let n = next_noise();
            let mut s = n * 0.0005; // quiet room floor
            // Syllable 1 [0.40..0.85]: fricative [0.40..0.48] + modulated glottal harmonics [0.48..0.85]
            // Syllable 2 [1.05..1.55]: fricative [1.05..1.12] + modulated glottal harmonics [1.12..1.55]
            if (0.40..0.48).contains(&t) || (1.05..1.12).contains(&t) {
                let hp = n - 0.92 * prev_n;
                s += hp * 0.14;
            } else if (0.48..0.85).contains(&t) || (1.12..1.55).contains(&t) {
                let (t0, dur, f0_start, f0_end) = if t < 1.0 {
                    (0.48, 0.37, 145.0, 210.0)
                } else {
                    (1.12, 0.43, 215.0, 130.0)
                };
                let lt = t - t0;
                let env = (lt / 0.025).min(1.0) * ((dur - lt) / 0.035).min(1.0);
                let f0 = f0_start + (f0_end - f0_start) * (lt / dur);
                phase += TAU * f0 / fs;
                // Rich glottal-like harmonic stack (1..18) shaped by speech spectral tilt & formants
                let mut v = 0.0f64;
                for h in 1..=18 {
                    let fh = (h as f64) * f0;
                    let w1 = (-((fh - 650.0) / 140.0).powi(2)).exp();
                    let w2 = 0.75 * (-((fh - 1450.0) / 220.0).powi(2)).exp();
                    let w3 = 0.45 * (-((fh - 2650.0) / 300.0).powi(2)).exp();
                    let amp = (0.12 + w1 + w2 + w3) / (h as f64).powf(0.65);
                    v += amp * ((h as f64) * phase).sin();
                }
                s += (v * 0.16 + n * 0.015) * env;
            }
            prev_n = n;
            *slot = s as f32;
        }

        let json = extract_vad_posteriors_v2_from_pcm_json(&pcm, sr, "{}");
        let v: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["hopMs"], 10);
        let num_frames = v["numFrames"].as_u64().unwrap() as usize;
        assert_eq!(num_frames, 200);
        assert!((v["durationSec"].as_f64().unwrap() - 2.0).abs() < 1e-3);
        assert!(v["globalNoiseFloorDb"].as_f64().unwrap().is_finite());
        assert!(!v["modelTag"].as_str().unwrap().is_empty());

        let p_vad = base64_decode_test(v["pVadB64"].as_str().unwrap()).unwrap();
        let p_obs = base64_decode_test(v["pObstruentB64"].as_str().unwrap()).unwrap();
        let p_stop = base64_decode_test(v["pStopClB64"].as_str().unwrap()).unwrap();
        assert_eq!(p_vad.len(), num_frames);
        assert_eq!(p_obs.len(), num_frames);
        assert_eq!(p_stop.len(), num_frames);

        // Deterministic pad_ms=0 vs pad_ms=25 contract check via decode_vad_segments_from_track
        let mut synth_p_vad = vec![5u8; 200];
        for slot in &mut synth_p_vad[45..85] {
            *slot = 230;
        }
        let synth_track = VadPosteriorTrack {
            hop_ms: 10,
            origin_sec: 0.0,
            num_frames: 200,
            p_vad: synth_p_vad,
            p_obstruent: vec![0u8; 200],
            p_stop_cl: vec![0u8; 200],
        };
        let raw_params = VadParams {
            pad_ms: 0.0,
            snap_zero_crossing: false,
            ..VadParams::default()
        };
        let pad_params = VadParams {
            pad_ms: 25.0,
            snap_zero_crossing: false,
            ..VadParams::default()
        };
        let raw_dec = decode_vad_segments_from_track(&pcm, sr, &synth_track, &raw_params);
        let pad_dec = decode_vad_segments_from_track(&pcm, sr, &synth_track, &pad_params);
        assert_eq!(raw_dec.len(), 1);
        assert_eq!(pad_dec.len(), 1);
        assert!((raw_dec[0].start - 0.45).abs() < 1e-6);
        assert!((raw_dec[0].end - 0.85).abs() < 1e-6);
        assert!((pad_dec[0].start - 0.425).abs() < 1e-6);
        assert!((pad_dec[0].end - 0.875).abs() < 1e-6);

        // If VadNetV2 detected speech on our synthetic utterance, verify rawSegments are strictly tighter
        let raw_segs = v["rawSegments"].as_array().unwrap();
        let pad_segs = v["segments"].as_array().unwrap();
        assert_eq!(raw_segs.len(), pad_segs.len());
        if !raw_segs.is_empty() {
            let raw_first_start = raw_segs[0]["startSec"].as_f64().unwrap();
            let pad_first_start = pad_segs[0]["startSec"].as_f64().unwrap();
            let raw_last_end = raw_segs.last().unwrap()["endSec"].as_f64().unwrap();
            let pad_last_end = pad_segs.last().unwrap()["endSec"].as_f64().unwrap();
            assert!(
                raw_first_start >= pad_first_start + 0.010 || pad_first_start <= 0.005,
                "raw_first_start={raw_first_start} should be unpadded vs pad_first_start={pad_first_start}"
            );
            assert!(
                pad_last_end >= raw_last_end + 0.010 || pad_last_end >= 1.995,
                "pad_last_end={pad_last_end} should exceed unpadded raw_last_end={raw_last_end}"
            );
        }

        // WAV overload roundtrip
        let mut b16 = Vec::with_capacity(pcm.len() * 2);
        for &s in &pcm {
            let val = (s * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
            b16.extend_from_slice(&val.to_le_bytes());
        }
        let wav_path = temp_wav_path("vad_posteriors_wav");
        write_wav_bytes(&wav_path, 1, 1, sr, 16, &b16, false);
        let wav_json = extract_vad_posteriors_v2_from_wav_json(wav_path.to_str().unwrap(), "{}");
        let _ = fs::remove_file(&wav_path);
        let wv: serde_json::Value = serde_json::from_str(&wav_json).unwrap();
        assert_eq!(wv["ok"], true);
        assert_eq!(wv["numFrames"].as_u64().unwrap() as usize, num_frames);
        assert_eq!(wv["rawSegments"].as_array().unwrap().len(), raw_segs.len());
    }

    #[test]
    fn phase2_swift_f0_and_denoise_engine_roundtrip() {
        let ver: serde_json::Value = serde_json::from_str(&version_json()).unwrap();
        assert_eq!(ver["ok"], true);
        assert_eq!(ver["hasSwiftF0"], true);
        assert_eq!(ver["hasDenoiser"], true);
        assert!(!ver["swiftF0ModelTag"].as_str().unwrap().is_empty());

        let info: serde_json::Value = serde_json::from_str(&models_info_json()).unwrap();
        assert_eq!(info["ok"], true);
        assert_eq!(info["hasSwiftF0"], true);
        assert_eq!(info["hasDenoiser"], true);
        assert!(info["swiftF0Bytes"].as_u64().unwrap() > 20_000);

        // Compact SwiftF0 flat wire format test (16 kHz, 120 Hz harmonic tone)
        let sr = 16_000u32;
        let pcm: Vec<f32> = (0..(sr / 2))
            .map(|i| {
                let t = (i as f64) / (sr as f64);
                (0.45 * (TAU * 120.0 * t).sin()
                    + 0.25 * (TAU * 240.0 * t).sin()
                    + 0.12 * (TAU * 360.0 * t).sin()) as f32
            })
            .collect();
        let flat = estimate_pitch_swift_f0_from_pcm(&pcm, sr).expect("swift f0 flat");
        assert!(flat.len() >= 2 + 20 * 2);
        assert!((flat[0] - 0.016).abs() < 1e-6);
        assert_eq!(flat[1], 0.0);
        let n_frames = (flat.len() - 2) / 2;
        for f in 5..(n_frames - 5) {
            let f0 = flat[2 + f * 2];
            let conf = flat[2 + f * 2 + 1];
            assert!((f0 - 120.0).abs() < 2.5, "frame {f} f0={f0}");
            assert!(conf > 0.85, "frame {f} conf={conf}");
        }

        // Invalid inputs return None cleanly
        assert!(estimate_pitch_swift_f0_from_pcm(&[], sr).is_none());
        assert!(estimate_pitch_swift_f0_from_pcm(&pcm, 1000).is_none());

        // Offline denoise + streaming handle smoke
        let denoised = denoise_aux_pcm(&pcm, sr).expect("denoise 16k");
        assert_eq!(denoised.len(), pcm.len());
        let h = denoise_stream_create_48k();
        assert!(h > 0);
        let frame_out = denoise_stream_process_48k(h, &[0.0f32; 480]).expect("stream frame");
        assert_eq!(frame_out.len(), 480);
        denoise_stream_destroy_48k(h);
    }

    #[test]
    fn streaming_long_wav_vad_matches_full_pcm_segments() {
        // 42 s (> 36 s streaming threshold) @ 16 kHz exercises 2 chunks (30 s + 12 s) with 2 s overlap.
        let sr = 16_000u32;
        let dur_s = 42.0f64;
        let n = (sr as usize) * 42;
        let mut pcm = vec![0.0f32; n];
        // Two speech bursts: [5.0, 8.0] (chunk 1) and [33.0, 36.0] (chunk 2)
        for (i, slot) in pcm.iter_mut().enumerate() {
            let t = (i as f64) / (sr as f64);
            let in_burst = (5.0..=8.0).contains(&t) || (33.0..=36.0).contains(&t);
            if in_burst {
                *slot = (0.35 * (TAU * 180.0 * t).sin()
                    + 0.20 * (TAU * 360.0 * t).sin()
                    + 0.10 * (TAU * 720.0 * t).sin()) as f32;
            }
        }

        let mut b16 = Vec::with_capacity(pcm.len() * 2);
        for &s in &pcm {
            let val = (s * 32767.0).round().clamp(-32768.0, 32767.0) as i16;
            b16.extend_from_slice(&val.to_le_bytes());
        }
        let wav_path = temp_wav_path("streaming_long_vad_42s");
        write_wav_bytes(&wav_path, 1, 1, sr, 16, &b16, false);

        let full_json = detect_speech_vad_v2_from_pcm_json(&pcm, sr, "{}");
        let stream_json = detect_speech_vad_v2_from_wav_json(wav_path.to_str().unwrap(), "{}");
        let post_json = extract_vad_posteriors_v2_from_wav_json(wav_path.to_str().unwrap(), "{}");
        let _ = fs::remove_file(&wav_path);

        let fv: serde_json::Value = serde_json::from_str(&full_json).unwrap();
        let sv: serde_json::Value = serde_json::from_str(&stream_json).unwrap();
        let pv: serde_json::Value = serde_json::from_str(&post_json).unwrap();
        assert_eq!(fv["ok"], true);
        assert_eq!(sv["ok"], true);
        assert_eq!(pv["ok"], true);

        let f_segs = fv["segments"].as_array().unwrap();
        let s_segs = sv["segments"].as_array().unwrap();
        assert_eq!(f_segs.len(), s_segs.len(), "segment count mismatch: full={f_segs:?} stream={s_segs:?}");
        for (a, b) in f_segs.iter().zip(s_segs.iter()) {
            let ds = (a["startSec"].as_f64().unwrap() - b["startSec"].as_f64().unwrap()).abs();
            let de = (a["endSec"].as_f64().unwrap() - b["endSec"].as_f64().unwrap()).abs();
            assert!(ds < 0.05 && de < 0.05, "boundary drift: full={a:?} stream={b:?}");
        }
        assert_eq!(pv["numFrames"].as_u64().unwrap() as usize, (dur_s * 100.0).round() as usize);
    }
}
