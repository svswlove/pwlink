#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 电脑↔安卓双端同步的协议原语与会话路由（纯逻辑层）。
      负责配对码（SAS）、共享配对密钥派生、解锁证明 MAC、会话上下文、
      状态头构造、四条路由分支判定、世代推进规则，以及「逻辑快照 ↔ 视图」的转换。
设计初心：把一切能纯函数化的判定从 HTTPS 服务端里剥出来，让协议规则可以脱离网络单测；
          尤其是世代判定与快照重加密这两处，出错不会报错、只会静默算错，必须可独立验证。
数据源与口径：不打开套接字、不读写磁盘、不依赖墙钟；唯一的外部输入是调用方传进来的
              视图、状态头与密钥字节。密文一律以调用方主密钥重新加密，明文只驻留内存。
上下游调用关系：被 sync_server.py（路由与鉴权）与 sync_client_sim.py（模拟手机）共用；
                依赖 sync_merge.py 的视图结构与 security.py 的加解密与指纹口径。
"""
from __future__ import annotations

import hashlib
import hmac
import json
import secrets

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

import security
import sync_merge
from sync_merge import (
    Account,
    Category,
    HistoryEntry,
    Identity,
    Link,
    View,
    _fp,
)

PROTOCOL_VERSION = 1

# HKDF 用途标签：换用途就必须换标签，避免同一把材料派生出可互相替代的密钥
_INFO_PAIR = b"pwgraph-pair-v1"
_INFO_SAS = b"pwgraph-sas-v1"
_INFO_EPOCH = b"pwgraph-sync-auth-v1"
_INFO_PAIRKEY_WRAP = b"pwgraph-pairkey-wrap-v1"
_INFO_BASE_WRAP = b"pwgraph-base-wrap-v1"

_UNLOCK_LABEL = b"unlock-v1"
_EPOCH_LABEL = b"epoch-v1"

# 路由分支：字符串常量同时是 HTTP 响应里的 route 字段，前端与模拟客户端都按它分支
ROUTE_INIT_FROM_PC = "init_from_pc"
ROUTE_CROSS_VAULT = "cross_vault_decision_required"
ROUTE_COMMIT_PENDING = "commit_pending"
ROUTE_RESEND_STAGED = "resend_staged"
ROUTE_KEY_GENERATION = "key_generation_decision_required"
ROUTE_IN_SYNC = "in_sync"
ROUTE_MERGE = "merge"
ROUTE_NO_BASE = "merge_no_base"

# 用户三选一（跨库初始化）
CROSS_VAULT_PC_WINS = "pc"
CROSS_VAULT_PHONE_WINS = "phone"
CROSS_VAULT_MERGE = "merge"

# 世代裁决：保留哪一端的主密码
KEY_GEN_KEEP_PC = "pc"
KEY_GEN_KEEP_PHONE = "phone"


class ProtocolError(RuntimeError):
    """协议层拒绝：调用方应把它翻译成对应的 HTTP 状态码。"""

    def __init__(self, message: str, code: str = "protocol_error"):
        super().__init__(message)
        self.code = code


# ---------------------------------------------------------------------------
# 派生
# ---------------------------------------------------------------------------

def _hkdf(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=length, salt=salt, info=info).derive(ikm)


def cert_der_sha256(cert_der: bytes) -> str:
    """证书指纹：全链路用它代替主机名校验做锚点固定。"""
    return hashlib.sha256(cert_der).hexdigest()


def compute_sas(pc_cert_der: bytes, phone_cert_der: bytes, pair_token: str) -> str:
    """6 位人工核对码：两端各自算，屏幕上的数字对上才算配对成功。

    取 HKDF 前 4 字节对 100 万取模。不给两端任何「谁先算」的差异，材料顺序固定。
    """
    ikm = pc_cert_der + phone_cert_der + (pair_token or "").encode("utf-8")
    okm = _hkdf(ikm, salt=b"pwgraph-sas", info=_INFO_SAS, length=8)
    return f"{int.from_bytes(okm[:4], 'big') % 1000000:06d}"


def derive_pair_key(phone_entropy: bytes, server_entropy: bytes, pair_token: str) -> bytes:
    """共享配对密钥：两端各出一半熵，谁也单方面决定它。"""
    if not phone_entropy or not server_entropy:
        raise ProtocolError("配对熵不能为空", "bad_entropy")
    ikm = bytes(phone_entropy) + bytes(server_entropy)
    return _hkdf(ikm, salt=(pair_token or "").encode("utf-8"), info=_INFO_PAIR)


def session_ctx(pc_cert_sha: str, phone_cert_sha: str,
                nonce_pc: str, nonce_phone: str) -> bytes:
    """会话上下文：把这一条连接上双方的身份与随机数绑在一起，防重放。"""
    parts = [pc_cert_sha, phone_cert_sha, nonce_pc, nonce_phone]
    if any(not p for p in parts):
        raise ProtocolError("会话上下文缺少必要成分", "bad_ctx")
    return "|".join(parts).encode("utf-8")


def unlock_mac(pair_key: bytes, ctx: bytes, vault_id: str) -> str:
    """必验层：手里有解封态的配对密钥 + 能读出当前库的 vault_id。

    锁库端两样都拿不到，所以这一步天然拦住了「锁着库也想同步」。
    """
    msg = _UNLOCK_LABEL + b"|" + ctx + b"|" + (vault_id or "").encode("utf-8")
    return hmac.new(pair_key, msg, hashlib.sha256).hexdigest()


def epoch_subkey(master_key: bytes) -> bytes:
    """同世代增强层用的子密钥：从主密钥再派生一层，主密钥本身不参与 MAC。"""
    return _hkdf(master_key, salt=b"pwgraph-sync-epoch", info=_INFO_EPOCH)


def epoch_mac(master_key: bytes, ctx: bytes, vault_id: str,
              key_epoch: str, key_id: str) -> str:
    """同世代增强层：证明两端不止「有配对密钥」，而且当前库在同一个世代上。"""
    msg = (_EPOCH_LABEL + b"|" + ctx + b"|" + (vault_id or "").encode("utf-8")
           + b"|" + str(key_epoch or "").encode("utf-8")
           + b"|" + str(key_id or "").encode("utf-8"))
    return hmac.new(epoch_subkey(master_key), msg, hashlib.sha256).hexdigest()


def pair_key_wrap_key(master_key: bytes) -> bytes:
    """封装配对密钥用的子密钥：主密钥换一次，封装就必须跟着换。"""
    return _hkdf(master_key, salt=b"pwgraph-pairkey", info=_INFO_PAIRKEY_WRAP)


def base_wrap_key(master_key: bytes) -> bytes:
    """双基线文件用的子密钥。"""
    return _hkdf(master_key, salt=b"pwgraph-base", info=_INFO_BASE_WRAP)


def new_nonce() -> str:
    return secrets.token_hex(16)


def same_generation(pc_state: dict, phone_state: dict) -> bool:
    return (str(pc_state.get("key_epoch") or "") == str(phone_state.get("key_epoch") or "")
            and str(pc_state.get("key_id") or "") == str(phone_state.get("key_id") or ""))


# ---------------------------------------------------------------------------
# 状态头
# ---------------------------------------------------------------------------

CONTAINER_HEADER_KEYS = ("salt", "kdf_n", "check")

# 本端支持的能力位。用列表而非单布尔键，以后加新能力不用改协议形状。
# kf_v2 = 新版（X25519）救援密钥清单 kf_entries；旧端不认识它，会把整个键抹掉。
PROTOCOL_CAPABILITIES = ("kf_v2",)


def container_header_public(header_meta: dict) -> dict:
    """只暴露锁定态解锁需要的最小头参数；其余一概不出网。"""
    return {k: str(header_meta.get(k) or "") for k in CONTAINER_HEADER_KEYS}


def state_header(view: View, header_meta: dict, last_sync_id: str,
                 digest: str, is_empty: bool) -> dict:
    """一端自报的状态：够对方判断走哪条分支，不含任何可解密的材料。"""
    return {
        "protocol_version": PROTOCOL_VERSION,
        "vault_id": view.vault_id,
        "key_epoch": str(view.key_epoch or ""),
        "key_id": str(view.key_id or ""),
        "vault_rev": int(view.vault_rev or 0),
        "digest": digest,
        "last_sync_id": last_sync_id or "",
        "is_empty": bool(is_empty),
        "container": container_header_public(header_meta),
        "capabilities": list(PROTOCOL_CAPABILITIES),
        # 有没有登记新版救援密钥。库文件本身就在明文头里写着这份清单，
        # 对已配对的另一端不算新增泄露；不知道这件事就无法判断该不该拦同步。
        "has_kf": bool(_kf_count(header_meta)),
    }


def _kf_count(header_meta: dict) -> int:
    """数明文头里的 kf_entries 条数（坏数据一律当 0，不报错）。"""
    raw = (header_meta or {}).get("kf_entries")
    if not raw:
        return 0
    try:
        items = json.loads(raw) if isinstance(raw, str) else raw
        return len(items) if isinstance(items, list) else 0
    except Exception:
        return 0


def capability_block(pc_state: dict, phone_state: dict) -> tuple[bool, str]:
    """任一方有救援密钥清单、而对端不声明 kf_v2 → 中止同步。

    旧端（v1.3.1 及之前）不认识 kf_entries，拿到新库后会把整个键丢掉；
    更糟的是它在旧端改主密码时，加密区里的公钥清单虽然还在，明文头却没了，
    用户下次用新版解锁前又忘了主密码，U 盘里的文件就成了废纸。
    所以宁可不让他同步，也不允许这种静默损坏发生。
    """
    def _caps(state: dict) -> set:
        caps = state.get("capabilities")
        return set(caps) if isinstance(caps, list) else set()

    pc_caps, ph_caps = _caps(pc_state), _caps(phone_state)
    if pc_state.get("has_kf") and "kf_v2" not in ph_caps:
        return True, "手机端版本过旧，不支持新版救援密钥，请先升级手机端再同步"
    if phone_state.get("has_kf") and "kf_v2" not in pc_caps:
        return True, "电脑端版本过旧，不支持新版救援密钥，请先升级电脑端再同步"
    return False, ""


# ---------------------------------------------------------------------------
# 路由
# ---------------------------------------------------------------------------

def route_branch(pc_state: dict, phone_state: dict,
                 staged_meta: dict | None = None) -> tuple[str, str]:
    """按任务书三·2 的顺序判定走哪条分支，返回（分支, 人话原因）。

    顺序不能换：跨库 → 断线恢复 → 跨世代 → 常规。
    断线恢复必须排在世代判定之前：暂存包已经按当时的口径生成好了，重连时只要确认
    「手机是不是已经吃下这一包」，不必重新裁决世代。
    """
    pc_vault = str(pc_state.get("vault_id") or "")
    ph_vault = str(phone_state.get("vault_id") or "")
    if pc_vault != ph_vault:
        if phone_state.get("is_empty"):
            return ROUTE_INIT_FROM_PC, "手机是空库，直接由电脑下发完整库并建立首个基线"
        return ROUTE_CROSS_VAULT, "两端 vault_id 不同且都非空，需要用户在电脑端三选一"

    if staged_meta:
        ph_last = str(phone_state.get("last_sync_id") or "")
        if ph_last and ph_last == str(staged_meta.get("target_sync_id") or ""):
            return ROUTE_COMMIT_PENDING, "手机已落盘但回执丢失，电脑直接补交暂存包"
        if ph_last and ph_last == str(staged_meta.get("base_sync_id") or ""):
            return ROUTE_RESEND_STAGED, "暂存包没送到手机，重发已生成的那一份"

    if not same_generation(pc_state, phone_state):
        return ROUTE_KEY_GENERATION, "两端主密码不在同一代，需要用户选定保留哪一端密码"

    pc_last = str(pc_state.get("last_sync_id") or "")
    ph_last = str(phone_state.get("last_sync_id") or "")
    if pc_last and ph_last and pc_last == ph_last:
        if pc_state.get("digest") and pc_state.get("digest") == phone_state.get("digest"):
            return ROUTE_IN_SYNC, "两端内容完全一致，无需同步"
        return ROUTE_MERGE, "有共同基线，按三方合并推进"

    prev = str(pc_state.get("prev_sync_id") or "")
    if ph_last and prev and ph_last == prev:
        return ROUTE_MERGE, "手机停在上一代基线，拿上一代基线做三方合并"

    history = pc_state.get("sync_history") or []
    if ph_last and ph_last in [h.get("sync_id") for h in history if isinstance(h, dict)]:
        return ROUTE_NO_BASE, "手机的基线已被滚动清理，只能降级为无基线全量对照"

    return ROUTE_NO_BASE, "手机没有共同基线（冷备恢复或换机），降级为无基线全量对照"


def next_generation(pc_state: dict, phone_state: dict, winner: str) -> dict:
    """世代推进规则：高世代胜出沿用胜出方，低世代胜出或同代分叉必须新盐新 key_id。

    返回 {key_epoch, key_id, reuse_pc_header, reuse_phone_header}：
    reuse_*_header 为真表示容器头（salt/kdf_n）沿用该端，不再新生成。
    """
    if winner not in (KEY_GEN_KEEP_PC, KEY_GEN_KEEP_PHONE):
        raise ProtocolError(f"未知的世代裁决方向：{winner}", "bad_winner")
    try:
        pe = int(pc_state.get("key_epoch") or 1)
    except (TypeError, ValueError):
        pe = 1
    try:
        ph = int(phone_state.get("key_epoch") or 1)
    except (TypeError, ValueError):
        ph = 1

    if winner == KEY_GEN_KEEP_PHONE and ph > pe:
        return {"key_epoch": str(ph), "key_id": str(phone_state.get("key_id") or ""),
                "reuse_pc_header": False, "reuse_phone_header": True}
    if winner == KEY_GEN_KEEP_PC and pe > ph:
        return {"key_epoch": str(pe), "key_id": str(pc_state.get("key_id") or ""),
                "reuse_pc_header": True, "reuse_phone_header": False}
    # 低世代胜出，或同代分叉（epoch 相同、key_id 不同）：必须整体换一代，防止世代号倒退
    return {"key_epoch": str(max(pe, ph) + 1), "key_id": secrets.token_hex(8),
            "reuse_pc_header": False, "reuse_phone_header": False}


# ---------------------------------------------------------------------------
# 逻辑快照 ↔ 视图
# ---------------------------------------------------------------------------

_ACCOUNT_TEXT = ("platform", "username", "url", "category", "note", "pinned",
                 "created_at", "updated_at")
_IDENTITY_TEXT = ("kind", "value", "label", "ownership", "owner_note", "note",
                  "created_at", "updated_at")
_SECRET_FIELDS = ("password", "totp", "custom_fields")


def _secret_plain(acc: Account, key: bytes) -> dict:
    """把账号的三个密文字段解成明文；解不开就视作空值，绝不把坏密文传出去。"""
    out = {}
    for field in _SECRET_FIELDS:
        blob = acc.secret_enc(field)
        try:
            out[field] = security.decrypt(key, blob) if blob else ""
        except Exception:
            out[field] = ""
    return out


def view_to_snapshot(view: View, key: bytes) -> dict:
    """把解锁态视图编成「逻辑快照」。含明文——只能在 TLS 隧道内存里流转，禁止落盘。"""
    accounts = []
    for acc in view.accounts.values():
        plain = _secret_plain(acc, key)
        row = {"uid": acc.uid}
        for f in _ACCOUNT_TEXT:
            row[f] = getattr(acc, f)
        row.update(plain)
        accounts.append(row)

    identities = []
    for ident in view.identities.values():
        row = {"uid": ident.uid}
        for f in _IDENTITY_TEXT:
            row[f] = getattr(ident, f)
        identities.append(row)

    links = [{"uid": l.uid, "account_uid": l.account_uid,
              "identity_uid": l.identity_uid, "relation": l.relation}
             for l in view.links.values()]
    categories = [{"uid": c.uid, "name": c.name, "sort_order": c.sort_order}
                  for c in view.categories.values()]

    history = []
    for h in view.history.values():
        row = {"uid": h.uid, "account_uid": h.account_uid, "changed_at": h.changed_at}
        try:
            row["password"] = security.decrypt(key, h.password_enc) if h.password_enc else ""
        except Exception:
            row["password"] = ""
        history.append(row)

    return {
        "protocol_version": PROTOCOL_VERSION,
        "vault_id": view.vault_id,
        "key_epoch": str(view.key_epoch or ""),
        "key_id": str(view.key_id or ""),
        "vault_rev": int(view.vault_rev or 0),
        "accounts": accounts,
        "identities": identities,
        "links": links,
        "categories": categories,
        "history": history,
    }


def view_from_snapshot(payload: dict, key: bytes, label: str = "remote") -> View:
    """把远端逻辑快照还原成视图，**所有密文字段用本机钥匙重新加密**。

    这一步是跨世代能合并的前提：远端密文是用它自己那一代的钥匙加密的，
    本机解不开、也没必要去解——快照里已经带了明文，本机重新包一层即可。
    指纹口径必须与 sync_merge 一致（同一明文得到同一指纹），否则摘要对不上。
    """
    if not isinstance(payload, dict) or "accounts" not in payload:
        raise ProtocolError("逻辑快照格式不合法", "bad_snapshot")

    view = View(label,
                vault_id=str(payload.get("vault_id") or ""),
                key_epoch=str(payload.get("key_epoch") or ""),
                key_id=str(payload.get("key_id") or ""),
                vault_rev=int(payload.get("vault_rev") or 0))

    for row in payload.get("accounts") or []:
        uid = str(row.get("uid") or "")
        if not uid:
            raise ProtocolError("账号缺少 uid，拒绝合并", "missing_uid")
        enc = {}
        fp = {}
        for field in _SECRET_FIELDS:
            plain = row.get(field) or ""
            enc[field] = security.encrypt(key, plain) if plain else ""
            fp[field] = _fp(plain)
        view.accounts[uid] = Account(
            uid=uid,
            password_enc=enc["password"], totp_enc=enc["totp"],
            custom_fields_enc=enc["custom_fields"],
            password_fp=fp["password"], totp_fp=fp["totp"], custom_fields_fp=fp["custom_fields"],
            **{f: str(row.get(f) or "") for f in _ACCOUNT_TEXT},
        )

    for row in payload.get("identities") or []:
        uid = str(row.get("uid") or "")
        if not uid:
            raise ProtocolError("身份缺少 uid，拒绝合并", "missing_uid")
        view.identities[uid] = Identity(
            uid=uid, **{f: str(row.get(f) or "") for f in _IDENTITY_TEXT})

    for row in payload.get("links") or []:
        uid = str(row.get("uid") or "")
        acc_uid = str(row.get("account_uid") or "")
        idn_uid = str(row.get("identity_uid") or "")
        if not (uid and acc_uid and idn_uid):
            raise ProtocolError("绑定缺少 uid，拒绝合并", "missing_uid")
        view.links[(acc_uid, idn_uid)] = Link(
            uid=uid, account_uid=acc_uid, identity_uid=idn_uid,
            relation=str(row.get("relation") or "bound"))

    for row in payload.get("categories") or []:
        uid = str(row.get("uid") or "")
        if not uid:
            raise ProtocolError("分类缺少 uid，拒绝合并", "missing_uid")
        view.categories[uid] = Category(uid=uid, name=str(row.get("name") or ""),
                                        sort_order=str(row.get("sort_order") or ""))

    for row in payload.get("history") or []:
        uid = str(row.get("uid") or "")
        acc_uid = str(row.get("account_uid") or "")
        if not (uid and acc_uid):
            raise ProtocolError("密码历史缺少 uid，拒绝合并", "missing_uid")
        plain = row.get("password") or ""
        view.history[uid] = HistoryEntry(
            uid=uid, account_uid=acc_uid,
            password_enc=security.encrypt(key, plain) if plain else "",
            password_fp=_fp(plain),
            changed_at=str(row.get("changed_at") or ""))

    return view


def snapshot_bytes(payload: dict) -> bytes:
    """上行报文序列化：紧凑、UTF-8、不排序（体积优先，内容确定性由摘要保证）。"""
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def parse_snapshot(raw: bytes) -> dict:
    try:
        payload = json.loads(raw.decode("utf-8"))
    except Exception as exc:
        raise ProtocolError(f"上行快照无法解析：{exc}", "bad_snapshot") from exc
    if not isinstance(payload, dict):
        raise ProtocolError("上行快照不是对象", "bad_snapshot")
    return payload


def digest_of(view: View) -> str:
    """统一摘要入口，避免各处各自 import sync_merge 的私有实现。"""
    return sync_merge.logical_digest(view)


# ---------------------------------------------------------------------------
# 基线快照：只存「合并需要的那部分」，不存任何密文
# ---------------------------------------------------------------------------

_BASELINE_TEXT = ("platform", "username", "url", "category", "note", "pinned",
                  "created_at", "updated_at")


def baseline_to_dict(view: View) -> dict:
    """把视图压成基线快照。

    关键取舍：密文字段只留指纹，不留密文。两个理由：
    ① 合并引擎判「改没改」只用指纹，密文根本不需要；
    ② 基线里如果存了密文，它就是「用那一代主钥匙加过的」，主人一改密码
       基线当场变成垃圾，下次同步只能退化成全量冲突——这是 M4 第一版踩到的坑。
    只存指纹之后，改密只需要把外层重新包一层，基线继续有效。
    """
    def _acc(a: Account) -> dict:
        row = {"uid": a.uid}
        for f in _BASELINE_TEXT:
            row[f] = getattr(a, f)
        row["password_fp"] = a.password_fp
        row["totp_fp"] = a.totp_fp
        row["custom_fields_fp"] = a.custom_fields_fp
        return row

    return {
        "format": 1,
        "vault_id": view.vault_id,
        "key_epoch": str(view.key_epoch or ""),
        "key_id": str(view.key_id or ""),
        "vault_rev": int(view.vault_rev or 0),
        "accounts": [_acc(a) for a in view.accounts.values()],
        "identities": [dict({"uid": i.uid},
                            **{f: getattr(i, f) for f in _IDENTITY_TEXT})
                       for i in view.identities.values()],
        "links": [{"uid": l.uid, "account_uid": l.account_uid,
                   "identity_uid": l.identity_uid, "relation": l.relation}
                  for l in view.links.values()],
        "categories": [{"uid": c.uid, "name": c.name, "sort_order": c.sort_order}
                       for c in view.categories.values()],
        "history": [{"uid": h.uid, "account_uid": h.account_uid,
                     "password_fp": h.password_fp, "changed_at": h.changed_at}
                    for h in view.history.values()],
    }


def baseline_from_dict(data: dict, label: str = "base") -> View:
    """把基线快照还原成视图。密文字段为空、指纹照填，正是合并引擎要的形状。"""
    if not isinstance(data, dict) or "accounts" not in data:
        raise ProtocolError("基线快照格式不合法", "bad_baseline")
    view = View(label,
                vault_id=str(data.get("vault_id") or ""),
                key_epoch=str(data.get("key_epoch") or ""),
                key_id=str(data.get("key_id") or ""),
                vault_rev=int(data.get("vault_rev") or 0))
    for row in data.get("accounts") or []:
        uid = str(row.get("uid") or "")
        if not uid:
            continue
        view.accounts[uid] = Account(
            uid=uid,
            password_fp=str(row.get("password_fp") or ""),
            totp_fp=str(row.get("totp_fp") or ""),
            custom_fields_fp=str(row.get("custom_fields_fp") or ""),
            **{f: str(row.get(f) or "") for f in _BASELINE_TEXT})
    for row in data.get("identities") or []:
        uid = str(row.get("uid") or "")
        if uid:
            view.identities[uid] = Identity(
                uid=uid, **{f: str(row.get(f) or "") for f in _IDENTITY_TEXT})
    for row in data.get("links") or []:
        uid = str(row.get("uid") or "")
        acc_uid = str(row.get("account_uid") or "")
        idn_uid = str(row.get("identity_uid") or "")
        if uid and acc_uid and idn_uid:
            view.links[(acc_uid, idn_uid)] = Link(
                uid=uid, account_uid=acc_uid, identity_uid=idn_uid,
                relation=str(row.get("relation") or "bound"))
    for row in data.get("categories") or []:
        uid = str(row.get("uid") or "")
        if uid:
            view.categories[uid] = Category(uid=uid, name=str(row.get("name") or ""),
                                             sort_order=str(row.get("sort_order") or ""))
    for row in data.get("history") or []:
        uid = str(row.get("uid") or "")
        acc_uid = str(row.get("account_uid") or "")
        if uid and acc_uid:
            view.history[uid] = HistoryEntry(
                uid=uid, account_uid=acc_uid, password_enc="",
                password_fp=str(row.get("password_fp") or ""),
                changed_at=str(row.get("changed_at") or ""))
    return view


# ---------------------------------------------------------------------------
# 人工裁决：把「选哪边」翻译成「把两端的值对齐」，再让合并引擎重跑
# ---------------------------------------------------------------------------

_ENTITY_SLOTS = {
    "account": ("accounts", Account),
    "identity": ("identities", Identity),
    "category": ("categories", Category),
    "link": ("links", Link),
    "history": ("history", HistoryEntry),
}

_SECRET_ENC_ATTR = {"password": "password_enc", "totp": "totp_enc",
                    "custom_fields": "custom_fields_enc"}
_SECRET_FP_ATTR = {"password": "password_fp", "totp": "totp_fp",
                   "custom_fields": "custom_fields_fp"}


def _slot(view: View, entity: str):
    if entity not in _ENTITY_SLOTS:
        raise ProtocolError(f"未知实体类型：{entity}", "bad_entity")
    return _ENTITY_SLOTS[entity][0]


def _link_key(conflict: dict) -> tuple:
    return (str(conflict.get("account_uid") or ""), str(conflict.get("identity_uid") or ""))


def _fetch(view: View, entity: str, conflict: dict):
    slot = getattr(view, _slot(view, entity))
    if entity == "link":
        return slot.get(_link_key(conflict))
    return slot.get(str(conflict.get("uid") or ""))


def _put(view: View, entity: str, conflict: dict, item):
    slot = getattr(view, _slot(view, entity))
    if entity == "link":
        slot[_link_key(conflict)] = item
    else:
        slot[str(conflict.get("uid") or "")] = item


def _drop(view: View, entity: str, conflict: dict):
    slot = getattr(view, _slot(view, entity))
    if entity == "link":
        slot.pop(_link_key(conflict), None)
        return
    uid = str(conflict.get("uid") or "")
    slot.pop(uid, None)
    if entity == "account":
        # 账号一删，引用它的绑定与历史必须跟着走，否则结果视图与真实落地不一致
        sync_merge._drop_account(view, uid)  # noqa: SLF001  同一套清理口径，不重复实现
    elif entity == "identity":
        for key in [k for k in view.links if k[1] == uid]:
            view.links.pop(key, None)


def _align_field(dst: View, src: View, entity: str, conflict: dict, field: str):
    """把 dst 这个实体的字段改成 src 的值。密文字段连密文一起搬，保证本地可解。"""
    src_item = _fetch(src, entity, conflict)
    dst_item = _fetch(dst, entity, conflict)
    if src_item is None or dst_item is None:
        return
    if entity == "account" and field in _SECRET_ENC_ATTR:
        setattr(dst_item, _SECRET_ENC_ATTR[field], getattr(src_item, _SECRET_ENC_ATTR[field]))
        setattr(dst_item, _SECRET_FP_ATTR[field], getattr(src_item, _SECRET_FP_ATTR[field]))
        return
    if entity == "category" and field == "name":
        dst_item.name = src_item.name
        return
    if hasattr(dst_item, field):
        setattr(dst_item, field, getattr(src_item, field))



def _upsert_op(entity: str, conflict: dict, item, source: str) -> dict | None:
    """把「裁决保留」的实体变成一条真正的写入操作，否则它只活在结果视图里、落不了库。"""
    uid = str(conflict.get("uid") or "")
    if entity == "account":
        return {"op": "upsert_account", "uid": uid, "source": source, "values": item.values()}
    if entity == "identity":
        return {"op": "upsert_identity", "uid": uid, "source": source, "values": item.values()}
    if entity == "category":
        return {"op": "upsert_category", "uid": uid, "source": source,
                "values": {"name": item.name, "sort_order": item.sort_order}}
    if entity == "link":
        return {"op": "upsert_link", "uid": uid, "source": source,
                "account_uid": item.account_uid, "identity_uid": item.identity_uid,
                "relation": item.relation}
    if entity == "history":
        return {"op": "append_history", "uid": uid, "account_uid": item.account_uid,
                "source": source, "password_enc": item.password_enc,
                "password_fp": item.password_fp, "changed_at": item.changed_at}
    return None


def apply_resolutions(local: View, remote: View, plan: dict,
                      choices: dict) -> tuple[View, View, list]:
    """把用户选定的每一条裁决预先落到两端视图上，返回（新 local, 新 remote, 追加操作）。

    设计取舍：不给合并引擎加「决议参数」通道，而是把落败方的值改成胜出方的值。
    合并引擎只认「两端现在长什么样」，视图对齐后冲突自然消失，重跑结果必然自洽，
    也不用担心「裁决结果和摘要算法各算一套」。
    """
    local2 = local.copy()
    remote2 = remote.copy()
    extra_ops: list[dict] = []
    conflicts = plan.get("conflicts") or []

    for idx, conflict in enumerate(conflicts):
        raw = choices.get(str(idx), choices.get(idx))
        if raw is None:
            raise ProtocolError(f"第 {idx} 条冲突还没有裁决：{conflict.get('kind')}",
                                "unresolved")
        entity = str(conflict.get("entity") or "")
        kind = str(conflict.get("kind") or "")

        if kind in ("field", "account_field", "identity_field", "category_field"):
            fields = conflict.get("fields") or [{"field": conflict.get("field")}]
            for f in fields:
                fname = str(f.get("field") or "")
                if not fname:
                    continue
                if raw == "local":
                    _align_field(remote2, local2, entity, conflict, fname)
                elif raw == "remote":
                    _align_field(local2, remote2, entity, conflict, fname)
                else:
                    raise ProtocolError(f"字段冲突的裁决只能是 local 或 remote，收到 {raw!r}",
                                        "bad_choice")
            continue

        if kind == "presence":
            only = conflict.get("only_in")
            if raw == "keep":
                # 保留 = 让它真正落到两边：补到另一端视图（这样重跑计划不再判成单边存在），
                # 同时显式排一条写入操作——补视图后合并引擎会以为两端已经一致、
                # 于是不产生任何 op，而真实库里那边其实没有，落盘摘要就对不上。
                src_view, dst_view = (local2, remote2) if only == "local" else (remote2, local2)
                item = _fetch(src_view, entity, conflict)
                if item is not None:
                    _put(dst_view, entity, conflict, item.copy())
                    op = _upsert_op(entity, conflict, item,
                                    "local" if only == "local" else "remote")
                    if op:
                        extra_ops.append(op)
            elif raw == "drop":
                _drop(local2, entity, conflict)
                _drop(remote2, entity, conflict)
            else:
                raise ProtocolError(f"单边存在的裁决只能是 keep 或 drop，收到 {raw!r}",
                                    "bad_choice")
            continue

        if kind == "delete_modify":
            deleted_by = conflict.get("deleted_by")
            if raw == "confirm_delete":
                _drop(local2 if deleted_by != "local" else remote2, entity, conflict)
            elif raw == "keep_modified":
                # 删除方视图里补回实体：两端都有且相同，合并引擎不会再产生删除操作，
                # 库里已有的旧墓碑也要显式撤掉，否则下一轮同步又会被判成删改冲突。
                if deleted_by == "local":
                    item = _fetch(remote2, entity, conflict)
                    if item is not None:
                        _put(local2, entity, conflict, item.copy())
                else:
                    item = _fetch(local2, entity, conflict)
                    if item is not None:
                        _put(remote2, entity, conflict, item.copy())
                extra_ops.append({"op": "remove_tombstone", "entity": entity,
                                  "uid": str(conflict.get("uid") or "")})
            else:
                raise ProtocolError(f"删改冲突的裁决只能是 confirm_delete 或 keep_modified，"
                                    f"收到 {raw!r}", "bad_choice")
            continue

        if kind == "dangling_link":
            if raw == "drop_link":
                _drop(local2, "link", conflict)
                _drop(remote2, "link", conflict)
            else:
                raise ProtocolError("悬空绑定目前只支持删除绑定；恢复父实体请先在对应端恢复",
                                    "unsupported_choice")
            continue

        if kind == "orphan_category":
            if isinstance(raw, dict):
                action = str(raw.get("choice") or "")
                target_name = str(raw.get("category") or "")
            else:
                action, target_name = str(raw), ""
            if action == "clear":
                for view in (local2, remote2):
                    acc = _fetch(view, "account", conflict)
                    if acc is not None:
                        acc.category = ""
            elif action == "map_to_existing":
                if not target_name:
                    raise ProtocolError("映射到已有分类时必须给出分类名", "bad_choice")
                for view in (local2, remote2):
                    acc = _fetch(view, "account", conflict)
                    if acc is not None:
                        acc.category = target_name
            else:
                raise ProtocolError("孤儿分类只支持 clear 或 map_to_existing", "unsupported_choice")
            continue

        raise ProtocolError(f"尚未支持自动处理的冲突类型：{kind}", "unsupported_conflict")

    return local2, remote2, extra_ops


def build_override_plan(local: View, target: View,
                        base_sync_id: str | None = None,
                        target_sync_id: str | None = None) -> dict:
    """生成「整库覆盖成 target」的计划：跨库初始化选手机覆盖、或电脑覆盖时用。

    与合并计划同样走 stage_apply / commit_staged，所以两阶段提交、摘要校验、
    失败回滚全都复用，不需要为覆盖单开一条写库路径。
    """
    operations: list[dict] = []

    for uid in sorted(set(local.accounts) - set(target.accounts)):
        operations.append({"op": "delete_account", "uid": uid, "tombstone": False})
    for uid in sorted(set(local.identities) - set(target.identities)):
        operations.append({"op": "delete_identity", "uid": uid, "tombstone": False})
    for uid in sorted(set(local.categories) - set(target.categories)):
        operations.append({"op": "delete_category", "uid": uid, "tombstone": False})

    for cat in target.categories.values():
        operations.append({"op": "upsert_category", "uid": cat.uid, "source": "override",
                           "values": {"name": cat.name, "sort_order": cat.sort_order}})
    for idn in target.identities.values():
        operations.append({"op": "upsert_identity", "uid": idn.uid, "source": "override",
                           "values": idn.values()})
    for acc in target.accounts.values():
        operations.append({"op": "upsert_account", "uid": acc.uid, "source": "override",
                           "values": acc.values()})
    for link in target.links.values():
        operations.append({"op": "upsert_link", "uid": link.uid,
                           "account_uid": link.account_uid,
                           "identity_uid": link.identity_uid,
                           "relation": link.relation, "source": "override"})
    for hist in target.history.values():
        operations.append({"op": "append_history", "uid": hist.uid,
                           "account_uid": hist.account_uid, "source": "override",
                           "password_enc": hist.password_enc,
                           "password_fp": hist.password_fp,
                           "changed_at": hist.changed_at})

    resolved = target.copy()
    plan_core = {
        "version": 1,
        "mode": "override",
        "vault_id": target.vault_id,
        "base_sync_id": base_sync_id,
        "target_sync_id": target_sync_id,
        "key_epoch": target.key_epoch,
        "key_id": target.key_id,
        "inputs_digest": {"local": sync_merge.logical_digest(local),
                          "remote": sync_merge.logical_digest(target),
                          "base": None, "mode": "override"},
        "operations": operations,
        "conflicts": [],
    }
    plan_core["plan_id"] = hashlib.sha256(
        json.dumps(plan_core, ensure_ascii=False, sort_keys=True,
                   separators=(",", ":")).encode("utf-8")
    ).hexdigest()[:32]
    plan_core["expected_digest"] = sync_merge.logical_digest(resolved)
    plan_core["stats"] = {
        "accounts_total": len(resolved.accounts),
        "identities_total": len(resolved.identities),
        "links_total": len(resolved.links),
        "categories_total": len(resolved.categories),
        "history_total": len(resolved.history),
        "conflicts": 0,
        "operations": len(operations),
    }
    plan_core["ready"] = True
    return plan_core
