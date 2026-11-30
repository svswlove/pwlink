#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：U 盘救援密钥的 X25519 密封盒原语——生成密钥对、用公钥封装主钥匙、用私钥解封、
      解析 / 生成 .key 文件文本。桌面端与安卓端必须逐字节一致，因此这里是唯一口径。
设计初心：对称包裹（用 .key 里的随机数当 AES 钥匙锁主钥匙）换主密码时必须插 U 盘重包，
          做不到「不插 U 盘改密且密钥文件仍有效」。改成公钥密封后，库里只放公钥，
          换钥匙时用公钥重封即可，私钥永远只在 U 盘里。
          参数按 HPKE / ECIES 惯例绑定双方公钥，并把明文头里的 salt/check 绑进 AAD，
          防止密封盒被跨库、跨世代整体搬运重放。
数据源与口径：容器头 kf_entries 每项 {"pub","wrap","created_at"}；加密区 meta 另存 label。
              密封盒定长 92 字节 = eph_pub(32) || nonce(12) || ct+tag(48)。
上下游调用关系：被 app.py（生成/解锁/移除）与 vault_db.py（换钥匙时重封）调用；
                与 android/.../core/crypto/KeyfileCrypto.kt 共用同一批测试向量。
"""
import base64
import json
import os
import re

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

KEYFILE_V2_PREFIX = "pwlink-kf-v2:"
_KDF_SALT = b"PWLink-kf-v2"
_KDF_INFO_PREFIX = b"wrap|"
_AAD_PREFIX = b"PWLink-kf-v2|"
BOX_LEN = 92
KF_MAX = 5
_KF_HEADER_FIELDS = ("pub", "wrap", "created_at")
_KF_LABEL_MAX = 40
_ZERO32 = b"\x00" * 32
_B64_RE = re.compile(r"^[A-Za-z0-9+/]+={0,2}$")


class KeyfileError(ValueError):
    """密钥文件或密封盒不合法；code 供上层映射成具体提示。"""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def _check_32(raw: bytes, what: str) -> bytes:
    if not isinstance(raw, (bytes, bytearray)) or len(raw) != 32:
        raise KeyfileError("bad_length", f"{what}必须是 32 字节")
    return bytes(raw)


def generate_keypair() -> tuple[bytes, bytes]:
    """生成 (私钥 32B, 公钥 32B)。私钥只写进 .key 文件，绝不进库。"""
    priv = X25519PrivateKey.generate()
    priv_raw = priv.private_bytes_raw()
    return priv_raw, pub_from_priv(priv_raw)


def pub_from_priv(priv_raw: bytes) -> bytes:
    """从私钥算公钥（32B）。解锁时用它算出 derived_pub，在 kf_entries 里精确匹配。"""
    return X25519PrivateKey.from_private_bytes(_check_32(priv_raw, "私钥")).public_key().public_bytes_raw()


def _shared_secret(priv_raw: bytes, pub_raw: bytes) -> bytes:
    """ECDH；按 RFC 7748 拒绝全零共享密钥（对端传了低阶点）。"""
    priv_raw = _check_32(priv_raw, "私钥")
    pub_raw = _check_32(pub_raw, "公钥")
    try:
        shared = X25519PrivateKey.from_private_bytes(priv_raw).exchange(
            X25519PublicKey.from_public_bytes(pub_raw)
        )
    except ValueError as exc:
        # cryptography 对低阶点直接抬 ValueError，统一转成我们的错误码
        raise KeyfileError("low_order_point", "公钥不合法（低阶点）") from exc
    if shared == _ZERO32:
        raise KeyfileError("low_order_point", "公钥不合法（低阶点）")
    return shared


def _derive_key(shared: bytes, eph_pub: bytes, pub_raw: bytes) -> bytes:
    return HKDF(
        algorithm=hashes.SHA256(),
        length=32,
        salt=_KDF_SALT,
        info=_KDF_INFO_PREFIX + eph_pub + pub_raw,
    ).derive(shared)


def build_aad(salt: str, check: str, eph_pub: bytes, pub_raw: bytes) -> bytes:
    """AAD 绑定明文头里的 salt 与 check，外加双方公钥：跨库或跨世代搬运密封盒会解不开。"""
    return (_AAD_PREFIX + str(salt or "").encode("utf-8") + b"|"
            + str(check or "").encode("utf-8") + b"|" + eph_pub + pub_raw)


def seal_master_key(master_key: bytes, pub_raw: bytes, salt: str, check: str,
                    eph_priv: bytes | None = None, nonce: bytes | None = None) -> bytes:
    """用公钥把 32 字节主钥匙封成 92 字节密封盒。eph_priv / nonce 仅供测试向量注入。"""
    mk = _check_32(master_key, "主钥匙")
    pub_raw = _check_32(pub_raw, "公钥")
    if eph_priv is None:
        eph_priv = X25519PrivateKey.generate().private_bytes_raw()
    eph_priv = _check_32(eph_priv, "临时私钥")
    eph_pub = pub_from_priv(eph_priv)
    if nonce is None:
        nonce = os.urandom(12)
    if len(nonce) != 12:
        raise KeyfileError("bad_length", "nonce 必须是 12 字节")
    shared = _shared_secret(eph_priv, pub_raw)
    key = _derive_key(shared, eph_pub, pub_raw)
    aad = build_aad(salt, check, eph_pub, pub_raw)
    ct = AESGCM(key).encrypt(nonce, mk, aad)
    return eph_pub + nonce + ct


def unseal_master_key(box: bytes, priv_raw: bytes, salt: str, check: str) -> bytes:
    """用私钥解封，返回 32 字节主钥匙；任何不合法都抛 KeyfileError。"""
    if not isinstance(box, (bytes, bytearray)) or len(box) != BOX_LEN:
        raise KeyfileError("bad_box", "密封盒长度不对")
    box = bytes(box)
    eph_pub, nonce, ct = box[:32], box[32:44], box[44:]
    pub_raw = pub_from_priv(priv_raw)
    shared = _shared_secret(priv_raw, eph_pub)
    key = _derive_key(shared, eph_pub, pub_raw)
    aad = build_aad(salt, check, eph_pub, pub_raw)
    try:
        return AESGCM(key).decrypt(nonce, ct, aad)
    except Exception as exc:
        raise KeyfileError("seal_mismatch", "密封盒解不开（密钥不对或库已被改动）") from exc


def format_keyfile_v2(priv_raw: bytes) -> str:
    """生成 .key 文件文本：固定前缀 + 标准 Base64（无换行）。"""
    return KEYFILE_V2_PREFIX + base64.b64encode(_check_32(priv_raw, "私钥")).decode("ascii")


def parse_keyfile(text: str) -> tuple[str, bytes]:
    """解析 .key 文本，返回 (版本, 32 字节原始密钥)。

    兼容两种：
    - "pwlink-kf-v2:" 前缀 → v2，后段是 X25519 私钥；
    - 无前缀的裸 Base64 → v1，是对称随机钥匙。
    """
    raw = str(text or "").lstrip("\ufeff").strip()
    if not raw:
        raise KeyfileError("empty", "密钥文件是空的")
    version = "v1"
    body = raw
    if raw.startswith(KEYFILE_V2_PREFIX):
        version = "v2"
        body = raw[len(KEYFILE_V2_PREFIX):].strip()
    body = "".join(body.split())
    if not body or not _B64_RE.match(body):
        raise KeyfileError("bad_format", "密钥文件不是合法的 Base64")
    try:
        decoded = base64.b64decode(body, validate=True)
    except Exception as exc:
        raise KeyfileError("bad_format", "密钥文件不是合法的 Base64") from exc
    if len(decoded) != 32:
        raise KeyfileError("bad_length", "密钥文件长度不对（应为 32 字节）")
    return version, decoded


# ---------------------------------------------------------------- kf_entries 清单
# 加密区存完整条目（含 label）；容器明文头只投影 pub / wrap / created_at。
# label 是「U 盘藏在哪」这类物理运维情报，锁定态不该看得见。
def _b64_len_ok(text: str, want: int) -> bool:
    try:
        return len(base64.b64decode(str(text), validate=True)) == want
    except Exception:
        return False


def _normalize_entry(item) -> dict | None:
    """校验并归一化一条登记记录；只对「认不出公钥」的记录弃牌。

    公钥必须是合法 32 字节：没有公钥，这条记录就彻底没用。
    但 wrap 允许缺失或损坏：加密区里 pub 与 label 还在，自愈时能用当前主钥匙重封救回来。
    若这里因 wrap 坏了就把整条丢掉，下次自愈写回时就会把这把 U 盘静默作废——
    那是「本来能救却被我们亲手删了」，比报错严重得多。
    """
    if not isinstance(item, dict):
        return None
    pub = str(item.get("pub") or "").strip()
    if not _b64_len_ok(pub, 32):
        return None
    wrap = str(item.get("wrap") or "").strip()
    created = str(item.get("created_at") or "").strip()
    if not created.isdigit():
        created = "0"
    label = str(item.get("label") or "").strip()[:_KF_LABEL_MAX]
    return {"pub": pub, "wrap": wrap, "created_at": created, "label": label}


def has_valid_wrap(entry: dict) -> bool:
    """密封盒是否还是完整的 92 字节；不完整的条目不能进明文头，但也不会被丢掉。"""
    return _b64_len_ok(str((entry or {}).get("wrap") or ""), BOX_LEN)


def parse_kf_entries(raw) -> list[dict]:
    """解析 kf_entries（JSON 数组字符串或已是 list），非法条目静默剔除。"""
    if isinstance(raw, list):
        items = raw
    else:
        text = str(raw or "").strip()
        if not text:
            return []
        try:
            items = json.loads(text)
        except Exception:
            return []
        if not isinstance(items, list):
            return []
    out: list[dict] = []
    seen: set[str] = set()
    for item in items:
        entry = _normalize_entry(item)
        if entry is None or entry["pub"] in seen:
            continue
        seen.add(entry["pub"])
        out.append(entry)
    return out


def serialize_kf_entries(entries) -> str:
    """序列化成稳定字符串：键序固定、无多余空白，方便两端逐字比对。"""
    clean = parse_kf_entries(entries)
    return json.dumps(clean, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def project_kf_entries(entries) -> str:
    """只保留 pub / wrap / created_at 的投影，供容器明文头使用。

    密封盒不完整的条目进不了明文头（写出去也解不开），但它们在加密区里继续留存，
    等自愈时重封后再出现。全部无效则返回空串，让调用方把整个键去掉。
    """
    items = [e for e in parse_kf_entries(entries) if has_valid_wrap(e)]
    slim = [{k: e[k] for k in _KF_HEADER_FIELDS} for e in items]
    return json.dumps(slim, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def find_kf_entry(entries, priv_raw: bytes) -> dict | None:
    """用私钥算出公钥后精确匹配；不做盲试。"""
    pub = base64.b64encode(pub_from_priv(priv_raw)).decode("ascii")
    for entry in parse_kf_entries(entries):
        if entry["pub"] == pub:
            return entry
    return None
