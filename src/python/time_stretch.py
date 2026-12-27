#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""time_stretch.py — 音频时间拉伸（变速不变调 / BPM 对齐）
相位声码器（Phase Vocoder）：STFT → 相位累加 → 时间缩放 → 重叠相加重建。
只依赖 numpy + stdlib wave，纯本地离线，不新增任何库。
用法：
  python time_stretch.py --in <wav> --rate <x> --out <out.wav> [--json <log.json>]
  rate > 1：加速（时长缩短，如工程 BPM 高于原曲）；0 < rate < 1：减速（时长拉长）。
  音高 / 调性 / 音色不变，只改变时长与节拍密度。
"""
import argparse
import json
import os
import sys
import time
import wave

import numpy as np

SR_DEFAULT = 44100
FRAME = 2048          # STFT 窗长
HOP = 256             # 分析帧移（高时间分辨率，相位平滑）
MIN_RATE = 0.5        # 软限制范围（Java 侧 0.6-1.7 提示，这里兜底 0.5-2.0）
MAX_RATE = 2.0


def read_wav(path):
    """读标准 PCM WAV → (sr, data)  data: float32 [-1,1]，形状 (n,) 单声道或 (n,ch)"""
    with wave.open(path, 'rb') as w:
        sr = w.getframerate()
        n = w.getnframes()
        ch = w.getnchannels()
        raw = w.readframes(n)
    dtype = np.int16
    data = np.frombuffer(raw, dtype=dtype).astype(np.float32) / 32768.0
    if ch > 1:
        data = data.reshape(-1, ch)
    return sr, data


def write_wav(path, sr, data):
    """写标准 PCM 16bit WAV（与 Java AudioSystem 兼容）"""
    d = np.clip(data, -1.0, 1.0)
    if d.ndim == 1:
        ch = 1
    else:
        ch = d.shape[1]
    raw = (d * 32767.0).astype(np.int16).tobytes()
    dirp = os.path.dirname(os.path.abspath(path))
    if dirp and not os.path.exists(dirp):
        os.makedirs(dirp, exist_ok=True)
    with wave.open(path, 'wb') as w:
        w.setnchannels(ch)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(raw)


def phase_vocoder(x, rate):
    """相位声码器时间伸缩（单声道）。
    rate>1 加速（时长 /rate），0<rate<1 减速（时长 /rate）。
    相位累加 + 频率偏差修正，保证音高不变。"""
    n = len(x)
    if n < FRAME + HOP:
        # 太短直接线性插值
        out_len = int(n / rate)
        return np.interp(np.linspace(0, n - 1, out_len), np.arange(n), x).astype(np.float32)
    win = np.hanning(FRAME).astype(np.float32)
    freqs = np.fft.rfftfreq(FRAME, 1.0 / SR_DEFAULT)
    omega = 2.0 * np.pi * freqs * HOP / SR_DEFAULT   # 每帧固有相位步进

    n_frames = max(1, (n - FRAME) // HOP + 1)
    frames = np.zeros((n_frames, FRAME // 2 + 1), dtype=np.complex128)
    for m in range(n_frames):
        start = m * HOP
        seg = x[start:start + FRAME]
        if len(seg) < FRAME:
            seg = np.concatenate([seg, np.zeros(FRAME - len(seg), dtype=np.float32)])
        frames[m] = np.fft.rfft(seg * win)

    synth_hop = HOP * rate
    out_len = int(n / rate)
    out = np.zeros(out_len + FRAME, dtype=np.float64)
    win_sum = np.zeros(out_len + FRAME, dtype=np.float64)
    win2 = (win * win).astype(np.float64)

    phase = np.angle(frames[0])
    for m in range(n_frames):
        mag = np.abs(frames[m])
        if m > 0:
            dp = np.angle(frames[m]) - np.angle(frames[m - 1]) - omega
            dp -= 2.0 * np.pi * np.round(dp / (2.0 * np.pi))   # 相位差主值化（频率偏差）
            phase += (omega + dp) * rate
        out_frame = np.fft.irfft(mag * np.exp(1j * phase), n=FRAME).astype(np.float64)
        pos = int(round(m * synth_hop))
        if pos >= out_len:
            break
        out[pos:pos + FRAME] += out_frame * win
        win_sum[pos:pos + FRAME] += win2
    win_sum[win_sum < 1e-3] = 1e-3
    out /= win_sum
    return out[:out_len].astype(np.float32)


def stretch(path, rate):
    """处理整个文件（逐声道相位声码器）→ (sr, out_data)"""
    sr, data = read_wav(path)
    if data.ndim == 1:
        out = phase_vocoder(data, rate)
    else:
        cols = [phase_vocoder(data[:, c], rate) for c in range(data.shape[1])]
        out = np.stack(cols, axis=1)
    return sr, out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--rate", type=float, required=True, help="拉伸比例：工程BPM/原曲BPM（>1 加速，<1 减速）")
    ap.add_argument("--out", dest="out", required=True)
    ap.add_argument("--json", dest="json_out")
    a = ap.parse_args()

    t0 = time.time()
    result = {"ok": False, "path": a.src, "rate": a.rate}
    try:
        rate = a.rate
        if rate < MIN_RATE or rate > MAX_RATE:
            rate = min(MAX_RATE, max(MIN_RATE, rate))
            result["clamped"] = True
        sr, out = stretch(a.src, rate)
        write_wav(a.out, sr, out)
        result["ok"] = True
        result["sr"] = sr
        result["in_secs"] = round(len(out) / sr * rate, 3)
        result["out_secs"] = round(len(out) / sr, 3)
        result["seconds"] = round(time.time() - t0, 2)
    except Exception as e:
        result["error"] = str(e)
    if a.json_out:
        with open(a.json_out, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False)
    print(json.dumps(result, ensure_ascii=False))
    sys.exit(0 if result["ok"] else 1)


if __name__ == "__main__":
    main()
