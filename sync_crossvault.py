#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：一次性跨库合并——把两个 vault_id 不同、各自有真实数据的密码库并成一份。
设计初心：M2 合并引擎自始至终只认 uid，这是它的立身之本。但两台机器各自从零建库时，
          同一个账号在两边会拿到两个不同的 uid，纯 uid 合并只会得出「两边各多一条」。
          所以跨库这件事必须单独做一次「业务键配对 + uid 重映射」，做完之后再交回纯 uid 世界。
          它只在初始化阶段被调用一次，不是日常同步路径，因此允许「猜测 + 保守掉数据」。
数据源与口径：输入两份已解锁视图，输出新视图，不写盘、不读墙钟。
              配对键与 tools/vault_diff.py 一致：账号 = 平台 + 用户名，身份 = 种类 + 值，
              分类 = 名字。只有业务键完全相同才配对。
上下游调用关系：被 sync_server.py 的跨库三选一分支调用，结果交给
                sync_protocol.build_override_plan 生成覆盖计划。
"""
from __future__ import annotations

import secrets

from sync_merge import Account, Category, HistoryEntry, Identity, Link, View, _fp


def _account_key(acc: Account) -> tuple:
    return (str(acc.platform or "").strip().lower(), str(acc.username or "").strip())


def _identity_key(idn: Identity) -> tuple:
    return (str(idn.kind or "").strip().lower(), str(idn.value or "").strip())


def _new_uid(taken: set) -> str:
    while True:
        uid = secrets.token_hex(8)
        if uid not in taken:
            taken.add(uid)
            return uid


def merge_cross_vault(pc: View, phone: View) -> dict:
    """把 phone 并入 pc，返回 {view, stats, maps}。

    保留电脑侧实体与其 uid（电脑是主库）；手机独有的实体原样并入；
    手机实体的 uid 若与电脑某条撞车但业务键不同，就换一个新 uid 并做好引用重映射。
    """
    out = pc.copy()
    out.label = "cross-vault"
    used = set(out.accounts) | set(out.identities) | set(out.categories)
    stats = {"accounts_merged": 0, "accounts_added": 0, "identities_merged": 0,
             "identities_added": 0, "categories_merged": 0, "categories_added": 0,
             "links_added": 0, "history_added": 0, "remapped_uids": 0}

    # ---------- 分类：按名字配对 ----------
    cat_by_name = {c.name: c.uid for c in out.categories.values()}
    cat_map: dict[str, str] = {}
    for uid, cat in phone.categories.items():
        name = str(cat.name or "")
        if name and name in cat_by_name:
            cat_map[uid] = cat_by_name[name]
            stats["categories_merged"] += 1
            continue
        final = uid if uid not in used else _new_uid(used)
        if final != uid:
            stats["remapped_uids"] += 1
        used.add(final)
        cat_map[uid] = final
        out.categories[final] = Category(uid=final, name=name,
                                         sort_order=str(cat.sort_order or ""))
        if name:
            cat_by_name[name] = final
        stats["categories_added"] += 1

    # ---------- 身份：按 种类+值 配对 ----------
    idn_by_key = {_identity_key(i): i.uid for i in out.identities.values()}
    idn_map: dict[str, str] = {}
    for uid, idn in phone.identities.items():
        key = _identity_key(idn)
        if key != ("", "") and key in idn_by_key:
            idn_map[uid] = idn_by_key[key]
            stats["identities_merged"] += 1
            continue
        final = uid if uid not in used else _new_uid(used)
        if final != uid:
            stats["remapped_uids"] += 1
        used.add(final)
        idn_map[uid] = final
        copy = idn.copy()
        copy.uid = final
        out.identities[final] = copy
        if key != ("", ""):
            idn_by_key[key] = final
        stats["identities_added"] += 1

    # ---------- 账号：按 平台+用户名 配对 ----------
    acc_by_key = {_account_key(a): a.uid for a in out.accounts.values()}
    acc_map: dict[str, str] = {}
    for uid, acc in phone.accounts.items():
        key = _account_key(acc)
        if key != ("", "") and key in acc_by_key:
            final = acc_by_key[key]
            acc_map[uid] = final
            stats["accounts_merged"] += 1
            # 同名账号：电脑侧内容为准，只把手机侧不同的密码补进历史，不覆盖现用密码
            mine = out.accounts[final]
            if acc.password_fp and acc.password_fp != mine.password_fp:
                hid = secrets.token_hex(8)
                out.history[hid] = HistoryEntry(
                    uid=hid, account_uid=final, password_enc=acc.password_enc,
                    password_fp=acc.password_fp, changed_at=str(acc.updated_at or ""))
                stats["history_added"] += 1
            continue
        final = uid if uid not in used else _new_uid(used)
        if final != uid:
            stats["remapped_uids"] += 1
        used.add(final)
        acc_map[uid] = final
        copy = acc.copy()
        copy.uid = final
        out.accounts[final] = copy
        if key != ("", ""):
            acc_by_key[key] = final
        stats["accounts_added"] += 1

    # ---------- 绑定：重映射后按组合去重 ----------
    for key, link in phone.links.items():
        acc_uid = acc_map.get(link.account_uid)
        idn_uid = idn_map.get(link.identity_uid)
        if not acc_uid or not idn_uid:
            continue
        if acc_uid not in out.accounts or idn_uid not in out.identities:
            continue
        if (acc_uid, idn_uid) in out.links:
            continue
        final = link.uid if link.uid not in used else _new_uid(used)
        used.add(final)
        out.links[(acc_uid, idn_uid)] = Link(uid=final, account_uid=acc_uid,
                                             identity_uid=idn_uid,
                                             relation=str(link.relation or "bound"))
        stats["links_added"] += 1

    # ---------- 密码历史：按 账号 + 明文指纹 去重并集 ----------
    seen = {(h.account_uid, h.password_fp) for h in out.history.values() if h.password_fp}
    for hist in phone.history.values():
        acc_uid = acc_map.get(hist.account_uid)
        if not acc_uid or acc_uid not in out.accounts:
            continue
        key = (acc_uid, hist.password_fp)
        if not hist.password_fp or key in seen:
            continue
        seen.add(key)
        final = hist.uid if hist.uid not in used else _new_uid(used)
        used.add(final)
        out.history[final] = HistoryEntry(
            uid=final, account_uid=acc_uid, password_enc=hist.password_enc,
            password_fp=hist.password_fp, changed_at=str(hist.changed_at or ""))
        stats["history_added"] += 1

    # ---------- 收尾：清孤儿绑定与孤儿历史 ----------
    for key in [k for k in out.links
                if k[0] not in out.accounts or k[1] not in out.identities]:
        out.links.pop(key, None)
    for uid in [u for u, h in out.history.items() if h.account_uid not in out.accounts]:
        out.history.pop(uid, None)

    stats["accounts_total"] = len(out.accounts)
    stats["categories_total"] = len(out.categories)
    stats["identities_total"] = len(out.identities)
    stats["links_total"] = len(out.links)
    stats["history_total"] = len(out.history)

    return {"view": out, "stats": stats,
            "maps": {"accounts": acc_map, "identities": idn_map, "categories": cat_map}}


def same_business_key_pairs(pc: View, phone: View) -> dict:
    """只算「业务键能对上多少」，不产生任何合并结果；用于给用户看合并预览。"""
    acc_keys = {_account_key(a) for a in pc.accounts.values()}
    idn_keys = {_identity_key(i) for i in pc.identities.values()}
    cat_names = {c.name for c in pc.categories.values()}
    return {
        "accounts_matched": sum(1 for a in phone.accounts.values()
                                if _account_key(a) != ("", "") and _account_key(a) in acc_keys),
        "accounts_total": len(phone.accounts),
        "identities_matched": sum(1 for i in phone.identities.values()
                                  if _identity_key(i) != ("", "") and _identity_key(i) in idn_keys),
        "identities_total": len(phone.identities),
        "categories_matched": sum(1 for c in phone.categories.values() if c.name in cat_names),
        "categories_total": len(phone.categories),
    }
