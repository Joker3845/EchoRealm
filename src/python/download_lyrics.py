# -*- coding: utf-8 -*-
"""
download_lyrics.py — 批量下载歌词（.lrc）到歌曲同目录（酷狗音乐数据源）

流程：
  1. 读 playlist.json（含 title/artist/path）
  2. 目标 .lrc = 歌曲路径换扩展名；已存在则跳过
  3. 酷狗搜索 "歌手 歌名" → 歌名+歌手双重匹配防同名误配
  4. 酷狗歌词接口下载 → 写入 .lrc（UTF-8），带延时防限流
  5. 结果写入 lyrics_result.json，待确认/未找到项单独列出

用法：
  python download_lyrics.py [--limit N] [--only "关键字"] [--delay 0.5]
"""
import argparse
import base64
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request

SEARCH_URL = "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword={q}&page=1&pagesize=10"
LYRIC_SEARCH = "http://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword={kw}&hash={hash}"
LYRIC_DOWNLOAD = "http://lyrics.kugou.com/download?ver=1&client=pc&id={id}&accesskey={ak}&fmt=lrc&charset=utf8"
HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126 Safari/537.36"}
DELAY = 0.5           # 每次请求间隔（秒）
# 项目根 = 脚本所在目录(src\python)的上级；换目录/换机器也能跑
_BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PLAYLIST = os.path.join(_BASE_DIR, "playlist.json")
RESULT = os.path.join(_BASE_DIR, "lyrics_result.json")


def norm(s):
    """规范化：去首尾空格、统一括号、去括号内容、去常见前缀噪声、转小写"""
    if not s:
        return ""
    s = s.strip().lower()
    s = s.replace("（", "(").replace("）", ")")
    s = re.sub(r"\(.*?\)", "", s).strip()
    s = re.sub(r"^(歌曲|专辑|单曲)[:：]\s*", "", s).strip()
    return s


def singer_hit(na, ns):
    """歌手命中：完全相等 / 互相包含 / 合唱拆分后任一歌手命中"""
    if not na or not ns:
        return False
    if na == ns or na in ns or ns in na:
        return True
    for p in re.split(r"[&,&/、\s\\]+", na):
        p = p.strip()
        if p and (p == ns or p in ns or ns in p):
            return True
    return False


def http_json(url, retries=3, wait=4.0):
    last = None
    for i in range(retries):
        try:
            req = urllib.request.Request(url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=15) as r:
                data = json.loads(r.read().decode("utf-8", "ignore"))
            if data:
                return data
            last = "empty"
        except Exception as e:
            last = str(e)
        if i < retries - 1:
            time.sleep(wait * (i + 1))
    raise RuntimeError("request failed: %s" % last)


def search_song(query, retries=2):
    """酷狗搜索（自动重试变体），返回 [(hash, songname, singername)]；异常返回 [("ERR", msg, "")]"""
    variants = [query]
    base = norm(query)
    if base != norm(query.replace(" ", "")):
        variants.append(query.replace(" ", ""))
    for q in variants:
        try:
            d = http_json(SEARCH_URL.format(q=urllib.parse.quote(q)), retries=retries)
            info = (d.get("data") or {}).get("info") or []
            out = []
            for s in info:
                h = s.get("hash") or s.get("320hash") or s.get("sqhash") or ""
                if not h:
                    continue
                out.append((h, s.get("songname") or "", s.get("singername") or ""))
            if out:
                return out
        except Exception as e:
            return [("ERR", str(e), "")]
    return []


def match(cands, title, artist):
    """返回 (status, hash)：matched / ambiguous / notfound / retry"""
    nt, na = norm(title), norm(artist)
    if cands and all(c[0] == "ERR" for c in cands):
        return ("retry", None)
    exact, loose = [], []
    for h, name, singer in cands:
        nn = norm(name)
        ns = norm(singer)
        if not nt or not nn:
            continue
        if nn == nt:
            if singer_hit(na, ns):
                return ("matched", h)          # 歌名+歌手命中（含合唱拆分）
            exact.append(h)
        elif nt in nn or nn in nt:
            if singer_hit(na, ns):
                return ("matched", h)          # 宽松歌名 + 歌手命中
            loose.append(h)
    if exact:
        return ("ambiguous", exact[0])
    if loose:
        return ("ambiguous", loose[0])
    return ("notfound", None)


def fetch_lyric(hash_code, title, artist):
    """酷狗歌词：search（需 hash）→ download → base64 解码为 lrc；失败换 keyword 变体重试"""
    for kw in (f"{artist} {title}", f"{artist} - {title}", title):
        try:
            d = http_json(LYRIC_SEARCH.format(kw=urllib.parse.quote(kw), hash=hash_code))
            cands = d.get("candidates") or []
            if not cands:
                continue
            c = cands[0]
            dl = http_json(LYRIC_DOWNLOAD.format(id=c.get("id"), ak=c.get("accesskey")))
            content = dl.get("content") or ""
            if not content:
                continue
            try:
                return base64.b64decode(content).decode("utf-8", "ignore").strip()
            except Exception:
                continue
        except Exception:
            continue
    return ""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--limit", type=int, default=0, help="只处理前 N 首（测试用）")
    parser.add_argument("--only", default="", help="只处理歌名含该关键字的歌曲")
    parser.add_argument("--delay", type=float, default=0.5, help="每次请求间隔秒数")
    args = parser.parse_args()
    global DELAY
    DELAY = args.delay

    with open(PLAYLIST, encoding="utf-8") as f:
        data = json.load(f)
    songs = data["songs"]
    if args.only:
        songs = [s for s in songs if args.only.lower() in s["title"].lower()]
    if args.limit:
        songs = songs[: args.limit]

    stats = {"ok": 0, "skip": 0, "fail": 0, "nolyric": 0}
    results = []
    total = len(songs)

    for i, s in enumerate(songs, 1):
        path = s["path"]
        base = os.path.splitext(path)[0]
        lrc_path = base + ".lrc"
        title, artist = s["title"], s["artist"]

        entry = {"path": path, "title": title, "artist": artist, "lrc": lrc_path,
                 "status": "", "note": ""}

        if os.path.exists(lrc_path):
            entry["status"] = "skip"
            stats["skip"] += 1
            results.append(entry)
            print(f"[{i}/{total}] SKIP 已有: {artist} - {title}")
            time.sleep(DELAY)
            continue

        query = f"{artist} {title}".strip()
        cands = search_song(query)
        status, h = match(cands, title, artist)
        entry["hash"] = h

        if status == "retry":
            entry["status"] = "retry"
            entry["note"] = "接口异常，需重试"
            stats["fail"] += 1
            print(f"[{i}/{total}] 接口异常: {artist} - {title}")
            time.sleep(3.0)
        elif status == "matched":
            lrc = fetch_lyric(h, title, artist)
            if not lrc:
                entry["status"] = "nolyric"
                entry["note"] = "有歌曲但无歌词（纯音乐/伴奏/未收录）"
                stats["nolyric"] += 1
            else:
                try:
                    with open(lrc_path, "w", encoding="utf-8") as f:
                        f.write(lrc + "\n")
                    entry["status"] = "ok"
                    stats["ok"] += 1
                except Exception as e:
                    entry["status"] = "fail"
                    entry["note"] = f"写入失败: {e}"
                    stats["fail"] += 1
            print(f"[{i}/{total}] {'OK' if entry['status']=='ok' else '无词'} {artist} - {title}")
        elif status == "ambiguous":
            entry["status"] = "ambiguous"
            entry["note"] = "同名歌曲歌手不匹配，需确认歌手"
            stats["fail"] += 1
            print(f"[{i}/{total}] 待确认: {artist} - {title}")
        else:
            entry["status"] = "notfound"
            entry["note"] = "搜索无结果"
            stats["fail"] += 1
            print(f"[{i}/{total}] 未找到: {artist} - {title}")

        results.append(entry)
        time.sleep(DELAY)
        if i % 20 == 0:
            with open(RESULT, "w", encoding="utf-8") as f:
                json.dump({"stats": stats, "items": results}, f, ensure_ascii=False, indent=1)

    with open(RESULT, "w", encoding="utf-8") as f:
        json.dump({"stats": stats, "items": results}, f, ensure_ascii=False, indent=1)

    print("\n=== 完成 ===")
    print(json.dumps(stats, ensure_ascii=False))
    needs = [r for r in results if r["status"] in ("ambiguous", "notfound", "nolyric")]
    if needs:
        print("\n=== 需要你确认/补充的歌曲（共 %d 首）===" % len(needs))
        for r in needs:
            print(f"[{r['status']}] {r['artist']} - {r['title']} | {r['path']} | {r['note']}")


if __name__ == "__main__":
    main()
