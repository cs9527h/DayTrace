"""Measure the three-button bar in a synthetic API 26 emulator screenshot.

Use the 720 x 1280 AVD with the 540 x 1200, 240 dpi override. Run separately
with light and dark themes and the IME closed. Requires Pillow on the host.
"""
import argparse
from PIL import Image


def luminance(rgb):
    values = (v / 255 for v in rgb)
    linear = [v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4 for v in values]
    return sum(a * b for a, b in zip(linear, (0.2126, 0.7152, 0.0722)))


def verify(path, dark):
    with Image.open(path) as image:
        if image.size != (720, 1280):
            raise ValueError("Expected an unscaled 720 x 1280 capture")
        rgb = image.convert("RGB")
    background = luminance(rgb.getpixel((247, 1240)))
    passed = True
    for name, center in (("Back", 202), ("Home", 360), ("Overview", 520)):
        patch = rgb.crop((center - 24, 1216, center + 24, 1264))
        levels = sorted(luminance(patch.getpixel((x, y)))
                        for x in range(patch.width) for y in range(patch.height))
        # Require a visible stroke, not a single outlier at an antialiased edge.
        ink = levels[-32] if dark else levels[31]
        ratio = (max(ink, background) + 0.05) / (min(ink, background) + 0.05)
        print(f"{name} contrast {ratio:.2f}:1")
        if ratio < 3 or (ink > background) != dark:
            passed = False
    if not passed:
        raise SystemExit("Navigation icons lack contrast or have the wrong polarity")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("theme", choices=("light", "dark"))
    parser.add_argument("capture")
    args = parser.parse_args()
    verify(args.capture, args.theme == "dark")
