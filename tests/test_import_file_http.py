#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：从别家导入的两个 HTTP 路由（preview / apply）的端到端测试：预演统计、
      写入、重复跳过、邮箱与手机号自动建身份节点并联上账号。

设计初心：导入是唯一会把外部数据灌进库的入口，光测解析器不够——要证明写库
          那一步真的走了 save_account、真的建了关系，而且第二次导入不会重复。

数据源与口径：临时目录隔离库 + 随机端口；全程不碰 data/vault.db、不联网。

上下游调用关系：被测 app.py 的 /api/import_file/{preview,apply} 与 importer.py。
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

CHROME_CSV = (
    "name,url,username,password,note\n"
    "GitHub,https://github.com,me@example.com,pw1,\n"
    "某论坛,https://bbs.example.cn,13800138000,pw2,老账号\n"
)


class TestImportFileHTTP(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "import_http.db")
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
        self._req("/api/init", method="POST", body={"master": "Master#2026", "quick": "1234"},
                  headers={"X-PWGraph-Token": self.token})

    def _stop(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        for key in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(key, None)

    def _req(self, path, method="GET", body=None, headers=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        hdrs = {"Host": f"127.0.0.1:{self.port}", "X-PWGraph-Token": getattr(self, "token", "")}
        if headers:
            hdrs.update(headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
        try:
            with self.opener.open(req, timeout=HTTP_TIMEOUT) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.loads(e.read().decode("utf-8"))

    def test_preview_reports_without_writing(self):
        code, res = self._req(
            "/api/import_file/preview", method="POST",
            body={"filename": "passwords.csv", "content": CHROME_CSV},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(res["format"], "chrome_csv")
        self.assertEqual(res["total"], 2)
        self.assertEqual(len(res["preview"]), 2)
        self.assertEqual(res["preview"][0]["platform"], "GitHub")
        self.assertTrue(res["preview"][0]["has_password"])

        # 预演不能写库
        code, graph = self._req("/api/graph", headers={"X-PWGraph-Token": self.token})
        self.assertEqual(len(graph["accounts"]), 0)

    def test_apply_creates_accounts_and_identities(self):
        code, res = self._req(
            "/api/import_file/apply", method="POST",
            body={"filename": "passwords.csv", "content": CHROME_CSV},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(res["added"], 2)
        self.assertEqual(res["skipped"], 0)
        self.assertEqual(res["added_identities"], 2)   # 一个邮箱 + 一个手机号

        code, graph = self._req("/api/graph", headers={"X-PWGraph-Token": self.token})
        self.assertEqual(len(graph["accounts"]), 2)
        self.assertEqual(len(graph["identities"]), 2)
        kinds = sorted(i["kind"] for i in graph["identities"])
        self.assertEqual(kinds, ["email", "phone"])
        # 每个账号都要挂上自己的身份，不能变成孤岛
        self.assertEqual(len(graph["links"]), 2)

    def test_second_import_is_idempotent(self):
        body = {"filename": "passwords.csv", "content": CHROME_CSV}
        self._req("/api/import_file/apply", method="POST", body=body,
                  headers={"X-PWGraph-Token": self.token})
        code, again = self._req("/api/import_file/apply", method="POST", body=body,
                                headers={"X-PWGraph-Token": self.token})
        self.assertEqual(code, 200)
        self.assertEqual(again["added"], 0)
        self.assertEqual(again["skipped"], 2)
        self.assertEqual(again["added_identities"], 0)

    def test_bad_format_returns_human_error(self):
        code, res = self._req(
            "/api/import_file/preview", method="POST",
            body={"filename": "x.txt", "content": "随便一段话"},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 400)
        self.assertIn("认不出", res["error"])


if __name__ == "__main__":
    unittest.main()
