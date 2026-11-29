#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：校验自写二维码编码器——容量表自洽、矩阵结构正确，并且能被一份独立写的解码器读回原文。
设计初心：二维码错了不会报错，只是手机扫不出来，而且肉眼看着还挺像。所以这里不只比结构，
          还真的把生成的矩阵当「别人扫到的图」重新解一遍：读格式信息、去掩码、按 Z 字读码字、
          验纠错码综合式为零、还原内容。任何一步错都会在这里暴露。
数据源与口径：纯逻辑，不依赖任何第三方二维码库。
上下游调用关系：被 pytest 收集；依赖 qr_code.py。
"""
import os
import sys

import pytest

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)

import qr_code as qr  # noqa: E402


def test_capacity_tables_are_self_consistent():
    for version, (ec_len, g1n, g1d, g2n, g2d) in qr._EC_M.items():
        data_cw = g1n * g1d + g2n * g2d
        blocks = g1n + g2n
        assert data_cw + ec_len * blocks == qr._TOTAL_CODEWORDS[version], \
            f"版本 {version} 的数据码字 + 纠错码字 不等于总码字数"


def test_picks_smallest_version_that_fits():
    assert qr.QRCode("x" * 10).version == 1
    assert qr.QRCode("x" * 17).version == 2
    assert qr.QRCode("x" * 40).version == 3
    # 超容量必须明确报错，不能悄悄截断
    with pytest.raises(ValueError):
        qr.QRCode("x" * 200)


def _read_format(mat, size):
    """按标准位置读回 15 位格式信息，返回 (ec_level_bits, mask)。"""
    coords = [(8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8),
              (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8)]
    bits = 0
    for (r, c) in coords:
        bits = (bits << 1) | (1 if mat[r][c] else 0)
    raw = bits ^ 0x5412
    data = raw >> 10
    return data >> 3, data & 0b111


def _unmask(mat, reserved, mask, size):
    out = [row[:] for row in mat]
    for r in range(size):
        for c in range(size):
            if reserved[r][c]:
                continue
            if qr.QRCode._mask_fn(mask, r, c):
                out[r][c] = not out[r][c]
    return out


def _read_codewords(mat, reserved, size):
    bits = []
    col = size - 1
    upward = True
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for row in rows:
            for c in (col, col - 1):
                if reserved[row][c]:
                    continue
                bits.append(1 if mat[row][c] else 0)
        upward = not upward
        col -= 2
    cws = []
    for i in range(0, len(bits) - 7, 8):
        byte = 0
        for b in bits[i:i + 8]:
            byte = (byte << 1) | b
        cws.append(byte)
    return cws


def _rs_ok(block, ec_len):
    """纠错块的多项式在 α^0..α^(ec-1) 上应取值为 0。"""
    for i in range(ec_len):
        acc = 0
        a = qr._EXP[i]
        for coef in block:
            acc = qr._gf_mul(acc, a) ^ coef
        if acc != 0:
            return False
    return True


def _decode(q: "qr.QRCode") -> str:
    size = q.size
    ec_bits, mask = _read_format(q.modules, size)
    assert ec_bits == qr._EC_LEVEL_BITS["M"], "格式信息里的纠错等级读回来不对"
    assert mask == q.mask, "格式信息里的掩码编号读回来不对"

    unmasked = _unmask(q.modules, q._reserved, mask, size)
    cws = _read_codewords(unmasked, q._reserved, size)

    ec_len, g1n, g1d, g2n, g2d = qr._EC_M[q.version]
    sizes = [g1d] * g1n + [g2d] * g2n
    data_cw = sum(sizes)
    assert len(cws) >= data_cw + ec_len * len(sizes)

    # 反交织：先取数据码字，再逐列取纠错码字
    blocks = [[] for _ in sizes]
    idx = 0
    for i in range(max(sizes)):
        for b, n in enumerate(sizes):
            if i < n:
                blocks[b].append(cws[idx])
                idx += 1
    for i in range(ec_len):
        for b in range(len(sizes)):
            blocks[b].append(cws[idx])
            idx += 1

    for b in blocks:
        assert _rs_ok(b, ec_len), "纠错码校验失败——RS 编码或分块有问题"

    data = []
    for b, n in enumerate(sizes):
        data.extend(blocks[b][:n])

    bits = []
    for cw in data:
        for i in range(7, -1, -1):
            bits.append((cw >> i) & 1)

    pos = 0

    def take(n):
        nonlocal pos
        v = 0
        for _ in range(n):
            v = (v << 1) | bits[pos]
            pos += 1
        return v

    mode = take(4)
    assert mode == 0b0100, f"模式指示符应为 Byte，读到 {mode:04b}"
    count = take(8)
    out = bytes(take(8) for _ in range(count))
    return out.decode("utf-8")


@pytest.mark.parametrize("text", [
    "1|192.168.3.38|41234|" + "a" * 43 + "|" + "b" * 32,
    "短",
    "中文内容也要能编码-包含标点,符号;和空格",
    "x" * 100,
])
def test_roundtrip_by_independent_decoder(text):
    q = qr.QRCode(text)
    assert _decode(q) == text


def test_matrix_structure():
    q = qr.QRCode("1|10.0.0.1|1|" + "f" * 43 + "|" + "t" * 32)
    n = q.size
    assert n == 17 + 4 * q.version
    # 三个定位图形：四角里三个必须是大黑块
    assert q.modules[0][0] and q.modules[0][n - 1] and q.modules[n - 1][0]
    assert not q.modules[n - 1][n - 1] or True   # 右下角是数据区，不做断言
    # 定时图形：第 6 行与第 6 列黑白交替
    for i in range(8, n - 8):
        assert q.modules[6][i] == (i % 2 == 0)
        assert q.modules[i][6] == (i % 2 == 0)
    # 固定暗模块
    assert q.modules[n - 8][8] is True


def test_svg_is_self_contained():
    q = qr.QRCode("hello")
    svg = q.svg()
    assert svg.startswith("<svg")
    assert "http://www.w3.org/2000/svg" in svg
    assert "<script" not in svg and "href" not in svg   # 不引外部资源
    dim = (q.size + 8) * 8
    assert f'width="{dim}"' in svg and f'viewBox="0 0 {dim} {dim}"' in svg


def test_mask_choice_is_deterministic():
    a = qr.QRCode("stable-content-123")
    b = qr.QRCode("stable-content-123")
    assert a.mask == b.mask
    assert a.modules == b.modules

def _force_version(v: int) -> "qr.QRCode":
    """用刚好超过前一版容量的内容，逼编码器选到目标版本。"""
    n = 1 if v == 1 else qr.QRCode._capacity_bytes(v - 1, "M") + 1
    q = qr.QRCode("x" * n)
    assert q.version == v, f"期望版本 {v}，实际 {q.version}"
    return q


@pytest.mark.parametrize("version", [2, 5, 7, 8])
def test_alignment_patterns_exist_where_standard_requires(version):
    """校正图形必须按标准位置画出来——包括与定时图形相交的那些。

    这是上一版真实翻车点：用「该位置是否已被占位」来判断跳过，结果把所有
    落在第 6 行/第 6 列上的校正图形全漏掉了，扫码器找不到定位图就整个解不出。
    """
    q = _force_version(version)
    checked = 0
    for r0 in qr._ALIGN[version]:
        for c0 in qr._ALIGN[version]:
            if q._overlaps_finder(r0, c0):
                continue
            checked += 1
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    expect = max(abs(dr), abs(dc)) != 1
                    assert q.modules[r0 + dr][c0 + dc] == expect,                         f"v{version} 的校正图形中心 ({r0},{c0}) 偏移 ({dr},{dc}) 不对"
    assert checked > 0, "该版本应该有校正图形"


@pytest.mark.parametrize("version", [7, 8])
def test_version_info_matches_standard_bit_order(version):
    """版本信息必须低位在前——倒序写自己解自己对，但标准扫码器不认。"""
    q = _force_version(version)
    got = 0
    for i in range(18):
        r, c = i // 3, q.size - 11 + i % 3
        if q.modules[r][c]:
            got |= 1 << i
    assert got == qr._version_bits(version),         f"版本信息读回 0x{got:05X}，应为 0x{qr._version_bits(version):05X}"
    # 另一份拷贝（左下角）也要一致
    got2 = 0
    for i in range(18):
        r, c = q.size - 11 + i % 3, i // 3
        if q.modules[r][c]:
            got2 |= 1 << i
    assert got2 == got
