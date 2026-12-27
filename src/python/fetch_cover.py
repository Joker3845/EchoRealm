# -*- coding: utf-8 -*-
"""
fetch_cover.py — 网络专辑封面多源爬取
主源：网易云音乐；兜底：iTunes / Deezer
用法：
  python fetch_cover.py "<歌名>" "<歌手>" "<输出.jpg路径>"
返回 0 成功；1 未找到；2 网络/其他错误。
"""
import sys
import json
import urllib.request
import urllib.parse

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0 Safari/537.36")

# 单张下载上限：封面图片正常几十 KB，异常源返回超大文件时分块读并截断，避免占爆内存。
MAX_BYTES = 8 * 1024 * 1024  # 8MB

def _read_limited(r):
    cl = r.headers.get("Content-Length")
    if cl:
        try:
            if int(cl) > MAX_BYTES:
                raise IOError("response too large: %s bytes" % cl)
        except (ValueError, TypeError):
            pass
    chunks = []
    total = 0
    while True:
        chunk = r.read(65536)
        if not chunk:
            break
        total += len(chunk)
        if total > MAX_BYTES:
            raise IOError("response too large (>%d bytes)" % MAX_BYTES)
        chunks.append(chunk)
    return b"".join(chunks)

def norm_artist(n):
    """归一化歌手名：去符号空格，转小写"""
    import re
    return re.sub(r"[\s·.．。♚♛★☆♪♫\-_/\\&()（）\[\]【】<>《》\"']", "", n or "").lower()

def http_get(url, referer=None):
    headers = {"User-Agent": UA}
    if referer:
        headers["Referer"] = referer
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=10) as r:
        return _read_limited(r)

# ---------------- 主源：网易云 ----------------
def http_get_163(url):
    req = urllib.request.Request(url, headers={
        "User-Agent": UA,
        "Referer": "https://music.163.com/",
        "Cookie": "appver=2.0.2",
    })
    with urllib.request.urlopen(req, timeout=10) as r:
        return _read_limited(r)

def search_song_id(title, artist):
    """网易云：搜索并返回最匹配的 (songId, songName)，找不到返回 None。"""
    def norm_name(n):
        n = (n or "").lower().strip()
        while "（" in n and "）" in n:
            i, j = n.find("（"), n.find("）")
            n = n[:i] + n[j + 1:]
        while "(" in n and ")" in n:
            i, j = n.find("("), n.find(")")
            n = n[:i] + n[j + 1:]
        return n.strip()

    t0 = norm_name(title)
    a0 = norm_artist(artist) if artist else ""

    def artist_hit(s):
        if not a0:
            return True
        for a in s.get("artists") or []:
            na = norm_artist(a.get("name"))
            if not na:
                continue
            if na == a0:
                return True
            if len(a0) >= 2 and len(na) >= 2 and (a0 in na or na in a0):
                return True
        return False

    BAD = ("cover", "翻唱", "伴奏", "现场", "live", "remix", "混音", "铃声",
           "instrumental", "纯音乐", "变奏", "DJ", "咚鼓", "架子鼓",
           "中国好声音", "好声音", "新歌声", "我是歌手", "蒙面", "唱将",
           "唱作人", "天赐的声音", "金曲", "在线提取", "mp3", "车载")

    def bad_name(n):
        nl = (n or "").lower()
        return any(b in nl for b in BAD)

    q = t0
    if a0:
        q = t0 + " " + artist
    url = ("https://music.163.com/api/search/get?s=" +
           urllib.parse.quote(q) + "&type=1&limit=10&offset=0")
    try:
        data = json.loads(http_get_163(url).decode("utf-8", "ignore"))
    except Exception:
        return None
    songs = (data.get("result") or {}).get("songs") or []
    if not songs:
        return None

    for s in songs:
        if norm_name(s.get("name")) == t0 and artist_hit(s) and not bad_name(s.get("name")):
            return s.get("id"), s.get("name")
    if a0:
        for s in songs:
            nm = norm_name(s.get("name"))
            if nm and (nm in t0 or t0 in nm) and artist_hit(s) and not bad_name(s.get("name")):
                return s.get("id"), s.get("name")
        return None
    for s in songs:
        if norm_name(s.get("name")) == t0 and not bad_name(s.get("name")):
            return s.get("id"), s.get("name")
    return None

def fetch_pic_url(song_id):
    url = ("https://music.163.com/api/song/detail/?id=%s&ids=[%s]" % (song_id, song_id))
    data = json.loads(http_get_163(url).decode("utf-8", "ignore"))
    songs = data.get("songs") or []
    if not songs:
        return None
    album = songs[0].get("album") or {}
    return album.get("picUrl")

def search_artist_pic(artist):
    if not artist:
        return None
    a0 = norm_artist(artist)
    url = ("https://music.163.com/api/search/get?s=" +
           urllib.parse.quote(artist) + "&type=100&limit=10&offset=0")
    try:
        data = json.loads(http_get_163(url).decode("utf-8", "ignore"))
    except Exception:
        return None
    arts = (data.get("result") or {}).get("artists") or []
    if not arts:
        return None
    for a in arts:
        if a0 and norm_artist(a.get("name")) == a0:
            pic = a.get("picUrl") or a.get("img1v1Url")
            if pic:
                return pic
    for a in arts:
        pic = a.get("picUrl") or a.get("img1v1Url")
        if pic:
            return pic
    return None

# ---------------- 兜底 1：iTunes ----------------
def fetch_itunes(title, artist):
    """iTunes Search API：返回大图 URL，找不到/歌手不匹配返回 None。"""
    def norm_name(n):
        n = (n or "").lower().strip()
        for a, b in (("（", "）"), ("(", ")")):
            while a in n and b in n:
                i, j = n.find(a), n.find(b)
                n = n[:i] + n[j + 1:]
        return n.strip()

    a0 = norm_artist(artist) if artist else ""
    q = (title + " " + artist).strip()
    url = ("https://itunes.apple.com/search?term=" + urllib.parse.quote(q) +
           "&media=music&entity=song&limit=8")
    try:
        data = json.loads(http_get(url).decode("utf-8", "ignore"))
    except Exception:
        return None
    results = data.get("results") or []
    t0 = norm_name(title)
    for r in results:
        nm = norm_name(r.get("trackName") or "")
        an = norm_artist(r.get("artistName") or "")
        if not t0 or not nm or not (nm == t0 or t0 in nm or nm in t0):
            continue
        if a0 and an and not (an == a0 or an in a0 or a0 in an):
            continue
        art = r.get("artworkUrl100") or r.get("artworkUrl60")
        if art:
            # 100x100bb.jpg → 600x600bb.jpg 拿高清
            art = art.replace("100x100bb", "600x600bb").replace("60x60bb", "600x600bb")
            return art
    return None

# ---------------- 兜底 2：Deezer ----------------
def fetch_deezer(title, artist):
    """Deezer Search：返回封面大图 URL，找不到/歌手不匹配返回 None。"""
    def norm_name(n):
        n = (n or "").lower().strip()
        for a, b in (("（", "）"), ("(", ")")):
            while a in n and b in n:
                i, j = n.find(a), n.find(b)
                n = n[:i] + n[j + 1:]
        return n.strip()

    a0 = norm_artist(artist) if artist else ""
    q = (title + " " + artist).strip()
    url = ("https://api.deezer.com/search?q=" + urllib.parse.quote(q) + "&limit=8")
    try:
        data = json.loads(http_get(url).decode("utf-8", "ignore"))
    except Exception:
        return None
    items = data.get("data") or []
    t0 = norm_name(title)
    for it in items:
        nm = norm_name(it.get("title") or "")
        an = norm_artist((it.get("artist") or {}).get("name") or "")
        if not t0 or not nm or not (nm == t0 or t0 in nm or nm in t0):
            continue
        if a0 and an and not (an == a0 or an in a0 or a0 in an):
            continue
        album = it.get("album") or {}
        pic = album.get("cover_xl") or album.get("cover_big") or album.get("cover_medium")
        if pic:
            return pic
    return None

def main():
    args = sys.argv[1:]
    if len(args) < 2:
        print("usage: fetch_cover.py <title> [artist] <out.jpg>", file=sys.stderr)
        return 2
    title = args[0]
    out = args[-1]
    artist = args[1] if len(args) >= 3 else ""
    if not title or not out:
        print("usage: fetch_cover.py <title> [artist] <out.jpg>", file=sys.stderr)
        return 2
    try:
        # 1) 网易云主源
        hit = search_song_id(title, artist)
        pic = None
        sname = None
        if hit:
            sid, sname = hit
            pic = fetch_pic_url(sid)
        if not pic:
            pic = search_artist_pic(artist)
            if pic:
                data = http_get_163(pic)
                with open(out, "wb") as f:
                    f.write(data)
                print("OK(163 artist): %s" % artist)
                return 0
        if pic:
            data = http_get_163(pic)
            with open(out, "wb") as f:
                f.write(data)
            print("OK(163): %s" % sname)
            return 0

        # 2) 兜底：iTunes
        pic = fetch_itunes(title, artist)
        if pic:
            data = http_get(pic)
            with open(out, "wb") as f:
                f.write(data)
            print("OK(itunes): %s" % title)
            return 0

        # 3) 兜底：Deezer
        pic = fetch_deezer(title, artist)
        if pic:
            data = http_get(pic)
            with open(out, "wb") as f:
                f.write(data)
            print("OK(deezer): %s" % title)
            return 0

        print("NOT_FOUND: %s" % title, file=sys.stderr)
        return 1
    except Exception as e:
        print("ERROR: %s" % e, file=sys.stderr)
        return 2

if __name__ == "__main__":
    sys.exit(main())
