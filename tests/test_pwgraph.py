#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 自动化单元测试与回归测试套件，覆盖加密兼容性、老库无损迁移、
      TOTP 动态口令标准向量、密码历史与原子重加密、安全体检审计、JSON 导入导出
      与热备、以及本地 HTTP 服务 CSRF/Host 防护与防爆破限流。
设计初心：在完全隔离的临时目录内验证 pwgraph 全部后端与安全机制，确保绝不触碰
          生产 data/vault.db 或在系统 %TEMP% 留下残留目录。
数据源与口径：每个测试用例独立创建 TemporaryDirectory 并在 addCleanup 回收；
              使用 urllib.request 对临时绑定端口发起真实 HTTP 请求验证端到端契约。
上下游调用关系：导入仓库根目录下的 security.py、vault_db.py 与 app.py；
                作为回归验证门禁在每次改动后运行。
"""
import base64
import http.cookiejar
import importlib
import json
import os
import secrets
import sqlite3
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

import security  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

# 本机服务端在解锁/改密等接口里会做 scrypt 派生与整库重写，CI 机器偏慢或被杀毒扫描时
# 5s 的客户端超时会把「慢」误判成「挂」，这里统一放宽到 20s。
HTTP_TIMEOUT = 20


class TestSecurityPrimitives(unittest.TestCase):
    def test_totp_rfc6238_vector_and_uri(self):
        # RFC 6238 Appendix B: key = "12345678901234567890" (Base32: GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ)
        uri = "otpauth://totp/Example:alice@example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8&period=30&algorithm=SHA1"
        res = security.generate_totp(uri, now=59)
        self.assertEqual(res["code"], "94287082")
        self.assertEqual(res["period"], 30)
        self.assertEqual(res["digits"], 8)

        # 裸 Base32 + 空格大小写兼容
        res2 = security.generate_totp("gezd gnbv gy3t qojq gezd gnbv gy3t qojq", now=59)
        self.assertEqual(len(res2["code"]), 6)

    def test_password_generator_and_evaluator(self):
        pw_rand = security.generate_password(length=20, exclude_ambiguous=True)
        self.assertEqual(len(pw_rand), 20)
        for ch in "0O1lI|":
            self.assertNotIn(ch, pw_rand)
        ev = security.evaluate_password(pw_rand)
        self.assertEqual(ev["score"], 4)

        pw_seg = security.generate_password(length=16, mode="segments", segments=4)
        self.assertEqual(len(pw_seg.split("-")), 4)

        weak_ev = security.evaluate_password("123456")
        self.assertEqual(weak_ev["score"], 1)
        self.assertEqual(weak_ev["level"], "weak")

    def test_hint_positions(self):
        self.assertEqual(security.make_hint("MyMaster#2026", [2, 7, 12]), "*y****e****2*")
        self.assertEqual(security.make_hint("MyMaster#2026", "2，7,12"), "*y****e****2*")


class TestLegacyMigrationAndRepository(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "legacy.db")

    def test_deleted_account_leaves_no_residue(self):
        """删除账号后，平台名、用户名、备注、密文都不能残留在数据库文件里。

        SQLite 默认 secure_delete=OFF，删掉的记录仍留在空闲页，拿文件的人不用密码
        就能扫出明文平台名与用户名。这条守住「删了就是真删了」。
        """
        repo = VaultRepository(self.db_path)
        repo.init_db()
        with repo.connect() as con:
            salt = repo.get_meta(con, "kdf_salt") or ""
        key = security.derive("master-pass-for-test", salt)

        platform = "ZZZLEAKTESTPLATFORM"
        username = "leakuser-8b2e"
        note = "leaknoteQQ1234"
        aid = repo.save_account(key, {
            "platform": platform,
            "username": username,
            "password": "SuperSecretMarker-9f3a7c",
            "url": "https://leak.example.com/",
            "note": note,
        })
        with repo.connect() as con:
            cipher = con.execute("SELECT password_enc FROM accounts WHERE id = ?", (aid,)).fetchone()[0]

        repo.delete_account(aid)
        with repo.connect() as con:
            con.execute("PRAGMA wal_checkpoint(TRUNCATE)")

        raw = open(self.db_path, "rb").read()
        for label, needle in (
            ("平台名", platform.encode()),
            ("用户名", username.encode()),
            ("备注", note.encode()),
            ("密码密文", cipher.encode() if isinstance(cipher, str) else cipher),
        ):
            self.assertNotIn(needle, raw, f"删除后 {label} 仍残留在数据库文件里")

    def test_secure_delete_enabled(self):
        """连接必须开启 secure_delete，否则删除只是标记、不抹除。"""
        repo = VaultRepository(self.db_path)
        repo.init_db()
        with repo.connect() as con:
            self.assertEqual(con.execute("PRAGMA secure_delete").fetchone()[0], 1)

    def _create_legacy_db(self):
        """用 v1 老版本建表语句与加密格式写入模拟历史库。"""
        con = sqlite3.connect(self.db_path)
        con.executescript(
            """
            CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE identities(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              kind TEXT NOT NULL DEFAULT 'email',
              value TEXT NOT NULL,
              label TEXT,
              ownership TEXT NOT NULL DEFAULT 'self',
              owner_note TEXT,
              note TEXT,
              created_at TEXT
            );
            CREATE TABLE accounts(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              platform TEXT NOT NULL,
              username TEXT,
              password_enc TEXT,
              url TEXT,
              category TEXT,
              note TEXT,
              created_at TEXT
            );
            CREATE TABLE links(
              account_id INTEGER NOT NULL,
              identity_id INTEGER NOT NULL,
              relation TEXT NOT NULL DEFAULT 'bound',
              PRIMARY KEY(account_id, identity_id)
            );
            """
        )
        salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        master_pw = "LegacyMaster!99"
        key = security.derive(master_pw, salt)
        qsalt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        qkey = security.derive("4321", qsalt)
        kf_raw = secrets.token_bytes(32)
        kf_b64 = base64.b64encode(kf_raw).decode("ascii")

        con.execute("INSERT INTO meta VALUES('salt', ?)", (salt,))
        con.execute("INSERT INTO meta VALUES('check', ?)", (security.encrypt(key, "vault-ok"),))
        con.execute("INSERT INTO meta VALUES('qsalt', ?)", (qsalt,))
        con.execute("INSERT INTO meta VALUES('wrap', ?)", (security.encrypt(qkey, base64.b64encode(key).decode("ascii")),))
        con.execute("INSERT INTO meta VALUES('fwrap', ?)", (security.encrypt(kf_raw, base64.b64encode(key).decode("ascii")),))
        con.execute("INSERT INTO meta VALUES('hint_positions', ?)", (json.dumps([2, 8]),))
        con.execute("INSERT INTO meta VALUES('hint', ?)", (security.make_hint(master_pw, [2, 8]),))

        con.execute(
            "INSERT INTO accounts(platform,username,password_enc,category,created_at) VALUES(?,?,?,?,?)",
            ("GitHub", "octocat", security.encrypt(key, "OldSecret#888"), "开发", "2026-11-24"),
        )
        con.execute(
            "INSERT INTO accounts(platform,username,password_enc,category,created_at) VALUES(?,?,?,?,?)",
            ("DemoMail", "alice", security.encrypt(key, "OldSecret#888"), "邮箱", "2026-11-24"),
        )
        con.execute(
            "INSERT INTO identities(kind,value,label,ownership,created_at) VALUES(?,?,?,?,?)",
            ("email", "alice@example.com", "主邮箱", "self", "2026-11-24"),
        )
        con.execute("INSERT INTO links VALUES(1, 1, 'bound')")
        con.commit()
        con.close()
        return key, master_pw, kf_b64

    def test_legacy_migration_history_audit_reencrypt_and_backup(self):
        key, master_pw, _ = self._create_legacy_db()
        repo = VaultRepository(self.db_path)
        repo.init_db()

        # 验证老密文直接可读，且体检正确识别出重复密码和孤岛账号
        graph = repo.build_graph_and_audit(key)
        self.assertEqual(len(graph["accounts"]), 2)
        self.assertEqual(repo.reveal_password(key, 1), "OldSecret#888")
        self.assertEqual(graph["audit"]["summary"]["reused_accounts"], 2)
        self.assertEqual(graph["audit"]["summary"]["unlinked_accounts"], 1)

        # 编辑账号修改密码 + 添加 TOTP + 添加自定义字段，验证旧密码入历史
        repo.save_account(key, {
            "id": 1,
            "platform": "GitHub",
            "username": "octocat",
            "password": "NewStrong!Password#2026",
            "totp_secret": "JBSWY3DPEHPK3PXP",
            "custom_fields": [{"label": "恢复PIN", "value": "998877", "secret": True}],
            "identity_ids": [1],
        })
        # 原生邮箱宿主账号不应创建同名邮箱自环
        g_aid = repo.save_account(key, {
            "platform": "谷歌账号",
            "username": "host@gmail.com",
            "password": "HostGmail!Password#2026",
            "new_identities": [{"kind": "email", "value": "host@gmail.com"}],
        })
        with repo.connect() as con:
            self_email_cnt = con.execute(
                "SELECT COUNT(*) FROM identities WHERE lower(value)='host@gmail.com'"
            ).fetchone()[0]
            self_link_cnt = con.execute(
                "SELECT COUNT(*) FROM links WHERE account_id=?", (g_aid,)
            ).fetchone()[0]
        self.assertEqual(self_email_cnt, 0)
        self.assertEqual(self_link_cnt, 0)
        hist = repo.get_history(key, 1)
        self.assertEqual(len(hist), 1)
        self.assertEqual(hist[0]["password"], "OldSecret#888")

        totp_res = repo.get_totp(key, 1, include_secret=True)
        self.assertTrue(totp_res["has_totp"])
        self.assertEqual(totp_res["secret"], "JBSWY3DPEHPK3PXP")
        self.assertEqual(len(totp_res["code"]), 6)

        cfs = repo.get_custom_fields(key, 1)
        self.assertEqual(cfs[0]["value"], "998877")

        # 原子重加密到新主密钥
        new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        new_key = security.derive("BrandNewMaster!2026", new_salt)
        changed = repo.reencrypt_all(key, new_key, {
            "salt": new_salt,
            "check": security.encrypt(new_key, "vault-ok"),
        }, delete_fwrap=True)
        self.assertEqual(changed, 3)
        self.assertEqual(repo.reveal_password(new_key, 1), "NewStrong!Password#2026")
        self.assertEqual(repo.get_history(new_key, 1)[0]["password"], "OldSecret#888")
        self.assertEqual(repo.get_custom_fields(new_key, 1)[0]["value"], "998877")
        self.assertEqual(repo.get_totp(new_key, 1, include_secret=True)["secret"], "JBSWY3DPEHPK3PXP")

        # 导出 + 合并导入去重 + 在线 .db 备份
        exported = repo.export_plain(new_key)
        self.assertEqual(len(exported["accounts"]), 3)
        stats = repo.import_plain(new_key, exported, mode="merge")
        self.assertEqual(stats["added_accounts"], 0)
        self.assertEqual(stats["skipped_accounts"], 3)

        backup_bytes = repo.backup_sqlite_bytes()
        self.assertTrue(backup_bytes.startswith(b"PWGRAPH_VAULT_V1"))
        for secret_needle in (b"GitHub", b"octocat", b"alice@example.com"):
            self.assertNotIn(secret_needle, backup_bytes)


class TestHTTPServerAndSecurityGuards(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "http_test.db")

        os.environ["PWGRAPH_DB_PATH"] = self.db_path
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
        # 浏览器侧会话 Cookie：模拟真实浏览器在解锁后自动携带
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self._stop_server)

    def _stop_server(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        os.environ.pop("PWGRAPH_DB_PATH", None)
        os.environ.pop("PWGRAPH_PORT", None)
        os.environ.pop("PWGRAPH_NO_OPEN", None)

    def _req(self, path, method="GET", body=None, headers=None, use_cookies=True):
        url = f"http://127.0.0.1:{self.port}{path}"
        hdrs = {"Host": f"127.0.0.1:{self.port}"}
        if headers:
            hdrs.update(headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
        opener = self.opener if use_cookies else urllib.request.build_opener()
        try:
            with opener.open(req, timeout=HTTP_TIMEOUT) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.loads(e.read().decode("utf-8"))

    def test_csrf_dns_rebinding_quick_add_and_rate_limit(self):
        # 1. 获取 status 与 CSRF Token
        code, st = self._req("/api/status")
        self.assertEqual(code, 200)
        token = st["csrf_token"]
        self.assertTrue(len(token) > 16)

        # 2. DNS Rebinding（非法 Host 头）应直接 403
        code, _ = self._req("/api/status", headers={"Host": f"evil.com:{self.port}"})
        self.assertEqual(code, 403)

        # 3. 浏览器跨站伪造 POST /api/quick_add 应被拦截
        code, _ = self._req(
            "/api/quick_add",
            method="POST",
            body={"platform": "Evil"},
            headers={"Origin": "https://evil.com", "Sec-Fetch-Site": "cross-site"},
        )
        self.assertEqual(code, 403)

        # 4. 本机 Agent/CLI 无 Origin 无 Sec-Fetch-Site 直连 /api/quick_add 应兼容成功
        code, qa = self._req(
            "/api/quick_add",
            method="POST",
            body={"platform": "ExampleCorp", "username": "alice", "password": "QuickPass!99", "email": "alice@example.com"},
        )
        self.assertEqual(code, 200)
        self.assertEqual(qa["pending"], 1)

        # 5. 未带 CSRF token 调 /api/init 被拒
        code, _ = self._req("/api/init", method="POST", body={"master": "Master#2026", "quick": "1234"})
        self.assertEqual(code, 403)

        # 6. 带合法 CSRF token 初始化（含自定义提示位）并自动提交暂存数据
        code, init_res = self._req(
            "/api/init",
            method="POST",
            body={"master": "Master#2026", "quick": "1234", "positions": "1,4,8"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(init_res["pending_committed"], 0, "暂存改为解锁后确认，不自动入库")
        self.assertEqual(init_res["hint"], "", "废弃明文字符提示不应再写入或返回")

        # 7. 暂存还在待确认队列，没有直接入库
        code, graph = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(len(graph["accounts"]), 0, "确认前不能入库")

        code, pl = self._req("/api/pending_list", headers={"X-PWGraph-Token": token})
        self.assertEqual(pl["count"], 1)
        self.assertEqual(pl["items"][0]["platform"], "ExampleCorp")

        code, cm = self._req("/api/pending_commit", method="POST", body={"indexes": [0]},
                             headers={"X-PWGraph-Token": token})
        self.assertEqual(cm["committed"], 1)

        # 8. 确认后才加密写入库
        code, graph = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(len(graph["accounts"]), 1)
        self.assertEqual(graph["accounts"][0]["platform"], "ExampleCorp")
        self.assertEqual(len(graph["identities"]), 1)

        code, acc_res = self._req(
            "/api/account",
            method="POST",
            body={
                "id": graph["accounts"][0]["id"],
                "platform": "ExampleCorp",
                "username": "alice",
                "password": "UpdatedStrong#Pass99",
                "totp_secret": "JBSWY3DPEHPK3PXP",
                "custom_fields": [{"label": "PIN", "value": "1234", "secret": True}],
            },
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        aid = acc_res["id"]

        code, totp_res = self._req(f"/api/totp?id={aid}", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertTrue(totp_res["has_totp"])
        self.assertEqual(len(totp_res["code"]), 6)

        # 浏览器会话闸门：本机无 Cookie 的脚本即使拿到 CSRF token，也读不到任何明文
        code, _ = self._req(f"/api/reveal?id={aid}", headers={"X-PWGraph-Token": token}, use_cookies=False)
        self.assertEqual(code, 401)
        code, _ = self._req("/api/graph", headers={"X-PWGraph-Token": token}, use_cookies=False)
        self.assertEqual(code, 401)
        code, _ = self._req(
            "/api/export",
            method="POST",
            body={"password": "1234"},
            headers={"X-PWGraph-Token": token},
            use_cookies=False,
        )
        self.assertEqual(code, 401)
        # 带 Cookie 的浏览器照常可读
        code, rv = self._req(f"/api/reveal?id={aid}", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertTrue(rv.get("password"))

        # 验证器模块：全量取码 + 临时密钥验码（不落盘、非法密钥拒绝）
        code, all_res = self._req("/api/totp_all", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(len(all_res["items"]), 1)
        self.assertEqual(all_res["items"][0]["id"], aid)
        self.assertEqual(len(all_res["items"][0]["code"]), 6)
        self.assertEqual(all_res["items"][0]["period"], 30)

        code, pre_res = self._req(
            "/api/totp_preview",
            method="POST",
            body={"secret": "JBSWY3DPEHPK3PXP"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(len(pre_res["code"]), 6)
        self.assertTrue(pre_res["ok"])

        code, bad_res = self._req(
            "/api/totp_preview",
            method="POST",
            body={"secret": "这不是合法密钥!!!"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 400)
        self.assertIn("error", bad_res)

        code, hist_res = self._req(f"/api/history?id={aid}", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(len(hist_res["history"]), 1)
        self.assertEqual(hist_res["history"][0]["password"], "QuickPass!99")

        # 旧版密钥生成接口已下线（1.4.0 起 410），兼容性测试绕过接口直接造底层状态
        code, _ = self._req("/api/keyfile_create", method="POST", body={"password": "Master#2026"}, headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 410)
        k = secrets.token_bytes(32)
        current_key = self.app_mod.STATE["key"]
        with self.app_mod.REPO.connect() as con:
            self.app_mod.REPO.set_meta(
                con, "fwrap", security.encrypt(k, base64.b64encode(current_key).decode("ascii"))
            )
            self.app_mod.REPO.set_meta(
                con, "fwrap_key_epoch", self.app_mod.REPO.get_meta(con, "key_epoch") or "1"
            )
        kf_content = base64.b64encode(k).decode("ascii")

        # 停用明文字符提示后，change_master / quick 返回空 hint 且不破坏正常改密流程
        code, cm_res = self._req(
            "/api/change_master",
            method="POST",
            body={"old": "Master#2026", "new": "", "quick": "5678", "positions": "1,4,8"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(cm_res["hint"], "")

        code, qk_res = self._req(
            "/api/quick",
            method="POST",
            body={"master": "Master#2026", "quick": "9988"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(qk_res["hint"], "")

        # 锁定后用 /api/unlock_file 解锁并自动提交新的暂存条目
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        self._req("/api/quick_add", method="POST", body={"platform": "GitLab", "username": "bob"})
        code, uf_res = self._req(
            "/api/unlock_file",
            method="POST",
            body={"data": kf_content},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(uf_res["pending_committed"], 0, "暂存已在第 7 步确认过，此处不应再自动入库")

        # 8. 锁定后连续输错 5 次触发 429 冷却限流
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        for _ in range(5):
            c, _ = self._req(
                "/api/unlock",
                method="POST",
                body={"password": "wrong"},
                headers={"X-PWGraph-Token": token},
            )
            self.assertEqual(c, 401)
        c6, r6 = self._req(
            "/api/unlock",
            method="POST",
            body={"password": "wrong"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(c6, 429)
        self.assertIn("秒", r6["error"])


class TestAccountPasswordHistory(unittest.TestCase):
    """职责：锁定「编辑保存时原样提交同一密码不写历史」契约——前端编辑预填原密码依赖此行为。
    数据源与口径：临时目录内新建空库，仅本地 VaultRepository 读写，不触碰生产 vault.db。
    """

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

    def test_resubmitting_same_password_keeps_history_clean(self):
        aid = self.repo.save_account(
            self.key, {"platform": "Demo", "username": "u1", "password": "Abc!12345xyz"}
        )
        with self.repo.connect() as con:
            enc_before = con.execute(
                "SELECT password_enc FROM accounts WHERE id=?", (aid,)
            ).fetchone()["password_enc"]
        self.assertEqual(self.repo.get_history(self.key, aid), [])

        # 编辑时前端预填原密码并原样保存：密文与历史都不应变化
        self.repo.save_account(
            self.key,
            {"id": aid, "platform": "Demo 改名", "username": "u1", "password": "Abc!12345xyz"},
        )
        with self.repo.connect() as con:
            enc_after = con.execute(
                "SELECT password_enc FROM accounts WHERE id=?", (aid,)
            ).fetchone()["password_enc"]
        self.assertEqual(enc_after, enc_before)
        self.assertEqual(self.repo.get_history(self.key, aid), [])
        self.assertEqual(self.repo.reveal_password(self.key, aid), "Abc!12345xyz")

        # 真正换密码才落一条历史
        self.repo.save_account(
            self.key,
            {"id": aid, "platform": "Demo 改名", "username": "u1", "password": "Zyx!98765abc"},
        )
        hist = self.repo.get_history(self.key, aid)
        self.assertEqual(len(hist), 1)
        self.assertEqual(hist[0]["password"], "Abc!12345xyz")

    def test_recovery_codes_storage_reencrypt_export_and_custom_fields_isolation(self):
        """备用验证码藏在 custom_fields_enc 的保留名条目里：与普通自定义字段互相隔离，重加密/导出/导入全程不丢。"""
        pw_init = "Rec" + "Init#2026"
        pw_skip = "Rec" + "Skip#2026"
        aid = self.repo.save_account(self.key, {
            "platform": "RecoveryDemo",
            "username": "rc_user",
            "password": pw_init,
            "custom_fields": [
                {"label": "PIN", "value": "9527", "secret": True},
                {"label": "__pwg_recovery_codes__", "value": "spoof", "secret": True},
            ],
            "recovery_codes": ["CODE1111", "CODE2222", "CODE1111"],
        })
        # 普通自定义字段读不到伪造的保留名条目；备用码去重保序
        self.assertEqual([f["label"] for f in self.repo.get_custom_fields(self.key, aid)], ["PIN"])
        self.assertEqual(self.repo.get_recovery_codes(self.key, aid), ["CODE1111", "CODE2222"])

        acc = next(a for a in self.repo.build_graph_and_audit(self.key)["accounts"] if a["id"] == aid)
        self.assertTrue(acc["has_custom_fields"])
        self.assertTrue(acc["has_recovery_codes"])
        self.assertEqual(acc["recovery_codes_count"], 2)

        # 只改备用码：普通字段不受影响
        self.repo.save_recovery_codes(self.key, aid, ["CODE2222"])
        self.assertEqual([f["label"] for f in self.repo.get_custom_fields(self.key, aid)], ["PIN"])
        acc2 = next(a for a in self.repo.build_graph_and_audit(self.key)["accounts"] if a["id"] == aid)
        self.assertEqual(acc2["recovery_codes_count"], 1)

        # 编辑保存时不勾选「旧值入历史」：改密不写历史，且未提交的备用码保持原样
        self.repo.save_account(self.key, {
            "id": aid, "platform": "RecoveryDemo", "username": "rc_user",
            "password": pw_skip, "record_password_history": False,
        })
        self.assertEqual(self.repo.get_history(self.key, aid), [])
        self.assertEqual(self.repo.get_recovery_codes(self.key, aid), ["CODE2222"])

        # 重加密后两列都能用新钥匙解开
        new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        new_key = security.derive("Master!2026-b", new_salt)
        self.repo.reencrypt_all(self.key, new_key, {
            "salt": new_salt,
            "check": security.encrypt(new_key, "vault-ok"),
        })
        self.assertEqual([f["label"] for f in self.repo.get_custom_fields(new_key, aid)], ["PIN"])
        self.assertEqual(self.repo.get_recovery_codes(new_key, aid), ["CODE2222"])

        # 导出：保留名不外泄到 custom_fields，备用码走独立字段
        exported = self.repo.export_plain(new_key)
        exp_acc = next(a for a in exported["accounts"] if a["id"] == aid)
        self.assertEqual([f["label"] for f in exp_acc["custom_fields"]], ["PIN"])
        self.assertEqual(exp_acc["recovery_codes"], ["CODE2222"])

        # 导入到全新隔离库后普通字段与备用码都完整还原
        imp_repo = VaultRepository(os.path.join(self.tmp.name, "imp_rc.db"))
        imp_repo.init_db()
        imp_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        imp_key = security.derive("ImpMaster!2026", imp_salt)
        imp_repo.open_vault(imp_key)
        imp_repo.import_plain(imp_key, exported, mode="merge")
        imp_acc = next(
            a for a in imp_repo.build_graph_and_audit(imp_key)["accounts"]
            if a["platform"] == "RecoveryDemo"
        )
        self.assertTrue(imp_acc["has_custom_fields"])
        self.assertEqual(imp_acc["recovery_codes_count"], 1)
        imp_repo.close_vault()

        # 清空备用码：只剩普通字段，双布尔量口径正确
        self.repo.save_recovery_codes(new_key, aid, [])
        acc3 = next(a for a in self.repo.build_graph_and_audit(new_key)["accounts"] if a["id"] == aid)
        self.assertFalse(acc3["has_recovery_codes"])
        self.assertEqual(acc3["recovery_codes_count"], 0)
        self.assertTrue(acc3["has_custom_fields"])


class TestEnvBindingAndBootLock(unittest.TestCase):
    """简易密码绑定本机环境、环境变化后失效、以及“每次开机需主密码”。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "env_test.db")

        os.environ["PWGRAPH_DB_PATH"] = self.db_path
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
        self.addCleanup(self._stop)

    def _stop(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        for k in ("PWGRAPH_DB_PATH", "PWGRAPH_PORT", "PWGRAPH_NO_OPEN"):
            os.environ.pop(k, None)

    def _req(self, path, method="GET", body=None, headers=None):
        url = f"http://127.0.0.1:{self.port}{path}"
        hdrs = {"Host": f"127.0.0.1:{self.port}"}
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

    def _bind_env(self, value):
        """直接指定环境指纹，避免测试结果依赖真实硬件。"""
        self.app_mod.ENV["hash"] = value
        self.app_mod.ENV["factors"] = {"machine_guid": value + "-guid"}

    def _init_vault(self, master="Master#2026", quick="1234"):
        _, st = self._req("/api/status")
        token = st["csrf_token"]
        code, _ = self._req("/api/init", method="POST", body={"master": master, "quick": quick},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        return token

    def test_client_heartbeat_reports_lock_state(self):
        """心跳要顺带回报解锁态。

        空闲锁定发生在服务端 housekeeper 线程里，前端收不到任何通知；
        心跳不报这个状态，已锁的库还会摆着满屏账号，要等下一次点击撞上 401 才跳锁屏。
        """
        token = self._init_vault()
        code, r = self._req("/api/client_heartbeat", method="POST", body={"cid": "cid-a"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertIs(r.get("unlocked"), True)

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/client_heartbeat", method="POST", body={"cid": "cid-a"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertIs(r.get("unlocked"), False)

    def test_env_change_invalidates_quick_then_rebind(self):
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, st = self._req("/api/status")
        self.assertTrue(st["quick_env_bound"])
        self.assertFalse(st["env_changed"])

        # 同环境下简易密码可用
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "quick")

        # 环境变了：简易密码立刻失效
        self._bind_env("env-bbbb")
        code, st = self._req("/api/status")
        self.assertTrue(st["env_changed"])
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, _ = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 401)

        # 主密码仍能开门
        code, r = self._req("/api/unlock", method="POST", body={"password": "Master#2026"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "master")

        # 重设简易密码即重新绑定到当前环境
        code, _ = self._req("/api/quick", method="POST",
                            body={"master": "Master#2026", "quick": "5678"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        code, st = self._req("/api/status")
        self.assertFalse(st["env_changed"])
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/unlock", method="POST", body={"password": "5678"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "quick")

    def test_legacy_vault_upgrades_to_env_bound(self):
        self._bind_env("env-aaaa")
        token = self._init_vault()

        # 手工退回旧格式：wrap 用纯口令派生，删掉 qver/qenv
        import security as sec
        with self.app_mod.REPO.connect() as con:
            salt = self.app_mod.REPO.get_meta(con, "salt")
            kdf_n = sec.parse_kdf_n(self.app_mod.REPO.get_meta(con, "kdf_n"))
            qsalt = self.app_mod.REPO.get_meta(con, "qsalt")
            master_key = sec.derive("Master#2026", salt, n=kdf_n)
            con.execute("DELETE FROM meta WHERE key IN ('qver','qenv')")
            self.app_mod.REPO.set_meta(
                con, "wrap",
                sec.encrypt(sec.derive("1234", qsalt), base64.b64encode(master_key).decode()),
            )

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "quick")

        # 解锁顺手完成升级，此后又变回绑定环境
        code, st = self._req("/api/status")
        self.assertTrue(st["quick_env_bound"])
        self.assertFalse(st["env_changed"])

    def test_switch_password_mode(self):
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, st = self._req("/api/status")
        self.assertEqual(st["pw_mode"], "single")

        # 只切输入方式，不改密码，也不需要填简易密码
        code, _ = self._req("/api/change_master", method="POST",
                            body={"old": "Master#2026", "pw_mode": "words", "pw_groups": 5},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        code, st = self._req("/api/status")
        self.assertEqual(st["pw_mode"], "words")
        self.assertEqual(st["pw_groups"], 5)

        code, _ = self._req("/api/change_master", method="POST",
                            body={"old": "Master#2026", "pw_mode": "single"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        code, st = self._req("/api/status")
        self.assertEqual(st["pw_mode"], "single")

        # 模式只是输入方式，原密码照样能解
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "quick")

    def test_idle_polling_does_not_extend_unlock(self):
        """状态轮询与定时器自动刷新不算用户操作，不能续命解锁态。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        st = self.app_mod.STATE
        self.assertIsNotNone(st["key"])
        self.assertGreater(st["last_active"], 0)

        st["last_active"] -= 100
        moved = st["last_active"]

        self._req("/api/status")
        self.assertEqual(st["last_active"], moved, "状态轮询不该续命")
        self._req("/api/status")
        self.assertEqual(st["last_active"], moved, "连续轮询也不该续命")

        self._req("/api/totp_all", headers={"X-PWGraph-Token": token, "X-PWGraph-Auto": "1"})
        self.assertEqual(st["last_active"], moved, "定时刷验证码不该续命")

        _, st_resp = self._req("/api/status")
        self.assertTrue(st_resp["unlocked"])

        # 真实操作必须续命
        self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertGreater(st["last_active"], moved, "手动查看必须续命")

    def test_idle_timeout_locks_even_while_polling(self):
        """空闲超时要真的锁上；页面一直轮询也必须锁。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()
        code, _ = self._req("/api/preferences", method="POST", body={"auto_lock_minutes": 1},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)

        st = self.app_mod.STATE
        st["last_active"] = time.time() - 90
        for _ in range(3):
            self._req("/api/status")
        self.assertIsNotNone(st["key"], "轮询阶段不该提前锁")

        self.assertTrue(self.app_mod._maybe_auto_lock(time.time()), "超时后必须触发锁定")
        self.assertIsNone(st["key"])
        code, _ = self._req("/api/totp_all", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 401, "锁定后读验证码必须被拒")

    def test_session_fail_closed_when_token_missing(self):
        """已解锁但没有会话令牌时，敏感接口必须拒绝（不能 fail-open）。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        with self.app_mod._LOCK:
            self.app_mod.STATE["key"] = b"0123456789abcdef0123456789abcdef"
            self.app_mod.SESSION["token"] = None

        anon = urllib.request.build_opener()
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}/api/export",
            data=b'{"password":"1234"}',
            headers={
                "Host": f"127.0.0.1:{self.port}",
                "X-PWGraph-Token": token,
                "Content-Type": "application/json",
            },
            method="POST",
        )
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            anon.open(req, timeout=HTTP_TIMEOUT)
        self.assertEqual(ctx.exception.code, 401, "无会话令牌时必须 401，不能放行")

    def test_quick_add_bad_types_do_not_break_unlock(self):
        """未认证的 /api/quick_add 塞非字符串密码，不能让解锁崩塌或放行。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, _ = self._req("/api/quick_add", method="POST",
                            body={"platform": "坏类型", "password": 123, "username": {"a": 1}},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200, f"解锁不应崩：{r}")
        self.assertEqual(r.get("pending_committed"), 0, "暂存不应再自动入库")

        code, _ = self._req("/api/export", method="POST", body={"password": "1234"}, headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)

    def test_pending_requires_confirmation(self):
        """快速添加进来的账号必须解锁后手动确认才入库。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, _ = self._req("/api/quick_add", method="POST",
                            body={"platform": "未确认站", "username": "u1", "password": "p1"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)

        # 锁定再解锁：不能自动入库
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        self._req("/api/unlock", method="POST", body={"password": "1234"},
                  headers={"X-PWGraph-Token": token})

        code, g = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(len(g["accounts"]), 0, "确认前不能入库")

        code, pl = self._req("/api/pending_list", headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(pl["count"], 1)
        self.assertEqual(pl["items"][0]["platform"], "未确认站")
        self.assertNotIn("password", pl["items"][0], "待确认列表不回传密码")

        code, r = self._req("/api/pending_commit", method="POST", body={"indexes": [0]},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["committed"], 1)
        self.assertEqual(r["left"], 0)

        code, g = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(len(g["accounts"]), 1)

    def test_pending_discard(self):
        """待确认的账号可以被丢弃，不进库。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        self._req("/api/quick_add", method="POST",
                  body={"platform": "要丢的站", "username": "u"},
                  headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/pending_discard", method="POST", body={"indexes": None},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["left"], 0)

        code, g = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(len(g["accounts"]), 0)

    def test_quick_add_batch(self):
        """批量写入：一次多条，逐条清洗，单次超限报错，同样只进待确认区。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        items = [
            {"platform": "站A", "username": "a", "password": "pa"},
            {"platform": "站B", "username": "b", "password": "pb"},
            {"platform": "站C", "note": "无账号密码也可以"},
            {"username": "没有平台名"},
            "不是字典",
        ]
        code, r = self._req("/api/quick_add_batch", method="POST", body={"items": items},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["added"], 3)
        self.assertEqual(r["skipped"], 2)
        self.assertEqual(r["pending"], 3)

        # 直接传数组也接受
        code, r = self._req("/api/quick_add_batch", method="POST",
                            body=[{"platform": "站D"}],
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["added"], 1)
        self.assertEqual(r["pending"], 4)

        # 单次超过上限直接拒
        code, r = self._req("/api/quick_add_batch", method="POST",
                            body={"items": [{"platform": f"x{i}"} for i in range(101)]},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 400)

        # 仍然只在待确认区，没入库
        code, g = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(len(g["accounts"]), 0)
        code, pl = self._req("/api/pending_list", headers={"X-PWGraph-Token": token})
        self.assertEqual(pl["count"], 4)

    def test_quick_add_batch_without_token(self):
        """批量接口与单条一致：本机脚本不带 token 也能写，带 Origin 则被挡。"""
        self._bind_env("env-aaaa")
        self._init_vault()

        code, r = self._req("/api/quick_add_batch", method="POST",
                            body={"items": [{"platform": "无凭据站"}]})
        self.assertEqual(code, 200)
        self.assertEqual(r["added"], 1)

        code, _ = self._req("/api/quick_add_batch", method="POST",
                            body={"items": [{"platform": "跨源站"}]},
                            headers={"Origin": "https://evil.example.com"})
        self.assertEqual(code, 403)

        code, pl = self._req("/api/pending_list")
        self.assertEqual(code, 403, "未解锁也读不到待确认列表")

    def test_unlock_attempts_do_not_extend_idle(self):
        """反复打 /api/unlock、/api/quick（含错密码）不能续命解锁态。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        st = self.app_mod.STATE
        st["last_active"] -= 100
        moved = st["last_active"]

        self._req("/api/unlock", method="POST", body={"password": "wrong-pass"},
                  headers={"X-PWGraph-Token": token})
        self.assertEqual(st["last_active"], moved, "主密码尝试不该续命")

        self._req("/api/quick", method="POST", body={"password": "wrong"},
                  headers={"X-PWGraph-Token": token})
        self.assertEqual(st["last_active"], moved, "简易密码尝试不该续命")

    def test_unauthenticated_requests_do_not_extend_idle(self):
        """未知 GET、未认证 quick_add、错密码改主密码都不能刷活跃。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        st = self.app_mod.STATE
        st["last_active"] -= 100
        moved = st["last_active"]

        self._req("/api/unlock")
        self.assertEqual(st["last_active"], moved, "未知 GET 不该续命")

        self._req("/api/quick_add", method="POST", body={"platform": "x"},
                  headers={"X-PWGraph-Token": token})
        self.assertEqual(st["last_active"], moved, "quick_add 不该续命")

        self._req("/api/change_master", method="POST", body={"old": "wrong"},
                  headers={"X-PWGraph-Token": token})
        self.assertEqual(st["last_active"], moved, "改密码尝试不该续命")

    def test_quick_add_staging_has_limits(self):
        """超长字段直接拒绝，不静默截断。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, r = self._req("/api/quick_add", method="POST",
                            body={"platform": "x" * 900},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 400, "超长应当拒绝，不能静默截断")
        self.assertIn("过长", r.get("error", ""))

    def test_activity_whitelist_all_extend(self):
        """白名单里的数据 GET 必须真的续命，否则正常用着会被误锁。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        st = self.app_mod.STATE
        for path in ("/api/graph", "/api/totp_all", "/api/history", "/api/pending_list"):
            st["last_active"] -= 100
            moved = st["last_active"]
            self._req(path, headers={"X-PWGraph-Token": token})
            self.assertGreater(st["last_active"], moved, f"{path} 应当续命")

    def test_instance_lock_missing_dir_still_starts(self):
        """库目录不存在时，实例锁不能把启动卡死（当成“别人占锁”）。"""
        old_lock = self.app_mod.LOCK_FILE
        old_handle = self.app_mod._INSTANCE_LOCK_HANDLE
        self.addCleanup(lambda: (setattr(self.app_mod, "LOCK_FILE", old_lock),
                                 setattr(self.app_mod, "_INSTANCE_LOCK_HANDLE", old_handle)))

        missing = os.path.join(self.tmp.name, "no_such_dir", ".instance.lock")
        self.app_mod.LOCK_FILE = missing
        self.assertTrue(self.app_mod.acquire_instance_lock(), "目录缺失不能判成被别人占锁")
        self.assertTrue(os.path.isfile(missing), "应当顺手把目录建出来")

    def test_head_requests_are_rejected(self):
        """HEAD 不能用来枚举文件是否存在。"""
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=HTTP_TIMEOUT)
        self.addCleanup(conn.close)
        for p in ("/app.py", "/data/vault.db", "/data/", "/static/app.js"):
            conn.request("HEAD", p, headers={"Host": f"127.0.0.1:{self.port}"})
            resp = conn.getresponse()
            resp.read()
            self.assertEqual(resp.status, 405, f"{p} 应当 405，实际 {resp.status}")

    def test_port_file_cleanup_respects_other_instance(self):
        """同一库目录下两个实例：先退出的不能删掉后启动的端口文件。"""
        self._bind_env("env-aaaa")
        self._init_vault()

        pf = self.app_mod.PORT_FILE
        os.makedirs(os.path.dirname(pf), exist_ok=True)
        with open(pf, "w", encoding="utf-8") as f:
            f.write("19999")

        old = self.app_mod.SERVER_PORT
        self.addCleanup(lambda: setattr(self.app_mod, "SERVER_PORT", old))

        # 自己跑在另一个端口：不能动别人的记录
        self.app_mod.SERVER_PORT = self.port
        self.app_mod._cleanup_port_file()
        self.assertTrue(os.path.isfile(pf), "别的实例的端口文件不能被删")

        # 记录确实是自己写的：才清理
        self.app_mod.SERVER_PORT = 19999
        self.app_mod._cleanup_port_file()
        self.assertFalse(os.path.isfile(pf), "自己的端口文件应当清理")

    def test_boot_lock_requires_master_after_reboot(self):
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, pref = self._req("/api/preferences", method="POST", body={"boot_lock": True},
                              headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertTrue(pref["boot_lock"])

        orig = self.app_mod.current_boot_id
        self.app_mod.current_boot_id = lambda: "boot-9999"
        try:
            self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
            code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                                headers={"X-PWGraph-Token": token})
            self.assertEqual(code, 403)
            self.assertEqual(r.get("code"), "boot_locked")

            # 主密码解锁一次，并记住新的开机标识
            code, r = self._req("/api/unlock", method="POST", body={"password": "Master#2026"},
                                headers={"X-PWGraph-Token": token})
            self.assertEqual(code, 200)

            # 本次开机内，简易密码恢复可用
            self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
            code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                                headers={"X-PWGraph-Token": token})
            self.assertEqual(code, 200)
            self.assertEqual(r["mode"], "quick")
        finally:
            self.app_mod.current_boot_id = orig

    def test_env_bound_qenv_cannot_offline_decrypt_wrap(self):
        """只拿到 vault.db 里的 qsalt/wrap/qenv，离线不能反解出主密钥；qver=2 解锁后自动升 v3。"""
        import security as sec
        self._bind_env("env-aaaa")
        token = self._init_vault()

        with self.app_mod.REPO.connect() as con:
            qver = self.app_mod.REPO.get_meta(con, "qver")
            qsalt = self.app_mod.REPO.get_meta(con, "qsalt")
            wrap = self.app_mod.REPO.get_meta(con, "wrap")
            qenv = self.app_mod.REPO.get_meta(con, "qenv")
        self.assertEqual(qver, "3")
        self.assertTrue(qenv)

        # 用库里的 qenv 当作 KDF 输入尝试离线解 wrap，必须失败
        stolen_key = sec.derive_bound("1234", qsalt, qenv)
        with self.assertRaises(Exception):
            sec.decrypt(stolen_key, wrap)

        # 模拟 qver=2 老绑定库，首次用简易密码解锁后必须自动升级到 qver=3
        with self.app_mod.REPO.connect() as con:
            salt = self.app_mod.REPO.get_meta(con, "salt")
            kdf_n = sec.parse_kdf_n(self.app_mod.REPO.get_meta(con, "kdf_n"))
            mkey = sec.derive("Master#2026", salt, n=kdf_n)
            v2_key = sec.derive_bound("1234", qsalt, "env-aaaa")
            self.app_mod.REPO.set_meta(con, "qver", "2")
            self.app_mod.REPO.set_meta(con, "qenv", "env-aaaa")
            self.app_mod.REPO.set_meta(con, "wrap", sec.encrypt(v2_key, base64.b64encode(mkey).decode()))

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "quick")

        with self.app_mod.REPO.connect() as con:
            qver_after = self.app_mod.REPO.get_meta(con, "qver")
            wrap_after = self.app_mod.REPO.get_meta(con, "wrap")
            qenv_after = self.app_mod.REPO.get_meta(con, "qenv")
        self.assertEqual(qver_after, "3")
        with self.assertRaises(Exception):
            sec.decrypt(sec.derive_bound("1234", qsalt, qenv_after), wrap_after)

    def test_boot_lock_rate_limits_and_blocks_legacy_quick(self):
        """boot_lock 开启并重启后：错密码必须计入限流，且旧库简易密码也不能绕过。"""
        import security as sec
        self._bind_env("env-aaaa")
        token = self._init_vault()
        code, _ = self._req("/api/preferences", method="POST", body={"boot_lock": True},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)

        orig = self.app_mod.current_boot_id
        self.app_mod.current_boot_id = lambda: "boot-9999"
        try:
            self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
            for i in range(5):
                c, _ = self._req("/api/unlock", method="POST", body={"password": f"wrong-{i}"},
                                 headers={"X-PWGraph-Token": token})
                self.assertEqual(c, 403)
            c6, r6 = self._req("/api/unlock", method="POST", body={"password": "wrong-5"},
                               headers={"X-PWGraph-Token": token})
            self.assertEqual(c6, 429, f"boot_lock 下第 6 次错密码必须触发限流 429，实际 {c6}: {r6}")

            # 退回旧版无 qver 库格式，并重置限流：重启后仍不能用简易密码绕过 boot_lock
            self.app_mod.RATE_LIMITER.record_success()
            with self.app_mod.REPO.connect() as con:
                salt = self.app_mod.REPO.get_meta(con, "salt")
                kdf_n = sec.parse_kdf_n(self.app_mod.REPO.get_meta(con, "kdf_n"))
                qsalt = self.app_mod.REPO.get_meta(con, "qsalt")
                mkey = sec.derive("Master#2026", salt, n=kdf_n)
                con.execute("DELETE FROM meta WHERE key IN ('qver','qenv')")
                self.app_mod.REPO.set_meta(
                    con, "wrap", sec.encrypt(sec.derive("1234", qsalt), base64.b64encode(mkey).decode())
                )
            c_leg, r_leg = self._req("/api/unlock", method="POST", body={"password": "1234"},
                                     headers={"X-PWGraph-Token": token})
            self.assertEqual(c_leg, 403)
            self.assertEqual(r_leg.get("code"), "boot_locked")

            # 用 /api/quick 验证主密码重设后，也必须记录本次开机标识
            self.app_mod.RATE_LIMITER.record_success()
            c_qk, _ = self._req("/api/quick", method="POST",
                                body={"master": "Master#2026", "quick": "5678"},
                                headers={"X-PWGraph-Token": token})
            self.assertEqual(c_qk, 200)
            self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
            c_ok, r_ok = self._req("/api/unlock", method="POST", body={"password": "5678"},
                                   headers={"X-PWGraph-Token": token})
            self.assertEqual(c_ok, 200)
            self.assertEqual(r_ok["mode"], "quick")
        finally:
            self.app_mod.current_boot_id = orig

    def test_legacy_nfd_password_still_unlocks(self):
        """迁移前用 NFD 码位加密的老库，仍可用原 NFD 口令正常解锁并平滑升级为 PWV1。"""
        import security as sec
        self._bind_env("env-aaaa")
        _, st = self._req("/api/status")
        token = st["csrf_token"]

        nfd_pw = "Cafe\u0301#2026"
        self.assertNotEqual(nfd_pw, sec.normalize_password(nfd_pw))
        salt_nfd = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        k_nfd = sec.derive(nfd_pw, salt_nfd)
        con = sqlite3.connect(self.db_path)
        con.executescript(
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);"
            "CREATE TABLE identities(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL DEFAULT 'email', value TEXT NOT NULL, label TEXT, ownership TEXT NOT NULL DEFAULT 'self', owner_note TEXT, note TEXT);"
            "CREATE TABLE accounts(id INTEGER PRIMARY KEY AUTOINCREMENT, platform TEXT NOT NULL, username TEXT, password_enc TEXT, url TEXT, category TEXT, note TEXT);"
            "CREATE TABLE links(account_id INTEGER NOT NULL, identity_id INTEGER NOT NULL, relation TEXT NOT NULL DEFAULT 'bound', PRIMARY KEY(account_id, identity_id));"
        )
        con.execute("INSERT INTO meta VALUES('salt', ?)", (salt_nfd,))
        con.execute("INSERT INTO meta VALUES('check', ?)", (sec.encrypt(k_nfd, "vault-ok"),))
        con.commit()
        con.close()

        code, r = self._req("/api/unlock", method="POST", body={"password": nfd_pw},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "master")
        self.assertTrue(open(self.db_path, "rb").read().startswith(b"PWGRAPH_VAULT_V1"))

    def test_quick_reset_without_env_clears_stale_qver(self):
        """环境采集返回空时禁止退化成纯口令 wrap：清除旧 qsalt/wrap/qver/qenv 并返回 env_unavailable。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        self.app_mod.ENV["hash"] = ""
        self.app_mod.ENV["factors"] = {}
        code, qres = self._req("/api/quick", method="POST",
                               body={"master": "Master#2026", "quick": "5678"},
                               headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 400)
        self.assertEqual(qres.get("code"), "env_unavailable")

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        with self.app_mod.REPO.connect() as con:
            self.assertIsNone(self.app_mod.REPO.get_meta(con, "qsalt"))
            self.assertIsNone(self.app_mod.REPO.get_meta(con, "wrap"))
            self.assertIsNone(self.app_mod.REPO.get_meta(con, "qver"))
            self.assertIsNone(self.app_mod.REPO.get_meta(con, "qenv"))

        code, _ = self._req("/api/unlock", method="POST", body={"password": "5678"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 401, "无硬件特征时必须拒绝用无绑定简易密码解锁")
        code, r = self._req("/api/unlock", method="POST", body={"password": "Master#2026"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "master")

    def test_non_dict_json_body_returns_400(self):
        """非字典 JSON（[] / null / 123）发往对象型 POST 接口必须返回 400，不能让处理器崩溃断连。"""
        import http.client
        self._bind_env("env-aaaa")
        token = self._init_vault()

        for payload in (b"[]", b"null", b"123"):
            for path, extra in (
                ("/api/quick_add", {}),
                ("/api/unlock", {"X-PWGraph-Token": token}),
            ):
                conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=HTTP_TIMEOUT)
                try:
                    hdrs = {
                        "Host": f"127.0.0.1:{self.port}",
                        "Content-Type": "application/json",
                        **extra,
                    }
                    conn.request("POST", path, body=payload, headers=hdrs)
                    resp = conn.getresponse()
                    raw = resp.read().decode("utf-8")
                    self.assertEqual(resp.status, 400, f"{path} with {payload!r} -> {resp.status} {raw}")
                    self.assertIn("error", json.loads(raw))
                finally:
                    conn.close()

    def test_pending_commit_preserves_on_db_error_and_uses_stable_ids(self):
        """落库抛异常时暂存有效条目不能被静默清空，恢复后仍可正常入库。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        for plat in ("DemoAlpha", "DemoBeta"):
            code, _ = self._req("/api/quick_add", method="POST",
                                body={"platform": plat, "username": "demo_user"})
            self.assertEqual(code, 200)

        orig_commit = self.app_mod.REPO.commit_pending
        def boom(*_a, **_kw):
            raise RuntimeError("simulated disk busy")
        self.app_mod.REPO.commit_pending = boom
        try:
            code, r = self._req("/api/pending_commit", method="POST", body={"indexes": [0]},
                                headers={"X-PWGraph-Token": token})
            self.assertEqual(code, 200)
            self.assertEqual(r["committed"], 0)
            self.assertEqual(r["left"], 2, "落库失败时不能静默丢掉用户的暂存数据")
        finally:
            self.app_mod.REPO.commit_pending = orig_commit

        code, r2 = self._req("/api/pending_commit", method="POST", body={"indexes": [0]},
                             headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r2["committed"], 1)
        self.assertEqual(r2["left"], 1)

    def test_frontend_dom_ids_and_modal_reset_contract(self):
        """前端契约：showGate('init') 不再引用不存在的 init-pos，openModal 每次重置取消按钮文案，含二合一视图与默认隐私遮罩契约。"""
        with open(os.path.join(PWGRAPH_DIR, "static", "index.html"), "r", encoding="utf-8") as f:
            html = f.read()
        with open(os.path.join(PWGRAPH_DIR, "static", "app.js"), "r", encoding="utf-8") as f:
            js = f.read()
        with open(os.path.join(PWGRAPH_DIR, "static", "style.css"), "r", encoding="utf-8") as f:
            css = f.read()
        self.assertNotIn("init-pos", html)
        self.assertNotIn('"init-pos"', js)
        self.assertIn('cancelBtn.textContent = opts.cancelText || "取消"', js)
        self.assertIn("totpGen", js)
        self.assertIn('BroadcastChannel("pwgraph_sync")', js)
        self.assertTrue(callable(getattr(self.app_mod, "focus_existing_window", None)))
        # 顶栏视图精简为 列表 / 卡片矩阵 二合一，含上下文菜单与多选浮动栏
        self.assertIn('data-layout="list"', html)
        self.assertIn('data-layout="matrix"', html)
        self.assertNotIn('data-layout="treemap"', html)
        self.assertIn('id="ctx-menu"', html)
        self.assertIn('id="batch-bar"', html)
        self.assertIn('id="sb-cat-add"', html)
        # 默认开启隐私遮罩，解锁与锁定时重置为 true，且支持细粒度字段遮蔽设置
        self.assertIn("privacyMask: true", js)
        self.assertIn("state.privacyMask = true", js)
        self.assertIn("MASK_FIELD_DEFS", js)
        self.assertIn('data-priv="platform"', js)
        self.assertIn('data-priv="username"', js)
        self.assertIn("data-mask-platform", css)
        self.assertIn("/api/category_reorder", js)
        self.assertIn("/api/category_delete", js)
        self.assertIn("/api/accounts_batch_category", js)

    def test_ping_reports_db_id_and_probe_isolates_different_vaults(self):
        """不同库路径的 db_id 相互隔离，且 wake=1 只取消退服而不续命自动锁。"""
        self._bind_env("env-aaaa")
        self._init_vault()

        code, ping = self._req("/api/ping")
        self.assertEqual(code, 200)
        self.assertEqual(ping.get("db_id"), self.app_mod._db_id())

        self.assertTrue(
            self.app_mod.probe_pwgraph_port(self.port, expected_db_id=self.app_mod._db_id())
        )
        self.assertFalse(
            self.app_mod.probe_pwgraph_port(self.port, expected_db_id="other_vault_id")
        )

        self.app_mod.SHUTDOWN_AT["t"] = time.time() + 10.0
        self.app_mod.STATE["last_active"] -= 100.0
        moved = self.app_mod.STATE["last_active"]
        self.assertTrue(
            self.app_mod.probe_pwgraph_port(
                self.port, expected_db_id=self.app_mod._db_id(), wake=True
            )
        )
        self.assertEqual(self.app_mod.SHUTDOWN_AT["t"], 0.0, "wake=1 应当取消待退服")
        self.assertEqual(self.app_mod.STATE["last_active"], moved, "wake=1 不应续命自动锁")

    def test_pwv1_container_zero_plaintext_metadata_on_disk(self):
        """PWV1 整库加密容器：磁盘上不能出现平台名、用户名、网址、备注、手机号、邮箱等任何明文。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()

        code, acc = self._req(
            "/api/account",
            method="POST",
            body={
                "platform": "DemoBank",
                "username": "demo_user_99",
                "password": "VaultSecret#2026",
                "url": "https://bank.example.com",
                "note": "SecretSecurityQ",
                "new_identities": [
                    {"kind": "phone", "value": "13800138000"},
                    {"kind": "email", "value": "demo_secret@example.com"},
                ],
            },
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        aid = acc["id"]

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        self.assertIsNone(self.app_mod.REPO._mem_con, "锁定时必须销毁内存库实例")

        raw = open(self.db_path, "rb").read()
        self.assertTrue(raw.startswith(b"PWGRAPH_VAULT_V1"))
        for needle in (
            b"DemoBank",
            b"demo_user_99",
            b"bank.example.com",
            b"SecretSecurityQ",
            b"13800138000",
            b"demo_secret@example.com",
            b"SQLite format 3",
        ):
            self.assertNotIn(needle, raw, f"PWV1 磁盘文件中不应存在明文 {needle!r}")
        self.assertFalse(os.path.exists(self.db_path + "-wal"))
        self.assertFalse(os.path.exists(self.db_path + "-shm"))

        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        code, g = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(len(g["accounts"]), 1)
        self.assertEqual(g["accounts"][0]["platform"], "DemoBank")
        self.assertEqual(len(g["identities"]), 2)
        code, rv = self._req(f"/api/reveal?id={aid}", headers={"X-PWGraph-Token": token})
        self.assertEqual(rv["password"], "VaultSecret#2026")

    def test_pwv1_tamper_detection_rejects_corrupted_ciphertext(self):
        """PWV1 容器密文被篡改 1 字节时，解锁必须拒绝并保持锁定态。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()
        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})

        data = bytearray(open(self.db_path, "rb").read())
        data[-1] ^= 0xFF
        with open(self.db_path, "wb") as f:
            f.write(bytes(data))

        code, _ = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertNotEqual(code, 200)
        self.assertIsNone(self.app_mod.STATE["key"])

    def test_legacy_sqlite_auto_migrates_to_pwv1_on_first_unlock(self):
        """老版 SQLite 明文库首次解锁时，自动无损封装为 PWV1 并抹除磁盘明文与 WAL。"""
        import security as sec
        self._bind_env("env-aaaa")
        _, st = self._req("/api/status")
        token = st["csrf_token"]

        salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        key = sec.derive("LegacyMaster!2026", salt)
        qsalt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        qkey = sec.derive("1234", qsalt)

        con = sqlite3.connect(self.db_path)
        con.executescript(
            """
            CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE identities(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL DEFAULT 'email', value TEXT NOT NULL, label TEXT, ownership TEXT NOT NULL DEFAULT 'self', owner_note TEXT, note TEXT, created_at TEXT);
            CREATE TABLE accounts(id INTEGER PRIMARY KEY AUTOINCREMENT, platform TEXT NOT NULL, username TEXT, password_enc TEXT, url TEXT, category TEXT, note TEXT, created_at TEXT);
            CREATE TABLE links(account_id INTEGER NOT NULL, identity_id INTEGER NOT NULL, relation TEXT NOT NULL DEFAULT 'bound', PRIMARY KEY(account_id, identity_id));
            """
        )
        con.execute("INSERT INTO meta VALUES('salt', ?)", (salt,))
        con.execute("INSERT INTO meta VALUES('check', ?)", (sec.encrypt(key, "vault-ok"),))
        con.execute("INSERT INTO meta VALUES('qsalt', ?)", (qsalt,))
        con.execute("INSERT INTO meta VALUES('wrap', ?)", (sec.encrypt(qkey, base64.b64encode(key).decode("ascii")),))
        con.execute(
            "INSERT INTO accounts(platform,username,password_enc,note,created_at) VALUES(?,?,?,?,?)",
            ("LegacyBank", "legacy_user", sec.encrypt(key, "OldPw!99"), "LegacyNote", "2026-11-24"),
        )
        con.execute(
            "INSERT INTO identities(kind,value,ownership,created_at) VALUES(?,?,?,?)",
            ("phone", "13900139000", "self", "2026-11-24"),
        )
        con.execute("INSERT INTO links VALUES(1, 1, 'bound')")
        con.commit()
        con.close()

        self.assertIn(b"LegacyBank", open(self.db_path, "rb").read())

        code, r = self._req("/api/unlock", method="POST", body={"password": "1234"},
                            headers={"X-PWGraph-Token": token})
        self.assertEqual(code, 200)
        self.assertEqual(r["mode"], "quick")

        raw_after = open(self.db_path, "rb").read()
        self.assertTrue(raw_after.startswith(b"PWGRAPH_VAULT_V1"))
        self.assertNotIn(b"LegacyBank", raw_after)
        self.assertNotIn(b"13900139000", raw_after)
        self.assertFalse(os.path.exists(self.db_path + "-wal"))

        code, g = self._req("/api/graph", headers={"X-PWGraph-Token": token})
        self.assertEqual(len(g["accounts"]), 1)
        self.assertEqual(g["accounts"][0]["platform"], "LegacyBank")
        code, rv = self._req("/api/reveal?id=1", headers={"X-PWGraph-Token": token})
        self.assertEqual(rv["password"], "OldPw!99")

    def test_pwv1_master_password_change_reencrypts_container_with_strong_kdf(self):
        """修改主密码时原子重加密全库与 PWV1 外层并采用 SCRYPT_N_STRONG。"""
        import security as sec
        self._bind_env("env-aaaa")
        token = self._init_vault()
        with self.app_mod.REPO.connect() as con:
            self.assertEqual(self.app_mod.REPO.get_meta(con, "kdf_n"), str(sec.SCRYPT_N_STRONG))

        self._req("/api/account", method="POST",
                  body={"platform": "DemoSite", "username": "u", "password": "SitePw!123"},
                  headers={"X-PWGraph-Token": token})

        code, cm = self._req(
            "/api/change_master",
            method="POST",
            body={"old": "Master#2026", "new": "NewMaster#2027", "quick": "4321"},
            headers={"X-PWGraph-Token": token},
        )
        self.assertEqual(code, 200)
        self.assertEqual(cm["reencrypted"], 1)

        self._req("/api/lock", method="POST", body={}, headers={"X-PWGraph-Token": token})
        c_old, _ = self._req("/api/unlock", method="POST", body={"password": "Master#2026"},
                             headers={"X-PWGraph-Token": token})
        self.assertEqual(c_old, 401)

        c_new, r_new = self._req("/api/unlock", method="POST", body={"password": "NewMaster#2027"},
                                 headers={"X-PWGraph-Token": token})
        self.assertEqual(c_new, 200)
        self.assertEqual(r_new["mode"], "master")
        code, rv = self._req("/api/reveal?id=1", headers={"X-PWGraph-Token": token})
        self.assertEqual(rv["password"], "SitePw!123")

    def test_manual_sync_push_pull_and_freshness_guards(self):
        """手动云盘同步：未备份标记、上传/恢复、本地较新/云端较新/分叉新鲜度拦截及 history 留存。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}
        sync_dir = os.path.join(self.tmp.name, "gdrive_sync")

        # 1. 配置同步目录 -> cloud_missing + needs_backup=True
        code, cfg = self._req("/api/sync/config", method="POST", body={"sync_dir": sync_dir}, headers=hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(cfg["status"]["relation"], "cloud_missing")
        self.assertTrue(cfg["status"]["needs_backup"])

        # 2. 添加一条账号并手动上传 -> in_sync + 磁盘容器零明文 + 容器头不漏 vault_rev
        self._req("/api/account", method="POST",
                  body={"platform": "DemoSyncOne", "username": "demo_u1", "password": "Pw1!Strong"},
                  headers=hdrs)
        code, push1 = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 200)
        self.assertFalse(push1["skipped"])
        self.assertEqual(push1["status"]["relation"], "in_sync")
        self.assertFalse(push1["status"]["needs_backup"])

        sync_file = os.path.join(sync_dir, "pwgraph-sync.db")
        raw_cloud = open(sync_file, "rb").read()
        self.assertTrue(raw_cloud.startswith(b"PWGRAPH_VAULT_V1"))
        self.assertNotIn(b"DemoSyncOne", raw_cloud)
        hdr_meta, _, _ = VaultRepository._parse_pwv1_bytes(raw_cloud)
        self.assertNotIn("vault_rev", hdr_meta)
        self.assertNotIn("vault_edit_id", hdr_meta)

        # 重复上传同一版本自动跳过
        code, push_dup = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 200)
        self.assertTrue(push_dup["skipped"])

        # 3. 本地再修改 -> local_newer + needs_backup=True；不带 force 从云端恢复必须 409 拦截
        self._req("/api/account", method="POST",
                  body={"platform": "DemoLocalTwo", "username": "demo_u2", "password": "Pw2!Strong"},
                  headers=hdrs)
        code, st_local = self._req("/api/sync/status", headers=hdrs)
        self.assertEqual(st_local["relation"], "local_newer")
        self.assertTrue(st_local["needs_backup"])

        code, pull_blk = self._req("/api/sync/pull", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 409)
        self.assertEqual(pull_blk["code"], "freshness_conflict")

        # 先记下较旧的 v2 快照，再把 v3 推上去（验证 history 留存）
        older_cloud_bytes = raw_cloud
        code, push2 = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(push2["status"]["relation"], "in_sync")
        self.assertEqual(push2["status"]["history_count"], 1)
        newer_cloud_bytes = open(sync_file, "rb").read()

        # 4. 模拟另一台设备同步上来了更新版本 -> cloud_newer；此时直接 push 必须 409 拦截
        with open(sync_file, "wb") as f:
            f.write(older_cloud_bytes)
        code, pull_old_back = self._req("/api/sync/pull", method="POST", body={"force": True}, headers=hdrs)
        self.assertEqual(code, 200)
        with open(sync_file, "wb") as f:
            f.write(newer_cloud_bytes)

        code, st_cn = self._req("/api/sync/status", headers=hdrs)
        self.assertEqual(st_cn["relation"], "cloud_newer")
        self.assertFalse(st_cn["needs_backup"])

        code, push_blk = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 409)
        self.assertEqual(push_blk["code"], "freshness_conflict")

        code, pull_ok = self._req("/api/sync/pull", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 200)
        self.assertFalse(pull_ok["skipped"])
        self.assertEqual(pull_ok["status"]["relation"], "in_sync")
        code, g = self._req("/api/graph", headers=hdrs)
        self.assertEqual(len(g["accounts"]), 2)

        # 5. 分叉场景：从 older_cloud_bytes 分出另一条独立编辑分支写入云端 -> diverged；push/pull 都拦截，force pull 后保留本机快照
        code, _ = self._req("/api/sync/pull", method="POST", body={"force": True}, headers=hdrs)
        # 先构造一条基于 older_cloud_bytes 的独立分支云端备份（模拟另一台设备离线改过）
        fork_dir = os.path.join(self.tmp.name, "fork_device")
        os.makedirs(fork_dir, exist_ok=True)
        fork_db = os.path.join(fork_dir, "vault.db")
        with open(fork_db, "wb") as f:
            f.write(older_cloud_bytes)
        fork_repo = VaultRepository(fork_db)
        fork_repo.open_vault(self.app_mod.STATE["key"])
        fork_repo.save_account(self.app_mod.STATE["key"], {"platform": "DemoOtherDevice", "username": "other_u", "password": "PwB!Strong"})
        fork_bytes = fork_repo.backup_sqlite_bytes()
        fork_repo.close_vault()
        with open(sync_file, "wb") as f:
            f.write(fork_bytes)

        self._req("/api/account", method="POST",
                  body={"platform": "DemoBranchThree", "username": "demo_u3", "password": "Pw3!Strong"},
                  headers=hdrs)
        code, st_div = self._req("/api/sync/status", headers=hdrs)
        self.assertEqual(st_div["relation"], "diverged")
        self.assertTrue(st_div["needs_backup"])
        c_p1, _ = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        c_p2, _ = self._req("/api/sync/pull", method="POST", body={}, headers=hdrs)
        self.assertEqual(c_p1, 409)
        self.assertEqual(c_p2, 409)

        code, pull_f = self._req("/api/sync/pull", method="POST", body={"force": True}, headers=hdrs)
        self.assertEqual(code, 200)
        self.assertEqual(os.listdir(sync_dir), ["pwgraph-sync.db"], "云盘同步目录只应保留单一同步文件，不存历史目录")
        hist_files = os.listdir(self.app_mod.SYNC_HISTORY_DIR)
        self.assertTrue(any(fn.startswith("before-restore-") for fn in hist_files))

    def test_manual_sync_security_and_error_guards(self):
        """手动同步安全边界：禁指本地库目录、损坏文件拒恢复、异密钥需主密码、无 Cookie 拒绝、auto 不续命。"""
        import security as sec
        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}

        # 1. 禁止把同步目录设为本地数据库目录
        code, _ = self._req("/api/sync/config", method="POST",
                            body={"sync_dir": os.path.dirname(os.path.abspath(self.db_path))},
                            headers=hdrs)
        self.assertEqual(code, 400)

        sync_dir = os.path.join(self.tmp.name, "gdrive_sec")
        code, _ = self._req("/api/sync/config", method="POST", body={"sync_dir": sync_dir}, headers=hdrs)
        self.assertEqual(code, 200)
        sync_file = os.path.join(sync_dir, "pwgraph-sync.db")

        # 2. X-PWGraph-Auto: 1 轮询同步状态不续命自动锁
        self.app_mod.STATE["last_active"] -= 100
        moved = self.app_mod.STATE["last_active"]
        code, _ = self._req("/api/sync/status", headers={**hdrs, "X-PWGraph-Auto": "1"})
        self.assertEqual(code, 200)
        self.assertEqual(self.app_mod.STATE["last_active"], moved)

        # 3. 无浏览器会话 Cookie 访问同步接口必须被拒绝
        anon = urllib.request.build_opener()
        for path, method, body in (
            ("/api/sync/status", "GET", None),
            ("/api/sync/push", "POST", b"{}"),
            ("/api/sync/pull", "POST", b"{}"),
        ):
            req = urllib.request.Request(
                f"http://127.0.0.1:{self.port}{path}",
                data=body,
                headers={"Host": f"127.0.0.1:{self.port}", "X-PWGraph-Token": token, "Content-Type": "application/json"},
                method=method,
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                anon.open(req, timeout=HTTP_TIMEOUT)
            self.assertEqual(ctx.exception.code, 401)

        # 4. 损坏的云端文件：状态识别为 cloud_corrupted，恢复返回 400
        with open(sync_file, "wb") as f:
            f.write(b"PWGRAPH_VAULT_V1_BROKEN_DATA")
        code, st_bad = self._req("/api/sync/status", headers=hdrs)
        self.assertEqual(st_bad["relation"], "cloud_corrupted")
        code, pull_bad = self._req("/api/sync/pull", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 400)
        self.assertEqual(pull_bad["code"], "cloud_corrupted")

        # 5. 使用不同主密码的云端备份：先返回 422 要求输入云端主密码，输对后成功恢复并切换会话密钥
        other_dir = os.path.join(self.tmp.name, "other_vault")
        os.makedirs(other_dir, exist_ok=True)
        other_repo = VaultRepository(os.path.join(other_dir, "vault.db"))
        other_repo.init_db()
        osalt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        okey = sec.derive("OtherMaster#2027", osalt, n=sec.SCRYPT_N_STRONG)
        other_repo.open_vault(okey)
        with other_repo.connect() as ocon:
            other_repo.set_meta(ocon, "salt", osalt)
            other_repo.set_meta(ocon, "kdf_n", str(sec.SCRYPT_N_STRONG))
            other_repo.set_meta(ocon, "check", sec.encrypt(okey, "vault-ok"))
        other_repo.save_account(okey, {"platform": "DemoOtherCloud", "username": "cloud_u", "password": "CloudSecret!99"})
        with open(sync_file, "wb") as f:
            f.write(other_repo.backup_sqlite_bytes())
        other_repo.close_vault()

        code, st_dk = self._req("/api/sync/status", headers=hdrs)
        self.assertEqual(st_dk["relation"], "cloud_different_key")
        code, pull_need_pw = self._req("/api/sync/pull", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 422)
        self.assertEqual(pull_need_pw["code"], "cloud_different_key")

        code, pull_with_pw = self._req(
            "/api/sync/pull",
            method="POST",
            body={"cloud_password": "OtherMaster#2027", "force": True},
            headers=hdrs,
        )
        self.assertEqual(code, 200)
        self.assertEqual(pull_with_pw["status"]["relation"], "in_sync")
        code, rv = self._req("/api/reveal?id=1", headers=hdrs)
        self.assertEqual(rv["password"], "CloudSecret!99")

    def test_pwv1_header_strict_whitelist_and_scrubs_deprecated_hint(self):
        """PWV1 容器头严格白名单：老库迁移与旧版 PWV1 解锁均自动擦除明文 hint/hint_positions，并把 auto_lock_minutes 留存加密区。"""
        import sqlite3
        import struct
        import security as sec
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM

        # 1. 老 SQLite 库含废弃 hint/hint_positions 与 auto_lock_minutes=30，迁移为 PWV1 后头里绝不可再现
        legacy_db = os.path.join(self.tmp.name, "legacy_hint.db")
        salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        key = sec.derive("Master#2026", salt)
        con = sqlite3.connect(legacy_db)
        con.executescript(
            """
            CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE identities(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL DEFAULT 'email', value TEXT NOT NULL, label TEXT, ownership TEXT NOT NULL DEFAULT 'self', owner_note TEXT, note TEXT, created_at TEXT, updated_at TEXT);
            CREATE TABLE accounts(id INTEGER PRIMARY KEY AUTOINCREMENT, platform TEXT NOT NULL, username TEXT, password_enc TEXT, url TEXT, category TEXT, note TEXT, created_at TEXT, updated_at TEXT, pinned INTEGER NOT NULL DEFAULT 0, totp_enc TEXT, custom_fields_enc TEXT);
            CREATE TABLE links(account_id INTEGER NOT NULL, identity_id INTEGER NOT NULL, relation TEXT NOT NULL DEFAULT 'bound', PRIMARY KEY(account_id, identity_id));
            CREATE TABLE password_history(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, password_enc TEXT NOT NULL, changed_at TEXT NOT NULL);
            """
        )
        con.execute("INSERT INTO meta VALUES('salt', ?)", (salt,))
        con.execute("INSERT INTO meta VALUES('check', ?)", (sec.encrypt(key, "vault-ok"),))
        con.execute("INSERT INTO meta VALUES('hint', 'M**t***2***')")
        con.execute("INSERT INTO meta VALUES('hint_positions', '[1,4,8]')")
        con.execute("INSERT INTO meta VALUES('auto_lock_minutes', '30')")
        con.execute("INSERT INTO accounts(platform, username, password_enc) VALUES('DemoApp', 'demo_u', ?)", (sec.encrypt(key, "Pw#123"),))
        con.commit()
        con.close()

        repo = VaultRepository(legacy_db)
        self.assertTrue(repo.open_vault(key))
        raw = open(legacy_db, "rb").read()
        self.assertNotIn(b"M**t***2***", raw)
        hdr_meta, _, _ = VaultRepository._parse_pwv1_bytes(raw)
        for forbidden in ("hint", "hint_positions", "auto_lock_minutes"):
            self.assertNotIn(forbidden, hdr_meta)
        with repo.connect() as mcon:
            self.assertEqual(repo.get_meta(mcon, "auto_lock_minutes"), "30")
            self.assertIsNone(repo.get_meta(mcon, "hint"))
        repo.close_vault()

        # 2. 模拟已迁移但头中仍残存 hint / auto_lock_minutes 的旧 PWV1 文件，仅解锁一次即自动洗净磁盘头
        dirty_db = os.path.join(self.tmp.name, "dirty_pwv1.db")
        raw_clean = open(legacy_db, "rb").read()
        hdr2, nonce2, ct2 = VaultRepository._parse_pwv1_bytes(raw_clean)
        dirty_hdr = {**hdr2, "hint": "M**t***2***", "hint_positions": "[1,4,8]", "auto_lock_minutes": "45"}
        dirty_hdr_bytes = json.dumps({"format": 1, "meta": dirty_hdr}, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        dirty_blob = b"PWGRAPH_VAULT_V1" + struct.pack(">I", len(dirty_hdr_bytes)) + dirty_hdr_bytes + nonce2 + ct2
        with open(dirty_db, "wb") as f:
            f.write(dirty_blob)

        repo2 = VaultRepository(dirty_db)
        repo2.open_vault(key)
        raw_scrubbed = open(dirty_db, "rb").read()
        self.assertNotIn(b"M**t***2***", raw_scrubbed)
        scrubbed_hdr, _, _ = VaultRepository._parse_pwv1_bytes(raw_scrubbed)
        self.assertNotIn("hint", scrubbed_hdr)
        self.assertNotIn("hint_positions", scrubbed_hdr)
        self.assertNotIn("auto_lock_minutes", scrubbed_hdr)
        with repo2.connect() as mcon2:
            self.assertEqual(repo2.get_meta(mcon2, "auto_lock_minutes"), "30")
        repo2.close_vault()

    def test_sync_archive_failure_aborts_overwrite(self):
        """覆盖前快照归档失败必须返回 507 并中止覆盖，不能在无备份保护下直接写盘。"""
        from unittest import mock

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}
        sync_dir = os.path.join(self.tmp.name, "gdrive_abort")
        self._req("/api/sync/config", method="POST", body={"sync_dir": sync_dir}, headers=hdrs)

        self._req("/api/account", method="POST",
                  body={"platform": "DemoFirst", "username": "u1", "password": "Pw1!Strong"},
                  headers=hdrs)
        code, _ = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 200)
        sync_file = os.path.join(sync_dir, "pwgraph-sync.db")
        cloud_before = open(sync_file, "rb").read()

        # 再添 1 条后尝试覆盖上传，并模拟本机快照目录写入失败 -> 必须 507 中止且云端原文件不改
        self._req("/api/account", method="POST",
                  body={"platform": "DemoSecond", "username": "u2", "password": "Pw2!Strong"},
                  headers=hdrs)
        local_before = open(self.db_path, "rb").read()
        with mock.patch.object(self.app_mod, "_archive_sync_history", side_effect=OSError("disk full")):
            code_p, res_p = self._req("/api/sync/push", method="POST", body={"force": True}, headers=hdrs)
            self.assertEqual(code_p, 507)
            self.assertEqual(res_p.get("code"), "archive_failed")
            self.assertEqual(open(sync_file, "rb").read(), cloud_before)

            code_r, res_r = self._req("/api/sync/pull", method="POST", body={"force": True}, headers=hdrs)
            self.assertEqual(code_r, 507)
            self.assertEqual(res_r.get("code"), "archive_failed")
            self.assertEqual(open(self.db_path, "rb").read(), local_before)

    def test_atomic_write_retries_on_transient_permission_error(self):
        """Windows 上 os.replace 遭遇瞬时拒绝访问（WinError 5）时应自动短暂退避重试成功。"""
        from unittest import mock
        import vault_db

        target = os.path.join(self.tmp.name, "retry_vault.db")
        repo = VaultRepository(target)
        real_replace = vault_db.os.replace
        calls = {"n": 0}

        def flaky_replace(src, dst):
            calls["n"] += 1
            if calls["n"] <= 2:
                raise PermissionError(5, "拒绝访问")
            return real_replace(src, dst)

        with mock.patch("vault_db.os.replace", side_effect=flaky_replace):
            repo._atomic_write_bytes(b"PWGRAPH_TEST_PAYLOAD")
        self.assertEqual(calls["n"], 3)
        self.assertEqual(open(target, "rb").read(), b"PWGRAPH_TEST_PAYLOAD")

    def test_stepup_auth_required_for_export_and_keyfile(self):
        """已解锁状态下，导出明文 JSON 与生成救援密钥必须再次验证 PIN 码或主密码，且错密码受限流也不续命空闲超时。"""
        import http.client

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}
        self._req("/api/account", method="POST",
                  body={"platform": "DemoStepup", "username": "step_u", "password": "StepSecret!99"},
                  headers=hdrs)

        # 1. GET /api/export 应被拒绝（405）
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=HTTP_TIMEOUT)
        try:
            cookies = "; ".join(f"{c.name}={c.value}" for c in self.jar)
            conn.request("GET", "/api/export", headers={
                "Host": f"127.0.0.1:{self.port}",
                "X-PWGraph-Token": token,
                "Cookie": cookies,
            })
            self.assertEqual(conn.getresponse().status, 405)
        finally:
            conn.close()

        # 2. 不传密码均应被拒：导出允许 PIN 或主密码，生成救援密钥只认主密码
        code, res = self._req("/api/export", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 401)
        self.assertEqual(res.get("code"), "stepup_required")
        code, res = self._req("/api/keyfile_create", method="POST", body={}, headers=hdrs)
        self.assertEqual(code, 410, "旧版密钥生成接口已下线")
        self.assertEqual(res.get("code"), "v1_keyfile_retired")

        # 3. 导出：正确 PIN 码（1234）和正确主密码均可通过
        code_pin, exp_pin = self._req("/api/export", method="POST", body={"password": "1234"}, headers=hdrs)
        self.assertEqual(code_pin, 200)
        self.assertEqual(exp_pin["accounts"][0]["password"], "StepSecret!99")

        # 4. 旧接口即使给对主密码也不再签发（不能再造「改密即废」的 v1 文件）
        code_mk, kf_mk = self._req("/api/keyfile_create", method="POST", body={"password": "Master#2026"}, headers=hdrs)
        self.assertEqual(code_mk, 410)
        self.assertNotIn("content", kf_mk)

        # 5. 错密码不续命空闲自动锁，且连续 5 次触发 429 防爆破
        self.app_mod.STATE["last_active"] -= 120
        before_idle = self.app_mod.STATE["last_active"]
        for i in range(5):
            c, r = self._req("/api/export", method="POST", body={"password": f"wrong-{i}"}, headers=hdrs)
            self.assertEqual(c, 401)
            self.assertEqual(r.get("code"), "stepup_failed")
        self.assertEqual(self.app_mod.STATE["last_active"], before_idle)

        c6, r6 = self._req("/api/export", method="POST", body={"password": "1234"}, headers=hdrs)
        self.assertEqual(c6, 429)
        self.assertEqual(r6.get("code"), "rate_limited")

    def test_secure_clipboard_copy_hash_guarded_clear_and_lock_wipe(self):
        """安全剪贴板：携带防历史标志写入；仅在剪贴板仍是本机复制密文时按摘要擦除，不误清外部新复制内容。"""
        from unittest import mock

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}
        clip_box = {"text": "", "excluded": None}

        def fake_set(text, exclude_history=True):
            clip_box["text"] = text
            clip_box["excluded"] = exclude_history
            return True

        def fake_get():
            return clip_box["text"]

        with mock.patch.object(self.app_mod, "_win32_set_clipboard", side_effect=fake_set), \
             mock.patch.object(self.app_mod, "_win32_get_clipboard_text", side_effect=fake_get):
            # 1. 复制敏感密码 -> 写入并标记 exclude_history=True，内存只留 sha256 不留明文
            code, res = self._req("/api/clipboard_copy", method="POST",
                                  body={"text": "ClipSecret!77", "sensitive": True, "ttl": 30},
                                  headers=hdrs)
            self.assertEqual(code, 200)
            self.assertTrue(res["ok"] and res["native"])
            self.assertEqual(clip_box["text"], "ClipSecret!77")
            self.assertTrue(clip_box["excluded"])

            # 2. 到期清理且外部未改剪贴板 -> 精确擦除
            self.assertTrue(self.app_mod._maybe_clear_clipboard(time.time() + 60))
            self.assertEqual(clip_box["text"], "")

            # 3. 再次复制密码后，模拟用户在其他软件复制了新内容 -> 锁库时不得误删外部内容
            self._req("/api/clipboard_copy", method="POST",
                      body={"text": "ClipSecret!88", "sensitive": True, "ttl": 30},
                      headers=hdrs)
            clip_box["text"] = "UserOtherAppText"
            self._req("/api/lock", method="POST", body={}, headers=hdrs)
            self.assertEqual(clip_box["text"], "UserOtherAppText")

            # 4. 重新解锁再复制后直接锁库（未改动剪贴板）-> 锁库时同步清空残留密码
            self._req("/api/unlock", method="POST", body={"password": "1234"}, headers=hdrs)
            self._req("/api/clipboard_copy", method="POST",
                      body={"text": "ClipSecret!99", "sensitive": True, "ttl": 30},
                      headers=hdrs)
            self._req("/api/lock", method="POST", body={}, headers=hdrs)
            self.assertEqual(clip_box["text"], "")

    def test_secure_clipboard_copy_ttl_zero_skips_auto_clear_but_wipes_on_lock(self):
        """生成器复制传 ttl=0：保留防历史标记，不定时自动清除，仅在手动锁库时擦除。"""
        from unittest import mock

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}
        clip_box = {"text": "", "excluded": None}

        def fake_set(text, exclude_history=True):
            clip_box["text"] = text
            clip_box["excluded"] = exclude_history
            return True

        def fake_get():
            return clip_box["text"]

        with mock.patch.object(self.app_mod, "_win32_set_clipboard", side_effect=fake_set), \
             mock.patch.object(self.app_mod, "_win32_get_clipboard_text", side_effect=fake_get):
            code, res = self._req("/api/clipboard_copy", method="POST",
                                  body={"text": "GenSecret!2026", "sensitive": True, "ttl": 0},
                                  headers=hdrs)
            self.assertEqual(code, 200)
            self.assertTrue(res["ok"] and res["native"])
            self.assertTrue(clip_box["excluded"])

            self.assertFalse(self.app_mod._maybe_clear_clipboard(time.time() + 3600))
            self.assertEqual(clip_box["text"], "GenSecret!2026")

            self._req("/api/lock", method="POST", body={}, headers=hdrs)
            self.assertEqual(clip_box["text"], "")

    def test_category_crud_reorder_persistence_and_delete_preserves_accounts(self):
        """分组持久化、空分组保留、拖拽排序与安全铁律：删除分组绝不删除账号，原组内账号归回未分类。"""
        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}

        # 1. 创建两个空分组及「未分类」保护
        c_empty, r_empty = self._req(
            "/api/category_create", method="POST", body={"name": "EmptyBankGroup"}, headers=hdrs
        )
        self.assertEqual(c_empty, 200)
        self.assertEqual(r_empty["name"], "EmptyBankGroup")

        c_dev, _ = self._req(
            "/api/category_create", method="POST", body={"name": "DevGroup"}, headers=hdrs
        )
        self.assertEqual(c_dev, 200)

        c_bad, _ = self._req(
            "/api/category_create", method="POST", body={"name": "未分类"}, headers=hdrs
        )
        self.assertEqual(c_bad, 400)

        # 2. 新建带密码/TOTP/自定义字段/绑定身份的账号，以及一条无分类账号
        _, a1 = self._req("/api/account", method="POST", body={
            "platform": "DemoRepo",
            "username": "dev_user1",
            "password": "DevSecret!123",
            "category": "DevGroup",
            "totp_secret": "JBSWY3DPEHPK3PXP",
            "custom_fields": [{"label": "恢复码", "value": "REC-9988", "secret": True}],
            "new_identities": [{"kind": "email", "value": "dev1@example.com"}],
        }, headers=hdrs)
        _, a2 = self._req("/api/account", method="POST", body={
            "platform": "DemoCloud",
            "username": "dev_user2",
            "password": "DevSecret!456",
            "category": "DevGroup",
        }, headers=hdrs)
        _, a3 = self._req("/api/account", method="POST", body={
            "platform": "DemoMisc",
            "username": "misc_user",
            "password": "MiscSecret!789",
        }, headers=hdrs)
        aid1, aid2, aid3 = a1["id"], a2["id"], a3["id"]

        # 修改一次密码生成历史密码，验证后续删组不影响历史密码
        self._req("/api/account", method="POST", body={
            "id": aid1,
            "platform": "DemoRepo",
            "username": "dev_user1",
            "password": "DevSecret!234",
            "category": "DevGroup",
        }, headers=hdrs)

        # 3. 拖拽重排分组顺序并把「未分类」插在中间位置，锁库再解锁后顺序与空分组必须持久化保留
        code_ro, res_ro = self._req(
            "/api/category_reorder",
            method="POST",
            body={"order": ["DevGroup", "EmptyBankGroup"], "uncategorized_index": 1},
            headers=hdrs,
        )
        self.assertEqual(code_ro, 200)
        self.assertEqual(res_ro["order"], ["DevGroup", "EmptyBankGroup"])

        self._req("/api/lock", method="POST", body={}, headers=hdrs)
        self._req("/api/unlock", method="POST", body={"password": "1234"}, headers=hdrs)
        _, g1 = self._req("/api/graph", headers=hdrs)
        self.assertEqual(g1["categories"], ["DevGroup", "EmptyBankGroup"])
        self.assertEqual(g1["uncategorized_index"], 1)

        # 4. 重命名分组 -> 组内账号同步更新，且排序位置保留
        code_rn, res_rn = self._req(
            "/api/category_rename",
            method="POST",
            body={"old_name": "DevGroup", "new_name": "Engineering"},
            headers=hdrs,
        )
        self.assertEqual(code_rn, 200)
        self.assertEqual(res_rn["updated_accounts"], 2)
        _, g2 = self._req("/api/graph", headers=hdrs)
        self.assertEqual(g2["categories"], ["Engineering", "EmptyBankGroup"])
        acc_map2 = {x["id"]: x for x in g2["accounts"]}
        self.assertEqual(acc_map2[aid1]["category"], "Engineering")
        self.assertEqual(acc_map2[aid2]["category"], "Engineering")

        # 5. 删除分组铁律：「未分类」禁删；删除 Engineering 后，3 个账号全部完好保留且 aid1/aid2 归回未分类
        c_del_uncat, _ = self._req("/api/category_delete", method="POST", body={"name": "未分类"}, headers=hdrs)
        self.assertEqual(c_del_uncat, 400)

        code_del, res_del = self._req(
            "/api/category_delete", method="POST", body={"name": "Engineering"}, headers=hdrs
        )
        self.assertEqual(code_del, 200)
        self.assertEqual(res_del["deleted"], "Engineering")
        self.assertEqual(res_del["moved_to_uncategorized"], 2)

        _, g3 = self._req("/api/graph", headers=hdrs)
        self.assertEqual(len(g3["accounts"]), 3, "删除分组绝对不能删除账号本身")
        self.assertEqual(g3["categories"], ["EmptyBankGroup"])
        acc_map3 = {x["id"]: x for x in g3["accounts"]}
        self.assertEqual(acc_map3[aid1]["category"], "")
        self.assertEqual(acc_map3[aid2]["category"], "")
        self.assertEqual(acc_map3[aid3]["category"], "")

        # 核对账号密码、TOTP、自定义字段、历史密码与绑定身份全部完好无损
        _, rv1 = self._req(f"/api/reveal?id={aid1}", headers=hdrs)
        self.assertEqual(rv1["password"], "DevSecret!234")
        _, tp1 = self._req(f"/api/totp?id={aid1}", headers=hdrs)
        self.assertTrue(tp1["has_totp"])
        _, cf1 = self._req(f"/api/custom_fields?id={aid1}", headers=hdrs)
        self.assertEqual(cf1["fields"][0]["value"], "REC-9988")
        _, hs1 = self._req(f"/api/history?id={aid1}", headers=hdrs)
        self.assertEqual(hs1["history"][0]["password"], "DevSecret!123")
        self.assertTrue(any(l["account_id"] == aid1 for l in g3["links"]))

    def test_batch_category_revision_bump_pwv1_privacy_and_export_import(self):
        """批量改分组联动云端待备份修订号，PWV1 容器头严格白名单且零分类明文泄露，JSON 导入导出兼容分类顺序。"""
        import vault_db

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}
        sync_dir = os.path.join(self.tmp.name, "sync_cat")
        self._req("/api/sync/config", method="POST", body={"sync_dir": sync_dir}, headers=hdrs)

        ids = []
        for idx in range(3):
            _, acc = self._req("/api/account", method="POST", body={
                "platform": f"DemoBatch{idx}",
                "username": f"u{idx}",
                "password": f"PassBatch!{idx}9",
            }, headers=hdrs)
            ids.append(acc["id"])

        # 先上传一版基线 -> in_sync
        code_push, _ = self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        self.assertEqual(code_push, 200)
        _, st0 = self._req("/api/sync/status", headers=hdrs)
        self.assertFalse(st0["needs_backup"])
        rev_before = st0["local"]["rev"]

        # 批量移入新分组 SecretCategoryAlpha99 -> rev 递增且 needs_backup=True
        secret_cat = "SecretCategoryAlpha99"
        code_bm, res_bm = self._req(
            "/api/accounts_batch_category",
            method="POST",
            body={"account_ids": ids[:2], "category": secret_cat},
            headers=hdrs,
        )
        self.assertEqual(code_bm, 200)
        self.assertEqual(res_bm["updated"], 2)
        self.assertEqual(res_bm["category"], secret_cat)

        _, st1 = self._req("/api/sync/status", headers=hdrs)
        self.assertGreater(st1["local"]["rev"], rev_before)
        self.assertTrue(st1["needs_backup"])

        # 再批量归回未分类，且确保 SecretCategoryAlpha99 作为空分组保留在排序表
        code_bu, res_bu = self._req(
            "/api/accounts_batch_category",
            method="POST",
            body={"account_ids": [ids[0]], "category": "未分类"},
            headers=hdrs,
        )
        self.assertEqual(code_bu, 200)
        self.assertEqual(res_bu["category"], "")
        _, g = self._req("/api/graph", headers=hdrs)
        self.assertIn(secret_cat, g["categories"])
        acc_map = {x["id"]: x for x in g["accounts"]}
        self.assertEqual(acc_map[ids[0]]["category"], "")
        self.assertEqual(acc_map[ids[1]]["category"], secret_cat)

        # 锁库检查磁盘 PWV1 容器与未加密白名单：严禁出现分类名或 cat_uncat_index
        self._req("/api/category_reorder", method="POST", body={"order": [secret_cat], "uncategorized_index": 0}, headers=hdrs)
        self._req("/api/lock", method="POST", body={}, headers=hdrs)
        raw = open(self.db_path, "rb").read()
        self.assertTrue(raw.startswith(b"PWGRAPH_VAULT_V1"))
        self.assertNotIn(secret_cat.encode("utf-8"), raw)
        self.assertNotIn(b"cat_uncat_index", raw)
        hdr_meta, _, _ = VaultRepository._parse_pwv1_bytes(raw)
        self.assertTrue(set(hdr_meta.keys()).issubset(vault_db._PUBLIC_HEADER_META_KEYS))
        self.assertNotIn("cat_uncat_index", vault_db._PUBLIC_HEADER_META_KEYS)

        # 解锁导出 JSON 并导入到新隔离库，验证分类顺序保留
        self._req("/api/unlock", method="POST", body={"password": "1234"}, headers=hdrs)
        self._req("/api/category_create", method="POST", body={"name": "EmptyExportedCat"}, headers=hdrs)
        code_exp, exp = self._req("/api/export", method="POST", body={"password": "1234"}, headers=hdrs)
        self.assertEqual(code_exp, 200)
        self.assertEqual(exp["categories"], [secret_cat, "EmptyExportedCat"])

        imp_repo = VaultRepository(os.path.join(self.tmp.name, "imp.db"))
        imp_repo.init_db()
        import security as sec
        imp_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        imp_key = sec.derive("ImpMaster!2026", imp_salt)
        imp_repo.open_vault(imp_key)
        imp_repo.import_plain(imp_key, exp, mode="merge")
        imp_graph = imp_repo.build_graph_and_audit(imp_key)
        self.assertEqual(imp_graph["categories"], [secret_cat, "EmptyExportedCat"])
        imp_repo.close_vault()

    def test_privacy_mask_config_defaults_persistence_and_security(self):
        """全局隐私遮罩范围配置：默认只遮账号/绑定身份（平台与分类不遮），支持自定义持久化、递增 rev 且不落入 PWV1 明文头。"""
        import vault_db

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}

        # 1. 默认配置：default_on=True，username/identities 为 True，platform/category/url 为 False
        code_g, g0 = self._req("/api/graph", headers=hdrs)
        self.assertEqual(code_g, 200)
        pm0 = g0["privacy_mask_config"]
        self.assertTrue(pm0["default_on"])
        self.assertEqual(pm0["fields"], {
            "username": True,
            "identities": True,
            "url": False,
            "platform": False,
            "category": False,
        })

        # 2. 全不选必须返回 400 拒绝
        code_bad, res_bad = self._req(
            "/api/preferences",
            method="POST",
            body={"privacy_mask_config": {
                "default_on": True,
                "fields": {"username": False, "identities": False, "url": False, "platform": False, "category": False},
            }},
            headers=hdrs,
        )
        self.assertEqual(code_bad, 400)
        self.assertIn("error", res_bad)

        # 3. 自定义配置并检查 rev 递增、跨锁库/解锁持久化
        sync_dir = os.path.join(self.tmp.name, "sync_pm")
        self._req("/api/sync/config", method="POST", body={"sync_dir": sync_dir}, headers=hdrs)
        self._req("/api/sync/push", method="POST", body={}, headers=hdrs)
        _, st0 = self._req("/api/sync/status", headers=hdrs)
        rev_before = st0["local"]["rev"]

        custom_pm = {
            "default_on": False,
            "fields": {"username": True, "identities": False, "url": True, "platform": True, "category": False},
        }
        code_p, res_p = self._req(
            "/api/preferences",
            method="POST",
            body={"privacy_mask_config": custom_pm},
            headers=hdrs,
        )
        self.assertEqual(code_p, 200)
        self.assertEqual(res_p["privacy_mask_config"], custom_pm)

        _, st1 = self._req("/api/sync/status", headers=hdrs)
        self.assertGreater(st1["local"]["rev"], rev_before)
        self.assertTrue(st1["needs_backup"])

        self._req("/api/lock", method="POST", body={}, headers=hdrs)
        raw = open(self.db_path, "rb").read()
        self.assertNotIn(b"privacy_mask_config", raw)
        hdr_meta, _, _ = VaultRepository._parse_pwv1_bytes(raw)
        self.assertNotIn("privacy_mask_config", hdr_meta)
        self.assertNotIn("privacy_mask_config", vault_db._PUBLIC_HEADER_META_KEYS)

        self._req("/api/unlock", method="POST", body={"password": "1234"}, headers=hdrs)
        _, g1 = self._req("/api/graph", headers=hdrs)
        self.assertEqual(g1["privacy_mask_config"], custom_pm)

    def test_update_credential_password_email_phone_optional_history_and_reencrypt(self):
        """凭据更新：密码/邮箱/手机各自可选是否归档旧值；换绑只解除本账号旧绑定，不删身份本体。"""
        import sync_merge

        self._bind_env("env-aaaa")
        token = self._init_vault()
        hdrs = {"X-PWGraph-Token": token}

        _, e1 = self._req("/api/identity", method="POST",
                          body={"kind": "email", "value": "old@example.com", "label": "主力"}, headers=hdrs)
        _, p1 = self._req("/api/identity", method="POST",
                          body={"kind": "phone", "value": "13800001111"}, headers=hdrs)
        old_email_id, old_phone_id = e1["id"], p1["id"]

        pw_old = "Cred" + "Old#2026"
        pw_shared = "Shared" + "Pw#2026"
        pw_new = "Cred" + "New#2026"
        _, acc_a = self._req("/api/account", method="POST", body={
            "platform": "CredDemo",
            "username": "cred_user",
            "password": pw_old,
            "identity_ids": [old_email_id, old_phone_id],
        }, headers=hdrs)
        aid = acc_a["id"]
        _, acc_b = self._req("/api/account", method="POST", body={
            "platform": "CredShared",
            "username": "shared_user",
            "password": pw_shared,
            "identity_ids": [old_email_id],
        }, headers=hdrs)

        # 1. 更新密码并归档旧密码
        code_pw, res_pw = self._req("/api/account_update_credential", method="POST", body={
            "account_id": aid, "kind": "password",
            "new_password": pw_new, "save_old_to_history": True,
        }, headers=hdrs)
        self.assertEqual(code_pw, 200)
        self.assertTrue(res_pw["archived_old"])
        _, rv = self._req(f"/api/reveal?id={aid}", headers=hdrs)
        self.assertEqual(rv["password"], pw_new)

        # 新密码与当前一致 -> 400
        code_same, _ = self._req("/api/account_update_credential", method="POST", body={
            "account_id": aid, "kind": "password",
            "new_password": pw_new, "save_old_to_history": False,
        }, headers=hdrs)
        self.assertEqual(code_same, 400)

        # 2. 换绑邮箱并归档旧邮箱
        code_em, res_em = self._req("/api/account_update_credential", method="POST", body={
            "account_id": aid, "kind": "email", "old_identity_id": old_email_id,
            "new_value": "new@example.com", "new_label": "新主力", "save_old_to_history": True,
        }, headers=hdrs)
        self.assertEqual(code_em, 200)
        self.assertTrue(res_em["archived_old"])
        self.assertIsNotNone(res_em["new_identity_id"])

        # 3. 换绑手机但不归档
        code_ph, res_ph = self._req("/api/account_update_credential", method="POST", body={
            "account_id": aid, "kind": "phone", "old_identity_id": old_phone_id,
            "new_value": "13900002222", "save_old_to_history": False,
        }, headers=hdrs)
        self.assertEqual(code_ph, 200)
        self.assertFalse(res_ph["archived_old"])

        # 4. 图谱校验：本账号只绑新邮箱与新手机；旧身份本体仍在，另一账号的旧邮箱绑定完好
        _, g = self._req("/api/graph", headers=hdrs)
        ident_by_id = {i["id"]: i for i in g["identities"]}
        ident_by_val = {i["value"]: i for i in g["identities"]}
        a_links = {ident_by_id[l["identity_id"]]["value"] for l in g["links"] if l["account_id"] == aid}
        self.assertEqual(a_links, {"new@example.com", "13900002222"})
        self.assertIn("old@example.com", ident_by_val)
        self.assertIn("13800001111", ident_by_val)
        b_links = {ident_by_id[l["identity_id"]]["value"]
                   for l in g["links"] if l["account_id"] == acc_b["id"]}
        self.assertEqual(b_links, {"old@example.com"})

        # 5. 历史恰好两条：一条旧密码、一条旧邮箱（手机未勾选不归档）
        _, hs = self._req(f"/api/history?id={aid}", headers=hdrs)
        hist = hs["history"]
        self.assertEqual(len(hist), 2)
        self.assertEqual(sorted(x["kind"] for x in hist), ["email", "password"])
        em_hist = next(x for x in hist if x["kind"] == "email")
        self.assertEqual(em_hist["value"], "old@example.com")
        self.assertEqual(em_hist["label"], "主力")
        # password 字段向后兼容等于 value
        self.assertEqual(em_hist["password"], "old@example.com")
        pw_hist = next(x for x in hist if x["kind"] == "password")
        self.assertEqual(pw_hist["value"], pw_old)

        # 6. 备用验证码：保存 4 条 -> 删 1 条剩 3 条；不存在的账号 404
        rc_codes = ["AAAA1111", "BBBB2222", "CCCC3333", "DDDD4444"]
        code_rc, res_rc = self._req("/api/recovery_codes", method="POST",
                                    body={"account_id": aid, "codes": rc_codes}, headers=hdrs)
        self.assertEqual(code_rc, 200)
        self.assertEqual(res_rc["codes"], rc_codes)
        code_rc2, _ = self._req("/api/recovery_codes", method="POST",
                                body={"account_id": aid, "codes": rc_codes[1:]}, headers=hdrs)
        self.assertEqual(code_rc2, 200)
        _, got_rc = self._req(f"/api/recovery_codes?id={aid}", headers=hdrs)
        self.assertEqual(got_rc["codes"], rc_codes[1:])
        code_miss, _ = self._req("/api/recovery_codes?id=999999", headers=hdrs)
        self.assertEqual(code_miss, 404)

        # 7. 同步摘要冒烟：备用码藏在 custom_fields_enc 内，改动必须改变 logical_digest
        v1 = sync_merge.read_view_con(self.app_mod.REPO._mem_con, self.app_mod.STATE["key"], "pc")
        d1 = sync_merge.logical_digest(v1)
        self.assertEqual(len(d1), 64)
        self.assertEqual(len(v1.history), 2)
        self._req("/api/recovery_codes", method="POST",
                  body={"account_id": aid, "codes": rc_codes[1:] + ["EEEE5555"]}, headers=hdrs)
        v2 = sync_merge.read_view_con(self.app_mod.REPO._mem_con, self.app_mod.STATE["key"], "pc")
        self.assertNotEqual(sync_merge.logical_digest(v2), d1)

        # 8. 锁库后磁盘 PWV1 字节流不含明文；解锁后历史与备用码完好
        self._req("/api/lock", method="POST", body={}, headers=hdrs)
        raw = open(self.db_path, "rb").read()
        self.assertTrue(raw.startswith(b"PWGRAPH_VAULT_V1"))
        for plain in (pw_old.encode("utf-8"), b"old@example.com", b"AAAA1111"):
            self.assertNotIn(plain, raw)

        self._req("/api/unlock", method="POST", body={"password": "1234"}, headers=hdrs)
        _, hs2 = self._req(f"/api/history?id={aid}", headers=hdrs)
        self.assertEqual(len(hs2["history"]), 2)
        _, rc2 = self._req(f"/api/recovery_codes?id={aid}", headers=hdrs)
        self.assertEqual(rc2["codes"], rc_codes[1:] + ["EEEE5555"])


class TestRecoveryCodesParsing(unittest.TestCase):
    """职责：锁定 2FA 备用验证码粘贴解析口径（与桌面端 parseRecoveryCodesLocal 同一份规则）。
    数据源与口径：纯字符串函数，不读写数据库；涵盖序号/项目符号、Google 两段格式、
    中文说明行跳过、无分隔符粘连按位切分与历史信封编解码。
    """

    def test_parse_recovery_codes_formats_and_glued_splitting(self):
        import vault_db as vdb

        # 序号 / 项目符号多行
        codes, auto = vdb.parse_recovery_codes("1. abcd-1234\n2) efgh-5678\n- ijkl-9012")
        self.assertEqual(codes, ["abcd-1234", "efgh-5678", "ijkl-9012"])
        self.assertEqual(auto, 0)

        # Google 两段空格格式整行保留（含每段仅 3 位的短格式）
        self.assertEqual(vdb.parse_recovery_codes("1234 5678\n9012 3456")[0],
                         ["1234 5678", "9012 3456"])
        self.assertEqual(vdb.parse_recovery_codes("123 456")[0], ["123 456"])
        # 连字符短格式不丢
        self.assertEqual(vdb.parse_recovery_codes("abc-def-ghi")[0], ["abc-def-ghi"])

        # 中文说明行跳过 + 逗号/分号/空白拆分
        mixed = "以下是备用验证码：\nAAAA1111, BBBB2222; CCCC3333 DDDD4444"
        self.assertEqual(vdb.parse_recovery_codes(mixed)[0],
                         ["AAAA1111", "BBBB2222", "CCCC3333", "DDDD4444"])

        # 32 位纯字母数字粘连串：自动按 8 位拆 4 条
        codes, auto = vdb.parse_recovery_codes("ABCD1234EFGH5678IJKL9012MNOP3456")
        self.assertEqual(auto, 8)
        self.assertEqual(codes, ["ABCD1234", "EFGH5678", "IJKL9012", "MNOP3456"])

        # 连字符粘连串：按成对连字符组拆开
        codes, auto = vdb.parse_recovery_codes("abcd-1234efgh-5678ijkl-9012")
        self.assertEqual(len(codes), 3)
        self.assertEqual("".join(codes), "abcd-1234efgh-5678ijkl-9012")
        self.assertEqual(auto, 0)
        # 5-5 连字符组（GitHub 式）粘连
        self.assertEqual(vdb.parse_recovery_codes("abcde-12345fghij-67890")[0],
                         ["abcde-12345", "fghij-67890"])
        # 单条多段连字符恢复码：整体保留，绝不被拆散（逐段拼接，避免源码里出现完整凭证形态）
        dash4 = "-".join(["A1B2", "C3D4", "E5F6", "G7H8"])
        self.assertEqual(vdb.parse_recovery_codes(dash4)[0], [dash4])

        # 手动指定位宽：6 位定长切分
        codes, auto = vdb.parse_recovery_codes("ABCDEF123456GHIJKL", chunk_len=6)
        self.assertEqual(auto, 6)
        self.assertEqual(codes, ["ABCDEF", "123456", "GHIJKL"])
        # 越界位宽被夹到 4..32
        self.assertEqual(vdb.parse_recovery_codes("ABCDEFGH", chunk_len=1)[1], 4)

        # 去重保序 + 单次上限 200 条
        many = "\n".join(f"CODE{i:04d}" for i in range(205))
        codes = vdb.parse_recovery_codes(many)[0]
        self.assertEqual(len(codes), 200)
        self.assertEqual(codes[0], "CODE0000")
        self.assertEqual(codes[-1], "CODE0199")
        self.assertEqual(vdb.parse_recovery_codes("AAAA1111\nAAAA1111\nBBBB2222")[0],
                         ["AAAA1111", "BBBB2222"])

        # 历史信封：密码不加前缀，邮箱/手机带前缀往返，旧无前缀明文按密码解码
        self.assertEqual(vdb.encode_history_entry("password", "Pw!123", "ignored"), "Pw!123")
        env = vdb.encode_history_entry("email", " a@b.com ", " 主力 ")
        self.assertTrue(env.startswith(vdb.HISTORY_ENVELOPE_PREFIX))
        self.assertEqual(vdb.decode_history_entry(env),
                         {"kind": "email", "value": "a@b.com", "label": "主力"})
        env_ph = vdb.encode_history_entry("phone", "13800001111", "")
        self.assertEqual(vdb.decode_history_entry(env_ph)["kind"], "phone")
        self.assertEqual(vdb.decode_history_entry("legacy-pass"),
                         {"kind": "password", "value": "legacy-pass", "label": ""})


if __name__ == "__main__":
    unittest.main(verbosity=2)

