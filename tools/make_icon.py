#!/usr/bin/env python3
"""Generate the Neblium launcher icon set.

The mark is an N monogram inside a glowing orbital disk, over a deep-space
background. Everything is rendered at 2048px and downsampled for clean edges.
"""
import math
import os
import random

from PIL import Image, ImageDraw, ImageFilter

ROOT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res")
S = 2048
random.seed(7)


def radial_bg(size=S):
    img = Image.new("RGBA", (size, size), (4, 5, 12, 255))
    px = img.load()
    cx = cy = size / 2
    for y in range(size):
        for x in range(size):
            d = math.hypot(x - cx, y - cy) / (size * 0.72)
            t = min(1.0, d)
            # centre: deep indigo, edge: near-black
            r = int(16 * (1 - t) + 4 * t)
            g = int(20 * (1 - t) + 5 * t)
            b = int(46 * (1 - t) + 12 * t)
            px[x, y] = (r, g, b, 255)
    return img


def glow_layer(size, color, box, blur):
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    d.ellipse(box, fill=color)
    return layer.filter(ImageFilter.GaussianBlur(blur))


def ring(size, w, h, width, color, angle):
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    cx = cy = size // 2
    d.ellipse((cx - w // 2, cy - h // 2, cx + w // 2, cy + h // 2),
              outline=color, width=width)
    return layer.rotate(angle, resample=Image.BICUBIC, center=(cx, cy))


def add_glow(base, shape, blur=26, alpha=1.0):
    g = shape.filter(ImageFilter.GaussianBlur(blur))
    if alpha != 1.0:
        a = g.getchannel("A").point(lambda v: int(v * alpha))
        g.putalpha(a)
    return Image.alpha_composite(base, g)


def build_background():
    img = radial_bg()
    img = Image.alpha_composite(img, glow_layer(S, (72, 40, 160, 120), (-500, -420, 1100, 900), 300))
    img = Image.alpha_composite(img, glow_layer(S, (10, 110, 150, 90), (1050, 1250, 2500, 2450), 340))
    img = Image.alpha_composite(img, glow_layer(S, (150, 30, 90, 40), (1150, -300, 2200, 750), 380))

    stars = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    sd = ImageDraw.Draw(stars)
    for _ in range(420):
        x, y = random.randrange(S), random.randrange(S)
        r = random.choice([1, 1, 1, 2, 2, 3])
        a = random.randint(35, 150)
        col = random.choice([(200, 220, 255), (170, 220, 255), (210, 190, 255)])
        sd.ellipse((x - r, y - r, x + r, y + r), fill=col + (a,))
    for _ in range(9):
        x, y = random.randrange(180, S - 180), random.randrange(180, S - 180)
        sd.line((x - 12, y, x + 12, y), fill=(220, 240, 255, 170), width=2)
        sd.line((x, y - 12, x, y + 12), fill=(220, 240, 255, 170), width=2)
    return Image.alpha_composite(img, stars)


def build_foreground():
    fg = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    cx = cy = S // 2

    # orbital rings
    r1 = ring(S, 1200, 560, 30, (34, 211, 238, 255), -28)
    r2 = ring(S, 1200, 560, 30, (167, 139, 250, 255), 28)
    fg = add_glow(fg, r1, 34, 0.85)
    fg = add_glow(fg, r2, 34, 0.85)
    fg = Image.alpha_composite(fg, r1)
    fg = Image.alpha_composite(fg, r2)

    # planet dots on the rings
    dots = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    dd = ImageDraw.Draw(dots)
    for angle_deg, col in ((-28, (34, 211, 238, 255)), (28, (196, 181, 253, 255))):
        a = math.radians(angle_deg)
        # point at the right end of the ellipse
        ex, ey = 600, 0
        px = cx + ex * math.cos(a) - ey * math.sin(a)
        py = cy + ex * math.sin(a) + ey * math.cos(a)
        r = 26
        dd.ellipse((px - r, py - r, px + r, py + r), fill=col)
    fg = add_glow(fg, dots, 22, 1.0)
    fg = Image.alpha_composite(fg, dots)

    # central disk
    disc_mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(disc_mask).ellipse((cx - 420, cy - 420, cx + 420, cy + 420), fill=255)

    grad = Image.new("RGBA", (S, S))
    gp = grad.load()
    for y in range(S):
        for x in range(S):
            t = min(1.0, max(0.0, ((x - (cx - 420)) + (y - (cy - 420))) / (1680.0)))
            r = int(35 * (1 - t) + 10 * t)
            g = int(25 * (1 - t) + 18 * t)
            b = int(75 * (1 - t) + 42 * t)
            gp[x, y] = (r, g, b, 255)
    disc = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    disc.paste(grad, (0, 0), disc_mask)

    # soft outer glow + rim
    rim_glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(rim_glow).ellipse((cx - 425, cy - 425, cx + 425, cy + 425),
                                     outline=(34, 211, 238, 220), width=8)
    fg = add_glow(fg, rim_glow, 30, 1.0)
    fg = Image.alpha_composite(fg, disc)
    fg = Image.alpha_composite(fg, rim_glow)

    # N monogram
    n_layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    nd = ImageDraw.Draw(n_layer)
    pts = [(822, 1282), (822, 766), (1226, 1282), (1226, 766)]
    w = 104
    nd.line(pts, fill=(255, 255, 255, 255), width=w, joint="curve")
    for p in (pts[0], pts[1], pts[2], pts[3]):
        nd.ellipse((p[0] - w // 2, p[1] - w // 2, p[0] + w // 2, p[1] + w // 2),
                   fill=(255, 255, 255, 255))
    n_glow = n_layer.filter(ImageFilter.GaussianBlur(26))
    cyan = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    cyan.paste((90, 225, 255, 190), (0, 0), n_glow.getchannel("A"))
    fg = Image.alpha_composite(fg, cyan.filter(ImageFilter.GaussianBlur(8)))
    fg = Image.alpha_composite(fg, n_layer)

    # top-left sparkle
    sp = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    sd = ImageDraw.Draw(sp)
    sx, sy = 470, 610
    sd.line((sx - 26, sy, sx + 26, sy), fill=(255, 255, 255, 230), width=5)
    sd.line((sx, sy - 26, sx, sy + 26), fill=(255, 255, 255, 230), width=5)
    fg = add_glow(fg, sp, 10, 1.0)
    fg = Image.alpha_composite(fg, sp)
    return fg


def rounded(img, radius_ratio=0.22):
    mask = Image.new("L", img.size, 0)
    d = ImageDraw.Draw(mask)
    r = int(img.size[0] * radius_ratio)
    d.rounded_rectangle((0, 0, img.size[0] - 1, img.size[1] - 1), radius=r, fill=255)
    out = Image.new("RGBA", img.size, (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def save(img, path, size):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.resize((size, size), Image.LANCZOS).save(path, "PNG", optimize=True)


def main():
    bg = build_background()
    fg = build_foreground()
    full = Image.alpha_composite(bg, fg)

    densities = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    fg_sizes = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
    for name, size in densities.items():
        save(rounded(full), os.path.join(ROOT, "mipmap-" + name, "ic_launcher.png"), size)
        save(rounded(full), os.path.join(ROOT, "mipmap-" + name, "ic_launcher_round.png"), size)
        save(bg, os.path.join(ROOT, "mipmap-" + name, "ic_launcher_background.png"), fg_sizes[name])
        save(fg, os.path.join(ROOT, "mipmap-" + name, "ic_launcher_foreground.png"), fg_sizes[name])

    os.makedirs("preview", exist_ok=True)
    full.resize((512, 512), Image.LANCZOS).save("preview/icon.png")
    rounded(full).resize((512, 512), Image.LANCZOS).save("preview/icon_rounded.png")
    print("wrote icons to", os.path.abspath(ROOT))


if __name__ == "__main__":
    main()
