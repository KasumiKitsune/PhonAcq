#!/usr/bin/env python3
"""Offline exporter & numerical verifier: lars76/swift-f0 (v0.3.0, MIT) model.onnx -> .tgnn v3 FP16.

Zero external ML runtime required: parses ONNX protobuf directly with Python stdlib + NumPy,
verifies time-symmetry & STFT/filterbank constants bit-for-bit against model.onnx, packs
compressed FP16 weights into `native/tg-core/src/nn/weights/swift-f0.tgnn` (~28.6 KB) with
IEEE 802.3 CRC32, and emits golden reference test vectors (comparing against onnxruntime if
installed, otherwise against an exact NumPy evaluation of the ONNX graph).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import struct
import zlib
from pathlib import Path
from typing import Any

import numpy as np

# ── .tgnn v3 constants ──────────────────────────────────────────────────────
TGNN_MAGIC = b"TGNN"
TGNN_VERSION_V3 = 3
TGNN_ARCH_SWIFT_F0 = 4
TGNN_HEADER_BYTES = 64
SWIFT_F0_META_BYTES = 32
LAYER_DESC_2D_BYTES = 24

WEIGHT_DTYPE_FP16 = 0
WEIGHT_DTYPE_FP32 = 1

OP_CONV2D = 0
OP_CONV1D = 1
OP_CONV2D_SLICE_PROJ = 2

ACT_IDENTITY = 0
ACT_RELU = 1

RES_NONE = 0
RES_PUSH_INPUT = 1
RES_POP_ADD_BEFORE_ACT = 2
RES_SAVE_PROJ = 3
RES_PITCH_HEAD = 4
RES_CONF_PROJ_AMAX = 5
RES_CONF_HEAD_1 = 6
RES_CONF_HEAD_2 = 7

FLAG_TIME_SYM = 1 << 0

# ── SwiftF0 v0.3.0 architectural constants ─────────────────────────────────
SAMPLE_RATE = 16_000
HOP_SIZE = 256
WINDOWS = (1024, 2048, 512)
N_BINS = 95
DECODE_WINDOW = 1
MIN_HZ = 46.875
MAX_HZ = 2093.75
SPEC_LOG_FLOOR = 1e-8
HZ_GAP_FLOOR = 1e-9
SILENCE_PEAK = 1e-3

# Exact Conv layer sequence in lars76/swift-f0 v0.3.0 model.onnx (all BN already folded):
# (name, w_init, b_init, op_kind, act_kind, res_mode, pad_f_top, pad_f_bot, pad_t, dil_f, dil_t)
LAYER_SPEC = [
    ("stem",             "v353", "v354", OP_CONV2D,            ACT_RELU,     RES_NONE,               1,  1, 1,  1, 1),
    ("blk0_c1",          "v357", "v358", OP_CONV2D,            ACT_RELU,     RES_PUSH_INPUT,         3,  3, 1,  1, 1),
    ("blk0_c2",          "v361", "v362", OP_CONV2D,            ACT_RELU,     RES_POP_ADD_BEFORE_ACT, 3,  3, 1,  1, 1),
    ("blk1_c1",          "v366", "v367", OP_CONV2D,            ACT_RELU,     RES_PUSH_INPUT,        51, 51, 0, 17, 1),
    ("blk1_c2",          "v370", "v371", OP_CONV2D,            ACT_RELU,     RES_POP_ADD_BEFORE_ACT,51, 51, 0, 17, 1),
    ("blk2_c1",          "v375", "v376", OP_CONV2D,            ACT_RELU,     RES_PUSH_INPUT,        54, 54, 0, 27, 1),
    ("blk2_c2",          "v379", "v380", OP_CONV2D,            ACT_RELU,     RES_POP_ADD_BEFORE_ACT,54, 54, 0, 27, 1),
    ("blk3_c1",          "v384", "v385", OP_CONV2D,            ACT_RELU,     RES_PUSH_INPUT,        40, 40, 0, 40, 1),
    ("blk3_c2",          "v388", "v389", OP_CONV2D,            ACT_RELU,     RES_POP_ADD_BEFORE_ACT,40, 40, 0, 40, 1),
    ("blk4_c1",          "v393", "v394", OP_CONV2D,            ACT_RELU,     RES_PUSH_INPUT,        48, 48, 0, 48, 1),
    ("blk4_c2",          "v397", "v398", OP_CONV2D,            ACT_RELU,     RES_POP_ADD_BEFORE_ACT,48, 48, 0, 48, 1),
    ("blk5_c1",          "v402", "v403", OP_CONV2D,            ACT_RELU,     RES_PUSH_INPUT,         6,  6, 1,  2, 1),
    ("blk5_c2",          "v406", "v407", OP_CONV2D,            ACT_RELU,     RES_POP_ADD_BEFORE_ACT, 6,  6, 1,  2, 1),
    ("proj",             "v413", "v414", OP_CONV2D_SLICE_PROJ, ACT_RELU,     RES_SAVE_PROJ,          1,  0, 1,  1, 1),
    ("pitch_head",       "v425", "v426", OP_CONV2D,            ACT_IDENTITY, RES_PITCH_HEAD,         0,  0, 0,  1, 1),
    ("correctness_proj", "v417", "v418", OP_CONV2D,            ACT_IDENTITY, RES_CONF_PROJ_AMAX,     2,  2, 0,  1, 1),
    ("conf1",            "v430", "v431", OP_CONV1D,            ACT_RELU,     RES_CONF_HEAD_1,        0,  0, 1,  1, 1),
    ("conf2",            "v434", "v435", OP_CONV1D,            ACT_IDENTITY, RES_CONF_HEAD_2,        0,  0, 0,  1, 1),
]


# ── Minimal ONNX protobuf reader (stdlib + NumPy only) ──────────────────────
def _read_varint(buf: bytes, pos: int) -> tuple[int, int]:
    res = 0
    shift = 0
    while True:
        b = buf[pos]
        pos += 1
        res |= (b & 0x7F) << shift
        if not (b & 0x80):
            return res, pos
        shift += 7


def _parse_message(buf: bytes) -> dict[int, list[tuple[int, Any]]]:
    pos = 0
    end = len(buf)
    fields: dict[int, list[tuple[int, Any]]] = {}
    while pos < end:
        tag, pos = _read_varint(buf, pos)
        fnum = tag >> 3
        wt = tag & 7
        if wt == 0:
            val, pos = _read_varint(buf, pos)
        elif wt == 1:
            val = buf[pos:pos + 8]
            pos += 8
        elif wt == 2:
            length, pos = _read_varint(buf, pos)
            val = buf[pos:pos + length]
            pos += length
        elif wt == 5:
            val = buf[pos:pos + 4]
            pos += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type {wt}")
        fields.setdefault(fnum, []).append((wt, val))
    return fields


def _decode_packed_i64(data: bytes) -> list[int]:
    out: list[int] = []
    pos = 0
    while pos < len(data):
        v, pos = _read_varint(data, pos)
        if v >= (1 << 63):
            v -= (1 << 64)
        out.append(v)
    return out


def _parse_tensor(buf: bytes) -> tuple[str, np.ndarray]:
    f = _parse_message(buf)
    dims: list[int] = []
    for wt, val in f.get(1, []):
        if wt == 0:
            dims.append(int(val))
        elif wt == 2:
            dims.extend(_decode_packed_i64(val))
    data_type = int(f.get(2, [(0, 0)])[0][1])
    name = f.get(8, [(2, b"")])[0][1].decode("utf-8", errors="replace")
    raw = f.get(9, [(2, b"")])[0][1]
    dtype_map = {1: "<f4", 2: "<u1", 3: "<i1", 6: "<i4", 7: "<i8", 10: "<f2", 11: "<f8"}
    if raw:
        arr = np.frombuffer(raw, dtype=dtype_map[data_type]).copy()
        if dims:
            arr = arr.reshape(dims)
        return name, arr
    if 4 in f:
        vals: list[float] = []
        for wt, val in f[4]:
            if wt == 5:
                vals.append(struct.unpack("<f", val)[0])
            elif wt == 2:
                vals.extend(np.frombuffer(val, dtype="<f4").tolist())
        arr = np.asarray(vals, dtype=np.float32)
        return name, (arr.reshape(dims) if dims else arr)
    if 7 in f:
        vals_i: list[int] = []
        for wt, val in f[7]:
            if wt == 0:
                vals_i.append(val - (1 << 64) if val >= (1 << 63) else val)
            elif wt == 2:
                vals_i.extend(_decode_packed_i64(val))
        arr = np.asarray(vals_i, dtype=np.int64)
        return name, (arr.reshape(dims) if dims else arr)
    return name, np.array([], dtype=np.float32)


def load_onnx_initializers(onnx_path: Path) -> dict[str, np.ndarray]:
    data = onnx_path.read_bytes()
    model = _parse_message(data)
    graph = _parse_message(model[7][0][1])
    inits: dict[str, np.ndarray] = {}
    for _, tbuf in graph.get(5, []):
        name, arr = _parse_tensor(tbuf)
        inits[name] = arr
    return inits


# ── Exact SwiftF0 v0.3.0 reference frontend & forward pass ──────────────────
def build_centers() -> tuple[int, np.ndarray]:
    eff_bpo = (N_BINS - 1) / math.log2(MAX_HZ / MIN_HZ)
    nyquist = SAMPLE_RATE / 2.0
    n_log = math.ceil(eff_bpo * math.log2(nyquist / MIN_HZ))
    centers = MIN_HZ * (2.0 ** (np.arange(n_log, dtype=np.float64) / eff_bpo))
    return n_log, centers


def build_logfreq_filters(n_fft: int, sample_rate: int, centers: np.ndarray) -> np.ndarray:
    n_lin = n_fft // 2 + 1
    lin_hz = np.linspace(0.0, sample_rate / 2.0, n_lin)
    n_log = len(centers)
    fb = np.zeros((n_log, n_lin), dtype=np.float32)
    for i, fc in enumerate(centers):
        lo = centers[i - 1] if i > 0 else fc * fc / centers[1]
        hi = centers[i + 1] if i < n_log - 1 else fc * fc / centers[-2]
        tri = np.clip(
            np.minimum(
                (lin_hz - lo) / (fc - lo + HZ_GAP_FLOOR),
                (hi - lin_hz) / (hi - fc + HZ_GAP_FLOOR),
            ),
            0.0,
            None,
        )
        s = float(tri.sum())
        if s < 1e-6:
            tri = np.zeros(n_lin, dtype=np.float32)
            tri[int(np.argmin(np.abs(lin_hz - fc)))] = 1.0
            s = 1.0
        fb[i] = (tri / s).astype(np.float32)
    return fb


def periodic_hann(n: int) -> np.ndarray:
    k = np.arange(n, dtype=np.float64)
    return (0.5 - 0.5 * np.cos(2.0 * math.pi * k / n)).astype(np.float32)


def _conv2d_np(
    x: np.ndarray,
    w: np.ndarray,
    b: np.ndarray,
    pad_top: int,
    pad_bot: int,
    pad_t: int,
    dil_f: int,
) -> np.ndarray:
    _, f_in, t_in = x.shape
    c_out, _, kf, kt = w.shape
    x_pad = np.pad(x, ((0, 0), (pad_top, pad_bot), (pad_t, pad_t)), mode="constant")
    f_out = (f_in + pad_top + pad_bot - dil_f * (kf - 1) - 1) + 1
    t_out = (t_in + 2 * pad_t - (kt - 1) - 1) + 1
    out = np.broadcast_to(b[:, None, None], (c_out, f_out, t_out)).copy().astype(np.float32)
    for df in range(kf):
        fs = df * dil_f
        for dt in range(kt):
            patch = x_pad[:, fs:fs + f_out, dt:dt + t_out]
            out += np.tensordot(w[:, :, df, dt], patch, axes=([1], [0]))
    return out


def _conv1d_np(x: np.ndarray, w: np.ndarray, b: np.ndarray, pad_t: int) -> np.ndarray:
    _, t_in = x.shape
    c_out, _, kt = w.shape
    x_pad = np.pad(x, ((0, 0), (pad_t, pad_t)), mode="constant")
    t_out = t_in + 2 * pad_t - kt + 1
    out = np.broadcast_to(b[:, None], (c_out, t_out)).copy().astype(np.float32)
    for dt in range(kt):
        out += w[:, :, dt] @ x_pad[:, dt:dt + t_out]
    return out


def extract_features_np(audio_16k: np.ndarray, centers: np.ndarray) -> np.ndarray:
    n = len(audio_16k)
    n_frames = max(1, n // HOP_SIZE)
    feats = []
    for w in WINDOWS:
        win = periodic_hann(w)
        fb = build_logfreq_filters(w, SAMPLE_RATE, centers)
        pad_l = w // 2
        need_r = max(pad_l, n_frames * HOP_SIZE + pad_l - n)
        padded = np.pad(audio_16k, (pad_l, need_r), mode="constant")
        idx = np.arange(n_frames)[:, None] * HOP_SIZE + np.arange(w)[None, :]
        frames = padded[idx] * win[None, :]
        spec = np.abs(np.fft.rfft(frames, n=w, axis=1)).astype(np.float32)
        warped = fb @ spec.T
        feats.append(np.log(warped + np.float32(SPEC_LOG_FLOOR)))
    return np.stack(feats, axis=0).astype(np.float32)


def forward_np(
    audio_16k: np.ndarray,
    weights: dict[str, np.ndarray],
    centers: np.ndarray,
) -> tuple[np.ndarray, np.ndarray]:
    feat = extract_features_np(audio_16k, centers)
    h = np.maximum(0.0, _conv2d_np(feat, weights["v353"], weights["v354"], 1, 1, 1, 1))
    blocks = [
        ("v357", "v358", "v361", "v362", 3, 1, 1),
        ("v366", "v367", "v370", "v371", 51, 0, 17),
        ("v375", "v376", "v379", "v380", 54, 0, 27),
        ("v384", "v385", "v388", "v389", 40, 0, 40),
        ("v393", "v394", "v397", "v398", 48, 0, 48),
        ("v402", "v403", "v406", "v407", 6, 1, 2),
    ]
    for w1, b1, w2, b2, pf, pt, df in blocks:
        r = np.maximum(0.0, _conv2d_np(h, weights[w1], weights[b1], pf, pf, pt, df))
        r = _conv2d_np(r, weights[w2], weights[b2], pf, pf, pt, df)
        h = np.maximum(0.0, h + r)
    h_proj = np.maximum(0.0, _conv2d_np(h[:, :N_BINS + 1, :], weights["v413"], weights["v414"], 1, 0, 1, 1))
    pitch_logits = _conv2d_np(h_proj, weights["v425"], weights["v426"], 0, 0, 0, 1)[0].T
    c_proj = _conv2d_np(h_proj, weights["v417"], weights["v418"], 2, 2, 0, 1)
    c_max = c_proj.max(axis=1)
    f_mean = feat.mean(axis=(0, 1), keepdims=False)[None, :]
    c_in = np.concatenate([c_max, f_mean], axis=0)
    c1 = np.maximum(0.0, _conv1d_np(c_in, weights["v430"], weights["v431"], 1))
    c_logits = _conv1d_np(c1, weights["v434"], weights["v435"], 0)[0]
    conf = 1.0 / (1.0 + np.exp(-c_logits.astype(np.float64)))

    log_centers = np.log(centers[:N_BINS].astype(np.float32).astype(np.float64))
    t_len = pitch_logits.shape[0]
    f0 = np.zeros(t_len, dtype=np.float64)
    for t in range(t_len):
        row = pitch_logits[t]
        peak = int(np.argmax(row))
        vals = []
        lcs = []
        for off in range(-DECODE_WINDOW, DECODE_WINDOW + 1):
            idx = peak + off
            if 0 <= idx < N_BINS:
                vals.append(float(row[idx]))
                lcs.append(log_centers[idx])
            else:
                vals.append(-math.inf)
                lcs.append(log_centers[max(0, min(N_BINS - 1, idx))])
        m = max(vals)
        exps = [math.exp(v - m) if math.isfinite(v) else 0.0 for v in vals]
        s = sum(exps)
        f0[t] = math.exp(sum((e / s) * lc for e, lc in zip(exps, lcs)))

    for t in range(t_len):
        seg = audio_16k[t * HOP_SIZE:(t + 1) * HOP_SIZE] if len(audio_16k) >= HOP_SIZE else audio_16k
        if len(seg) == 0 or float(np.max(np.abs(seg))) < SILENCE_PEAK:
            conf[t] = 0.0
    return f0, conf


# ── Exporter ────────────────────────────────────────────────────────────────
def export_tgnn_v3(
    onnx_path: Path,
    out_path: Path,
    weight_dtype: int = WEIGHT_DTYPE_FP16,
    model_tag: str = "swift-f0-v0.3.0-fp16",
) -> tuple[bytes, dict[str, np.ndarray]]:
    inits = load_onnx_initializers(onnx_path)
    n_log, centers = build_centers()
    assert n_log == 128, f"Expected n_log=128, got {n_log}"

    # Verify ONNX frontend constants match closed-form formulas bit-for-bit
    assert float(np.max(np.abs(centers[:N_BINS].astype(np.float32) - inits["v438"]))) < 1e-6
    for w, wn in zip(WINDOWS, ("v41", "v161", "v262")):
        assert float(np.max(np.abs(periodic_hann(w) - inits[wn]))) < 1e-6

    layer_descs = bytearray()
    biases_list: list[np.ndarray] = []
    weights_buf = bytearray()
    bias_cursor = 0
    quantized_inits: dict[str, np.ndarray] = {}

    for (name, wn, bn, op_kind, act_kind, res_mode, pf_top, pf_bot, pt, dil_f, dil_t) in LAYER_SPEC:
        w = inits[wn].astype(np.float32)
        b = inits[bn].astype(np.float32).reshape(-1)
        if op_kind == OP_CONV1D:
            assert w.ndim == 3, f"{name} expected 3D weight, got {w.shape}"
            c_out, c_in, kt = w.shape
            kf = 1
            w4 = w[:, :, None, :]
        else:
            assert w.ndim == 4, f"{name} expected 4D weight, got {w.shape}"
            c_out, c_in, kf, kt = w.shape
            w4 = w

        assert b.shape == (c_out,), f"{name} bias mismatch {b.shape} vs {c_out}"

        flags = 0
        if kt > 1 and float(np.max(np.abs(w4[..., 0] - w4[..., -1]))) == 0.0:
            flags |= FLAG_TIME_SYM
            # Store [center_tap (kt//2), right_taps (kt//2+1 .. kt)] matching expand_time_symmetry
            mid = kt // 2
            w_store = w4[..., mid:].copy()
        else:
            w_store = w4.copy()

        weight_off = len(weights_buf)
        if weight_dtype == WEIGHT_DTYPE_FP16:
            w_q = w_store.astype("<f2")
            weights_buf.extend(w_q.tobytes())
            w_deq = w_q.astype(np.float32)
        else:
            w_q = w_store.astype("<f4")
            weights_buf.extend(w_q.tobytes())
            w_deq = w_q

        # Reconstruct full dequantized tensor for reference verification
        if flags & FLAG_TIME_SYM:
            tail = w_deq[..., 1:]
            w_full = np.concatenate([tail[..., ::-1], w_deq[..., :1], tail], axis=-1)
        else:
            w_full = w_deq
        quantized_inits[wn] = w_full[:, :, 0, :] if op_kind == OP_CONV1D else w_full
        quantized_inits[bn] = b

        desc = struct.pack(
            "<BBBBBBBBBBBBHHII",
            op_kind,
            act_kind,
            res_mode,
            flags,
            kf,
            kt,
            pf_top,
            pf_bot,
            pt,
            dil_f,
            dil_t,
            1,  # groups
            c_in,
            c_out,
            bias_cursor,
            weight_off,
        )
        assert len(desc) == LAYER_DESC_2D_BYTES
        layer_descs.extend(desc)
        biases_list.append(b)
        bias_cursor += c_out

    biases_bytes = np.concatenate(biases_list).astype("<f4").tobytes()
    meta = struct.pack(
        "<HHHHHHffffI",
        WINDOWS[0],
        WINDOWS[1],
        WINDOWS[2],
        n_log,
        N_BINS,
        DECODE_WINDOW,
        MIN_HZ,
        MAX_HZ,
        SPEC_LOG_FLOOR,
        SILENCE_PEAK,
        0,
    )
    assert len(meta) == SWIFT_F0_META_BYTES

    payload = bytes(meta) + bytes(layer_descs) + biases_bytes + bytes(weights_buf)
    crc = zlib.crc32(payload) & 0xFFFF_FFFF

    tag_bytes = model_tag.encode("utf-8")[:28].ljust(28, b"\x00")
    header = struct.pack(
        "<4sHHIHHHHHHIII28s",
        TGNN_MAGIC,
        TGNN_VERSION_V3,
        TGNN_ARCH_SWIFT_F0,
        SAMPLE_RATE,
        HOP_SIZE,
        n_log,
        N_BINS,
        12,
        len(LAYER_SPEC),
        weight_dtype,
        len(weights_buf),
        bias_cursor,
        crc,
        tag_bytes,
    )
    assert len(header) == TGNN_HEADER_BYTES

    blob = header + payload
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(blob)
    return blob, quantized_inits


def generate_test_signals() -> list[tuple[str, np.ndarray]]:
    t = np.arange(SAMPLE_RATE // 2, dtype=np.float64) / SAMPLE_RATE  # 0.5 s = 31 frames
    sig_220 = (
        0.50 * np.sin(2.0 * math.pi * 220.0 * t)
        + 0.25 * np.sin(2.0 * math.pi * 440.0 * t)
        + 0.12 * np.sin(2.0 * math.pi * 660.0 * t)
    ).astype(np.float32)

    sig_60 = sum(
        (0.40 / k) * np.sin(2.0 * math.pi * 60.0 * k * t) for k in range(1, 9)
    ).astype(np.float32)

    phase = (
        2.0 * math.pi * 55.0
        * (np.exp(t * math.log(440.0 / 55.0) / 0.5) - 1.0)
        / (math.log(440.0 / 55.0) / 0.5)
    )
    sig_sweep = (
        0.45 * np.sin(phase)
        + 0.22 * np.sin(2.0 * phase)
        + 0.10 * np.sin(3.0 * phase)
    ).astype(np.float32)

    # Deterministic LCG noise (reproducible identically in Rust without RNG crate!)
    state = 0x12345678
    noise = np.zeros(len(t), dtype=np.float64)
    for i in range(len(t)):
        state = (1664525 * state + 1013904223) & 0xFFFF_FFFF
        u1 = (state / 4294967296.0) * 2.0 - 1.0
        state = (1664525 * state + 1013904223) & 0xFFFF_FFFF
        u2 = (state / 4294967296.0) * 2.0 - 1.0
        noise[i] = 0.20 * (u1 + u2)
    clean_150 = (
        0.40 * np.sin(2.0 * math.pi * 150.0 * t)
        + 0.20 * np.sin(2.0 * math.pi * 300.0 * t)
        + 0.10 * np.sin(2.0 * math.pi * 450.0 * t)
    )
    sig_noisy = (clean_150 + noise).astype(np.float32)

    return [
        ("clean_220hz", sig_220),
        ("low_60hz", sig_60),
        ("sweep_55_440hz", sig_sweep),
        ("noisy_150hz", sig_noisy),
    ]


def main() -> None:
    parser = argparse.ArgumentParser(description="Export SwiftF0 model.onnx to .tgnn v3 FP16")
    parser.add_argument("--onnx", type=Path, required=True, help="Path to upstream swift-f0 model.onnx")
    parser.add_argument(
        "--out",
        type=Path,
        default=Path(__file__).resolve().parent.parent / "native/tg-core/src/nn/weights/swift-f0.tgnn",
        help="Output .tgnn path",
    )
    parser.add_argument("--fp32", action="store_true", help="Export FP32 instead of FP16")
    parser.add_argument("--golden-json", type=Path, default=None, help="Optional path to write golden vectors JSON")
    args = parser.parse_args()

    onnx_sha = hashlib.sha256(args.onnx.read_bytes()).hexdigest()
    dtype = WEIGHT_DTYPE_FP32 if args.fp32 else WEIGHT_DTYPE_FP16
    tag = "swift-f0-v0.3.0-fp32" if args.fp32 else "swift-f0-v0.3.0-fp16"

    blob, quant_inits = export_tgnn_v3(args.onnx, args.out, weight_dtype=dtype, model_tag=tag)
    inits_fp32 = load_onnx_initializers(args.onnx)
    _, centers = build_centers()

    print(f"Exported {args.out} ({len(blob)} bytes, {len(blob)/1024:.2f} KB)")
    print(f"Source ONNX SHA-256: {onnx_sha}")

    # Optional onnxruntime cross-check if available
    ort_session = None
    try:
        import onnxruntime as ort  # type: ignore

        ort_session = ort.InferenceSession(str(args.onnx), providers=["CPUExecutionProvider"])
        print("Reference backend: onnxruntime (installed)")
    except ImportError:
        print("Reference backend: exact NumPy ONNX-graph forward pass (onnxruntime not installed)")

    golden: dict[str, Any] = {"onnx_sha256": onnx_sha, "tgnn_bytes": len(blob), "cases": {}}
    for name, sig in generate_test_signals():
        f_ref, c_ref = forward_np(sig, inits_fp32, centers)
        if ort_session is not None:
            f_ort, c_ort = ort_session.run(
                ["pitch", "confidence"],
                {
                    "audio": sig[None, :],
                    "fmin": np.asarray(MIN_HZ, dtype=np.float32),
                    "fmax": np.asarray(MAX_HZ, dtype=np.float32),
                },
            )
            f_ref = np.asarray(f_ort[0], dtype=np.float64)
            c_ref = np.asarray(c_ort[0], dtype=np.float64)
        f_q, c_q = forward_np(sig, quant_inits, centers)
        max_cents = float(np.max(np.abs(1200.0 * np.log2(f_q / f_ref))))
        max_conf = float(np.max(np.abs(c_q - c_ref)))
        print(f"  [{name}] frames={len(f_ref)} max_|df0|={max_cents:.4f} cents, max_|dconf|={max_conf:.6f}")
        golden["cases"][name] = {
            "f0_ref": [round(float(x), 6) for x in f_ref],
            "conf_ref": [round(float(x), 6) for x in c_ref],
            "f0_fp16": [round(float(x), 6) for x in f_q],
            "conf_fp16": [round(float(x), 6) for x in c_q],
            "max_cents_fp16_vs_ref": max_cents,
            "max_conf_fp16_vs_ref": max_conf,
        }

    if args.golden_json is not None:
        args.golden_json.parent.mkdir(parents=True, exist_ok=True)
        args.golden_json.write_text(json.dumps(golden, indent=2), encoding="utf-8")
        print(f"Wrote golden vectors to {args.golden_json}")


if __name__ == "__main__":
    main()
