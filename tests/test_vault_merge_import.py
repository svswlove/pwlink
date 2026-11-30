#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：桌面端「合并另一个库文件」(/api/import_vault_merge) 的端到端回归——
      同钥匙直接合、异钥匙给对密码也能合、异钥匙不给/给错密码必须 401 且当前库不动、
      非 PWV1 文件必须 400。
设计初心：手机忘主密码后，把手机那份库文件拿到电脑合并是唯一能保住未同步数据的路；
          它必须「不覆盖、不丢」，任何失败都要让当前库原样不动，所以按真实 HTTP 请求锁死契约。
数据源与口径：每个用例独立临时目录与独立端口；外来库用 VaultRepository 在临时目录现造，
              全部走 /api/*，不触碰生产 data/vault.db。
上下游调用关系：导入仓库根目录 app.py；被 CI 的 pytest 门禁执行。
"""
import base64
import http.cookiejar
import importlib
import json
import os
import secrets
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

HTTP_TIMEOUT = 60

MASTER_A = "MergeTest#2026a"
MASTER_B = "PhoneVault#2026b"
PW_ALICE = "Alice-Old-Pw-1"
PW_BOB = "Bob-Pw-2"
PW_CAROL = "Carol-Pw-3"
PW_DAVE = "Dave-Pw-4"


class TestVaultMergeImport(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "merge_test.db")
        self.db_path = os.environ["PWGRAPH_DB_PATH"]
        os.environ["PWGRAPH_PORT"] = "0"
        os.environ["PWGRAPH_NO_OPEN"] = "1"
        if "app" in sys.modules:
            self.app_mod = importlib.reload(sys.modules["app"])
        else:
            import app as app_mod
            self.app_mod = app_mod

        self.app_mod.REPO.init_db()
        self.httpd = self.app_mod.Server(("127.0.0.1", 0), self.app_mod.Handler)
        self.port = self.httpd.server_address[1]
        self.app_mod.SERVER_PORT = self.port
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self._stop_server)
        self.token = ""
        self._status()

    def _stop_server(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        for key in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(key, None)

    # ---------- HTTP 夹具 ----------
    def _req(self, path, body=None, method=None):
        data = None if body is None else json.dumps(body).encode("utf-8")
        headers = {"Host": f"127.0.0.1:{self.port}"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        if self.token:
            headers["X-PWGraph-Token"] = self.token
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}",
            data=data,
            headers=headers,
            method=method or ("POST" if data is not None else "GET"),
        )
        try:
            with self.opener.open(req, timeout=HTTP_TIMEOUT) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8") or "{}")
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.loads(e.read().decode("utf-8") or "{}")

    def _status(self):
        code, st = self._req("/api/status")
        self.assertEqual(code, 200)
        self.token = st.get("csrf_token") or self.token
        return st

    def _init(self):
        code, res = self._req("/api/init", {"master": MASTER_A, "quick": "1234"})
        self.assertEqual(code, 200, res)
        self._status()

    def _add_account(self, platform, username, password):
        code, res = self._req("/api/account", {
            "platform": platform, "username": username, "password": password,
        })
        self.assertEqual(code, 200, res)
        return res["id"]

    def _accounts(self):
        code, res = self._req("/api/graph")
        self.assertEqual(code, 200, res)
        return res.get("accounts") or []

    def _by_username(self, username):
        for acc in self._accounts():
            if acc.get("username") == username:
                return acc
        return None

    def _current_salt(self):
        with self.app_mod.REPO.connect() as con:
            salt = self.app_mod.REPO.get_meta(con, "salt")
            kdf_n = security.parse_kdf_n(self.app_mod.REPO.get_meta(con, "kdf_n"))
        return salt, kdf_n

    # ---------- 造外来库 ----------
    def _foreign_bytes(self, master, accounts, identities=None, salt=None, kdf_n=None):
        path = os.path.join(self.tmp.name, f"foreign-{secrets.token_hex(3)}.db")
        salt = salt or base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        kdf_n = kdf_n or security.SCRYPT_N
        key = security.derive(master, salt, n=kdf_n)
        repo = VaultRepository(path)
        repo.init_db()
        repo.open_vault(key)
        repo.update_meta_batch({
            "salt": salt,
            "kdf_n": str(kdf_n),
            "check": security.encrypt(key, "vault-ok"),
            "name": "手机库",
        })
        ids = {}
        for acc in accounts:
            ids[acc["username"]] = repo.save_account(key, acc)
        for idn in identities or []:
            repo.save_identity(idn)
        repo.close_vault()
        with open(path, "rb") as f:
            return f.read()

    def _merge(self, blob, password=None):
        body = {"data": base64.b64encode(blob).decode("ascii")}
        if password is not None:
            body["password"] = password
        return self._req("/api/import_vault_merge", body)

    # ---------- 用例 ----------
    def test_same_key_merges_without_overwriting(self):
        """同一把钥匙：外来库独有条目并入，原有账号与密码原样保留。"""
        self._init()
        self._add_account("GitHub", "alice", PW_ALICE)
        self._add_account("Gmail", "bob", PW_BOB)
        self.assertEqual(len(self._accounts()), 2)

        blob = self._foreign_bytes(MASTER_A, [
            {"platform": "GitHub", "username": "alice", "password": "Alice-New-Pw"},
            {"platform": "Twitter", "username": "carol", "password": PW_CAROL},
        ], salt=self._current_salt()[0], kdf_n=self._current_salt()[1])

        code, res = self._merge(blob)
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("ok"))
        self.assertEqual(res.get("accounts"), 3)
        self.assertEqual(res["stats"]["accounts_added"], 1)
        self.assertEqual(res["stats"]["accounts_merged"], 1)

        usernames = {a["username"] for a in self._accounts()}
        self.assertEqual(usernames, {"alice", "bob", "carol"})

        alice = self._by_username("alice")
        code, rv = self._req(f"/api/reveal?id={alice['id']}")
        self.assertEqual(code, 200, rv)
        self.assertEqual(rv["password"], PW_ALICE, "同名账号不能被外来库覆盖")

        carol = self._by_username("carol")
        code, rv = self._req(f"/api/reveal?id={carol['id']}")
        self.assertEqual(code, 200, rv)
        self.assertEqual(rv["password"], PW_CAROL)

    def test_different_key_with_password_merges(self):
        """外来库是另一把钥匙：给对那个库的主密码，数据并入且密文换成当前钥匙。"""
        self._init()
        self._add_account("GitHub", "alice", PW_ALICE)

        blob = self._foreign_bytes(MASTER_B, [
            {"platform": "Twitter", "username": "dave", "password": PW_DAVE},
        ], identities=[{"kind": "email", "value": "dave@example.com"}])

        code, res = self._merge(blob, password=MASTER_B)
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("ok"))
        self.assertEqual(res.get("accounts"), 2)
        self.assertEqual(res["stats"]["accounts_added"], 1)
        self.assertEqual(res["stats"]["identities_added"], 1)

        dave = self._by_username("dave")
        self.assertIsNotNone(dave)
        code, rv = self._req(f"/api/reveal?id={dave['id']}")
        self.assertEqual(code, 200, rv)
        self.assertEqual(rv["password"], PW_DAVE, "并入的密码必须能用当前钥匙解开")
        self.assertTrue(self._by_username("alice"), "原有账号必须还在")

    def test_different_key_without_password_rejected(self):
        """外来库钥匙不同又没给密码：401，当前库一条不动。"""
        self._init()
        self._add_account("GitHub", "alice", PW_ALICE)
        blob = self._foreign_bytes(MASTER_B, [
            {"platform": "Twitter", "username": "dave", "password": PW_DAVE},
        ])

        code, res = self._merge(blob)
        self.assertEqual(code, 401, res)
        self.assertIn("主密码", res.get("error") or "")
        self.assertEqual(len(self._accounts()), 1)
        self.assertIsNone(self._by_username("dave"))

    def test_different_key_with_wrong_password_rejected(self):
        """外来库钥匙不同且密码给错：401，当前库一条不动。"""
        self._init()
        self._add_account("GitHub", "alice", PW_ALICE)
        blob = self._foreign_bytes(MASTER_B, [
            {"platform": "Twitter", "username": "dave", "password": PW_DAVE},
        ])

        code, res = self._merge(blob, password="not-the-right-one")
        self.assertEqual(code, 401, res)
        self.assertEqual(len(self._accounts()), 1)
        self.assertIsNone(self._by_username("dave"))

    def test_non_pwv1_file_rejected(self):
        """不是 PWV1 容器的字节：400，当前库不动。"""
        self._init()
        self._add_account("GitHub", "alice", PW_ALICE)

        code, res = self._merge(b"not a pwgraph vault")
        self.assertEqual(code, 400, res)
        self.assertEqual(len(self._accounts()), 1)


if __name__ == "__main__":
    unittest.main()
