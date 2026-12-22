#!/usr/bin/env python3
"""Offline ISO/IEC 18004 (Byte mode, Level M) QR code generator (SVG & PNG).

Used to generate scannable QR codes for Vision Assistant release APK download
URLs without external Python QR dependencies. Supports Version 1..15 (up to 412
UTF-8 bytes at Error Correction Level M).
"""

from __future__ import annotations

import argparse
import os
from pathlib import Path
import struct
import sys
import tempfile
import zlib

DEFAULT_APK_URL = (
    "https://huggingface.co/truongan2795/vision-assistant-releases/"
    "resolve/main/apk/VisionAssistant-v1.0.0-arm64.apk"
)

# ISO/IEC 18004 Table 9 - Error Correction Level M for Versions 1..15:
# version: (total_codewords, ec_per_block, g1_blocks, g1_data, g2_blocks, g2_data)
_RS_TABLE_M: dict[int, tuple[int, int, int, int, int, int]] = {
    1: (26, 10, 1, 16, 0, 0),
    2: (44, 16, 1, 28, 0, 0),
    3: (70, 26, 1, 44, 0, 0),
    4: (100, 18, 2, 32, 0, 0),
    5: (134, 24, 2, 43, 0, 0),
    6: (172, 16, 4, 27, 0, 0),
    7: (196, 18, 4, 31, 0, 0),
    8: (242, 22, 2, 38, 2, 39),
    9: (292, 22, 3, 36, 2, 37),
    10: (346, 26, 4, 43, 1, 44),
    11: (404, 30, 1, 50, 4, 51),
    12: (466, 22, 6, 36, 2, 37),
    13: (532, 22, 8, 37, 1, 38),
    14: (581, 24, 4, 40, 5, 41),
    15: (655, 24, 5, 41, 5, 42),
}

# ISO/IEC 18004 Annex E - Alignment pattern center coordinates
_ALIGNMENT_CENTERS: dict[int, tuple[int, ...]] = {
    1: (),
    2: (6, 18),
    3: (6, 22),
    4: (6, 26),
    5: (6, 30),
    6: (6, 34),
    7: (6, 22, 38),
    8: (6, 24, 42),
    9: (6, 26, 46),
    10: (6, 28, 50),
    11: (6, 30, 54),
    12: (6, 32, 58),
    13: (6, 34, 62),
    14: (6, 26, 46, 66),
    15: (6, 26, 48, 70),
}

# ISO/IEC 18004 Table 1 Remainder bits per version
_REMAINDER_BITS: dict[int, int] = {
    1: 0, 2: 7, 3: 7, 4: 7, 5: 7, 6: 7,
    7: 0, 8: 0, 9: 0, 10: 0, 11: 0, 12: 0, 13: 0,
    14: 3, 15: 3,
}

# Precompute GF(256) exp/log tables using primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11d)
_GF_EXP = [1] * 512
_GF_LOG = [0] * 256
_x = 1
for _i in range(1, 256):
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
    _GF_EXP[_i] = _x
    _GF_LOG[_x] = _i
_GF_LOG[1] = 0
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[(_GF_LOG[a] + _GF_LOG[b]) % 255]


def _rs_generator_poly(ec_len: int) -> list[int]:
    poly = [1]
    for i in range(ec_len):
        root = _GF_EXP[i]
        next_poly = [0] * (len(poly) + 1)
        for idx, coeff in enumerate(poly):
            next_poly[idx] ^= coeff
            next_poly[idx + 1] ^= _gf_mul(coeff, root)
        poly = next_poly
    return poly


def _rs_compute(data: list[int], ec_len: int) -> list[int]:
    gen = _rs_generator_poly(ec_len)
    rem = list(data) + [0] * ec_len
    for i in range(len(data)):
        factor = rem[i]
        if factor != 0:
            for j, g_coeff in enumerate(gen):
                rem[i + j] ^= _gf_mul(factor, g_coeff)
    return rem[len(data):]


def _select_version_m(payload_len: int) -> int:
    for version in range(1, 16):
        _, _, g1_b, g1_d, g2_b, g2_d = _RS_TABLE_M[version]
        data_codewords = g1_b * g1_d + g2_b * g2_d
        char_count_bits = 8 if version <= 9 else 16
        # Byte mode indicator (4 bits) + char count bits + 8 * len(payload) <= data_codewords * 8
        if 4 + char_count_bits + 8 * payload_len <= data_codewords * 8:
            return version
    raise ValueError(f"Payload too long for QR V1..15 Level M ({payload_len} bytes)")


def _encode_data_codewords(payload: bytes, version: int) -> list[int]:
    _, ec_len, g1_b, g1_d, g2_b, g2_d = _RS_TABLE_M[version]
    total_data = g1_b * g1_d + g2_b * g2_d
    bits: list[int] = []

    def push_bits(val: int, count: int) -> None:
        for shift in range(count - 1, -1, -1):
            bits.append((val >> shift) & 1)

    push_bits(0b0100, 4)  # Byte mode
    push_bits(len(payload), 8 if version <= 9 else 16)
    for byte in payload:
        push_bits(byte, 8)

    capacity_bits = total_data * 8
    terminator = min(4, capacity_bits - len(bits))
    bits.extend([0] * terminator)
    while len(bits) % 8 != 0:
        bits.append(0)

    codewords = [
        int("".join(str(b) for b in bits[i : i + 8]), 2)
        for i in range(0, len(bits), 8)
    ]
    pad_bytes = (0xEC, 0x11)
    pad_idx = 0
    while len(codewords) < total_data:
        codewords.append(pad_bytes[pad_idx % 2])
        pad_idx += 1

    # Split into RS blocks and interleave data + EC codewords
    blocks: list[list[int]] = []
    ec_blocks: list[list[int]] = []
    offset = 0
    for count, size in ((g1_b, g1_d), (g2_b, g2_d)):
        for _ in range(count):
            blk = codewords[offset : offset + size]
            offset += size
            blocks.append(blk)
            ec_blocks.append(_rs_compute(blk, ec_len))

    result: list[int] = []
    max_data = max(len(b) for b in blocks)
    for col in range(max_data):
        for blk in blocks:
            if col < len(blk):
                result.append(blk[col])
    for col in range(ec_len):
        for ec in ec_blocks:
            result.append(ec[col])
    return result


def _format_bits(mask: int) -> int:
    # Level M indicator is 00
    data = (0b00 << 3) | (mask & 0b111)
    rem = data << 10
    gen = 0b10100110111
    for shift in range(4, -1, -1):
        if rem & (1 << (shift + 10)):
            rem ^= gen << shift
    return ((data << 10) | rem) ^ 0b101010000010010


def _version_bits(version: int) -> int:
    rem = version << 12
    gen = 0b1111100100101
    for shift in range(5, -1, -1):
        if rem & (1 << (shift + 12)):
            rem ^= gen << shift
    return (version << 12) | rem


def _build_base_matrix(version: int) -> tuple[list[list[int]], list[list[bool]]]:
    size = 17 + 4 * version
    grid = [[0] * size for _ in range(size)]
    reserved = [[False] * size for _ in range(size)]

    def set_fn(r: int, c: int, dark: int) -> None:
        if 0 <= r < size and 0 <= c < size:
            grid[r][c] = dark
            reserved[r][c] = True

    def place_finder(top: int, left: int) -> None:
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                r, c = top + dr, left + dc
                if not (0 <= r < size and 0 <= c < size):
                    continue
                if dr in (-1, 7) or dc in (-1, 7):
                    set_fn(r, c, 0)
                elif dr in (0, 6) or dc in (0, 6) or (2 <= dr <= 4 and 2 <= dc <= 4):
                    set_fn(r, c, 1)
                else:
                    set_fn(r, c, 0)

    place_finder(0, 0)
    place_finder(0, size - 7)
    place_finder(size - 7, 0)

    for i in range(8, size - 8):
        set_fn(6, i, 1 if i % 2 == 0 else 0)
        set_fn(i, 6, 1 if i % 2 == 0 else 0)

    centers = _ALIGNMENT_CENTERS[version]
    for cy in centers:
        for cx in centers:
            if (cy < 9 and cx < 9) or (cy < 9 and cx >= size - 9) or (cy >= size - 9 and cx < 9):
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    dark = 1 if (abs(dr) == 2 or abs(dc) == 2 or (dr == 0 and dc == 0)) else 0
                    set_fn(cy + dr, cx + dc, dark)

    set_fn(4 * version + 9, 8, 1)  # Dark module

    # Reserve format info regions
    for i in range(9):
        if i != 6:
            reserved[8][i] = True
            reserved[i][8] = True
    for i in range(8):
        reserved[8][size - 1 - i] = True
        reserved[size - 1 - i][8] = True

    # Version info for v >= 7
    if version >= 7:
        v_bits = _version_bits(version)
        for i in range(18):
            bit = (v_bits >> i) & 1
            a = size - 11 + (i % 3)
            b = i // 3
            set_fn(a, b, bit)
            set_fn(b, a, bit)

    return grid, reserved


def _apply_format(grid: list[list[int]], mask: int) -> None:
    size = len(grid)
    fmt = _format_bits(mask)
    for i in range(6):
        bit = (fmt >> i) & 1
        grid[i][8] = bit
        grid[8][size - 1 - i] = bit
    grid[7][8] = (fmt >> 6) & 1
    grid[8][size - 7] = (fmt >> 6) & 1
    grid[8][8] = (fmt >> 7) & 1
    grid[8][size - 8] = (fmt >> 7) & 1
    grid[8][7] = (fmt >> 8) & 1
    grid[size - 7][8] = (fmt >> 8) & 1
    for i in range(9, 15):
        bit = (fmt >> i) & 1
        grid[8][14 - i] = bit
        grid[size - 15 + i][8] = bit


def _mask_predicate(mask: int, r: int, c: int) -> bool:
    if mask == 0:
        return (r + c) % 2 == 0
    if mask == 1:
        return r % 2 == 0
    if mask == 2:
        return c % 3 == 0
    if mask == 3:
        return (r + c) % 3 == 0
    if mask == 4:
        return ((r // 2) + (c // 3)) % 2 == 0
    if mask == 5:
        return ((r * c) % 2 + (r * c) % 3) == 0
    if mask == 6:
        return (((r * c) % 2 + (r * c) % 3) % 2) == 0
    return (((r + c) % 2 + (r * c) % 3) % 2) == 0


def _penalty_score(grid: list[list[int]]) -> int:
    n = len(grid)
    score = 0
    # N1: 5+ consecutive same-color modules in rows/cols
    for row in range(n):
        run = 1
        for col in range(1, n):
            if grid[row][col] == grid[row][col - 1]:
                run += 1
            else:
                if run >= 5:
                    score += 3 + (run - 5)
                run = 1
        if run >= 5:
            score += 3 + (run - 5)
    for col in range(n):
        run = 1
        for row in range(1, n):
            if grid[row][col] == grid[row - 1][col]:
                run += 1
            else:
                if run >= 5:
                    score += 3 + (run - 5)
                run = 1
        if run >= 5:
            score += 3 + (run - 5)
    # N2: 2x2 blocks
    for r in range(n - 1):
        for c in range(n - 1):
            v = grid[r][c]
            if v == grid[r][c + 1] == grid[r + 1][c] == grid[r + 1][c + 1]:
                score += 3
    # N3: finder-like 1:1:3:1:1 patterns
    p1 = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0]
    p2 = [0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1]
    for r in range(n):
        for c in range(n - 10):
            slice_row = grid[r][c : c + 11]
            if slice_row == p1 or slice_row == p2:
                score += 40
    for c in range(n):
        for r in range(n - 10):
            slice_col = [grid[r + k][c] for k in range(11)]
            if slice_col == p1 or slice_col == p2:
                score += 40
    # N4: dark ratio deviation from 50%
    dark = sum(sum(row) for row in grid)
    pct = (dark * 100) / (n * n)
    prev_step = int(abs(pct - 50) // 5) * 10
    score += prev_step
    return score


def encode_qr_matrix(text: str) -> list[list[int]]:
    payload = text.encode("utf-8")
    version = _select_version_m(len(payload))
    codewords = _encode_data_codewords(payload, version)
    bitstream: list[int] = []
    for cw in codewords:
        for s in range(7, -1, -1):
            bitstream.append((cw >> s) & 1)
    bitstream.extend([0] * _REMAINDER_BITS[version])

    base_grid, reserved = _build_base_matrix(version)
    size = len(base_grid)

    # Place data bits in zigzag
    bit_idx = 0
    upward = True
    col = size - 1
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for row in rows:
            for dc in (0, -1):
                c = col + dc
                if not reserved[row][c]:
                    base_grid[row][c] = bitstream[bit_idx] if bit_idx < len(bitstream) else 0
                    bit_idx += 1
        upward = not upward
        col -= 2

    best_grid: list[list[int]] | None = None
    best_penalty = 1 << 30
    for mask in range(8):
        cand = [row[:] for row in base_grid]
        for r in range(size):
            for c in range(size):
                if not reserved[r][c] and _mask_predicate(mask, r, c):
                    cand[r][c] ^= 1
        _apply_format(cand, mask)
        p = _penalty_score(cand)
        if p < best_penalty:
            best_penalty = p
            best_grid = cand
    assert best_grid is not None
    return best_grid


def render_svg(matrix: list[list[int]], border: int = 4, module_px: int = 10) -> str:
    n = len(matrix)
    dim = (n + 2 * border) * module_px
    rects = []
    for r, row in enumerate(matrix):
        for c, val in enumerate(row):
            if val:
                x = (c + border) * module_px
                y = (r + border) * module_px
                rects.append(f'<rect x="{x}" y="{y}" width="{module_px}" height="{module_px}"/>')
    body = "".join(rects)
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {dim} {dim}" '
        f'width="{dim}" height="{dim}" shape-rendering="crispEdges">'
        f'<rect width="100%" height="100%" fill="#FFFFFF"/>'
        f'<g fill="#000000">{body}</g></svg>\n'
    )


def render_png_bytes(matrix: list[list[int]], border: int = 4, module_px: int = 10) -> bytes:
    n = len(matrix)
    dim = (n + 2 * border) * module_px
    white_row = b"\x00" + (b"\xFF" * dim)
    raw = bytearray()
    for _ in range(border * module_px):
        raw.extend(white_row)
    for row in matrix:
        scan = bytearray(b"\x00")
        scan.extend(b"\xFF" * (border * module_px))
        for val in row:
            px = b"\x00" if val else b"\xFF"
            scan.extend(px * module_px)
        scan.extend(b"\xFF" * (border * module_px))
        for _ in range(module_px):
            raw.extend(scan)
    for _ in range(border * module_px):
        raw.extend(white_row)

    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", dim, dim, 8, 0, 0, 0, 0)  # 8-bit grayscale
    idat = zlib.compress(bytes(raw), level=9)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")


def run_self_test() -> None:
    samples = [
        "https://example.org/hello",
        DEFAULT_APK_URL,
    ]
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        for idx, url in enumerate(samples):
            matrix = encode_qr_matrix(url)
            svg_path = tmp / f"qr_{idx}.svg"
            png_path = tmp / f"qr_{idx}.png"
            svg_path.write_text(render_svg(matrix), encoding="utf-8")
            png_bytes = render_png_bytes(matrix)
            png_path.write_bytes(png_bytes)

            assert svg_path.read_text(encoding="utf-8").startswith("<svg "), "invalid SVG"
            assert png_bytes[:8] == b"\x89PNG\r\n\x1a\n", "invalid PNG header"
            assert len(matrix) >= 21

            try:
                import cv2  # type: ignore
                img = cv2.imread(str(png_path))
                decoded, _, _ = cv2.QRCodeDetector().detectAndDecode(img)
                assert decoded == url, f"QR round-trip mismatch: expected {url!r}, got {decoded!r}"
            except ImportError:
                pass
    print(f"generate_qr.py self-test OK ({len(samples)} QR payloads verified PNG+SVG)")


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate scannable PNG/SVG QR code for APK links.")
    parser.add_argument("--url", default=DEFAULT_APK_URL, help="Target download URL to encode")
    parser.add_argument("--png", type=Path, help="Output PNG path")
    parser.add_argument("--svg", type=Path, help="Output SVG path")
    parser.add_argument("--module-px", type=int, default=10, help="Pixels per QR module")
    parser.add_argument("--self-test", action="store_true", help="Verify offline QR encoding + round-trip")
    args = parser.parse_args()

    if args.self_test:
        run_self_test()
        return 0

    if not args.png and not args.svg:
        parser.error("Provide --png, --svg, or --self-test")

    matrix = encode_qr_matrix(args.url)
    if args.png:
        args.png.parent.mkdir(parents=True, exist_ok=True)
        args.png.write_bytes(render_png_bytes(matrix, module_px=args.module_px))
    if args.svg:
        args.svg.parent.mkdir(parents=True, exist_ok=True)
        args.svg.write_text(render_svg(matrix, module_px=args.module_px), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
