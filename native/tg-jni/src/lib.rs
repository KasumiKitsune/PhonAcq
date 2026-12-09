pub mod denoise;
pub mod engine;
pub mod wav;

use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jboolean, jbyteArray, jdouble, jfloatArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

fn jstring_to_string(env: &mut JNIEnv, input: &JString) -> Result<String, String> {
    if input.is_null() {
        return Ok(String::new());
    }
    env.get_string(input)
        .map(|s| s.into())
        .map_err(|e| format!("JNI get_string failed: {e}"))
}

fn jfloat_array_to_vec(env: &JNIEnv, arr: &JFloatArray) -> Result<Vec<f32>, String> {
    if arr.is_null() {
        return Ok(Vec::new());
    }
    let len = env
        .get_array_length(arr)
        .map_err(|e| format!("JNI get_array_length failed: {e}"))?;
    if len <= 0 {
        return Ok(Vec::new());
    }
    let n = usize::try_from(len)
        .map_err(|_| format!("JNI float array length out of range: {len}"))?;
    let mut out: Vec<f32> = Vec::new();
    out.try_reserve_exact(n)
        .map_err(|_| format!("JNI float array allocation failed for {n} elements"))?;

    // Copy directly into uninitialized spare capacity via raw JNI GetFloatArrayRegion
    // to eliminate a redundant zero-fill pass over large PCM arrays.
    let raw_env = env.get_raw();
    if raw_env.is_null() {
        return Err("JNIEnv raw pointer is null".to_string());
    }
    unsafe {
        let fns = *raw_env;
        if fns.is_null() {
            return Err("JNI function table pointer is null".to_string());
        }
        let get_region = (*fns)
            .GetFloatArrayRegion
            .ok_or_else(|| "JNI GetFloatArrayRegion unavailable".to_string())?;
        get_region(raw_env, arr.as_raw(), 0, len, out.as_mut_ptr());
    }
    if env.exception_check().unwrap_or(true) {
        return Err("JNI get_float_array_region failed: Java exception pending".to_string());
    }
    // SAFETY: GetFloatArrayRegion populated all `n` elements without raising a Java exception.
    unsafe {
        out.set_len(n);
    }
    Ok(out)
}

fn return_json_string(env: &mut JNIEnv, json: String) -> jstring {
    if env.exception_check().unwrap_or(true) {
        return std::ptr::null_mut();
    }
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn run_guarded<F>(env: &mut JNIEnv, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv) -> String,
{
    let result = catch_unwind(AssertUnwindSafe(|| f(env)));
    let json = match result {
        Ok(s) => s,
        Err(_) => engine::error_json("native panic intercepted at JNI boundary"),
    };
    return_json_string(env, json)
}

fn return_byte_array(env: &mut JNIEnv, bytes: Option<Vec<u8>>) -> jbyteArray {
    if env.exception_check().unwrap_or(true) {
        return std::ptr::null_mut();
    }
    let Some(ref buf) = bytes else {
        return std::ptr::null_mut();
    };
    if buf.is_empty() || i32::try_from(buf.len()).is_err() {
        return std::ptr::null_mut();
    }
    match env.byte_array_from_slice(buf) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn run_guarded_bytes<F>(env: &mut JNIEnv, f: F) -> jbyteArray
where
    F: FnOnce(&mut JNIEnv) -> Option<Vec<u8>>,
{
    let result = catch_unwind(AssertUnwindSafe(|| f(env)));
    let bytes = match result {
        Ok(opt) => opt,
        Err(_) => None,
    };
    return_byte_array(env, bytes)
}

fn return_float_slice(env: &mut JNIEnv, buf: &[f32]) -> jfloatArray {
    if env.exception_check().unwrap_or(true) || buf.is_empty() {
        return std::ptr::null_mut();
    }
    let Ok(n) = i32::try_from(buf.len()) else {
        return std::ptr::null_mut();
    };
    match env.new_float_array(n) {
        Ok(arr) => match env.set_float_array_region(&arr, 0, buf) {
            Ok(()) => arr.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        Err(_) => std::ptr::null_mut(),
    }
}

fn return_float_array(env: &mut JNIEnv, values: Option<Vec<f32>>) -> jfloatArray {
    if env.exception_check().unwrap_or(true) {
        return std::ptr::null_mut();
    }
    match values {
        Some(ref buf) => return_float_slice(env, buf),
        None => std::ptr::null_mut(),
    }
}

fn run_guarded_floats<F>(env: &mut JNIEnv, f: F) -> jfloatArray
where
    F: FnOnce(&mut JNIEnv) -> Option<Vec<f32>>,
{
    let result = catch_unwind(AssertUnwindSafe(|| f(env)));
    let vals = match result {
        Ok(opt) => opt,
        Err(_) => None,
    };
    return_float_array(env, vals)
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeVersionJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    run_guarded(&mut env, |_| engine::version_json())
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeModelsInfoJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    run_guarded(&mut env, |_| engine::models_info_json())
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDetectSpeechVadV2FromPcmJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
    options_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        if sample_rate <= 0 {
            return engine::error_json(format!("Invalid sampleRate: {sample_rate}"));
        }
        let pcm = match jfloat_array_to_vec(env, &samples) {
            Ok(v) => v,
            Err(e) => return engine::error_json(e),
        };
        let opts = match jstring_to_string(env, &options_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::detect_speech_vad_v2_from_pcm_json(&pcm, sample_rate as u32, &opts)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDetectSpeechVadV2FromWavJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    wav_path: JString<'local>,
    options_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        let path = match jstring_to_string(env, &wav_path) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        let opts = match jstring_to_string(env, &options_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::detect_speech_vad_v2_from_wav_json(&path, &opts)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeAlignSplitSegV2FromPcmJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
    request_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        if sample_rate <= 0 {
            return engine::error_json(format!("Invalid sampleRate: {sample_rate}"));
        }
        let pcm = match jfloat_array_to_vec(env, &samples) {
            Ok(v) => v,
            Err(e) => return engine::error_json(e),
        };
        let req = match jstring_to_string(env, &request_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::align_split_seg_v2_from_pcm_json(&pcm, sample_rate as u32, &req)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeAlignSplitSegV2FromWavJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    wav_path: JString<'local>,
    request_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        let path = match jstring_to_string(env, &wav_path) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        let req = match jstring_to_string(env, &request_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::align_split_seg_v2_from_wav_json(&path, &req)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeSnapBoundarySegV2FromPcmJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
    request_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        if sample_rate <= 0 {
            return engine::error_json(format!("Invalid sampleRate: {sample_rate}"));
        }
        let pcm = match jfloat_array_to_vec(env, &samples) {
            Ok(v) => v,
            Err(e) => return engine::error_json(e),
        };
        let req = match jstring_to_string(env, &request_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::snap_boundary_seg_v2_from_pcm_json(&pcm, sample_rate as u32, &req)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeExtractAcousticProfileSegV2FromPcm<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
    samples_origin_sec: jdouble,
    start_sec: jdouble,
    end_sec: jdouble,
) -> jbyteArray {
    run_guarded_bytes(&mut env, |env| {
        if sample_rate <= 0 {
            return None;
        }
        let pcm = jfloat_array_to_vec(env, &samples).ok()?;
        engine::extract_acoustic_profile_seg_v2_from_pcm(
            &pcm,
            sample_rate as u32,
            samples_origin_sec,
            start_sec,
            end_sec,
        )
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeExtractAcousticProfileSegV2FromWav<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    wav_path: JString<'local>,
    start_sec: jdouble,
    end_sec: jdouble,
) -> jbyteArray {
    run_guarded_bytes(&mut env, |env| {
        let path = jstring_to_string(env, &wav_path).ok()?;
        engine::extract_acoustic_profile_seg_v2_from_wav(&path, start_sec, end_sec)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeExtractVadPosteriorsV2FromPcmJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
    options_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        if sample_rate <= 0 {
            return engine::error_json(format!("Invalid sampleRate: {sample_rate}"));
        }
        let pcm = match jfloat_array_to_vec(env, &samples) {
            Ok(v) => v,
            Err(e) => return engine::error_json(e),
        };
        let opts = match jstring_to_string(env, &options_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::extract_vad_posteriors_v2_from_pcm_json(&pcm, sample_rate as u32, &opts)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeExtractVadPosteriorsV2FromWavJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    wav_path: JString<'local>,
    options_json: JString<'local>,
) -> jstring {
    run_guarded(&mut env, |env| {
        let path = match jstring_to_string(env, &wav_path) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        let opts = match jstring_to_string(env, &options_json) {
            Ok(s) => s,
            Err(e) => return engine::error_json(e),
        };
        engine::extract_vad_posteriors_v2_from_wav_json(&path, &opts)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeEstimatePitchSwiftF0FromPcm<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
) -> jfloatArray {
    run_guarded_floats(&mut env, |env| {
        if sample_rate <= 0 {
            return None;
        }
        let pcm = jfloat_array_to_vec(env, &samples).ok()?;
        engine::estimate_pitch_swift_f0_from_pcm(&pcm, sample_rate as u32)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDenoiseAuxPcm<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    sample_rate: jint,
) -> jfloatArray {
    run_guarded_floats(&mut env, |env| {
        if sample_rate <= 0 {
            return None;
        }
        let pcm = jfloat_array_to_vec(env, &samples).ok()?;
        engine::denoise_aux_pcm(&pcm, sample_rate as u32)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDenoiseStreamCreate48k<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    match catch_unwind(AssertUnwindSafe(engine::denoise_stream_create_48k)) {
        Ok(handle) => handle as jlong,
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDenoiseStreamProcess48k<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    frame480: JFloatArray<'local>,
) -> jfloatArray {
    let result = catch_unwind(AssertUnwindSafe(|| {
        if handle <= 0 || frame480.is_null() {
            return None;
        }
        let len = env.get_array_length(&frame480).ok()?;
        if usize::try_from(len).ok()? != denoise::DENOISE_FRAME_SIZE {
            return None;
        }
        let mut in_buf = [0.0f32; denoise::DENOISE_FRAME_SIZE];
        env.get_float_array_region(&frame480, 0, &mut in_buf).ok()?;
        let mut out_buf = [0.0f32; denoise::DENOISE_FRAME_SIZE];
        if denoise::process_stream_frame_48k_into(handle as i64, &in_buf, &mut out_buf) {
            Some(out_buf)
        } else {
            None
        }
    }));
    match result {
        Ok(Some(out_buf)) => return_float_slice(&mut env, &out_buf),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDenoiseStreamProcess48kInto<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    in_frame480: JFloatArray<'local>,
    out_frame480: JFloatArray<'local>,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| {
        if handle <= 0 || in_frame480.is_null() || out_frame480.is_null() {
            return false;
        }
        let Ok(in_len) = env.get_array_length(&in_frame480) else {
            return false;
        };
        let Ok(out_len) = env.get_array_length(&out_frame480) else {
            return false;
        };
        if usize::try_from(in_len).ok() != Some(denoise::DENOISE_FRAME_SIZE)
            || usize::try_from(out_len).ok() != Some(denoise::DENOISE_FRAME_SIZE)
        {
            return false;
        }
        let mut in_buf = [0.0f32; denoise::DENOISE_FRAME_SIZE];
        if env.get_float_array_region(&in_frame480, 0, &mut in_buf).is_err() {
            return false;
        }
        let mut out_buf = [0.0f32; denoise::DENOISE_FRAME_SIZE];
        if !denoise::process_stream_frame_48k_into(handle as i64, &in_buf, &mut out_buf) {
            return false;
        }
        if env.exception_check().unwrap_or(true) {
            return false;
        }
        env.set_float_array_region(&out_frame480, 0, &out_buf).is_ok()
    }));
    match result {
        Ok(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_audio_TgAcousticJni_nativeDenoiseStreamDestroy48k<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        engine::denoise_stream_destroy_48k(handle as i64);
    }));
}
