# -*- coding: utf-8 -*-
"""
mood_analyze.py - AI Mood 智能歌单
提取 BPM / RMS 能量 / 调性，规则映射情绪标签
输入: 音乐目录
输出: mood.json {歌曲路径: {bpm, energy, mood}}
"""
import sys, os, json, argparse
import librosa
import numpy as np

MOODS = {
    "happy":    "☀️ 治愈/开心",
    "sad":      "😢 伤感/晚安",
    "energetic": "🔥 嗨/运动",
    "calm":     "🌙 安静/学习",
}

def analyze_one(path):
    try:
        # 只采样前 30 秒，加快速度
        y, sr = librosa.load(path, sr=22050, duration=30, mono=True)
        # BPM
        tempo, _ = librosa.beat.beat_track(y=y, sr=sr)
        bpm = float(np.atleast_1d(tempo)[0])
        # RMS 能量
        rms = librosa.feature.rms(y=y)[0]
        energy = float(np.mean(rms))
        # 调性（简单：用 chroma 峰值判断大调/小调）
        chroma = librosa.feature.chroma_stft(y=y, sr=sr)
        key_idx = int(np.argmax(np.mean(chroma, axis=1)))
        major_keys = [0, 2, 4, 5, 7, 9, 11]  # C D E F G A B
        is_major = key_idx in major_keys
        return bpm, energy, is_major
    except Exception as e:
        return None, None, None

def classify(bpm, energy, is_major):
    if bpm is None:
        return "calm"
    if bpm >= 120 and energy >= 0.05:
        return "energetic"
    if bpm <= 85 and energy <= 0.04:
        return "sad"
    if is_major and energy >= 0.04:
        return "happy"
    return "calm"

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("dir", help="音乐目录")
    ap.add_argument("--out", default="mood.json")
    ap.add_argument("--ext", default=".flac,.mp3,.wav")
    args = ap.parse_args()
    exts = tuple("." + e.lstrip(".").lower() for e in args.ext.split(","))
    result = {}
    files = []
    for root, _, fs in os.walk(args.dir):
        for f in fs:
            if f.lower().endswith(exts):
                files.append(os.path.join(root, f))
    total = len(files)
    print("共 %d 首，开始分析..." % total)
    for i, path in enumerate(files):
        bpm, energy, is_major = analyze_one(path)
        if bpm is not None:
            mood = classify(bpm, energy, is_major)
            result[path] = {"bpm": round(bpm, 1), "energy": round(energy, 4), "major": is_major, "mood": mood}
        if (i + 1) % 20 == 0:
            print("进度 %d/%d" % (i + 1, total))
    with open(args.out, "w", encoding="utf-8") as f:
        for path, info in result.items():
            # properties 格式：路径=情绪（路径里的反斜杠转义）
            safe = path.replace("\\", "\\\\").replace(":", "\\:")
            f.write("%s=%s\n" % (safe, info["mood"]))
    print("完成！共分析 %d 首 -> %s" % (len(result), args.out))

if __name__ == "__main__":
    main()
