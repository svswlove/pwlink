#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：加密附件四个 HTTP 路由的端到端测试：上传、列表、下载（含中文文件名与二进制原样）、
      删除、非法 base64 与超限的拒绝。

设计初心：下载是本项目里少数直接吐二进制的地方，Content-Disposition 与字节完整性
          必须真跑一遍才敢说没问题（仓储层测试看不到 HTTP 这层）。

数据源与口径：临时目录隔离库 + 随机端口；不碰 data/vault.db、不联网。

上下游调用关系：被测 app.py 的 /api/attachment{/list,/upload,/delete}。
"""
import base64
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


class TestAttachmentHTTP(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "att_http.db")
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
        self._req("/api/init", method="POST", body={"master": "Master#2026", "quick": "1234"})
        self.aid = self._req(
            "/api/account", method="POST",
            body={"platform": "演示站", "username": "u", "password": "pw"},
        )[1] and self._req("/api/graph")[1]["accounts"][0]["id"]

    def _stop(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        for key in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(key, None)

    def _open(self, path, method="GET", body=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        hdrs = {"Host": f"127.0.0.1:{self.port}", "X-PWGraph-Token": getattr(self, "token", "")}
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
        try:
            with self.opener.open(req, timeout=HTTP_TIMEOUT) as resp:
                return resp.status, resp.read(), dict(resp.headers)
        except urllib.error.HTTPError as e:
            with e:
                return e.code, e.read(), dict(e.headers)

    def _req(self, path, method="GET", body=None):
        code, raw, _headers = self._open(path, method, body)
        try:
            return code, json.loads(raw.decode("utf-8"))
        except Exception:
            return code, {}

    def test_upload_list_download_delete(self):
        payload = "这是一份私钥\n".encode("utf-8")
        code, res = self._req("/api/attachment/upload", method="POST", body={
            "account_id": self.aid,
            "name": "私钥.txt",
            "mime": "text/plain",
            "data": base64.b64encode(payload).decode("ascii"),
        })
        self.assertEqual(code, 200)
        self.assertEqual(res["size"], len(payload))
        att_id = res["id"]

        code, listing = self._req(f"/api/attachment/list?account_id={self.aid}")
        self.assertEqual(code, 200)
        self.assertEqual(len(listing["items"]), 1)
        self.assertEqual(listing["items"][0]["name"], "私钥.txt")

        code, raw, headers = self._open(f"/api/attachment?id={att_id}")
        self.assertEqual(code, 200)
        self.assertEqual(raw, payload, "下载内容必须与上传字节完全一致")
        disposition = headers.get("Content-Disposition", "")
        self.assertIn("attachment;", disposition)
        self.assertIn("filename*=UTF-8''", disposition, "中文文件名要走 RFC 5987")

        code, _ = self._req("/api/attachment/delete", method="POST", body={"id": att_id})
        self.assertEqual(code, 200)
        code, listing = self._req(f"/api/attachment/list?account_id={self.aid}")
        self.assertEqual(listing["items"], [])

    def test_invalid_base64_is_rejected(self):
        code, res = self._req("/api/attachment/upload", method="POST", body={
            "account_id": self.aid, "name": "x.txt", "data": "这不是 base64 !!!",
        })
        self.assertEqual(code, 400)
        self.assertIn("base64", res["error"])

    def test_oversize_is_rejected(self):
        big = base64.b64encode(b"x" * (self.app.REPO.ATTACH_MAX_BYTES + 1)).decode("ascii")
        code, res = self._req("/api/attachment/upload", method="POST", body={
            "account_id": self.aid, "name": "big.bin", "data": big,
        })
        self.assertEqual(code, 400)
        self.assertIn("MB", res["error"])

    def test_missing_attachment_is_404(self):
        code, res = self._req("/api/attachment?id=999999")
        self.assertEqual(code, 404)

    def test_requires_unlocked_session(self):
        self._req("/api/lock", method="POST", body={})
        code, _ = self._req(f"/api/attachment/list?account_id={self.aid}")
        self.assertEqual(code, 401)


if __name__ == "__main__":
    unittest.main()
