# -*- coding: utf-8 -*-
"""响度测量：EBU R128 集成响度（LUFS），用于跨歌曲音量拉齐（REPLAYGAIN 式）。
纯 ffmpeg ebur128 滤波 + 正则解析，无第三方库。
用法：python loudness.py --in <音频> --ffmpeg <ffmpeg> [--out <json>]
输出：{"ok":true,"lufs":-14.2,"path":"...","seconds":1.5}
"""
import argparse, json, re, subprocess, sys, time

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--ffmpeg", default="ffmpeg")
    ap.add_argument("--out")
    a = ap.parse_args()
    t0 = time.time()
    result = {"ok": False, "lufs": 0.0, "path": a.src}
    try:
        # ebur128 全曲测量：输出 Summary: I: -xx.x LUFS
        r = subprocess.run([a.ffmpeg, "-nostats", "-i", a.src,
                            "-filter_complex", "ebur128", "-f", "null", "-"],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        out = r.stdout.decode("utf-8", "replace")
        # 取最后一个 I: 匹配（开头是初始静音段 -70，末尾才是 Summary 最终集成响度）
        matches = list(re.finditer(r"I:\s*(-?[\d.]+)\s*LUFS", out))
        m = matches[-1] if matches else None
        if not m:
            result["error"] = "无法解析响度（音频过短或损坏？）"
        else:
            lufs = float(m.group(1))
            # 无效值（ffmpeg 对静音输出 -inf / 0 时修正）
            if lufs < -70:
                result["error"] = "音频太安静，无法测量"
            else:
                result["ok"] = True
                result["lufs"] = round(lufs, 1)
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
