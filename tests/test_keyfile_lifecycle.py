#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：U 盘密钥文件生命周期回归测试——重置主密码后密钥继续有效、改主密码时必须
      处理密钥文件（提供或显式停用）、停用密钥文件必须验明身份。
设计初心：密钥文件是忘记主密码时最后一道找回手段，任何"静默作废"都是灾难级缺陷，
          因此把它当成独立契约用真实 HTTP 请求端到端锁死，而不是只测内部函数。
数据源与口径：每个用例独立临时目录与独立端口；全部走 /api/*，不触碰生产 data/vault.db。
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
import time
import unittest
import urllib.error
import urllib.request

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

HTTP_TIMEOUT = 30

MASTER_A = "MasterPass123!"
MASTER_B = "NewMaster456!"
MASTER_C = "NewMaster456"


class TestKeyfileLifecycle(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "kf_test.db")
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

    def _header_meta(self):
        with open(self.db_path, "rb") as f:
            blob = f.read()
        meta, _nonce, _ct = self.app_mod.VaultRepository._parse_pwv1_bytes(blob)
        return meta

    def _install_v1_keyfile(self, master=MASTER_A):
        """测试用：直接写一份 1.3.x 风格的 v1 密钥记录（等价于已下线的生成接口）。

        1.4.0 起 /api/keyfile_create 返回 410，但「旧库里的 v1 密钥还能用」这条兼容性
        必须继续测，所以绕过接口直接造底层状态。
        """
        from security import derive, encrypt, parse_kdf_n
        header = self._header_meta()
        mk = derive(master, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        k = secrets.token_bytes(32)
        repo = self.app_mod.REPO
        repo.open_vault(mk)
        with repo.connect() as con:
            repo.set_meta(con, "fwrap", encrypt(k, base64.b64encode(mk).decode("ascii")))
            repo.set_meta(con, "fwrap_key_epoch", repo.get_meta(con, "key_epoch") or "1")
            repo.set_meta(con, "fwrap_created_at", str(int(time.time() * 1000)))
        return base64.b64encode(k).decode("ascii")

    def _init_with_keyfile(self):
        code, _ = self._req("/api/init", {"master": MASTER_A, "quick": "1234"})
        self.assertEqual(code, 200)
        self._status()
        return self._install_v1_keyfile()

    def test_reset_by_keyfile_keeps_keyfile_usable(self):
        """用密钥重置主密码后，同一把密钥文件必须继续能解锁。"""
        kf = self._init_with_keyfile()

        code, res = self._req(
            "/api/reset_by_keyfile",
            {"data": kf, "new_master": MASTER_B, "new_quick": "5678"},
        )
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("ok"))

        self.assertTrue(self._status().get("has_keyfile"), "重置后密钥文件不能被删除")
        code, _ = self._req("/api/unlock_file", {"data": kf})
        self.assertEqual(code, 200, "重置后密钥文件应仍能解锁")
        code, _ = self._req("/api/unlock", {"password": MASTER_B})
        self.assertEqual(code, 200, "新主密码应能解锁")

    def test_reset_by_keyfile_rejects_wrong_keyfile(self):
        """错误的密钥文件不能重置，且原密码必须仍然有效（库未被改动）。"""
        self._init_with_keyfile()
        # 32 字节的合法密钥文件，但不是本库那把
        bogus = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        code, res = self._req(
            "/api/reset_by_keyfile",
            {"data": bogus, "new_master": MASTER_B, "new_quick": "5678"},
        )
        self.assertEqual(code, 401, res)
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, "失败的重置不能影响原库")

    def test_change_master_keeps_keyfile_registered_but_stale(self):
        """改主密码后密钥文件不会被删，但只对旧备份有效；界面靠世代号看出这件事。"""
        kf = self._init_with_keyfile()
        code, res = self._req("/api/change_master", {"old": MASTER_A, "new": MASTER_B, "quick": "1234"})
        self.assertEqual(code, 200, res)
        self.assertFalse(res.get("keyfile_reset"))
        st = self._status()
        self.assertTrue(st.get("has_keyfile"), "密钥文件不能被静默删掉")
        self.assertTrue(st.get("keyfile_stale"), "换过钥匙后应标成只对旧备份有效")
        code, _ = self._req("/api/unlock_file", {"data": kf})
        self.assertNotEqual(code, 200, "旧一代的密钥打不开新库")
        code, _ = self._req("/api/unlock", {"password": MASTER_B})
        self.assertEqual(code, 200)

    def test_repeated_password_changes_do_not_touch_keyfile(self):
        """连改两次密码：密钥文件一直在原位、一直标着只对旧备份有效，库不记历史。"""
        kf = self._init_with_keyfile()
        for old, new in ((MASTER_A, MASTER_B), (MASTER_B, MASTER_C)):
            code, res = self._req("/api/change_master", {"old": old, "new": new, "quick": "1234"})
            self.assertEqual(code, 200, res)
        st = self._status()
        self.assertTrue(st.get("has_keyfile"))
        self.assertTrue(st.get("keyfile_stale"))
        code, _ = self._req("/api/unlock", {"password": MASTER_C})
        self.assertEqual(code, 200)
        self.assertTrue(kf)

    def test_old_password_still_rejected_after_changes(self):
        """链条让密钥文件一直能用，但不能让旧主密码也能用。"""
        self._init_with_keyfile()
        code, _ = self._req("/api/change_master", {"old": MASTER_A, "new": MASTER_B, "quick": "1234"})
        self.assertEqual(code, 200)
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertNotEqual(code, 200, "旧主密码必须失效")

    def test_disable_requires_verification(self):
        """停用密钥文件必须验身份：空验证、错密码都拒绝，正确密码才通过。"""
        kf = self._init_with_keyfile()

        code, res = self._req("/api/keyfile_disable", {})
        self.assertEqual(code, 401, res)
        self.assertTrue(self._status().get("has_keyfile"), "验证失败不能删掉密钥")

        code, res = self._req("/api/keyfile_disable", {"password": "wrong-pass"})
        self.assertEqual(code, 401, res)
        self.assertTrue(self._status().get("has_keyfile"))

        code, res = self._req("/api/keyfile_disable", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        self.assertFalse(self._status().get("has_keyfile"))
        code, _ = self._req("/api/unlock_file", {"data": kf})
        self.assertNotEqual(code, 200)

    def test_disable_always_needs_master_password(self):
        """停用一律验主密码：只给密钥文件不行（已过期的旧文件更不该再有任何权限）。"""
        kf = self._init_with_keyfile()
        code, res = self._req("/api/keyfile_disable", {"data": kf})
        self.assertEqual(code, 401, "不能光凭文件就作废一把还能开库的密钥")
        self.assertTrue(self._status().get("has_keyfile"), "不能偷偷删掉")

        # 改一次主密码，这把密钥变成只对旧备份有效的过期记录
        code, _ = self._req("/api/change_master", {"old": MASTER_A, "new": MASTER_B, "quick": "1234"})
        self.assertEqual(code, 200)
        self.assertTrue(self._status().get("keyfile_stale"))
        code, res = self._req("/api/keyfile_disable", {"data": kf})
        self.assertEqual(code, 401, "过期记录也一样：不接受文件作为凭证")
        self.assertTrue(self._status().get("has_keyfile"), "过期记录也得等主密码来清")

        code, res = self._req("/api/keyfile_disable", {"password": MASTER_B})
        self.assertEqual(code, 200, res)
        self.assertFalse(self._status().get("has_keyfile"))

    def test_disable_rotates_key_and_clears_quick(self):
        """停用一把还能开库的密钥 = 作废旧钥匙：必须换盐换主钥匙，断掉「丢失密钥+旧备份」那条路。"""
        kf = self._init_with_keyfile()
        salt_before = self._header_meta()["salt"]
        self.assertTrue(self._status().get("has_quick"))

        code, res = self._req("/api/keyfile_disable", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("rotated"))
        self.assertTrue(res.get("quick_disabled"))
        self.assertNotEqual(self._header_meta()["salt"], salt_before, "停用必须轮换盐值")
        self.assertFalse(self._status().get("has_quick"), "旧 PIN 包裹体已失效，必须清掉")

        code, _ = self._req("/api/unlock_file", {"data": kf})
        self.assertNotEqual(code, 200, "停用后这份文件不能再开当前库")
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, "主密码不变，仍能解锁")

    def test_key_created_at_recorded_and_refreshed(self):
        """库里记着当前钥匙的出生时间；换钥匙后必须刷新。"""
        self._init_with_keyfile()
        first = str(self._status().get("key_created_at") or "")
        self.assertTrue(first.isdigit(), first)
        time.sleep(0.02)
        code, res = self._req("/api/change_master", {"old": MASTER_A, "new": MASTER_B, "quick": "1234"})
        self.assertEqual(code, 200, res)
        second = str(self._status().get("key_created_at") or "")
        self.assertTrue(second.isdigit(), second)
        self.assertGreater(int(second), int(first), "换钥匙后时间必须更新")

    def test_inspect_vault_file_reads_key_time_without_password(self):
        """旧备份可以不解锁就查出钥匙时间与有无密钥文件。"""
        kf = self._init_with_keyfile()
        self.assertTrue(kf)
        with open(self.db_path, "rb") as f:
            blob = f.read()
        code, res = self._req("/api/inspect_vault_file", {"data": base64.b64encode(blob).decode("ascii")})
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("ok"))
        self.assertTrue(str(res.get("key_created_at") or "").isdigit())
        self.assertTrue(res.get("has_keyfile"))
        self.assertTrue(str(res.get("keyfile_created_at") or "").isdigit())

    def test_inspect_rejects_non_vault_bytes(self):
        self._init_with_keyfile()
        code, res = self._req("/api/inspect_vault_file",
                               {"data": base64.b64encode(b"not a vault").decode("ascii")})
        self.assertEqual(code, 400, res)


if __name__ == "__main__":
    unittest.main()
