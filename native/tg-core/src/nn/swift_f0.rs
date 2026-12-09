//! Pure-Rust zero-dependency `SwiftF0` (v0.3.0, MIT) neural pitch estimator over `.tgnn v3` FP16.
//!
//! Frontend:
//!   - Resamples arbitrary mono PCM to 16,000 Hz using `features::resample_to_16k` (when `sr != 16000`).
//!   - Computes 3-resolution STFT magnitudes (`n_fft = [1024, 2048, 512]`, `hop = 256` = 16 ms,
//!     periodic Hann windows, zero-padded center framing so frame `k` sits at `k * 256` samples).
//!   - Projects linear magnitudes onto 128 log-frequency triangular bins (`46.875 Hz .. 8000 Hz`)
//!     and applies `ln(x + 1e-8)`.
//!
//! Network:
//!   - BN-folded 2D harmonic residual CNN (12 trunk channels, 6 residual blocks with harmonic
//!     frequency dilations `d = 1, 17, 27, 40, 48, 2`) + projection head (`12 -> 4`, `95` pitch bins)
//!     + decoupled pitch (`4 -> 1`) and voicing-confidence (`4 -> 4 -> amax + mean_feat -> 16 -> 1`) heads.
//!   - Local 3-bin log-frequency softmax expectation decoding (`46.875 Hz .. 2093.75 Hz`) + silence gate.

use crate::nn::features::resample_to_16k;
use crate::nn::tgnn::{
    crc32_ieee, TgnnError, TgnnHeader, TGNN_ARCH_SWIFT_F0, TGNN_HEADER_BYTES, TGNN_MAGIC,
    TGNN_VERSION_V3, TGNN_WEIGHT_DTYPE_FP16, TGNN_WEIGHT_DTYPE_FP32,
};
use std::f64::consts::TAU;
use std::sync::{Arc, OnceLock};

pub const SWIFT_F0_SAMPLE_RATE: u32 = 16_000;
pub const SWIFT_F0_HOP_SAMPLES: usize = 256;
pub const SWIFT_F0_HOP_SEC: f64 = (SWIFT_F0_HOP_SAMPLES as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
pub const SWIFT_F0_META_BYTES: usize = 32;
pub const SWIFT_F0_LAYER_DESC_BYTES: usize = 24;

const ACT_RELU: u8 = 1;

const RES_NONE: u8 = 0;
const RES_PUSH_INPUT: u8 = 1;
const RES_POP_ADD_BEFORE_ACT: u8 = 2;
const RES_SAVE_PROJ: u8 = 3;
const RES_PITCH_HEAD: u8 = 4;
const RES_CONF_PROJ_AMAX: u8 = 5;
const RES_CONF_HEAD_1: u8 = 6;
const RES_CONF_HEAD_2: u8 = 7;

const FLAG_TIME_SYM: u8 = 1 << 0;

/// Streaming chunk windowing (matches upstream `swift_f0/core.py` for bounded peak RAM on long audio).
const WINDOW_FRAMES: usize = 1875;
const LEFT_FRAMES: usize = 11;
const LOOKAHEAD_FRAMES: usize = 10;

#[derive(Debug, Clone, Copy)]
pub struct SwiftF0Meta {
    pub windows: [usize; 3],
    pub n_log: usize,
    pub n_bins: usize,
    pub decode_win: usize,
    pub f_min_hz: f32,
    pub f_max_hz: f32,
    pub log_eps: f32,
    pub silence_peak: f32,
}

#[derive(Debug, Clone, Copy)]
pub struct LayerDesc2D {
    pub op_kind: u8,
    pub act_kind: u8,
    pub res_mode: u8,
    pub flags: u8,
    pub kf: usize,
    pub kt: usize,
    pub pad_f_top: usize,
    pub pad_f_bottom: usize,
    pub pad_t: usize,
    pub dil_f: usize,
    pub dil_t: usize,
    pub groups: usize,
    pub c_in: usize,
    pub c_out: usize,
    pub bias_idx: usize,
    pub weight_off: usize,
}

#[derive(Debug, Clone)]
struct ConvLayerF32 {
    desc: LayerDesc2D,
    /// Unpacked & time-symmetry-expanded weights `[c_out, c_in, kf, kt]`.
    weights: Vec<f32>,
    biases: Vec<f32>,
}

/// Output pitch track from `SwiftF0Net`.
#[derive(Debug, Clone)]
pub struct SwiftF0Track {
    pub hop_sec: f64,
    pub start_offset_sec: f64,
    pub f0_hz: Vec<f32>,
    pub confidence: Vec<f32>,
    pub model_tag: String,
}

/// Sparse row of a triangular linear-to-log frequency filterbank.
#[derive(Debug, Clone)]
struct SparseFilterbank {
    /// For each log bin `0..n_log`, a list of `(lin_bin, weight)`.
    rows: Vec<Vec<(usize, f32)>>,
}

/// Precomputed radix-2 Cooley-Tukey FFT plan in f64 (bit-reversal swap pairs + stage twiddles).
/// Shared across `SwiftF0Net` instances via `OnceLock` for standard STFT window sizes.
#[derive(Debug)]
struct FftPlanF64 {
    n: usize,
    bitrev_swaps: Vec<(usize, usize)>,
    /// For each stage with `len >= 8`: `(len, offset)` into `tw_re` / `tw_im`.
    stages: Vec<(usize, usize)>,
    tw_re: Vec<f64>,
    tw_im: Vec<f64>,
}

impl FftPlanF64 {
    fn new(n: usize) -> Self {
        debug_assert!(n.is_power_of_two());
        let mut bitrev_swaps = Vec::new();
        let mut j = 0usize;
        for i in 1..n {
            let mut bit = n >> 1;
            while j & bit != 0 {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if i < j {
                bitrev_swaps.push((i, j));
            }
        }

        let mut stages = Vec::new();
        let mut tw_re = Vec::new();
        let mut tw_im = Vec::new();
        let mut len = 8usize;
        while len <= n {
            let half = len >> 1;
            let off = tw_re.len();
            stages.push((len, off));
            let inv_len = -TAU / (len as f64);
            for k in 0..half {
                let (s, c) = (inv_len * (k as f64)).sin_cos();
                tw_re.push(c);
                tw_im.push(s);
            }
            len <<= 1;
        }

        Self {
            n,
            bitrev_swaps,
            stages,
            tw_re,
            tw_im,
        }
    }

    /// In-place radix-2 Cooley-Tukey FFT in f64 using precomputed swaps and twiddle tables.
    fn fft_inplace(&self, re: &mut [f64], im: &mut [f64]) {
        let n = self.n;
        debug_assert_eq!(re.len(), n);
        debug_assert_eq!(im.len(), n);
        if n <= 1 {
            return;
        }

        for &(i, j) in &self.bitrev_swaps {
            re.swap(i, j);
            im.swap(i, j);
        }

        // Stage len = 2: twiddle = (1, 0)
        for start in (0..n).step_by(2) {
            let ur = re[start];
            let ui = im[start];
            let vr = re[start + 1];
            let vi = im[start + 1];
            re[start] = ur + vr;
            im[start] = ui + vi;
            re[start + 1] = ur - vr;
            im[start + 1] = ui - vi;
        }

        // Stage len = 4: twiddles = (1, 0) and (0, -1)
        if n >= 4 {
            for start in (0..n).step_by(4) {
                let u0r = re[start];
                let u0i = im[start];
                let v0r = re[start + 2];
                let v0i = im[start + 2];
                re[start] = u0r + v0r;
                im[start] = u0i + v0i;
                re[start + 2] = u0r - v0r;
                im[start + 2] = u0i - v0i;

                let u1r = re[start + 1];
                let u1i = im[start + 1];
                let v1r = re[start + 3];
                let v1i = im[start + 3];
                re[start + 1] = u1r + v1i;
                im[start + 1] = u1i - v1r;
                re[start + 3] = u1r - v1i;
                im[start + 3] = u1i + v1r;
            }
        }

        // Stages len >= 8 with precomputed twiddles
        for &(len, off) in &self.stages {
            let half = len >> 1;
            let tw_r = &self.tw_re[off..off + half];
            let tw_i = &self.tw_im[off..off + half];
            for start in (0..n).step_by(len) {
                let (u_re, v_re) = re[start..start + len].split_at_mut(half);
                let (u_im, v_im) = im[start..start + len].split_at_mut(half);
                for k in 0..half {
                    let wr = tw_r[k];
                    let wi = tw_i[k];
                    let vr = v_re[k] * wr - v_im[k] * wi;
                    let vi = v_re[k] * wi + v_im[k] * wr;
                    let ur = u_re[k];
                    let ui = u_im[k];
                    u_re[k] = ur + vr;
                    u_im[k] = ui + vi;
                    v_re[k] = ur - vr;
                    v_im[k] = ui - vi;
                }
            }
        }
    }
}

fn cached_fft_plan(n: usize) -> Arc<FftPlanF64> {
    static PLAN_512: OnceLock<Arc<FftPlanF64>> = OnceLock::new();
    static PLAN_1024: OnceLock<Arc<FftPlanF64>> = OnceLock::new();
    static PLAN_2048: OnceLock<Arc<FftPlanF64>> = OnceLock::new();
    match n {
        512 => PLAN_512.get_or_init(|| Arc::new(FftPlanF64::new(512))).clone(),
        1024 => PLAN_1024.get_or_init(|| Arc::new(FftPlanF64::new(1024))).clone(),
        2048 => PLAN_2048.get_or_init(|| Arc::new(FftPlanF64::new(2048))).clone(),
        _ => Arc::new(FftPlanF64::new(n)),
    }
}

/// Reusable 3-buffer tensor arena + STFT scratchpad shared across all layers and chunks
/// during a `SwiftF0Net::forward_pcm` call, eliminating per-layer multi-MB heap churn.
struct SwiftF0Scratch {
    buf_a: Vec<f32>,
    buf_b: Vec<f32>,
    buf_c: Vec<f32>,
    feat_mean: Vec<f32>,
    pitch_logits: Vec<f32>,
    conf_logits: Vec<f32>,
    fft_re: Vec<f64>,
    fft_im: Vec<f64>,
    mag0: Vec<f32>,
    mag1: Vec<f32>,
}

impl SwiftF0Scratch {
    fn new(max_spatial_per_frame: usize, n_bins: usize, t_cap: usize, max_win: usize) -> Self {
        let tensor_cap = max_spatial_per_frame.saturating_mul(t_cap);
        Self {
            buf_a: Vec::with_capacity(tensor_cap),
            buf_b: Vec::with_capacity(tensor_cap),
            buf_c: Vec::with_capacity(tensor_cap),
            feat_mean: Vec::with_capacity(t_cap),
            pitch_logits: Vec::with_capacity(n_bins.saturating_mul(t_cap)),
            conf_logits: Vec::with_capacity(t_cap),
            fft_re: vec![0.0f64; max_win],
            fft_im: vec![0.0f64; max_win],
            mag0: vec![0.0f32; max_win / 2 + 1],
            mag1: vec![0.0f32; max_win / 2 + 1],
        }
    }
}

/// Zero-dependency read-only `SwiftF0` neural pitch detector (`Send + Sync`).
#[derive(Debug, Clone)]
pub struct SwiftF0Net {
    pub header: TgnnHeader,
    pub meta: SwiftF0Meta,
    layers: Vec<ConvLayerF32>,
    hann_windows: [Vec<f32>; 3],
    filterbanks: [SparseFilterbank; 3],
    fft_plans: [Arc<FftPlanF64>; 3],
    log_pitch_centers: Vec<f64>,
    max_spatial_per_frame: usize,
}

#[inline]
fn read_u16_le(bytes: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([bytes[off], bytes[off + 1]])
}

#[inline]
fn read_u32_le(bytes: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
}

#[inline]
fn read_f32_le(bytes: &[u8], off: usize) -> f32 {
    f32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
}

/// Exact IEEE 754 binary16 -> binary32 decoder (zero external crate dependency).
#[inline]
pub fn f16_to_f32(bits: u16) -> f32 {
    let sign = ((bits as u32) & 0x8000) << 16;
    let exp = ((bits >> 10) & 0x1F) as u32;
    let frac = (bits & 0x03FF) as u32;

    if exp == 0 {
        if frac == 0 {
            return f32::from_bits(sign);
        }
        // Subnormal: normalize mantissa
        let mut e: i32 = -14;
        let mut m = frac;
        while (m & 0x0400) == 0 {
            m <<= 1;
            e -= 1;
        }
        m &= 0x03FF;
        let f32_exp = ((e + 127) as u32) << 23;
        return f32::from_bits(sign | f32_exp | (m << 13));
    }
    if exp == 31 {
        let f32_frac = if frac == 0 { 0 } else { (frac << 13) | 0x0040_0000 };
        return f32::from_bits(sign | 0x7F80_0000 | f32_frac);
    }
    let f32_exp = (exp + 112) << 23;
    f32::from_bits(sign | f32_exp | (frac << 13))
}

fn build_periodic_hann(n: usize) -> Vec<f32> {
    let mut win = vec![0.0f32; n];
    let inv_n = 1.0 / (n as f64);
    for (k, slot) in win.iter_mut().enumerate() {
        *slot = (0.5 - 0.5 * (TAU * (k as f64) * inv_n).cos()) as f32;
    }
    win
}

fn build_log_centers(meta: &SwiftF0Meta) -> Vec<f64> {
    let eff_bpo = ((meta.n_bins - 1) as f64) / ((meta.f_max_hz as f64) / (meta.f_min_hz as f64)).log2();
    let mut centers = Vec::with_capacity(meta.n_log);
    for i in 0..meta.n_log {
        centers.push((meta.f_min_hz as f64) * 2.0_f64.powf((i as f64) / eff_bpo));
    }
    centers
}

fn build_sparse_logfreq_filterbank(n_fft: usize, sample_rate: u32, centers: &[f64]) -> SparseFilterbank {
    const HZ_GAP_FLOOR: f64 = 1e-9;
    let n_lin = n_fft / 2 + 1;
    let nyquist = (sample_rate as f64) / 2.0;
    let step_hz = nyquist / ((n_lin - 1) as f64);
    let n_log = centers.len();
    let mut rows = Vec::with_capacity(n_log);

    for i in 0..n_log {
        let fc = centers[i];
        let lo = if i > 0 {
            centers[i - 1]
        } else {
            fc * fc / centers[1]
        };
        let hi = if i + 1 < n_log {
            centers[i + 1]
        } else {
            fc * fc / centers[n_log - 2]
        };

        let mut entries: Vec<(usize, f64)> = Vec::new();
        let mut sum = 0.0f64;
        for k in 0..n_lin {
            let f = (k as f64) * step_hz;
            let up = (f - lo) / (fc - lo + HZ_GAP_FLOOR);
            let dn = (hi - f) / (hi - fc + HZ_GAP_FLOOR);
            let tri = up.min(dn).max(0.0);
            if tri > 0.0 {
                entries.push((k, tri));
                sum += tri;
            }
        }

        if sum < 1e-6 {
            let mut best_k = 0usize;
            let mut best_d = f64::INFINITY;
            for k in 0..n_lin {
                let d = ((k as f64) * step_hz - fc).abs();
                if d < best_d {
                    best_d = d;
                    best_k = k;
                }
            }
            rows.push(vec![(best_k, 1.0f32)]);
        } else {
            let inv_s = 1.0 / sum;
            rows.push(
                entries
                    .into_iter()
                    .map(|(k, v)| (k, (v * inv_s) as f32))
                    .collect(),
            );
        }
    }

    SparseFilterbank { rows }
}

/// Fill a windowed f64 frame with zero-padded boundary handling and a branchless interior fast path.
#[inline]
fn fill_windowed_frame(pcm: &[f32], win: &[f32], frame_origin: isize, dst: &mut [f64]) {
    let w = win.len();
    let n = pcm.len();
    debug_assert_eq!(dst.len(), w);
    if frame_origin >= 0 && (frame_origin as usize) + w <= n {
        let src = &pcm[frame_origin as usize..frame_origin as usize + w];
        for ((d, &s), &wv) in dst.iter_mut().zip(src.iter()).zip(win.iter()) {
            *d = (s * wv) as f64;
        }
        return;
    }

    let valid_start = (-frame_origin).max(0) as usize;
    let valid_end = (n as isize - frame_origin).clamp(0, w as isize) as usize;
    if valid_start > 0 {
        dst[..valid_start.min(w)].fill(0.0);
    }
    if valid_start < valid_end {
        let pcm_start = (frame_origin + valid_start as isize) as usize;
        let span = valid_end - valid_start;
        let src = &pcm[pcm_start..pcm_start + span];
        let win_s = &win[valid_start..valid_end];
        let dst_s = &mut dst[valid_start..valid_end];
        for ((d, &s), &wv) in dst_s.iter_mut().zip(src.iter()).zip(win_s.iter()) {
            *d = (s * wv) as f64;
        }
    }
    if valid_end < w {
        dst[valid_end..w].fill(0.0);
    }
}

#[inline]
fn conv2d_f_out(f_in: usize, desc: &LayerDesc2D) -> Option<usize> {
    let padded = f_in
        .checked_add(desc.pad_f_top)?
        .checked_add(desc.pad_f_bottom)?;
    let span = desc.dil_f.checked_mul(desc.kf.checked_sub(1)?)?;
    let f_out = padded.checked_sub(span)?;
    (f_out > 0).then_some(f_out)
}

impl SwiftF0Net {
    /// Parse and validate a `.tgnn v3` (`arch_id == 4`) SwiftF0 binary blob (verifying IEEE CRC32).
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, TgnnError> {
        let min_len = TGNN_HEADER_BYTES + SWIFT_F0_META_BYTES;
        if bytes.len() < min_len {
            return Err(TgnnError::InvalidLength {
                expected: min_len,
                actual: bytes.len(),
            });
        }
        if &bytes[0..4] != TGNN_MAGIC {
            return Err(TgnnError::InvalidMagic);
        }

        let version = read_u16_le(bytes, 4);
        if version != TGNN_VERSION_V3 {
            return Err(TgnnError::UnsupportedVersion(version));
        }
        let arch_id = read_u16_le(bytes, 6);
        if arch_id != TGNN_ARCH_SWIFT_F0 {
            return Err(TgnnError::UnsupportedArch(arch_id));
        }

        let sample_rate = read_u32_le(bytes, 8);
        let hop_samples = read_u16_le(bytes, 12);
        let in_dim = read_u16_le(bytes, 14);
        let out_dim = read_u16_le(bytes, 16);
        let hidden_dim = read_u16_le(bytes, 18);
        let num_layers = read_u16_le(bytes, 20);
        let weight_dtype = read_u16_le(bytes, 22);
        let weight_bytes = read_u32_le(bytes, 24);
        let channel_count = read_u32_le(bytes, 28);
        let crc32_expected = read_u32_le(bytes, 32);

        if sample_rate != SWIFT_F0_SAMPLE_RATE
            || hop_samples as usize != SWIFT_F0_HOP_SAMPLES
            || in_dim == 0
            || out_dim < 2
            || hidden_dim == 0
            || num_layers == 0
            || weight_bytes == 0
            || channel_count == 0
            || (weight_dtype != TGNN_WEIGHT_DTYPE_FP16 && weight_dtype != TGNN_WEIGHT_DTYPE_FP32)
        {
            return Err(TgnnError::InvalidDimensions);
        }

        let n_layers = num_layers as usize;
        let n_biases = channel_count as usize;
        let n_weight_bytes = weight_bytes as usize;

        let descs_off = TGNN_HEADER_BYTES + SWIFT_F0_META_BYTES;
        let descs_bytes = n_layers
            .checked_mul(SWIFT_F0_LAYER_DESC_BYTES)
            .ok_or(TgnnError::InvalidDimensions)?;
        let biases_off = descs_off
            .checked_add(descs_bytes)
            .ok_or(TgnnError::InvalidDimensions)?;
        let biases_bytes = n_biases
            .checked_mul(4)
            .ok_or(TgnnError::InvalidDimensions)?;
        let weights_off = biases_off
            .checked_add(biases_bytes)
            .ok_or(TgnnError::InvalidDimensions)?;
        let expected_total = weights_off
            .checked_add(n_weight_bytes)
            .ok_or(TgnnError::InvalidDimensions)?;
        if bytes.len() != expected_total {
            return Err(TgnnError::InvalidLength {
                expected: expected_total,
                actual: bytes.len(),
            });
        }

        let crc32_actual = crc32_ieee(&bytes[TGNN_HEADER_BYTES..]);
        if crc32_actual != crc32_expected {
            return Err(TgnnError::ChecksumMismatch {
                expected: crc32_expected,
                actual: crc32_actual,
            });
        }

        let tag_raw = &bytes[36..64];
        let tag_end = tag_raw.iter().position(|&b| b == 0).unwrap_or(tag_raw.len());
        let model_tag = String::from_utf8_lossy(&tag_raw[..tag_end]).into_owned();

        let header = TgnnHeader {
            version,
            arch_id,
            sample_rate,
            hop_samples,
            in_dim,
            out_dim,
            hidden_dim,
            num_layers,
            weight_bytes,
            channel_count,
            crc32_ieee: crc32_expected,
            model_tag,
        };

        // Parse 32-byte SwiftF0Meta
        let m = &bytes[TGNN_HEADER_BYTES..TGNN_HEADER_BYTES + SWIFT_F0_META_BYTES];
        let win0 = read_u16_le(m, 0) as usize;
        let win1 = read_u16_le(m, 2) as usize;
        let win2 = read_u16_le(m, 4) as usize;
        let n_log = read_u16_le(m, 6) as usize;
        let n_bins = read_u16_le(m, 8) as usize;
        let decode_win = read_u16_le(m, 10) as usize;
        let f_min_hz = read_f32_le(m, 12);
        let f_max_hz = read_f32_le(m, 16);
        let log_eps = read_f32_le(m, 20);
        let silence_peak = read_f32_le(m, 24);

        if win0 < 16
            || win1 < 16
            || win2 < 16
            || !win0.is_power_of_two()
            || !win1.is_power_of_two()
            || !win2.is_power_of_two()
            || n_log != in_dim as usize
            || n_bins != out_dim as usize
            || n_bins >= n_log
            || !f_min_hz.is_finite()
            || !f_max_hz.is_finite()
            || f_min_hz <= 0.0
            || f_max_hz <= f_min_hz
            || !log_eps.is_finite()
            || log_eps <= 0.0
        {
            return Err(TgnnError::InvalidDimensions);
        }

        let meta = SwiftF0Meta {
            windows: [win0, win1, win2],
            n_log,
            n_bins,
            decode_win,
            f_min_hz,
            f_max_hz,
            log_eps,
            silence_peak: if silence_peak.is_finite() && silence_peak >= 0.0 {
                silence_peak
            } else {
                1e-3
            },
        };

        // Read biases
        let mut all_biases = Vec::with_capacity(n_biases);
        for i in 0..n_biases {
            all_biases.push(read_f32_le(bytes, biases_off + i * 4));
        }

        let elem_bytes = if weight_dtype == TGNN_WEIGHT_DTYPE_FP16 {
            2usize
        } else {
            4usize
        };
        let w_blob = &bytes[weights_off..weights_off + n_weight_bytes];

        let mut layers = Vec::with_capacity(n_layers);
        for i in 0..n_layers {
            let off = descs_off + i * SWIFT_F0_LAYER_DESC_BYTES;
            let desc = LayerDesc2D {
                op_kind: bytes[off],
                act_kind: bytes[off + 1],
                res_mode: bytes[off + 2],
                flags: bytes[off + 3],
                kf: bytes[off + 4] as usize,
                kt: bytes[off + 5] as usize,
                pad_f_top: bytes[off + 6] as usize,
                pad_f_bottom: bytes[off + 7] as usize,
                pad_t: bytes[off + 8] as usize,
                dil_f: (bytes[off + 9] as usize).max(1),
                dil_t: (bytes[off + 10] as usize).max(1),
                groups: (bytes[off + 11] as usize).max(1),
                c_in: read_u16_le(bytes, off + 12) as usize,
                c_out: read_u16_le(bytes, off + 14) as usize,
                bias_idx: read_u32_le(bytes, off + 16) as usize,
                weight_off: read_u32_le(bytes, off + 20) as usize,
            };

            let bias_end = desc
                .bias_idx
                .checked_add(desc.c_out)
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            if desc.c_in == 0
                || desc.c_out == 0
                || desc.kf == 0
                || desc.kt == 0
                || desc.groups != 1
                || bias_end > n_biases
            {
                return Err(TgnnError::InvalidLayerDesc(i));
            }
            let expected_pad_t2 = desc
                .dil_t
                .checked_mul(desc.kt - 1)
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            if desc.pad_t.checked_mul(2) != Some(expected_pad_t2) {
                return Err(TgnnError::InvalidLayerDesc(i));
            }

            let is_sym = (desc.flags & FLAG_TIME_SYM) != 0;
            if is_sym && desc.kt % 2 == 0 {
                return Err(TgnnError::InvalidLayerDesc(i));
            }
            let kt_stored = if is_sym { desc.kt / 2 + 1 } else { desc.kt };
            let n_planes = desc
                .c_out
                .checked_mul(desc.c_in)
                .and_then(|v| v.checked_mul(desc.kf))
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            let n_stored = n_planes
                .checked_mul(kt_stored)
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            let byte_span = n_stored
                .checked_mul(elem_bytes)
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            let weight_end = desc
                .weight_off
                .checked_add(byte_span)
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            if weight_end > n_weight_bytes {
                return Err(TgnnError::InvalidLayerDesc(i));
            }

            let n_full = n_planes
                .checked_mul(desc.kt)
                .ok_or(TgnnError::InvalidLayerDesc(i))?;
            let mut w_full = vec![0.0f32; n_full];
            let mut src_pos = desc.weight_off;

            for p in 0..n_planes {
                let dst_base = p * desc.kt;
                if is_sym {
                    let mid = desc.kt / 2;
                    // Stored as [center_tap, right_1, ..., right_mid]
                    for j in 0..kt_stored {
                        let val = if weight_dtype == TGNN_WEIGHT_DTYPE_FP16 {
                            f16_to_f32(read_u16_le(w_blob, src_pos))
                        } else {
                            read_f32_le(w_blob, src_pos)
                        };
                        src_pos += elem_bytes;
                        if j == 0 {
                            w_full[dst_base + mid] = val;
                        } else {
                            w_full[dst_base + mid + j] = val;
                            w_full[dst_base + mid - j] = val;
                        }
                    }
                } else {
                    for dt in 0..desc.kt {
                        let val = if weight_dtype == TGNN_WEIGHT_DTYPE_FP16 {
                            f16_to_f32(read_u16_le(w_blob, src_pos))
                        } else {
                            read_f32_le(w_blob, src_pos)
                        };
                        src_pos += elem_bytes;
                        w_full[dst_base + dt] = val;
                    }
                }
            }

            let biases = all_biases[desc.bias_idx..desc.bias_idx + desc.c_out].to_vec();
            layers.push(ConvLayerF32 {
                desc,
                weights: w_full,
                biases,
            });
        }

        let centers = build_log_centers(&meta);
        // Match ONNX `torch.log(centers[:N_BINS].float().double())` bit-for-bit
        let log_pitch_centers: Vec<f64> = centers[..meta.n_bins]
            .iter()
            .map(|&hz| ((hz as f32) as f64).ln())
            .collect();

        let hann_windows = [
            build_periodic_hann(meta.windows[0]),
            build_periodic_hann(meta.windows[1]),
            build_periodic_hann(meta.windows[2]),
        ];
        let filterbanks = [
            build_sparse_logfreq_filterbank(meta.windows[0], sample_rate, &centers),
            build_sparse_logfreq_filterbank(meta.windows[1], sample_rate, &centers),
            build_sparse_logfreq_filterbank(meta.windows[2], sample_rate, &centers),
        ];
        let fft_plans = [
            cached_fft_plan(meta.windows[0]),
            cached_fft_plan(meta.windows[1]),
            cached_fft_plan(meta.windows[2]),
        ];

        let mut max_spatial_per_frame = 3usize
            .checked_mul(meta.n_log)
            .ok_or(TgnnError::InvalidDimensions)?;
        let mut sim_c = 3usize;
        let mut sim_f = meta.n_log;
        let mut res_state: Option<(usize, usize)> = None;
        let mut proj_c: Option<usize> = None;
        let mut conf_c: Option<usize> = None;
        let mut has_pitch_head = false;
        let mut has_conf_head_2 = false;
        for (i, layer) in layers.iter().enumerate() {
            let d = &layer.desc;
            match d.res_mode {
                RES_NONE => {
                    if d.c_in != sim_c {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let f_out = conv2d_f_out(sim_f, d).ok_or(TgnnError::InvalidLayerDesc(i))?;
                    let spatial = d
                        .c_out
                        .checked_mul(f_out)
                        .ok_or(TgnnError::InvalidLayerDesc(i))?;
                    max_spatial_per_frame = max_spatial_per_frame.max(spatial);
                    sim_c = d.c_out;
                    sim_f = f_out;
                }
                RES_PUSH_INPUT => {
                    if d.c_in != sim_c {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let f_out = conv2d_f_out(sim_f, d).ok_or(TgnnError::InvalidLayerDesc(i))?;
                    let spatial = d
                        .c_out
                        .checked_mul(f_out)
                        .ok_or(TgnnError::InvalidLayerDesc(i))?;
                    max_spatial_per_frame = max_spatial_per_frame.max(spatial);
                    res_state = Some((sim_c, sim_f));
                    sim_c = d.c_out;
                    sim_f = f_out;
                }
                RES_POP_ADD_BEFORE_ACT => {
                    if d.c_in != sim_c {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let f_out = conv2d_f_out(sim_f, d).ok_or(TgnnError::InvalidLayerDesc(i))?;
                    match res_state.take() {
                        Some((rc, rf)) if rc == d.c_out && rf == f_out => {}
                        _ => return Err(TgnnError::InvalidLayerDesc(i)),
                    }
                    let spatial = d
                        .c_out
                        .checked_mul(f_out)
                        .ok_or(TgnnError::InvalidLayerDesc(i))?;
                    max_spatial_per_frame = max_spatial_per_frame.max(spatial);
                    sim_c = d.c_out;
                    sim_f = f_out;
                }
                RES_SAVE_PROJ => {
                    if d.c_in != sim_c {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let slice_f = (meta.n_bins + 1).min(sim_f);
                    let f_out = conv2d_f_out(slice_f, d).ok_or(TgnnError::InvalidLayerDesc(i))?;
                    if f_out < meta.n_bins {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let spatial = d
                        .c_out
                        .checked_mul(f_out)
                        .ok_or(TgnnError::InvalidLayerDesc(i))?;
                    max_spatial_per_frame = max_spatial_per_frame.max(spatial);
                    proj_c = Some(d.c_out);
                    sim_c = d.c_out;
                    sim_f = meta.n_bins;
                }
                RES_PITCH_HEAD => {
                    if proj_c != Some(d.c_in) || d.c_out != 1 {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let f_out = conv2d_f_out(meta.n_bins, d).ok_or(TgnnError::InvalidLayerDesc(i))?;
                    if f_out != meta.n_bins {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    has_pitch_head = true;
                }
                RES_CONF_PROJ_AMAX => {
                    if proj_c != Some(d.c_in) {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    let f_out = conv2d_f_out(meta.n_bins, d).ok_or(TgnnError::InvalidLayerDesc(i))?;
                    let spatial = d
                        .c_out
                        .checked_mul(f_out)
                        .ok_or(TgnnError::InvalidLayerDesc(i))?;
                    let conf_out = d
                        .c_out
                        .checked_add(1)
                        .ok_or(TgnnError::InvalidLayerDesc(i))?;
                    max_spatial_per_frame = max_spatial_per_frame.max(spatial).max(conf_out);
                    conf_c = Some(conf_out);
                }
                RES_CONF_HEAD_1 => {
                    if conf_c != Some(d.c_in) || d.kf != 1 {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    max_spatial_per_frame = max_spatial_per_frame.max(d.c_out);
                    conf_c = Some(d.c_out);
                }
                RES_CONF_HEAD_2 => {
                    if conf_c != Some(d.c_in) || d.kf != 1 || d.c_out != 1 {
                        return Err(TgnnError::InvalidLayerDesc(i));
                    }
                    has_conf_head_2 = true;
                }
                _ => return Err(TgnnError::InvalidLayerDesc(i)),
            }
        }
        if !has_pitch_head || !has_conf_head_2 {
            return Err(TgnnError::InvalidDimensions);
        }

        Ok(Self {
            header,
            meta,
            layers,
            hann_windows,
            filterbanks,
            fft_plans,
            log_pitch_centers,
            max_spatial_per_frame,
        })
    }

    /// Estimate F0 and voicing confidence from arbitrary sample-rate mono PCM.
    /// Frame `k` has timestamp `start_offset_sec + k * 0.016` (16 ms hop).
    pub fn forward_pcm(
        &self,
        samples: &[f32],
        sample_rate: u32,
        start_offset_sec: f64,
    ) -> SwiftF0Track {
        let safe_offset = if start_offset_sec.is_finite() {
            start_offset_sec
        } else {
            0.0
        };
        if samples.is_empty() || sample_rate < 4000 {
            return SwiftF0Track {
                hop_sec: SWIFT_F0_HOP_SEC,
                start_offset_sec: safe_offset,
                f0_hz: Vec::new(),
                confidence: Vec::new(),
                model_tag: self.header.model_tag.clone(),
            };
        }

        // Preserve exact 16 kHz PCM (cleaning non-finite samples without DC shift when already 16 kHz),
        // or resample via Hann-Sinc when sample_rate != 16,000.
        let owned_16k: Vec<f32>;
        let pcm_16k: &[f32] = if sample_rate == SWIFT_F0_SAMPLE_RATE {
            if samples.iter().all(|s| s.is_finite()) {
                samples
            } else {
                owned_16k = samples
                    .iter()
                    .map(|&s| if s.is_finite() { s } else { 0.0 })
                    .collect();
                &owned_16k
            }
        } else {
            owned_16k = resample_to_16k(samples, sample_rate);
            &owned_16k
        };

        if pcm_16k.is_empty() {
            return SwiftF0Track {
                hop_sec: SWIFT_F0_HOP_SEC,
                start_offset_sec: safe_offset,
                f0_hz: Vec::new(),
                confidence: Vec::new(),
                model_tag: self.header.model_tag.clone(),
            };
        }

        let total_frames = (pcm_16k.len() / SWIFT_F0_HOP_SAMPLES).max(1);
        let max_win = self.meta.windows[0]
            .max(self.meta.windows[1])
            .max(self.meta.windows[2]);
        let t_cap = total_frames.min(WINDOW_FRAMES + LEFT_FRAMES + LOOKAHEAD_FRAMES);
        let mut scratch = SwiftF0Scratch::new(
            self.max_spatial_per_frame,
            self.meta.n_bins,
            t_cap,
            max_win,
        );

        if total_frames <= WINDOW_FRAMES {
            let (f0_hz, confidence) = self.forward_chunk_16k(pcm_16k, &mut scratch);
            return SwiftF0Track {
                hop_sec: SWIFT_F0_HOP_SEC,
                start_offset_sec: safe_offset,
                f0_hz,
                confidence,
                model_tag: self.header.model_tag.clone(),
            };
        }

        let mut all_f0 = Vec::with_capacity(total_frames);
        let mut all_conf = Vec::with_capacity(total_frames);
        let mut start = 0usize;
        while start < total_frames {
            let end = (start + WINDOW_FRAMES).min(total_frames);
            let left = start.saturating_sub(LEFT_FRAMES);
            let sample_start = left * SWIFT_F0_HOP_SAMPLES;
            let chunk = if end < total_frames {
                let sample_end = ((end + LOOKAHEAD_FRAMES) * SWIFT_F0_HOP_SAMPLES).min(pcm_16k.len());
                &pcm_16k[sample_start..sample_end]
            } else {
                &pcm_16k[sample_start..]
            };
            let (chunk_f0, chunk_conf) = self.forward_chunk_16k(chunk, &mut scratch);
            let keep_lo = start - left;
            let keep_hi = (end - left).min(chunk_f0.len());
            if keep_lo < keep_hi {
                all_f0.extend_from_slice(&chunk_f0[keep_lo..keep_hi]);
                all_conf.extend_from_slice(&chunk_conf[keep_lo..keep_hi]);
            }
            start = end;
        }

        SwiftF0Track {
            hop_sec: SWIFT_F0_HOP_SEC,
            start_offset_sec: safe_offset,
            f0_hz: all_f0,
            confidence: all_conf,
            model_tag: self.header.model_tag.clone(),
        }
    }

    /// Extract `[3, n_log, T]` multi-resolution log-frequency spectrogram from 16 kHz mono PCM
    /// directly into `scratch.buf_a`, using cached FFT plans and dual-real-frame-packed complex FFT
    /// (2 real frames per complex FFT, maintaining full f64 precision below `SPEC_LOG_FLOOR = 1e-8`).
    fn extract_features_16k_into(&self, pcm_16k: &[f32], scratch: &mut SwiftF0Scratch) -> usize {
        let t_len = (pcm_16k.len() / SWIFT_F0_HOP_SAMPLES).max(1);
        let n_log = self.meta.n_log;
        let log_eps = self.meta.log_eps;
        let feat_len = 3 * n_log * t_len;
        scratch.buf_a.resize(feat_len, 0.0);
        let feat = &mut scratch.buf_a[..feat_len];

        for ch in 0..3 {
            let w = self.meta.windows[ch];
            let half_w = (w / 2) as isize;
            let half = w / 2;
            let n_lin = half + 1;
            let win = &self.hann_windows[ch];
            let fb = &self.filterbanks[ch];
            let plan = &self.fft_plans[ch];
            let ch_base = ch * n_log * t_len;

            let re_slice = &mut scratch.fft_re[..w];
            let im_slice = &mut scratch.fft_im[..w];
            let mag0 = &mut scratch.mag0[..n_lin];
            let mag1 = &mut scratch.mag1[..n_lin];

            let mut t = 0usize;
            while t + 1 < t_len {
                let origin0 = (t * SWIFT_F0_HOP_SAMPLES) as isize - half_w;
                let origin1 = ((t + 1) * SWIFT_F0_HOP_SAMPLES) as isize - half_w;
                fill_windowed_frame(pcm_16k, win, origin0, re_slice);
                fill_windowed_frame(pcm_16k, win, origin1, im_slice);

                plan.fft_inplace(re_slice, im_slice);

                // Unpack two real-signal spectra from Z = DFT(x0 + i*x1):
                //   X0[k] = 0.5 * (Z[k] + conj(Z[N-k]))
                //   X1[k] = -0.5i * (Z[k] - conj(Z[N-k]))
                mag0[0] = re_slice[0].abs() as f32;
                mag1[0] = im_slice[0].abs() as f32;
                if half > 0 {
                    mag0[half] = re_slice[half].abs() as f32;
                    mag1[half] = im_slice[half].abs() as f32;
                }
                for k in 1..half {
                    let nk = w - k;
                    let zr_k = re_slice[k];
                    let zi_k = im_slice[k];
                    let zr_nk = re_slice[nk];
                    let zi_nk = im_slice[nk];

                    let x0_r = 0.5 * (zr_k + zr_nk);
                    let x0_i = 0.5 * (zi_k - zi_nk);
                    mag0[k] = (x0_r * x0_r + x0_i * x0_i).sqrt() as f32;

                    let x1_r = 0.5 * (zi_k + zi_nk);
                    let x1_i = 0.5 * (zr_nk - zr_k);
                    mag1[k] = (x1_r * x1_r + x1_i * x1_i).sqrt() as f32;
                }

                for (f, row) in fb.rows.iter().enumerate() {
                    let mut acc0 = 0.0f32;
                    let mut acc1 = 0.0f32;
                    for &(lin_bin, coeff) in row {
                        acc0 += mag0[lin_bin] * coeff;
                        acc1 += mag1[lin_bin] * coeff;
                    }
                    let row_off = ch_base + f * t_len;
                    feat[row_off + t] = (acc0 + log_eps).ln();
                    feat[row_off + t + 1] = (acc1 + log_eps).ln();
                }

                t += 2;
            }

            // Odd trailing frame (if t_len is odd)
            if t < t_len {
                let origin = (t * SWIFT_F0_HOP_SAMPLES) as isize - half_w;
                fill_windowed_frame(pcm_16k, win, origin, re_slice);
                im_slice.fill(0.0);

                plan.fft_inplace(re_slice, im_slice);

                for k in 0..n_lin {
                    let r = re_slice[k];
                    let imv = im_slice[k];
                    mag0[k] = (r * r + imv * imv).sqrt() as f32;
                }

                for (f, row) in fb.rows.iter().enumerate() {
                    let mut acc = 0.0f32;
                    for &(lin_bin, coeff) in row {
                        acc += mag0[lin_bin] * coeff;
                    }
                    feat[ch_base + f * t_len + t] = (acc + log_eps).ln();
                }
            }
        }

        t_len
    }

    /// Run single contiguous chunk of 16 kHz PCM using the 3-buffer reusable arena in `scratch`
    /// and return `(f0_hz, confidence)` of length `T`.
    fn forward_chunk_16k(
        &self,
        pcm_16k: &[f32],
        scratch: &mut SwiftF0Scratch,
    ) -> (Vec<f32>, Vec<f32>) {
        let t_len = self.extract_features_16k_into(pcm_16k, scratch);
        let n_log = self.meta.n_log;
        let n_bins = self.meta.n_bins;

        // Per-frame mean over channels & log-freq bins: `[1, T]` (used by confidence head)
        let inv_cf = 1.0f32 / ((3 * n_log) as f32);
        scratch.feat_mean.clear();
        scratch.feat_mean.resize(t_len, 0.0);
        {
            let feat = &scratch.buf_a[..3 * n_log * t_len];
            let feat_mean = &mut scratch.feat_mean[..t_len];
            for cf in 0..(3 * n_log) {
                let row = &feat[cf * t_len..(cf + 1) * t_len];
                for (m, &v) in feat_mean.iter_mut().zip(row.iter()) {
                    *m += v;
                }
            }
            for v in feat_mean.iter_mut() {
                *v *= inv_cf;
            }
        }

        // Arena buffer roles:
        //   - Trunk phase: `buf_a` = current activation, `buf_b` = scratch output, `buf_c` = saved residual
        //   - Head phase:  `buf_c` = `saved_proj`, `buf_a` = conv2d/conv1d scratch, `buf_b` = `conf_buf`
        let mut cur_f = n_log;
        scratch.pitch_logits.clear();
        scratch.pitch_logits.resize(n_bins * t_len, 0.0);
        scratch.conf_logits.clear();
        scratch.conf_logits.resize(t_len, 0.0);

        for layer in &self.layers {
            let d = &layer.desc;
            match d.res_mode {
                RES_NONE => {
                    let f_out = conv2d_f_out(cur_f, d).unwrap_or(cur_f);
                    let in_len = d.c_in * cur_f * t_len;
                    let out_len = d.c_out * f_out * t_len;
                    scratch.buf_b.resize(out_len, 0.0);
                    run_conv2d_into(
                        &scratch.buf_a[..in_len],
                        &mut scratch.buf_b[..out_len],
                        d.c_in,
                        cur_f,
                        cur_f,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                        None,
                    );
                    std::mem::swap(&mut scratch.buf_a, &mut scratch.buf_b);
                    cur_f = f_out;
                }
                RES_PUSH_INPUT => {
                    // Zero-copy residual push: compute into `buf_b`, then rotate
                    // (`buf_c` <- old `buf_a` as saved_res, `buf_a` <- new `buf_b` as cur).
                    let f_out = conv2d_f_out(cur_f, d).unwrap_or(cur_f);
                    let in_len = d.c_in * cur_f * t_len;
                    let out_len = d.c_out * f_out * t_len;
                    scratch.buf_b.resize(out_len, 0.0);
                    run_conv2d_into(
                        &scratch.buf_a[..in_len],
                        &mut scratch.buf_b[..out_len],
                        d.c_in,
                        cur_f,
                        cur_f,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                        None,
                    );
                    std::mem::swap(&mut scratch.buf_a, &mut scratch.buf_c);
                    std::mem::swap(&mut scratch.buf_a, &mut scratch.buf_b);
                    cur_f = f_out;
                }
                RES_POP_ADD_BEFORE_ACT => {
                    let f_out = conv2d_f_out(cur_f, d).unwrap_or(cur_f);
                    let in_len = d.c_in * cur_f * t_len;
                    let out_len = d.c_out * f_out * t_len;
                    scratch.buf_b.resize(out_len, 0.0);
                    run_conv2d_into(
                        &scratch.buf_a[..in_len],
                        &mut scratch.buf_b[..out_len],
                        d.c_in,
                        cur_f,
                        cur_f,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                        Some(&scratch.buf_c[..out_len]),
                    );
                    std::mem::swap(&mut scratch.buf_a, &mut scratch.buf_b);
                    cur_f = f_out;
                }
                RES_SAVE_PROJ => {
                    // Read first `n_bins + 1` frequency bins (`96`) directly via `f_in_stride = cur_f`
                    // with zero intermediate slice allocation, writing `saved_proj` into `buf_c`.
                    let slice_f = (n_bins + 1).min(cur_f);
                    let f_out = conv2d_f_out(slice_f, d).unwrap_or(n_bins);
                    let in_len = d.c_in * cur_f * t_len;
                    let out_len = d.c_out * f_out * t_len;
                    scratch.buf_c.resize(out_len, 0.0);
                    run_conv2d_into(
                        &scratch.buf_a[..in_len],
                        &mut scratch.buf_c[..out_len],
                        d.c_in,
                        slice_f,
                        cur_f,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                        None,
                    );
                    cur_f = n_bins;
                }
                RES_PITCH_HEAD => {
                    let f_out = conv2d_f_out(cur_f, d).unwrap_or(n_bins);
                    let in_len = d.c_in * cur_f * t_len;
                    let out_len = d.c_out * f_out * t_len;
                    scratch.pitch_logits.resize(out_len, 0.0);
                    run_conv2d_into(
                        &scratch.buf_c[..in_len],
                        &mut scratch.pitch_logits[..out_len],
                        d.c_in,
                        cur_f,
                        cur_f,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                        None,
                    );
                }
                RES_CONF_PROJ_AMAX => {
                    let f_out = conv2d_f_out(cur_f, d).unwrap_or(cur_f);
                    let in_len = d.c_in * cur_f * t_len;
                    let c_proj_len = d.c_out * f_out * t_len;
                    scratch.buf_a.resize(c_proj_len, 0.0);
                    run_conv2d_into(
                        &scratch.buf_c[..in_len],
                        &mut scratch.buf_a[..c_proj_len],
                        d.c_in,
                        cur_f,
                        cur_f,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                        None,
                    );
                    // ReduceMax over frequency axis (`f_out`), then concat `feat_mean` -> `[c_out + 1, T]` in `buf_b`
                    let c_out = d.c_out;
                    let conf_len = (c_out + 1) * t_len;
                    scratch.buf_b.resize(conf_len, 0.0);
                    let c_proj = &scratch.buf_a[..c_proj_len];
                    let conf_buf = &mut scratch.buf_b[..conf_len];
                    for co in 0..c_out {
                        let dst = &mut conf_buf[co * t_len..(co + 1) * t_len];
                        dst.fill(f32::NEG_INFINITY);
                        for f in 0..f_out {
                            let src = &c_proj[(co * f_out + f) * t_len..(co * f_out + f + 1) * t_len];
                            for (dv, &sv) in dst.iter_mut().zip(src.iter()) {
                                if sv > *dv {
                                    *dv = sv;
                                }
                            }
                        }
                    }
                    conf_buf[c_out * t_len..(c_out + 1) * t_len]
                        .copy_from_slice(&scratch.feat_mean[..t_len]);
                }
                RES_CONF_HEAD_1 => {
                    let in_len = d.c_in * t_len;
                    let out_len = d.c_out * t_len;
                    scratch.buf_a.resize(out_len, 0.0);
                    run_conv1d_into(
                        &scratch.buf_b[..in_len],
                        &mut scratch.buf_a[..out_len],
                        d.c_in,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                    );
                    std::mem::swap(&mut scratch.buf_a, &mut scratch.buf_b);
                }
                RES_CONF_HEAD_2 => {
                    let in_len = d.c_in * t_len;
                    let out_len = d.c_out * t_len;
                    scratch.conf_logits.resize(out_len, 0.0);
                    run_conv1d_into(
                        &scratch.buf_b[..in_len],
                        &mut scratch.conf_logits[..out_len],
                        d.c_in,
                        t_len,
                        d,
                        &layer.weights,
                        &layer.biases,
                    );
                }
                _ => {}
            }
        }

        // Decode pitch_logits `[n_bins, T]` (channel-major: bin `b`, frame `t` at `b * t_len + t`)
        let pitch_logits = &scratch.pitch_logits[..n_bins * t_len];
        let conf_logits = &scratch.conf_logits[..t_len];
        let decode_win = self.meta.decode_win as isize;
        let silence_peak = self.meta.silence_peak;
        let mut f0_hz = vec![0.0f32; t_len];
        let mut confidence = vec![0.0f32; t_len];

        for t in 0..t_len {
            let mut best_b = 0usize;
            let mut best_v = f32::NEG_INFINITY;
            for b in 0..n_bins {
                let v = pitch_logits[b * t_len + t];
                if v > best_v {
                    best_v = v;
                    best_b = b;
                }
            }

            // Local softmax in f64 over `[best_b - decode_win ..= best_b + decode_win]`
            let mut sum_exp = 0.0f64;
            let mut weighted_log_f = 0.0f64;
            let max_v = best_v as f64;
            for off in -decode_win..=decode_win {
                let idx = (best_b as isize) + off;
                if idx >= 0 && (idx as usize) < n_bins {
                    let ui = idx as usize;
                    let w = ((pitch_logits[ui * t_len + t] as f64) - max_v).exp();
                    sum_exp += w;
                    weighted_log_f += w * self.log_pitch_centers[ui];
                }
            }
            let pitch = if sum_exp > 0.0 && weighted_log_f.is_finite() {
                (weighted_log_f / sum_exp).exp() as f32
            } else {
                self.meta.f_min_hz
            };
            f0_hz[t] = pitch.clamp(self.meta.f_min_hz, self.meta.f_max_hz);

            // Voicing confidence with digital-silence peak gate (`swift_f0/core.py:187`)
            let hop_slice = if pcm_16k.len() >= SWIFT_F0_HOP_SAMPLES {
                let s0 = t * SWIFT_F0_HOP_SAMPLES;
                let s1 = (s0 + SWIFT_F0_HOP_SAMPLES).min(pcm_16k.len());
                &pcm_16k[s0..s1]
            } else {
                pcm_16k
            };
            let mut peak = 0.0f32;
            for &s in hop_slice {
                let a = s.abs();
                if a > peak {
                    peak = a;
                }
            }
            if peak < silence_peak {
                confidence[t] = 0.0;
            } else {
                let logit = conf_logits[t] as f64;
                let sig = (1.0 / (1.0 + (-logit).exp())) as f32;
                confidence[t] = if sig.is_finite() {
                    sig.clamp(0.0, 1.0)
                } else {
                    0.0
                };
            }
        }

        (f0_hz, confidence)
    }
}

/// 2D convolution writing directly into caller-owned `out` (`[c_out, f_out, t_len]`) with optional
/// residual add before activation and configurable input frequency stride `f_in_stride`.
#[allow(clippy::too_many_arguments)]
fn run_conv2d_into(
    inp: &[f32],
    out: &mut [f32],
    c_in: usize,
    f_in: usize,
    f_in_stride: usize,
    t_len: usize,
    desc: &LayerDesc2D,
    weights: &[f32],
    biases: &[f32],
    residual: Option<&[f32]>,
) {
    let c_out = desc.c_out;
    let kf = desc.kf;
    let kt = desc.kt;
    let pad_f_top = desc.pad_f_top as isize;
    let pad_t = desc.pad_t as isize;
    let dil_f = desc.dil_f as isize;
    let dil_t = desc.dil_t as isize;

    let f_out = match conv2d_f_out(f_in, desc) {
        Some(v) => v,
        None => return,
    };
    let t_out = t_len + 2 * desc.pad_t - desc.dil_t * (kt - 1);
    debug_assert_eq!(t_out, t_len);
    debug_assert_eq!(out.len(), c_out * f_out * t_len);

    for co in 0..c_out {
        let b = biases[co];
        let start = co * f_out * t_len;
        out[start..start + f_out * t_len].fill(b);
    }

    let f_in_i = f_in as isize;
    let t_len_i = t_len as isize;
    let w_co_stride = c_in * kf * kt;
    let w_ci_stride = kf * kt;

    for co in 0..c_out {
        let w_co = co * w_co_stride;
        let out_co = co * f_out * t_len;
        for ci in 0..c_in {
            let w_ci = w_co + ci * w_ci_stride;
            let in_ci = ci * f_in_stride * t_len;
            for df in 0..kf {
                let df_off = (df as isize) * dil_f - pad_f_top;
                let w_df = w_ci + df * kt;
                // Valid output f range where `0 <= f_out + df_off < f_in`
                let fo_lo = (-df_off).max(0) as usize;
                let fo_hi = (f_in_i - df_off).min(f_out as isize).max(0) as usize;
                if fo_lo >= fo_hi {
                    continue;
                }
                for dt in 0..kt {
                    let w_val = weights[w_df + dt];
                    if w_val == 0.0 {
                        continue;
                    }
                    let dt_off = (dt as isize) * dil_t - pad_t;
                    let to_lo = (-dt_off).max(0) as usize;
                    let to_hi = (t_len_i - dt_off).min(t_len_i).max(0) as usize;
                    if to_lo >= to_hi {
                        continue;
                    }
                    let span = to_hi - to_lo;
                    let ti_lo = (to_lo as isize + dt_off) as usize;
                    for fo in fo_lo..fo_hi {
                        let fi = (fo as isize + df_off) as usize;
                        let dst =
                            &mut out[out_co + fo * t_len + to_lo..out_co + fo * t_len + to_lo + span];
                        let src =
                            &inp[in_ci + fi * t_len + ti_lo..in_ci + fi * t_len + ti_lo + span];
                        for (dv, &sv) in dst.iter_mut().zip(src.iter()) {
                            *dv += w_val * sv;
                        }
                    }
                }
            }
        }
    }

    if let Some(res) = residual {
        debug_assert_eq!(res.len(), out.len());
        if desc.act_kind == ACT_RELU {
            for (o, &r) in out.iter_mut().zip(res.iter()) {
                let v = *o + r;
                *o = if v > 0.0 { v } else { 0.0 };
            }
        } else {
            for (o, &r) in out.iter_mut().zip(res.iter()) {
                *o += r;
            }
        }
    } else if desc.act_kind == ACT_RELU {
        for o in out.iter_mut() {
            if *o < 0.0 {
                *o = 0.0;
            }
        }
    }
}

/// 1D convolution writing directly into caller-owned `out` (`[c_out, t_len]`).
fn run_conv1d_into(
    inp: &[f32],
    out: &mut [f32],
    c_in: usize,
    t_len: usize,
    desc: &LayerDesc2D,
    weights: &[f32],
    biases: &[f32],
) {
    let c_out = desc.c_out;
    let kt = desc.kt;
    let pad_t = desc.pad_t as isize;
    let dil_t = desc.dil_t as isize;
    let t_len_i = t_len as isize;
    debug_assert_eq!(out.len(), c_out * t_len);

    for co in 0..c_out {
        out[co * t_len..(co + 1) * t_len].fill(biases[co]);
    }

    for co in 0..c_out {
        let dst_all = &mut out[co * t_len..(co + 1) * t_len];
        for ci in 0..c_in {
            let src_all = &inp[ci * t_len..(ci + 1) * t_len];
            let w_base = (co * c_in + ci) * kt;
            for dt in 0..kt {
                let w_val = weights[w_base + dt];
                if w_val == 0.0 {
                    continue;
                }
                let dt_off = (dt as isize) * dil_t - pad_t;
                let to_lo = (-dt_off).max(0) as usize;
                let to_hi = (t_len_i - dt_off).min(t_len_i).max(0) as usize;
                if to_lo >= to_hi {
                    continue;
                }
                let span = to_hi - to_lo;
                let ti_lo = (to_lo as isize + dt_off) as usize;
                let dst = &mut dst_all[to_lo..to_lo + span];
                let src = &src_all[ti_lo..ti_lo + span];
                for (dv, &sv) in dst.iter_mut().zip(src.iter()) {
                    *dv += w_val * sv;
                }
            }
        }
    }

    if desc.act_kind == ACT_RELU {
        for o in out.iter_mut() {
            if *o < 0.0 {
                *o = 0.0;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::nn::{builtin_swift_f0_net, BUILTIN_SWIFTF0_BYTES};

    // Exact golden reference vectors from `tools/export_swift_f0_tgnn.py` (FP32 ONNX graph).
    const GOLDEN_CLEAN_220_F0: [f64; 31] = [
        220.93838, 220.979826, 220.319171, 219.82436, 220.52598, 220.316433, 220.585795,
        220.681937, 220.730034, 220.696149, 220.728936, 220.692308, 220.717102, 220.717101,
        220.692308, 220.728936, 220.684171, 220.717536, 220.684849, 220.689695, 220.689471,
        220.683648, 220.712035, 220.692583, 220.694492, 220.591483, 220.326206, 220.293611,
        220.438519, 220.128108, 221.344413,
    ];
    const GOLDEN_CLEAN_220_CONF: [f64; 31] = [
        0.00274, 0.775483, 0.935148, 0.923693, 0.908472, 0.951015, 0.964306, 0.974117, 0.974911,
        0.976651, 0.975703, 0.976238, 0.975776, 0.975776, 0.976238, 0.975788, 0.976774, 0.975256,
        0.976248, 0.974371, 0.975697, 0.973843, 0.975199, 0.97358, 0.97336, 0.966588, 0.961176,
        0.943679, 0.959208, 0.927084, 0.03466,
    ];

    const GOLDEN_LOW_60_F0: [f64; 31] = [
        60.767774, 59.329961, 59.723326, 59.886618, 59.964348, 60.110047, 60.101119, 60.097097,
        60.055909, 60.03247, 60.00444, 59.980455, 59.980971, 59.980971, 59.980455, 60.004441,
        60.033715, 60.062309, 60.090284, 60.113271, 60.14179, 60.165079, 60.18882, 60.197415,
        60.206558, 60.195895, 60.133399, 60.037997, 59.887276, 59.131956, 60.205148,
    ];
    const GOLDEN_LOW_60_CONF: [f64; 31] = [
        0.019945, 0.953016, 0.990048, 0.988467, 0.987068, 0.988201, 0.989949, 0.990598, 0.990871,
        0.990911, 0.990643, 0.990029, 0.990259, 0.990259, 0.990029, 0.99076, 0.991348, 0.99169,
        0.992271, 0.992551, 0.992974, 0.993428, 0.993801, 0.994404, 0.994346, 0.993319, 0.993751,
        0.993442, 0.988071, 0.853633, 0.008806,
    ];

    const GOLDEN_SWEEP_F0: [f64; 31] = [
        2057.184838, 57.819187, 63.228832, 66.618362, 70.836594, 75.684626, 81.311238, 87.221483,
        93.829998, 99.66315, 106.185281, 113.733719, 122.386285, 130.510282, 139.588221,
        147.906211, 158.466032, 169.505408, 181.950417, 194.765529, 207.687004, 222.574541,
        238.103545, 253.050945, 271.543565, 292.017274, 312.219861, 334.711899, 356.927907,
        372.645278, 411.084982,
    ];
    const GOLDEN_SWEEP_CONF: [f64; 31] = [
        0.001586, 0.076626, 0.622261, 0.848498, 0.912191, 0.945258, 0.949917, 0.955383, 0.959105,
        0.969308, 0.975657, 0.976196, 0.968885, 0.955275, 0.964316, 0.947547, 0.945064, 0.943077,
        0.929976, 0.919096, 0.915971, 0.90652, 0.903622, 0.85603, 0.794982, 0.814541, 0.826848,
        0.76061, 0.807824, 0.68475, 0.00801,
    ];

    const GOLDEN_NOISY_150_F0: [f64; 31] = [
        151.368166, 150.505236, 150.310204, 149.87955, 149.916623, 150.341449, 150.781946,
        150.69174, 150.561857, 150.422051, 150.578503, 150.407137, 150.500076, 149.894914,
        149.750306, 149.934634, 149.903586, 149.963435, 150.358517, 150.481198, 150.216983,
        149.792873, 149.865542, 150.332572, 150.404357, 150.149823, 150.095996, 150.151258,
        149.812746, 149.835642, 149.949384,
    ];
    const GOLDEN_NOISY_150_CONF: [f64; 31] = [
        0.008026, 0.931144, 0.984795, 0.980498, 0.981125, 0.981493, 0.98578, 0.98775, 0.988668,
        0.985861, 0.987873, 0.987728, 0.989562, 0.989594, 0.991245, 0.991147, 0.992077, 0.991118,
        0.990652, 0.98837, 0.987208, 0.987363, 0.988483, 0.988345, 0.990075, 0.985845, 0.984535,
        0.988993, 0.990784, 0.968522, 0.038645,
    ];

    fn make_clean_220() -> Vec<f32> {
        let n = (SWIFT_F0_SAMPLE_RATE / 2) as usize;
        (0..n)
            .map(|i| {
                let t = (i as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
                (0.50 * (TAU * 220.0 * t).sin()
                    + 0.25 * (TAU * 440.0 * t).sin()
                    + 0.12 * (TAU * 660.0 * t).sin()) as f32
            })
            .collect()
    }

    fn make_low_60() -> Vec<f32> {
        let n = (SWIFT_F0_SAMPLE_RATE / 2) as usize;
        (0..n)
            .map(|i| {
                let t = (i as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
                let mut acc = 0.0f64;
                for k in 1..9 {
                    acc += (0.40 / (k as f64)) * (TAU * 60.0 * (k as f64) * t).sin();
                }
                acc as f32
            })
            .collect()
    }

    fn make_sweep() -> Vec<f32> {
        let n = (SWIFT_F0_SAMPLE_RATE / 2) as usize;
        let rate = (440.0_f64 / 55.0_f64).ln() / 0.5;
        (0..n)
            .map(|i| {
                let t = (i as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
                let phase = TAU * 55.0 * ((t * rate).exp() - 1.0) / rate;
                (0.45 * phase.sin() + 0.22 * (2.0 * phase).sin() + 0.10 * (3.0 * phase).sin()) as f32
            })
            .collect()
    }

    fn make_noisy_150() -> Vec<f32> {
        let n = (SWIFT_F0_SAMPLE_RATE / 2) as usize;
        let mut state: u32 = 0x1234_5678;
        let mut out = Vec::with_capacity(n);
        for i in 0..n {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            let u1 = (state as f64 / 4294967296.0) * 2.0 - 1.0;
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            let u2 = (state as f64 / 4294967296.0) * 2.0 - 1.0;
            let noise = 0.20 * (u1 + u2);
            let t = (i as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
            let clean = 0.40 * (TAU * 150.0 * t).sin()
                + 0.20 * (TAU * 300.0 * t).sin()
                + 0.10 * (TAU * 450.0 * t).sin();
            out.push((clean + noise) as f32);
        }
        out
    }

    fn assert_matches_golden(name: &str, track: &SwiftF0Track, f0_ref: &[f64], conf_ref: &[f64]) {
        assert_eq!(track.f0_hz.len(), f0_ref.len(), "{name}: frame count mismatch");
        assert_eq!(track.confidence.len(), conf_ref.len(), "{name}: conf count mismatch");
        let mut max_cents = 0.0f64;
        let mut max_conf = 0.0f64;
        for i in 0..f0_ref.len() {
            let cents = (1200.0 * ((track.f0_hz[i] as f64) / f0_ref[i]).log2()).abs();
            let dconf = ((track.confidence[i] as f64) - conf_ref[i]).abs();
            if cents > max_cents {
                max_cents = cents;
            }
            if dconf > max_conf {
                max_conf = dconf;
            }
        }
        assert!(
            max_cents < 0.5,
            "{name}: max |Δf0| = {max_cents:.4} cents (must be < 0.5 cents)"
        );
        assert!(
            max_conf < 1e-3,
            "{name}: max |Δconf| = {max_conf:.6} (must be < 1e-3)"
        );
    }

    #[test]
    fn golden_parity_clean_low_sweep_noisy() {
        let net = builtin_swift_f0_net();
        assert_eq!(net.header.version, TGNN_VERSION_V3);
        assert_eq!(net.header.arch_id, TGNN_ARCH_SWIFT_F0);
        assert_eq!(net.meta.n_log, 128);
        assert_eq!(net.meta.n_bins, 95);

        let tr_220 = net.forward_pcm(&make_clean_220(), SWIFT_F0_SAMPLE_RATE, 0.0);
        assert_matches_golden("clean_220hz", &tr_220, &GOLDEN_CLEAN_220_F0, &GOLDEN_CLEAN_220_CONF);

        let tr_60 = net.forward_pcm(&make_low_60(), SWIFT_F0_SAMPLE_RATE, 0.0);
        assert_matches_golden("low_60hz", &tr_60, &GOLDEN_LOW_60_F0, &GOLDEN_LOW_60_CONF);

        let tr_sweep = net.forward_pcm(&make_sweep(), SWIFT_F0_SAMPLE_RATE, 0.0);
        assert_matches_golden("sweep_55_440hz", &tr_sweep, &GOLDEN_SWEEP_F0, &GOLDEN_SWEEP_CONF);

        let tr_noisy = net.forward_pcm(&make_noisy_150(), SWIFT_F0_SAMPLE_RATE, 0.0);
        assert_matches_golden("noisy_150hz", &tr_noisy, &GOLDEN_NOISY_150_F0, &GOLDEN_NOISY_150_CONF);
    }

    #[test]
    fn silence_and_44k_resampling_and_low_freq_48hz() {
        let net = builtin_swift_f0_net();

        // Pure silence must get confidence 0.0
        let silence = vec![0.0f32; 8000];
        let tr_sil = net.forward_pcm(&silence, SWIFT_F0_SAMPLE_RATE, 0.0);
        assert!(!tr_sil.confidence.is_empty());
        assert!(tr_sil.confidence.iter().all(|&c| c == 0.0));

        // 44.1 kHz 180 Hz harmonic tone
        let sr44 = 44_100u32;
        let pcm44: Vec<f32> = (0..(sr44 / 2))
            .map(|i| {
                let t = (i as f64) / (sr44 as f64);
                (0.45 * (TAU * 180.0 * t).sin()
                    + 0.25 * (TAU * 360.0 * t).sin()
                    + 0.12 * (TAU * 540.0 * t).sin()) as f32
            })
            .collect();
        let tr44 = net.forward_pcm(&pcm44, sr44, 0.25);
        assert!((tr44.start_offset_sec - 0.25).abs() < 1e-9);
        let mid_f0 = &tr44.f0_hz[5..tr44.f0_hz.len() - 5];
        let mid_conf = &tr44.confidence[5..tr44.confidence.len() - 5];
        assert!(mid_conf.iter().all(|&c| c > 0.85));
        assert!(mid_f0.iter().all(|&f| (f - 180.0).abs() < 3.0));

        // 48-55 Hz creaky low-frequency harmonic train (must stay accurate near 46.875 Hz floor)
        let pcm52: Vec<f32> = (0..8000)
            .map(|i| {
                let t = (i as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
                let mut acc = 0.0f64;
                for k in 1..10 {
                    acc += (0.35 / (k as f64)) * (TAU * 52.0 * (k as f64) * t).sin();
                }
                acc as f32
            })
            .collect();
        let tr52 = net.forward_pcm(&pcm52, SWIFT_F0_SAMPLE_RATE, 0.0);
        let mid52 = &tr52.f0_hz[5..tr52.f0_hz.len() - 5];
        assert!(mid52.iter().all(|&f| (f - 52.0).abs() < 2.0));
    }

    #[test]
    fn crc32_corruption_and_header_validation_rejected() {
        let mut bad = BUILTIN_SWIFTF0_BYTES.to_vec();
        let last = bad.len() - 1;
        bad[last] ^= 0x01;
        let err = SwiftF0Net::from_bytes(&bad).unwrap_err();
        assert!(matches!(err, TgnnError::ChecksumMismatch { .. }));

        let mut bad_magic = BUILTIN_SWIFTF0_BYTES.to_vec();
        bad_magic[0] = b'X';
        assert_eq!(SwiftF0Net::from_bytes(&bad_magic).unwrap_err(), TgnnError::InvalidMagic);
    }

    #[test]
    fn f16_decoder_edge_cases() {
        assert_eq!(f16_to_f32(0x0000), 0.0);
        assert_eq!(f16_to_f32(0x3C00), 1.0);
        assert_eq!(f16_to_f32(0xBC00), -1.0);
        assert_eq!(f16_to_f32(0x4000), 2.0);
        assert!((f16_to_f32(0x0001) - 5.9604645e-8).abs() < 1e-12);
    }

    /// Reference single-frame uncached f64 FFT for parity checks against dual-frame cached FFT.
    fn reference_fft_f64(re: &mut [f64], im: &mut [f64]) {
        let n = re.len();
        let mut j = 0usize;
        for i in 1..n {
            let mut bit = n >> 1;
            while j & bit != 0 {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if i < j {
                re.swap(i, j);
                im.swap(i, j);
            }
        }
        let mut len = 2usize;
        while len <= n {
            let half = len >> 1;
            let ang = -TAU / (len as f64);
            let (wlen_sin, wlen_cos) = ang.sin_cos();
            for start in (0..n).step_by(len) {
                let (mut wr, mut wi) = (1.0f64, 0.0f64);
                for k in 0..half {
                    let u = start + k;
                    let v = u + half;
                    let vr = re[v] * wr - im[v] * wi;
                    let vi = re[v] * wi + im[v] * wr;
                    let ur = re[u];
                    let ui = im[u];
                    re[u] = ur + vr;
                    im[u] = ui + vi;
                    re[v] = ur - vr;
                    im[v] = ui - vi;
                    let next_wr = wr * wlen_cos - wi * wlen_sin;
                    wi = wr * wlen_sin + wi * wlen_cos;
                    wr = next_wr;
                }
            }
            len <<= 1;
        }
    }

    #[test]
    fn dual_real_frame_cached_fft_matches_single_frame_reference_even_and_odd() {
        let net = builtin_swift_f0_net();
        let noisy = make_noisy_150();
        let max_win = net.meta.windows[0]
            .max(net.meta.windows[1])
            .max(net.meta.windows[2]);

        // Test both odd (31 frames = 8000 samples) and even (30 frames = 7680 samples) lengths
        for &pcm_len in &[8000usize, 7680usize] {
            let pcm = &noisy[..pcm_len];
            let t_len = (pcm.len() / SWIFT_F0_HOP_SAMPLES).max(1);
            let n_log = net.meta.n_log;
            let log_eps = net.meta.log_eps;

            let mut scratch = SwiftF0Scratch::new(
                net.max_spatial_per_frame,
                net.meta.n_bins,
                t_len,
                max_win,
            );
            let got_t = net.extract_features_16k_into(pcm, &mut scratch);
            assert_eq!(got_t, t_len);
            let fast_feat = &scratch.buf_a[..3 * n_log * t_len];

            // Compute reference single-frame uncached STFT features
            let mut ref_feat = vec![0.0f32; 3 * n_log * t_len];
            let mut re = vec![0.0f64; max_win];
            let mut im = vec![0.0f64; max_win];
            let mut mag = vec![0.0f32; max_win / 2 + 1];
            for ch in 0..3 {
                let w = net.meta.windows[ch];
                let half_w = (w / 2) as isize;
                let win = &net.hann_windows[ch];
                let fb = &net.filterbanks[ch];
                let n_lin = w / 2 + 1;
                let ch_base = ch * n_log * t_len;
                for t in 0..t_len {
                    let frame_origin = (t * SWIFT_F0_HOP_SAMPLES) as isize - half_w;
                    im[..w].fill(0.0);
                    for i in 0..w {
                        let src_idx = frame_origin + (i as isize);
                        let s = if src_idx >= 0 && (src_idx as usize) < pcm.len() {
                            pcm[src_idx as usize]
                        } else {
                            0.0
                        };
                        re[i] = (s * win[i]) as f64;
                    }
                    reference_fft_f64(&mut re[..w], &mut im[..w]);
                    for k in 0..n_lin {
                        mag[k] = (re[k] * re[k] + im[k] * im[k]).sqrt() as f32;
                    }
                    for (f, row) in fb.rows.iter().enumerate() {
                        let mut acc = 0.0f32;
                        for &(lin_bin, coeff) in row {
                            acc += mag[lin_bin] * coeff;
                        }
                        ref_feat[ch_base + f * t_len + t] = (acc + log_eps).ln();
                    }
                }
            }

            let mut max_diff = 0.0f32;
            for (&a, &b) in fast_feat.iter().zip(ref_feat.iter()) {
                let d = (a - b).abs();
                if d > max_diff {
                    max_diff = d;
                }
            }
            assert!(
                max_diff < 1e-5,
                "pcm_len={pcm_len}: dual-frame cached FFT feature max_diff={max_diff:.6e} (must be < 1e-5)"
            );
        }
    }

    #[test]
    fn arena_scratch_reuse_across_multi_chunk_long_audio() {
        let net = builtin_swift_f0_net();
        // 31 seconds (> WINDOW_FRAMES = 1875 frames = 30.0s) triggers multi-chunk path
        // reusing the same 3-buffer SwiftF0Scratch arena across chunk boundaries.
        let n = (SWIFT_F0_SAMPLE_RATE as usize) * 31;
        let pcm: Vec<f32> = (0..n)
            .map(|i| {
                let t = (i as f64) / (SWIFT_F0_SAMPLE_RATE as f64);
                (0.45 * (TAU * 200.0 * t).sin()
                    + 0.25 * (TAU * 400.0 * t).sin()
                    + 0.12 * (TAU * 600.0 * t).sin()) as f32
            })
            .collect();
        let tr = net.forward_pcm(&pcm, SWIFT_F0_SAMPLE_RATE, 0.0);
        assert_eq!(tr.f0_hz.len(), n / SWIFT_F0_HOP_SAMPLES);
        assert_eq!(tr.confidence.len(), tr.f0_hz.len());

        // Check accuracy across the chunk stitch seam around frame 1875
        for idx in [100usize, 1870, 1874, 1875, 1876, 1880, 1900] {
            assert!(
                (tr.f0_hz[idx] - 200.0).abs() < 2.0,
                "frame {idx}: f0={} expected ~200 Hz",
                tr.f0_hz[idx]
            );
            assert!(
                tr.confidence[idx] > 0.85,
                "frame {idx}: conf={} expected > 0.85",
                tr.confidence[idx]
            );
        }
    }

    #[test]
    fn swift_f0_rejects_even_kt_time_sym_and_tiny_window() {
        // Mutate a copy of BUILTIN_SWIFTF0_BYTES and recompute IEEE CRC32.
        let mut even_kt = crate::nn::BUILTIN_SWIFTF0_BYTES.to_vec();
        let l0_off = TGNN_HEADER_BYTES + SWIFT_F0_META_BYTES;
        // Layer 0 has FLAG_TIME_SYM set; set kt = 2 (even) -> must return Err without panic
        even_kt[l0_off + 3] |= FLAG_TIME_SYM;
        even_kt[l0_off + 5] = 2; // kt = 2
        even_kt[l0_off + 10] = 2; // dil_t = 2 so 2*pad_t == dil_t*(kt-1) passes
        let crc = crc32_ieee(&even_kt[TGNN_HEADER_BYTES..]);
        even_kt[32..36].copy_from_slice(&crc.to_le_bytes());
        assert_eq!(
            SwiftF0Net::from_bytes(&even_kt).unwrap_err(),
            TgnnError::InvalidLayerDesc(0)
        );

        // Set win0 = 1 (power of two, but < 16) -> must return Err(InvalidDimensions)
        let mut tiny_win = crate::nn::BUILTIN_SWIFTF0_BYTES.to_vec();
        tiny_win[TGNN_HEADER_BYTES..TGNN_HEADER_BYTES + 2].copy_from_slice(&1u16.to_le_bytes());
        let crc2 = crc32_ieee(&tiny_win[TGNN_HEADER_BYTES..]);
        tiny_win[32..36].copy_from_slice(&crc2.to_le_bytes());
        assert_eq!(
            SwiftF0Net::from_bytes(&tiny_win).unwrap_err(),
            TgnnError::InvalidDimensions
        );

        // Overflowing channel_count = 0x4000_0001 -> must return Err(InvalidDimensions)
        let mut ovf = crate::nn::BUILTIN_SWIFTF0_BYTES.to_vec();
        ovf[28..32].copy_from_slice(&0x4000_0001u32.to_le_bytes());
        assert!(SwiftF0Net::from_bytes(&ovf).is_err());
    }
}
