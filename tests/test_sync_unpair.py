#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：桌面端「解除配对」必须真清掉对端记录，否则重配永远连不上。
设计初心：手机重装或升级后换了证书，而电脑端还记着旧手机时，「开始同步」会按旧记录
          进同步模式（mTLS 只信那台旧证书），二维码里也没有配对令牌——用户看到的现象
          就是「扫码连不上」，而界面上明明点了「解除配对」。这条契约单独锁死。
数据源与口径：每个用例独立临时目录与端口，只碰临时库与临时 sync_state。
上下游调用关系：导入仓库根目录 app.py；被 CI 的 pytest 门禁执行。
"""
import http.cookiejar
import importlib
import json
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

HTTP_TIMEOUT = 30
MASTER = "MasterPass123!"
PIN = "1234"


class TestSyncUnpair(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "unpair_test.db")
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
        self.addCleanup(self._stop_all)
        self.token = ""
        self._status()

    def _stop_all(self):
        try:
            self.app_mod._sync_server().stop()
        except Exception:
            pass
        self.httpd.shutdown()
        self.httpd.server_close()
        for key in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(key, None)

    def _req(self, path, body=None):
        data = None if body is None else json.dumps(body).encode("utf-8")
        headers = {"Host": f"127.0.0.1:{self.port}"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        if self.token:
            headers["X-PWGraph-Token"] = self.token
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", data=data, headers=headers,
            method="POST" if data is not None else "GET",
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

    def _fabricate_old_peer(self):
        """伪造「曾经配对过一台手机」的现场：对端证书 + 配对密钥都留在本机。"""
        repo = self.app_mod.REPO
        store = self.app_mod._sync_server()._store
        store.set_peer("6bc468b57e354b61", "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----")
        key = repo.current_key_copy() if hasattr(repo, "current_key_copy") else None
        if key is None:
            from security import derive, parse_kdf_n
            with repo.connect() as con:
                salt = repo.get_meta(con, "salt")
                kdf_n = parse_kdf_n(repo.get_meta(con, "kdf_n"))
            key = derive(MASTER, salt, n=kdf_n)
        store.wrap_pair_key(key, b"\x11" * 32)
        return store

    def test_unpair_clears_peer_and_pair_key(self):
        code, res = self._req("/api/init", {"master": MASTER, "quick": PIN})
        self.assertEqual(code, 200, res)
        self._status()
        store = self._fabricate_old_peer()
        self.assertIsNotNone(store.peer())
        self.assertTrue(store.has_pair_key())

        code, res = self._req("/api/sync/unpair", {})
        self.assertEqual(code, 200, res)
        self.assertIsNone(store.peer(), "解除配对必须清掉对端证书")
        self.assertFalse(store.has_pair_key(), "解除配对必须清掉配对密钥")

    def test_start_after_unpair_goes_back_to_pairing(self):
        """解除配对后再开同步，必须回到配对模式：二维码里要带配对令牌。"""
        self._req("/api/init", {"master": MASTER, "quick": PIN})
        self._status()
        self._fabricate_old_peer()

        code, res = self._req("/api/sync/unpair", {})
        self.assertEqual(code, 200, res)
        code, res = self._req("/api/sync/start", {})
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("running"))
        self.assertEqual(res.get("mode"), "pairing", "有旧对端记录时会错进同步模式，手机永远握不上手")
        self.assertIn('"t"', res.get("qr_text") or "", "配对二维码必须带配对令牌")


if __name__ == "__main__":
    unittest.main()
