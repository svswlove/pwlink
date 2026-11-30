#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：新版（X25519）救援密钥清单的生命周期回归——登记上限、备注名只留加密区、
      改密后仍可用、移除即轮换主钥匙、明文头被抹或密封盒过期时自愈。
设计初心：这些路径任何一条断掉，用户都会在「忘了主密码」那天才发现 U 盘里的文件是废纸，
          所以每条都用真实 HTTP 请求端到端跑，不测内部函数就算数。
数据源与口径：每个用例独立临时目录与端口；只碰临时库，不触碰 data/vault.db。
上下游调用关系：导入仓库根目录 app.py；被 CI 的 pytest 门禁执行。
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

HTTP_TIMEOUT = 30

MASTER_A = "MasterPass123!"
MASTER_B = "NewMaster456!"
MASTER_C = "NewMaster456"
MASTER_D = "{{SECRET_epbs3vxx}}"
PIN = "1234"


class TestKfEntries(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        os.environ["PWGRAPH_DB_PATH"] = os.path.join(self.tmp.name, "kf2_test.db")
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

    def _init(self):
        code, res = self._req("/api/init", {"master": MASTER_A, "quick": PIN})
        self.assertEqual(code, 200, res)
        self._status()

    def _create(self, label=""):
        code, res = self._req("/api/kf_create", {"password": MASTER_A, "label": label})
        self.assertEqual(code, 200, res)
        return res

    def _header_meta(self):
        with open(self.db_path, "rb") as f:
            blob = f.read()
        meta, _nonce, _ct = self.app_mod.VaultRepository._parse_pwv1_bytes(blob)
        return meta

    # ------------------------------------------------------------------ 登记与上限
    def test_create_five_then_sixth_rejected(self):
        self._init()
        contents = []
        for i in range(5):
            res = self._create(f"U盘{i + 1}")
            self.assertTrue(res["content"].startswith("pwlink-kf-v2:"))
            contents.append(res["content"])
        code, res = self._req("/api/kf_create", {"password": MASTER_A, "label": "第六把"})
        self.assertEqual(code, 400, res)
        self.assertIn("5", res.get("error", ""))
        # 五把都还能开库
        for c in contents:
            code, res = self._req("/api/unlock_file", {"data": c})
            self.assertEqual(code, 200, res)

    def test_label_never_in_public_header(self):
        self._init()
        self._create("父母家抽屉")
        header = self._header_meta()
        self.assertIn("kf_entries", header)
        self.assertNotIn("父母家抽屉", json.dumps(header, ensure_ascii=False))
        self.assertNotIn("父母家抽屉", json.dumps(header))
        # 加密区里必须留着备注名，解锁后能看到
        code, res = self._req("/api/kf_list", {})
        self.assertEqual(code, 200, res)
        self.assertEqual([e["label"] for e in res["entries"]], ["父母家抽屉"])

    def test_header_projection_keeps_three_fields_only(self):
        self._init()
        self._create("办公室")
        entries = json.loads(self._header_meta()["kf_entries"])
        self.assertEqual(len(entries), 1)
        self.assertEqual(sorted(entries[0]), ["created_at", "pub", "wrap"])

    def test_list_survives_lock_unlock(self):
        self._init()
        self._create("家里")
        self._req("/api/lock", {})
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200)
        code, res = self._req("/api/kf_list", {})
        self.assertEqual(code, 200, res)
        self.assertEqual(res["entries"][0]["label"], "家里")

    # ------------------------------------------------------------------ 改密后仍可用
    def test_keys_still_work_after_three_password_changes(self):
        self._init()
        contents = [self._create(f"K{i}")["content"] for i in range(3)]
        for old, new in ((MASTER_A, MASTER_B), (MASTER_B, MASTER_C), (MASTER_C, MASTER_D)):
            code, res = self._req("/api/change_master", {"old": old, "new": new, "quick": PIN})
            self.assertEqual(code, 200, res)
        for c in contents:
            code, res = self._req("/api/unlock_file", {"data": c})
            self.assertEqual(code, 200, res)

    # ------------------------------------------------------------------ 移除与盐值轮换
    def test_create_rejects_pin(self):
        """简易 PIN 不能换一道永久后门：生成救援密钥只认主密码。"""
        self._init()
        code, res = self._req("/api/kf_create", {"password": PIN, "label": "偷着建的"})
        self.assertEqual(code, 401, res)
        self.assertEqual(self._req("/api/kf_list", {})[1]["entries"], [])

    def test_delete_requires_master_password_not_pin(self):
        self._init()
        pub = self._create("丢了的U盘")["pub"]
        code, res = self._req("/api/kf_delete", {"password": PIN, "pub": pub})
        self.assertEqual(code, 401, res)
        self.assertEqual(len(self._req("/api/kf_list", {})[1]["entries"]), 1)

    def test_delete_removes_key_and_rotates_master_key(self):
        self._init()
        keep = self._create("留着")["content"]
        gone = self._create("丢了")
        salt_before = self._header_meta()["salt"]
        key_before = self._header_meta().get("key_created_at")

        code, res = self._req("/api/kf_delete", {"password": MASTER_A, "pub": gone["pub"]})
        self.assertEqual(code, 200, res)
        self.assertEqual(res["remaining"], 1)

        header = self._header_meta()
        self.assertNotEqual(header["salt"], salt_before, "移除必须轮换盐值")
        self.assertNotEqual(header.get("key_created_at"), key_before, "移除后应换一代钥匙")
        self.assertEqual(len(json.loads(header["kf_entries"])), 1)

        code, _ = self._req("/api/unlock_file", {"data": gone["content"]})
        self.assertNotEqual(code, 200, "被移除的密钥不能再开库")
        code, _ = self._req("/api/unlock_file", {"data": keep})
        self.assertEqual(code, 200, "剩下的密钥必须仍然可用")
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, "主密码不变，仍能解锁")

    def test_delete_last_key_then_no_keys_left(self):
        self._init()
        pub = self._create("唯一一把")["pub"]
        code, res = self._req("/api/kf_delete", {"password": MASTER_A, "pub": pub})
        self.assertEqual(code, 200, res)
        self.assertEqual(res["remaining"], 0)
        self.assertEqual(self._status().get("kf_count"), 0)

    # ------------------------------------------------------------------ 自愈
    def test_wiped_header_is_healed_on_unlock(self):
        """旧版客户端把明文头的 kf_entries 抹掉后，解锁要能自动写回来。"""
        self._init()
        content = self._create("救命的")["content"]
        self._req("/api/lock", {})
        self.app_mod.REPO.close_vault()

        blob = open(self.db_path, "rb").read()
        meta, nonce, ct = self.app_mod.VaultRepository._parse_pwv1_bytes(blob)
        meta.pop("kf_entries", None)
        header_bytes = json.dumps({"format": 1, "meta": meta}, ensure_ascii=False,
                                  separators=(",", ":")).encode("utf-8")
        import struct
        blob2 = (b"PWGRAPH_VAULT_V1" + struct.pack(">I", len(header_bytes))
                 + header_bytes + nonce + ct)
        with open(self.db_path, "wb") as f:
            f.write(blob2)
        self.assertNotIn("kf_entries", self._header_meta())

        code, res = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        self.assertIn("kf_entries", self._header_meta(), "解锁后必须把明文头补回来")
        code, res = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200, res)

    def test_stale_sealed_salt_is_resealed_on_unlock(self):
        """密封盒过期（旧端改过密却没重封）时，解锁要当场用当前钥匙重封。"""
        self._init()
        content = self._create("过期的")["content"]
        self._req("/api/lock", {})
        self.app_mod.REPO.close_vault()

        # 直接把加密区的 kf_sealed_salt 改成别的值，模拟世代错位
        from security import derive, parse_kdf_n
        header = self._header_meta()
        key = derive(MASTER_A, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        repo = self.app_mod.REPO
        repo.open_vault(key)
        with repo.connect() as con:
            repo.set_meta(con, "kf_sealed_salt", "stale-generation")
        repo.close_vault()

        code, res = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        code, res = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200, res)

    def _install_v1_keyfile(self, master=MASTER_A):
        """造一份 1.3.x 风格的 v1 密钥记录（生成接口已下线，兼容性仍要测）。"""
        from security import derive, encrypt, parse_kdf_n
        header = self._header_meta()
        mk = derive(master, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        k = __import__("secrets").token_bytes(32)
        repo = self.app_mod.REPO
        repo.open_vault(mk)
        with repo.connect() as con:
            repo.set_meta(con, "fwrap", encrypt(k, base64.b64encode(mk).decode("ascii")))
            repo.set_meta(con, "fwrap_key_epoch", repo.get_meta(con, "key_epoch") or "1")
            repo.set_meta(con, "fwrap_created_at", str(int(__import__("time").time() * 1000)))
        return base64.b64encode(k).decode("ascii")

    def test_v1_keyfile_create_is_retired(self):
        """1.4.0 起不再签发旧版密钥文件：造一个出来就是在造明天的废纸。"""
        self._init()
        code, res = self._req("/api/keyfile_create", {"password": MASTER_A})
        self.assertEqual(code, 410, res)
        self.assertEqual(res.get("code"), "v1_keyfile_retired")
        self.assertFalse(self._status().get("has_keyfile"))

    def test_v1_keyfile_still_works_alongside_v2(self):
        """新旧并存：老 v1 密钥文件照旧能开库，v2 清单互不干扰。"""
        self._init()
        v1 = self._install_v1_keyfile()
        v2 = self._create("新版")["content"]
        code, res = self._req("/api/unlock_file", {"data": v1})
        self.assertEqual(code, 200, res)
        code, res = self._req("/api/unlock_file", {"data": v2})
        self.assertEqual(code, 200, res)
        code, res = self._req("/api/kf_list", {})
        self.assertEqual(code, 200, res)
        self.assertTrue(res["v1"]["present"])
        self.assertFalse(res["v1"]["stale"])

    def test_delete_clears_quick_unlock(self):
        """移除密钥会换盐换主钥匙，旧 PIN 包裹体包的是旧钥匙，必须一并清掉。

        否则用户下次输对 PIN 也会报错——那种「UI 看着开着、实际用不了」的状态最坑人。
        """
        self._init()
        self.assertTrue(self._status().get("has_quick"))
        pub = self._create("要删的")["pub"]
        code, res = self._req("/api/kf_delete", {"password": MASTER_A, "pub": pub})
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("quick_disabled"))
        st = self._status()
        self.assertFalse(st.get("has_quick"), "旧 PIN 包裹体必须被清掉")
        code, _ = self._req("/api/quick", {"quick": PIN})
        self.assertNotEqual(code, 200, "旧 PIN 不能还能解锁")
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, "主密码不受影响")

    def test_last_delete_leaves_no_orphan_keys(self):
        """删完最后一把：库与明文头里都不留空数组和孤儿标记。"""
        self._init()
        pub = self._create("唯一")["pub"]
        code, res = self._req("/api/kf_delete", {"password": MASTER_A, "pub": pub})
        self.assertEqual(code, 200, res)
        self.assertNotIn("kf_entries", self._header_meta())
        from security import derive, parse_kdf_n
        header = self._header_meta()
        key = derive(MASTER_A, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        repo = self.app_mod.REPO
        repo.open_vault(key)
        with repo.connect() as con:
            for orphan in ("kf_entries", "kf_sealed_salt", "kf_sealed_check"):
                self.assertIsNone(repo.get_meta(con, orphan), f"{orphan} 不应残留")
        repo.close_vault()

    def test_check_change_also_triggers_reseal(self):
        """盐没变但 check 变了，密封盒同样已解不开：自愈不能只看盐值。"""
        self._init()
        content = self._create("看门的")["content"]
        self._req("/api/lock", {})
        self.app_mod.REPO.close_vault()

        from security import derive, encrypt, parse_kdf_n
        header = self._header_meta()
        key = derive(MASTER_A, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        repo = self.app_mod.REPO
        repo.open_vault(key)
        with repo.connect() as con:
            # 同一个钥匙、新 nonce 重新加密同一句暗号：salt 不变，check 字符串变了
            repo.set_meta(con, "check", encrypt(key, "vault-ok"))
        repo.close_vault()

        code, res = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        code, res = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200, res)

    def test_wrong_password_does_not_extend_idle_timer(self):
        """验密码类端点：输错不能顺手续命解锁态，否则敲错密码也能无限保活。"""
        self._init()
        self._install_v1_keyfile()
        pub = self._create("留着")["pub"]
        for path, body in (
            ("/api/kf_delete", {"password": "wrong-pass", "pub": pub}),
            ("/api/kf_create", {"password": "wrong-pass", "label": "x"}),
            ("/api/keyfile_disable", {"password": "wrong-pass"}),
        ):
            self.app_mod.STATE["last_active"] -= 60
            before = self.app_mod.STATE["last_active"]
            code, _ = self._req(path, body)
            self.assertEqual(code, 401, f"{path} 应拒绝错密码")
            self.assertEqual(self.app_mod.STATE["last_active"], before,
                             f"{path} 验失败不能续命解锁态")

    def test_low_order_pub_does_not_lock_user_out(self):
        """库里混进一个全零公钥（低阶点）时，自愈不能把用户锁在门外。

        ECDH 遇到低阶点会抬错；如果重封异常没被隔离，open_vault 就会整个抛异常——
        用户手里有正确主密码也开不了库，这比丢一把密钥严重得多。
        """
        self._init()
        content = self._create("正常的")["content"]
        self._req("/api/lock", {})
        self.app_mod.REPO.close_vault()

        from security import derive, parse_kdf_n
        header = self._header_meta()
        key = derive(MASTER_A, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        repo = self.app_mod.REPO
        repo.open_vault(key)
        with repo.connect() as con:
            entries = json.loads(repo.get_meta(con, "kf_entries") or "[]")
            entries.append({
                "pub": base64.b64encode(b"\x00" * 32).decode("ascii"),
                "wrap": base64.b64encode(b"\x00" * 92).decode("ascii"),
                "created_at": "1",
                "label": "坏的",
            })
            repo.set_meta(con, "kf_entries", json.dumps(entries, ensure_ascii=False))
            repo.set_meta(con, "kf_sealed_check", "force-reseal")  # 强制走重封分支
        repo.close_vault()

        code, res = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        code, res = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200, res)
        kf = self._req("/api/kf_list", {})[1]["entries"]
        self.assertNotIn("坏的", [e.get("label") for e in kf], "救不回来的坏条目不能留在清单里装样子")

    def test_forgot_master_reset_via_keyfile(self):
        """忘了主密码的真实路径：用 U 盘解锁 → 重设新主密码 → 新密码能用、U 盘仍能用。

        这是用户报的缺口：进去是能进，但没有地方重设，旧主密码忘了就永远改不了。
        """
        self._init()
        content = self._create("救命的")["content"]
        self._req("/api/lock", {})

        code, res = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200, res)
        self.assertEqual(self._status().get("unlock_mode"), "keyfile",
                         "界面靠这个字段提示用户重设主密码")

        code, res = self._req("/api/reset_by_keyfile", {
            "data": content, "new_master": MASTER_B, "new_quick": "5678",
        })
        self.assertEqual(code, 200, res)
        self.assertEqual(self._status().get("unlock_mode"), "master", "重设完就不再是密钥解锁态")

        self._req("/api/lock", {})
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertNotEqual(code, 200, "旧主密码已失效")
        code, _ = self._req("/api/unlock", {"password": MASTER_B})
        self.assertEqual(code, 200, "新主密码必须能用")
        code, _ = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200, "重设后同一把 U 盘仍能开库")

    def test_unlock_mode_reflects_how_you_got_in(self):
        self._init()
        content = self._create("看门的")["content"]
        self.assertEqual(self._status().get("unlock_mode"), "master")
        self._req("/api/lock", {})
        self.assertEqual(self._status().get("unlock_mode"), "", "锁定后不能残留上一轮的解锁方式")
        code, _ = self._req("/api/unlock", {"password": MASTER_A})
        self.assertEqual(code, 200)
        self.assertEqual(self._status().get("unlock_mode"), "master")
        self._req("/api/lock", {})
        code, _ = self._req("/api/unlock_file", {"data": content})
        self.assertEqual(code, 200)
        self.assertEqual(self._status().get("unlock_mode"), "keyfile")

    def _install_pair_key(self, pair_key: bytes):
        """模拟「已配对」：本机把配对密钥用当前主钥匙包好（与 sync_state.wrap_pair_key 同口径）。"""
        from security import derive, parse_kdf_n
        header = self._header_meta()
        key = derive(MASTER_A, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        store = self.app_mod._sync_server()._store
        store.wrap_pair_key(key, pair_key)
        return store

    def _master_key_now(self):
        from security import derive, parse_kdf_n
        header = self._header_meta()
        return derive(MASTER_A, header["salt"], n=parse_kdf_n(header.get("kdf_n")))

    def test_delete_key_rewraps_pair_key(self):
        """删密钥换盐后，本机配对密钥必须能用新主钥匙解开。

        这条是人工验收抓出来的真漏改：删密钥换了主钥匙，却没把库外的配对密钥重包，
        用户下次点同步直接报「本机配对密钥解不开」，手里有密码也只能重扫。
        """
        self._init()
        pair_key = os.urandom(32)
        store = self._install_pair_key(pair_key)
        pub = self._create("要删的")["pub"]

        code, res = self._req("/api/kf_delete", {"password": MASTER_A, "pub": pub})
        self.assertEqual(code, 200, res)
        self.assertFalse(res.get("sync_repair_needed"))
        self.assertTrue(store.has_pair_key())
        self.assertEqual(store.unwrap_pair_key(self._master_key_now()), pair_key,
                         "换钥匙后配对密钥必须跟着重包，否则下一次同步直接报错")

    def test_keyfile_disable_rotation_rewraps_pair_key(self):
        """停用当代有效的 v1 密钥也会换钥匙，同样要把配对密钥重包。"""
        self._init()
        self._install_v1_keyfile()
        pair_key = os.urandom(32)
        store = self._install_pair_key(pair_key)

        code, res = self._req("/api/keyfile_disable", {"password": MASTER_A})
        self.assertEqual(code, 200, res)
        self.assertTrue(res.get("rotated"))
        self.assertEqual(store.unwrap_pair_key(self._master_key_now()), pair_key)

    def test_change_master_rewraps_pair_key(self):
        """改主密码这条更早就漏了：换钥匙后配对密钥同样要重包。"""
        self._init()
        pair_key = os.urandom(32)
        store = self._install_pair_key(pair_key)

        code, res = self._req("/api/change_master", {
            "old": MASTER_A, "new": MASTER_B, "quick": "5678",
        })
        self.assertEqual(code, 200, res)
        self.assertFalse(res.get("sync_repair_needed"))
        from security import derive, parse_kdf_n
        header = self._header_meta()
        new_key = derive(MASTER_B, header["salt"], n=parse_kdf_n(header.get("kdf_n")))
        self.assertEqual(store.unwrap_pair_key(new_key), pair_key)

    def test_unregistered_v2_key_reports_clearly(self):
        self._init()
        self._create("登记的")
        temp = self._create("临时的")
        self._req("/api/kf_delete", {"password": MASTER_A, "pub": temp["pub"]})
        code, res = self._req("/api/unlock_file", {"data": temp["content"]})
        self.assertEqual(code, 401, res)
        self.assertIn("未登记", res.get("error", ""), "要能分清「不是这把」与「文件坏了」")


if __name__ == "__main__":
    unittest.main()
