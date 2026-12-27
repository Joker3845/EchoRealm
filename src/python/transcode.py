# -*- coding: utf-8 -*-
"""
transcode.py — Python 层：音频格式转码器

职责：
  用 ffmpeg 把任意格式（MP3/FLAC/M4A...）转成标准 WAV（44100Hz/16bit/立体声），
  供 C 播放内核直接播放。缓存已存在时跳过，避免重复转码。

用法：
  python transcode.py --in "song.flac" --out "cache\\song.wav" --ffmpeg "bin\\ffmpeg.exe"
"""
import argparse
import json
import os
import subprocess
import sys
import time


def cleanup_stale_wavs(cache_dir, max_age_days=3, keep_recent=50):
    """清理过期转码缓存：删除超过 max_age_days 天、且不在最近 keep_recent 个内的 wav。
    Windows 下被播放器占用（正在播）的文件删除会失败，正好安全跳过。"""
    try:
        if not os.path.isdir(cache_dir):
            return
        now = time.time()
        cutoff = now - max_age_days * 86400
        files = []
        for name in os.listdir(cache_dir):
            if not name.lower().endswith(".wav"):
                continue
            p = os.path.join(cache_dir, name)
            try:
                files.append((os.path.getmtime(p), p))
            except Exception:
                pass
        files.sort(reverse=True)
        for i, (mt, p) in enumerate(files):
            if i >= keep_recent and mt < cutoff:
                try:
                    os.remove(p)
                except Exception:
                    pass
    except Exception:
        pass


def main():
    parser = argparse.ArgumentParser(description="Transcode audio to WAV via ffmpeg")
    parser.add_argument("--in", dest="src", required=True, help="source audio file")
    parser.add_argument("--out", required=True, help="target wav file")
    parser.add_argument("--ffmpeg", default="ffmpeg", help="ffmpeg executable path")
    args = parser.parse_args()

    if not os.path.isfile(args.src):
        print(json_error("源文件不存在: %s" % args.src))
        sys.exit(1)

    # 顺手清理过期转码缓存（每次转码前跑一次，开销可忽略）
    cleanup_stale_wavs(os.path.dirname(args.out))

    # 缓存命中：文件存在且比源文件新 → 直接复用
    if os.path.isfile(args.out):
        try:
            if os.path.getmtime(args.out) >= os.path.getmtime(args.src):
                print(json_ok(args.out))
                return
        except Exception:
            pass

    os.makedirs(os.path.dirname(args.out), exist_ok=True)

    # 统一转成 44.1kHz/16bit/双声道 WAV，保证 waveOut 全兼容
    cmd = [
        args.ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
        "-i", args.src,
        "-ar", "44100", "-ac", "2", "-sample_fmt", "s16",
        args.out,
    ]
    try:
        r = subprocess.run(cmd, capture_output=True, timeout=600)
    except Exception as e:
        print(json_error("转码进程异常: %s" % e))
        sys.exit(2)

    if r.returncode != 0:
        err = r.stderr.decode("utf-8", "ignore")[-300:]
        print(json_error("转码失败: %s" % err))
        sys.exit(3)

    if not os.path.isfile(args.out):
        print(json_error("未生成输出文件"))
        sys.exit(4)

    print(json_ok(args.out))


def json_error(msg):
    return json.dumps({"ok": False, "error": msg}, ensure_ascii=False)


def json_ok(path):
    return json.dumps({"ok": True, "out": path}, ensure_ascii=False)


if __name__ == "__main__":
    main()
