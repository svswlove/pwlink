#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：双端同步的合并计划引擎（M2）。吃「本机 / 对方 / 可选基线」三份库的只读逻辑视图，
      按 uid 匹配、逐字段做三方比对，产出一份可审计的 MergePlan；不写任何库文件。
"""
import hashlib
import json
import os
import sqlite3

import security
from vault_db import VaultRepository

PWV1_MAGIC = b"PWGRAPH_VAULT_V1"
PLAN_VERSION = 1

ACCOUNT_TEXT_FIELDS = ("platform", "username", "url", "category", "note", "pinned")
ACCOUNT_SECRET_FIELDS = ("password", "totp", "custom_fields")
ACCOUNT_FIELDS = ACCOUNT_TEXT_FIELDS + ACCOUNT_SECRET_FIELDS
ACCOUNT_REQUIRED_FIELDS = ("platform",)

IDENTITY_TEXT_FIELDS = ("kind", "value", "label", "ownership", "owner_note", "note")
IDENTITY_FIELDS = IDENTITY_TEXT_FIELDS
IDENTITY_REQUIRED_FIELDS = ("kind", "value")

CATEGORY_FIELDS = ("name", "sort_order")
CATEGORY_REQUIRED_FIELDS = ("name",)

LINK_FIELDS = ("relation",)

ST_LOCAL_ONLY_CHANGE = "local_only_change"
ST_REMOTE_ONLY_CHANGE = "remote_only_change"
ST_BOTH_SAME = "both_same"
ST_CONFLICT = "conflict"
ST_UNCHANGED = "unchanged"

_SECRET_ENC_ATTR = {"password": "password_enc", "totp": "totp_enc", "custom_fields": "custom_fields_enc"}
_SECRET_FP_ATTR = {"password": "password_fp", "totp": "totp_fp", "custom_fields": "custom_fields_fp"}


def _fp(text: str) -> str:
    """敏感值指纹：只用于判断「是不是同一明文」，不可反推。"""
    if not text:
        return ""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def _norm(value) -> str:
    return "" if value is None else str(value)


# ---------------------------------------------------------------------------
# 逻辑视图
# ---------------------------------------------------------------------------

class _SlotEntity:
    __slots__ = ()

    def __init__(self, **kw):
        for name in self.__slots__:
            setattr(self, name, kw.get(name, ""))

    def field_value(self, field: str) -> str:
        return _norm(getattr(self, field))

    def copy(self):
        return type(self)(**{name: getattr(self, name) for name in self.__slots__})


class Account(_SlotEntity):
    __slots__ = ("uid", "platform", "username", "url", "category", "note", "pinned",
                 "password_enc", "totp_enc", "custom_fields_enc",
                 "password_fp", "totp_fp", "custom_fields_fp",
                 "created_at", "updated_at")

    def field_value(self, field: str) -> str:
        fp_attr = _SECRET_FP_ATTR.get(field)
        return getattr(self, fp_attr) if fp_attr else _norm(getattr(self, field))

    def secret_enc(self, field: str) -> str:
        enc_attr = _SECRET_ENC_ATTR.get(field)
        return getattr(self, enc_attr) if enc_attr else ""

    def content(self) -> tuple:
        return tuple(self.field_value(f) for f in ACCOUNT_FIELDS)

    def values(self) -> dict:
        return {
            "platform": self.platform, "username": self.username, "url": self.url,
            "category": self.category, "note": self.note, "pinned": self.pinned,
            "password_enc": self.password_enc, "totp_enc": self.totp_enc,
            "custom_fields_enc": self.custom_fields_enc,
            "password_fp": self.password_fp, "totp_fp": self.totp_fp,
            "custom_fields_fp": self.custom_fields_fp,
        }


class Identity(_SlotEntity):
    __slots__ = ("uid", "kind", "value", "label", "ownership", "owner_note", "note",
                 "created_at", "updated_at")

    def content(self) -> tuple:
        return tuple(self.field_value(f) for f in IDENTITY_FIELDS)

    def values(self) -> dict:
        return {name: getattr(self, name) for name in self.__slots__ if name != "uid"}


class Link(_SlotEntity):
    __slots__ = ("uid", "account_uid", "identity_uid", "relation")

    def content(self) -> tuple:
        return (self.account_uid, self.identity_uid, self.relation)

    def values(self) -> dict:
        return {"account_uid": self.account_uid, "identity_uid": self.identity_uid,
                "relation": self.relation}


class Category(_SlotEntity):
    __slots__ = ("uid", "name", "sort_order")

    def content(self) -> tuple:
        return (self.name, _norm(self.sort_order))

    def values(self) -> dict:
        return {"name": self.name, "sort_order": self.sort_order}


class HistoryEntry(_SlotEntity):
    __slots__ = ("uid", "account_uid", "password_enc", "password_fp", "changed_at")

    def content(self) -> tuple:
        return (self.account_uid, self.password_fp)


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
# 读取与摘要
# ---------------------------------------------------------------------------

def derive_key(header_meta: dict, password: str) -> bytes | None:
    salt = header_meta.get("salt") or ""
    check = header_meta.get("check") or ""
    if not salt or not check:
        return None
    kdf_n = security.parse_kdf_n(header_meta.get("kdf_n"))
    seen = set()
    for base in (password, password.strip()):
        for cand in security.password_candidates(base):
            if cand in seen:
                continue
            seen.add(cand)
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
    return view_from_sqlite_bytes(sqlite_bytes, key, label or os.path.basename(path))


def view_from_sqlite_bytes(sqlite_bytes: bytes, key: bytes, label: str) -> View:
    con = sqlite3.connect(":memory:")
    try:
        con.deserialize(VaultRepository._normalize_sqlite_bytes(sqlite_bytes))
        con.row_factory = sqlite3.Row
        return read_view_con(con, key, label)
    finally:
        con.close()


def read_view_con(con: sqlite3.Connection, key: bytes, label: str) -> View:
    """从一个已解锁的内存 SQLite 连接读成逻辑视图。"""
    def meta(name: str) -> str:
        row = con.execute("SELECT value FROM meta WHERE key=?", (name,)).fetchone()
        return (row[0] or "") if row else ""

    view = View(label, vault_id=meta("vault_id"), key_epoch=meta("key_epoch"),
                key_id=meta("key_id"), vault_rev=meta("vault_rev"))
    dec = lambda blob: security.decrypt(key, blob) if blob else ""

    acc_uid_by_id = {}
    for r in con.execute("SELECT * FROM accounts ORDER BY id"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        if not uid:
            raise ValueError(f"账号 id={rows.get('id')} 没有 uid，不能参与合并；先让桌面端打开一次补齐")
        pw_enc = _norm(rows.get("password_enc"))
        totp_enc = _norm(rows.get("totp_enc"))
        cf_enc = _norm(rows.get("custom_fields_enc"))
        view.accounts[uid] = Account(
            uid=uid,
            platform=_norm(rows.get("platform")),
            username=_norm(rows.get("username")),
            url=_norm(rows.get("url")),
            category=_norm(rows.get("category")),
            note=_norm(rows.get("note")),
            pinned=_norm(rows.get("pinned") or 0),
            password_enc=pw_enc, totp_enc=totp_enc, custom_fields_enc=cf_enc,
            password_fp=_fp(dec(pw_enc)),
            totp_fp=_fp(dec(totp_enc)),
            custom_fields_fp=_fp(dec(cf_enc)),
            created_at=_norm(rows.get("created_at")),
            updated_at=_norm(rows.get("updated_at")),
        )
        acc_uid_by_id[int(rows["id"])] = uid

    id_uid_by_id = {}
    for r in con.execute("SELECT * FROM identities ORDER BY id"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        if not uid:
            raise ValueError(f"身份 id={rows.get('id')} 没有 uid，不能参与合并")
        view.identities[uid] = Identity(
            uid=uid, kind=_norm(rows.get("kind")), value=_norm(rows.get("value")),
            label=_norm(rows.get("label")),
            ownership=_norm(rows.get("ownership")) or "self",
            owner_note=_norm(rows.get("owner_note")), note=_norm(rows.get("note")),
            created_at=_norm(rows.get("created_at")), updated_at=_norm(rows.get("updated_at")),
        )
        id_uid_by_id[int(rows["id"])] = uid

    for r in con.execute("SELECT * FROM links"):
        rows = dict(r)
        aid = rows.get("account_uid") or acc_uid_by_id.get(int(rows.get("account_id") or 0), "")
        iid = rows.get("identity_uid") or id_uid_by_id.get(int(rows.get("identity_id") or 0), "")
        uid = _norm(rows.get("uid"))
        if aid and iid and uid:
            view.links[(aid, iid)] = Link(uid=uid, account_uid=aid, identity_uid=iid,
                                          relation=_norm(rows.get("relation")) or "bound")

    for r in con.execute("SELECT * FROM categories"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        if uid:
            view.categories[uid] = Category(uid=uid, name=_norm(rows.get("name")),
                                            sort_order=_norm(rows.get("sort_order") or 0))

    for r in con.execute("SELECT * FROM password_history ORDER BY id"):
        rows = dict(r)
        uid = _norm(rows.get("uid"))
        aid = rows.get("account_uid") or acc_uid_by_id.get(int(rows.get("account_id") or 0), "")
        if not uid or not aid:
            continue
        pw_enc = _norm(rows.get("password_enc"))
        view.history[uid] = HistoryEntry(
            uid=uid, account_uid=aid, password_enc=pw_enc,
            password_fp=_fp(dec(pw_enc)),
            changed_at=_norm(rows.get("changed_at")),
        )
    return view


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
# 三方比较与计划构建
# ---------------------------------------------------------------------------

def _classify(local: str, remote: str, base: str | None) -> str:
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
    adopted = {}
    conflicts = []
    for field in fields:
        lv = local.field_value(field)
        rv = remote.field_value(field)
        bv = base.field_value(field) if base is not None else None

        if field in required and (not lv or not rv):
            conflicts.append({"kind": "required_empty", "field": field,
                              "local": lv, "remote": rv, "base": bv})
            continue

        status = _classify(lv, rv, bv)
        if status == ST_UNCHANGED:
            continue
        if status in (ST_BOTH_SAME, ST_LOCAL_ONLY_CHANGE):
            adopted[field] = lv
        elif status == ST_REMOTE_ONLY_CHANGE:
            adopted[field] = rv
        else:
            conflicts.append({"kind": "field", "field": field,
                              "local": lv, "remote": rv, "base": bv})
    return adopted, conflicts


def _apply_account_field(target: Account, field: str, value: str, local: Account, remote: Account):
    if field in ACCOUNT_SECRET_FIELDS:
        use_remote = remote.field_value(field) == value
        src = remote if use_remote else local
        setattr(target, _SECRET_ENC_ATTR[field], getattr(src, _SECRET_ENC_ATTR[field]))
        setattr(target, _SECRET_FP_ATTR[field], value)
        return
    setattr(target, field, value)


def _pick_source(adopted: dict, local: Account, remote: Account) -> str:
    if not adopted:
        return "local"
    remote_hits = sum(1 for f in adopted if f in ACCOUNT_SECRET_FIELDS and remote.field_value(f) == adopted[f])
    local_hits = sum(1 for f in adopted if f in ACCOUNT_SECRET_FIELDS and local.field_value(f) == adopted[f])
    return "remote" if remote_hits > local_hits else "local"


def _drop_account(view: View, uid: str):
    """从结果视图移除账号及它的绑定与密码历史。"""
    view.accounts.pop(uid, None)
    for key in [k for k in view.links if k[0] == uid]:
        view.links.pop(key, None)
    for hid in [h for h, e in view.history.items() if e.account_uid == uid]:
        view.history.pop(hid, None)


def _merge_absent_entity(
    key, local_item, remote_item, base_item, has_base: bool, entity_name: str,
    out_map: dict, operations: list, conflicts: list,
    labels: dict, on_delete_local=None, allow_delete_modify: bool = True,
    emit_upsert_if=None,
):
    """统一处理「只在一端存在」的三方逻辑（account / identity / category / link 共用）。"""
    if local_item and not remote_item:
        if not has_base:
            conflicts.append({"kind": "presence", "entity": entity_name, "uid": local_item.uid,
                              **labels, "only_in": "local", "options": ["keep", "drop"]})
            out_map[key] = local_item.copy()
            return
        if base_item is None:
            out_map[key] = local_item.copy()
            return
        if not allow_delete_modify or local_item.content() == base_item.content():
            op = {"op": f"delete_{entity_name}", "uid": local_item.uid}
            if entity_name == "link":
                op.update({"account_uid": key[0], "identity_uid": key[1]})
            else:
                op["tombstone"] = True
                if entity_name != "category":
                    op["source"] = "remote"
            operations.append(op)
            if on_delete_local:
                on_delete_local(key)
            else:
                out_map.pop(key, None)
            return
        conflicts.append({
            "kind": "delete_modify", "entity": entity_name, "uid": local_item.uid,
            **labels, "deleted_by": "remote", "modified_by": "local",
            "options": ["confirm_delete", "keep_modified"],
        })
        out_map[key] = local_item.copy()
        return

    if remote_item and not local_item:
        if not has_base:
            conflicts.append({"kind": "presence", "entity": entity_name, "uid": remote_item.uid,
                              **labels, "only_in": "remote", "options": ["keep", "drop"]})
            out_map[key] = remote_item.copy()
            if emit_upsert_if is None or emit_upsert_if(key):
                op = {"op": f"upsert_{entity_name}", "uid": remote_item.uid, "source": "remote"}
                if entity_name == "link":
                    op.update(remote_item.values())
                else:
                    op["values"] = remote_item.values()
                operations.append(op)
            return
        if base_item is None:
            out_map[key] = remote_item.copy()
            if emit_upsert_if is None or emit_upsert_if(key):
                op = {"op": f"upsert_{entity_name}", "uid": remote_item.uid, "source": "remote"}
                if entity_name == "link":
                    op.update(remote_item.values())
                else:
                    op["values"] = remote_item.values()
                operations.append(op)
            return
        if not allow_delete_modify or remote_item.content() == base_item.content():
            op = {"op": f"delete_{entity_name}", "uid": remote_item.uid}
            if entity_name == "link":
                op.update({"account_uid": key[0], "identity_uid": key[1]})
            else:
                op["tombstone"] = True
                if entity_name != "category":
                    op["source"] = "local"
            operations.append(op)
            out_map.pop(key, None)
            return
        conflicts.append({
            "kind": "delete_modify", "entity": entity_name, "uid": remote_item.uid,
            **labels, "deleted_by": "local", "modified_by": "remote",
            "options": ["confirm_delete", "keep_modified"],
        })
        out_map[key] = remote_item.copy()


def build_plan(base: View | None, local: View, remote: View,
               base_sync_id: str | None = None,
               target_sync_id: str | None = None,
               vault_id: str | None = None,
               local_digest: str | None = None,
               remote_digest: str | None = None,
               base_digest: str | None = None) -> dict:
    """生成合并计划。纯函数：不写库、不读墙钟。"""
    has_base = base is not None
    mode = "three-way" if has_base else "no-base"
    conflicts: list[dict] = []
    operations: list[dict] = []

    resolved = local.copy()
    resolved.label = "resolved"

    # 预建反向索引，消除删除账号时的 O(D*(L+H)) 线性扫描
    links_by_acc: dict[str, list[tuple[str, str]]] = {}
    for k in resolved.links:
        links_by_acc.setdefault(k[0], []).append(k)
    hist_by_acc: dict[str, list[str]] = {}
    for hid, he in resolved.history.items():
        hist_by_acc.setdefault(he.account_uid, []).append(hid)

    def _drop_acc_fast(uid: str):
        resolved.accounts.pop(uid, None)
        for lk in links_by_acc.pop(uid, ()):
            resolved.links.pop(lk, None)
        for hid in hist_by_acc.pop(uid, ()):
            resolved.history.pop(hid, None)

    # ---------- 账号 ----------
    all_acc = set(local.accounts) | set(remote.accounts) | set(base.accounts if has_base else ())
    acc_before = set(resolved.accounts)
    for uid in sorted(all_acc):
        la = local.accounts.get(uid)
        ra = remote.accounts.get(uid)
        ba = base.accounts.get(uid) if has_base else None
        if la and ra:
            base_acc = ba if has_base else None
            if la.content() == ra.content() and (base_acc is None or la.content() == base_acc.content()):
                resolved.accounts[uid] = la.copy()
                continue
            adopted, field_conflicts = _diff_fields(la, ra, base_acc, ACCOUNT_FIELDS, ACCOUNT_REQUIRED_FIELDS)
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
        else:
            ref = la or ra
            _merge_absent_entity(
                uid, la, ra, ba, has_base, "account", resolved.accounts, operations, conflicts,
                {"platform": ref.platform, "username": ref.username} if ref else {},
                on_delete_local=_drop_acc_fast,
            )
    deleted_accounts = acc_before - set(resolved.accounts)

    # ---------- 身份 ----------
    all_id = set(local.identities) | set(remote.identities) | set(base.identities if has_base else ())
    ids_before = set(resolved.identities)
    for uid in sorted(all_id):
        li = local.identities.get(uid)
        ri = remote.identities.get(uid)
        bi = base.identities.get(uid) if has_base else None
        if li and ri:
            base_idn = bi if has_base else None
            if li.content() == ri.content():
                resolved.identities[uid] = li.copy()
                continue
            adopted, field_conflicts = _diff_fields(li, ri, base_idn, IDENTITY_FIELDS, IDENTITY_REQUIRED_FIELDS)
            if field_conflicts:
                conflicts.append({"kind": "identity_field", "entity": "identity", "uid": uid,
                                  "identity_kind": li.kind, "value": li.value, "fields": field_conflicts})
            merged = li.copy()
            for field, value in adopted.items():
                setattr(merged, field, value)
            resolved.identities[uid] = merged
            if adopted or field_conflicts:
                operations.append({"op": "upsert_identity", "uid": uid, "source": "local",
                                   "values": merged.values()})
        else:
            ref = li or ri
            lbl = {"kind": ref.kind, "value": ref.value} if ref else {}
            _merge_absent_entity(uid, li, ri, bi, has_base, "identity",
                                 resolved.identities, operations, conflicts, lbl)
    deleted_identities = ids_before - set(resolved.identities)

    # ---------- 分类 ----------
    all_cat = set(local.categories) | set(remote.categories) | set(base.categories if has_base else ())
    for uid in sorted(all_cat):
        lc = local.categories.get(uid)
        rc = remote.categories.get(uid)
        bc = base.categories.get(uid) if has_base else None
        if lc and rc:
            base_cat = bc if has_base else None
            if base_cat is not None and lc.content() == base_cat.content() and rc.content() == base_cat.content():
                resolved.categories[uid] = lc.copy()
                continue
            merged = lc.copy()
            cat_changed = False
            if lc.name != rc.name:
                if base_cat is not None:
                    if lc.name == base_cat.name:
                        merged.name = rc.name
                        cat_changed = True
                    elif rc.name != base_cat.name:
                        conflicts.append({"kind": "field", "entity": "category", "uid": uid,
                                          "field": "name", "local": lc.name,
                                          "remote": rc.name, "base": base_cat.name})
                else:
                    conflicts.append({"kind": "field", "entity": "category", "uid": uid,
                                      "field": "name", "local": lc.name,
                                      "remote": rc.name, "base": None})
            if _norm(lc.sort_order) != _norm(rc.sort_order):
                if base_cat is not None and _norm(lc.sort_order) == _norm(base_cat.sort_order):
                    merged.sort_order = rc.sort_order
                    cat_changed = True
                elif base_cat is None or _norm(rc.sort_order) != _norm(base_cat.sort_order):
                    if base_cat is None or _norm(lc.sort_order) != _norm(base_cat.sort_order):
                        conflicts.append({"kind": "field", "entity": "category", "uid": uid,
                                          "field": "sort_order", "local": _norm(lc.sort_order),
                                          "remote": _norm(rc.sort_order),
                                          "base": _norm(base_cat.sort_order) if base_cat else None})
            resolved.categories[uid] = merged
            if cat_changed:
                operations.append({"op": "upsert_category", "uid": uid, "source": "remote",
                                   "values": merged.values()})
        else:
            ref = lc or rc
            _merge_absent_entity(uid, lc, rc, bc, has_base, "category",
                                 resolved.categories, operations, conflicts,
                                 {"name": ref.name} if ref else {})

    # 同名分类语义去重
    by_name: dict[str, list[str]] = {}
    for uid, cat in resolved.categories.items():
        by_name.setdefault(cat.name, []).append(uid)
    local_cat_uids = set(local.categories)
    for name, uids in by_name.items():
        if len(uids) < 2:
            continue
        ordered = sorted(uids, key=lambda u: (u not in local_cat_uids, u))
        keep = ordered[0]
        for drop in ordered[1:]:
            operations.append({"op": "merge_category_uid", "from_uid": drop,
                               "into_uid": keep, "name": name})
            resolved.categories.pop(drop, None)

    # ---------- 绑定 ----------
    all_link = set(local.links) | set(remote.links) | set(base.links if has_base else ())
    for key in sorted(all_link):
        ll = local.links.get(key)
        rl = remote.links.get(key)
        bl = base.links.get(key) if has_base else None
        account_uid, identity_uid = key
        if ll and rl:
            base_lnk = bl if has_base else None
            if base_lnk is not None and ll.content() == base_lnk.content() and rl.content() == base_lnk.content():
                resolved.links[key] = ll.copy()
                continue
            merged = ll.copy()
            lnk_changed = False
            if ll.relation != rl.relation:
                if base_lnk is not None:
                    if ll.relation == base_lnk.relation:
                        merged.relation = rl.relation
                        lnk_changed = True
                    elif rl.relation != base_lnk.relation:
                        conflicts.append({"kind": "field", "entity": "link", "uid": ll.uid,
                                          "account_uid": account_uid, "identity_uid": identity_uid,
                                          "field": "relation", "local": ll.relation,
                                          "remote": rl.relation, "base": base_lnk.relation})
                else:
                    conflicts.append({"kind": "field", "entity": "link", "uid": ll.uid,
                                      "account_uid": account_uid, "identity_uid": identity_uid,
                                      "field": "relation", "local": ll.relation,
                                      "remote": rl.relation, "base": None})
            resolved.links[key] = merged
            if lnk_changed and account_uid in resolved.accounts and identity_uid in resolved.identities:
                operations.append({"op": "upsert_link", "uid": merged.uid, **merged.values(),
                                   "source": "remote"})
        else:
            _merge_absent_entity(
                key, ll, rl, bl, has_base, "link",
                resolved.links, operations, conflicts,
                {"account_uid": account_uid, "identity_uid": identity_uid},
                allow_delete_modify=False,
                emit_upsert_if=lambda k: k[0] in resolved.accounts and k[1] in resolved.identities,
            )

    # 引用完整性：绑定两端必须都还在
    deleted_uids = {("account", u) for u in deleted_accounts} | {("identity", u) for u in deleted_identities}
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
        else:
            conflicts.append({"kind": "dangling_link", "entity": "link", "uid": link.uid,
                              "account_uid": account_uid, "identity_uid": identity_uid,
                              "options": ["drop_link", "restore_parent"]})

    # 分类引用完整性
    known_names = {c.name for c in resolved.categories.values()}
    base_names = {c.name for c in base.categories.values()} if has_base else set()
    for acc in resolved.accounts.values():
        if not acc.category or acc.category in known_names:
            continue
        if has_base and acc.uid in base.accounts and base.accounts[acc.uid].category in base_names:
            conflicts.append({"kind": "orphan_category", "entity": "account", "uid": acc.uid,
                              "platform": acc.platform, "username": acc.username,
                              "category": acc.category,
                              "options": ["map_to_existing", "restore_category", "clear"]})

    # ---------- 密码历史（O(H) 只增求并集） ----------
    for uid in [u for u, h in resolved.history.items() if h.account_uid not in resolved.accounts]:
        resolved.history.pop(uid, None)

    seen_uid: dict[tuple[str, str], str] = {}
    for h in sorted(resolved.history.values(), key=lambda x: x.uid):
        seen_uid.setdefault((h.account_uid, h.password_fp), h.uid)
    for h in sorted(remote.history.values(), key=lambda x: x.uid):
        if h.account_uid not in resolved.accounts:
            continue
        key = (h.account_uid, h.password_fp)
        existing_uid = seen_uid.get(key)
        if existing_uid is not None:
            if existing_uid != h.uid:
                operations.append({"op": "merge_history_uid", "from_uid": h.uid,
                                   "into_uid": existing_uid, "account_uid": h.account_uid})
            continue
        seen_uid[key] = h.uid
        resolved.history[h.uid] = h.copy()
        operations.append({"op": "append_history", "uid": h.uid,
                           "account_uid": h.account_uid, "source": "remote",
                           "password_enc": h.password_enc, "password_fp": h.password_fp,
                           "changed_at": h.changed_at})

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
        "local": local_digest if local_digest is not None else logical_digest(local),
        "remote": remote_digest if remote_digest is not None else logical_digest(remote),
        "base": (base_digest if base_digest is not None else logical_digest(base)) if has_base else None,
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


def simulate_apply(view: View, plan: dict) -> View:
    """在内存里把计划应用到一份视图上，返回新视图；供测试与 expected_digest 校验。"""
    out = view.copy()
    for op in plan.get("operations", []):
        kind = op.get("op")
        if kind == "upsert_account":
            target = Account(uid=op["uid"])
            for k, v in op["values"].items():
                setattr(target, k, v)
            out.accounts[op["uid"]] = target
        elif kind == "delete_account":
            _drop_account(out, op["uid"])
        elif kind == "upsert_identity":
            uid = op["uid"]
            target = out.identities.get(uid) or Identity(uid=uid)
            for k, v in op["values"].items():
                setattr(target, k, v)
            out.identities[uid] = target
        elif kind == "delete_identity":
            uid = op["uid"]
            out.identities.pop(uid, None)
            for k in [k for k in out.links if k[1] == uid]:
                out.links.pop(k, None)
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
            out.history[uid] = HistoryEntry(
                uid=uid, account_uid=op["account_uid"],
                password_enc=op.get("password_enc", ""),
                password_fp=op.get("password_fp", ""),
                changed_at=op.get("changed_at", ""))
        elif kind == "merge_category_uid":
            out.categories.pop(op["from_uid"], None)
        elif kind == "merge_history_uid":
            out.history.pop(op["from_uid"], None)
    return out
