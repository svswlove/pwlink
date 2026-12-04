#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：回收站三个 HTTP 路由的端到端测试：未解锁拒绝、删除进回收站、恢复回来、
      彻底清除。仓储层行为已由 test_trash.py 覆盖，这里只钉路由与响应形状。

数据源与口径：临时目录隔离库 + 随机端口；不碰 data/vault.db、不联网。

上下游调用关系：被测 app.py 的 /api/trash、/api/trash/restore、/api/trash/purge。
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

HTTP_TIMEOUT = 20


class TestTrashHTTP(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "trash_http.db")
        os.environ["PWGRAPH_PORT"] = "0"
        os.environ["PWGRAPH_NO_OPEN"] = "1"
        if "app" in sys.modules:
            self.app = importlib.reload(sys.modules["app"])
        else:
            import app as app_mod
            self.app = app_mod
        self.app.REPO.init_db()
        self.httpd = self.app.Server(("127.0.0.1", 0), self.app.Handler)
        self.port = self.httpd.server_address[1]
        self.app.SERVER_PORT = self.port
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self.jar)
        )
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.addCleanup(self._stop)
        self.token = self._req("/api/status")[1]["csrf_token"]

    def _stop(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        for key in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(key, None)

    def _req(self, path, method="GET", body=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        hdrs = {"Host": f"127.0.0.1:{self.port}", "X-PWGraph-Token": getattr(self, "token", "")}
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
        try:
            with self.opener.open(req, timeout=HTTP_TIMEOUT) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.loads(e.read().decode("utf-8"))

    def _unlock_with_account(self):
        self._req("/api/init", method="POST", body={"master": "Master#2026", "quick": "1234"})
        code, created = self._req(
            "/api/account", method="POST",
            body={"platform": "演示站", "username": "me@example.com", "password": "pw1"},
        )
        self.assertEqual(code, 200)
        code, graph = self._req("/api/graph")
        return graph["accounts"][0]["id"]

    def test_requires_unlocked_session(self):
        code, _ = self._req("/api/trash")
        self.assertEqual(code, 401)

    def test_delete_list_restore_roundtrip(self):
        aid = self._unlock_with_account()
        code, _ = self._req("/api/account_delete", method="POST", body={"id": aid})
        self.assertEqual(code, 200)

        code, trash = self._req("/api/trash")
        self.assertEqual(code, 200)
        self.assertEqual(len(trash["items"]), 1)
        self.assertEqual(trash["items"][0]["label"], "演示站")

        code, back = self._req("/api/trash/restore", method="POST", body={"id": trash["items"][0]["id"]})
        self.assertEqual(code, 200)
        self.assertTrue(back["ok"])

        code, graph = self._req("/api/graph")
        self.assertEqual(len(graph["accounts"]), 1)
        code, trash = self._req("/api/trash")
        self.assertEqual(trash["items"], [])

    def test_purge_empties_trash(self):
        aid = self._unlock_with_account()
        self._req("/api/account_delete", method="POST", body={"id": aid})
        code, res = self._req("/api/trash/purge", method="POST", body={})
        self.assertEqual(code, 200)
        self.assertEqual(res["purged"], 1)
        code, trash = self._req("/api/trash")
        self.assertEqual(trash["items"], [])

    def test_restore_unknown_id_returns_human_error(self):
        self._unlock_with_account()
        code, res = self._req("/api/trash/restore", method="POST", body={"id": 999999})
        self.assertEqual(code, 400)
        self.assertIn("回收站", res["error"])


if __name__ == "__main__":
    unittest.main()
