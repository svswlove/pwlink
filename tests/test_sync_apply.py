#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：验证 M3 落地层（sync_apply.py）——暂存/提交两段接口、事务内先删后增不撞 UNIQUE、
      整数外键回填、摘要失配与幂等、中途异常时正式库零字节变动。
设计初心：这一步是整条同步链里唯一真的会改写正式库的地方。出错就是丢数据或毁库，
          所以每条避坑规则都要有对应测试：唯一键撞车、外键悬空、摘要对不上、异常回滚、
          明文落盘。
数据源与口径：临时目录内合成真实 PWV1 库（不是内存视图），确保走的是完整
              「解密 → 应用 → 重新加密打包」路径；不读生产 data/vault.db。
上下游调用关系：导入 sync_merge.py（生成计划）与 sync_apply.py（落地）；
                作为 M3 验收与 M4 两阶段提交复用前的门禁。
"""
import base64
import os
import secrets
import shutil
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
import sync_apply as A  # noqa: E402
import sync_merge as M  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

MASTER_PW = "ApplyTest#2026"
PLAIN_PW = "Plain-Secret-For-M3-2026"


class ApplyTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        self.key = security.derive(MASTER_PW, self.salt, n=security.SCRYPT_N)
        self.base_path = os.path.join(self.tmp.name, "base.db")
        self._make_vault(self.base_path)
        self.local_path = self._copy("local.db")
        self.remote_path = self._copy("remote.db")

    # --- 造库 ---
    def _make_vault(self, path):
        repo = VaultRepository(path)
        repo.init_db()
        repo.open_vault(self.key)
        repo.update_meta_batch({
            "salt": self.salt,
            "kdf_n": str(security.SCRYPT_N),
            "check": security.encrypt(self.key, "vault-ok"),
            "name": "M3 测试库",
        })
        self.aid = repo.save_account(self.key, {
            "platform": "GitHub", "username": "alice", "password": PLAIN_PW,
            "category": "开发", "note": "旧备注",
        })
        self.iid = repo.save_identity({"kind": "email", "value": "alice@example.com"})
        repo.link(self.aid, self.iid)
        repo.close_vault()

    def _copy(self, name):
        dst = os.path.join(self.tmp.name, name)
        shutil.copyfile(self.base_path, dst)
        return dst

    def open_repo(self, path):
        repo = VaultRepository(path)
        repo.open_vault(self.key)
        return repo

    def view(self, path):
        return M.load_view(path, MASTER_PW, os.path.basename(path))

    def plan_from(self, local_path, remote_path, base_path=None):
        return M.build_plan(
            self.view(base_path) if base_path else None,
            self.view(local_path), self.view(remote_path),
        )

    # --- 修改副本 ---
    def edit_local_note(self, note="桌面改的"):
        repo = self.open_repo(self.local_path)
        with repo.connect() as con:
            row = con.execute("SELECT id FROM accounts WHERE uid IS NOT NULL").fetchone()
        repo.save_account(self.key, {"id": row["id"], "platform": "GitHub",
                                     "username": "alice", "category": "开发", "note": note})
        repo.close_vault()

    def add_remote_account(self, platform="GitLab", username="bob"):
        repo = self.open_repo(self.remote_path)
        repo.save_account(self.key, {"platform": platform, "username": username,
                                     "password": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "category": "开发"})
        repo.close_vault()


class TestEndToEndApply(ApplyTestBase):
    def test_stage_then_commit_lands_both_sides_changes(self):
        self.edit_local_note()
        self.add_remote_account()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        self.assertTrue(plan["ready"], plan["conflicts"])

        staged = A.stage_apply(plan, self.local_path, self.key)
        self.assertFalse(staged["skipped"])
        self.assertTrue(os.path.isfile(staged["staged_path"]))
        # 暂存文件必须是加密容器，且不含明文密码
        with open(staged["staged_path"], "rb") as f:
            blob = f.read()
        self.assertTrue(blob.startswith(b"PWGRAPH_VAULT_V1"))
        self.assertNotIn(PLAIN_PW.encode("utf-8"), blob)

        committed = A.commit_staged(staged["staged_path"], self.local_path)
        self.assertTrue(os.path.isfile(committed["snapshot"]))
        self.assertFalse(os.path.exists(staged["staged_path"]), "提交后暂存文件应被清掉")

        after = self.view(self.local_path)
        self.assertEqual(M.logical_digest(after), plan["expected_digest"])
        notes = {a.username: a.note for a in after.accounts.values()}
        self.assertEqual(notes.get("alice"), "桌面改的")
        self.assertIn("bob", notes, "远端新增的账号没有落地")

    def test_snapshot_holds_pre_merge_content(self):
        self.edit_local_note()
        before = open(self.local_path, "rb").read()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        staged = A.stage_apply(plan, self.local_path, self.key)
        committed = A.commit_staged(staged["staged_path"], self.local_path)
        with open(committed["snapshot"], "rb") as f:
            snap = f.read()
        # 快照是「提交前」的库：与提交前的字节一致
        self.assertEqual(snap, before)


class TestUniqueKeyOrdering(ApplyTestBase):
    """事务内必须先删后增，否则 categories.name / links 复合主键会撞。"""

    def test_upsert_category_replaces_row_with_same_name(self):
        repo = self.open_repo(self.local_path)
        try:
            with repo.connect() as con:
                old_uid = con.execute(
                    "SELECT uid FROM categories WHERE name='开发'").fetchone()["uid"]
                A._apply_operations(con, {"operations": [{
                    "op": "upsert_category", "uid": "new-category-uid",
                    "values": {"name": "开发", "sort_order": "9"},
                }]}, "dev-test")
                rows = con.execute("SELECT uid, name FROM categories").fetchall()
                self.assertEqual(len(rows), 1, "同名分类应只剩一条")
                self.assertEqual(rows[0]["uid"], "new-category-uid")
                self.assertNotEqual(rows[0]["uid"], old_uid)
        finally:
            repo.close_vault()

    def test_upsert_link_replaces_same_pair_with_new_uid(self):
        repo = self.open_repo(self.local_path)
        try:
            with repo.connect() as con:
                acc_uid = con.execute("SELECT uid FROM accounts LIMIT 1").fetchone()["uid"]
                ident_uid = con.execute("SELECT uid FROM identities LIMIT 1").fetchone()["uid"]
                A._apply_operations(con, {"operations": [{
                    "op": "upsert_link", "uid": "new-link-uid",
                    "account_uid": acc_uid, "identity_uid": ident_uid,
                    "relation": "bound", "source": "remote",
                }]}, "dev-test")
                rows = con.execute("SELECT uid, account_id, identity_id FROM links").fetchall()
                self.assertEqual(len(rows), 1, "同一对账号/身份应只剩一条绑定")
                self.assertEqual(rows[0]["uid"], "new-link-uid")
        finally:
            repo.close_vault()

    def test_delete_then_insert_same_name_in_one_plan(self):
        """删旧分类 + 建同名新分类在同一批次里，不能撞主键。"""
        repo = self.open_repo(self.local_path)
        try:
            with repo.connect() as con:
                old_uid = con.execute("SELECT uid FROM categories WHERE name='开发'").fetchone()["uid"]
                A._apply_operations(con, {"operations": [
                    {"op": "delete_category", "uid": old_uid, "tombstone": True},
                    {"op": "upsert_category", "uid": "fresh-uid",
                     "values": {"name": "开发", "sort_order": "0"}},
                ]}, "dev-test")
                rows = con.execute("SELECT uid, name FROM categories").fetchall()
                self.assertEqual([(r["uid"], r["name"]) for r in rows], [("fresh-uid", "开发")])
        finally:
            repo.close_vault()


class TestForeignKeyBackfill(ApplyTestBase):
    def test_links_and_history_get_integer_ids(self):
        self.add_remote_account()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        A.apply_plan(plan, self.local_path, self.key)

        repo = self.open_repo(self.local_path)
        try:
            with repo.connect() as con:
                links = con.execute(
                    "SELECT l.account_id, l.identity_id, a.uid AS auid, i.uid AS iuid,"
                    " l.account_uid, l.identity_uid FROM links l"
                    " LEFT JOIN accounts a ON a.id = l.account_id"
                    " LEFT JOIN identities i ON i.id = l.identity_id"
                ).fetchall()
                self.assertTrue(links)
                for r in links:
                    self.assertIsNotNone(r["auid"], "绑定的整数外键指向了不存在的账号")
                    self.assertIsNotNone(r["iuid"], "绑定的整数外键指向了不存在的身份")
                    self.assertEqual(r["account_uid"], r["auid"])
                    self.assertEqual(r["identity_uid"], r["iuid"])

                hist = con.execute(
                    "SELECT h.account_id, h.account_uid, a.uid FROM password_history h"
                    " LEFT JOIN accounts a ON a.id = h.account_id"
                ).fetchall()
                for r in hist:
                    self.assertIsNotNone(r["uid"], "历史记录的整数外键悬空")
                    self.assertEqual(r["account_uid"], r["uid"])
        finally:
            repo.close_vault()

    def test_graph_query_reads_relations_after_apply(self):
        """落地后现有桌面查询逻辑（build_graph_and_audit）仍能读出关联与历史。"""
        repo = self.open_repo(self.local_path)
        with repo.connect() as con:
            row = con.execute("SELECT id FROM accounts LIMIT 1").fetchone()
        repo.save_account(self.key, {"id": row["id"], "platform": "GitHub",
                                     "username": "alice", "category": "开发",
                                     "note": "改过", "password": "SecondSecret!222"})
        repo.close_vault()
        self.add_remote_account()

        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        A.apply_plan(plan, self.local_path, self.key)

        repo = self.open_repo(self.local_path)
        try:
            snap = repo.build_graph_and_audit(self.key)
            alice = next(a for a in snap["accounts"] if a["username"] == "alice")
            self.assertTrue(alice["has_password"])
            self.assertEqual(alice["history_count"], 1, "改过一次密码，历史应有 1 条")
            self.assertEqual(repo.reveal_password(self.key, alice["id"]),
                             "SecondSecret!222")
        finally:
            repo.close_vault()


class TestGuards(ApplyTestBase):
    def test_digest_mismatch_is_rejected(self):
        self.edit_local_note()
        self.add_remote_account()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)

        # 计划生成后又改了一次库
        self.edit_local_note("又改了一次")
        before = open(self.local_path, "rb").read()
        with self.assertRaises(A.DigestMismatch):
            A.stage_apply(plan, self.local_path, self.key)
        self.assertEqual(open(self.local_path, "rb").read(), before, "拒绝时正式库不能变")
        self.assertEqual([f for f in os.listdir(self.tmp.name) if f.startswith(".staged")], [])

    def test_same_plan_twice_is_idempotent(self):
        self.edit_local_note()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        first = A.stage_apply(plan, self.local_path, self.key)
        A.commit_staged(first["staged_path"], self.local_path)

        second = A.stage_apply(plan, self.local_path, self.key)
        self.assertTrue(second["skipped"])
        self.assertIsNone(second["staged_path"])
        self.assertEqual(M.logical_digest(self.view(self.local_path)), plan["expected_digest"])

    def test_not_ready_plan_is_rejected(self):
        self.edit_local_note("桌面的")
        repo = self.open_repo(self.remote_path)
        with repo.connect() as con:
            rrow = con.execute("SELECT id FROM accounts LIMIT 1").fetchone()
        repo.save_account(self.key, {"id": rrow["id"], "platform": "GitHub",
                                     "username": "alice", "category": "开发",
                                     "note": "手机的"})
        repo.close_vault()

        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        self.assertFalse(plan["ready"])
        with self.assertRaises(A.PlanNotReady):
            A.stage_apply(plan, self.local_path, self.key)

    def test_apply_failure_leaves_official_vault_untouched(self):
        self.edit_local_note()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        before = open(self.local_path, "rb").read()

        bad = dict(plan)
        bad["plan_id"] = "bad-plan-for-test"
        bad["operations"] = plan["operations"] + [{
            "op": "upsert_link", "uid": "ghost-link",
            "account_uid": "no-such-account", "identity_uid": "no-such-identity",
            "relation": "bound", "source": "remote",
        }]
        with self.assertRaises(A.ApplyFailed):
            A.stage_apply(bad, self.local_path, self.key)
        self.assertEqual(open(self.local_path, "rb").read(), before, "失败时正式库必须零改动")
        self.assertEqual([f for f in os.listdir(self.tmp.name) if f.startswith(".staged")], [])

    def test_expected_digest_mismatch_aborts(self):
        self.edit_local_note()
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        before = open(self.local_path, "rb").read()
        broken = dict(plan)
        broken["plan_id"] = "broken-digest-plan"
        broken["expected_digest"] = "0" * 64
        with self.assertRaises(A.ApplyFailed):
            A.stage_apply(broken, self.local_path, self.key)
        self.assertEqual(open(self.local_path, "rb").read(), before)

    def test_commit_without_staged_file_fails_cleanly(self):
        before = open(self.local_path, "rb").read()
        with self.assertRaises(A.ApplyFailed):
            A.commit_staged(os.path.join(self.tmp.name, "nope.pwv1"), self.local_path)
        self.assertEqual(open(self.local_path, "rb").read(), before)


class TestTombstones(ApplyTestBase):
    def test_delete_writes_tombstone_and_removes_row(self):
        # 远端删了账号，本地没动 → 传播删除 + 写墓碑
        repo = self.open_repo(self.remote_path)
        repo.delete_account(self.aid)
        repo.close_vault()

        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        self.assertTrue(plan["ready"], plan["conflicts"])
        self.assertIn("delete_account", [o["op"] for o in plan["operations"]])
        A.apply_plan(plan, self.local_path, self.key)
        repo = self.open_repo(self.local_path)
        try:
            with repo.connect() as con:
                self.assertEqual(con.execute("SELECT COUNT(*) FROM accounts").fetchone()[0], 0)
                rows = con.execute(
                    "SELECT entity_type, entity_uid, deleted_by FROM tombstones").fetchall()
                self.assertEqual(len(rows), 1)
                self.assertEqual(rows[0]["entity_type"], "account")
                self.assertTrue(rows[0]["deleted_by"])
        finally:
            repo.close_vault()

    def test_remove_tombstone_is_honoured(self):
        repo = self.open_repo(self.local_path)
        try:
            with repo.connect() as con:
                con.execute(
                    "INSERT INTO tombstones(entity_type, entity_uid, deleted_by, deleted_rev)"
                    " VALUES('account','ghost','dev',1)")
                A._apply_operations(con, {"operations": [
                    {"op": "remove_tombstone", "entity": "account", "uid": "ghost"}
                ]}, "dev-test")
                self.assertEqual(con.execute("SELECT COUNT(*) FROM tombstones").fetchone()[0], 0)
        finally:
            repo.close_vault()

    def test_last_applied_plan_id_excluded_from_digest(self):
        """last_applied_plan_id 与墓碑的确认字段都不能进摘要，否则两端永远对不齐。"""
        plan = self.plan_from(self.local_path, self.remote_path, self.base_path)
        A.apply_plan(plan, self.local_path, self.key)
        after = self.view(self.local_path)
        self.assertEqual(M.logical_digest(after), plan["expected_digest"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
