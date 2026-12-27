# -*- coding: utf-8 -*-
"""
chord_detect.py - 音频智能和弦识别
复用 bpm_detect.py 的 chroma 管线（ffmpeg → 22050Hz mono → numpy STFT → 频点映射 MIDI →
12 维 chroma → 模板匹配），本地离线运算，不联网。
用法：
  python chord_detect.py --in <音频> [--ffmpeg <ffmpeg路径>] [--out <json输出路径>] [--max-sec 600]
输出 JSON：
  {
    "ok": true, "path": "...", "bpm": 120.0, "key": "C major", "duration": 213.5,
    "chords": [
      {"start":0.0, "end":3.8, "beat":0.0, "dur_beats":4.0, "root":"C", "quality":"maj",
       "name":"C", "confidence":0.87, "low_conf":false},
      ...
    ],
    "seconds":1.3
  }
或 {"ok":false, "error":"..."}，退出码 1。
"""
import argparse, json, os, sys, time

# 让本脚本能直接 import 同目录的 bpm_detect.py（复用其 chroma 管线基础函数）
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bpm_detect  # noqa: E402  （wav_to_mono_float / detect_bpm / detect_key / NOTE_NAMES）

import numpy as np  # noqa: E402

# 和弦品质模板：音程（半音），0=根音。前三/四个为和弦音，根音权重最高
QUALITIES = {
    "maj":  [0, 4, 7],
    "min":  [0, 3, 7],
    "dim":  [0, 3, 6],
    "aug":  [0, 4, 8],
    "sus2": [0, 2, 7],
    "sus4": [0, 5, 7],
    "dom7": [0, 4, 7, 10],
    "maj7": [0, 4, 7, 11],
    "min7": [0, 3, 7, 10],
}
QUALITY_LIST = ["maj", "min", "dim", "aug", "sus2", "sus4", "dom7", "maj7", "min7"]
SUFFIX = {"maj": "", "min": "m", "dim": "dim", "aug": "aug", "sus2": "sus2",
          "sus4": "sus4", "dom7": "7", "maj7": "maj7", "min7": "m7"}

CONF_LOW = 0.55   # 帧匹配相关度低于该值 → 低置信
MIN_SEG_SEC = 0.9  # 短于该时长的片段并入邻居
MIN_BEATS = 2.0    # 量化后不足 2 拍 → 低置信
FRAME, HOP = 2048, 1024   # STFT 参数（与 bpm_detect.detect_key 同一套）
SMOOTH_WIN = 9            # 平滑窗（帧），约 0.42s


def build_templates():
    """为 12 根音 × 9 品质生成 12 维模板向量（根音 1.0，三音/五音 0.55，七音 0.4）"""
    tpls = {}
    for q, ivs in QUALITIES.items():
        for r in range(12):
            t = np.zeros(12, dtype=np.float64)
            for j, iv in enumerate(ivs):
                w = 1.0 if j == 0 else (0.4 if len(ivs) > 3 and j == 3 else 0.55)
                t[(r + iv) % 12] = max(t[(r + iv) % 12], w)
            n = np.linalg.norm(t)
            tpls[(r, q)] = t / (n + 1e-12)
    return tpls


TEMPLATES = build_templates()


def compute_chroma(data, sr, frame=FRAME, hop=HOP, fmin=60.0, fmax=4000.0, chunk=400):
    """逐帧 12 维 chroma（与 bpm_detect.detect_key 相同的 频点→MIDI→音级 映射）。
    分块 STFT 控制内存，返回 (n_frames, 12) 每帧 L1 归一化。"""
    win = np.hanning(frame).astype(np.float32)
    freqs = np.fft.rfftfreq(frame, 1.0 / sr)
    mask = (freqs >= fmin) & (freqs <= fmax)
    f = freqs[mask]
    midi = 69.0 + 12.0 * np.log2(f / 440.0)
    pc = np.mod(np.round(midi).astype(np.int64), 12)
    n_frames = (len(data) - frame) // hop
    if n_frames < 16:
        return None
    chromas = np.zeros((n_frames, 12), dtype=np.float32)
    for c0 in range(0, n_frames, chunk):
        c1 = min(n_frames, c0 + chunk)
        idx = np.arange(frame)[None, :] + hop * np.arange(c0, c1)[:, None]
        seg = data[idx] * win[None, :]
        spec = np.abs(np.fft.rfft(seg, axis=1)) ** 2
        s = spec[:, mask]
        for k in range(12):
            chromas[c0:c1, k] = s[:, pc == k].sum(axis=1)
    sums = chromas.sum(axis=1, keepdims=True) + 1e-9
    chromas /= sums
    return chromas


def match_frames(chromas):
    """每帧在 12×9 模板里找最佳 (root, quality)，返回 ids 与相关度分数。
    ids[:,0]=根音 0-11，ids[:,1]=品质索引（QUALITY_LIST 下标）。"""
    n_frames = len(chromas)
    best = np.zeros((n_frames, 2), dtype=np.int32)
    scores = np.zeros(n_frames, dtype=np.float32)
    # 向量化：把模板拼成 (108, 12) 矩阵，一次矩阵乘算出所有帧×模板的相关度
    keys = [(r, qi) for r in range(12) for qi in range(len(QUALITY_LIST))]
    T = np.array([TEMPLATES[(r, QUALITY_LIST[qi])] for (r, qi) in keys], dtype=np.float64)  # (108,12)
    norm_c = np.linalg.norm(chromas, axis=1, keepdims=True) + 1e-12
    C = (chromas / norm_c).astype(np.float64)
    sim = C @ T.T  # (n_frames, 108)
    arg = np.argmax(sim, axis=1)
    best[:, 0] = [keys[i][0] for i in arg]
    best[:, 1] = [keys[i][1] for i in arg]
    scores = sim[np.arange(n_frames), arg].astype(np.float32)
    return best, scores


def majority_smooth(best, win=SMOOTH_WIN):
    """滑窗多数表决平滑（对类别标签取众数，消除单帧抖动）。"""
    n = len(best)
    half = win // 2
    ids = best[:, 0] * 100 + best[:, 1]  # 合并成单标签
    out = np.empty_like(ids)
    for i in range(n):
        lo, hi = max(0, i - half), min(n, i + half + 1)
        seg = ids[lo:hi]
        vals, counts = np.unique(seg, return_counts=True)
        out[i] = vals[int(np.argmax(counts))]
    out_r = out // 100
    out_q = out - out_r * 100
    return np.stack([out_r, out_q], axis=1)


def segment_chords(best, scores, sr, bpm):
    """连续同标签帧 → 片段；短片段并入邻居；对齐到拍；输出和弦序列。"""
    n = len(best)
    if n == 0:
        return []
    beat_len = 60.0 / bpm if bpm and bpm > 0 else 0.5
    # 1) 游程编码
    segs = []  # (start_idx, end_idx_excl, root, quality)
    r0 = int(best[0][0]); q0 = int(best[0][1])
    s0 = 0
    for i in range(1, n + 1):
        if i == n or best[i][0] != r0 or best[i][1] != q0:
            segs.append([s0, i, r0, q0])
            if i < n:
                r0, q0 = int(best[i][0]), int(best[i][1])
                s0 = i
    # 2) 合并短片段（< MIN_SEG_SEC）
    if len(segs) > 1:
        merged = []
        for sg in segs:
            dur = (sg[1] - sg[0]) * HOP / sr
            if dur < MIN_SEG_SEC and merged:
                merged[-1][1] = sg[1]  # 并入前一段
                merged[-1][3] = merged[-1][3]
            else:
                merged.append(list(sg))
        segs = merged
    # 3) 转成输出项，按拍量化
    chords = []
    for (a, b, root, q) in segs:
        t0 = a * HOP / sr
        t1 = min(n * HOP / sr, b * HOP / sr)
        if t1 - t0 < 0.35:
            continue
        start_beat = int(round(t0 / beat_len))
        end_beat = max(start_beat + 1, int(round(t1 / beat_len)))
        conf = float(np.mean(scores[a:b]))
        dur_beats = end_beat - start_beat
        low = conf < CONF_LOW or dur_beats < MIN_BEATS
        chords.append({
            "start": round(t0, 3),
            "end": round(t1, 3),
            "beat": float(start_beat),
            "dur_beats": float(dur_beats),
            "root": bpm_detect.NOTE_NAMES[root],
            "quality": QUALITY_LIST[q],
            "name": bpm_detect.NOTE_NAMES[root] + SUFFIX[QUALITY_LIST[q]],
            "confidence": round(conf, 3),
            "low_conf": bool(low),
        })
    return chords


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--ffmpeg", default="ffmpeg")
    ap.add_argument("--out")
    ap.add_argument("--max-sec", type=float, default=600.0, help="最多分析前 N 秒（默认 600）")
    ap.add_argument("--bpm", type=float, default=0.0,
                    help="已知 BPM（Java 侧从元数据缓存传原曲 BPM；纯人声输入时能量自相关不可靠，必须用外部值）")
    a = ap.parse_args()
    t0 = time.time()
    result = {"ok": False, "path": a.src, "chords": []}
    try:
        sr, data, err = bpm_detect.wav_to_mono_float(a.src, a.ffmpeg)
        if err:
            result["error"] = err
        elif data is None or len(data) < sr * 3:
            result["error"] = "音频过短或无法解码（至少需要 3 秒）"
        else:
            # 限长分析，控制耗时
            if len(data) > int(sr * max(3.0, a.max_sec)):
                data = data[:int(sr * a.max_sec)]
            bpm = 0.0
            if a.bpm and 30.0 <= a.bpm <= 300.0:
                bpm = a.bpm   # 外部已知 BPM 优先（原曲 BPM，vocal 输入时可靠）
            else:
                bpm = bpm_detect.detect_bpm(data, sr)
            key, key_conf = bpm_detect.detect_key(data, sr)
            chromas = compute_chroma(data, sr)
            if chromas is None:
                result["error"] = "帧数不足，无法计算 chroma"
            else:
                best, scores = match_frames(chromas)
                best = majority_smooth(best)
                chords = segment_chords(best, scores, sr, bpm)
                if not chords:
                    result["error"] = "未识别到稳定和弦（音频可能是纯人声/纯打击乐或过短）"
                else:
                    result["ok"] = True
                    result["bpm"] = bpm if bpm > 0 else 0.0
                    result["key"] = key
                    result["key_confidence"] = key_conf
                    result["duration"] = round(len(data) / sr, 3)
                    result["chords"] = chords
    except Exception as e:
        result["error"] = str(e)[:300]
    result["seconds"] = round(time.time() - t0, 1)
    text = json.dumps(result, ensure_ascii=False)
    if a.out:
        try:
            d = os.path.dirname(os.path.abspath(a.out))
            if d:
                os.makedirs(d, exist_ok=True)
            with open(a.out, "w", encoding="utf-8") as f:
                f.write(text)
        except Exception as e:
            result["error"] = "写输出文件失败: " + str(e)[:200]
            text = json.dumps(result, ensure_ascii=False)
    print(text)
    sys.exit(0 if result["ok"] else 1)


if __name__ == "__main__":
    main()
