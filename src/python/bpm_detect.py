# -*- coding: utf-8 -*-
"""BPM 检测：ffmpeg 转 22.05kHz mono → 能量包络 → FFT 自相关 → 找 60-200BPM 峰值。
不依赖 librosa，纯 numpy。用法：
  python bpm_detect.py --in <音频> --ffmpeg <ffmpeg路径> [--out <json输出路径>]
输出 JSON：{"ok":true,"bpm":128.5,"path":"...","seconds":1.2} 或 {"ok":false,"error":"..."}
"""
import argparse, json, os, subprocess, sys, tempfile, time
import numpy as np

BPM_MIN, BPM_MAX = 60.0, 200.0

# Krumhansl-Schmuckler 调性 key profile（标准值，24 调）
MAJOR_PROFILE = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88])
MINOR_PROFILE = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17])
NOTE_NAMES = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]

def wav_to_mono_float(path, ffmpeg):
    """ffmpeg 转 22050Hz mono PCM16 wav 到临时文件，返回 (采样率, float32数组)"""
    tmp = tempfile.NamedTemporaryFile(suffix=".wav", delete=False)
    tmp.close()
    try:
        r = subprocess.run([ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
                            "-i", path, "-ac", "1", "-ar", "22050",
                            "-c:a", "pcm_s16le", tmp.name],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if r.returncode != 0:
            return 22050, None, "ffmpeg 转换失败: " + r.stdout.decode("utf-8", "replace")[:200]
        import wave
        w = wave.open(tmp.name, "rb")
        sr = w.getframerate()
        n = w.getnframes()
        raw = w.readframes(n)
        w.close()
        data = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        return sr, data, None
    finally:
        try: os.remove(tmp.name)
        except Exception: pass

def detect_bpm(data, sr, hop=512, frame=1024):
    """能量包络 → FFT 自相关 → BPM"""
    if data is None or len(data) < sr * 2:
        return 0.0
    # 包络 RMS
    n_frames = (len(data) - frame) // hop
    if n_frames < 64:
        return 0.0
    idx = np.arange(frame)[None, :] + hop * np.arange(n_frames)[:, None]
    seg = data[idx]
    env = np.sqrt((seg ** 2).mean(axis=1) + 1e-12)
    env = env - env.mean()
    # 加窗防边缘伪峰
    win = np.hanning(len(env)).astype(np.float32)
    env = env * win
    # FFT 自相关
    n = 1
    while n < 2 * len(env): n *= 2
    spec = np.fft.rfft(env, n)
    corr = np.fft.irfft(spec * np.conj(spec), n)[:len(env)]
    corr = corr / (corr[0] + 1e-12)
    # 候选周期范围：BPM 60-200 → 帧周期
    frames_per_sec = sr / float(hop)
    k_min = int(frames_per_sec * 60.0 / BPM_MAX)  # 200BPM → 最短周期
    k_max = int(frames_per_sec * 60.0 / BPM_MIN) + 1  # 60BPM → 最长周期
    k_min = max(k_min, 2)
    if k_max <= k_min:
        return 0.0
    seg2 = corr[k_min:k_max]
    k = k_min + int(np.argmax(seg2))
    # 峰值纯度（越高越可信）
    peak = corr[k]
    if peak < 0.15:
        return 0.0
    # 半速校正：若半周期处自相关也几乎一样强（如 120BPM 被检成 60BPM），取倍频（更短周期）
    k_half = int(round(k / 2.0))
    if k_half >= k_min and corr[k_half] >= 0.85 * corr[k]:
        k = k_half
    # 抛物线插值细化
    if 1 <= k - k_min < len(seg2) - 1:
        y0, y1, y2 = corr[k - 1], corr[k], corr[k + 1]
        denom = y0 - 2 * y1 + y2
        if abs(denom) > 1e-9:
            delta = 0.5 * (y0 - y2) / denom
            if abs(delta) < 1.0:
                k += delta
    bpm = 60.0 * frames_per_sec / k
    return round(float(bpm), 1)

def detect_key(data, sr, hop=1024, frame=2048, max_seconds=90):
    """Krumhansl-Schmuckler 调性检测：STFT → 累积 chroma → 24 key profile 相关。
    只分析前 max_seconds（调性全曲一致，取前段足够且快）。返回 (key名, 置信度)。"""
    if data is None or len(data) < sr * 3:
        return None, 0.0
    n_lim = min(len(data), sr * max_seconds)
    n_frames = (n_lim - frame) // hop
    if n_frames < 16:
        return None, 0.0
    win = np.hanning(frame).astype(np.float32)
    chroma = np.zeros(12)
    for i in range(n_frames):
        seg = data[i * hop:i * hop + frame] * win
        spec = np.abs(np.fft.rfft(seg)) ** 2
        freqs = np.fft.rfftfreq(frame, 1.0 / sr)
        mask = (freqs >= 80) & (freqs <= 4000)
        f = freqs[mask]
        s = spec[mask]
        if f.size == 0:
            continue
        midi = 69 + 12 * np.log2(f / 440.0)
        pc = np.mod(np.round(midi), 12).astype(int)
        np.add.at(chroma, pc, s)
    if chroma.sum() < 1e-9:
        return None, 0.0
    chroma = chroma / (chroma.sum() + 1e-12)
    norm_c = np.linalg.norm(chroma)
    best_name, best_corr, best_tonic, best_major = None, -1.0, 0, True
    for tonic in range(12):
        for is_major, prof in ((True, MAJOR_PROFILE), (False, MINOR_PROFILE)):
            corr = float(np.dot(chroma, np.roll(prof, tonic)) /
                         (norm_c * np.linalg.norm(prof) + 1e-12))
            if corr > best_corr:
                best_corr, best_tonic, best_major = corr, tonic, is_major
    name = NOTE_NAMES[best_tonic] + (" major" if best_major else " minor")
    return name, round(best_corr, 2)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--ffmpeg", default="ffmpeg")
    ap.add_argument("--out")
    a = ap.parse_args()
    t0 = time.time()
    result = {"ok": False, "bpm": 0.0, "key": None, "path": a.src}
    try:
        sr, data, err = wav_to_mono_float(a.src, a.ffmpeg)
        if err:
            result["error"] = err
        else:
            bpm = detect_bpm(data, sr)
            key, key_conf = detect_key(data, sr)
            if bpm <= 0 and key is None:
                result["error"] = "BPM/调性无法稳定识别（可能无人声节奏或音频过短）"
            else:
                result["ok"] = True
                result["bpm"] = bpm
                result["key"] = key
                result["key_confidence"] = key_conf
    except Exception as e:
        result["error"] = str(e)[:200]
    result["seconds"] = round(time.time() - t0, 1)
    text = json.dumps(result, ensure_ascii=False)
    if a.out:
        with open(a.out, "w", encoding="utf-8") as f:
            f.write(text)
    print(text)
    sys.exit(0 if result["ok"] else 1)

if __name__ == "__main__":
    main()
