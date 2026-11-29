#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：对两份（可选第三份基线）PWGRAPH_VAULT_V1 密码库做只读离线对照，算出账号、身份、绑定、
      分组、密码 / TOTP / 自定义字段各层的结构化差异，并给出「谁改的 / 是不是冲突」的定论。
设计初心：双端同步目前只能靠 vault_rev / vault_edit_id 判断「谁新谁旧」，判断不了「两边都改了
          不同的东西」，后同步的一方整份盖掉先写的。要谈合并，先得把「改了什么、冲突到哪一层」
          变成可复核的数据，而不是靠文字描述。
          两条硬事实决定了实现方式：
          ① security.encrypt 用 AES-GCM 随机 nonce —— 同一明文两次加密密文不同，所以字段级
             「变没变」必须解密后比明文指纹；只比密文会把「手机端重新保存一次」误判成改密码。
          ② accounts / identities 的 id 是各端自增，没有跨端稳定主键 —— 实体配对只能靠业务键
             （平台 + 用户名 / 种类 + 值）；一端改了用户名，跨端就变成「删一个 + 加一个」。
             工具用 url / 备注做唯一兜底配对，把这类「疑似改名」显式标出来，绝不静默合并。
数据源与口径：只读用户给定的库文件副本；不打开生产 data/vault.db，不写回任何输入文件。
              schema 口径与 vault_db.py 完全一致（accounts / identities / links / password_history /
              categories / meta），不另建映射表。敏感字段只输出「变了 / 没变」与 sha256 前 8 位指纹，
              明文只在进程内存里短暂存在，不进日志、不进 JSON、不进异常信息。
上下游调用关系：直接复用 security.py 的 derive / parse_kdf_n / password_candidates 与
                vault_db.VaultRepository 的容器解析；下游供同步预检、合并算法与人工排障使用。

用法：
    python tools/vault_diff.py 本地.db 云端.db
    python tools/vault_diff.py 本地.db 云端.db --base 基线.db          # 三方：能定论「谁改的 / 冲突」
    python tools/vault_diff.py 本地.db 云端.db --password-file pw.txt
    python tools/vault_diff.py 本地.db 云端.db --json 差异.json --label local=桌面 --label remote=安卓
    python tools/vault_diff.py 本地.db 云端.db --no-password           # 只比容器头与字节哈希

退出码：0 = 正常输出（含存在差异）；2 = 输入或解密失败。
"""
import argparse
import datetime
import hashlib
import json
import os
import sqlite3
import sys

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)

import security  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

TOOL_NAME = "vault-diff"
TOOL_VERSION = 1

PWV1_MAGIC = b"PWGRAPH_VAULT_V1"
SQLITE_MAGIC = b"SQLite format 3\x00"

# 账号字段分三层：内容字段参与冲突定论；敏感字段只出指纹；元字段只记录（保存一次就变，不算改动）
ACCOUNT_TEXT_FIELDS = ("platform", "username", "url", "category", "note", "pinned")
ACCOUNT_SECRET_FIELDS = (("password", "password_fp", "has_password"),
                         ("totp", "totp_fp", "has_totp"),
                         ("custom_fields", "custom_fields_fp", "has_custom_fields"))
ACCOUNT_META_FIELDS = ("created_at", "updated_at")

IDENTITY_TEXT_FIELDS = ("kind", "value", "label", "ownership", "owner_note", "note")
IDENTITY_META_FIELDS = ("created_at", "updated_at")

# 定论枚举
ST_CHANGED = "changed"              # 仅两份副本：确认两端不同，但说不出谁改的
ST_LOCAL_ONLY = "local_only_change"
ST_REMOTE_ONLY = "remote_only_change"
ST_BOTH_SAME = "both_same"          # 两边改成同一个值，可自动合并
ST_CONFLICT = "conflict"            # 两边都改且不一样，必须人工选

_STATUS_ZH = {
    ST_CHANGED: "两端不同（未定谁改）",
    ST_LOCAL_ONLY: "仅本地改",
    ST_REMOTE_ONLY: "仅远端改",
    ST_BOTH_SAME: "两边改成同值",
    ST_CONFLICT: "冲突（两边都改）",
}

def _side_zh(item: dict) -> str:
    """单边账号/身份的中文前缀，把「对面删了」和「这一端新建了」分开说。"""
    state = item.get("base_state")
    side = item.get("side")
    if state == "present":
        return "- 远端已删除" if side == "local_only" else "- 本地已删除"
    if state == "absent":
        return "+ 本地新建" if side == "local_only" else "+ 远端新建"
    return "- 仅一端有"


_FIELD_ZH = {
    "platform": "平台", "username": "用户名", "url": "网址", "category": "分组", "note": "备注",
    "pinned": "置顶", "password": "密码", "totp": "TOTP", "custom_fields": "自定义字段",
}


# ---------------------------------------------------------------------------
# 容器读取
# ---------------------------------------------------------------------------

def read_container(path: str) -> dict:
    """读取库文件原始字节并识别格式；只读，绝不改动源文件。"""
    with open(path, "rb") as f:
        raw = f.read()
    if not raw:
        kind = "empty"
    elif raw[:len(PWV1_MAGIC)] == PWV1_MAGIC:
        kind = "pwv1"
    elif raw[:len(SQLITE_MAGIC)] == SQLITE_MAGIC:
        kind = "legacy_sqlite"
    else:
        kind = "unknown"
    return {
        "path": os.path.abspath(path),
        "size": len(raw),
        "sha256": hashlib.sha256(raw).hexdigest(),
        "kind": kind,
        "raw": raw,
    }


def derive_key_for(header_meta: dict, password: str) -> bytes | None:
    """按库头 salt / kdf_n 派生密钥，并用 check 值校验口令是否正确。"""
    salt = header_meta.get("salt") or ""
    check = header_meta.get("check") or ""
    if not salt or not check:
        return None
    kdf_n = security.parse_kdf_n(header_meta.get("kdf_n"))
    seen = []
    for base in (password, password.strip()):
        for cand in security.password_candidates(base):
            if cand in seen:
                continue
            seen.append(cand)
            try:
                key = security.derive(cand, salt, n=kdf_n)
                if security.decrypt(key, check) == "vault-ok":
                    return key
            except Exception:
                continue
    return None


def _fp(text: str) -> str:
    """敏感值的指纹前缀：只用于判断「是否同一明文」，不可反推。"""
    if not text:
        return ""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:8]


# ---------------------------------------------------------------------------
# 快照
# ---------------------------------------------------------------------------

class Snapshot:
    """一份库的只读内存快照：元信息 + 业务表，敏感字段只保留指纹。"""

    def __init__(self, label: str, container: dict, header_meta: dict):
        self.label = label
        self.path = container["path"]
        self.size = container["size"]
        self.sha256 = container["sha256"]
        self.kind = container["kind"]
        self.header_meta = header_meta
        self.summary = {}
        self.has_data = False
        self.accounts = {}
        self.account_order = []
        self.identities = {}
        self.identity_order = []
        self.links = set()
        self.categories = {}
        self.password_history = {}
        self.settings = {}

    def public_meta(self) -> dict:
        header = {}
        for k in ("name", "kdf_n", "pw_mode", "pw_groups"):
            if k in self.header_meta:
                header[k] = self.header_meta[k]
        return {
            "label": self.label,
            "path": self.path,
            "size": self.size,
            "sha256": self.sha256,
            "kind": self.kind,
            "header": header,
            "has_data": self.has_data,
        }


def _account_key(platform: str, username: str) -> tuple:
    return ((platform or "").strip().casefold(), (username or "").strip().casefold())


def _identity_key(kind: str, value: str) -> tuple:
    return ((kind or "").strip().casefold(), (value or "").strip().casefold())


def load_snapshot(label: str, path: str, password: str | None, header_only: bool = False) -> Snapshot:
    """读取一份库并建立快照；解密失败直接抛错，不做「猜一份」的兜底。"""
    container = read_container(path)
    header_meta = {}
    nonce = ct = None
    if container["kind"] == "pwv1":
        header_meta, nonce, ct = VaultRepository._parse_pwv1_bytes(container["raw"])

    snap = Snapshot(label, container, header_meta)
    if container["kind"] == "unknown":
        raise ValueError(f"{label}（{path}）不是 pwgraph 密码库：文件头无法识别")
    if container["kind"] == "empty":
        snap.summary = {"rev": 0, "edit_id": "", "edit_history": [],
                        "accounts": 0, "identities": 0, "content_hash": ""}
        snap.has_data = True
        return snap
    if header_only:
        return snap

    key = None
    if container["kind"] == "legacy_sqlite":
        sqlite_bytes = container["raw"]
    else:
        if not password:
            raise PermissionError(
                f"{label}（{path}）是加密容器，需要主密码才能做字段级对照；"
                f"只想看容器头请加 --no-password"
            )
        key = derive_key_for(header_meta, password)
        if key is None:
            raise PermissionError(f"{label}（{path}）主密码不正确（库头 check 校验失败）")
        try:
            sqlite_bytes = security.AESGCM(key).decrypt(nonce, ct, PWV1_MAGIC)
        except Exception as exc:
            raise ValueError(f"{label}（{path}）密文解不开") from exc

    con = sqlite3.connect(":memory:")
    try:
        con.deserialize(VaultRepository._normalize_sqlite_bytes(sqlite_bytes))
        con.row_factory = sqlite3.Row
        tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if not {"meta", "accounts", "identities"}.issubset(tables):
            raise ValueError(f"{label}（{path}）密码库结构不完整")
        snap.summary = VaultRepository._summarize_con(con)
        _load_tables(snap, con, key)
        snap.has_data = True
    finally:
        con.close()
    return snap


def _decrypt_fp(key: bytes | None, blob: str | None) -> str:
    """解密密文字段并返回指纹；key 为 None 时退化为密文指纹。"""
    if not blob:
        return ""
    if key is None:
        return _fp(blob)
    try:
        return _fp(security.decrypt(key, blob))
    except Exception:
        return _fp(blob)


def _custom_fields_count(key: bytes | None, blob: str | None) -> int:
    """自定义字段条数（只出数量，不出标签与值）；-1 表示无法解析。"""
    if not blob or key is None:
        return -1
    try:
        data = json.loads(security.decrypt(key, blob) or "[]")
        return len(data) if isinstance(data, list) else -1
    except Exception:
        return -1


def _load_tables(snap: Snapshot, con: sqlite3.Connection, key: bytes | None):
    for r in con.execute(
        "SELECT id, platform, username, password_enc, url, category, note, created_at, updated_at, "
        "COALESCE(pinned, 0) AS pinned, totp_enc, custom_fields_enc FROM accounts ORDER BY id"
    ).fetchall():
        rec = {
            "id": int(r["id"]),
            "platform": (r["platform"] or "").strip(),
            "username": (r["username"] or "").strip(),
            "url": (r["url"] or "").strip(),
            "category": (r["category"] or "").strip(),
            "note": (r["note"] or "").strip(),
            "pinned": int(r["pinned"] or 0),
            "created_at": (r["created_at"] or "").strip(),
            "updated_at": (r["updated_at"] or "").strip(),
            "has_password": bool(r["password_enc"]),
            "password_fp": _decrypt_fp(key, r["password_enc"]),
            "has_totp": bool(r["totp_enc"]),
            "totp_fp": _decrypt_fp(key, r["totp_enc"]),
            "has_custom_fields": bool(r["custom_fields_enc"]),
            "custom_fields_fp": _decrypt_fp(key, r["custom_fields_enc"]),
            "custom_fields_count": _custom_fields_count(key, r["custom_fields_enc"]),
        }
        snap.accounts[rec["id"]] = rec
        snap.account_order.append(rec["id"])

    for r in con.execute(
        "SELECT id, kind, value, label, ownership, owner_note, note, created_at, updated_at "
        "FROM identities ORDER BY id"
    ).fetchall():
        rec = {
            "id": int(r["id"]),
            "kind": (r["kind"] or "").strip(),
            "value": (r["value"] or "").strip(),
            "label": (r["label"] or "").strip(),
            "ownership": (r["ownership"] or "self").strip() or "self",
            "owner_note": (r["owner_note"] or "").strip(),
            "note": (r["note"] or "").strip(),
            "created_at": (r["created_at"] or "").strip(),
            "updated_at": (r["updated_at"] or "").strip(),
        }
        snap.identities[rec["id"]] = rec
        snap.identity_order.append(rec["id"])

    for r in con.execute("SELECT account_id, identity_id, relation FROM links"):
        rel = (r["relation"] or "bound").strip() or "bound"
        snap.links.add((int(r["account_id"]), int(r["identity_id"]), rel))

    if con.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='categories'").fetchone():
        for r in con.execute("SELECT name, sort_order FROM categories ORDER BY sort_order, name"):
            snap.categories[(r["name"] or "").strip()] = int(r["sort_order"] or 0)

    for r in con.execute("SELECT account_id, COUNT(*) AS c FROM password_history GROUP BY account_id"):
        snap.password_history[int(r["account_id"])] = int(r["c"])

    for mk in ("cat_uncat_index", "privacy_mask_config"):
        row = con.execute("SELECT value FROM meta WHERE key=?", (mk,)).fetchone()
        snap.settings[mk] = (row["value"] or "") if row else ""


# ---------------------------------------------------------------------------
# 实体配对
# ---------------------------------------------------------------------------

def _group_by(snap: Snapshot, ids: list, key_fn, table: str = "accounts") -> dict:
    buckets = {}
    rows = snap.accounts if table == "accounts" else snap.identities
    for i in ids:
        buckets.setdefault(key_fn(rows[i]), []).append(i)
    return buckets


def pair_accounts(local: Snapshot, remote: Snapshot) -> dict:
    """按业务键配对两端账号；未配上的再用 url / 备注做唯一兜底（疑似改名）。

    没有跨端稳定主键是当前库结构的硬约束：id 是各端自增，新增账号会撞号但含义不同，
    所以只能用业务键。任何「猜」出来的配对都带上 matched_by 标记，交给上层判断。
    """
    lb = _group_by(local, local.account_order, lambda a: _account_key(a["platform"], a["username"]))
    rb = _group_by(remote, remote.account_order, lambda a: _account_key(a["platform"], a["username"]))

    pairs, ambiguous = [], []
    used_l, used_r = set(), set()

    def _sort_key(snap):
        return lambda i: (snap.accounts[i]["url"], snap.accounts[i]["note"], i)

    for k in sorted(set(lb) & set(rb)):
        ls = sorted(lb[k], key=_sort_key(local))
        rs = sorted(rb[k], key=_sort_key(remote))
        if len(ls) > 1 or len(rs) > 1:
            ambiguous.append({
                "key": list(k), "local_ids": ls, "remote_ids": rs,
                "note": "同一业务键在一端或多端出现多次，已按 url/备注/id 顺序配对，请人工核对",
            })
        for lid, rid in zip(ls, rs):
            pairs.append({"local_id": lid, "remote_id": rid, "matched_by": "platform+username"})
            used_l.add(lid)
            used_r.add(rid)
        for lid in ls[len(rs):]:
            pairs.append({"local_id": lid, "remote_id": None, "matched_by": "platform+username"})
            used_l.add(lid)
        for rid in rs[len(ls):]:
            pairs.append({"local_id": None, "remote_id": rid, "matched_by": "platform+username"})
            used_r.add(rid)

    rest_l = [i for i in local.account_order if i not in used_l]
    rest_r = [i for i in remote.account_order if i not in used_r]
    for field, tag in (("url", "platform+url"), ("note", "platform+note")):
        for lid, rid in _unique_fallback(local, rest_l, remote, rest_r, field):
            pairs.append({"local_id": lid, "remote_id": rid, "matched_by": tag, "rename_suspected": True})
            used_l.add(lid)
            used_r.add(rid)
        rest_l = [i for i in rest_l if i not in used_l]
        rest_r = [i for i in rest_r if i not in used_r]

    only_l = [i for i in local.account_order if i not in used_l]
    only_r = [i for i in remote.account_order if i not in used_r]
    return {"pairs": pairs, "only_local": only_l, "only_remote": only_r, "ambiguous": ambiguous}


def _unique_fallback(local, rest_l, remote, rest_r, field) -> list:
    """两端各自该 field 值唯一且相等时配对（用于识别改了用户名的同一账号）。"""
    def bucket(snap, ids):
        out = {}
        for i in ids:
            rec = snap.accounts[i]
            v = (rec[field] or "").strip().casefold()
            if not v:
                continue
            plat = (rec["platform"] or "").strip().casefold()
            out.setdefault((plat, v), []).append(i)
        return out

    lb, rb = bucket(local, rest_l), bucket(remote, rest_r)
    out = []
    for k in sorted(set(lb) & set(rb)):
        if len(lb[k]) == 1 and len(rb[k]) == 1:
            out.append((lb[k][0], rb[k][0]))
    return out


def pair_identities(local: Snapshot, remote: Snapshot) -> dict:
    lb = _group_by(local, local.identity_order,
                   lambda o: _identity_key(o["kind"], o["value"]), table="identities")
    rb = _group_by(remote, remote.identity_order,
                   lambda o: _identity_key(o["kind"], o["value"]), table="identities")
    pairs, ambiguous = [], []
    used_l, used_r = set(), set()
    for k in sorted(set(lb) & set(rb)):
        ls, rs = sorted(lb[k]), sorted(rb[k])
        if len(ls) > 1 or len(rs) > 1:
            ambiguous.append({"key": list(k), "local_ids": ls, "remote_ids": rs,
                              "note": "同一身份在单端重复，已按 id 顺序配对"})
        for lid, rid in zip(ls, rs):
            pairs.append((lid, rid))
            used_l.add(lid)
            used_r.add(rid)
        for lid in ls[len(rs):]:
            used_l.add(lid)
        for rid in rs[len(ls):]:
            used_r.add(rid)
    return {
        "pairs": pairs,
        "only_local": [i for i in local.identity_order if i not in used_l],
        "only_remote": [i for i in remote.identity_order if i not in used_r],
        "ambiguous": ambiguous,
    }


# ---------------------------------------------------------------------------
# 字段差分
# ---------------------------------------------------------------------------

def _field_entry(l_val, r_val, b_val, secret: bool) -> dict | None:
    l_s = "" if l_val is None else str(l_val)
    r_s = "" if r_val is None else str(r_val)
    b_s = None if b_val is None else str(b_val)

    if l_s == r_s and (b_s is None or l_s == b_s):
        return None
    if b_s is None:
        status = ST_CHANGED
    elif l_s == r_s:
        status = ST_BOTH_SAME
    elif l_s == b_s:
        status = ST_REMOTE_ONLY
    elif r_s == b_s:
        status = ST_LOCAL_ONLY
    else:
        status = ST_CONFLICT

    entry = {"status": status, "local_fp": l_s, "remote_fp": r_s}
    if b_s is not None:
        entry["base_fp"] = b_s
    if not secret:
        entry["local"] = l_s
        entry["remote"] = r_s
        if b_s is not None:
            entry["base"] = b_s
    return entry


def diff_account(l: dict, r: dict, b: dict | None) -> dict:
    fields = {}
    for f in ACCOUNT_TEXT_FIELDS:
        e = _field_entry(l.get(f), r.get(f), None if b is None else b.get(f), secret=False)
        if e:
            fields[f] = e
    for name, fp_key, present_key in ACCOUNT_SECRET_FIELDS:
        lv = l.get(fp_key) if l.get(present_key) else ""
        rv = r.get(fp_key) if r.get(present_key) else ""
        bv = None if b is None else (b.get(fp_key) if b.get(present_key) else "")
        e = _field_entry(lv, rv, bv, secret=True)
        if e:
            e["present"] = {"local": bool(l.get(present_key)), "remote": bool(r.get(present_key))}
            if b is not None:
                e["present"]["base"] = bool(b.get(present_key))
            fields[name] = e
    meta = {}
    for f in ACCOUNT_META_FIELDS:
        if (l.get(f) or "") != (r.get(f) or ""):
            meta[f] = {"local": l.get(f), "remote": r.get(f)}
    return {"fields": fields, "meta": meta}


def diff_identity(l: dict, r: dict, b: dict | None) -> dict:
    fields = {}
    for f in IDENTITY_TEXT_FIELDS:
        e = _field_entry(l.get(f), r.get(f), None if b is None else b.get(f), secret=False)
        if e:
            fields[f] = e
    return {"fields": fields}


def _account_brief(a: dict) -> dict:
    return {
        "id": a["id"], "platform": a["platform"], "username": a["username"], "url": a["url"],
        "category": a["category"], "note": a["note"], "pinned": a["pinned"],
        "has_password": a["has_password"], "has_totp": a["has_totp"],
        "has_custom_fields": a["has_custom_fields"], "updated_at": a["updated_at"],
    }


# ---------------------------------------------------------------------------
# 基线对齐
# ---------------------------------------------------------------------------

def _base_key_sets(base: Snapshot | None):
    """基线的业务键集合；无基线返回 (None, None)，表示「新增还是对面删除」不可判定。"""
    if base is None or not base.has_data:
        return None, None
    acc = {_account_key(a["platform"], a["username"]) for a in base.accounts.values()}
    ident = {_identity_key(o["kind"], o["value"]) for o in base.identities.values()}
    return acc, ident


def _annotate_one_sided(item: dict, side: str, present_in_base: bool | None) -> dict:
    """给「只有一端有」的实体系上含义：是这一端新建的，还是对面删掉的。

    「京东只在桌面有」和「Notion 只在桌面有」在数据上长得一样，语义却相反——
    前者是安卓删了，后者是桌面新建。合并界面必须分开，否则用户会选错。
    """
    item["side"] = side
    if present_in_base is None:
        item["base_state"] = "unknown"
        item["meaning"] = "无基线，无法判断是新建还是对面删除"
    elif present_in_base:
        item["base_state"] = "present"
        item["meaning"] = "远端删除了它" if side == "local_only" else "本地删除了它"
    else:
        item["base_state"] = "absent"
        item["meaning"] = "本地新建了它" if side == "local_only" else "远端新建了它"
    return item


def _index_base(base: Snapshot | None, local: Snapshot, kind: str) -> dict:
    """把基线实体映射到本地 id：基线 ↔ 本地按业务键 + 唯一兜底对齐。"""
    if base is None or not base.has_data:
        return {}
    out = {}
    if kind == "account":
        bp = pair_accounts(base, local)
        for p in bp["pairs"]:
            if p["local_id"] is not None and p["remote_id"] is not None:
                out[p["remote_id"]] = base.accounts[p["local_id"]]
    else:
        ip = pair_identities(base, local)
        for bid, lid in ip["pairs"]:
            out[lid] = base.identities[bid]
    return out


# ---------------------------------------------------------------------------
# 主差分
# ---------------------------------------------------------------------------

def diff_snapshots(local: Snapshot, remote: Snapshot, base: Snapshot | None) -> dict:
    result = {
        "tool": TOOL_NAME,
        "version": TOOL_VERSION,
        "generated_at": datetime.datetime.now().isoformat(timespec="seconds"),
        "inputs": {"local": local.public_meta(), "remote": remote.public_meta(),
                   "base": base.public_meta() if base else None},
        "mode": "three-way" if base else "two-way",
        "lineage": _lineage(local, remote, base),
        "matching": {},
        "accounts": {"only_local": [], "only_remote": [], "modified": [], "meta_only": []},
        "identities": {"only_local": [], "only_remote": [], "modified": []},
        "links": {"local_only": [], "remote_only": [], "unmapped_local": []},
        "categories": {"changed": {}},
        "settings": {"changed": {}},
        "summary": {},
    }
    if not (local.has_data and remote.has_data):
        result["summary"] = {"error": "缺少可解密的库内容，只能比较容器头", "has_any_difference": None}
        return result

    # --- 账号 ---
    pairs = pair_accounts(local, remote)
    base_by_lid = _index_base(base, local, "account")
    base_acc_keys, base_id_keys = _base_key_sets(base)
    acc = result["accounts"]
    for p in pairs["pairs"]:
        lid, rid = p["local_id"], p["remote_id"]
        la = local.accounts[lid] if lid is not None else None
        ra = remote.accounts[rid] if rid is not None else None
        if la and not ra:
            item = _annotate_one_sided(_account_brief(la), "local_only",
                                       None if base_acc_keys is None
                                       else _account_key(la["platform"], la["username"]) in base_acc_keys)
            item["matched_by"] = p["matched_by"]
            acc["only_local"].append(item)
            continue
        if ra and not la:
            item = _annotate_one_sided(_account_brief(ra), "remote_only",
                                       None if base_acc_keys is None
                                       else _account_key(ra["platform"], ra["username"]) in base_acc_keys)
            item["matched_by"] = p["matched_by"]
            acc["only_remote"].append(item)
            continue
        ba = base_by_lid.get(lid)
        d = diff_account(la, ra, ba)
        if d["fields"]:
            acc["modified"].append({
                "key": {"local_id": lid, "remote_id": rid,
                        "platform": la["platform"], "username": la["username"],
                        "matched_by": p["matched_by"],
                        "rename_suspected": bool(p.get("rename_suspected"))},
                "fields": d["fields"],
                "meta": d["meta"],
                "diff_fields": sorted(d["fields"]),
                "conflict_fields": sorted(k for k, v in d["fields"].items() if v["status"] == ST_CONFLICT),
            })
        elif d["meta"]:
            acc["meta_only"].append({
                "key": {"local_id": lid, "remote_id": rid, "platform": la["platform"],
                        "username": la["username"]},
                "meta": d["meta"],
            })
    for lid in pairs["only_local"]:
        rec = local.accounts[lid]
        acc["only_local"].append(_annotate_one_sided(
            _account_brief(rec), "local_only",
            None if base_acc_keys is None else _account_key(rec["platform"], rec["username"]) in base_acc_keys))
    for rid in pairs["only_remote"]:
        rec = remote.accounts[rid]
        acc["only_remote"].append(_annotate_one_sided(
            _account_brief(rec), "remote_only",
            None if base_acc_keys is None else _account_key(rec["platform"], rec["username"]) in base_acc_keys))
    acc["paired_count"] = sum(1 for p in pairs["pairs"] if p["local_id"] is not None and p["remote_id"] is not None)
    result["matching"]["accounts"] = {
        "primary_key": "platform + username（去空白、忽略大小写）",
        "fallback_keys": ["platform + url（两端唯一时）", "platform + note（两端唯一时）"],
        "ambiguous": pairs["ambiguous"],
        "base_alignment": "基线 ↔ 本地同样按业务键 + 唯一兜底对齐，再做三方定论",
    }

    # --- 身份 ---
    ip = pair_identities(local, remote)
    base_by_iid = _index_base(base, local, "identity")
    ids = result["identities"]
    iid_map = {}
    for lid, rid in ip["pairs"]:
        iid_map[lid] = rid
        lo = local.identities[lid] if lid is not None else None
        ro = remote.identities[rid] if rid is not None else None
        if lo and not ro:
            ids["only_local"].append(_annotate_one_sided(
                {"id": lid, "kind": lo["kind"], "value": lo["value"]}, "local_only",
                None if base_id_keys is None else _identity_key(lo["kind"], lo["value"]) in base_id_keys))
            continue
        if ro and not lo:
            ids["only_remote"].append(_annotate_one_sided(
                {"id": rid, "kind": ro["kind"], "value": ro["value"]}, "remote_only",
                None if base_id_keys is None else _identity_key(ro["kind"], ro["value"]) in base_id_keys))
            continue
        d = diff_identity(lo, ro, base_by_iid.get(lid))
        if d["fields"]:
            ids["modified"].append({
                "key": {"local_id": lid, "remote_id": rid, "kind": lo["kind"], "value": lo["value"]},
                "fields": d["fields"],
                "conflict_fields": sorted(k for k, v in d["fields"].items() if v["status"] == ST_CONFLICT),
            })
    for iid in ip["only_local"]:
        o = local.identities[iid]
        ids["only_local"].append(_annotate_one_sided(
            {"id": iid, "kind": o["kind"], "value": o["value"]}, "local_only",
            None if base_id_keys is None else _identity_key(o["kind"], o["value"]) in base_id_keys))
    for iid in ip["only_remote"]:
        o = remote.identities[iid]
        ids["only_remote"].append(_annotate_one_sided(
            {"id": iid, "kind": o["kind"], "value": o["value"]}, "remote_only",
            None if base_id_keys is None else _identity_key(o["kind"], o["value"]) in base_id_keys))
    ids["paired_count"] = len(ip["pairs"])
    result["matching"]["identities"] = {"primary_key": "kind + value（去空白、忽略大小写）",
                                        "ambiguous": ip["ambiguous"]}

    # --- 绑定（映射到远端坐标系比较）---
    acc_map = {p["local_id"]: p["remote_id"] for p in pairs["pairs"]
               if p["local_id"] is not None and p["remote_id"] is not None}
    mapped, unmapped = set(), []
    for a, i, rel in sorted(local.links):
        ra, ri = acc_map.get(a), iid_map.get(i)
        if ra is None or ri is None:
            unmapped.append({"account_id": a, "identity_id": i, "relation": rel,
                             "reason": "账号或身份在本端未配对，无法折算到远端坐标系"})
            continue
        mapped.add((ra, ri, rel))
    remote_links = set(remote.links)
    result["links"] = {
        "local_count": len(local.links),
        "remote_count": len(remote.links),
        "local_only": [{"account_id": a, "identity_id": i, "relation": r} for a, i, r in sorted(mapped - remote_links)],
        "remote_only": [{"account_id": a, "identity_id": i, "relation": r} for a, i, r in sorted(remote_links - mapped)],
        "unmapped_local": unmapped,
    }

    # --- 分类 / 设置 ---
    for name in sorted(set(local.categories) | set(remote.categories)):
        if local.categories.get(name) != remote.categories.get(name):
            result["categories"]["changed"][name] = {
                "local": local.categories.get(name), "remote": remote.categories.get(name),
            }
    for k in sorted(set(local.settings) | set(remote.settings)):
        if local.settings.get(k, "") != remote.settings.get(k, ""):
            result["settings"]["changed"][k] = {"changed": True}

    result["history_counts"] = {
        "local": {str(k): v for k, v in sorted(local.password_history.items())},
        "remote": {str(k): v for k, v in sorted(remote.password_history.items())},
    }
    result["summary"] = _summary(result, local, remote)
    return result


def _lineage(local: Snapshot, remote: Snapshot, base: Snapshot | None) -> dict:
    def side(s: Snapshot) -> dict:
        su = s.summary or {}
        hist = su.get("edit_history") or []
        return {"rev": su.get("rev", 0), "edit_id": su.get("edit_id", ""),
                "updated_at": su.get("updated_at", ""),
                "edit_history_len": len(hist), "edit_history": hist,
                "accounts": su.get("accounts", 0), "identities": su.get("identities", 0),
                "content_hash": su.get("content_hash", "")}

    l, r = side(local), side(remote)
    if local.has_data and remote.has_data:
        relation = VaultRepository.compare_freshness(local.summary, remote.summary)
    else:
        relation = "unknown"

    if l["edit_id"] and l["edit_id"] == r["edit_id"]:
        common = l["edit_id"]
    elif l["edit_id"] and l["edit_id"] in r["edit_history"]:
        common = l["edit_id"]
    elif r["edit_id"] and r["edit_id"] in l["edit_history"]:
        common = r["edit_id"]
    else:
        rset = set(r["edit_history"])
        shared = [x for x in l["edit_history"] if x in rset]
        common = shared[-1] if shared else None

    salt_l = local.header_meta.get("salt") or ""
    salt_r = remote.header_meta.get("salt") or ""
    return {
        "relation": relation,
        "same_container_salt": bool(salt_l) and salt_l == salt_r,
        "local": l, "remote": r,
        "base": side(base) if base is not None and base.has_data else None,
        "common_ancestor_edit_id": common,
        "history_window_exhausted": bool(
            l["edit_history_len"] >= 50 and r["edit_history_len"] >= 50 and common is None
        ),
        "note": "vault_edit_history 只保留最近 50 次编辑；两库历史都满 50 条且无交集时，"
                "共同祖先已不可考，血缘判断只能退回内容哈希。",
    }


def _summary(result: dict, local: Snapshot, remote: Snapshot) -> dict:
    acc, ids, lnk = result["accounts"], result["identities"], result["links"]
    diff_fields, conflict_fields = {}, {}
    for m in acc["modified"]:
        for f in m["diff_fields"]:
            diff_fields[f] = diff_fields.get(f, 0) + 1
        for f in m["conflict_fields"]:
            conflict_fields[f] = conflict_fields.get(f, 0) + 1
    return {
        "accounts": {
            "local_total": len(local.accounts), "remote_total": len(remote.accounts),
            "paired": acc["paired_count"],
            "only_local": len(acc["only_local"]), "only_remote": len(acc["only_remote"]),
            "remote_deleted": sum(1 for a in acc["only_local"] if a.get("base_state") == "present"),
            "local_created": sum(1 for a in acc["only_local"] if a.get("base_state") == "absent"),
            "local_deleted": sum(1 for a in acc["only_remote"] if a.get("base_state") == "present"),
            "remote_created": sum(1 for a in acc["only_remote"] if a.get("base_state") == "absent"),
            "modified": len(acc["modified"]), "meta_only": len(acc["meta_only"]),
            "rename_suspected": sum(1 for m in acc["modified"] if m["key"].get("rename_suspected")),
            "conflict_accounts": sum(1 for m in acc["modified"] if m["conflict_fields"]),
        },
        "identities": {
            "only_local": len(ids["only_local"]), "only_remote": len(ids["only_remote"]),
            "modified": len(ids["modified"]),
        },
        "links": {"local_only": len(lnk["local_only"]), "remote_only": len(lnk["remote_only"]),
                  "unmapped_local": len(lnk["unmapped_local"])},
        "diff_fields_by_name": diff_fields,
        "conflict_fields_by_name": conflict_fields,
        "has_any_difference": bool(
            acc["only_local"] or acc["only_remote"] or acc["modified"]
            or ids["only_local"] or ids["only_remote"] or ids["modified"]
            or lnk["local_only"] or lnk["remote_only"] or lnk["unmapped_local"]
            or result["categories"]["changed"] or result["settings"]["changed"]
        ),
    }


# ---------------------------------------------------------------------------
# 文本渲染
# ---------------------------------------------------------------------------

def render_text(result: dict) -> str:
    labels = result.get("labels") or {"local": "本地", "remote": "远端", "base": "基线"}
    out = ["== 库文件 =="]
    for side in ("local", "remote", "base"):
        info = result["inputs"].get(side)
        if not info:
            continue
        out.append(f"  {labels.get(side, side):<6} {info['sha256'][:12]}  {info['size']:>8} B  "
                   f"{info['kind']:<13} {info['path']}")

    ln = result["lineage"]
    out += ["", "== 血缘 =="]
    out.append(f"  关系判定：{ln['relation']}（三方模式：{'是' if result['mode'] == 'three-way' else '否'}）")
    out.append(f"  本地：rev={ln['local']['rev']}  edit_id={ln['local']['edit_id'] or '-'}  "
               f"账号 {ln['local']['accounts']} / 身份 {ln['local']['identities']}  "
               f"历史 {ln['local']['edit_history_len']} 条")
    out.append(f"  远端：rev={ln['remote']['rev']}  edit_id={ln['remote']['edit_id'] or '-'}  "
               f"账号 {ln['remote']['accounts']} / 身份 {ln['remote']['identities']}  "
               f"历史 {ln['remote']['edit_history_len']} 条")
    if ln.get("base"):
        out.append(f"  基线：rev={ln['base']['rev']}  edit_id={ln['base']['edit_id'] or '-'}")
    out.append(f"  共同祖先 edit_id：{ln['common_ancestor_edit_id'] or '（无交集）'}")
    out.append(f"  容器盐相同：{'是' if ln['same_container_salt'] else '否（主密码派生源不同）'}")
    if ln["history_window_exhausted"]:
        out.append("  ⚠ 两库编辑历史都满 50 条且无交集：共同祖先已被挤出窗口，血缘只能靠内容哈希")

    s = result["summary"]
    if s.get("error"):
        out += ["", f"  {s['error']}"]
        return "\n".join(out)

    a = s["accounts"]
    out += ["", "== 总览 =="]
    out.append(f"  账号：本地 {a['local_total']} / 远端 {a['remote_total']} / 配对 {a['paired']} / "
               f"有字段差异 {a['modified']}")
    out.append(f"        仅本地有 {a['only_local']}（远端删除 {a['remote_deleted']} / 本地新建 {a['local_created']}）/ "
               f"仅远端有 {a['only_remote']}（本地删除 {a['local_deleted']} / 远端新建 {a['remote_created']}）")
    out.append(f"  身份：仅本地 {s['identities']['only_local']} / 仅远端 {s['identities']['only_remote']} / "
               f"有差异 {s['identities']['modified']}")
    out.append(f"  绑定：仅本地 {s['links']['local_only']} / 仅远端 {s['links']['remote_only']} / "
               f"无法折算 {s['links']['unmapped_local']}")
    if s["diff_fields_by_name"]:
        out.append("  差异字段分布：" + "、".join(
            f"{_FIELD_ZH.get(k, k)}×{v}" for k, v in sorted(s["diff_fields_by_name"].items())))
    if s["conflict_fields_by_name"]:
        out.append("  真冲突字段分布：" + "、".join(
            f"{_FIELD_ZH.get(k, k)}×{v}" for k, v in sorted(s["conflict_fields_by_name"].items())))
    if a["rename_suspected"]:
        out.append(f"  ⚠ 疑似改名配对 {a['rename_suspected']} 处（靠 url/备注兜底配对，请人工核对）")

    acc = result["accounts"]
    if acc["only_local"] or acc["only_remote"]:
        out += ["", "== 账号增删 =="]
        for x in acc["only_local"]:
            out.append(f"  {_side_zh(x)}：{x['platform']} / {x['username'] or '（无用户名）'}"
                       f"  分组={x['category'] or '未分类'}")
        for x in acc["only_remote"]:
            out.append(f"  {_side_zh(x)}：{x['platform']} / {x['username'] or '（无用户名）'}"
                       f"  分组={x['category'] or '未分类'}")

    if acc["modified"]:
        out += ["", "== 账号字段差异 =="]
        for m in acc["modified"]:
            k = m["key"]
            tag = "（疑似改名配对）" if k.get("rename_suspected") else ""
            out.append(f"  {k['platform']} / {k['username'] or '（无用户名）'}  "
                       f"[本地#{k['local_id']} ↔ 远端#{k['remote_id']}]{tag}")
            for f, e in sorted(m["fields"].items()):
                zh = _FIELD_ZH.get(f, f)
                st = _STATUS_ZH.get(e["status"], e["status"])
                if f in ("password", "totp", "custom_fields"):
                    out.append(f"    {zh}: {st}  指纹 {e['local_fp'] or '-'} → {e['remote_fp'] or '-'}")
                else:
                    out.append(f"    {zh}: {st}  {e['local']!r} → {e['remote']!r}")
            if m["meta"]:
                out.append(f"    元信息变化：{'、'.join(sorted(m['meta']))}（保存即变，不计入冲突）")

    ids = result["identities"]
    if ids["only_local"] or ids["only_remote"] or ids["modified"]:
        out += ["", "== 身份差异 =="]
        for x in ids["only_local"]:
            out.append(f"  {_side_zh(x)}：{x['kind']} / {x['value']}")
        for x in ids["only_remote"]:
            out.append(f"  {_side_zh(x)}：{x['kind']} / {x['value']}")
        for m in ids["modified"]:
            k = m["key"]
            out.append(f"  {k['kind']} / {k['value']}：")
            for f, e in sorted(m["fields"].items()):
                out.append(f"    {f}: {_STATUS_ZH.get(e['status'], e['status'])}  {e['local']!r} → {e['remote']!r}")

    if result["categories"]["changed"]:
        out += ["", "== 分组表与排序差异 =="]
        for name, v in result["categories"]["changed"].items():
            lv = "（未建）" if v["local"] is None else v["local"]
            rv = "（未建）" if v["remote"] is None else v["remote"]
            out.append(f"  {name or '（空）'}：排序 {lv} → {rv}")

    if result["settings"]["changed"]:
        out += ["", "== 设置差异 =="]
        for name in result["settings"]["changed"]:
            out.append(f"  {name}：两端不同")

    if not s["has_any_difference"]:
        out += ["", "结论：两端内容一致，无差异。"]
    return "\n".join(out)


# ---------------------------------------------------------------------------
# 入口
# ---------------------------------------------------------------------------

def _read_password(args) -> str | None:
    if args.no_password:
        return None
    if args.password_file:
        with open(args.password_file, "r", encoding="utf-8-sig") as f:
            return f.read().strip()
    if args.password is not None:
        return args.password
    env = os.environ.get("PWGRAPH_DIFF_PASSWORD")
    if env:
        return env
    if sys.stdin.isatty():
        import getpass
        return getpass.getpass("主密码（输入不回显）：")
    return None


def main(argv: list | None = None) -> int:
    ap = argparse.ArgumentParser(
        description="pwgraph 密码库离线对照（只读，不碰生产库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument("local", help="本地库文件副本")
    ap.add_argument("remote", help="远端（云端 / 另一台设备）库文件副本")
    ap.add_argument("--base", help="共同基线库副本；给了才能定论「谁改的 / 是否冲突」")
    ap.add_argument("--password", help="主密码（会留在 shell 历史，建议改用 --password-file 或环境变量）")
    ap.add_argument("--password-file", help="从文件读取主密码（取首行）")
    ap.add_argument("--no-password", action="store_true", help="不提供主密码，只比较容器头与字节哈希")
    ap.add_argument("--json", help="把完整结构化差异写到该路径")
    ap.add_argument("--label", action="append", default=[], metavar="SIDE=名称",
                    help="给某一端起名，如 --label local=桌面 --label remote=安卓")
    args = ap.parse_args(argv)

    labels = {"local": "本地", "remote": "远端", "base": "基线"}
    for item in args.label:
        if "=" in item:
            k, v = item.split("=", 1)
            if k in labels and v.strip():
                labels[k] = v.strip()

    try:
        password = _read_password(args)
        local = load_snapshot(labels["local"], args.local, password, header_only=args.no_password)
        remote = load_snapshot(labels["remote"], args.remote, password, header_only=args.no_password)
        base = None
        if args.base:
            base = load_snapshot(labels["base"], args.base, password, header_only=args.no_password)
    except (OSError, ValueError, PermissionError) as exc:
        print(f"对照失败：{exc}", file=sys.stderr)
        return 2

    result = diff_snapshots(local, remote, base)
    result["labels"] = labels
    print(render_text(result))

    if args.json:
        out_path = os.path.abspath(args.json)
        parent = os.path.dirname(out_path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(out_path, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        print(f"\n结构化差异已写入：{out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
