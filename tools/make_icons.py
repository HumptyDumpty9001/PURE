"""Draws the app icons (site/icons/*.png): a two-tone capsule with a price-tag badge."""
import math
import os
import sys

import cairocffi as cairo

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "site", "icons")


def rounded(ctx, x, y, w, h, r):
    ctx.new_sub_path()
    ctx.arc(x + w - r, y + r, r, -math.pi / 2, 0)
    ctx.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    ctx.arc(x + r, y + h - r, r, math.pi / 2, math.pi)
    ctx.arc(x + r, y + r, r, math.pi, 1.5 * math.pi)
    ctx.close_path()


def draw(size, path, maskable=False, corner=0.22):
    s = cairo.ImageSurface(cairo.FORMAT_ARGB32, size, size)
    c = cairo.Context(s)
    c.scale(size / 512, size / 512)
    bg = cairo.LinearGradient(0, 0, 512, 512)
    bg.add_color_stop_rgb(0, 0.10, 0.20, 0.16)
    bg.add_color_stop_rgb(1, 0.04, 0.09, 0.07)
    if maskable:
        c.rectangle(0, 0, 512, 512)
    else:
        rounded(c, 0, 0, 512, 512, 512 * corner)
    c.set_source(bg)
    c.fill()
    k = 0.78 if maskable else 1.0  # maskable icons keep their drawing inside the safe circle
    c.translate(256, 256)
    c.scale(k, k)
    # capsule
    c.save()
    c.rotate(-math.pi / 4)
    w, h = 330, 130
    rounded(c, -w / 2, -h / 2, w, h, h / 2)
    c.clip()
    c.rectangle(-w / 2, -h / 2, w / 2, h)
    c.set_source_rgb(0.18, 0.64, 0.48)
    c.fill()
    c.rectangle(0, -h / 2, w / 2, h)
    c.set_source_rgb(0.95, 0.97, 0.96)
    c.fill()
    c.rectangle(-w / 2, -h / 2 + 18, w, 22)  # shine
    c.set_source_rgba(1, 1, 1, 0.22)
    c.fill()
    c.restore()
    # badge with %
    c.arc(108, -112, 70, 0, 2 * math.pi)
    c.set_source_rgb(0.90, 0.56, 0.22)
    c.fill_preserve()
    c.set_line_width(12)
    c.set_source_rgb(0.06, 0.12, 0.10)
    c.stroke()
    c.set_source_rgb(1, 1, 1)
    c.select_font_face("DejaVu Sans", cairo.FONT_SLANT_NORMAL, cairo.FONT_WEIGHT_BOLD)
    c.set_font_size(86)
    xb, yb, tw, th, _, _ = c.text_extents("%")
    c.move_to(108 - tw / 2 - xb, -112 - th / 2 - yb)
    c.show_text("%")
    s.write_to_png(path)


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    draw(192, os.path.join(OUT, "icon-192.png"))
    draw(512, os.path.join(OUT, "icon-512.png"))
    draw(512, os.path.join(OUT, "icon-maskable-512.png"), maskable=True)
    draw(180, os.path.join(OUT, "apple-touch-icon.png"), maskable=True)  # iOS rounds the corners itself
    # Android launcher icons
    res = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "android", "res")
    for dpi, px in (("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)):
        os.makedirs(os.path.join(res, f"mipmap-{dpi}"), exist_ok=True)
        draw(px, os.path.join(res, f"mipmap-{dpi}", "ic_launcher.png"))
    print("ok", file=sys.stderr)
