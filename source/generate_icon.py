#!/usr/bin/env python3
"""Generate the EchoManga source icon at Android launcher densities."""

import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter


DENSITIES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}


def make_icon(output: Path, size: int) -> None:
    scale = 4
    canvas_size = size * scale

    image = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    pixels = image.load()

    for y in range(canvas_size):
        for x in range(canvas_size):
            ratio = (x + y) / (2 * (canvas_size - 1))
            pixels[x, y] = (
                int(24 + 35 * ratio),
                int(37 + 43 * ratio),
                int(72 + 78 * ratio),
                255,
            )

    mask = Image.new("L", (canvas_size, canvas_size), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        (0, 0, canvas_size - 1, canvas_size - 1),
        radius=int(canvas_size * 0.23),
        fill=255,
    )
    image.putalpha(mask)

    shadow = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle(
        (
            int(0.17 * canvas_size),
            int(0.24 * canvas_size),
            int(0.83 * canvas_size),
            int(0.75 * canvas_size),
        ),
        radius=int(0.07 * canvas_size),
        fill=(5, 13, 33, 100),
    )
    shadow = shadow.filter(ImageFilter.GaussianBlur(int(canvas_size * 0.025)))
    image = Image.alpha_composite(image, shadow)

    draw = ImageDraw.Draw(image)
    white = (245, 249, 255, 255)
    cyan = (113, 224, 239, 255)
    blue = (91, 131, 184, 255)

    draw.rounded_rectangle(
        (
            int(0.20 * canvas_size),
            int(0.25 * canvas_size),
            int(0.49 * canvas_size),
            int(0.74 * canvas_size),
        ),
        radius=int(0.055 * canvas_size),
        fill=white,
    )
    draw.rounded_rectangle(
        (
            int(0.51 * canvas_size),
            int(0.25 * canvas_size),
            int(0.80 * canvas_size),
            int(0.74 * canvas_size),
        ),
        radius=int(0.055 * canvas_size),
        fill=white,
    )
    draw.rounded_rectangle(
        (
            int(0.485 * canvas_size),
            int(0.28 * canvas_size),
            int(0.515 * canvas_size),
            int(0.72 * canvas_size),
        ),
        radius=int(0.012 * canvas_size),
        fill=cyan,
    )

    for line_y in (0.42, 0.51, 0.60):
        draw.rounded_rectangle(
            (
                int(0.25 * canvas_size),
                int(line_y * canvas_size),
                int(0.43 * canvas_size),
                int((line_y + 0.018) * canvas_size),
            ),
            radius=int(0.009 * canvas_size),
            fill=blue,
        )
        draw.rounded_rectangle(
            (
                int(0.57 * canvas_size),
                int(line_y * canvas_size),
                int(0.75 * canvas_size),
                int((line_y + 0.018) * canvas_size),
            ),
            radius=int(0.009 * canvas_size),
            fill=blue,
        )

    draw.rounded_rectangle(
        (
            int(0.24 * canvas_size),
            int(0.20 * canvas_size),
            int(0.76 * canvas_size),
            int(0.235 * canvas_size),
        ),
        radius=int(0.017 * canvas_size),
        fill=cyan,
    )

    image = image.resize((size, size), Image.Resampling.LANCZOS)
    output.parent.mkdir(parents=True, exist_ok=True)
    image.save(output, optimize=True)


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("Usage: generate_icon.py <android-res-directory>")

    resource_dir = Path(sys.argv[1])
    for density, size in DENSITIES.items():
        make_icon(resource_dir / density / "ic_launcher.png", size)


if __name__ == "__main__":
    main()
