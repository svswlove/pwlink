#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：把 M4 协议里「两端必须逐字节算得一样」的那几段，导成一份固定测试向量给安卓端用。
设计初心：跨语言实现最容易扯的皮不是算法，而是「字符串怎么转义、空值算空串还是 null、
          元组怎么排序」。这些差异不会报错，只会让两端的摘要永远对不上，而且极难查。
          所以向量里直接给出「规范化 JSON 原文 + 期望摘要」，安卓端先比原文再比哈希，
          错了立刻知道错在编码还是错在哈希。
数据源与口径：直接调用 sync_protocol / sync_merge / security 的实现，不另写一份公式；
              生成结果写进 android/app/src/test/resources/golden_vectors.json。
上下游调用关系：本工具只在协议变更时手动重跑；被 tests/test_sync_m4.py 校验「向量仍与实现一致」。
用法：
    python tools/export_golden_vectors.py
"""
import json
import os
import sys

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)

import security  # noqa: E402
import sync_merge  # noqa: E402
import sync_protocol as proto  # noqa: E402
from sync_merge import Account, Category, HistoryEntry, Identity, Link, View  # noqa: E402

OUT_PATH = os.path.join(_REPO_DIR, "android", "app", "src", "test", "resources",
                        "golden_vectors.json")


def _hex(b: bytes) -> str:
    return b.hex()


def _b64(b: bytes) -> str:
    import base64
    return base64.b64encode(b).decode("ascii")


def _sample_view() -> View:
    """一份带中文、带空字段、带密文指纹的示例库：把边界情况一次覆盖掉。"""
    view = View("golden", vault_id="0011223344556677", key_epoch="2",
                key_id="8899aabbccddeeff", vault_rev=7)
    view.accounts["a1b2c3d4e5f60718"] = Account(
        uid="a1b2c3d4e5f60718", platform="微信", username="wx-user",
        url="https://weixin.qq.com/", category="社交", note="备注里有\"引号\"与\\反斜杠",
        pinned="1", password_enc="", totp_enc="", custom_fields_enc="",
        password_fp=sync_merge._fp("p@ss-中文"), totp_fp="", custom_fields_fp="",
        created_at="2026-11-01T10:00:00", updated_at="2026-11-02T11:00:00",
    )
    view.accounts["ff00ff00ff00ff00"] = Account(
        uid="ff00ff00ff00ff00", platform="GitHub", username="alice",
        url="", category="", note="", pinned="0",
        password_fp=sync_merge._fp("gh-secret"), totp_fp=sync_merge._fp("JBSWY3DPEHPK3PXP"),
        custom_fields_fp=sync_merge._fp('[{"label":"安全问题","value":"答案","secret":false}]'),
        created_at="", updated_at="",
    )
    view.identities["1111222233334444"] = Identity(
        uid="1111222233334444", kind="email", value="alice@example.com",
        label="主邮箱", ownership="self", owner_note="", note="",
        created_at="2026-11-01T10:00:00", updated_at="",
    )
    view.links[("a1b2c3d4e5f60718", "1111222233334444")] = Link(
        uid="5555666677778888", account_uid="a1b2c3d4e5f60718",
        identity_uid="1111222233334444", relation="bound")
    view.categories["9999aaaabbbbcccc"] = Category(
        uid="9999aaaabbbbcccc", name="社交", sort_order="3")
    view.history["ddddeeeeffff0000"] = HistoryEntry(
        uid="ddddeeeeffff0000", account_uid="a1b2c3d4e5f60718",
        password_enc="", password_fp=sync_merge._fp("old-pass-2026"), changed_at="2026-10-30T09:00:00")
    return view


def _canonical_payload(view: View) -> dict:
    return {
        "accounts": sorted((a.uid, *a.content()) for a in view.accounts.values()),
        "identities": sorted((i.uid, *i.content()) for i in view.identities.values()),
        "links": sorted((l.uid, *l.content()) for l in view.links.values()),
        "categories": sorted((c.uid, *c.content()) for c in view.categories.values()),
        "history": sorted((h.uid, *h.content()) for h in view.history.values()),
    }


def _canonical_json(view: View) -> str:
    return json.dumps(_canonical_payload(view), ensure_ascii=False, separators=(",", ":"))


def build_vectors() -> dict:
    pc_cert = bytes.fromhex("3082013a3081e1a00302010202")
    phone_cert = bytes.fromhex("3082012b3081d2a00302010202")
    token = "pair-token-golden-001"

    sas_vectors = []
    for i, (pc, ph, tok) in enumerate([
        (pc_cert, phone_cert, token),
        (phone_cert, pc_cert, token),
        (pc_cert, phone_cert, "另一个配对码-带中文"),
    ]):
        sas_vectors.append({
            "label": f"sas-{i}",
            "pc_cert_der_hex": _hex(pc),
            "phone_cert_der_hex": _hex(ph),
            "pair_token": tok,
            "expected": proto.compute_sas(pc, ph, tok),
        })

    pair_key_vectors = []
    for i, (ph_e, sv_e, tok) in enumerate([
        (bytes(range(32)), bytes(range(32, 64)), token),
        (b"\x00" * 32, b"\xff" * 32, "tok-2"),
    ]):
        pair_key_vectors.append({
            "label": f"pairkey-{i}",
            "phone_entropy_hex": _hex(ph_e),
            "server_entropy_hex": _hex(sv_e),
            "pair_token": tok,
            "expected_hex": _hex(proto.derive_pair_key(ph_e, sv_e, tok)),
        })

    master_key = bytes(range(100, 132))
    pair_key = bytes(range(200, 232))
    nonce = bytes(range(50, 62))
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    wrap_key = proto.pair_key_wrap_key(master_key)
    wrapped = nonce + AESGCM(wrap_key).encrypt(nonce, pair_key, None)

    wrap_vectors = [{
        "label": "wrap-0",
        "master_key_hex": _hex(master_key),
        "pair_key_hex": _hex(pair_key),
        "nonce_hex": _hex(nonce),
        "expected_wrap_key_hex": _hex(wrap_key),
        "expected_blob_b64": _b64(wrapped),
    }]

    ctx_mac_vectors = []
    for i, vault_id in enumerate(["0011223344556677", "f0e1d2c3b4a59687"]):
        ctx = proto.session_ctx("aa" * 32, "bb" * 32, "nonce-pc-1", "nonce-phone-2")
        ctx_mac_vectors.append({
            "label": f"unlock-{i}",
            "pair_key_hex": _hex(pair_key),
            "pc_cert_sha256": "aa" * 32,
            "phone_cert_sha256": "bb" * 32,
            "nonce_pc": "nonce-pc-1",
            "nonce_phone": "nonce-phone-2",
            "vault_id": vault_id,
            "expected": proto.unlock_mac(pair_key, ctx, vault_id),
        })

    epoch_vectors = []
    for i, (epoch, key_id) in enumerate([("1", "1111222233334444"),
                                         ("2", "8899aabbccddeeff")]):
        ctx = proto.session_ctx("aa" * 32, "bb" * 32, "nonce-pc-1", "nonce-phone-2")
        epoch_vectors.append({
            "label": f"epoch-{i}",
            "master_key_hex": _hex(master_key),
            "pc_cert_sha256": "aa" * 32,
            "phone_cert_sha256": "bb" * 32,
            "nonce_pc": "nonce-pc-1",
            "nonce_phone": "nonce-phone-2",
            "vault_id": "0011223344556677",
            "key_epoch": epoch,
            "key_id": key_id,
            "expected_subkey_hex": _hex(proto.epoch_subkey(master_key)),
            "expected": proto.epoch_mac(master_key, ctx, "0011223344556677", epoch, key_id),
        })

    empty_view = View("empty", vault_id="0000000000000000")
    sample = _sample_view()
    digest_vectors = []
    for label, view in (("empty", empty_view), ("sample", sample)):
        digest_vectors.append({
            "label": f"digest-{label}",
            "view": proto.baseline_to_dict(view),
            "canonical_json": _canonical_json(view),
            "expected": sync_merge.logical_digest(view),
        })

    return {
        "version": 1,
        "generated_by": "tools/export_golden_vectors.py",
        "note": "两端必须逐字节一致；改了协议就重跑本工具，不许手改本文件",
        "sas": sas_vectors,
        "pair_key": pair_key_vectors,
        "pair_key_wrap": wrap_vectors,
        "unlock_mac": ctx_mac_vectors,
        "epoch_mac": epoch_vectors,
        "logical_digest": digest_vectors,
    }


def main(argv=None) -> int:
    vectors = build_vectors()
    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    with open(OUT_PATH, "w", encoding="utf-8", newline="\n") as f:
        json.dump(vectors, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print(f"已写入 {OUT_PATH}")
    print(f"  SAS {len(vectors['sas'])} 条 / pair_key {len(vectors['pair_key'])} 条 / "
          f"封装 {len(vectors['pair_key_wrap'])} 条 / 解锁 MAC {len(vectors['unlock_mac'])} 条 / "
          f"世代 MAC {len(vectors['epoch_mac'])} 条 / 摘要 {len(vectors['logical_digest'])} 条")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
