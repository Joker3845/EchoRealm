# -*- coding: utf-8 -*-
"""
vocal_split.py — AI 人声/伴奏分离（Demucs htdemucs，GPU/CPU 自动）

职责：
  用 Demucs 把任意音频分离出"纯人声"（去伴奏）或"纯伴奏"（去人声）轨道，
  输出 44.1kHz/16bit/立体声 WAV，供 C 播放内核直接播放。
  结果缓存：目标 wav 已存在则跳过，避免重复分离。

用法：
  python vocal_split.py --in "song.flac" --out "vocals\\hash.wav" [--mode vocal|instrumental|vocallite|stems] [--model htdemucs] [--ffmpeg "bin\\ffmpeg.exe"]

说明：
  - Demucs 把音频分成 4 轨：drums(鼓)、bass(贝斯)、other(其他乐器)、vocals(人声)。
  - --mode vocal        → 只输出 vocals 轨（人声，去伴奏）
  - --mode instrumental → 输出 drums+bass+other 合并（伴奏，去人声，KTV 跟唱）
  - --mode vocallite    → 输出 other+vocals 合并（人声+旋律乐器，去鼓去贝斯，不插电版）
  - --mode stems        → 输出各轨独立 wav（混音台用）：out 作前缀，生成
                         <out>_drums.wav / <out>_bass.wav / <out>_other.wav / <out>_vocals.wav
  - GPU 可用时自动用 GPU（1 分钟左右一首），否则回退 CPU。
  - 输出 JSON：{"ok":true,"out":"...","mode":"vocal","seconds":123.4}
"""
import argparse
import json
import os
import subprocess
import sys
import tempfile
import time

# Windows 下 Python stdout 默认 GBK，Java 侧按 UTF-8 读会把中文进度变乱码方块；
# 强制 stdout/stderr 统一 UTF-8（Python 3.7+），编码不匹配问题根治。
if sys.version_info >= (3, 7):
    try:
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stderr.reconfigure(encoding="utf-8")
    except Exception:
        pass

# HuggingFace 国内镜像（模型权重/config 联网校验用，避免连接超时）
os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")

# Demucs 模型缓存：优先使用随包分发的 torch_cache（安装根），避免换机器后联网下载/找不到。
# 布局：{安装根}\torch_cache\hub\checkpoints\*.th；从脚本目录向上最多找 4 级。
def _find_torch_cache(start):
    d = start
    for _ in range(4):
        cand = os.path.join(d, "torch_cache")
        if os.path.isdir(cand):
            return cand
        d = os.path.dirname(d)
    return None

_tc = _find_torch_cache(os.path.dirname(os.path.abspath(__file__)))
if _tc:
    os.environ.setdefault("TORCH_HOME", _tc)

# 内存友好：CPU 推理限制 torch/MKL/OMP 线程数，降低内存峰值。
# 老机器（8GB）分离时内存不足会触发 Windows 换页，导致"越来越慢"。
os.environ.setdefault("OMP_NUM_THREADS", "2")
os.environ.setdefault("MKL_NUM_THREADS", "2")
os.environ.setdefault("NUMEXPR_NUM_THREADS", "2")
os.environ.setdefault("TORCH_NUM_THREADS", "2")

def json_out(**kw):
    print(json.dumps(kw, ensure_ascii=False))
    sys.stdout.flush()

def main():
    parser = argparse.ArgumentParser(description="AI vocal separation via Demucs")
    parser.add_argument("--in", dest="src", required=True, help="source audio file")
    parser.add_argument("--out", required=True, help="target vocals wav path")
    parser.add_argument("--model", default="htdemucs", help="demucs model name")
    parser.add_argument("--mode", default="vocal", choices=["vocal", "instrumental", "vocallite", "stems"],
                        help="vocal=纯人声 instrumental=纯伴奏 vocallite=人声+旋律乐器 stems=各轨独立输出(混音台,4/6轨随模型)")
    parser.add_argument("--ffmpeg", default="ffmpeg", help="ffmpeg executable path")
    args = parser.parse_args()

    # demucs 内部用 subprocess 调 ffmpeg 解码（走 PATH），必须让自带 ffmpeg 可被发现
    ffmpeg_dir = os.path.dirname(os.path.abspath(args.ffmpeg))
    if ffmpeg_dir and ffmpeg_dir not in os.environ.get("PATH", ""):
        os.environ["PATH"] = ffmpeg_dir + os.pathsep + os.environ.get("PATH", "")

    if not os.path.isfile(args.src):
        json_out(ok=False, error="源文件不存在: %s" % args.src)
        return 1

    # 缓存命中：目标已存在且比源文件新 → 直接复用
    if os.path.isfile(args.out):
        try:
            if os.path.getmtime(args.out) >= os.path.getmtime(args.src):
                json_out(ok=True, out=args.out, cached=True)
                return 0
        except Exception:
            pass

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)

    t0 = time.time()
    try:
        import numpy as np
        import torch
        import soundfile as sf
        from demucs.pretrained import get_model
        from demucs.apply import apply_model
    except Exception as e:
        json_out(ok=False, error="Demucs 未安装或导入失败: %s" % e)
        return 2

    def _tone_correct(x, sr):
        """不插电听感修正：低切 130Hz 去浑浊 + 6kHz 以上提升约 4dB，补偿 Demucs 分离的高频损失（发闷/模糊）"""
        n = x.shape[-1]
        if n < 8192:
            return x
        block = 131072          # ~3 秒 @44.1k，分块 FFT 防长音频振铃
        hop = block // 2
        ch, L = x.shape
        out = np.zeros_like(x)
        win = np.hanning(block)
        freqs = np.fft.rfftfreq(block, 1.0 / sr)
        gain = np.ones(block // 2 + 1)
        low = freqs < 130.0
        if low.any():
            gain[low] = np.linspace(0.15, 1.0, int(low.sum())) ** 0.6
        hb = 10.0 ** (4.0 / 20.0)
        hi = freqs > 6000.0
        if hi.any():
            gain[hi] *= 1.0 + (hb - 1.0) * (freqs[hi] - 6000.0) / max(sr / 2.0 - 6000.0, 1.0)
        for start in range(0, L, hop):
            seg = x[:, start:start + block]
            sl = seg.shape[-1]
            if sl < 2048:
                break
            pad = np.zeros((ch, block - sl))
            seg = np.concatenate([seg, pad], axis=1)
            S = np.fft.rfft(seg * win, axis=1)
            S *= gain
            y = np.fft.irfft(S, n=block, axis=1) * win
            out[:, start:start + sl] += y[:, :sl]
        return out

    def _hp(x, sr, cutoff=160.0):
        """高通：cutoff 以下渐变衰减。用于切掉 Demucs vocals 轨残留的低频乐器（贝斯/鼓泄漏），
        避免不插电混音时人声轨与乐器轨叠加发糊、互串、出 AI 味"""
        n = x.shape[-1]
        if n < 8192:
            return x
        block = 131072
        hop = block // 2
        ch, L = x.shape
        out = np.zeros_like(x)
        win = np.hanning(block)
        freqs = np.fft.rfftfreq(block, 1.0 / sr)
        gain = np.ones(block // 2 + 1)
        low = freqs < cutoff
        if low.any():
            gain[low] = np.linspace(0.08, 1.0, int(low.sum())) ** 0.8
        for start in range(0, L, hop):
            seg = x[:, start:start + block]
            sl = seg.shape[-1]
            if sl < 2048:
                break
            pad = np.zeros((ch, block - sl))
            seg = np.concatenate([seg, pad], axis=1)
            S = np.fft.rfft(seg * win, axis=1)
            S *= gain
            y = np.fft.irfft(S, n=block, axis=1) * win
            out[:, start:start + sl] += y[:, :sl]
        return out

    try:
        device = "cuda" if torch.cuda.is_available() else "cpu"
        if device == "cpu":
            # 老电脑内存有限：限制线程数、降低内存峰值
            torch.set_num_threads(2)
        json_out(ok=False, progress="加载模型 %s（%s 加速，首次需下载约 80MB）…" % (
            args.model, "GPU" if device == "cuda" else "CPU"))
        model = get_model(args.model)
        model.to(device)
        model.eval()

        json_out(ok=False, progress="读取音频…")
        # 方式一：soundfile 直接读（采样率匹配时最快，无需外部命令）
        wav_t = None
        try:
            data, sr = sf.read(args.src, dtype="float32", always_2d=True)  # [T, ch]
            if sr == model.samplerate:
                wav_t = torch.from_numpy(data.T)  # [ch, T]
        except Exception:
            wav_t = None
        tmp_src = None
        if wav_t is None:
            # 方式二：ffmpeg 转标准 WAV（-ar 44100 统一重采样）再读，兜底
            tmp_src = os.path.join(tempfile.gettempdir(),
                                   "vocal_in_%d_%d.wav" % (os.getpid(), int(time.time())))
            try:
                r = subprocess.run(
                    [args.ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
                     "-i", args.src, "-ar", "44100", "-ac", "2", "-sample_fmt", "s16", tmp_src],
                    capture_output=True, timeout=600)
                if r.returncode != 0 or not os.path.isfile(tmp_src):
                    err = r.stderr.decode("utf-8", "ignore")[-200:] if r.stderr else ""
                    json_out(ok=False, error="ffmpeg 转码失败: %s" % err)
                    return 3
                data, sr = sf.read(tmp_src, dtype="float32", always_2d=True)
                wav_t = torch.from_numpy(data.T)
            except Exception as e:
                json_out(ok=False, error="读取音频异常: %s" % e)
                return 3
            finally:
                try:
                    if tmp_src and os.path.isfile(tmp_src):
                        os.remove(tmp_src)
                except Exception:
                    pass
        if wav_t is None:
            json_out(ok=False, error="无法读取音频（libsndfile 与 ffmpeg 均失败）")
            return 3
        # 声道统一
        if wav_t.shape[0] >= model.audio_channels:
            wav_t = wav_t[:model.audio_channels]
        else:
            wav_t = wav_t.repeat(model.audio_channels, 1)
        wav = wav_t.unsqueeze(0).to(device)  # [1, ch, T]

        json_out(ok=False, progress="AI 分离中（%s 约需 %s）…" % (
            "GPU" if device == "cuda" else "CPU",
            "1 分钟" if device == "cuda" else "几分钟"))
        # shifts=0 更快（少一次随机移位平均）；split 默认开启（内存友好）
        ref = wav.mean(0)
        try:
            sources = apply_model(model, wav, device=device, shifts=0, split=True, progress=False)[0]
        except RuntimeError as e:
            if device == "cuda" and "out of memory" in str(e).lower():
                # 显存不足 → 自动回退 CPU 再试一次
                json_out(ok=False, progress="显存不足，回退 CPU 继续…")
                device = "cpu"
                model.to("cpu")
                wav = wav.to("cpu")
                torch.cuda.empty_cache()
                sources = apply_model(model, wav, device="cpu", shifts=0, split=True, progress=False)[0]
            else:
                raise
        # 混音台模式：独立输出各轨（4 轨模型出 人声/鼓/贝斯/旋律；6 轨模型再出 吉他/钢琴），每轨单独归一防削波
        if args.mode == "stems" and sources.shape[0] >= 4:
            names = [str(s) for s in model.sources]   # 与模型输出顺序一致（6s: drums,bass,other,vocals,guitar,piano）
            if len(names) > sources.shape[0]:
                names = names[:sources.shape[0]]
            stem_paths = {}
            for k, name in enumerate(names):
                t = sources[k]
                if t.shape[-1] != ref.shape[-1]:
                    n = ref.shape[-1]
                    if t.shape[-1] > n:
                        t = t[:, :n]
                    else:
                        pad = torch.zeros_like(ref)
                        pad[:, :t.shape[-1]] = t
                        t = pad
                peak = t.abs().max().item()
                if peak > 0.95:
                    t = t * (0.95 / peak)
                p = "%s_%s.wav" % (args.out, name)
                sf.write(p + ".tmp.wav", t.detach().cpu().numpy().T, model.samplerate, subtype="PCM_16")
                os.replace(p + ".tmp.wav", p)
                stem_paths[name] = p
            try:
                del sources, wav, wav_t, model
                import gc; gc.collect()
            except Exception:
                pass
            json_out(ok=True, out=args.out, mode="stems", seconds=round(time.time() - t0, 1), **stem_paths)
            return 0
        # htdemucs 输出顺序: [drums, bass, other, vocals]
        if args.mode == "instrumental" and sources.shape[0] >= 4:
            # 纯伴奏 = 鼓 + 贝斯 + 其他乐器（人声之外的轨道相加，KTV 跟唱）
            out_t = sources[:3].sum(dim=0)
        elif args.mode == "vocallite" and sources.shape[0] >= 4:
            # 人声 + 旋律乐器（other 轨：吉他/钢琴/弦乐等），去掉鼓和贝斯 → 不插电版
            # vocals 轨含 Demucs 低频乐器残留（贝斯/鼓泄漏），先高通 160Hz 去残留（干净度）
            # 乐器和人声按原始 1:1 比例混合，不做额外增益（10-06 用户要求改回正常比例）
            v_clean = _hp(sources[3].detach().cpu().numpy(), model.samplerate, 160.0)
            v_clean = torch.from_numpy(v_clean).to(sources.device)
            out_t = sources[2] + v_clean
        else:
            # 纯人声轨
            out_t = sources[-1] if sources.shape[0] >= 4 else sources[0]
        # 若输出与输入长度不一致（边界填充），裁剪/补齐
        if out_t.shape[-1] != ref.shape[-1]:
            n = ref.shape[-1]
            if out_t.shape[-1] > n:
                out_t = out_t[:, :n]
            else:
                pad = torch.zeros_like(ref)
                pad[:, :out_t.shape[-1]] = out_t
                out_t = pad
        # 不插电听感修正：分离的旋律乐器轨高频损失（发闷/模糊），低切+高频补偿
        if args.mode == "vocallite" and out_t.shape[-1] >= 8192:
            out_t = torch.from_numpy(_tone_correct(out_t.detach().cpu().numpy(), model.samplerate)).to(out_t.device)
        # 峰值归一（防削波），再转 16bit
        peak = out_t.abs().max().item()
        if peak > 0.95:
            out_t = out_t * (0.95 / peak)
        out_tmp = args.out + ".tmp.wav"
        sf.write(out_tmp, out_t.detach().cpu().numpy().T, model.samplerate, subtype="PCM_16")
        os.replace(out_tmp, args.out)
        # 显式释放大张量，分离完成后立刻把内存还给系统（避免积压换页）
        try:
            del sources, out_t, wav, wav_t, model
            import gc; gc.collect()
        except Exception:
            pass
        json_out(ok=True, out=args.out, mode=args.mode, seconds=round(time.time() - t0, 1))
        return 0
    except Exception as e:
        import traceback
        json_out(ok=False, error="分离失败: %s | %s" % (e, traceback.format_exc()[-400:]))
        return 3


if __name__ == "__main__":
    sys.exit(main())
