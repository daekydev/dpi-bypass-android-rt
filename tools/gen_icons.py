#!/usr/bin/env python3
"""Generates the Geçit app icon and logo assets.

Mark: geometric white "G" monogram on a deep-indigo -> violet gradient tile.
Flat shapes only; no glow, no noise.
"""
import os
from PIL import Image, ImageDraw

RES = "app/src/main/res"
CLEAR = (0, 0, 0, 0)
WHITE = (255, 255, 255, 255)
GRAD_START = (40, 16, 92)    # #280F5C deep indigo
GRAD_END = (124, 58, 237)    # #7C3AED violet
TILE_RADIUS = 0.235


def gradient_tile(size, rounded=True):
    """Diagonal gradient rounded square, transparent corners."""
    img = Image.new("RGB", (size, size))
    px = img.load()
    x0, y0, z0 = GRAD_START
    x1, y1, z1 = GRAD_END
    for y in range(size):
        ty = y / (size - 1)
        for x in range(size):
            s = min(1.0, max(0.0, (x * 0.30 + y * 0.70) / size))
            v = s * 0.88 + ty * 0.12
            px[x, y] = (
                int(x0 + (x1 - x0) * v),
                int(y0 + (y1 - y0) * v),
                int(z0 + (z1 - z0) * v),
            )
    mask = Image.new("L", (size, size), 255 if not rounded else 0)
    if rounded:
        d = ImageDraw.Draw(mask)
        d.rounded_rectangle(
            [0, 0, size - 1, size - 1], radius=int(size * TILE_RADIUS), fill=255
        )
    out = Image.new("RGBA", (size, size), CLEAR)
    out.paste(img.convert("RGBA"), (0, 0), mask)
    return out


def mark_g(size, frac=0.305):
    """Geometric white G monogram on a transparent layer."""
    img = Image.new("RGBA", (size, size), CLEAR)
    d = ImageDraw.Draw(img)
    c = size / 2
    r_out = size * frac
    t = r_out * 0.41
    r_in = r_out - t
    d.ellipse([c - r_out, c - r_out, c + r_out, c + r_out], fill=WHITE)
    d.ellipse([c - r_in, c - r_in, c + r_in, c + r_in], fill=CLEAR)
    big = r_out * 2.2
    # opening of the G on the upper right (between 10 and 45 degrees)
    d.polygon([(c, c), (c + big, c - big * 0.18), (c + big, c - big)], fill=CLEAR)
    # crossbar from the centre to the right outer edge
    d.rectangle([c - t * 0.02, c - t * 0.40, c + r_out, c + t * 0.60], fill=WHITE)
    return img


def make_legacy(size, shape):
    big = size * 4
    if shape == "round":
        mask = Image.new("L", (big, big), 0)
        ImageDraw.Draw(mask).ellipse([0, 0, big - 1, big - 1], fill=255)
        tile = gradient_tile(big, rounded=False)
        out = Image.new("RGBA", (big, big), CLEAR)
        out.paste(tile, (0, 0), mask)
    else:
        out = gradient_tile(big, rounded=True)
    out.alpha_composite(mark_g(big, 0.305))
    return out.resize((size, size), Image.LANCZOS)


def make_foreground(size):
    """Adaptive foreground: G centred in the 66dp safe zone of the 108dp canvas."""
    big = size * 4
    mark = mark_g(big, 0.22)
    return mark.resize((size, size), Image.LANCZOS)


def make_logo(size):
    """In-app logo: rounded gradient tile with the G mark."""
    big = size * 2
    tile = gradient_tile(big, rounded=True)
    tile.alpha_composite(mark_g(big, 0.305))
    return tile.resize((size, size), Image.LANCZOS)


def main():
    densities = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for d, px in densities.items():
        folder = os.path.join(RES, f"mipmap-{d}")
        os.makedirs(folder, exist_ok=True)
        make_legacy(px, "square").save(os.path.join(folder, "ic_launcher.png"))
        make_legacy(px, "round").save(os.path.join(folder, "ic_launcher_round.png"))
        fg = int(px * 108 / 48)
        make_foreground(fg).save(os.path.join(folder, "ic_launcher_foreground.png"))

    os.makedirs(os.path.join(RES, "drawable-nodpi"), exist_ok=True)
    make_logo(512).save(os.path.join(RES, "drawable-nodpi", "ic_logo.png"))
    os.makedirs("/tmp/iconpreview", exist_ok=True)
    preview = Image.new("RGBA", (3 * 256 + 40, 256 + 20), (12, 9, 18, 255))
    cards = [make_logo(256), make_legacy(256, "round"), make_legacy(256, "square")]
    for i, im in enumerate(cards):
        preview.alpha_composite(im, (10 + i * 266, 10))
    preview.save("/tmp/iconpreview/preview.png")


if __name__ == "__main__":
    main()
