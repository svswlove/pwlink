#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：回收站（软删可恢复）的仓储层测试：删除进回收站、恢复账号与绑定关系、
      恢复幂等拒绝、彻底清除、容量上限、身份删除恢复。

设计初心：回收站的实现刻意「先快照再真删」，所以必须证明两件事——
          ① 删完之后同步语义没变（表里真的没了）；② 恢复能把密码历史与绑定关系一起带回来。
          这两件都不能靠读代码确认，只能跑。

数据源与口径：临时目录隔离库，仅用 VaultRepository；不碰 data/vault.db、不起服务、不联网。

上下游调用关系：被测 vault_db.VaultRepository 的 delete/list_trash/restore_trash/purge_trash。
"""
import base64
import os
import secrets
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
from vault_db import VaultRepository  # noqa: E402


class TrashTestBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = VaultRepository(os.path.join(self.tmp.name, "vault.db"))
        self.repo.init_db()
        self.salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        self.key = security.derive("Master!2026", self.salt)
        with self.repo.connect() as con:
            self.repo.set_meta(con, "salt", self.salt)
            self.repo.set_meta(con, "check", security.encrypt(self.key, "vault-ok"))
        # 显式解锁：delete_account 不接收 key，库未挂载时直接调会报 no such table
        # 注：open_vault 返回 False 表示「没有发生需要提示的变化」，不是失败
        self.repo.open_vault(self.key)

    def _make_account_with_identity(self, platform="演示站", username="me@example.com"):
        aid = self.repo.save_account(
            self.key, {"platform": platform, "username": username, "password": "Abc!12345xyz"}
        )
        iid = self.repo.save_identity({"kind": "email", "value": username})
        self.repo.link(aid, iid)
        return aid, iid


class AccountTrashTest(TrashTestBase):
    def test_delete_moves_to_trash_and_removes_from_vault(self):
        aid, _iid = self._make_account_with_identity()
        self.repo.delete_account(aid)

        rows = self.repo.list_trash()
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["entity"], "account")
        self.assertEqual(rows[0]["label"], "演示站")

        graph = self.repo.build_graph_and_audit(self.key)
        self.assertEqual(len(graph["accounts"]), 0, "删除后主库不能再有这条账号")
        self.assertEqual(len(graph["links"]), 0, "绑定关系也要一起清掉")

    def test_restore_brings_back_password_history_and_links(self):
        aid, iid = self._make_account_with_identity()
        # 改一次密码，制造一条历史
        self.repo.save_account(
            self.key,
            {"id": aid, "platform": "演示站", "username": "me@example.com", "password": "{{SECRET_j3lwz4ej}}"},
        )
        self.assertEqual(len(self.repo.get_history(self.key, aid)), 1)

        self.repo.delete_account(aid)
        trash_id = self.repo.list_trash()[0]["id"]
        result = self.repo.restore_trash(trash_id)

        self.assertEqual(result["entity"], "account")
        self.assertEqual(result["links"], 1, "绑定关系要一起回来")
        self.assertEqual(self.repo.reveal_password(self.key, result["id"]), "{{SECRET_j3lwz4ej}}")
        self.assertEqual(len(self.repo.get_history(self.key, result["id"])), 1)
        self.assertEqual(self.repo.list_trash(), [], "恢复后这条要从回收站消失")

    def test_restore_twice_is_rejected(self):
        aid, _iid = self._make_account_with_identity()
        self.repo.delete_account(aid)
        trash_id = self.repo.list_trash()[0]["id"]
        self.repo.restore_trash(trash_id)
        with self.assertRaises(ValueError):
            self.repo.restore_trash(trash_id)

    def test_purge_one_and_all(self):
        aid_a, _ = self._make_account_with_identity("站A", "a@example.com")
        aid_b, _ = self._make_account_with_identity("站B", "b@example.com")
        self.repo.delete_account(aid_a)
        self.repo.delete_account(aid_b)
        self.assertEqual(len(self.repo.list_trash()), 2)

        first = self.repo.list_trash()[0]["id"]
        self.assertEqual(self.repo.purge_trash(first), 1)
        self.assertEqual(len(self.repo.list_trash()), 1)

        self.assertEqual(self.repo.purge_trash(), 1)
        self.assertEqual(self.repo.list_trash(), [])

    def test_trash_capacity_is_capped(self):
        original = VaultRepository.TRASH_LIMIT
        VaultRepository.TRASH_LIMIT = 3
        try:
            for i in range(5):
                aid = self.repo.save_account(
                    self.key, {"platform": "站%d" % i, "username": "u%d" % i, "password": "p%d" % i}
                )
                self.repo.delete_account(aid)
            rows = self.repo.list_trash()
            self.assertEqual(len(rows), 3)
            # 先进先出：留下的是最后三条
            self.assertEqual([r["label"] for r in rows], ["站4", "站3", "站2"])
        finally:
            VaultRepository.TRASH_LIMIT = original

    def test_deleting_missing_account_is_a_noop(self):
        self.repo.delete_account(999999)
        self.assertEqual(self.repo.list_trash(), [])


    def test_restore_keeps_cross_device_uids(self):
        """恢复后 links 与 password_history 的跨端外键列不能为空——否则二次删除时快照会丢引用。"""
        aid, iid = self._make_account_with_identity()
        self.repo.save_account(
            self.key,
            {"id": aid, "platform": "演示站", "username": "me@example.com", "password": "{{SECRET_j3lwz4ej}}"},
        )
        self.repo.delete_account(aid)
        result = self.repo.restore_trash(self.repo.list_trash()[0]["id"])
        with self.repo.connect() as con:
            acc = con.execute("SELECT uid FROM accounts WHERE id=?", (result["id"],)).fetchone()
            self.assertTrue(acc["uid"], "账号必须有 uid")
            link = con.execute(
                "SELECT account_uid, identity_uid FROM links WHERE account_id=?", (result["id"],)
            ).fetchone()
            self.assertEqual(link["account_uid"], acc["uid"])
            self.assertTrue(link["identity_uid"], "绑定的身份 uid 不能丢")
            hist = con.execute(
                "SELECT account_uid FROM password_history WHERE account_id=?", (result["id"],)
            ).fetchall()
            self.assertTrue(hist, "历史应该回来了")
            for row in hist:
                self.assertEqual(row["account_uid"], acc["uid"])

    def test_restore_refreshes_updated_at(self):
        aid, _iid = self._make_account_with_identity()
        with self.repo.connect() as con:
            con.execute("UPDATE accounts SET updated_at=? WHERE id=?", ("2000-01-01T00:00:00", aid))
        self.repo.delete_account(aid)
        result = self.repo.restore_trash(self.repo.list_trash()[0]["id"])
        with self.repo.connect() as con:
            row = con.execute("SELECT updated_at FROM accounts WHERE id=?", (result["id"],)).fetchone()
        self.assertNotEqual(row["updated_at"], "2000-01-01T00:00:00", "恢复等于一次写入，时间要刷新")


    def test_restore_after_new_account_does_not_collide(self):
        """删掉一条、又新建一条之后恢复：不能撞 id，绑定要指向恢复出来的新行。"""
        aid, iid = self._make_account_with_identity("旧站", "old@example.com")
        self.repo.delete_account(aid)
        new_aid = self.repo.save_account(
            self.key, {"platform": "新站", "username": "new@example.com", "password": "pw-new"}
        )
        result = self.repo.restore_trash(self.repo.list_trash()[0]["id"])
        self.assertNotEqual(result["id"], new_aid, "恢复必须是新行，不能覆盖别人")
        self.assertEqual(result["links"], 1)
        graph = self.repo.build_graph_and_audit(self.key)
        platforms = sorted(a["platform"] for a in graph["accounts"])
        self.assertEqual(platforms, ["新站", "旧站"])
        with self.repo.connect() as con:
            link = con.execute(
                "SELECT identity_uid FROM links WHERE account_id=?", (result["id"],)
            ).fetchone()
        self.assertTrue(link["identity_uid"], "绑定要挂在恢复出来的新行上")


class IdentityTrashTest(TrashTestBase):
    def test_delete_identity_and_restore(self):
        aid, iid = self._make_account_with_identity()
        self.repo.delete_identity(iid)

        rows = self.repo.list_trash()
        self.assertEqual(rows[0]["entity"], "identity")
        self.assertEqual(rows[0]["label"], "me@example.com")
        with self.repo.connect() as con:
            self.assertEqual(con.execute("SELECT COUNT(*) FROM identities").fetchone()[0], 0)

        result = self.repo.restore_trash(rows[0]["id"])
        self.assertEqual(result["entity"], "identity")
        self.assertEqual(result["links"], 1, "绑定要挂回原来的账号")
        graph = self.repo.build_graph_and_audit(self.key)
        self.assertEqual(len(graph["identities"]), 1)
        self.assertEqual(len(graph["links"]), 1)

    def test_restore_skips_links_to_deleted_account(self):
        aid, iid = self._make_account_with_identity()
        self.repo.delete_identity(iid)
        self.repo.delete_account(aid)
        ident_trash = [r for r in self.repo.list_trash() if r["entity"] == "identity"][0]
        result = self.repo.restore_trash(ident_trash["id"])
        self.assertEqual(result["links"], 0, "账号已经没了，绑定就只能跳过")


if __name__ == "__main__":
    unittest.main()
