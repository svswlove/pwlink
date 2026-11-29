#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：把 M2 产出的 MergePlan 落到库上（M3）。拆成「暂存」与「提交」两段：
      stage_apply 在内存副本里单事务应用计划、校验完整性并打包成暂存容器；
      commit_staged 先把正式库复制成滚动快照，再原子替换。
设计初心：合并是唯一会「替人丢弃改动」的动作，所以落地必须满足三条：
          ① 中途任何一步失败，正式库一个字节都不变；
          ② 明文绝不落盘——临时副本放内存，序列化后立刻加密，磁盘上只有密文；
          ③ 暂存与提交分离，M4 的两阶段提交可以直接复用同一套接口，不必重写。
数据源与口径：读正式库 → 内存副本应用 → 从副本重新解密算摘要，与计划声明的 expected_digest
              对照；摘要口径与 sync_merge.logical_digest 完全一致（排除自增 id、整数外键、
              updated_at、vault_edit_history，以及 last_applied_plan_id 与墓碑的确认字段）。
上下游调用关系：上游是 sync_merge.build_plan 产出的计划；下游是 M4 传输层与 M5 安卓端。
                不修改 M2 的逻辑，只在写盘侧实现它声明的语义。
"""
import datetime
import hashlib
import json
import os
import secrets
import sqlite3
import sys

from vault_db import VaultRepository

if os.path.dirname(os.path.abspath(__file__)) not in sys.path:
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import sync_merge  # noqa: E402


class PlanNotReady(RuntimeError):
    """计划里还有未裁决的冲突，执行器必须硬拒绝。"""


class DigestMismatch(RuntimeError):
    """当前库与计划生成时的输入不一致：库在计划生成后被改过，要求重算。"""


class ApplyFailed(RuntimeError):
    """应用或校验失败；正式库未受影响。"""


def _meta(con: sqlite3.Connection, key: str, default: str = "") -> str:
    row = con.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()
    return (row[0] or default) if row else default


def _rev(con: sqlite3.Connection) -> int:
    try:
        return int(_meta(con, "vault_rev") or 0)
    except (TypeError, ValueError):
        return 0


def _id_by_uid(con: sqlite3.Connection, table: str, uid: str) -> int | None:
    row = con.execute(f"SELECT id FROM {table} WHERE uid=?", (uid,)).fetchone()
    return int(row[0]) if row else None


def staged_path_for(db_path: str, plan_id: str) -> str:
    return os.path.join(os.path.dirname(os.path.abspath(db_path)), f".staged-{plan_id}.pwv1")


def _atomic_write(path: str, blob: bytes):
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = f"{path}.{secrets.token_hex(4)}.tmp"
    with open(tmp, "wb") as f:
        f.write(blob)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


# ---------------------------------------------------------------------------
# 暂存
# ---------------------------------------------------------------------------

def stage_apply(plan: dict, db_path: str, key: bytes) -> dict:
    """在内存副本上应用计划，校验通过后写成暂存容器。**不动正式库。**

    返回 {staged_path, plan_id, digest, skipped}。
    抛 PlanNotReady / DigestMismatch / ApplyFailed，三种情况正式库都原样未动。
    """
    if not plan.get("ready", False):
        raise PlanNotReady(f"计划还有 {len(plan.get('conflicts', []))} 条未裁决冲突，拒绝执行")

    repo = VaultRepository(db_path)
    repo.open_vault(key)  # 顺带完成 schema/uid 迁移；那是打开库的正常副作用，不属于本计划
    with repo._io_lock:
        src = repo._mem_con
        if src is None:
            raise ApplyFailed("库未解锁")

        # 幂等优先：同一 plan_id 已落地过就直接跳过。
        # 必须放在摘要校验之前——应用后库的摘要必然变，先校验会把幂等重放误报成「库被改过」。
        if _meta(src, "last_applied_plan_id") == plan["plan_id"]:
            return {"ok": True, "skipped": True, "plan_id": plan["plan_id"],
                    "staged_path": None, "digest": plan.get("expected_digest", "")}

        view_now = sync_merge.read_view_con(src, key, "current")
        digest_now = sync_merge.logical_digest(view_now)
        if digest_now != plan["inputs_digest"]["local"]:
            raise DigestMismatch(
                "当前库与生成计划时的输入不一致（库在计划生成后被改过），请重新生成计划"
            )


        work = sqlite3.connect(":memory:")
        work.isolation_level = None  # 手动控制事务，否则会和隐式 BEGIN 打架
        try:
            work.deserialize(VaultRepository._serialize_mem_con(src))
            work.row_factory = sqlite3.Row
            work.execute("PRAGMA foreign_keys=ON")
            work.execute("PRAGMA defer_foreign_keys=ON")
            device_id = repo._load_device_id()

            try:
                work.execute("BEGIN IMMEDIATE")
                _apply_operations(work, plan, device_id)
                work.execute(
                    "INSERT OR REPLACE INTO meta(key, value) VALUES('last_applied_plan_id', ?)",
                    (plan["plan_id"],),
                )
                work.execute("COMMIT")
            except Exception as exc:
                try:
                    work.execute("ROLLBACK")
                except sqlite3.Error:
                    pass
                raise ApplyFailed(f"应用计划失败：{exc}") from exc

            ic = work.execute("PRAGMA integrity_check").fetchone()[0]
            if ic != "ok":
                raise ApplyFailed(f"完整性校验未通过：{ic}")
            fk_rows = work.execute("PRAGMA foreign_key_check").fetchall()
            if fk_rows:
                raise ApplyFailed(f"外键校验未通过：{len(fk_rows)} 条悬空引用")

            work.row_factory = sqlite3.Row
            view_after = sync_merge.read_view_con(work, key, "staged")
            got = sync_merge.logical_digest(view_after)
            if got != plan["expected_digest"]:
                raise ApplyFailed(
                    "落地结果与计划声明的 expected_digest 不一致，已中止（正式库未改动）"
                )

            header_meta = VaultRepository._extract_header_meta(work)
            blob = VaultRepository._build_pwv1_bytes(
                header_meta, VaultRepository._serialize_mem_con(work), key
            )
        finally:
            work.close()
            repo.close_vault()

    target = staged_path_for(db_path, plan["plan_id"])
    _atomic_write(target, blob)
    return {"ok": True, "skipped": False, "plan_id": plan["plan_id"],
            "staged_path": target, "digest": got}


def discard_staged(staged_path: str):
    """丢弃暂存容器（用户取消或超时）。"""
    try:
        os.remove(staged_path)
    except OSError:
        pass


# ---------------------------------------------------------------------------
# 提交
# ---------------------------------------------------------------------------

def commit_staged(staged_path: str, db_path: str, snapshot_dir: str | None = None) -> dict:
    """把暂存容器换成正式库；换之前先把现行正式库存成滚动快照。"""
    if not os.path.isfile(staged_path):
        raise ApplyFailed(f"暂存文件不存在：{staged_path}")

    snapshot_dir = snapshot_dir or os.path.join(os.path.dirname(os.path.abspath(db_path)), ".sync_history")
    os.makedirs(snapshot_dir, exist_ok=True)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    snapshot = os.path.join(snapshot_dir, f"before-merge-{stamp}-{secrets.token_hex(2)}.db")
    if os.path.isfile(db_path):
        with open(db_path, "rb") as f:
            current = f.read()
        _atomic_write(snapshot, current)

    # Windows 上 os.replace 要求目标没有被占用：VaultRepository 只把库读进内存，
    # 不长期持有文件句柄，所以这里不需要额外 close；若仍有占用，异常会原样抛出、正式库不变。
    os.replace(staged_path, db_path)
    _fsync_dir(os.path.dirname(os.path.abspath(db_path)))
    _prune_snapshots(snapshot_dir, keep=5)
    return {"ok": True, "snapshot": snapshot, "db_path": os.path.abspath(db_path)}


def _fsync_dir(path: str):
    """尽力把目录项刷盘；Windows 不支持对目录 fsync，失败即忽略。"""
    try:
        fd = os.open(path, os.O_RDONLY)
    except OSError:
        return
    try:
        os.fsync(fd)
    except OSError:
        pass
    finally:
        os.close(fd)


def _prune_snapshots(snapshot_dir: str, keep: int = 5):
    entries = []
    for fn in os.listdir(snapshot_dir):
        if not fn.endswith(".db"):
            continue
        full = os.path.join(snapshot_dir, fn)
        if not os.path.isfile(full):
            continue
        entries.append((os.path.getmtime(full), full))
    entries.sort(reverse=True)
    for _mtime, full in entries[keep:]:
        try:
            os.remove(full)
        except OSError:
            pass


# ---------------------------------------------------------------------------
# 事务内应用
# ---------------------------------------------------------------------------

def _apply_operations(con: sqlite3.Connection, plan: dict, device_id: str):
    """按固定顺序写：先清子表与待删分类（释放 UNIQUE 位置），再父到子 upsert，最后删父表写墓碑。"""
    ops = plan.get("operations", [])
    by_op = {}
    for op in ops:
        by_op.setdefault(op["op"], []).append(op)

    now = datetime.datetime.now().isoformat(timespec="seconds")
    today = datetime.date.today().isoformat()

    # ---- 第一波：删子表、删待删分类、级联清历史 ----
    for op in by_op.get("delete_link", []):
        con.execute("DELETE FROM links WHERE uid=?", (op["uid"],))
    for op in by_op.get("merge_history_uid", []):
        con.execute("DELETE FROM password_history WHERE uid=?", (op["from_uid"],))
    for op in by_op.get("merge_category_uid", []):
        con.execute("DELETE FROM categories WHERE uid=?", (op["from_uid"],))
    for op in by_op.get("delete_category", []):
        con.execute("DELETE FROM categories WHERE uid=?", (op["uid"],))
    for op in by_op.get("delete_account", []):
        con.execute("DELETE FROM password_history WHERE account_uid=?", (op["uid"],))
        con.execute("DELETE FROM links WHERE account_uid=?", (op["uid"],))
    for op in by_op.get("delete_identity", []):
        con.execute("DELETE FROM links WHERE identity_uid=?", (op["uid"],))

    # ---- 第二波：父表 upsert（分类先做，账号要引用分类名）----
    for op in by_op.get("upsert_category", []):
        _upsert_category(con, op, device_id, now)
    for op in by_op.get("upsert_identity", []):
        _upsert_identity(con, op, device_id, now, today)
    for op in by_op.get("upsert_account", []):
        _upsert_account(con, op, device_id, now, today)

    # ---- 第三波：子表 upsert，按 uid 反查刚落盘的本地自增 id ----
    for op in by_op.get("upsert_link", []):
        _upsert_link(con, op, device_id, now)
    for op in by_op.get("append_history", []):
        _append_history(con, op, device_id)

    # ---- 第四波：删父表 + 墓碑 ----
    # tombstone=False 用于「整库覆盖」（跨库初始化选覆盖）：那不是删除意图，
    # 写墓碑会让下一轮同步把它当成「对方删了」而反复传播。
    rev = _rev(con)
    for op in by_op.get("delete_account", []):
        con.execute("DELETE FROM accounts WHERE uid=?", (op["uid"],))
        if op.get("tombstone", True):
            _write_tombstone(con, "account", op["uid"], device_id, rev)
    for op in by_op.get("delete_identity", []):
        con.execute("DELETE FROM identities WHERE uid=?", (op["uid"],))
        if op.get("tombstone", True):
            _write_tombstone(con, "identity", op["uid"], device_id, rev)
    for op in by_op.get("delete_category", []):
        if op.get("tombstone", True):
            _write_tombstone(con, "category", op["uid"], device_id, rev)
    for op in by_op.get("remove_tombstone", []):
        con.execute("DELETE FROM tombstones WHERE entity_type=? AND entity_uid=?",
                    (op["entity"], op["uid"]))

    # 跨库覆盖会把整库身份也换掉：vault_id 跟着目标端走，否则下次连上又判成跨库
    for mk, mv in (plan.get("meta_ops") or {}).items():
        con.execute("INSERT OR REPLACE INTO meta(key, value) VALUES(?,?)",
                    (str(mk), str(mv)))

    # 任何一次落地都推进修订号，供下一轮「本端是否改过」判断
    if ops:
        con.execute(
            "INSERT OR REPLACE INTO meta(key, value) VALUES('vault_rev', ?)",
            (str(rev + 1),),
        )


def _write_tombstone(con, entity_type: str, uid: str, device_id: str, rev: int):
    con.execute(
        "INSERT OR REPLACE INTO tombstones(entity_type, entity_uid, deleted_by, deleted_rev,"
        " acked_sync_id, acked_at) VALUES(?,?,?,?,NULL,NULL)",
        (entity_type, uid, device_id, rev),
    )


def _upsert_account(con, op: dict, device_id: str, now: str, today: str):
    uid = op["uid"]
    v = op["values"]
    row = con.execute("SELECT id FROM accounts WHERE uid=?", (uid,)).fetchone()
    if row:
        con.execute(
            "UPDATE accounts SET platform=?, username=?, url=?, category=?, note=?, pinned=?,"
            " password_enc=?, totp_enc=?, custom_fields_enc=?, device_id=?, updated_at=? WHERE id=?",
            (v.get("platform", ""), v.get("username", ""), v.get("url", ""),
             v.get("category", ""), v.get("note", ""), int(v.get("pinned") or 0),
             v.get("password_enc") or None, v.get("totp_enc") or None,
             v.get("custom_fields_enc") or None, device_id, now, int(row[0])),
        )
        return
    con.execute(
        "INSERT INTO accounts(platform, username, url, category, note, pinned, password_enc,"
        " totp_enc, custom_fields_enc, uid, device_id, created_at, updated_at)"
        " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (v.get("platform", ""), v.get("username", ""), v.get("url", ""),
         v.get("category", ""), v.get("note", ""), int(v.get("pinned") or 0),
         v.get("password_enc") or None, v.get("totp_enc") or None,
         v.get("custom_fields_enc") or None, uid, device_id, today, now),
    )


def _upsert_identity(con, op: dict, device_id: str, now: str, today: str):
    uid = op["uid"]
    v = op["values"]
    row = con.execute("SELECT id FROM identities WHERE uid=?", (uid,)).fetchone()
    if row:
        con.execute(
            "UPDATE identities SET kind=?, value=?, label=?, ownership=?, owner_note=?, note=?,"
            " device_id=?, updated_at=? WHERE id=?",
            (v.get("kind", ""), v.get("value", ""), v.get("label", ""),
             v.get("ownership") or "self", v.get("owner_note", ""), v.get("note", ""),
             device_id, now, int(row[0])),
        )
        return
    con.execute(
        "INSERT INTO identities(kind, value, label, ownership, owner_note, note, uid, device_id,"
        " created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
        (v.get("kind", ""), v.get("value", ""), v.get("label", ""),
         v.get("ownership") or "self", v.get("owner_note", ""), v.get("note", ""),
         uid, device_id, today, now),
    )


def _upsert_category(con, op: dict, device_id: str, now: str):
    uid = op["uid"]
    v = op["values"]
    name = v.get("name", "")
    row = con.execute("SELECT name FROM categories WHERE uid=?", (uid,)).fetchone()
    # 名字是主键：先把同名但不同 uid 的旧行清掉，否则 INSERT/UPDATE 会撞 UNIQUE
    con.execute("DELETE FROM categories WHERE name=? AND uid<>?", (name, uid))
    if row:
        con.execute(
            "UPDATE categories SET name=?, sort_order=?, device_id=?, updated_at=? WHERE uid=?",
            (name, int(v.get("sort_order") or 0), device_id, now, uid),
        )
        return
    con.execute(
        "INSERT INTO categories(name, sort_order, uid, device_id, created_at, updated_at)"
        " VALUES(?,?,?,?,?,?)",
        (name, int(v.get("sort_order") or 0), uid, device_id, now, now),
    )


def _upsert_link(con, op: dict, device_id: str, now: str):
    aid = _id_by_uid(con, "accounts", op["account_uid"])
    iid = _id_by_uid(con, "identities", op["identity_uid"])
    if aid is None or iid is None:
        raise ApplyFailed(
            f"绑定 {op['account_uid']}/{op['identity_uid']} 的父项在落地后不存在，已中止"
        )
    # (account_id, identity_id) 是复合主键：先删同组合的旧行，避免和别的 uid 撞
    con.execute("DELETE FROM links WHERE account_id=? AND identity_id=?", (aid, iid))
    con.execute(
        "INSERT INTO links(account_id, identity_id, relation, uid, device_id, updated_at,"
        " account_uid, identity_uid) VALUES(?,?,?,?,?,?,?,?)",
        (aid, iid, op.get("relation") or "bound", op["uid"], device_id, now,
         op["account_uid"], op["identity_uid"]),
    )


def _append_history(con, op: dict, device_id: str):
    aid = _id_by_uid(con, "accounts", op["account_uid"])
    if aid is None:
        raise ApplyFailed(f"历史条目所属账号 {op['account_uid']} 不存在，已中止")
    con.execute(
        "INSERT OR IGNORE INTO password_history(account_id, password_enc, changed_at, uid, account_uid)"
        " VALUES(?,?,?,?,?)",
        (aid, op.get("password_enc") or "", op.get("changed_at") or "",
         op["uid"], op["account_uid"]),
    )


# ---------------------------------------------------------------------------
# 便捷入口：一次跑完（M4 会用两段式）
# ---------------------------------------------------------------------------

def apply_plan(plan: dict, db_path: str, key: bytes, snapshot_dir: str | None = None) -> dict:
    staged = stage_apply(plan, db_path, key)
    if staged.get("skipped"):
        return staged
    committed = commit_staged(staged["staged_path"], db_path, snapshot_dir=snapshot_dir)
    return {**staged, **committed, "skipped": False}
