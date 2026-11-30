#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：X25519 救援密钥密封盒的跨语言黄金向量与边界测试。
设计初心：密封盒要由 Python 与 Kotlin 各自实现，任何一处字节差异都会让「U 盘密钥解不开库」
          这种最要命的场景悄悄发生。所以这里把中间值（公钥、共享密钥、HKDF 密钥、AAD、
          92 字节盒、Base64 文本）全部逐项钉死，供两端同时对照。
数据源与口径：tests/vectors/keyfile_v2_golden.json；其中收件人与临时密钥对复用
              RFC 7748 Section 6.1 的 Alice/Bob，共享密钥与标准一致，可独立复核。
上下游调用关系：被 pytest 收集；安卓端 KeyfileCryptoTest 读同一份 JSON。
"""
import base64
import json
import os
import sys

import pytest

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)

import keyfile_crypto as kc  # noqa: E402

_VEC_PATH = os.path.join(_REPO_DIR, "tests", "vectors", "keyfile_v2_golden.json")
with open(_VEC_PATH, encoding="utf-8") as _f:
    V = json.load(_f)

H = bytes.fromhex


# ---------------------------------------------------------------- V1 黄金向量
def test_golden_public_key_derivation():
    assert kc.pub_from_priv(H(V["recipient_priv"])).hex() == V["recipient_pub"]
    assert kc.pub_from_priv(H(V["eph_priv"])).hex() == V["eph_pub"]


def test_golden_shared_secret_matches_rfc7748():
    shared = kc._shared_secret(H(V["eph_priv"]), H(V["recipient_pub"]))
    assert shared.hex() == V["shared"]


def test_golden_hkdf_and_aad():
    shared = H(V["shared"])
    key = kc._derive_key(shared, H(V["eph_pub"]), H(V["recipient_pub"]))
    assert key.hex() == V["hkdf_key"]
    aad = kc.build_aad(V["salt"], V["check"], H(V["eph_pub"]), H(V["recipient_pub"]))
    assert aad.hex() == V["aad"]


def test_golden_box_bytes_and_text():
    box = kc.seal_master_key(H(V["master_key"]), H(V["recipient_pub"]),
                             V["salt"], V["check"],
                             eph_priv=H(V["eph_priv"]), nonce=H(V["nonce"]))
    assert box.hex() == V["box"]
    assert len(box) == kc.BOX_LEN == 92
    assert base64.b64encode(box).decode() == V["box_b64"]
    assert kc.format_keyfile_v2(H(V["recipient_priv"])) == V["keyfile_v2"]


def test_golden_unseal_roundtrip():
    mk = kc.unseal_master_key(H(V["box"]), H(V["recipient_priv"]), V["salt"], V["check"])
    assert mk.hex() == V["master_key"]


# ---------------------------------------------------------------- V3 往返
def test_seal_unseal_random_roundtrip():
    priv, pub = kc.generate_keypair()
    mk = os.urandom(32)
    box = kc.seal_master_key(mk, pub, "saltA", "checkA")
    assert len(box) == 92
    assert kc.unseal_master_key(box, priv, "saltA", "checkA") == mk


# ---------------------------------------------------------------- V4 负向
def test_rejects_low_order_public_key():
    _, pub = kc.generate_keypair()
    with pytest.raises(kc.KeyfileError) as exc:
        kc.seal_master_key(os.urandom(32), b"\x00" * 32, "s", "c")
    assert exc.value.code == "low_order_point"
    assert pub  # 正常公钥不受影响


@pytest.mark.parametrize("offset", [0, 32, 44, 91])
def test_tampered_box_is_rejected(offset):
    """分别翻转 eph_pub / nonce / 密文 / tag 的一个 bit，都必须解不开。"""
    box = bytearray(H(V["box"]))
    box[offset] ^= 0x01
    with pytest.raises(kc.KeyfileError):
        kc.unseal_master_key(bytes(box), H(V["recipient_priv"]), V["salt"], V["check"])


def test_changed_salt_or_check_is_rejected():
    for salt, check in (("other-salt", V["check"]), (V["salt"], "other-check")):
        with pytest.raises(kc.KeyfileError):
            kc.unseal_master_key(H(V["box"]), H(V["recipient_priv"]), salt, check)


def test_wrong_private_key_is_rejected():
    other_priv, _ = kc.generate_keypair()
    with pytest.raises(kc.KeyfileError):
        kc.unseal_master_key(H(V["box"]), other_priv, V["salt"], V["check"])


@pytest.mark.parametrize("bad", [H(V["box"])[:91], H(V["box"]) + b"\x00", b"", b"\x00" * 12])
def test_bad_box_length_is_rejected(bad):
    with pytest.raises(kc.KeyfileError) as exc:
        kc.unseal_master_key(bad, H(V["recipient_priv"]), V["salt"], V["check"])
    assert exc.value.code == "bad_box"


# ---------------------------------------------------------------- V5 .key 解析
def test_parse_v2_with_bom_and_crlf():
    text = "\ufeff" + V["keyfile_v2"][:20] + "\r\n" + V["keyfile_v2"][20:] + "\r\n"
    version, raw = kc.parse_keyfile(text)
    assert version == "v2"
    assert raw.hex() == V["recipient_priv"]


def test_parse_v1_bare_base64():
    text = base64.b64encode(H(V["master_key"])).decode()
    version, raw = kc.parse_keyfile(text)
    assert version == "v1"
    assert raw == H(V["master_key"])


@pytest.mark.parametrize("bad", [
    "",
    "pwlink-kf-v2:",
    "pwlink-kf-v3:" + "A" * 44,
    "not base64 !!",
    base64.b64encode(b"\x00" * 31).decode(),
    base64.b64encode(b"\x00" * 33).decode(),
])
def test_parse_rejects_bad_keyfiles(bad):
    with pytest.raises(kc.KeyfileError):
        kc.parse_keyfile(bad)


def test_android_vector_copy_is_identical():
    """安卓测试资源里的向量必须与仓库这份逐字节相同。

    两份手拷的文件早晚会分叉：改了一边忘了另一边，两端就拿着不同的“真相”互相指责。
    这里用 SHA-256 钉死，改任何一边都会立刻变红。
    """
    import hashlib

    android_copy = os.path.join(
        _REPO_DIR, "android", "app", "src", "test", "resources", "keyfile_v2_golden.json"
    )
    if not os.path.exists(android_copy):
        pytest.skip("安卓测试资源尚未就位")
    with open(_VEC_PATH, "rb") as f:
        left = hashlib.sha256(f.read()).hexdigest()
    with open(android_copy, "rb") as f:
        right = hashlib.sha256(f.read()).hexdigest()
    assert left == right, "安卓端向量副本与 tests/vectors 不一致"
