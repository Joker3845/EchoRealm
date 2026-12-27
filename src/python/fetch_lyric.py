# -*- coding: utf-8 -*-
"""
fetch_lyric.py — 网络歌词多源下载
主源：网易云；兜底：LRCLIB（开源歌词库，按歌手精确匹配）、QQ音乐
用法：
  python fetch_lyric.py "<歌名>" "<歌手>" "<输出.lrc路径>"
  python fetch_lyric.py --search "<歌名> <歌手>" --out "<输出.lrc路径>"
返回 0 成功；1 未找到；2 网络/其他错误。
"""
import sys
import json
import re
import gzip
import urllib.request
import urllib.parse

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0 Safari/537.36")

# 下载上限：异常源返回超大文件时分块读并截断，避免占爆内存。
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

def http_get_bytes(url, referer=None):
    headers = {"User-Agent": UA}
    if referer:
        headers["Referer"] = referer
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=10) as r:
        data = _read_limited(r)
        if data[:2] == b"\x1f\x8b":          # gzip 魔数
            try:
                data = gzip.decompress(data)
            except Exception:
                pass
        return data

def http_get_text(url, referer=None):
    return http_get_bytes(url, referer).decode("utf-8", "ignore")

def http_get_json(url, referer=None):
    return json.loads(http_get_text(url, referer))

def norm_name(n):
    n = (n or "").lower().strip()
    for a, b in (("（", "）"), ("(", ")")):
        while a in n and b in n:
            i, j = n.find(a), n.find(b)
            n = n[:i] + n[j + 1:]
    return n.strip()

def norm_artist(n):
    return re.sub(r"[\s·.．。♚♛★☆♪♫\-_/\\&()（）\[\]【】<>《》\"',]", "", n or "").lower()

def artist_hit(got_name, a0):
    if not a0:
        return True
    na = norm_artist(got_name)
    if not na:
        return False
    if na == a0:
        return True
    # 多歌手分隔（周杰伦、方文山 / 周杰伦&方文山）拆开比
    for part in re.split(r"[、&,，与和]", got_name or ""):
        np = norm_artist(part)
        if np and (np == a0 or (len(a0) >= 2 and len(np) >= 2 and (a0 in np or np in a0))):
            return True
    return False

# ---------------- 主源：网易云 ----------------
def search_163(title, artist):
    t0 = norm_name(title)
    a0 = norm_artist(artist) if artist else ""
    q = (title + " " + artist).strip()
    url = ("https://music.163.com/api/search/get?s=" +
           urllib.parse.quote(q) + "&type=1&limit=10&offset=0")
    try:
        data = http_get_json(url, "https://music.163.com/")
    except Exception:
        return None
    songs = (data.get("result") or {}).get("songs") or []
    for s in songs:
        if norm_name(s.get("name")) == t0 and artist_hit(
                ",".join(a.get("name", "") for a in s.get("artists") or []), a0):
            return s.get("id")
    if t0:
        for s in songs:
            nm = norm_name(s.get("name"))
            if nm and (nm in t0 or t0 in nm) and artist_hit(
                    ",".join(a.get("name", "") for a in s.get("artists") or []), a0):
                return s.get("id")
    return None

def fetch_lyric_163(song_id):
    url = ("https://music.163.com/api/song/lyric?id=%s&lv=1&kv=1&tv=-1" % song_id)
    try:
        data = http_get_json(url, "https://music.163.com/")
    except Exception:
        return None
    lrc = (data.get("lrc") or {}).get("lyric")
    return clean_lrc(lrc)

# ---------------- 兜底 1：LRCLIB ----------------
def fetch_lrclib(title, artist):
    """开源歌词库：按歌名+歌手搜，优先带时间轴的 syncedLyrics。"""
    a0 = norm_artist(artist) if artist else ""
    q = {"track_name": title}
    if artist:
        q["artist_name"] = artist
    url = "https://lrclib.net/api/search?" + urllib.parse.urlencode(q)
    try:
        results = http_get_json(url)
    except Exception:
        return None
    t0 = norm_name(title)
    # 优先：歌名精确 + 歌手精确 + 有时间轴
    for r in results:
        if norm_name(r.get("trackName")) == t0 and artist_hit(r.get("artistName"), a0):
            if r.get("syncedLyrics"):
                return clean_lrc(r["syncedLyrics"])
    for r in results:
        if norm_name(r.get("trackName")) == t0 and artist_hit(r.get("artistName"), a0):
            if r.get("plainLyrics"):
                return clean_lrc(r["plainLyrics"])
    return None

# ---------------- 兜底 2：QQ 音乐 ----------------
def search_qq(title, artist):
    t0 = norm_name(title)
    a0 = norm_artist(artist) if artist else ""
    q = (title + " " + artist).strip()
    url = ("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=" +
           urllib.parse.quote(q) + "&format=json&n=10")
    try:
        data = http_get_json(url, "https://y.qq.com/")
    except Exception:
        return None
    items = ((data.get("data") or {}).get("song") or {}).get("list") or []
    for it in items:
        singers = ",".join(s.get("name", "") for s in it.get("singer") or [])
        if norm_name(it.get("name")) == t0 and artist_hit(singers, a0):
            return it.get("songmid")
    for it in items:
        singers = ",".join(s.get("name", "") for s in it.get("singer") or [])
        nm = norm_name(it.get("name"))
        if nm and (nm in t0 or t0 in nm) and artist_hit(singers, a0):
            return it.get("songmid")
    return None

def fetch_lyric_qq(songmid):
    url = ("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?"
           "songmid=%s&format=json&nobase64=1" % songmid)
    try:
        data = http_get_json(url, "https://y.qq.com/")
    except Exception:
        return None
    return clean_lrc(data.get("lyric"))

# ---------------- 2.0 智能补全：纯文本歌词补时间轴 ----------------
def has_timeline(lrc):
    """是否已含 [mm:ss] 时间轴（有则无需补）"""
    return bool(re.search(r"\[\d{1,2}:\d{2}", lrc or ""))

def gen_timeline(text, dur_sec):
    """纯文本歌词 → 按歌曲时长智能补时间轴：每行时间按"有效字数"加权分配，
    字多的句子给更长时长（贴近演唱实际），并顺次累计生成 [mm:ss.xx]。"""
    if dur_sec is None or dur_sec <= 0:
        dur_sec = 240.0                     # 未知时长按 4 分钟兜底
    lines = [ln.strip() for ln in (text or "").splitlines() if ln.strip()]
    if not lines:
        return None
    def weight(ln):
        body = ln
        while body.startswith("[") and "]" in body:
            body = body[body.index("]") + 1:].strip()
        return max(1, len(re.sub(r"[\[\]():：，。,.!！?？·\s\-_/]", "", body)))
    weights = [weight(ln) for ln in lines]
    total = float(sum(weights))
    out = []
    cur = 0.0
    for ln, w in zip(lines, weights):
        m, s = divmod(int(cur), 60)
        cs = int(round((cur - int(cur)) * 100))
        if cs >= 100:
            cs = 0
            cur += 1
        out.append("[%02d:%02d.%02d]%s" % (m, s, cs, ln))
        cur += dur_sec * w / total
    return "\n".join(out) + "\n"

# ---------------- 2.0 繁简转换（opencc t2s：抓来的歌词繁体→简体，显示统一） ----------------
_converter = None
def to_simplified(text):
    """繁体歌词转简体（opencc t2s 转换；未安装 opencc 时原样返回，不影响主流程）"""
    global _converter
    if not text:
        return text
    try:
        if _converter is None:
            import opencc
            _converter = opencc.OpenCC("t2s")
        return _converter.convert(text)
    except Exception:
        return text

def save_lrc(lrc, out, dur):
    """统一落盘：先繁→简，纯文本歌词（无时间轴）再按歌曲时长补时间轴，最后写文件"""
    if not lrc:
        return False
    lrc = to_simplified(lrc)
    if not has_timeline(lrc) and dur and dur > 0:
        lrc = gen_timeline(lrc, dur)
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write(lrc)
    return True

# ---------------- 公共 ----------------
def clean_lrc(lrc):
    """过滤作词/作曲等元数据行，保留时间轴歌词。"""
    if not lrc or not lrc.strip():
        return None
    META = ("作词", "作曲", "编曲", "制作人", "制作", "混音", "母带", "录音", "和声",
            "吉他", "贝斯", "鼓", "键盘", "弦乐", "监制", "发行", "出品", "OP", "SP")
    out = []
    for ln in lrc.splitlines():
        t = ln.strip()
        if not t:
            continue
        body = t
        while body.startswith("[") and "]" in body:
            body = body[body.index("]") + 1:].strip()
        if not body:
            out.append(ln)
            continue
        if any(body.startswith(k) or body.startswith(" " + k) for k in META):
            continue
        out.append(ln)
    if not out:
        return None
    return "\n".join(out) + "\n"

def main():
    args = sys.argv[1:]
    title = artist = out = None
    dur = None
    i = 0
    while i < len(args):
        a = args[i]
        if a == "--search":
            i += 1
            parts = (args[i] if i < len(args) else "").split(" ", 1)
            title = parts[0]
            artist = parts[1] if len(parts) > 1 else ""
        elif a == "--out":
            i += 1
            out = args[i] if i < len(args) else None
        elif a == "--dur":
            i += 1
            try:
                dur = float(args[i]) if i < len(args) else None
            except (ValueError, IndexError):
                dur = None
        else:
            if title is None:
                title = a
            elif artist is None:
                artist = a
            elif out is None:
                out = a
        i += 1
    if not title or not out:
        print("usage: fetch_lyric.py <title> [artist] <out.lrc>", file=sys.stderr)
        return 2
    try:
        # 1) 网易云
        sid = search_163(title, artist or "")
        if sid:
            lrc = fetch_lyric_163(sid)
            if save_lrc(lrc, out, dur):
                print("OK(163): %s" % title)
                return 0
        # 2) LRCLIB
        lrc = fetch_lrclib(title, artist or "")
        if save_lrc(lrc, out, dur):
            print("OK(lrclib): %s" % title)
            return 0
        # 3) QQ 音乐
        smid = search_qq(title, artist or "")
        if smid:
            lrc = fetch_lyric_qq(smid)
            if save_lrc(lrc, out, dur):
                print("OK(qq): %s" % title)
                return 0
        print("NOT_FOUND: %s" % title, file=sys.stderr)
        return 1
    except Exception as e:
        print("ERROR: %s" % e, file=sys.stderr)
        return 2

if __name__ == "__main__":
    sys.exit(main())
