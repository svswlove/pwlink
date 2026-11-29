#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：生成配对二维码（Byte 模式、纠错等级 M、版本 1–7），输出内联 SVG。
设计初心：桌面端要展示二维码，但运行环境里没有 segno / qrcode，也没有网络可装。
          与其前端塞一份几十 KB 的第三方 JS，不如把这几十行算法留在 Python 里：可控、可测、
          不引入任何外部资源，也不用联网。范围刻意压到「够用就停」——版本 1–7、
          单一纠错等级、单一编码模式，超出就抛错，不猜。
数据源与口径：ISO/IEC 18004。容量表与纠错块表按标准硬编码；版本信息与格式信息用 BCH 现算，
              不抄常数，减少记错一个数就整张废掉的风险。
上下游调用关系：被 app.py 的同步控制台调用（返回 SVG 字符串直接内联到页面）；
                被 tests/test_qr_code.py 用「自己生成、自己解码」闭环校验。
"""
from __future__ import annotations

# 纠错等级 M：每块纠错码字数、分组结构（组1块数,组1数据码字,组2块数,组2数据码字）
# 每行都满足「总码字 = 数据 + 纠错×块数」，tests 里有断言守着这条自洽性。
_EC_M = {
    1: (10, 1, 16, 0, 0),
    2: (16, 1, 28, 0, 0),
    3: (26, 1, 44, 0, 0),
    4: (18, 2, 32, 0, 0),
    5: (24, 2, 43, 0, 0),
    6: (16, 4, 27, 0, 0),
    7: (18, 4, 31, 0, 0),
    8: (22, 2, 38, 2, 39),
}

_TOTAL_CODEWORDS = {1: 26, 2: 44, 3: 70, 4: 100, 5: 134, 6: 172, 7: 196, 8: 242}

_ALIGN = {
    1: [],
    2: [6, 18],
    3: [6, 22],
    4: [6, 26],
    5: [6, 30],
    6: [6, 34],
    7: [6, 22, 38],
    8: [6, 24, 42],
}

_EC_LEVEL_BITS = {"L": 0b01, "M": 0b00, "Q": 0b11, "H": 0b10}

# ---- GF(256)，本原多项式 0x11D ----
_EXP = [0] * 512
_LOG = [0] * 256
_x = 1
for _i in range(255):
    _EXP[_i] = _x
    _LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _EXP[_i] = _EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _EXP[_LOG[a] + _LOG[b]]


def _rs_generator(ec_len: int) -> list[int]:
    poly = [1]
    for i in range(ec_len):
        nxt = [0] * (len(poly) + 1)
        for j, coef in enumerate(poly):
            nxt[j] ^= coef
            nxt[j + 1] ^= _gf_mul(coef, _EXP[i])
        poly = nxt
    return poly


def _rs_ec(data: list[int], ec_len: int) -> list[int]:
    gen = _rs_generator(ec_len)
    res = [0] * ec_len
    for byte in data:
        factor = byte ^ res[0]
        res = res[1:] + [0]
        if factor:
            for i, g in enumerate(gen[1:]):
                res[i] ^= _gf_mul(g, factor)
    return res


def _bch_remainder(value: int, poly: int, poly_bits: int) -> int:
    v = value << (poly_bits - 1)
    while v.bit_length() >= poly_bits:
        v ^= poly << (v.bit_length() - poly_bits)
    return v


def _format_bits(ec_level: str, mask: int) -> int:
    data = (_EC_LEVEL_BITS[ec_level] << 3) | mask
    return ((data << 10) | _bch_remainder(data, 0x537, 11)) ^ 0x5412


def _version_bits(version: int) -> int:
    return (version << 12) | _bch_remainder(version, 0x1F25, 13)


class QRCode:
    """一张二维码。构造时就完成编码与掩码选择，`modules` 是最终的布尔矩阵。"""

    def __init__(self, text: str, ec_level: str = "M"):
        if ec_level not in _EC_M_BY_LEVEL:
            raise ValueError(f"只支持纠错等级 {sorted(_EC_M_BY_LEVEL)}，收到 {ec_level}")
        self.text = text
        self.data = text.encode("utf-8")
        self.ec_level = ec_level
        self.version = self._pick_version(len(self.data), ec_level)
        self.size = 17 + 4 * self.version
        self.modules = [[False] * self.size for _ in range(self.size)]
        self._reserved = [[False] * self.size for _ in range(self.size)]
        self._draw_function_patterns()
        codewords = self._build_codewords()
        self._place_data(codewords)
        self.mask = self._choose_mask()
        self._apply_mask(self.mask)
        self._draw_format(self.mask)
        if self.version >= 7:
            self._draw_version()

    # ------------------------------------------------------------------
    # 容量
    # ------------------------------------------------------------------

    @staticmethod
    def _capacity_bytes(version: int, ec_level: str) -> int:
        ec_len, g1n, g1d, g2n, g2d = _EC_M_BY_LEVEL[ec_level][version]
        data_cw = g1n * g1d + g2n * g2d
        # mode(4) + count(8) 共 12 位，剩下才是内容
        return (data_cw * 8 - 12) // 8

    def _pick_version(self, nbytes: int, ec_level: str) -> int:
        for v in sorted(_EC_M_BY_LEVEL[ec_level]):
            if nbytes <= self._capacity_bytes(v, ec_level):
                return v
        raise ValueError(f"内容 {nbytes} 字节超出本编码器支持范围（最大 {self._capacity_bytes(8, ec_level)}）")

    # ------------------------------------------------------------------
    # 码字
    # ------------------------------------------------------------------

    def _build_codewords(self) -> list[int]:
        ec_len, g1n, g1d, g2n, g2d = _EC_M_BY_LEVEL[self.ec_level][self.version]
        data_cw = g1n * g1d + g2n * g2d

        bits: list[int] = []

        def push(value: int, length: int):
            for i in range(length - 1, -1, -1):
                bits.append((value >> i) & 1)

        push(0b0100, 4)                       # Byte 模式
        push(len(self.data), 8)               # 版本 1–9 的字符计数是 8 位
        for b in self.data:
            push(b, 8)

        capacity_bits = data_cw * 8
        if len(bits) > capacity_bits:
            raise ValueError("内容超出该版本容量（内部错误）")
        push(0, min(4, capacity_bits - len(bits)))   # 终止符
        while len(bits) % 8:
            bits.append(0)

        data = []
        for i in range(0, len(bits), 8):
            byte = 0
            for b in bits[i:i + 8]:
                byte = (byte << 1) | b
            data.append(byte)
        # 填充字节：0xEC / 0x11 交替，标准规定的两个值
        pad = [0xEC, 0x11]
        i = 0
        while len(data) < data_cw:
            data.append(pad[i % 2])
            i += 1

        blocks: list[list[int]] = []
        pos = 0
        for _ in range(g1n):
            blocks.append(data[pos:pos + g1d])
            pos += g1d
        for _ in range(g2n):
            blocks.append(data[pos:pos + g2d])
            pos += g2d

        ec_blocks = [_rs_ec(b, ec_len) for b in blocks]

        out: list[int] = []
        for i in range(max(len(b) for b in blocks)):
            for b in blocks:
                if i < len(b):
                    out.append(b[i])
        for i in range(ec_len):
            for b in ec_blocks:
                out.append(b[i])
        return out

    # ------------------------------------------------------------------
    # 矩阵布局
    # ------------------------------------------------------------------

    def _set(self, r: int, c: int, dark: bool, reserved: bool = True):
        if 0 <= r < self.size and 0 <= c < self.size:
            self.modules[r][c] = dark
            if reserved:
                self._reserved[r][c] = True

    def _draw_function_patterns(self):
        # 定位图形（三个角）
        for (r0, c0) in ((0, 0), (0, self.size - 7), (self.size - 7, 0)):
            for r in range(-1, 8):
                for c in range(-1, 8):
                    rr, cc = r0 + r, c0 + c
                    if not (0 <= rr < self.size and 0 <= cc < self.size):
                        continue
                    inside = 0 <= r <= 6 and 0 <= c <= 6
                    edge = r in (0, 6) or c in (0, 6)
                    core = 2 <= r <= 4 and 2 <= c <= 4
                    self._set(rr, cc, inside and (edge or core))

        # 定时图形（第 6 行与第 6 列）
        for i in range(self.size):
            if not self._reserved[6][i]:
                self._set(6, i, i % 2 == 0)
            if not self._reserved[i][6]:
                self._set(i, 6, i % 2 == 0)

        # 校正图形
        # 注意：跳过的条件是「与定位图形重叠」，不是「已被占位」。
        # 校正图形会与定时图形相交（例如 v7 的中心 (6,22) 就在第 6 行上），
        # 标准要求校正图形覆盖定时图形；按 reserved 位来跳会把这些图案全漏掉，
        # 扫码器找不到定位图就整个解不出来。
        pos = _ALIGN[self.version]
        for r0 in pos:
            for c0 in pos:
                if self._overlaps_finder(r0, c0):
                    continue
                for dr in range(-2, 3):
                    for dc in range(-2, 3):
                        dark = max(abs(dr), abs(dc)) != 1
                        self._set(r0 + dr, c0 + dc, dark)

        # 预留格式信息与暗模块
        for i in range(9):
            for (r, c) in ((8, i), (i, 8)):
                if 0 <= r < self.size and 0 <= c < self.size:
                    self._reserved[r][c] = True
        for i in range(8):
            self._reserved[8][self.size - 1 - i] = True
            self._reserved[self.size - 1 - i][8] = True
        self._reserved[self.size - 8][8] = True

        if self.version >= 7:
            for i in range(6):
                for j in range(3):
                    self._reserved[i][self.size - 11 + j] = True
                    self._reserved[self.size - 11 + j][i] = True

    def _overlaps_finder(self, r: int, c: int) -> bool:
        """校正图形的中心是否落在三个定位图形（含分隔符）的区域里。"""
        size = self.size
        return ((r <= 7 and c <= 7) or
                (r <= 7 and c >= size - 8) or
                (r >= size - 8 and c <= 7))

    def _place_data(self, codewords: list[int]):
        bits: list[int] = []
        for cw in codewords:
            for i in range(7, -1, -1):
                bits.append((cw >> i) & 1)

        idx = 0
        col = self.size - 1
        upward = True
        while col > 0:
            if col == 6:      # 第 6 列是定时图形，整列跳过
                col -= 1
            rows = range(self.size - 1, -1, -1) if upward else range(self.size)
            for row in rows:
                for c in (col, col - 1):
                    if self._reserved[row][c]:
                        continue
                    bit = bits[idx] if idx < len(bits) else 0
                    self.modules[row][c] = bool(bit)
                    idx += 1
            upward = not upward
            col -= 2

    # ------------------------------------------------------------------
    # 掩码
    # ------------------------------------------------------------------

    @staticmethod
    def _mask_fn(mask: int, r: int, c: int) -> bool:
        if mask == 0:
            return (r + c) % 2 == 0
        if mask == 1:
            return r % 2 == 0
        if mask == 2:
            return c % 3 == 0
        if mask == 3:
            return (r + c) % 3 == 0
        if mask == 4:
            return (r // 2 + c // 3) % 2 == 0
        if mask == 5:
            return (r * c) % 2 + (r * c) % 3 == 0
        if mask == 6:
            return ((r * c) % 2 + (r * c) % 3) % 2 == 0
        return ((r + c) % 2 + (r * c) % 3) % 2 == 0

    def _apply_mask(self, mask: int):
        for r in range(self.size):
            for c in range(self.size):
                if self._reserved[r][c]:
                    continue
                if self._mask_fn(mask, r, c):
                    self.modules[r][c] = not self.modules[r][c]

    def _penalty(self) -> int:
        score = 0
        n = self.size
        # 规则 1：同色连续 5 个以上
        for line in list(self.modules) + [list(col) for col in zip(*self.modules)]:
            run = 1
            for i in range(1, n):
                if line[i] == line[i - 1]:
                    run += 1
                else:
                    if run >= 5:
                        score += 3 + (run - 5)
                    run = 1
            if run >= 5:
                score += 3 + (run - 5)
        # 规则 2：2×2 同色块
        for r in range(n - 1):
            for c in range(n - 1):
                v = self.modules[r][c]
                if v == self.modules[r][c + 1] == self.modules[r + 1][c] == self.modules[r + 1][c + 1]:
                    score += 3
        # 规则 3：1:1:3:1:1 且一侧有 4 个空白
        pattern = [True, False, True, True, True, False, True]
        for r in range(n):
            for c in range(n - 6):
                seq = [self.modules[r][c + i] for i in range(7)]
                if seq == pattern:
                    before = all(not self.modules[r][c - i] for i in range(1, 5)) if c >= 4 else False
                    after = all(not self.modules[r][c + 7 + i] for i in range(4)) if c + 11 <= n else False
                    if before or after:
                        score += 40
        for c in range(n):
            for r in range(n - 6):
                seq = [self.modules[r + i][c] for i in range(7)]
                if seq == pattern:
                    before = all(not self.modules[r - i][c] for i in range(1, 5)) if r >= 4 else False
                    after = all(not self.modules[r + 7 + i][c] for i in range(4)) if r + 11 <= n else False
                    if before or after:
                        score += 40
        # 规则 4：暗模块比例
        dark = sum(1 for row in self.modules for v in row if v)
        ratio = dark * 100 // (n * n)
        score += (abs(ratio - 50) // 5) * 10
        return score

    def _choose_mask(self) -> int:
        best, best_score = 0, None
        for mask in range(8):
            self._apply_mask(mask)
            self._draw_format(mask)
            s = self._penalty()
            self._apply_mask(mask)          # 异或两次还原
            if best_score is None or s < best_score:
                best, best_score = mask, s
        return best

    def _draw_format(self, mask: int):
        bits = _format_bits(self.ec_level, mask)
        seq = [(bits >> i) & 1 for i in range(14, -1, -1)]

        coords_a = [(8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8),
                    (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8)]
        for (r, c), bit in zip(coords_a, seq):
            self._set(r, c, bool(bit))

        coords_b = [(self.size - 1 - i, 8) for i in range(7)] + \
                   [(8, self.size - 8 + i) for i in range(8)]
        for (r, c), bit in zip(coords_b, seq):
            self._set(r, c, bool(bit))

        self._set(self.size - 8, 8, True)   # 固定暗模块

    def _draw_version(self):
        bits = _version_bits(self.version)
        # 位序：位置 i 放 bit i（从最低位起），不是从最高位。
        # 倒过来写的话自己解自己照样对（自洽），但标准扫码器对不上整块版本信息，直接不认。
        for i in range(18):
            bit = bool((bits >> i) & 1)
            r = i // 3
            c = i % 3
            self._set(r, self.size - 11 + c, bit)
            self._set(self.size - 11 + c, r, bit)

    # ------------------------------------------------------------------
    # 输出
    # ------------------------------------------------------------------

    def svg(self, scale: int = 8, border: int = 4, dark: str = "#111",
            light: str = "#fff") -> str:
        dim = (self.size + border * 2) * scale
        parts = [
            f'<svg xmlns="http://www.w3.org/2000/svg" width="{dim}" height="{dim}" '
            f'viewBox="0 0 {dim} {dim}" shape-rendering="crispEdges" role="img" '
            f'aria-label="配对二维码">',
            f'<rect width="{dim}" height="{dim}" fill="{light}"/>',
        ]
        run_parts = []
        for r in range(self.size):
            c = 0
            while c < self.size:
                if not self.modules[r][c]:
                    c += 1
                    continue
                start = c
                while c < self.size and self.modules[r][c]:
                    c += 1
                x = (start + border) * scale
                y = (r + border) * scale
                run_parts.append(
                    f'<rect x="{x}" y="{y}" width="{(c - start) * scale}" height="{scale}"/>')
        parts.append(f'<g fill="{dark}">' + "".join(run_parts) + "</g>")
        parts.append("</svg>")
        return "".join(parts)


_EC_M_BY_LEVEL = {"M": _EC_M}
