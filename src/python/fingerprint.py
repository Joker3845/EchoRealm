# -*- coding: utf-8 -*-
"""轻量音频指纹：频谱特征向量，用于同一首歌不同版本（原唱/翻唱/混音）的声纹匹配。
不依赖第三方库（纯 numpy），输入任意音频 → 输出 ~51 维归一化特征。
用法：python fingerprint.py --in <音频> --ffmpeg <ffmpeg> [--out <json>]
输出：{"ok":true,"vec":[...],"seconds":0.8,"duration":235.0}
特征构成：
  前 60 秒 → 22050Hz mono → STFT → 24 频带能量
  [24 频带能量均值] + [24 频带能量方差] + [频谱质心均值/方差] + [节奏自相关峰值位置] = 51 维
"""
import argparse, json, os, subprocess, sys, tempfile, time
import numpy as np

N_BANDS = 24
MAX_SECONDS = 60.0

def load_mono(path, ffmpeg, max_seconds=MAX_SECONDS):
    """ffmpeg 转 22050Hz mono PCM16 到临时文件，返回 float32 数组（截取前 max_seconds）"""
    tmp = tempfile.NamedTemporaryFile(suffix=".wav", delete=False)
    tmp.close()
    try:
        r = subprocess.run([ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
                            "-i", path, "-ac", "1", "-ar", "22050",
                            "-c:a", "pcm_s16le", tmp.name],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if r.returncode != 0:
            return None, "ffmpeg 转换失败"
        import wave
        w = wave.open(tmp.name, "rb")
        sr = w.getframerate()
        n = w.getnframes()
        raw = w.readframes(n)
        w.close()
        data = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        limit = int(sr * max_seconds)
        if len(data) > limit:
            data = data[:limit]
        return data, None
    finally:
        try: os.remove(tmp.name)
        except Exception: pass

def fingerprint(data, sr, n_bands=N_BANDS):
    if data is None or len(data) < sr:
        return None
    n_fft = 2048
    hop = 1024
    n_frames = (len(data) - n_fft) // hop
    if n_frames < 8:
        return None
    idx = np.arange(n_fft)[None, :] + hop * np.arange(n_frames)[:, None]
    seg = data[idx] * np.hanning(n_fft).astype(np.float32)
    spec = np.abs(np.fft.rfft(seg, n=n_fft, axis=1))
    freqs = np.fft.rfftfreq(n_fft, 1.0 / sr)
    # 24 个对数频带（40Hz - 10kHz）
    lo = np.log2(40.0); hi = np.log2(10000.0)
    edges = 2.0 ** np.linspace(lo, hi, n_bands + 1)
    band_energy = np.zeros((n_frames, n_bands), dtype=np.float32)
    for b in range(n_bands):
        m = (freqs >= edges[b]) & (freqs < edges[b + 1])
        if m.any():
            band_energy[:, b] = np.sqrt((spec[:, m] ** 2).mean(axis=1) + 1e-12)
    # 频谱质心（每帧）
    spec_pow = spec ** 2
    denom = spec_pow.sum(axis=1) + 1e-12
    centroid = (spec_pow * freqs[None, :]).sum(axis=1) / denom
    # 节奏：低频带(40-200Hz)包络自相关峰值
    m_low = (freqs >= 40.0) & (freqs < 200.0)
    if m_low.any():
        low_env = np.sqrt((spec[:, m_low] ** 2).mean(axis=1) + 1e-12)
        low_env = low_env - low_env.mean()
        corr = np.correlate(low_env, low_env, "full")[len(low_env) - 1:]
        corr = corr / (corr[0] + 1e-12)
        frames_per_sec = sr / float(hop)
        k_min = int(frames_per_sec * 60.0 / 200.0) + 1
        k_max = int(frames_per_sec * 60.0 / 60.0) + 1
        if k_max > k_min and len(corr) > k_max:
            rhythm = float(np.argmax(corr[k_min:k_max]) + k_min)
        else:
            rhythm = 0.0
    else:
        rhythm = 0.0
    feats = []
    feats.extend(band_energy.mean(axis=0).tolist())          # 24
    feats.extend(band_energy.std(axis=0).tolist())           # 24
    feats.append(float(centroid.mean()))                     # 1
    feats.append(float(centroid.std()))                      # 1
    feats.append(rhythm)                                     # 1
    vec = np.asarray(feats, dtype=np.float64)
    nrm = np.linalg.norm(vec)
    if nrm > 0:
        vec = vec / nrm
    return vec

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--ffmpeg", default="ffmpeg")
    ap.add_argument("--out")
    a = ap.parse_args()
    t0 = time.time()
    result = {"ok": False, "vec": [], "path": a.src, "duration": 0.0}
    try:
        data, err = load_mono(a.src, a.ffmpeg)
        if err:
            result["error"] = err
        else:
            result["duration"] = round(len(data) / 22050.0, 1)
            vec = fingerprint(data, 22050)
            if vec is None:
                result["error"] = "音频过短或无法分析"
            else:
                result["ok"] = True
                result["vec"] = [round(float(x), 6) for x in vec]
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
