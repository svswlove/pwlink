#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：密码历史回滚的仓储层测试：回滚后当前密码变成目标历史值、原密码进历史、
      目标历史被消耗、可再退回去。

设计初心：回滚是个「拿旧值覆盖当前值」的动作，最容易出的错是历史记账失衡
          （同一串密码在列表里出现两份，或者把当前密码弄丢）。这三点必须钉死。

数据源与口径：临时目录隔离库，仅用 VaultRepository；不碰 data/vault.db、不联网。

上下游调用关系：被测 vault_db.VaultRepository.rollback_password_history（经 app.py /api/history_rollback）。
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


class HistoryRollbackTest(unittest.TestCase):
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
        self.repo.open_vault(self.key)

    def _account_with_two_history(self):
        aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u", "password": "first-pw"}
        )
        self.repo.save_account(self.key, {"id": aid, "platform": "演示站", "username": "u", "password": "second-pw"})
        self.repo.save_account(self.key, {"id": aid, "platform": "演示站", "username": "u", "password": "third-pw"})
        history = self.repo.get_history(self.key, aid)
        return aid, history

    def test_rollback_swaps_current_and_consumes_target(self):
        aid, history = self._account_with_two_history()
        self.assertEqual(self.repo.reveal_password(self.key, aid), "third-pw")
        self.assertEqual(len(history), 2)

        # 退回到最早那条（first-pw）
        target = [h for h in history if h.get("value") == "first-pw"][0]
        self.repo.rollback_password_history(aid, target["id"])

        self.assertEqual(self.repo.reveal_password(self.key, aid), "first-pw")
        after = self.repo.get_history(self.key, aid)
        values = [h.get("value") for h in after]
        self.assertIn("third-pw", values, "回滚前的当前密码要进历史，才能再退回来")
        self.assertNotIn("first-pw", values, "被回滚的那条要从历史里消耗掉")
        self.assertEqual(len(after), 2)

    def test_rollback_is_reversible(self):
        aid, history = self._account_with_two_history()
        target = [h for h in history if h.get("value") == "first-pw"][0]
        self.repo.rollback_password_history(aid, target["id"])

        # 再退回到刚才被归档的 third-pw
        now = self.repo.get_history(self.key, aid)
        back = [h for h in now if h.get("value") == "third-pw"][0]
        self.repo.rollback_password_history(aid, back["id"])
        self.assertEqual(self.repo.reveal_password(self.key, aid), "third-pw")

    def test_unknown_history_is_rejected(self):
        aid, _history = self._account_with_two_history()
        with self.assertRaises(ValueError):
            self.repo.rollback_password_history(aid, 999999)

    def test_history_of_another_account_cannot_be_used(self):
        aid, _ = self._account_with_two_history()
        other = self.repo.save_account(
            self.key, {"platform": "别的站", "username": "x", "password": "p1"}
        )
        self.repo.save_account(self.key, {"id": other, "platform": "别的站", "username": "x", "password": "p2"})
        foreign = self.repo.get_history(self.key, other)[0]
        with self.assertRaises(ValueError):
            self.repo.rollback_password_history(aid, foreign["id"])


if __name__ == "__main__":
    unittest.main()
