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
from vault_db import CorruptedVaultRows, VaultRepository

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

    def test_corrupted_attachment_aborts_rekey_and_keeps_vault(self):
        """一条解不开的附件必须让整次改密取消，且库一行不改（旧钥匙仍可开）。"""
        aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u4", "password": PW_OLD}
        )
        # 往附件表塞一条根本不是合法密文的垃圾（模拟旧版本漏表留下的死数据）
        with self.repo.connect() as con:
            con.execute(
                "INSERT INTO attachments(account_id, name, mime, size, data_enc, created_at) "
                "VALUES(?,?,?,?,?,?)",
                (aid, "bad.txt", "text/plain", 5, b"garbage-not-cipher", "2026-01-01T00:00:00"),
            )

        new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        new_key = security.derive(MASTER_B, new_salt)
        with self.assertRaises(CorruptedVaultRows) as ctx:
            self.repo.reencrypt_all(
                self.key,
                new_key,
                {"salt": new_salt, "check": security.encrypt(new_key, "vault-ok")},
            )
        self.assertEqual(1, len(ctx.exception.rows))
        self.assertEqual("attachments", ctx.exception.rows[0][0])

        # 库还是旧钥匙的：原密码能读出来，说明真的整批回滚了（不是改了一半）
        self.assertEqual(self.repo.reveal_password(self.key, aid), PW_OLD)

    def test_purge_corrupted_then_rekey_succeeds(self):
        """用户确认删掉坏行后，改密应当顺利放行，且库里不再留死密文。"""
        aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u5", "password": PW_OLD}
        )
        good = self.repo.add_attachment(self.key, aid, "ok.txt", "text/plain", b"keep me")
        with self.repo.connect() as con:
            cur = con.execute(
                "INSERT INTO attachments(account_id, name, mime, size, data_enc, created_at) "
                "VALUES(?,?,?,?,?,?)",
                (aid, "bad.txt", "text/plain", 5, b"garbage-not-cipher", "2026-01-01T00:00:00"),
            )
            bad_id = int(cur.lastrowid)

        new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        new_key = security.derive(MASTER_B, new_salt)
        self.repo.reencrypt_all(
            self.key,
            new_key,
            {"salt": new_salt, "check": security.encrypt(new_key, "vault-ok")},
            purge_corrupted={"attachments": [bad_id]},
        )

        # 好的附件跟着换了钥匙，坏的被删掉了
        got = self.repo.get_attachment(new_key, good["id"])
        self.assertEqual(got["data"], b"keep me")
        self.assertIsNone(self.repo.get_attachment(new_key, bad_id))
        self.assertEqual(self.repo.reveal_password(new_key, aid), PW_OLD)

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
