#!/usr/bin/env python3
"""Generates the Geçit app icon and logo assets (flat, geometric, no gradients)."""
import os
from PIL import Image, ImageDraw

INK = (13, 16, 21, 255)
PAPER = (243, 241, 234, 255)
LIME = (201, 247, 58, 255)
CLEAR = (0, 0, 0, 0)

RES = "app/src/main/res"


def arch_mask(size, outer, inner):
    """Ring-shaped doorway arch, open at the bottom."""
    img = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(img)
    ox0, oy0, ox1, oy1, orad = outer
    ix0, iy0, ix1, iy1, irad = inner
    d.rounded_rectangle([ox0, oy0, ox1, oy1 + orad], radius=orad, fill=255)
    d.rectangle([ox0, oy1 - 2 * orad, ox1, oy1], fill=255)
    d.rounded_rectangle([ix0, iy0, ix1, iy1 + irad], radius=irad, fill=0)
    d.rectangle([ix0, iy1 - 2 * irad, ix1, iy1], fill=0)
    return img


def draw_mark(canvas_size, box_scale=1.0, offset=(0, 0)):
    """Draw the doorway + arrow mark on a transparent layer of canvas_size."""
    u = canvas_size / 108.0
    layer = Image.new("RGBA", (canvas_size, canvas_size), CLEAR)

    def X(v):
        return (54 + (v - 54) * box_scale + offset[0]) * u

    def V(v):
        return (54 + (v - 54) * box_scale + offset[1]) * u

    # doorway arch
    mask = arch_mask(
        canvas_size,
        (X(31), V(28), X(77), V(82), 23 * box_scale * u),
        (X(40.5), V(37.5), X(67.5), V(82), 13.5 * box_scale * u),
    )
    paper = Image.new("RGBA", (canvas_size, canvas_size), PAPER)
    layer.paste(paper, (0, 0), mask)

    # arrow pointing up inside the doorway
    d = ImageDraw.Draw(layer)
    d.rounded_rectangle([X(49.5), V(56), X(58.5), V(78)], radius=4.5 * box_scale * u, fill=LIME)
    d.polygon([(X(54), V(42)), (X(65), V(60)), (X(43), V(60))], fill=LIME)
    r = 1.6 * box_scale * u
    d.ellipse([X(54) - r, V(42.4) - r, X(54) + r, V(42.4) + r], fill=LIME)
    return layer


def rounded_tile(size, radius_frac=0.235):
    """Ink rounded square tile."""
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    r = int(size * radius_frac)
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=255)
    tile = Image.new("RGBA", (size, size), INK)
    return tile, m


def circle_tile(size):
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    d.ellipse([0, 0, size - 1, size - 1], fill=255)
    tile = Image.new("RGBA", (size, size), INK)
    return tile, m


def make_legacy(size, shape):
    big = size * 4
    if shape == "round":
        tile, m = circle_tile(big)
    else:
        tile, m = rounded_tile(big)
    out = Image.new("RGBA", (big, big), CLEAR)
    out.paste(tile, (0, 0), m)
    out.alpha_composite(draw_mark(big, box_scale=0.64))
    return out.resize((size, size), Image.LANCZOS)


def make_foreground(size):
    big = size * 4
    mark = draw_mark(big, box_scale=0.64)
    return mark.resize((size, size), Image.LANCZOS)


def make_full(size):
    """Full-bleed square icon with rounded tile and mark."""
    big = size * 4
    out = Image.new("RGBA", (big, big), CLEAR)
    out.paste(Image.new("RGBA", (big, big), INK), (0, 0), rounded_tile(big, 0.235)[1])
    out.alpha_composite(draw_mark(big, box_scale=0.64))
    return out.resize((size, size), Image.LANCZOS)


def make_logo(size):
    """Transparent mark for in-app use."""
    big = size * 2
    mark = draw_mark(big, box_scale=0.86)
    return mark.resize((size, size), Image.LANCZOS)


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
    preview = Image.new("RGBA", (4 * 256 + 50, 256 + 20), (240, 240, 240, 255))
    cards = [
        make_full(256),
        make_legacy(256, "round"),
        make_legacy(256, "square"),
        make_logo(256),
    ]
    for i, im in enumerate(cards):
        preview.alpha_composite(im, (10 + i * 266, 10))
    preview.save("/tmp/iconpreview/preview.png")


if __name__ == "__main__":
    main()
