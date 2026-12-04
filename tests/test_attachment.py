#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：加密附件的仓储层测试：写入后能原样取回、密文不是明文、三条体积/数量上限
      都会说话、删账号时附件一并清掉。

设计初心：附件是唯一往库里灌二进制的入口，三件事必须钉死——
          ① 库里的 data_enc 不能是明文；② 超限要报人话而不是静默截断；
          ③ 删账号不能把附件留成孤儿（它不进回收站）。

数据源与口径：临时目录隔离库，仅用 VaultRepository；不碰 data/vault.db、不联网。

上下游调用关系：被测 vault_db.VaultRepository 的 add/list/get/delete_attachment。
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


class AttachmentTest(unittest.TestCase):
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
        self.aid = self.repo.save_account(
            self.key, {"platform": "演示站", "username": "u", "password": "pw"}
        )

    def test_roundtrip(self):
        payload = b"-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n"
        created = self.repo.add_attachment(
            self.key, self.aid, "私钥.txt", "text/plain", payload
        )
        self.assertEqual(created["size"], len(payload))

        items = self.repo.list_attachments(self.aid)
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "私钥.txt")
        self.assertNotIn("data", items[0], "列表不该带密文")

        got = self.repo.get_attachment(self.key, created["id"])
        self.assertEqual(got["data"], payload)
        self.assertEqual(got["mime"], "text/plain")

    def test_stored_blob_is_not_plaintext(self):
        payload = b"super-secret-content"
        created = self.repo.add_attachment(self.key, self.aid, "a.txt", "text/plain", payload)
        with self.repo.connect() as con:
            blob = con.execute(
                "SELECT data_enc FROM attachments WHERE id=?", (created["id"],)
            ).fetchone()[0]
        self.assertNotIn(payload, bytes(blob), "库里不能出现明文")
        self.assertGreater(len(blob), len(payload), "密文应带 nonce 且比明文长")

    def test_single_file_limit(self):
        too_big = b"x" * (VaultRepository.ATTACH_MAX_BYTES + 1)
        with self.assertRaises(ValueError) as ctx:
            self.repo.add_attachment(self.key, self.aid, "big.bin", "", too_big)
        self.assertIn("MB", str(ctx.exception))

    def test_per_account_count_limit(self):
        for i in range(VaultRepository.ATTACH_MAX_PER_ACCOUNT):
            self.repo.add_attachment(self.key, self.aid, "f%d.txt" % i, "text/plain", b"x")
        with self.assertRaises(ValueError) as ctx:
            self.repo.add_attachment(self.key, self.aid, "over.txt", "text/plain", b"x")
        self.assertIn("最多", str(ctx.exception))

    def test_total_size_limit(self):
        original = VaultRepository.ATTACH_MAX_TOTAL_BYTES
        VaultRepository.ATTACH_MAX_TOTAL_BYTES = 10
        try:
            self.repo.add_attachment(self.key, self.aid, "a.txt", "text/plain", b"12345")
            with self.assertRaises(ValueError) as ctx:
                self.repo.add_attachment(self.key, self.aid, "b.txt", "text/plain", b"123456")
            self.assertIn("总量", str(ctx.exception))
        finally:
            VaultRepository.ATTACH_MAX_TOTAL_BYTES = original

    def test_empty_and_unnamed_are_rejected(self):
        with self.assertRaises(ValueError):
            self.repo.add_attachment(self.key, self.aid, "", "text/plain", b"x")
        with self.assertRaises(ValueError):
            self.repo.add_attachment(self.key, self.aid, "a.txt", "text/plain", b"")

    def test_unknown_account_is_rejected(self):
        with self.assertRaises(ValueError):
            self.repo.add_attachment(self.key, 999999, "a.txt", "text/plain", b"x")

    def test_delete_attachment(self):
        created = self.repo.add_attachment(self.key, self.aid, "a.txt", "text/plain", b"x")
        self.assertTrue(self.repo.delete_attachment(created["id"]))
        self.assertEqual(self.repo.list_attachments(self.aid), [])
        self.assertIsNone(self.repo.get_attachment(self.key, created["id"]))

    def test_deleting_account_removes_its_attachments(self):
        self.repo.add_attachment(self.key, self.aid, "a.txt", "text/plain", b"x")
        self.repo.delete_account(self.aid)
        with self.repo.connect() as con:
            left = con.execute("SELECT COUNT(*) FROM attachments").fetchone()[0]
        self.assertEqual(left, 0, "附件不进回收站，删账号必须一并清掉")


if __name__ == "__main__":
    unittest.main()
