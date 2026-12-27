# -*- coding: utf-8 -*-
"""
batch_t2s_lrc.py — 批量把音乐库歌词繁体转简体（opencc t2s）
用法: python batch_t2s_lrc.py [根目录...]   （不传则默认 D:\音乐 + remix 目录）
安全: 转换前全部 .lrc 先备份到 D:\EchoRealm\_lrc_backup_t2s_<日期>\\（保留相对路径）
"""
import os
import shutil
import sys
from datetime import datetime

DEFAULT_ROOTS = [r"D:\音乐", r"D:\EchoRealm\EchoRealm3.0\remix"]
ROOTS = [a for a in sys.argv[1:] if os.path.isdir(a)] or DEFAULT_ROOTS
BACKUP_ROOT = r"D:\EchoRealm\_lrc_backup_t2s_" + datetime.now().strftime("%Y%m%d")


def to_simplified(text):
    try:
        import opencc
        return opencc.OpenCC("t2s").convert(text)
    except Exception:
        return text


def read_text(p):
    """读 lrc：识别 UTF-8 BOM，非 UTF-8 按 GBK 兜底（歌词文件常见两种编码）"""
    with open(p, "rb") as f:
        raw = f.read()
    bom = raw[:3] == b"\xef\xbb\xbf"
    data = raw[3:] if bom else raw
    try:
        return data.decode("utf-8"), bom
    except UnicodeDecodeError:
        return data.decode("gbk", "ignore"), False


def main():
    lrcs = []
    for root in ROOTS:
        for dp, _dn, fn in os.walk(root):
            for f in fn:
                if f.lower().endswith(".lrc"):
                    lrcs.append(os.path.join(dp, f))
    if not lrcs:
        print("未找到任何 .lrc 文件")
        return
    # 1) 全量备份（保留相对路径结构）
    bak = 0
    for p in lrcs:
        rel = p.replace(":", "_").lstrip("\\/")
        bf = os.path.join(BACKUP_ROOT, rel)
        os.makedirs(os.path.dirname(bf), exist_ok=True)
        try:
            shutil.copy2(p, bf)
            bak += 1
        except Exception:
            pass
    # 2) 转换
    conv = same = fail = 0
    changed = []
    for p in lrcs:
        try:
            text, bom = read_text(p)
            t2 = to_simplified(text)
            if t2 == text:
                same += 1
                continue
            with open(p, "w", encoding="utf-8-sig" if bom else "utf-8", newline="\n") as f:
                f.write(t2)
            conv += 1
            changed.append(p)
        except Exception as e:
            fail += 1
            print("FAIL %s: %s" % (p, e))
    print("歌词总数: %d | 已转简体: %d | 原本就是简体: %d | 失败: %d" % (len(lrcs), conv, same, fail))
    print("备份目录: %s（备份 %d 个）" % (BACKUP_ROOT, bak))
    if changed:
        print("转换样例（前 10）:")
        for p in changed[:10]:
            print(" -", p)


if __name__ == "__main__":
    main()
