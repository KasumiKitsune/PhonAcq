use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::path::Path;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum WavSampleFormat {
    Pcm8,
    Pcm16,
    Pcm24,
    Pcm32,
    Float32,
    Float64,
}

#[derive(Debug, Clone, Copy)]
pub struct WavMetadata {
    pub sample_rate: u32,
    pub channels: u16,
    pub block_align: u16,
    format: WavSampleFormat,
    pub data_offset: u64,
    pub data_size: u64,
    pub total_frames: u64,
}

impl WavMetadata {
    pub fn duration_sec(&self) -> f64 {
        if self.sample_rate == 0 {
            0.0
        } else {
            (self.total_frames as f64) / (self.sample_rate as f64)
        }
    }
}

#[derive(Debug, Clone)]
pub struct WavMonoData {
    pub samples: Vec<f32>,
    pub sample_rate: u32,
    pub duration_sec: f64,
}

#[derive(Debug, Clone)]
pub struct WavMonoWindow {
    pub samples: Vec<f32>,
    pub sample_rate: u32,
    pub samples_origin_sec: f64,
    pub total_duration_sec: f64,
}

/// Hard safety limit to prevent pathological allocations (tightened on 32-bit targets to avoid OOM).
#[cfg(target_pointer_width = "32")]
const MAX_FULL_READ_FRAMES: u64 = 15 * 60 * 48_000;
#[cfg(not(target_pointer_width = "32"))]
const MAX_FULL_READ_FRAMES: u64 = 120 * 60 * 48_000;
const IO_CHUNK_BYTES: usize = 65_536;

fn read_exact_or_err<R: Read>(reader: &mut R, buf: &mut [u8], ctx: &str) -> Result<(), String> {
    reader
        .read_exact(buf)
        .map_err(|e| format!("WAV read error ({ctx}): {e}"))
}

fn parse_wav_metadata<R: Read + Seek>(reader: &mut R) -> Result<WavMetadata, String> {
    let file_len = reader
        .seek(SeekFrom::End(0))
        .map_err(|e| format!("WAV seek end failed: {e}"))?;
    reader
        .seek(SeekFrom::Start(0))
        .map_err(|e| format!("WAV seek start failed: {e}"))?;

    if file_len < 44 {
        return Err(format!("WAV file too short ({file_len} bytes)"));
    }

    let mut header = [0u8; 12];
    read_exact_or_err(reader, &mut header, "RIFF header")?;
    let is_rf64 = &header[0..4] == b"RF64";
    if &header[0..4] != b"RIFF" && !is_rf64 {
        return Err("Unsupported container: expected RIFF/RF64 header".to_string());
    }
    if &header[8..12] != b"WAVE" {
        return Err("Unsupported RIFF form: expected WAVE".to_string());
    }

    let mut rf64_data_size: Option<u64> = None;
    let mut sample_rate: u32 = 0;
    let mut channels: u16 = 0;
    let mut block_align: u16 = 0;
    let mut sample_format: Option<WavSampleFormat> = None;
    let mut data_offset: Option<u64> = None;
    let mut data_size: u64 = 0;

    let mut pos: u64 = 12;
    while pos + 8 <= file_len {
        reader
            .seek(SeekFrom::Start(pos))
            .map_err(|e| format!("WAV chunk seek failed: {e}"))?;
        let mut chdr = [0u8; 8];
        if reader.read_exact(&mut chdr).is_err() {
            break;
        }
        let chunk_id = &chdr[0..4];
        let raw_chunk_size = u32::from_le_bytes([chdr[4], chdr[5], chdr[6], chdr[7]]) as u64;
        let payload_start = pos + 8;
        let mut step_size = raw_chunk_size;

        if chunk_id == b"ds64" && is_rf64 && raw_chunk_size >= 24 && payload_start + 24 <= file_len
        {
            let mut ds64 = [0u8; 24];
            read_exact_or_err(reader, &mut ds64, "ds64 chunk")?;
            rf64_data_size = Some(u64::from_le_bytes([
                ds64[8], ds64[9], ds64[10], ds64[11], ds64[12], ds64[13], ds64[14], ds64[15],
            ]));
        } else if chunk_id == b"fmt " {
            if raw_chunk_size < 16 {
                return Err(format!("Malformed WAV fmt chunk (size {raw_chunk_size})"));
            }
            let to_read = (raw_chunk_size as usize).min(64);
            let mut fmt_buf = vec![0u8; to_read];
            read_exact_or_err(reader, &mut fmt_buf, "fmt chunk")?;

            let mut format_tag = u16::from_le_bytes([fmt_buf[0], fmt_buf[1]]);
            channels = u16::from_le_bytes([fmt_buf[2], fmt_buf[3]]);
            sample_rate = u32::from_le_bytes([fmt_buf[4], fmt_buf[5], fmt_buf[6], fmt_buf[7]]);
            block_align = u16::from_le_bytes([fmt_buf[12], fmt_buf[13]]);
            let bits_per_sample = u16::from_le_bytes([fmt_buf[14], fmt_buf[15]]);

            if format_tag == 0xFFFE && fmt_buf.len() >= 40 {
                // WAVE_FORMAT_EXTENSIBLE: SubFormat GUID starts at offset 24
                format_tag = u16::from_le_bytes([fmt_buf[24], fmt_buf[25]]);
            }

            sample_format = match (format_tag, bits_per_sample) {
                (1, 8) => Some(WavSampleFormat::Pcm8),
                (1, 16) => Some(WavSampleFormat::Pcm16),
                (1, 24) => Some(WavSampleFormat::Pcm24),
                (1, 32) => Some(WavSampleFormat::Pcm32),
                (3, 32) => Some(WavSampleFormat::Float32),
                (3, 64) => Some(WavSampleFormat::Float64),
                _ => {
                    return Err(format!(
                        "Unsupported WAV encoding: formatTag={format_tag}, bitsPerSample={bits_per_sample}"
                    ));
                }
            };
        } else if chunk_id == b"data" {
            let effective_size = if is_rf64 && raw_chunk_size == 0xFFFF_FFFF {
                rf64_data_size.unwrap_or(file_len.saturating_sub(payload_start))
            } else {
                raw_chunk_size
            };
            let clamped_size = effective_size.min(file_len.saturating_sub(payload_start));
            data_offset = Some(payload_start);
            data_size = clamped_size;
            step_size = effective_size;
            if sample_format.is_some() {
                break;
            }
        }

        let padded_size = step_size.saturating_add(step_size & 1);
        match payload_start.checked_add(padded_size) {
            Some(next_pos) if next_pos > pos => pos = next_pos,
            _ => break,
        }
    }

    let format = sample_format.ok_or_else(|| "WAV missing fmt chunk".to_string())?;
    let data_offset = data_offset.ok_or_else(|| "WAV missing data chunk".to_string())?;

    if channels == 0 || channels > 64 {
        return Err(format!("Invalid WAV channel count: {channels}"));
    }
    if !(4000..=384_000).contains(&sample_rate) {
        return Err(format!("Unsupported WAV sample rate: {sample_rate}"));
    }

    let bytes_per_sample: u16 = match format {
        WavSampleFormat::Pcm8 => 1,
        WavSampleFormat::Pcm16 => 2,
        WavSampleFormat::Pcm24 => 3,
        WavSampleFormat::Pcm32 | WavSampleFormat::Float32 => 4,
        WavSampleFormat::Float64 => 8,
    };
    let min_block_align = channels.saturating_mul(bytes_per_sample);
    let effective_block_align = if block_align >= min_block_align {
        block_align
    } else {
        min_block_align
    };
    if effective_block_align == 0 {
        return Err("Invalid WAV block align (0)".to_string());
    }

    let total_frames = data_size / (effective_block_align as u64);
    Ok(WavMetadata {
        sample_rate,
        channels,
        block_align: effective_block_align,
        format,
        data_offset,
        data_size,
        total_frames,
    })
}

#[inline]
fn decode_sample(bytes: &[u8], format: WavSampleFormat) -> f32 {
    match format {
        WavSampleFormat::Pcm8 => ((bytes[0] as f32) - 128.0) / 128.0,
        WavSampleFormat::Pcm16 => {
            let v = i16::from_le_bytes([bytes[0], bytes[1]]);
            (v as f32) / 32768.0
        }
        WavSampleFormat::Pcm24 => {
            let b0 = bytes[0] as i32;
            let b1 = (bytes[1] as i32) << 8;
            let b2 = (bytes[2] as i8 as i32) << 16;
            let v = b0 | b1 | b2;
            (v as f32) / 8_388_608.0
        }
        WavSampleFormat::Pcm32 => {
            let v = i32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
            ((v as f64) / 2_147_483_648.0) as f32
        }
        WavSampleFormat::Float32 => {
            let v = f32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
            if v.is_finite() {
                v.clamp(-1.0, 1.0)
            } else {
                0.0
            }
        }
        WavSampleFormat::Float64 => {
            let v = f64::from_le_bytes([
                bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7],
            ]);
            if v.is_finite() {
                (v as f32).clamp(-1.0, 1.0)
            } else {
                0.0
            }
        }
    }
}

fn stream_frames_to_mono<R: Read + Seek>(
    reader: &mut R,
    meta: WavMetadata,
    start_frame: u64,
    frame_count: u64,
) -> Result<Vec<f32>, String> {
    if frame_count == 0 {
        return Ok(Vec::new());
    }
    if frame_count > MAX_FULL_READ_FRAMES {
        return Err(format!(
            "WAV frame count exceeds safety limit ({frame_count} > {MAX_FULL_READ_FRAMES})"
        ));
    }

    let block_align = meta.block_align as usize;
    let channels = meta.channels as usize;
    let bytes_per_sample: usize = match meta.format {
        WavSampleFormat::Pcm8 => 1,
        WavSampleFormat::Pcm16 => 2,
        WavSampleFormat::Pcm24 => 3,
        WavSampleFormat::Pcm32 | WavSampleFormat::Float32 => 4,
        WavSampleFormat::Float64 => 8,
    };

    let seek_pos = meta
        .data_offset
        .checked_add(start_frame.saturating_mul(block_align as u64))
        .ok_or_else(|| "WAV data offset overflow".to_string())?;
    reader
        .seek(SeekFrom::Start(seek_pos))
        .map_err(|e| format!("WAV seek frame failed: {e}"))?;

    let frame_count_usize = usize::try_from(frame_count)
        .map_err(|_| format!("WAV frame count overflows address space ({frame_count})"))?;
    let frames_per_chunk = (IO_CHUNK_BYTES / block_align).max(1);
    let mut raw_buf = vec![0u8; frames_per_chunk * block_align];
    let mut out = Vec::new();
    out.try_reserve_exact(frame_count_usize)
        .map_err(|e| format!("WAV allocation failed for {frame_count_usize} frames: {e}"))?;
    let mut remaining = frame_count_usize;
    let inv_ch = 1.0f32 / (channels as f32);

    while remaining > 0 {
        let batch_frames = remaining.min(frames_per_chunk);
        let need_bytes = batch_frames * block_align;
        let slice = &mut raw_buf[..need_bytes];

        let mut filled = 0usize;
        while filled < need_bytes {
            let n = reader
                .read(&mut slice[filled..])
                .map_err(|e| format!("WAV stream read failed: {e}"))?;
            if n == 0 {
                break;
            }
            filled += n;
        }
        let actual_frames = filled / block_align;
        if actual_frames == 0 {
            break;
        }

        for f in 0..actual_frames {
            let frame_base = f * block_align;
            if channels == 1 {
                out.push(decode_sample(
                    &slice[frame_base..frame_base + bytes_per_sample],
                    meta.format,
                ));
            } else {
                let mut sum = 0.0f32;
                for c in 0..channels {
                    let off = frame_base + c * bytes_per_sample;
                    sum += decode_sample(&slice[off..off + bytes_per_sample], meta.format);
                }
                out.push(sum * inv_ch);
            }
        }

        remaining -= actual_frames;
        if actual_frames < batch_frames {
            break;
        }
    }

    Ok(out)
}

/// Parse only WAV container metadata (sample rate, channels, total frames, duration) without decoding PCM.
pub fn read_wav_metadata(path: &Path) -> Result<WavMetadata, String> {
    let file = File::open(path).map_err(|e| format!("Failed to open WAV '{}': {e}", path.display()))?;
    let mut reader = BufReader::with_capacity(IO_CHUNK_BYTES, file);
    parse_wav_metadata(&mut reader)
}

/// Stream-read an entire WAV file directly into mono `f32` samples without double buffering.
pub fn read_wav_mono_all(path: &Path) -> Result<WavMonoData, String> {
    let file = File::open(path).map_err(|e| format!("Failed to open WAV '{}': {e}", path.display()))?;
    let mut reader = BufReader::with_capacity(IO_CHUNK_BYTES, file);
    let meta = parse_wav_metadata(&mut reader)?;
    let samples = stream_frames_to_mono(&mut reader, meta, 0, meta.total_frames)?;
    let duration_sec = (samples.len() as f64) / (meta.sample_rate as f64);
    Ok(WavMonoData {
        samples,
        sample_rate: meta.sample_rate,
        duration_sec,
    })
}

/// Seek directly into the WAV `data` chunk and decode ONLY `[window_start_sec, window_end_sec]`.
pub fn read_wav_mono_window(
    path: &Path,
    window_start_sec: f64,
    window_end_sec: f64,
) -> Result<WavMonoWindow, String> {
    let file = File::open(path).map_err(|e| format!("Failed to open WAV '{}': {e}", path.display()))?;
    let mut reader = BufReader::with_capacity(IO_CHUNK_BYTES, file);
    let meta = parse_wav_metadata(&mut reader)?;
    let total_duration_sec = meta.duration_sec();
    if meta.total_frames == 0 {
        return Ok(WavMonoWindow {
            samples: Vec::new(),
            sample_rate: meta.sample_rate,
            samples_origin_sec: 0.0,
            total_duration_sec: 0.0,
        });
    }

    let fs = meta.sample_rate as f64;
    let safe_start = if window_start_sec.is_finite() {
        window_start_sec.max(0.0)
    } else {
        0.0
    };
    let safe_end = if window_end_sec.is_finite() && window_end_sec > safe_start {
        window_end_sec.min(total_duration_sec)
    } else {
        total_duration_sec
    };

    let start_frame = ((safe_start * fs).floor() as u64).min(meta.total_frames);
    let end_frame = ((safe_end * fs).ceil() as u64).clamp(start_frame, meta.total_frames);
    let count = end_frame.saturating_sub(start_frame);
    let samples = stream_frames_to_mono(&mut reader, meta, start_frame, count)?;
    let samples_origin_sec = (start_frame as f64) / fs;

    Ok(WavMonoWindow {
        samples,
        sample_rate: meta.sample_rate,
        samples_origin_sec,
        total_duration_sec,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn rf64_data_chunk_before_fmt_parses_using_ds64_effective_size() {
        let pcm_samples: [i16; 32] = std::array::from_fn(|i| ((i as i16) - 16) * 512);
        let data_bytes_len = (pcm_samples.len() * 2) as u64; // 64 bytes

        let mut wav = Vec::new();
        // RF64 header (12 bytes)
        wav.extend_from_slice(b"RF64");
        wav.extend_from_slice(&0xFFFF_FFFFu32.to_le_bytes());
        wav.extend_from_slice(b"WAVE");

        // ds64 chunk (8 + 28 bytes)
        wav.extend_from_slice(b"ds64");
        wav.extend_from_slice(&28u32.to_le_bytes());
        wav.extend_from_slice(&0u64.to_le_bytes()); // riffSize (unused here)
        wav.extend_from_slice(&data_bytes_len.to_le_bytes()); // dataSize = 64
        wav.extend_from_slice(&(pcm_samples.len() as u64).to_le_bytes()); // sampleCount
        wav.extend_from_slice(&0u32.to_le_bytes()); // tableLength

        // data chunk placed BEFORE fmt chunk, with raw size = 0xFFFF_FFFF (RF64 sentinel)
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&0xFFFF_FFFFu32.to_le_bytes());
        for s in pcm_samples {
            wav.extend_from_slice(&s.to_le_bytes());
        }

        // fmt chunk placed AFTER data chunk
        wav.extend_from_slice(b"fmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes()); // PCM
        wav.extend_from_slice(&1u16.to_le_bytes()); // mono
        wav.extend_from_slice(&16_000u32.to_le_bytes()); // 16 kHz
        wav.extend_from_slice(&32_000u32.to_le_bytes()); // byte rate
        wav.extend_from_slice(&2u16.to_le_bytes()); // block align
        wav.extend_from_slice(&16u16.to_le_bytes()); // bits per sample

        let mut cursor = Cursor::new(wav);
        let meta = parse_wav_metadata(&mut cursor).expect("RF64 data-before-fmt must parse");
        assert_eq!(meta.sample_rate, 16_000);
        assert_eq!(meta.channels, 1);
        assert_eq!(meta.total_frames, 32);

        let decoded = stream_frames_to_mono(&mut cursor, meta, 0, meta.total_frames)
            .expect("stream decode must succeed");
        assert_eq!(decoded.len(), 32);
        for (i, &v) in decoded.iter().enumerate() {
            let expected = (pcm_samples[i] as f32) / 32768.0;
            assert!((v - expected).abs() < 1e-6);
        }
    }
}
