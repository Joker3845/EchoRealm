# -*- coding: utf-8 -*-
"""
transcribe.py — AI 自动扒谱：把旋律 WAV 转成标准 MIDI 文件

技术：Google Magenta Basic Pitch（端到端音高 + 起始 + 时值识别）
用法：
  python transcribe.py --in "vocal.wav" --out "song.mid"
输出：
  标准 MIDI（四分音符分辨率，音高 0-127，拍点按时值还原），供编曲台 Java 侧解析落轨。
"""
import argparse
import json
import os
import sys
import tempfile


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="inp", required=True, help="输入 WAV（旋律声部，人声/乐器）")
    ap.add_argument("--out", dest="out", required=True, help="输出 MIDI 路径")
    args = ap.parse_args()

    if not os.path.exists(args.inp):
        print(json.dumps({"ok": False, "error": "输入文件不存在: " + args.inp}))
        sys.exit(1)

    try:
        from basic_pitch import ICASSP_2022_MODEL_PATH
        from basic_pitch.inference import predict
    except Exception as e:
        print(json.dumps({"ok": False, "error": "basic_pitch 未安装: %s" % e}))
        sys.exit(1)

    try:
        outdir = os.path.dirname(os.path.abspath(args.out))
        os.makedirs(outdir, exist_ok=True)
        # predict() 返回 (模型输出, PrettyMIDI, 音符事件)，直接写出 MIDI 文件
        _, midi_data, _ = predict(args.inp, model_or_model_path=ICASSP_2022_MODEL_PATH)
        midi_data.write(args.out)
        print(json.dumps({"ok": True, "midi": args.out}))
    except Exception as e:
        print(json.dumps({"ok": False, "error": "扒谱失败: %s" % str(e)}))
        sys.exit(1)


if __name__ == "__main__":
    main()
