#!/usr/bin/env python3
"""Android 7.x / 8.0 向けのレガシー起動アイコン (PNG) を生成します。

Android 8.0 以降は adaptive icon (mipmap-anydpi-v26) が使われるため、
ここでは API 24〜25 用に同じデザインの PNG を出力します。

依存ライブラリはありません (標準ライブラリのみで PNG を書き出します)。

使い方:
    python3 tools/generate_icons.py
"""

from __future__ import annotations

import math
import os
import struct
import zlib

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES_DIR = os.path.join(ROOT, "app", "src", "main", "res")

# 出力サイズ (px)
DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}

# 背景のグラデーション (左上 → 右下)
COLOR_START = (0x63, 0x66, 0xF1)
COLOR_END = (0x37, 0x30, 0xA3)
WHITE = (255, 255, 255)

# 108 単位のキャンバス上で定義したシンボル (adaptive icon と同じ配置)
RING_CENTER = (50.0, 50.0)
RING_OUTER = 18.0
RING_INNER = 13.0
HANDLE_START = (63.0, 63.0)
HANDLE_END = (72.0, 72.0)
HANDLE_WIDTH = 7.0
STAR = [
    (50.0, 43.0),
    (51.8, 48.2),
    (57.0, 50.0),
    (51.8, 51.8),
    (50.0, 57.0),
    (48.2, 51.8),
    (43.0, 50.0),
    (48.2, 48.2),
]

SAMPLES = 3  # 1 ピクセルあたりのスーパーサンプリング数 (縦横)
SYMBOL_SCALE = 84.0  # 108 単位のキャンバスのうち、アイコン全体に割り当てる幅


def rounded_rect_inside(x: float, y: float, size: float, radius: float) -> bool:
    half = size / 2.0
    qx = abs(x - half) - (half - radius)
    qy = abs(y - half) - (half - radius)
    outside = math.hypot(max(qx, 0.0), max(qy, 0.0))
    inside = min(max(qx, qy), 0.0)
    return outside + inside - radius <= 0.0


def circle_inside(x: float, y: float, size: float) -> bool:
    half = size / 2.0
    return math.hypot(x - half, y - half) <= half


def segment_distance(px: float, py: float, ax: float, ay: float, bx: float, by: float) -> float:
    dx, dy = bx - ax, by - ay
    length_sq = dx * dx + dy * dy
    t = 0.0 if length_sq == 0 else ((px - ax) * dx + (py - ay) * dy) / length_sq
    t = max(0.0, min(1.0, t))
    return math.hypot(px - (ax + t * dx), py - (ay + t * dy))


def point_in_polygon(x: float, y: float, polygon: list[tuple[float, float]]) -> bool:
    inside = False
    n = len(polygon)
    for i in range(n):
        x1, y1 = polygon[i]
        x2, y2 = polygon[(i + 1) % n]
        if (y1 > y) != (y2 > y):
            x_cross = (x2 - x1) * (y - y1) / (y2 - y1) + x1
            if x < x_cross:
                inside = not inside
    return inside


def symbol_contains(u: float, v: float) -> bool:
    """108 単位キャンバス上の点 (u, v) が白いシンボルに含まれるか。"""
    distance = math.hypot(u - RING_CENTER[0], v - RING_CENTER[1])
    if RING_INNER <= distance <= RING_OUTER:
        return True
    if segment_distance(u, v, *HANDLE_START, *HANDLE_END) <= HANDLE_WIDTH / 2.0:
        return True
    return point_in_polygon(u, v, STAR)


def render(size: int, round_icon: bool) -> bytes:
    rows = []
    corner = size * 0.22
    half = size / 2.0
    scale = SYMBOL_SCALE / size
    step = 1.0 / SAMPLES
    total = SAMPLES * SAMPLES

    for py in range(size):
        row = bytearray()
        for px in range(size):
            bg_hits = 0
            fg_hits = 0
            for sy in range(SAMPLES):
                for sx in range(SAMPLES):
                    x = px + (sx + 0.5) * step
                    y = py + (sy + 0.5) * step
                    inside = (
                        circle_inside(x, y, size)
                        if round_icon
                        else rounded_rect_inside(x, y, size, corner)
                    )
                    if not inside:
                        continue
                    bg_hits += 1
                    # シンボル座標へ変換 (中心をアイコン中央に合わせる)
                    u = (x - half) * scale + 54.0
                    v = (y - half) * scale + 54.0
                    if symbol_contains(u, v):
                        fg_hits += 1

            alpha = round(255 * bg_hits / total)
            if bg_hits == 0:
                row.extend((0, 0, 0, 0))
                continue

            t = (px + py) / (2.0 * (size - 1))
            base = [COLOR_START[i] + (COLOR_END[i] - COLOR_START[i]) * t for i in range(3)]
            mix = fg_hits / bg_hits
            rgb = [round(base[i] + (WHITE[i] - base[i]) * mix) for i in range(3)]
            row.extend((rgb[0], rgb[1], rgb[2], alpha))
        rows.append(bytes(row))
    return b"".join(b"\x00" + r for r in rows)


def png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    body = chunk_type + data
    return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)


def write_png(path: str, size: int, raw: bytes) -> None:
    header = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)  # 8bit RGBA
    data = (
        b"\x89PNG\r\n\x1a\n"
        + png_chunk(b"IHDR", header)
        + png_chunk(b"IDAT", zlib.compress(raw, 9))
        + png_chunk(b"IEND", b"")
    )
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(data)


def main() -> None:
    for density, size in DENSITIES.items():
        directory = os.path.join(RES_DIR, f"mipmap-{density}")
        write_png(os.path.join(directory, "ic_launcher.png"), size, render(size, round_icon=False))
        write_png(
            os.path.join(directory, "ic_launcher_round.png"), size, render(size, round_icon=True)
        )
        print(f"generated {density}: {size}x{size}")


if __name__ == "__main__":
    main()
