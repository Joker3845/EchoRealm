# -*- coding: utf-8 -*-
"""
melody_detect.py — 人声旋律 MIDI 提取：把旋律声部（优先人声分离缓存 WAV）转成单音主旋律 MIDI

技术：Google Magenta Basic Pitch 的 contour 输出（每帧 88 键最强音高概率 = 单音旋律轮廓）
      + 复用 bpm_detect.py 的 BPM 检测把音符对齐到「拍」坐标系（与 chord_detect/编曲台一致）。
用法：
  python melody_detect.py --in <音频> --out <song.mid> [--json <meta.json>] [--ffmpeg <ffmpeg路径>]
输出：
  --out  标准 MIDI（四分音符分辨率 ppq=480，tick = 拍 × ppq，含 tempo meta，供编曲台 importMidi 落轨）
  --json 元信息 {ok, bpm, key, midi, noteCount, notes:[{start,end,midi,vel,confidence}], seconds}
全部本地离线推理，不联网。
"""
import argparse
import json
import os
import sys
import time

import numpy as np

# 复用 bpm_detect 的 BPM/调性检测（同目录，无新依赖）
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from bpm_detect import wav_to_mono_float, detect_bpm, detect_key  # noqa: E402

PPQ = 480                  # MIDI 四分音符分辨率
SILENCE_CONF = 0.30        # contour 概率低于此 → 视为静音帧
MIN_NOTE_FRAMES = 12       # 最短音符 120ms（帧率 100Hz）
MERGE_GAP_FRAMES = 10      # 音符间 ≤100ms 的缺口并入同一音符
VEL_MIN, VEL_MAX = 60, 100  # 力度随平均置信映射


def _vlq(n):
    """MIDI variable-length quantity"""
    out = [n & 0x7F]
    n >>= 7
    while n > 0:
        out.insert(0, (n & 0x7F) | 0x80)
        n >>= 7
    return bytes(out)


def write_midi(path, notes, bpm):
    """notes: [(start_beat, dur_beat, midi, vel)] → 标准 MIDI（format 0）"""
    events = []
    useq = int(round(60000000.0 / max(30.0, bpm)))   # tempo: 微秒/四分音符
    events.append((0, b"\xff\x51\x03" + bytes([(useq >> 16) & 0xFF, (useq >> 8) & 0xFF, useq & 0xFF])))
    for sb, db, mid, vel in notes:
        on = int(round(sb * PPQ))
        off = int(round((sb + db) * PPQ))
        if off <= on:
            continue
        events.append((on, b"\x90" + bytes([mid, vel])))
        events.append((off, b"\x80" + bytes([mid, 0])))
    events.sort(key=lambda e: e[0])
    trk = b""
    last = 0
    for tick, msg in events:
        trk += _vlq(tick - last) + msg
        last = tick
    trk += b"\x00\xff\x2f\x00"
    hdr = b"MThd" + (6).to_bytes(4, "big") + (0).to_bytes(2, "big") + (1).to_bytes(2, "big") \
        + PPQ.to_bytes(2, "big")
    with open(path, "wb") as f:
        f.write(hdr + b"MTrk" + len(trk).to_bytes(4, "big") + trk)


def extract_notes(contour):
    """contour: (n_frames, 88*3) — Basic Pitch 的轮廓输出每半音 3 个细频 bin。
    先 fold 成 88 键概率（跨 3 bin 求和）→ 每帧 argmax 得主音高。
    返回 [(start_s, end_s, midi, vel, conf)]"""
    n = len(contour)
    if n == 0:
        return []
    c88 = contour.reshape(n, 88, 3).sum(axis=2)      # (n, 88) 每半音概率
    idx = np.argmax(c88, axis=1)
    conf = np.max(c88, axis=1) / 3.0                 # 3 bin 求和均值，归一回 0-1 量级
    midis = idx + 21                                 # Basic Pitch 键位从 MIDI 21 起
    voiced = conf >= SILENCE_CONF
    notes = []
    i = 0
    while i < n:
        if not voiced[i]:
            i += 1
            continue
        j = i
        # 向后走：允许 ≤MERGE_GAP_FRAMES 的短暂静音缺口（内部无音高帧跳过）
        gap = 0
        while j < n:
            if voiced[j]:
                gap = 0
                j += 1
            elif gap < MERGE_GAP_FRAMES:
                gap += 1
                j += 1
            else:
                break
        end = j - gap                     # 去掉尾部静音缺口
        seg = midis[i:end]
        seg_conf = conf[i:end]
        if len(seg) >= MIN_NOTE_FRAMES:
            pitch = int(np.median(seg))   # 段内中位数音高，抗杂散
            c = float(np.mean(seg_conf))
            vel = int(VEL_MIN + (VEL_MAX - VEL_MIN) * min(1.0, max(0.0, (c - 0.3) / 0.5)))
            notes.append((i / 100.0, end / 100.0, pitch, vel, round(c, 3)))
        i = end + 1 if end > i else i + 1
    return notes


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True, help="输入音频（旋律声部，优先人声分离缓存）")
    ap.add_argument("--out", dest="out", required=True, help="输出 MIDI 路径")
    ap.add_argument("--json", dest="js", help="输出元信息 JSON 路径（可选）")
    ap.add_argument("--ffmpeg", dest="ffmpeg", default="ffmpeg")
    ap.add_argument("--bpm", dest="bpm", type=float, default=0.0,
                    help="已知 BPM（Java 侧从元数据缓存传入），>0 时跳过自测，音符直接按此对齐拍坐标")
    args = ap.parse_args()
    t0 = time.time()

    if not os.path.exists(args.src):
        print(json.dumps({"ok": False, "error": "输入文件不存在: " + args.src}, ensure_ascii=False))
        sys.exit(1)

    try:
        from basic_pitch import ICASSP_2022_MODEL_PATH
        from basic_pitch.inference import predict
    except Exception as e:
        print(json.dumps({"ok": False, "error": "basic_pitch 未安装: %s" % e}, ensure_ascii=False))
        sys.exit(1)

    result = {"ok": False, "bpm": 0.0, "key": None, "midi": None, "noteCount": 0,
              "notes": [], "path": args.src}
    try:
        # ① BPM / 调性：优先用外部已知 BPM（Java 从元数据缓存传入，避免对无人声前奏误判）；
        #    否则复用 bpm_detect（ffmpeg → 22050 mono），与和弦识别同一坐标系
        sr, data, err = wav_to_mono_float(args.src, args.ffmpeg)
        bpm = 0.0
        if args.bpm and 30.0 <= args.bpm <= 300.0:
            bpm = args.bpm
        elif err is None and data is not None:
            bpm = detect_bpm(data, sr)
        key, key_conf = (detect_key(data, sr) if err is None and data is not None else (None, 0.0))
        if bpm <= 0:
            bpm = 100.0
        result["bpm"] = bpm
        result["key"] = key
        result["key_confidence"] = key_conf

        # ② Basic Pitch contour：单音旋律轮廓
        model_output, _, _ = predict(args.src, model_or_model_path=ICASSP_2022_MODEL_PATH)
        contour = model_output["contour"]
        if contour is None or len(contour) == 0:
            result["error"] = "模型未产出旋律轮廓（音频过短或异常）"
        else:
            # ③ 帧 → 音符
            raw = extract_notes(contour)
            # ④ 秒 → 拍（与 chord_detect 对齐：beat = seconds * bpm / 60）
            beats_per_sec = bpm / 60.0
            notes = [(s * beats_per_sec, (e - s) * beats_per_sec, mid, vel, conf)
                     for (s, e, mid, vel, conf) in raw]
            notes = [(sb, db, mid, vel) for (sb, db, mid, vel, _) in notes if db >= 0.25]
            if not notes:
                result["error"] = "未提取到有效旋律音符（请确认音频含清晰人声）"
            else:
                outdir = os.path.dirname(os.path.abspath(args.out))
                os.makedirs(outdir, exist_ok=True)
                write_midi(args.out, notes, bpm)
                result["ok"] = True
                result["midi"] = args.out
                result["noteCount"] = len(notes)
                result["notes"] = [{"start": round(sb, 3), "end": round(sb + db, 3),
                                    "midi": mid, "vel": vel}
                                   for (sb, db, mid, vel) in notes[:2000]]
    except Exception as e:
        result["error"] = "旋律提取失败: %s" % str(e)[:300]

    result["seconds"] = round(time.time() - t0, 1)
    text = json.dumps(result, ensure_ascii=False)
    if args.js:
        os.makedirs(os.path.dirname(os.path.abspath(args.js)), exist_ok=True)
        with open(args.js, "w", encoding="utf-8") as f:
            f.write(text)
    print(text)
    sys.exit(0 if result["ok"] else 1)


if __name__ == "__main__":
    main()
