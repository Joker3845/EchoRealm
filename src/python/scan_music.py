# -*- coding: utf-8 -*-
"""
scan_music.py — Python 层：音乐库扫描器

职责：
  1. 递归扫描音乐目录，收集所有常见音频格式文件
  2. 用 mutagen 读取音频元数据（标题/艺术家/专辑/时长）
  3. 标签缺失时回退解析文件名（"歌手-歌名" 格式）
  4. 输出标准 JSON 播放列表，供 Java 界面加载

用法：
  python scan_music.py --dir "D:\\音乐" --out playlist.json
"""
import argparse
import json
import os
import re
import sys
from datetime import datetime

from mutagen import File as MFile

AUDIO_EXTS = {".mp3", ".flac", ".wav", ".m4a", ".aac", ".ogg", ".wma", ".opus"}

# 不扫描的目录：应用自身的转码/人声分离缓存，避免把临时 wav 当歌收录入库
SKIP_DIRS = {"cache", "vocals", "covers", "__pycache__"}

# 常见"歌手 - 歌名"文件名分隔符，用于标签缺失时回退解析
_SPLIT_PATTERNS = [
    re.compile(r"^\s*(.+?)\s*[-\u2014\u2013~～]\s*(.+?)\s*$"),   # 歌手-歌名 / 歌手—歌名 / 歌手~歌名
    re.compile(r"^\s*(.+?)\s*[、,，]\s*(.+?)\s*$"),              # 歌手、歌名 / 歌手,歌名
]

# 明显不是"歌手"的前缀，出现时放弃拆分（避免把"DJ版""Live"当歌手）
_NOISE_ARTIST = ("dj", "remix", "live", "翻唱", "现场", "伴奏", "cover")

# 外站下载的多歌手合唱常把 & 写成 \u0026 没还原，反斜杠又被清成顿号 → 「、、u0026」
# 入库前统一还原成顿号，列表里就不会再出现「uu0026周深」这种鬼名字
_U0026 = [re.compile(r"[、\s]*\\+u0026", re.I), re.compile(r"[、\s]*u0026", re.I)]


def _clean_name(s):
    if not s:
        return s
    t = s
    for pat in _U0026:
        t = pat.sub("、", t)
    t = re.sub(r"、{2,}", "、", t)
    t = re.sub(r"\s*、\s*", "、", t)
    return t.strip(" 、")


def _first(v, default=""):
    if not v:
        return default
    if isinstance(v, (list, tuple)):
        return str(v[0])
    return str(v)


def _parse_artist_title(filename):
    """从文件名回退解析 (artist, title)；无分隔符或拆分无意义时返回 ("", 原名)"""
    base = os.path.splitext(filename)[0].strip()
    for pat in _SPLIT_PATTERNS:
        m = pat.match(base)
        if not m:
            continue
        a, t = m.group(1).strip(), m.group(2).strip()
        if a and t and not a.lower().startswith(_NOISE_ARTIST):
            return a, t
    return "", base


def scan_folder(root: str):
    """递归扫描，返回歌曲信息列表"""
    songs = []
    for dirpath, dirnames, filenames in os.walk(root):
        # 跳过隐藏目录和应用缓存目录（cache/vocals/covers 里的转码/分离临时 wav 不当歌收录）
        dirnames[:] = [d for d in dirnames if not d.startswith(".") and d.lower() not in SKIP_DIRS]
        for name in sorted(filenames):
            ext = os.path.splitext(name)[1].lower()
            if ext not in AUDIO_EXTS:
                continue
            full = os.path.join(dirpath, name)

            # 文件名回退（标签缺失时使用）：优先拆"歌手-歌名"
            fallback_artist, fallback_title = _parse_artist_title(name)

            info = {
                "path": full,
                "title": fallback_title,
                "artist": fallback_artist,
                "album": "",
                "duration": 0.0,
                "format": ext.lstrip("."),
                "size": os.path.getsize(full),
            }
            # mutagen 读元数据（失败不影响扫描，用文件名回退）
            try:
                m = MFile(full, easy=True)
                if m is not None:
                    info["title"] = _first(m.get("title"), info["title"])
                    info["artist"] = _first(m.get("artist"), info["artist"])
                    info["album"] = _first(m.get("album"), "")
                    try:
                        info["duration"] = round(float(m.info.length), 1)
                    except Exception:
                        pass
            except Exception:
                pass

            # 歌手兜底：标签和文件名都没解析出歌手时，从文件所在文件夹名提取
            # （很多人音乐库按歌手分文件夹：D:\音乐\周杰伦\一点点.flac → 歌手=周杰伦）
            if not info["artist"]:
                parent_dir = os.path.basename(dirpath.rstrip(os.sep))
                # 排除明显不是歌手的目录名（专辑/合集/杂项等）
                if parent_dir and parent_dir.lower() not in ("music", "音乐", "mp3", "flac", "download", "下载", "新建文件夹", "untitled"):
                    info["artist"] = parent_dir

            # 4.0.2：清掉外站下载残留的 u0026 乱名（多歌手合唱），只影响显示，不改文件
            for _k in ("title", "artist", "album"):
                info[_k] = _clean_name(info[_k])

            songs.append(info)
    return songs


def main():
    parser = argparse.ArgumentParser(description="Scan music folder to playlist.json")
    parser.add_argument("--dir", required=True, help="music folder to scan")
    parser.add_argument("--out", required=True, help="output json path")
    args = parser.parse_args()

    if not os.path.isdir(args.dir):
        print(json.dumps({"ok": False, "error": "目录不存在: %s" % args.dir}, ensure_ascii=False))
        sys.exit(1)

    songs = scan_folder(args.dir)
    playlist = {
        "ok": True,
        "scanned_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "dir": args.dir,
        "count": len(songs),
        "songs": songs,
    }
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(playlist, f, ensure_ascii=False, indent=1)
    print(json.dumps({"ok": True, "count": len(songs)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
