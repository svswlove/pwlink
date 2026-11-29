#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：验证 M1「跨端稳定主键与记录级版本」的迁移正确性：老库补齐 uid 后字段指纹不变、
      重跑零写入、外键 uuid 回填一致、新增记录自动带 uid、库级 vault_id/device_id 唯一。
设计初心：uid 迁移一旦写错，两端的账号会互相认错，后续合并全是脏数据。所以在动合并算法前，
          先把「迁移只补不改、幂等、外键不悬空」三件事钉死在测试里。
数据源与口径：全部在 TemporaryDirectory 内合成「M0 结构」的 PWV1 库（无 uid/device_id 列），
              不读生产 data/vault.db。
上下游调用关系：导入 security.py / vault_db.py；作为 M1 验收与后续回归门禁运行。
"""
import base64
import json
import os
import secrets
import sqlite3
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

MASTER_PW = "MigrateTest#2026"

# M0 的库结构：没有 uid / device_id / account_uid，links 没有 updated_at
M0_SCHEMA = """
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
CREATE TABLE identities(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  kind TEXT NOT NULL DEFAULT 'email',
  value TEXT NOT NULL,
  label TEXT,
  ownership TEXT NOT NULL DEFAULT 'self',
  owner_note TEXT,
  note TEXT,
  created_at TEXT,
  updated_at TEXT
);
CREATE TABLE accounts(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  platform TEXT NOT NULL,
  username TEXT,
  password_enc TEXT,
  url TEXT,
  category TEXT,
  note TEXT,
  created_at TEXT,
  updated_at TEXT,
  pinned INTEGER NOT NULL DEFAULT 0,
  totp_enc TEXT,
  custom_fields_enc TEXT
);
CREATE TABLE links(
  account_id INTEGER NOT NULL,
  identity_id INTEGER NOT NULL,
  relation TEXT NOT NULL DEFAULT 'bound',
  PRIMARY KEY(account_id, identity_id)
);
CREATE TABLE password_history(
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id INTEGER NOT NULL,
  password_enc TEXT NOT NULL,
  changed_at TEXT NOT NULL
);
CREATE TABLE categories(
  name TEXT PRIMARY KEY,
  sort_order INTEGER NOT NULL DEFAULT 0,
  created_at TEXT,
  updated_at TEXT
);
"""


class TestSyncIdentityMigration(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "legacy_vault.db")
        self.salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        self.key = security.derive(MASTER_PW, self.salt, n=security.SCRYPT_N)
        self._build_m0_vault()

    def _build_m0_vault(self):
        """手工构造一份 M0 结构、带真实业务数据与密文字段的 PWV1 库。"""
        con = sqlite3.connect(":memory:")
        con.executescript(M0_SCHEMA)
        con.execute("INSERT INTO meta(key,value) VALUES('salt',?)", (self.salt,))
        con.execute("INSERT INTO meta(key,value) VALUES('kdf_n',?)", (str(security.SCRYPT_N),))
        con.execute("INSERT INTO meta(key,value) VALUES('check',?)",
                    (security.encrypt(self.key, "vault-ok"),))
        con.execute("INSERT INTO meta(key,value) VALUES('vault_rev','7')")
        con.execute("INSERT INTO meta(key,value) VALUES('vault_edit_id','legacyedit001')")

        self.plain_pw = "Legacy-Password#1"
        self.plain_totp = "otpauth://totp/Legacy:x?secret=JBSWY3DPEHPK3PXP"
        self.plain_cf = json.dumps([{"label": "备用码", "value": "ABCD-1234", "secret": True}],
                                   ensure_ascii=False)
        con.execute(
            "INSERT INTO accounts(platform,username,password_enc,url,category,note,created_at,updated_at,pinned,totp_enc,custom_fields_enc) "
            "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            ("GitHub", "legacy_user", security.encrypt(self.key, self.plain_pw),
             "https://github.com", "开发", "老库账号", "2026-01-01", "2026-11-01T10:00:00", 1,
             security.encrypt(self.key, self.plain_totp), security.encrypt(self.key, self.plain_cf)),
        )
        con.execute("INSERT INTO accounts(platform,username,created_at,updated_at) VALUES(?,?,?,?)",
                    ("连咖啡", "", "2026-02-02", "2026-11-02T10:00:00"))
        con.execute("INSERT INTO identities(kind,value,label,ownership,created_at,updated_at) "
                    "VALUES('email','legacy@example.com','老邮箱','self','2026-01-01','2026-11-01')")
        con.execute("INSERT INTO identities(kind,value,ownership,created_at,updated_at) "
                    "VALUES('phone','13900001111','self','2026-01-01','2026-11-01')")
        con.execute("INSERT INTO links(account_id,identity_id,relation) VALUES(1,1,'bound')")
        con.execute("INSERT INTO links(account_id,identity_id,relation) VALUES(2,2,'bound')")
        con.execute("INSERT INTO password_history(account_id,password_enc,changed_at) VALUES(1,?,?)",
                    (security.encrypt(self.key, "Older-Password#0"), "2026-10-01T09:00:00"))
        con.execute("INSERT INTO categories(name,sort_order,created_at,updated_at) "
                    "VALUES('开发',0,'2026-01-01','2026-11-01')")

        sqlite_bytes = VaultRepository._serialize_mem_con(con)
        con.close()
        header_meta = {
            "salt": self.salt,
            "kdf_n": str(security.SCRYPT_N),
            "check": security.encrypt(self.key, "vault-ok"),
            "name": "迁移测试库",
        }
        blob = VaultRepository._build_pwv1_bytes(header_meta, sqlite_bytes, self.key)
        with open(self.db_path, "wb") as f:
            f.write(blob)

    def _open(self):
        repo = VaultRepository(self.db_path)
        repo.open_vault(self.key)
        return repo

    # --- 1. 老库能打开，且字段指纹一字不动 ---
    def test_migration_preserves_encrypted_field_plaintext(self):
        repo = self._open()
        try:
            self.assertEqual(repo.reveal_password(self.key, 1), self.plain_pw)
            totp = repo.get_totp(self.key, 1, include_secret=True)
            self.assertTrue(totp["has_totp"])
            self.assertEqual(totp["secret"], self.plain_totp)
            fields = repo.get_custom_fields(self.key, 1)
            self.assertEqual(fields[0]["value"], "ABCD-1234")
            with repo.connect() as con:
                # 密文本身也不该被改写（迁移不重加密）
                self.assertEqual(
                    con.execute("SELECT COUNT(*) FROM accounts WHERE password_enc IS NOT NULL").fetchone()[0], 1)
        finally:
            repo.close_vault()

    # --- 2. 补齐 uid / 外键 uuid / 库级标识 ---
    def test_migration_fills_uid_and_foreign_keys(self):
        repo = self._open()
        try:
            with repo.connect() as con:
                for table in ("accounts", "identities", "links", "categories", "password_history"):
                    rows = con.execute(f"SELECT uid FROM {table}").fetchall()
                    self.assertTrue(rows, f"{table} 应有数据")
                    for r in rows:
                        self.assertTrue((r["uid"] or "").strip(), f"{table} 存在空 uid")
                    uids = [r["uid"] for r in rows]
                    self.assertEqual(len(uids), len(set(uids)), f"{table} 的 uid 有重复")

                # 唯一索引都在
                idx = {r["name"] for r in con.execute(
                    "SELECT name FROM sqlite_master WHERE type='index' AND name LIKE 'idx_%_uid'")}
                for table in ("accounts", "identities", "links", "categories", "password_history"):
                    self.assertIn(f"idx_{table}_uid", idx)

                # 外键 uuid 必须与父表 uid 一致
                bad = con.execute(
                    "SELECT COUNT(*) AS c FROM links l "
                    "LEFT JOIN accounts a ON a.id = l.account_id "
                    "LEFT JOIN identities i ON i.id = l.identity_id "
                    "WHERE l.account_uid IS NULL OR l.identity_uid IS NULL "
                    "   OR l.account_uid != a.uid OR l.identity_uid != i.uid"
                ).fetchone()["c"]
                self.assertEqual(bad, 0, "links 的 account_uid/identity_uid 与父表 uid 不一致")

                bad_ph = con.execute(
                    "SELECT COUNT(*) AS c FROM password_history ph "
                    "LEFT JOIN accounts a ON a.id = ph.account_id "
                    "WHERE ph.account_uid IS NULL OR ph.account_uid != a.uid"
                ).fetchone()["c"]
                self.assertEqual(bad_ph, 0, "password_history.account_uid 与账号 uid 不一致")

                vault_id = con.execute("SELECT value FROM meta WHERE key='vault_id'").fetchone()
                self.assertTrue(vault_id and vault_id["value"])
                # 设备标识不进 meta：整库下发会被对方覆盖
                self.assertIsNone(con.execute("SELECT value FROM meta WHERE key='device_id'").fetchone())
                with open(repo._local_state_path(), "r", encoding="utf-8") as f:
                    state = json.load(f)
                self.assertTrue(state.get("device_id"))
                self.assertNotEqual(state["device_id"], vault_id["value"])
        finally:
            repo.close_vault()

    # --- 3. 重跑零写入 ---
    def test_second_open_is_noop(self):
        repo = self._open()
        repo.close_vault()
        with open(self.db_path, "rb") as f:
            first = f.read()

        repo = self._open()
        try:
            with repo.connect() as con:
                changed = repo._ensure_sync_identity(con)
            self.assertFalse(changed, "第二次打开时迁移逻辑仍然报告有写入")
        finally:
            repo.close_vault()
        with open(self.db_path, "rb") as f:
            second = f.read()
        self.assertEqual(first, second, "第二次打开又改写了库文件")

    # --- 4. 旧版客户端写入的记录（uid 为 NULL）会被补齐 ---
    def test_rows_without_uid_are_backfilled(self):
        repo = self._open()
        try:
            with repo.connect() as con:
                con.execute("UPDATE accounts SET uid = NULL WHERE id = 2")
                con.execute("UPDATE links SET account_uid = NULL, identity_uid = NULL")
            # 任意一次落盘后应重新补齐
            with repo.connect() as con:
                con.execute("UPDATE accounts SET note = note WHERE id = 1")
            with repo.connect() as con:
                self.assertTrue((con.execute("SELECT uid FROM accounts WHERE id=2").fetchone()["uid"] or "").strip())
                self.assertTrue((con.execute("SELECT account_uid FROM links WHERE account_id=2").fetchone()["account_uid"] or "").strip())
        finally:
            repo.close_vault()

    # --- 5. 新增记录自带 uid ---
    def test_new_records_get_uid(self):
        repo = self._open()
        try:
            aid = repo.save_account(self.key, {"platform": "NewSite", "username": "new",
                                               "password": "{{SECRET_mn3q4xha}}"})
            iid = repo.save_identity({"kind": "email", "value": "new@example.com"})
            repo.link(aid, iid)
            repo.create_category(self.key, "新分组")
            with repo.connect() as con:
                self.assertTrue((con.execute("SELECT uid FROM accounts WHERE id=?", (aid,)).fetchone()["uid"] or "").strip())
                self.assertTrue((con.execute("SELECT uid FROM identities WHERE id=?", (iid,)).fetchone()["uid"] or "").strip())
                self.assertTrue((con.execute("SELECT uid FROM categories WHERE name='新分组'").fetchone()["uid"] or "").strip())
                link = con.execute("SELECT account_uid, identity_uid FROM links WHERE account_id=? AND identity_id=?",
                                   (aid, iid)).fetchone()
                self.assertTrue(link["account_uid"] and link["identity_uid"])
        finally:
            repo.close_vault()

    # --- 7. device_id 不随整库下发被覆盖 ---
    def test_device_id_survives_whole_vault_replace(self):
        """模拟「电脑合并后整库下发覆盖手机」：库里 meta 全换，但本机 device_id 必须还是本机的。"""
        repo = self._open()
        try:
            mine = repo._load_device_id()
            with open(self.db_path, "rb") as f:
                blob = f.read()
            # 用一个「别人的库」覆盖：先造一份独立库
            other_state = os.path.join(self.tmp.name, "other_state")
            os.makedirs(other_state, exist_ok=True)
            other_path = os.path.join(other_state, "other.db")
            other = VaultRepository(other_path)
            other.open_vault(self.key)
            other.save_account(self.key, {"platform": "Other", "username": "x", "password": "{{SECRET_mn3q4xha}}"})
            their_device = other._load_device_id()
            other.close_vault()
            self.assertNotEqual(mine, their_device)

            repo.replace_with_pwv1_bytes(blob, self.key)
            self.assertEqual(repo._load_device_id(), mine, "整库替换后本机设备标识被覆盖了")
        finally:
            repo.close_vault()

    # --- 8. 主密码变更进新世代，vault_id 不变 ---
    def test_reencrypt_bumps_key_epoch_and_keeps_vault_id(self):
        """主密码两端都能改，所以世代必须可判：号加一、key_id 换新、vault_id 不动。"""
        repo = self._open()
        try:
            with repo.connect() as con:
                before = {
                    k: con.execute("SELECT value FROM meta WHERE key=?", (k,)).fetchone()["value"]
                    for k in ("key_epoch", "key_id", "vault_id")
                }
            self.assertEqual(before["key_epoch"], "1")
            self.assertTrue(before["key_id"])
            self.assertTrue(before["vault_id"])

            new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
            new_key = security.derive("NewMaster#2026", new_salt, n=security.SCRYPT_N)
            repo.reencrypt_all(self.key, new_key, {
                "salt": new_salt,
                "kdf_n": str(security.SCRYPT_N),
                "check": security.encrypt(new_key, "vault-ok"),
            })

            with repo.connect() as con:
                after = {
                    k: con.execute("SELECT value FROM meta WHERE key=?", (k,)).fetchone()["value"]
                    for k in ("key_epoch", "key_id", "vault_id")
                }
            self.assertEqual(after["key_epoch"], "2")
            self.assertNotEqual(after["key_id"], before["key_id"])
            self.assertEqual(after["vault_id"], before["vault_id"])
            # 重加密后旧密码还能用新密钥解开
            self.assertEqual(repo.reveal_password(new_key, 1), self.plain_pw)
        finally:
            repo.close_vault()

    # --- 6. 空库也能正常建 uid ---
    def test_fresh_vault_has_identity_columns(self):
        path = os.path.join(self.tmp.name, "fresh.db")
        repo = VaultRepository(path)
        repo.open_vault(self.key)
        try:
            with repo.connect() as con:
                cols = {r[1] for r in con.execute("PRAGMA table_info(accounts)")}
                self.assertIn("uid", cols)
                self.assertIn("device_id", cols)
                meta = {r["key"]: r["value"] for r in con.execute(
                    "SELECT key, value FROM meta WHERE key IN ('vault_id','key_epoch','key_id')")}
                self.assertTrue(meta.get("vault_id"))
                self.assertEqual(meta.get("key_epoch"), "1")
                self.assertTrue(meta.get("key_id"))
                # device_id 在库外，不在 meta
                self.assertFalse(con.execute("SELECT 1 FROM meta WHERE key='device_id'").fetchone())
                self.assertTrue(os.path.isfile(repo._local_state_path()))
        finally:
            repo.close_vault()


if __name__ == "__main__":
    unittest.main(verbosity=2)
