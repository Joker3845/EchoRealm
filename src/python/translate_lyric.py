# -*- coding: utf-8 -*-
"""
translate_lyric.py - AI 歌词翻译（百度翻译 API）
输入: song.lrc
输出: song.tr.lrc (同样时间轴, 中文翻译文本)
检测到中文行自动跳过; 非中文行调百度翻译.
"""
import sys, os, re, json, time, urllib.parse, urllib.request, hashlib

# 密钥从环境变量读取，不再硬编码在源码里（避免项目分享/提交时泄露）。
# 在系统环境变量里设置 BAIDU_APP_ID 和 BAIDU_APP_KEY 即可；未设置时跳过翻译。
APP_ID = os.environ.get("BAIDU_APP_ID", "").strip()
APP_KEY = os.environ.get("BAIDU_APP_KEY", "").strip()

HDR_RE = re.compile(r'^\[(\d{2}):(\d{2})\.(\d{2,3})\]')

def read_text_auto(p):
    """读 lrc：BOM 优先，严格 UTF-8 成功用 UTF-8，失败按 GBK 兜底（歌词文件两种编码混用易出乱码）"""
    with open(p, "rb") as f:
        raw = f.read()
    if raw[:3] == b"\xef\xbb\xbf":
        return raw[3:].decode("utf-8")
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        return raw.decode("gbk", "ignore")

def has_mojibake(s):
    """乱码检测：替换符 / IPA 拉丁扩展 / 西里尔等非中日韩字符集中出现视为损坏（这类字符渲染成方块）"""
    if not s:
        return False
    odd = sum(1 for ch in s if ord(ch) == 0xFFFD)
    if odd > 0:
        return True
    sus = sum(1 for ch in s if (0x0180 <= ord(ch) <= 0x02AF) or (0x0400 <= ord(ch) <= 0x04FF))
    return sus >= max(2, len(s) // 4)

def sanitize_mojibake(s):
    """去掉乱码字符（IPA/拉丁扩展/西里尔等渲染成方块的字符），保留中日韩与常见标点"""
    out = []
    for ch in s:
        o = ord(ch)
        if ch == '\n' or ch == '\t':
            out.append(ch)
        elif (0x4E00 <= o <= 0x9FFF) or (0x3000 <= o <= 0x303F) or (0xFF00 <= o <= 0xFFEF) or (o >= 0x20 and o <= 0x7E):
            out.append(ch)
        elif 0x3040 <= o <= 0x30FF or 0x31F0 <= o <= 0x31FF:
            out.append(ch)
    return "".join(out)

def has_cjk(s):
    for ch in s:
        if '一' <= ch <= '鿿':
            return True
    return False

def has_japanese_kana(s):
    for ch in s:
        # 平假名 3040-309F, 片假名 30A0-30FF
        if ('぀' <= ch <= 'ヿ'):
            return True
    return False

def baidu_translate(text):
    if not text.strip():
        return text
    # 纯中文行不翻；日文（有假名）要翻
    if has_cjk(text) and not has_japanese_kana(text):
        return text
    if not APP_ID or not APP_KEY:
        # 未配置密钥：不报错、不崩溃，直接保留原文
        return text
    salt = str(int(time.time()))
    sign = hashlib.md5((APP_ID + text + salt + APP_KEY).encode("utf-8")).hexdigest()
    url = "https://fanyi-api.baidu.com/api/trans/vip/translate"
    params = urllib.parse.urlencode({
        "q": text, "from": "auto", "to": "zh",
        "appid": APP_ID, "salt": salt, "sign": sign
    })
    try:
        req = urllib.request.Request(url + "?" + params, headers={"User-Agent": "MusicPlayer/1.0"})
        with urllib.request.urlopen(req, timeout=10) as r:
            data = json.loads(r.read().decode("utf-8"))
        if "trans_result" in data and data["trans_result"]:
            return data["trans_result"][0]["dst"]
        return text
    except Exception:
        return text

def main():
    if len(sys.argv) < 2:
        print("usage: translate_lyric.py <song.lrc>")
        sys.exit(1)
    lrc = sys.argv[1]
    if not os.path.exists(lrc):
        print("no lrc: " + lrc)
        sys.exit(1)
    # 没配密钥时不生成 .tr.lrc，留着下次重试（避免写出一个"假翻译"文件导致永不重试）
    if not APP_ID or not APP_KEY:
        print("baidu appid/key not set in env, skip (no tr file written)")
        sys.exit(0)
    tr = os.path.splitext(lrc)[0] + ".tr.lrc"
    lines = read_text_auto(lrc).splitlines()
    # 先统计：大部分行是中文就不翻译（中文歌省额度）
    text_lines = 0
    cjk_lines = 0
    for line in lines:
        m = HDR_RE.search(line)
        if not m:
            continue
        text = line[m.end():].strip()
        if not text:
            continue
        text_lines += 1
        if has_cjk(text):
            cjk_lines += 1
    if text_lines > 0 and cjk_lines * 2 >= text_lines:
        # 有假名是日文歌，该翻译；纯中文才跳过
        has_kana = any(has_japanese_kana(line) for line in lines)
        if not has_kana:
            print("chinese song, skip: " + lrc)
            sys.exit(0)
    out = []
    n = 0
    for line in lines:
        line = line.rstrip("\n").rstrip("\r")
        m = HDR_RE.search(line)
        if not m:
            out.append(line)
            continue
        ts_end = m.end()
        prefix = line[:ts_end]
        text = line[ts_end:].strip()
        if has_mojibake(text):
            # 源行乱码：过滤掉损坏字符再保留，避免方块写进翻译文件
            cleaned = sanitize_mojibake(text)
            out.append(prefix + (cleaned if cleaned else ""))
            continue
        if not text or (has_cjk(text) and not has_japanese_kana(text)):
            out.append(line)
            continue
        t = baidu_translate(text)
        if has_mojibake(t):
            t = sanitize_mojibake(t)
        out.append(prefix + t)
        n += 1
        time.sleep(0.1)
    with open(tr, "w", encoding="utf-8-sig", newline="\n") as f:
        f.write("\n".join(out))
    print("translated %d lines -> %s" % (n, tr))

if __name__ == "__main__":
    main()
