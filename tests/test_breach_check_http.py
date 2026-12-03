#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：泄露检测三个 HTTP 路由的端到端测试：未解锁拒绝、启动扫描、进度轮询、
      命中与失败分开计数、锁库立刻清空。查询函数全程用假实现，不联网。

设计初心：单项函数测试证明不了接线对——路由是否要求浏览器会话、锁库钩子有没有
          真的挂上、响应里会不会漏出密码，只有把真实 HTTP 服务拉起来才看得见。

数据源与口径：临时目录里的隔离库（PWGRAPH_DB_PATH），随机端口，绝不碰 data/vault.db。

上下游调用关系：被测 app.py 的 /api/breach_check/{start,status,cancel} 与 _clear_key_state；
                由 pytest 运行。
"""
import http.cookiejar
import importlib
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import breach_check as bc  # noqa: E402

HTTP_TIMEOUT = 20


class TestBreachCheckHTTP(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "breach_http.db")

        os.environ["PWGRAPH_DB_PATH"] = self.db_path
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
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self._stop)

        self.token = self._req("/api/status")[1]["csrf_token"]

    def _stop(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        for key in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(key, None)

    def _req(self, path, method="GET", body=None, headers=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        # 本机请求一律带 CSRF token（/api/status 本身免 token，首次取 token 时为空串即可）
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

    def _unlock_with_accounts(self):
        """建库 + 解锁 + 写入两个账号（同一个密码共用一个，另一个独立）。"""
        code, _ = self._req(
            "/api/init",
            method="POST",
            body={"master": "Master#2026", "quick": "1234"},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 200)
        for platform, password in (("站点甲", "password"), ("站点乙", "password"), ("站点丙", "唯一强口令")):
            code, _ = self._req(
                "/api/account",
                method="POST",
                body={"platform": platform, "password": password},
                headers={"X-PWGraph-Token": self.token},
            )
            self.assertEqual(code, 200)

    def _install_fake_session(self, answer):
        """把模块级 BREACH 换成假查询的实现（query_fn 不联网）。"""
        def fake_query(prefix, timeout):
            return answer.get(prefix)

        self.app.BREACH = bc.BreachScanSession(
            query_fn=fake_query, concurrency=2, jitter=(0, 0)
        )

    def _wait_terminal(self, timeout=5.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            code, state = self._req("/api/breach_check/status")
            self.assertEqual(code, 200)
            if state["status"] in (bc.STATUS_DONE, bc.STATUS_CANCELLED):
                return state
            time.sleep(0.02)
        self.fail(f"扫描未结束：{self._req('/api/breach_check/status')[1]}")

    def test_requires_unlocked_session(self):
        # 库还没建、没解锁：启动与查询都必须被挡
        code, _ = self._req(
            "/api/breach_check/start", method="POST", body={},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 401)
        code, _ = self._req("/api/breach_check/status")
        self.assertEqual(code, 401)

    def test_scan_reports_hits_and_clean_separately(self):
        self._unlock_with_accounts()
        prefix_hit, suffix_hit = bc.split_sha1("password")
        prefix_ok, _ = bc.split_sha1("唯一强口令")
        self._install_fake_session({prefix_hit: {suffix_hit: 777}, prefix_ok: {}})

        code, started = self._req(
            "/api/breach_check/start", method="POST", body={},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 200)
        self.assertIn("scan_id", started)
        self.assertEqual(started["total"], 3)

        state = self._wait_terminal()
        self.assertEqual(state["status"], bc.STATUS_DONE)
        self.assertEqual(state["hit_count"], 2)     # 两个账号共用 "password"
        self.assertEqual(state["clean_count"], 1)
        self.assertEqual(state["failed_count"], 0)
        self.assertEqual(len(state["hits"]), 1)
        self.assertEqual(state["hits"][0]["count"], 777)
        self.assertEqual(len(state["hits"][0]["account_ids"]), 2)

        # 响应体里不许出现明文密码或哈希片段
        blob = json.dumps(state, ensure_ascii=False)
        self.assertNotIn("password", blob)
        self.assertNotIn(prefix_hit, blob)
        self.assertNotIn(suffix_hit, blob)

    def test_network_failure_is_not_silently_safe(self):
        self._unlock_with_accounts()
        prefix_hit, _ = bc.split_sha1("password")
        prefix_ok, _ = bc.split_sha1("唯一强口令")
        # 两个桶都查不成 → 全部计入失败，clean 必须为 0
        self._install_fake_session({prefix_hit: None, prefix_ok: None})

        code, _ = self._req(
            "/api/breach_check/start", method="POST", body={},
            headers={"X-PWGraph-Token": self.token},
        )
        self.assertEqual(code, 200)
        state = self._wait_terminal()
        self.assertEqual(state["failed_count"], 3)
        self.assertEqual(state["clean_count"], 0)
        self.assertEqual(len(state["failed_ids"]), 3)

    def test_lock_wipes_state(self):
        self._unlock_with_accounts()
        prefix_hit, suffix_hit = bc.split_sha1("password")
        self._install_fake_session({prefix_hit: {suffix_hit: 5}, bc.split_sha1("唯一强口令")[0]: {}})

        self._req("/api/breach_check/start", method="POST", body={},
                  headers={"X-PWGraph-Token": self.token})
        self._wait_terminal()

        code, _ = self._req("/api/lock", method="POST", body={},
                            headers={"X-PWGraph-Token": self.token})
        self.assertEqual(code, 200)

        # 锁库后会话失效，连状态都读不到；再解锁也不该看到上一轮结果
        code, _ = self._req("/api/breach_check/status")
        self.assertEqual(code, 401)
        snapshot = self.app.BREACH.snapshot()
        self.assertEqual(snapshot["status"], bc.STATUS_IDLE)
        self.assertEqual(snapshot["hits"], [])


if __name__ == "__main__":
    unittest.main()
