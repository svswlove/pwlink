# 职责：验证换主密码时，附件与回收站快照里的密文是否跟着换钥匙（不然「数据还在但已解不开」）。
# 设计初心：reencrypt_all 以前只重封 accounts / password_history，后加的 attachments / trash 漏在里面，
#           换完主密码附件打不开、回收站恢复出来的密码是坏密文——这类损坏不报错，只有用到时才发现。
# 数据源与口径：纯临时目录 + 虚拟样例数据（禁止真实个人账号）。

import base64
import os
import secrets
import tempfile
import unittest

import security
from vault_db import VaultRepository

MASTER_A = "MasterPwA!2026"
MASTER_B = "MasterPwB!2026"
PW_OLD = "OldPwSample!2026"
PW_NEW = "NewPwSample!2026"


class RekeyExtrasTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.repo = VaultRepository(os.path.join(self.tmp, "v.db"))
        self.salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        self.key = security.derive(MASTER_A, self.salt)
        self.repo.open_vault(self.key)
        with self.repo.connect() as con:
            self.repo.set_meta(con, "salt", self.salt)
            self.repo.set_meta(con, "check", security.encrypt(self.key, "vault-ok"))

    def tearDown(self):
        self.repo.close_vault()

    def _rekey(self):
        new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        new_key = security.derive(MASTER_B, new_salt)
        self.repo.reencrypt_all(
            self.key,
            new_key,
            {"salt": new_salt, "check": security.encrypt(new_key, "vault-ok")},
        )
        return new_key

    def test_attachment_survives_rekey(self):
        aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u1", "password": PW_OLD}
        )
        att = self.repo.add_attachment(self.key, aid, "note.txt", "text/plain", b"hello attach")
        new_key = self._rekey()
        got = self.repo.get_attachment(new_key, att["id"])
        self.assertIsNotNone(got)
        self.assertEqual(got["data"], b"hello attach")

    def test_trash_snapshot_survives_rekey(self):
        aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u2", "password": PW_OLD}
        )
        self.repo.delete_account(aid)
        trash = self.repo.list_trash()
        self.assertEqual(len(trash), 1)
        new_key = self._rekey()
        restored = self.repo.restore_trash(trash[0]["id"])
        self.assertEqual(self.repo.reveal_password(new_key, restored["id"]), PW_OLD)

    def test_trash_history_survives_rekey(self):
        aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u3", "password": PW_OLD}
        )
        self.repo.save_account(
            self.key,
            {"id": aid, "platform": "演示站", "username": "u3", "password": PW_NEW},
        )
        self.repo.delete_account(aid)
        trash = self.repo.list_trash()
        new_key = self._rekey()
        restored = self.repo.restore_trash(trash[0]["id"])
        self.assertEqual(self.repo.reveal_password(new_key, restored["id"]), PW_NEW)
        hist = self.repo.get_history(new_key, restored["id"])
        self.assertEqual(len(hist), 1)
        self.assertEqual(hist[0]["password"], PW_OLD)


if __name__ == "__main__":
    unittest.main()
