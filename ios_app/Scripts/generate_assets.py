#!/usr/bin/env python3
"""Generates MJGate iOS Assets.xcassets (AppIcon 1024x1024 RGB PNG, AccentColor, 4 custom gate SVGs)."""
import json
import os
import struct
import zlib

ASSETS = os.path.join("ios_app", "MJGateApp", "Resources", "Assets.xcassets")


def write_json(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(obj, f, indent=2)
        f.write("\n")


def write_png_rgb(path, width, height, pixels_rgb):
    """Minimal stdlib PNG writer for 24-bit RGB (no alpha channel)."""
    raw = bytearray()
    stride = width * 3
    for y in range(height):
        raw.append(0)  # filter type 0
        raw.extend(pixels_rgb[y * stride : (y + 1) * stride])

    def chunk(tag, data):
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", ihdr)
    png += chunk(b"IDAT", zlib.compress(bytes(raw), level=9))
    png += chunk(b"IEND", b"")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)


def render_app_icon(path, size=1024):
    """Renders ic_launcher_mjgate.xml geometry (108x108 viewport) cleanly with subtle vertical depth."""
    buf = bytearray(size * size * 3)
    s = size / 108.0

    def in_rect(vx, vy, x0, y0, w, h):
        return x0 <= vx < x0 + w and y0 <= vy < y0 + h

    for y in range(size):
        vy = (y + 0.5) / s
        # Subtle dark charcoal gradient (#1A1B1D -> #111112) matching Apple depth HIG
        t = y / (size - 1)
        bg_r = int(round(26 + (17 - 26) * t))
        bg_g = int(round(27 + (17 - 27) * t))
        bg_b = int(round(29 + (18 - 29) * t))
        row_off = y * size * 3
        for x in range(size):
            vx = (x + 0.5) / s
            left_leaf = in_rect(vx, vy, 34, 30, 17, 48)
            right_leaf = in_rect(vx, vy, 57, 30, 17, 48)
            left_handle = in_rect(vx, vy, 44, 52, 4, 6)
            right_handle = in_rect(vx, vy, 60, 52, 4, 6)
            if (left_leaf or right_leaf) and not (left_handle or right_handle):
                # Soft off-white gate leaves with slight top highlight
                lt = (vy - 30.0) / 48.0
                c = int(round(255 - 16 * max(0.0, min(1.0, lt))))
                r, g, b = c, c, c
            else:
                r, g, b = bg_r, bg_g, bg_b
            i = row_off + x * 3
            buf[i] = r
            buf[i + 1] = g
            buf[i + 2] = b
    write_png_rgb(path, size, size, buf)


def make_svg(path_d):
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none">\n'
        f'  <path d="{path_d}" stroke="#000000" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round"/>\n'
        '</svg>\n'
    )


def main():
    write_json(os.path.join(ASSETS, "Contents.json"), {"info": {"author": "xcode", "version": 1}})

    # AppIcon
    appicon_dir = os.path.join(ASSETS, "AppIcon.appiconset")
    render_app_icon(os.path.join(appicon_dir, "AppIcon-1024.png"), 1024)
    write_json(
        os.path.join(appicon_dir, "Contents.json"),
        {
            "images": [
                {
                    "filename": "AppIcon-1024.png",
                    "idiom": "universal",
                    "platform": "ios",
                    "size": "1024x1024",
                }
            ],
            "info": {"author": "xcode", "version": 1},
        },
    )

    # AccentColor (adaptive monochrome: deep charcoal in light mode, pure white in dark mode)
    accent_dir = os.path.join(ASSETS, "AccentColor.colorset")
    write_json(
        os.path.join(accent_dir, "Contents.json"),
        {
            "colors": [
                {
                    "color": {
                        "color-space": "srgb",
                        "components": {"alpha": "1.000", "blue": "0.078", "green": "0.075", "red": "0.075"},
                    },
                    "idiom": "universal",
                },
                {
                    "appearances": [{"appearance": "luminosity", "value": "dark"}],
                    "color": {
                        "color-space": "srgb",
                        "components": {"alpha": "1.000", "blue": "1.000", "green": "1.000", "red": "1.000"},
                    },
                    "idiom": "universal",
                },
            ],
            "info": {"author": "xcode", "version": 1},
        },
    )

    # 4 custom gate vector icons (exact pathData from android_app/app/src/main/res/drawable/)
    custom_icons = {
        "gate_double": "M3,20h18M5,20V5a1,1 0 0 1 1,-1h5v16M13,20V4h5a1,1 0 0 1 1,1v15M9,12v0.01M15,12v0.01",
        "gate_single": "M4,20h16M7,20V5a1,1 0 0 1 1,-1h8a1,1 0 0 1 1,1v15M14,12v0.01",
        "gate_iron": "M2,20h20M3.5,6h17v14h-17zM3.5,13h17M6.9,6v14M10.3,6v14M13.7,6v14M17.1,6v14",
        "barrier": "M4,20h6M5,20v-6a2,2 0 0 1 2,-2h0a2,2 0 0 1 2,2v6M9,14l11,-3M13,12.9l1.2,2.2M17.2,11.7l1.2,2.2",
    }
    for name, d in custom_icons.items():
        img_dir = os.path.join(ASSETS, f"{name}.imageset")
        os.makedirs(img_dir, exist_ok=True)
        with open(os.path.join(img_dir, f"{name}.svg"), "w", encoding="utf-8", newline="\n") as f:
            f.write(make_svg(d))
        write_json(
            os.path.join(img_dir, "Contents.json"),
            {
                "images": [{"filename": f"{name}.svg", "idiom": "universal"}],
                "info": {"author": "xcode", "version": 1},
                "properties": {
                    "preserves-vector-representation": True,
                    "template-rendering-intent": "template",
                },
            },
        )
    print("Generated Assets.xcassets successfully.")


if __name__ == "__main__":
    main()
