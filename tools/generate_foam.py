#!/usr/bin/env python3
"""Generate the tileable foam sprites (64x64, 16 texels per block). Standard library only, deterministic.

Three nested coverage levels share one froth pattern, so stacking them with rising opacity looks like foam
growing or dissolving. foam_height.png stores that pattern as a value for the ocean shader's own threshold.
"""
import math
from pathlib import Path
import random
import struct
import zlib

N = 64
rng = random.Random(63)


def noise(cells):
    grid = [[rng.random() for _ in range(cells)] for _ in range(cells)]
    def at(x, y):
        gx, gy = x / N * cells, y / N * cells
        ix, iy = int(gx), int(gy)
        fx, fy = gx - ix, gy - iy
        fx, fy = fx * fx * (3 - 2 * fx), fy * fy * (3 - 2 * fy)
        a, b = grid[iy % cells], grid[(iy + 1) % cells]
        return (a[ix % cells] * (1 - fx) + a[(ix + 1) % cells] * fx) * (1 - fy) \
            + (b[ix % cells] * (1 - fx) + b[(ix + 1) % cells] * fx) * fy
    return at


def web(points):
    """Cell borders of a wrapped Voronoi diagram: 0 on the thin froth walls between bubbles."""
    def at(x, y):
        d = sorted(math.hypot((x - px + N / 2) % N - N / 2, (y - py + N / 2) % N - N / 2) for px, py in points)
        return d[1] - d[0]
    return at


large = web([(rng.uniform(0, N), rng.uniform(0, N)) for _ in range(38)])
small = web([(rng.uniform(0, N), rng.uniform(0, N)) for _ in range(150)])
warp_x, warp_y, patches, grain = noise(8), noise(8), noise(5), noise(32)
raw = []
for y in range(N):
    for x in range(N):
        wx, wy = (x + 7 * (warp_x(x, y) - .5)) % N, (y + 7 * (warp_y(x, y) - .5)) % N
        raw.append(-.55 * min(large(wx, wy), 6) / 6 - .22 * min(small(wx, wy), 3) / 3
                   + .36 * patches(x, y) + .16 * grain(x, y))
# Rank normalization makes a threshold equal to the covered fraction.
order = sorted(range(N * N), key=raw.__getitem__)
rank = [0.0] * (N * N)
for position, index in enumerate(order):
    rank[index] = position / (N * N - 1)


def png(path, pixels):
    rows = b"".join(b"\0" + b"".join(bytes(p) for p in pixels[y * N:y * N + N]) for y in range(N))
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", N, N, 8, 6, 0, 0, 0))
                     + chunk(b"IDAT", zlib.compress(rows, 9)) + chunk(b"IEND", b""))


out = Path(__file__).resolve().parents[1] / "src/main/resources/assets/waves/textures/block"
out.mkdir(parents=True, exist_ok=True)
for level, coverage in enumerate((.24, .5, .8)):
    pixels = []
    for value in rank:
        strength = min(1, max(0, (value - (1 - coverage)) / .1))
        tone = 215 + int(40 * value)
        # Four opacity steps keep the hard-edged pixel look of vanilla textures.
        pixels.append((tone, tone, tone, round(strength * 4) * 255 // 4))
    png(out / f"foam_{level}.png", pixels)
png(out / "foam_height.png", [(round(v * 255),) * 3 + (255,) for v in rank])
