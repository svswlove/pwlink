#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：双端同步的合并计划引擎（M2）。吃「本机 / 对方 / 可选基线」三份库的只读逻辑视图，
      按 uid 匹配、逐字段做三方比对，产出一份可审计的 MergePlan；不写任何库文件。
设计初心：两端各自改过之后，必须能分清「谁改了哪个字段」，再决定哪些能自动合、哪些要交人裁决。
          三条硬约束决定了实现方式：
          ① 全程只认 uid，不碰业务键：从第一版起就不引入「按平台+用户名猜同一账号」的逻辑，
             避免合并层与业务层出现两套实体身份。
          ② 全程不读墙钟：有基线时，逐字段比较「本机 vs 基线」「对方 vs 基线」就能确定改动来源；
             时间戳只做界面提示，绝不参与先后判定。
          ③ 密文随机 nonce，同一明文两次加密密文不同：字段级比较一律用解密后的明文指纹，
             密文只作为「采用哪一边」时的搬运载体。
数据源与口径：只读用户给的库文件副本；逻辑视图的定义与 vault_db.py 的 schema 一致；
              摘要（digest）显式排除自增 id、整数外键、updated_at 与 vault_edit_history。
上下游调用关系：复用 security.py 的 derive / password_candidates 与 vault_db.VaultRepository 的
                容器解析；下游是 M3 的落地执行器与 M4 的传输层，本模块自身不写库。
"""
import base64
import hashlib
import json
import os
import sqlite3
import sys

import security
from vault_db import VaultRepository

PWV1_MAGIC = b"PWGRAPH_VAULT_V1"

PLAN_VERSION = 1

# 账号字段分两类：明文可比的、密文只给指纹的
ACCOUNT_TEXT_FIELDS = ("platform", "username", "url", "category", "note", "pinned")
ACCOUNT_SECRET_FIELDS = ("password", "totp", "custom_fields")
ACCOUNT_FIELDS = ACCOUNT_TEXT_FIELDS + ACCOUNT_SECRET_FIELDS
# 必有值、不允许被任一方静默清空
ACCOUNT_REQUIRED_FIELDS = ("platform",)

IDENTITY_TEXT_FIELDS = ("kind", "value", "label", "ownership", "owner_note", "note")
IDENTITY_FIELDS = IDENTITY_TEXT_FIELDS
IDENTITY_REQUIRED_FIELDS = ("kind", "value")

CATEGORY_FIELDS = ("sort_order",)
CATEGORY_REQUIRED_FIELDS = ("name",)

# 定论枚举
ST_LOCAL_ONLY_CHANGE = "local_only_change"
ST_REMOTE_ONLY_CHANGE = "remote_only_change"
ST_BOTH_SAME = "both_same"
ST_CONFLICT = "conflict"
ST_UNCHANGED = "unchanged"


def _fp(text: str) -> str:
    """敏感值指纹：只用于判断「是不是同一明文」，不可反推。"""
    if not text:
        return ""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def _norm(value) -> str:
    if value is None:
        return ""
    return str(value)


# ---------------------------------------------------------------------------
# 逻辑视图
# ---------------------------------------------------------------------------

class Account:
    __slots__ = ("uid", "platform", "username", "url", "category", "note", "pinned",
                 "password_enc", "totp_enc", "custom_fields_enc",
                 "password_fp", "totp_fp", "custom_fields_fp",
                 "created_at", "updated_at")

    def __init__(self, **kw):
        for name in self.__slots__:
            setattr(self, name, kw.get(name, ""))

    def field_value(self, field: str) -> str:
        if field == "password":
            return self.password_fp
        if field == "totp":
            return self.totp_fp
        if field == "custom_fields":
            return self.custom_fields_fp
        return _norm(getattr(self, field))

    def secret_enc(self, field: str) -> str:
        return {"password": self.password_enc, "totp": self.totp_enc,
                "custom_fields": self.custom_fields_enc}.get(field, "")

    def content(self) -> tuple:
        return tuple(self.field_value(f) for f in ACCOUNT_FIELDS)

    def values(self) -> dict:
        """计划下发用的字段集合：密文供 M3 搬运，指纹供摘要自洽校验。

        指纹是 sha256 前缀，不可反推明文，可以安全地进计划。
        """
        return {
            "platform": self.platform, "username": self.username, "url": self.url,
            "category": self.category, "note": self.note, "pinned": self.pinned,
            "password_enc": self.password_enc, "totp_enc": self.totp_enc,
            "custom_fields_enc": self.custom_fields_enc,
            "password_fp": self.password_fp, "totp_fp": self.totp_fp,
            "custom_fields_fp": self.custom_fields_fp,
        }

    def copy(self) -> "Account":
        return Account(**{name: getattr(self, name) for name in self.__slots__})


class Identity:
    __slots__ = ("uid", "kind", "value", "label", "ownership", "owner_note", "note",
                 "created_at", "updated_at")

    def __init__(self, **kw):
        for name in self.__slots__:
            setattr(self, name, kw.get(name, ""))

    def field_value(self, field: str) -> str:
        return _norm(getattr(self, field))

    def content(self) -> tuple:
        return tuple(self.field_value(f) for f in IDENTITY_FIELDS)

    def values(self) -> dict:
        return {name: getattr(self, name) for name in self.__slots__ if name not in ("uid",)}

    def copy(self) -> "Identity":
        return Identity(**{name: getattr(self, name) for name in self.__slots__})


class Link:
    __slots__ = ("uid", "account_uid", "identity_uid", "relation")

    def __init__(self, **kw):
        for name in self.__slots__:
            setattr(self, name, kw.get(name, ""))

    def content(self) -> tuple:
        return (self.account_uid, self.identity_uid, self.relation)

    def copy(self) -> "Link":
        return Link(**{name: getattr(self, name) for name in self.__slots__})


class Category:
    __slots__ = ("uid", "name", "sort_order")

    def __init__(self, **kw):
        for name in self.__slots__:
            setattr(self, name, kw.get(name, ""))

    def content(self) -> tuple:
        return (self.name, _norm(self.sort_order))

    def copy(self) -> "Category":
        return Category(**{name: getattr(self, name) for name in self.__slots__})


class HistoryEntry:
    __slots__ = ("uid", "account_uid", "password_enc", "password_fp", "changed_at")

    def __init__(self, **kw):
        for name in self.__slots__:
            setattr(self, name, kw.get(name, ""))

    def content(self) -> tuple:
        return (self.account_uid, self.password_fp)

    def copy(self) -> "HistoryEntry":
        return HistoryEntry(**{name: getattr(self, name) for name in self.__slots__})


class View:
    """一份库的纯逻辑视图：按 uid 索引，不含自增 id 与整数外键。"""

    __slots__ = ("label", "vault_id", "key_epoch", "key_id", "vault_rev",
                 "accounts", "identities", "links", "categories", "history")

    def __init__(self, label="", **kw):
        self.label = label
        self.vault_id = kw.get("vault_id", "")
        self.key_epoch = kw.get("key_epoch", "")
        self.key_id = kw.get("key_id", "")
        self.vault_rev = int(kw.get("vault_rev", 0) or 0)
        self.accounts = {}
        self.identities = {}
        self.links = {}
        self.categories = {}
        self.history = {}

    def copy(self) -> "View":
        out = View(self.label, vault_id=self.vault_id, key_epoch=self.key_epoch,
                   key_id=self.key_id, vault_rev=self.vault_rev)
        out.accounts = {k: v.copy() for k, v in self.accounts.items()}
        out.identities = {k: v.copy() for k, v in self.identities.items()}
        out.links = {k: v.copy() for k, v in self.links.items()}
        out.categories = {k: v.copy() for k, v in self.categories.items()}
        out.history = {k: v.copy() for k, v in self.history.items()}
        return out


# ---------------------------------------------------------------------------
# 读取
# ---------------------------------------------------------------------------

def derive_key(header_meta: dict, password: str) -> bytes | None:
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


def load_view(path: str, password: str, label: str = "") -> View:
    """把一份 PWV1 库读成逻辑视图。只读，不改源文件。"""
    with open(path, "rb") as f:
        raw = f.read()
    if raw[:len(PWV1_MAGIC)] != PWV1_MAGIC:
        raise ValueError(f"{label or path} 不是 PWGRAPH_VAULT_V1 容器")
    header_meta, nonce, ct = VaultRepository._parse_pwv1_bytes(raw)
    key = derive_key(header_meta, password)
    if key is None:
        raise PermissionError(f"{label or path} 主密码不正确")
    sqlite_bytes = security.AESGCM(key).decrypt(nonce, ct, PWV1_MAGIC)

    con = sqlite3.connect(":memory:")
    try:
        con.deserialize(VaultRepository._normalize_sqlite_bytes(sqlite_bytes))
        con.row_factory = sqlite3.Row
        return read_view_con(con, key, label or os.path.basename(path))
    finally:
        con.close()


def read_view_con(con: sqlite3.Connection, key: bytes, label: str) -> View:
    """从一个已解锁的内存 SQLite 连接读成逻辑视图；M3 校验暂存结果时复用这个入口。"""
    def meta(name: str) -> str:
        row = con.execute("SELECT value FROM meta WHERE key=?", (name,)).fetchone()
        return (row[0] or "") if row else ""

    view = View(label, vault_id=meta("vault_id"), key_epoch=meta("key_epoch"),
                key_id=meta("key_id"), vault_rev=meta("vault_rev"))

    acc_uid_by_id = {}
    for r in con.execute("SELECT * FROM accounts ORDER BY id"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        if not uid:
            raise ValueError(f"账号 id={rows.get('id')} 没有 uid，不能参与合并；先让桌面端打开一次补齐")
        acc = Account(
            uid=uid,
            platform=_norm(rows.get("platform")),
            username=_norm(rows.get("username")),
            url=_norm(rows.get("url")),
            category=_norm(rows.get("category")),
            note=_norm(rows.get("note")),
            pinned=_norm(rows.get("pinned") or 0),
            password_enc=_norm(rows.get("password_enc")),
            totp_enc=_norm(rows.get("totp_enc")),
            custom_fields_enc=_norm(rows.get("custom_fields_enc")),
            password_fp=_fp(security.decrypt(key, rows.get("password_enc")) if rows.get("password_enc") else ""),
            totp_fp=_fp(security.decrypt(key, rows.get("totp_enc")) if rows.get("totp_enc") else ""),
            custom_fields_fp=_fp(security.decrypt(key, rows.get("custom_fields_enc"))
                                 if rows.get("custom_fields_enc") else ""),
            created_at=_norm(rows.get("created_at")),
            updated_at=_norm(rows.get("updated_at")),
        )
        view.accounts[uid] = acc
        acc_uid_by_id[int(rows["id"])] = uid

    id_uid_by_id = {}
    for r in con.execute("SELECT * FROM identities ORDER BY id"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        if not uid:
            raise ValueError(f"身份 id={rows.get('id')} 没有 uid，不能参与合并")
        ident = Identity(
            uid=uid, kind=_norm(rows.get("kind")), value=_norm(rows.get("value")),
            label=_norm(rows.get("label")),
            ownership=_norm(rows.get("ownership")) or "self",
            owner_note=_norm(rows.get("owner_note")), note=_norm(rows.get("note")),
            created_at=_norm(rows.get("created_at")), updated_at=_norm(rows.get("updated_at")),
        )
        view.identities[uid] = ident
        id_uid_by_id[int(rows["id"])] = uid

    for r in con.execute("SELECT * FROM links"):
        rows = dict(r)
        aid = rows.get("account_uid") or acc_uid_by_id.get(int(rows.get("account_id") or 0), "")
        iid = rows.get("identity_uid") or id_uid_by_id.get(int(rows.get("identity_id") or 0), "")
        uid = _norm(rows.get("uid"))
        if not aid or not iid or not uid:
            continue
        view.links[(aid, iid)] = Link(uid=uid, account_uid=aid, identity_uid=iid,
                                      relation=_norm(rows.get("relation")) or "bound")

    for r in con.execute("SELECT * FROM categories"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        if not uid:
            continue
        view.categories[uid] = Category(uid=uid, name=_norm(rows.get("name")),
                                        sort_order=_norm(rows.get("sort_order") or 0))

    for r in con.execute("SELECT * FROM password_history ORDER BY id"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        aid = rows.get("account_uid") or acc_uid_by_id.get(int(rows.get("account_id") or 0), "")
        if not uid or not aid:
            continue
        view.history[uid] = HistoryEntry(
            uid=uid, account_uid=aid, password_enc=_norm(rows.get("password_enc")),
            password_fp=_fp(security.decrypt(key, rows.get("password_enc"))
                            if rows.get("password_enc") else ""),
            changed_at=_norm(rows.get("changed_at")),
        )
    return view


# ---------------------------------------------------------------------------
# 摘要
# ---------------------------------------------------------------------------

def logical_digest(view: View) -> str:
    """全库逻辑摘要：排除自增 id、整数外键、updated_at 与编辑历史，两端算出来必须一致。"""
    payload = {
        "accounts": sorted((a.uid, *a.content()) for a in view.accounts.values()),
        "identities": sorted((i.uid, *i.content()) for i in view.identities.values()),
        "links": sorted((l.uid, *l.content()) for l in view.links.values()),
        "categories": sorted((c.uid, *c.content()) for c in view.categories.values()),
        "history": sorted((h.uid, *h.content()) for h in view.history.values()),
    }
    blob = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(blob).hexdigest()


# ---------------------------------------------------------------------------
# 三方比较
# ---------------------------------------------------------------------------

def _classify(local: str, remote: str, base: str | None) -> str:
    """给一个字段的三方状态定性；base 为 None 表示无基线模式。"""
    if base is None:
        return ST_UNCHANGED if local == remote else ST_CONFLICT
    if local == remote:
        return ST_UNCHANGED if local == base else ST_BOTH_SAME
    if local == base:
        return ST_REMOTE_ONLY_CHANGE
    if remote == base:
        return ST_LOCAL_ONLY_CHANGE
    return ST_CONFLICT


def _diff_fields(local, remote, base, fields, required) -> tuple[dict, list]:
    """逐字段三方比较，返回（采用值 dict, 冲突列表）。"""
    adopted = {}
    conflicts = []
    for field in fields:
        lv = local.field_value(field)
        rv = remote.field_value(field)
        bv = base.field_value(field) if base is not None else None

        # 必填字段被任一方清空：无论对方改没改，都不许自动采纳空值
        if field in required and (not lv or not rv):
            conflicts.append({
                "kind": "required_empty", "field": field,
                "local": lv, "remote": rv, "base": bv,
            })
            continue

        status = _classify(lv, rv, bv)
        if status == ST_UNCHANGED:
            continue
        if status == ST_BOTH_SAME:
            adopted[field] = lv
            continue
        if status == ST_LOCAL_ONLY_CHANGE:
            adopted[field] = lv
            continue
        if status == ST_REMOTE_ONLY_CHANGE:
            adopted[field] = rv
            continue
        conflicts.append({
            "kind": "field", "field": field,
            "local": lv, "remote": rv, "base": bv,
        })
    return adopted, conflicts


def _entity_fingerprint(obj) -> tuple:
    return obj.content()


# ---------------------------------------------------------------------------
# 计划
# ---------------------------------------------------------------------------

def build_plan(base: View | None, local: View, remote: View,
               base_sync_id: str | None = None,
               target_sync_id: str | None = None,
               vault_id: str | None = None) -> dict:
    """生成合并计划。纯函数：不写库、不读墙钟。"""
    mode = "three-way" if base is not None else "no-base"
    conflicts = []
    operations = []

    resolved = local.copy()
    resolved.label = "resolved"

    # ---------- 账号 ----------
    all_acc = set(local.accounts) | set(remote.accounts) | set(base.accounts if base else ())
    acc_before = set(resolved.accounts)
    for uid in sorted(all_acc):
        la = local.accounts.get(uid)
        ra = remote.accounts.get(uid)
        ba = base.accounts.get(uid) if base is not None else None

        if la and ra and ba:
            adopted, field_conflicts = _diff_fields(la, ra, ba, ACCOUNT_FIELDS, ACCOUNT_REQUIRED_FIELDS)
            if field_conflicts:
                conflicts.append({"kind": "account_field", "entity": "account", "uid": uid,
                                  "platform": la.platform, "username": la.username,
                                  "fields": field_conflicts})
            merged = la.copy()
            for field, value in adopted.items():
                _apply_account_field(merged, field, value, la, ra)
            if adopted or field_conflicts:
                operations.append({
                    "op": "upsert_account", "uid": uid,
                    "source": _pick_source(adopted, la, ra),
                    "values": merged.values(),
                })
            resolved.accounts[uid] = merged
            continue

        if la and ra and not ba:
            # 无基线，或两边各自新建了同一 uid（初始化分配时可能出现）
            if la.content() == ra.content():
                resolved.accounts[uid] = la.copy()
                continue
            adopted, field_conflicts = _diff_fields(la, ra, None, ACCOUNT_FIELDS, ACCOUNT_REQUIRED_FIELDS)
            if field_conflicts:
                conflicts.append({"kind": "account_field", "entity": "account", "uid": uid,
                                  "platform": la.platform, "username": la.username,
                                  "fields": field_conflicts})
            merged = la.copy()
            for field, value in adopted.items():
                _apply_account_field(merged, field, value, la, ra)
            resolved.accounts[uid] = merged
            continue

        if la and not ra:
            # 远端没有：远端删了 或 本地新建
            if base is None:
                # 无基线模式：分不清是「本地新建」还是「远端删了」，一律交人确认
                conflicts.append({"kind": "presence", "entity": "account", "uid": uid,
                                  "platform": la.platform, "username": la.username,
                                  "only_in": "local", "options": ["keep", "drop"]})
                resolved.accounts[uid] = la.copy()
                continue
            if ba is None:
                # 有基线、但基线里没有这条 → 本地新建，直接保留
                resolved.accounts[uid] = la.copy()
                continue
            if _entity_fingerprint(la) == _entity_fingerprint(ba):
                # 本地没动、远端删了 → 传播删除（结果视图里也要真的移除，否则摘要虚高）
                operations.append({"op": "delete_account", "uid": uid, "tombstone": True,
                                    "source": "remote"})
                _drop_account(resolved, uid)
                continue
            # 删改冲突
            conflicts.append({
                "kind": "delete_modify", "entity": "account", "uid": uid,
                "platform": la.platform, "username": la.username,
                "deleted_by": "remote", "modified_by": "local",
                "options": ["confirm_delete", "keep_modified"],
            })
            resolved.accounts[uid] = la.copy()
            continue

        if ra and not la:
            if base is None:
                conflicts.append({"kind": "presence", "entity": "account", "uid": uid,
                                  "platform": ra.platform, "username": ra.username,
                                  "only_in": "remote", "options": ["keep", "drop"]})
                resolved.accounts[uid] = ra.copy()
                operations.append({"op": "upsert_account", "uid": uid, "source": "remote",
                                    "values": ra.values()})
                continue
            if ba is None:
                # 有基线、但基线里没有这条 → 远端新建
                resolved.accounts[uid] = ra.copy()
                operations.append({"op": "upsert_account", "uid": uid, "source": "remote",
                                    "values": ra.values()})
                continue
            if _entity_fingerprint(ra) == _entity_fingerprint(ba):
                operations.append({"op": "delete_account", "uid": uid, "tombstone": True,
                                    "source": "local"})
                _drop_account(resolved, uid)
                continue
            conflicts.append({
                "kind": "delete_modify", "entity": "account", "uid": uid,
                "platform": ra.platform, "username": ra.username,
                "deleted_by": "local", "modified_by": "remote",
                "options": ["confirm_delete", "keep_modified"],
            })
            resolved.accounts[uid] = ra.copy()
            continue

        # 两边都没有：基线里已删除，无事可做

    deleted_accounts = acc_before - set(resolved.accounts)

    # ---------- 身份 ----------
    all_id = set(local.identities) | set(remote.identities) | set(base.identities if base else ())
    ids_before = set(resolved.identities)
    for uid in sorted(all_id):
        li = local.identities.get(uid)
        ri = remote.identities.get(uid)
        bi = base.identities.get(uid) if base is not None else None
        _merge_simple_entity(
            uid, li, ri, bi, base is not None, IDENTITY_FIELDS, IDENTITY_REQUIRED_FIELDS,
            "identity", resolved.identities, operations, conflicts,
            {"kind": "kind", "value": "value"},
        )
    deleted_identities = ids_before - set(resolved.identities)

    # ---------- 分类 ----------
    all_cat = set(local.categories) | set(remote.categories) | set(base.categories if base else ())
    for uid in sorted(all_cat):
        lc = local.categories.get(uid)
        rc = remote.categories.get(uid)
        bc = base.categories.get(uid) if base is not None else None
        if lc and rc:
            if bc is not None and lc.content() == bc.content() and rc.content() == bc.content():
                resolved.categories[uid] = lc.copy()
                continue
            # 名字是分类的语义键：同名即同一条，保留本地 uid
            resolved.categories[uid] = lc.copy()
            if lc.name != rc.name:
                # 同一 uid 在两端名字不同：谁改的谁说了算，两边都改则冲突
                if bc is not None:
                    if lc.name == bc.name:
                        resolved.categories[uid].name = rc.name
                    elif rc.name != bc.name:
                        conflicts.append({"kind": "field", "entity": "category", "uid": uid,
                                          "field": "name", "local": lc.name,
                                          "remote": rc.name, "base": bc.name})
            continue
        if lc and not rc:
            if base is None:
                conflicts.append({"kind": "presence", "entity": "category", "uid": uid,
                                  "name": lc.name, "only_in": "local",
                                  "options": ["keep", "drop"]})
                resolved.categories[uid] = lc.copy()
                continue
            if bc is None:
                resolved.categories[uid] = lc.copy()
                continue
            if lc.content() == bc.content():
                operations.append({"op": "delete_category", "uid": uid, "tombstone": True})
                resolved.categories.pop(uid, None)
                continue
            conflicts.append({"kind": "delete_modify", "entity": "category", "uid": uid,
                              "name": lc.name, "deleted_by": "remote", "modified_by": "local",
                              "options": ["confirm_delete", "keep_modified"]})
            resolved.categories[uid] = lc.copy()
            continue
        if rc and not lc:
            if base is None:
                conflicts.append({"kind": "presence", "entity": "category", "uid": uid,
                                  "name": rc.name, "only_in": "remote",
                                  "options": ["keep", "drop"]})
                resolved.categories[uid] = rc.copy()
                operations.append({"op": "upsert_category", "uid": uid, "source": "remote",
                                    "values": {"name": rc.name, "sort_order": rc.sort_order}})
                continue
            if bc is None:
                resolved.categories[uid] = rc.copy()
                operations.append({"op": "upsert_category", "uid": uid, "source": "remote",
                                    "values": {"name": rc.name, "sort_order": rc.sort_order}})
                continue
            if rc.content() == bc.content():
                operations.append({"op": "delete_category", "uid": uid, "tombstone": True})
                resolved.categories.pop(uid, None)
                continue
            conflicts.append({"kind": "delete_modify", "entity": "category", "uid": uid,
                              "name": rc.name, "deleted_by": "local", "modified_by": "remote",
                              "options": ["confirm_delete", "keep_modified"]})
            resolved.categories[uid] = rc.copy()
            continue

    # 同名分类语义去重：两端各自新建同名分类，合并成一条（保电脑侧 uid）
    by_name = {}
    for uid, cat in resolved.categories.items():
        by_name.setdefault(cat.name, []).append(uid)
    local_cat_uids = set(local.categories)
    for name, uids in by_name.items():
        if len(uids) < 2:
            continue
        # 保留本机侧那一条（电脑是主库）；若都不在本机，保 uid 字典序最小
        ordered = sorted(uids, key=lambda u: (u not in local_cat_uids, u))
        keep = ordered[0]
        for drop in ordered[1:]:
            operations.append({"op": "merge_category_uid", "from_uid": drop,
                                "into_uid": keep, "name": name})
            resolved.categories.pop(drop, None)

    # ---------- 绑定 ----------
    all_link = set(local.links) | set(remote.links) | set(base.links if base else ())
    for key in sorted(all_link):
        ll = local.links.get(key)
        rl = remote.links.get(key)
        bl = base.links.get(key) if base is not None else None
        account_uid, identity_uid = key

        if ll and rl:
            if bl is not None and ll.content() == bl.content() and rl.content() == bl.content():
                resolved.links[key] = ll.copy()
                continue
            if bl is not None and ll.content() != bl.content() and rl.content() != bl.content() \
                    and ll.content() != rl.content():
                conflicts.append({"kind": "field", "entity": "link", "uid": ll.uid,
                                  "account_uid": account_uid, "identity_uid": identity_uid,
                                  "field": "relation", "local": ll.relation,
                                  "remote": rl.relation, "base": bl.relation})
            resolved.links[key] = ll.copy()
            continue
        if ll and not rl:
            if base is None:
                conflicts.append({"kind": "presence", "entity": "link", "uid": ll.uid,
                                  "account_uid": account_uid, "identity_uid": identity_uid,
                                  "only_in": "local", "options": ["keep", "drop"]})
                resolved.links[key] = ll.copy()
                continue
            if bl is None:
                resolved.links[key] = ll.copy()
                continue
            operations.append({"op": "delete_link", "uid": ll.uid,
                                "account_uid": account_uid, "identity_uid": identity_uid})
            resolved.links.pop(key, None)
            continue
        if rl and not ll:
            if base is None:
                conflicts.append({"kind": "presence", "entity": "link", "uid": rl.uid,
                                  "account_uid": account_uid, "identity_uid": identity_uid,
                                  "only_in": "remote", "options": ["keep", "drop"]})
                resolved.links[key] = rl.copy()
                if account_uid in resolved.accounts and identity_uid in resolved.identities:
                    operations.append({"op": "upsert_link", "uid": rl.uid,
                                        "account_uid": account_uid,
                                        "identity_uid": identity_uid,
                                        "relation": rl.relation, "source": "remote"})
                continue
            if bl is None:
                resolved.links[key] = rl.copy()
                if account_uid in resolved.accounts and identity_uid in resolved.identities:
                    operations.append({"op": "upsert_link", "uid": rl.uid,
                                        "account_uid": account_uid,
                                        "identity_uid": identity_uid,
                                        "relation": rl.relation, "source": "remote"})
                continue
            operations.append({"op": "delete_link", "uid": rl.uid,
                                "account_uid": account_uid, "identity_uid": identity_uid})
            resolved.links.pop(key, None)
            continue

    # 引用完整性：绑定两端必须都还在。
    # 若缺失的那一端是被正常传播删除的，绑定随之安静清理；否则才是真正的「引用冲突」。
    deleted_uids = {("account", u) for u in deleted_accounts} | \
                   {("identity", u) for u in deleted_identities}
    for key in list(resolved.links):
        account_uid, identity_uid = key
        missing = []
        if account_uid not in resolved.accounts:
            missing.append(("account", account_uid))
        if identity_uid not in resolved.identities:
            missing.append(("identity", identity_uid))
        if not missing:
            continue
        link = resolved.links.pop(key)
        if any(pair in deleted_uids for pair in missing):
            operations.append({"op": "delete_link", "uid": link.uid,
                                "account_uid": account_uid, "identity_uid": identity_uid})
            continue
        conflicts.append({"kind": "dangling_link", "entity": "link",
                          "uid": link.uid,
                          "account_uid": account_uid, "identity_uid": identity_uid,
                          "options": ["drop_link", "restore_parent"]})

    # 分类引用完整性：账号的 category 必须存在。
    # 判定口径：基线里这个账号挂在合法分类上、结果里却找不到该分类，才算孤儿。
    # 否则老库里账号上的自由文本（从未进过 categories 表）会被全量误报。
    known_names = {c.name for c in resolved.categories.values()}
    base_names = {c.name for c in base.categories.values()} if base is not None else set()
    for acc in resolved.accounts.values():
        if not acc.category or acc.category in known_names:
            continue
        was_known = (base is not None and acc.uid in base.accounts
                     and base.accounts[acc.uid].category in base_names)
        if was_known:
            conflicts.append({"kind": "orphan_category", "entity": "account", "uid": acc.uid,
                              "platform": acc.platform, "username": acc.username,
                              "category": acc.category,
                              "options": ["map_to_existing", "restore_category", "clear"]})

    # ---------- 密码历史（只增求并集） ----------
    # 基准必须是「本机」而不是合并结果：结果里已经包含了本轮的远端条目，拿它比会漏掉追加。
    # 账号被删则历史级联清理，不留孤儿。
    for uid in [u for u, h in resolved.history.items() if h.account_uid not in resolved.accounts]:
        resolved.history.pop(uid, None)

    seen = set()
    for h in sorted(resolved.history.values(), key=lambda x: x.uid):
        seen.add((h.account_uid, h.password_fp))
    for h in sorted(remote.history.values(), key=lambda x: x.uid):
        if h.account_uid not in resolved.accounts:
            continue
        key = (h.account_uid, h.password_fp)
        if key in seen:
            # 两端都有同一条历史，只是 uid 不同：保留本机那条
            existing = next((x for x in resolved.history.values()
                             if (x.account_uid, x.password_fp) == key), None)
            if existing is not None and existing.uid != h.uid:
                operations.append({"op": "merge_history_uid", "from_uid": h.uid,
                                    "into_uid": existing.uid, "account_uid": h.account_uid})
            continue
        seen.add(key)
        resolved.history[h.uid] = h.copy()
        operations.append({"op": "append_history", "uid": h.uid,
                            "account_uid": h.account_uid, "source": "remote",
                            "password_enc": h.password_enc, "password_fp": h.password_fp,
                            "changed_at": h.changed_at})

    # 冲突里当前密码被裁决前，先不补记；M3 在用户选定后再补
    stats = {
        "accounts_total": len(resolved.accounts),
        "identities_total": len(resolved.identities),
        "links_total": len(resolved.links),
        "categories_total": len(resolved.categories),
        "history_total": len(resolved.history),
        "conflicts": len(conflicts),
        "operations": len(operations),
    }

    inputs_digest = {
        "local": logical_digest(local),
        "remote": logical_digest(remote),
        "base": logical_digest(base) if base is not None else None,
        "mode": mode,
    }
    plan_core = {
        "version": PLAN_VERSION,
        "mode": mode,
        "vault_id": vault_id or local.vault_id,
        "base_sync_id": base_sync_id,
        "target_sync_id": target_sync_id,
        "key_epoch": local.key_epoch,
        "key_id": local.key_id,
        "inputs_digest": inputs_digest,
        "operations": operations,
        "conflicts": conflicts,
    }
    plan_core["plan_id"] = hashlib.sha256(
        json.dumps(plan_core, ensure_ascii=False, sort_keys=True,
                   separators=(",", ":")).encode("utf-8")
    ).hexdigest()[:32]
    plan_core["expected_digest"] = logical_digest(resolved)
    plan_core["stats"] = stats
    plan_core["ready"] = not conflicts
    return plan_core


def _apply_account_field(target: Account, field: str, value: str, local: Account, remote: Account):
    """把决议结果写进目标账号；密文字段需要连同来源密文一起搬。"""
    if field in ACCOUNT_SECRET_FIELDS:
        enc_attr = {"password": "password_enc", "totp": "totp_enc",
                    "custom_fields": "custom_fields_enc"}[field]
        fp_attr = {"password": "password_fp", "totp": "totp_fp",
                   "custom_fields": "custom_fields_fp"}[field]
        use_remote = remote.field_value(field) == value
        setattr(target, enc_attr, getattr(remote if use_remote else local, enc_attr))
        setattr(target, fp_attr, value)
        return
    setattr(target, field, value)


def _pick_source(adopted: dict, local: Account, remote: Account) -> str:
    """计划里注明这批值主要来自哪一端，供 M3 决定搬哪边密文。"""
    if not adopted:
        return "local"
    remote_hits = sum(1 for f in adopted if f in ACCOUNT_SECRET_FIELDS
                      and remote.field_value(f) == adopted[f])
    local_hits = sum(1 for f in adopted if f in ACCOUNT_SECRET_FIELDS
                     and local.field_value(f) == adopted[f])
    return "remote" if remote_hits > local_hits else "local"


def _drop_account(view: View, uid: str):
    """从结果视图移除账号及它的绑定与密码历史，与真实落地后的状态保持一致。"""
    view.accounts.pop(uid, None)
    for key in [k for k in view.links if k[0] == uid]:
        view.links.pop(key, None)
    for hid in [h for h, e in view.history.items() if e.account_uid == uid]:
        view.history.pop(hid, None)


def _merge_simple_entity(uid, local, remote, base, has_base, fields, required, entity_name,
                         out_map, operations, conflicts, label_fields):
    """身份这类「同一套字段、无外键」的实体，复用一套合并流程。

    has_base 表示「本次是不是三方模式」；base 表示「基线里到底有没有这条」。
    两者混淆会把「基线里没有、这一端新建」误判成「无基线模式，需要人工确认」。
    """
    labels = {k: local.field_value(v) for k, v in label_fields.items()} if local else              {k: remote.field_value(v) for k, v in label_fields.items()}

    if local and remote:
        base_entity = base if has_base else None
        if base_entity is not None and local.content() == remote.content():
            out_map[uid] = local.copy()
            return
        if base_entity is None and local.content() == remote.content():
            out_map[uid] = local.copy()
            return
        adopted, field_conflicts = _diff_fields(local, remote, base_entity, fields, required)
        if field_conflicts:
            conflicts.append({"kind": f"{entity_name}_field", "entity": entity_name, "uid": uid,
                              **labels, "fields": field_conflicts})
        merged = local.copy()
        for field, value in adopted.items():
            setattr(merged, field, value)
        out_map[uid] = merged
        if adopted and (base_entity is None or adopted):
            operations.append({"op": f"upsert_{entity_name}", "uid": uid, "source": "local",
                                "values": merged.values()})
        return

    if local and not remote:
        if not has_base:
            conflicts.append({"kind": "presence", "entity": entity_name, "uid": uid,
                              **labels, "only_in": "local", "options": ["keep", "drop"]})
            out_map[uid] = local.copy()
            return
        if base is None:
            # 有基线、但基线里没有这条 → 本地新建
            out_map[uid] = local.copy()
            return
        if _entity_fingerprint(local) == _entity_fingerprint(base):
            operations.append({"op": f"delete_{entity_name}", "uid": uid, "tombstone": True,
                                "source": "remote"})
            out_map.pop(uid, None)
            return
        conflicts.append({"kind": "delete_modify", "entity": entity_name, "uid": uid,
                          **labels, "deleted_by": "remote", "modified_by": "local",
                          "options": ["confirm_delete", "keep_modified"]})
        out_map[uid] = local.copy()
        return

    if remote and not local:
        if not has_base:
            conflicts.append({"kind": "presence", "entity": entity_name, "uid": uid,
                              **labels, "only_in": "remote", "options": ["keep", "drop"]})
            out_map[uid] = remote.copy()
            operations.append({"op": f"upsert_{entity_name}", "uid": uid, "source": "remote",
                                "values": remote.values()})
            return
        if base is None:
            out_map[uid] = remote.copy()
            operations.append({"op": f"upsert_{entity_name}", "uid": uid, "source": "remote",
                                "values": remote.values()})
            return
        if _entity_fingerprint(remote) == _entity_fingerprint(base):
            operations.append({"op": f"delete_{entity_name}", "uid": uid, "tombstone": True,
                                "source": "local"})
            out_map.pop(uid, None)
            return
        conflicts.append({"kind": "delete_modify", "entity": entity_name, "uid": uid,
                          **labels, "deleted_by": "local", "modified_by": "remote",
                          "options": ["confirm_delete", "keep_modified"]})
        out_map[uid] = remote.copy()


def simulate_apply(view: View, plan: dict) -> View:
    """在内存里把计划应用到一份视图上，返回新视图；供测试与 expected_digest 校验。"""
    out = view.copy()
    for op in plan.get("operations", []):
        kind = op.get("op")
        if kind == "upsert_account":
            uid = op["uid"]
            target = Account(uid=uid)
            for key, value in op["values"].items():
                setattr(target, key, value)
            out.accounts[uid] = target
        elif kind == "delete_account":
            out.accounts.pop(op["uid"], None)
            for key in [k for k in out.links if k[0] == op["uid"]]:
                out.links.pop(key, None)
            for hud in [u for u, h in out.history.items() if h.account_uid == op["uid"]]:
                out.history.pop(hud, None)
        elif kind == "upsert_identity":
            uid = op["uid"]
            target = out.identities.get(uid) or Identity(uid=uid)
            for key, value in op["values"].items():
                setattr(target, key, value)
            out.identities[uid] = target
        elif kind == "delete_identity":
            uid = op["uid"]
            out.identities.pop(uid, None)
            for key in [k for k in out.links if k[1] == uid]:
                out.links.pop(key, None)
        elif kind == "upsert_link":
            out.links[(op["account_uid"], op["identity_uid"])] = Link(
                uid=op["uid"], account_uid=op["account_uid"],
                identity_uid=op["identity_uid"], relation=op["relation"])
        elif kind == "delete_link":
            out.links.pop((op["account_uid"], op["identity_uid"]), None)
        elif kind == "upsert_category":
            uid = op["uid"]
            target = out.categories.get(uid) or Category(uid=uid)
            target.name = op["values"]["name"]
            target.sort_order = op["values"]["sort_order"]
            out.categories[uid] = target
        elif kind == "delete_category":
            out.categories.pop(op["uid"], None)
        elif kind == "append_history":
            uid = op["uid"]
            out.history[uid] = HistoryEntry(uid=uid, account_uid=op["account_uid"],
                                            password_enc=op.get("password_enc", ""),
                                            password_fp=op.get("password_fp", ""),
                                            changed_at=op.get("changed_at", ""))
        elif kind == "merge_category_uid":
            # 同名分类合并：丢掉重复那条，保留 into 的 uid（账号按名字引用，无需改）
            out.categories.pop(op["from_uid"], None)
        elif kind == "merge_history_uid":
            out.history.pop(op["from_uid"], None)
        elif kind == "remove_tombstone":
            continue
    return out
