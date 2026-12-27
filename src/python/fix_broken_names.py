# -*- coding: utf-8 -*-
"""
fix_broken_names.py — 清洗「多歌手合唱」下载残留的 u0026 乱名

现象（从某些平台批量下载的合唱最常见）：
  文件名：容祖儿、、u0026薛之谦、、u0026周深-开口前 (Live).flac
  标签：  ARTIST = 容祖儿\\u0026薛之谦\\u0026周深

来由：原名里的分隔符 & 被当成 JSON 字符串转义成 \u0026 后没有还原回来，
     反斜杠又被文件名清洗逻辑替换成了顿号，于是满屏「uu0026」。

做法：把「、、u0026」「、u0026」「\\u0026」「\u0026」「u0026」一律还原成顿号「、」，
     合并多余的顿号、去掉首尾分隔符；同时改写音频标签、重命名音频文件，
     并把同名的 .lrc / .tr.lrc 一起改名，保证换到别的播放器也不乱。

用法：
  python fix_broken_names.py --dir "D:\\音乐"            # 只体检，不动文件
  python fix_broken_names.py --dir "D:\\音乐" --apply    # 真改标签 + 改名

输出（最后一行）：{"ok":true,"apply":true,"count":N,"items":[...]}
"""
import argparse
import json
import os
import re
import sys

AUDIO_EXTS = {".mp3", ".flac", ".wav", ".m4a", ".aac", ".ogg", ".wma", ".opus"}
SIDE_EXTS = {".lrc"}
SKIP_DIRS = {"cache", "vocals", "covers", "__pycache__"}

# 顺序有讲究：先长后短（「、、u0026」要先整段吃掉，否则只剩一个顿号接“u0026”）
_ARTIFACTS = [
    re.compile(r"[、\s]*\\+u0026", re.I),   # \\u0026 / \\\u0026 / 、、\\u0026
    re.compile(r"[、\s]*u0026", re.I),      # 漏网的 u0026
]


def clean_name(s):
    """u0026 乱码 → 顿号，并收拾多余的分隔符"""
    if not s:
        return s
    t = s
    for pat in _ARTIFACTS:
        t = pat.sub("、", t)
    t = re.sub(r"、{2,}", "、", t)          # 连续顿号合并
    t = re.sub(r"\s*、\s*", "、", t)        # 顿号两侧空白
    t = t.strip(" 、")
    return t


def is_broken(s):
    return bool(s) and "u0026" in s.lower()


def _safe_target(path, new_name):
    """目标重名时补 (2)(3)…，绝覆盖已有文件"""
    folder = os.path.dirname(path)
    cand = os.path.join(folder, new_name)
    if not os.path.exists(cand) or os.path.normcase(cand) == os.path.normcase(path):
        return cand
    stem, ext = os.path.splitext(new_name)
    for i in range(2, 100):
        cand = os.path.join(folder, "%s (%d)%s" % (stem, i, ext))
        if not os.path.exists(cand):
            return cand
    return None


def _sidecars(path):
    """同名歌词：.lrc / .tr.lrc"""
    base = os.path.splitext(path)[0]
    out = []
    for ext in (".lrc", ".tr.lrc"):
        p = base + ext
        if os.path.exists(p):
            out.append(p)
    return out


def handle_audio(path, apply):
    name = os.path.basename(path)
    new_name = clean_name(name)
    tag_changes = {}

    # 1) 标签：title / artist / album
    try:
        from mutagen import File as MFile
        m = MFile(path, easy=True)
        if m is not None:
            for k in ("title", "artist", "album"):
                try:
                    cur = m.get(k, [""])
                    cur = cur[0] if cur else ""
                except Exception:
                    cur = ""
                new = clean_name(cur)
                if new and new != cur:
                    tag_changes[k] = [cur, new]
    except Exception as e:
        tag_changes["_tag_error"] = [str(e), ""]

    need_rename = new_name != name
    if not need_rename and not tag_changes:
        return None

    item = {"path": path, "old_name": name, "new_name": new_name, "tags": tag_changes, "applied": False}
    if not apply:
        return item

    # 2) 写标签
    if tag_changes:
        try:
            from mutagen import File as MFile
            m = MFile(path, easy=True)
            for k, v in tag_changes.items():
                if k.startswith("_"):
                    continue
                m[k] = [v[1]]
            m.save()
        except Exception as e:
            item["tag_error"] = str(e)

    # 3) 改名（音频 + 同名歌词）
    if need_rename:
        try:
            sides = _sidecars(path)
            target = _safe_target(path, new_name)
            if target is None:
                item["error"] = "目标文件名已被占用"
                return item
            os.rename(path, target)
            item["path"] = target
            for sp in sides:
                sp_name = os.path.basename(sp)
                sp_target = _safe_target(sp, clean_name(sp_name))
                if sp_target:
                    try:
                        os.rename(sp, sp_target)
                    except Exception as e:
                        item.setdefault("side_errors", []).append("%s: %s" % (sp_name, e))
        except Exception as e:
            item["error"] = str(e)
            return item
    item["applied"] = True
    return item


def handle_side(path, apply):
    name = os.path.basename(path)
    new_name = clean_name(name)
    if new_name == name:
        return None
    item = {"path": path, "old_name": name, "new_name": new_name, "tags": {}, "applied": False,
            "kind": "lyric"}
    if not apply:
        return item
    try:
        target = _safe_target(path, new_name)
        if target is None:
            item["error"] = "目标文件名已被占用"
            return item
        os.rename(path, target)
        item["path"] = target
        item["applied"] = True
    except Exception as e:
        item["error"] = str(e)
    return item


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    ap = argparse.ArgumentParser(description="fix u0026 broken names")
    ap.add_argument("--dir", required=True)
    ap.add_argument("--apply", action="store_true")
    a = ap.parse_args()

    if not os.path.isdir(a.dir):
        print(json.dumps({"ok": False, "error": "目录不存在: %s" % a.dir}, ensure_ascii=False))
        sys.exit(1)

    items = []
    seen_side = set()
    for dirpath, dirnames, filenames in os.walk(a.dir):
        dirnames[:] = [d for d in dirnames if not d.startswith(".") and d.lower() not in SKIP_DIRS]
        for name in sorted(filenames):
            ext = os.path.splitext(name)[1].lower()
            full = os.path.join(dirpath, name)
            if ext in AUDIO_EXTS:
                sides = _sidecars(full)          # 先记下来：handle_audio 会把歌词一起改名
                entry = handle_audio(full, a.apply)
                for sp in sides:
                    seen_side.add(os.path.normcase(sp))
                    seen_side.add(os.path.normcase(clean_name(sp)))
            elif ext in SIDE_EXTS and os.path.normcase(full) not in seen_side:
                entry = handle_side(full, a.apply)
            else:
                continue
            if entry:
                items.append(entry)

    print(json.dumps({"ok": True, "apply": a.apply, "count": len(items), "items": items},
                     ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())