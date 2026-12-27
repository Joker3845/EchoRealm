# -*- coding: utf-8 -*-
"""按 4.0 LogoBadge（豆包一号 M1）同款造型生成窗口图标：
聆境绿渐变圆角方块（#31C27C→#1FA66B）+ 浅灰 ♪ 音符，比例按 38px 徽章等比放大到 256px。"""
from PIL import Image, ImageDraw, ImageFont

S = 256
img = Image.new("RGBA", (S, S), (0, 0, 0, 0))

# ---- 对角渐变画布（#31C27C → #1FA66B）----
grad = Image.new("RGBA", (S, S), (0, 0, 0, 0))
gd = ImageDraw.Draw(grad)
for y in range(S):
    for x in range(S):
        t = (x + y) / (2.0 * S)                      # 对角渐变系数
        R = int(49 + (31 - 49) * t)                  # 0x31=49 -> 0x1F=31
        G = int(194 + (166 - 194) * t)               # 0xC2=194 -> 0xA6=166
        B = int(124 + (107 - 124) * t)               # 0x7C=124 -> 0x6B=107
        gd.point((x, y), fill=(R, G, B, 255))

# ---- 圆角方块 mask（原 38px 徽章 radius 12 → 比例 0.32）----
mask = Image.new("L", (S, S), 0)
md = ImageDraw.Draw(mask)
d = S - 4; x0 = y0 = 2
md.rounded_rectangle((x0, y0, x0 + d, y0 + d), radius=72, fill=255)

# 外发光（原 glow 16/38 → 浅绿 #31C27C alpha 55，外扩 3px）
glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
gdraw = ImageDraw.Draw(glow)
gdraw.rounded_rectangle((x0 - 3, y0 - 3, x0 + d + 6, y0 + d + 6), radius=76, fill=(49, 194, 124, 55))
img = Image.alpha_composite(img, glow)

main = Image.new("RGBA", (S, S), (0, 0, 0, 0))
main.paste(grad, (0, 0), mask)
img = Image.alpha_composite(img, main)

# ---- 顶部高光（半透明白条，原 3px 高 d/3）----
hl = Image.new("RGBA", (S, S), (0, 0, 0, 0))
hd = ImageDraw.Draw(hl)
hd.rounded_rectangle((x0 + 3, y0 + 3, x0 + d - 3, y0 + d / 3 - 2), radius=44, fill=(255, 255, 255, 70))
hl.putalpha(Image.composite(hl.split()[3], Image.new("L", (S, S), 0), mask))
img = Image.alpha_composite(img, hl)

# ---- ♪ 音符（原 #A6ADBA，Segoe UI Symbol 同款）----
try:
    font = ImageFont.truetype(r"C:\Windows\Fonts\seguisym.ttf", 150)
except Exception:
    font = ImageFont.truetype(r"C:\Windows\Fonts\arial.ttf", 150)
note = Image.new("RGBA", (S, S), (0, 0, 0, 0))
nd = ImageDraw.Draw(note)
bbox = nd.textbbox((0, 0), "♪", font=font)
tw = bbox[2] - bbox[0]; th = bbox[3] - bbox[1]
nd.text(((S - tw) / 2 - bbox[0], (S - th) / 2 - bbox[1] - 6), "♪", font=font, fill=(166, 173, 186, 255))
note.putalpha(Image.composite(note.split()[3], Image.new("L", (S, S), 0), mask))
img = Image.alpha_composite(img, note)

img.save(r"D:\EchoRealm\4.0开发版\icon.png")
print("saved", img.size)
