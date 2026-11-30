#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：主钥匙换过之后，配对关系必须还能用——不允许「删密钥/改密码 → 下次同步被要求重扫」。
设计初心：2026-11-30 人工验收抓到一个真漏改：删 v2 救援密钥会换盐换主钥匙，
          但没把库外的配对密钥用新钥匙重包，手机再点同步直接报「本机配对密钥解不开」。
          单测之前全绿，是因为「密钥生命周期」与「同步」两套用例从没串在一起跑过。
数据源与口径：用仓库自带的手机模拟器真跑握手；电脑端换成新钥匙走与接口相同的一步。
上下游调用关系：被 CI 的 pytest 门禁执行；对应 app.py 的 _rekey_everything。
"""
import base64
import os
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
from sync_client_sim import PhoneSimulator, RemoteError  # noqa: E402
from sync_server import MODE_PAIRING, MODE_SYNC, SyncServer  # noqa: E402
from sync_state import SyncStateStore  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

PC_PASS = "pc-master-9f2a"
PHONE_PASS = "phone-master-4c81"
NEW_PC_PASS = "PC_PASS2"
KDF = security.SCRYPT_N

class TestRekeyKeepsPairing(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = self.tmp.name
        self.db_path = os.path.join(root, "vault.db")
        self.repo = VaultRepository(self.db_path, state_dir=os.path.join(root, "pc_local"))
        salt = base64.b64encode(os.urandom(16)).decode()
        self.key = security.derive(PC_PASS, salt, n=KDF)
        self.repo.open_vault(self.key)
        with self.repo.connect() as con:
            self.repo.set_meta(con, "salt", salt)
            self.repo.set_meta(con, "kdf_n", str(KDF))
            self.repo.set_meta(con, "check", security.encrypt(self.key, "vault-ok"))
        self.repo.save_account(self.key, {"platform": "GitHub", "username": "alice",
                                          "password": "gh-pass-1"})

        self.store = SyncStateStore(os.path.join(root, "pc_state"))
        self.server = SyncServer(self.store, self.repo, self.db_path,
                                 bind="127.0.0.1", idle_timeout=600)
        self.addCleanup(self.server.stop)
        self.phone = PhoneSimulator(os.path.join(root, "phone"), PHONE_PASS, PC_PASS)
        self.port = 0
        self._pair_and_first_sync()

    # -- 搭线 ---------------------------------------------------------------
    def _pair_and_first_sync(self):
        started = self.server.start(MODE_PAIRING, port=0)
        self.port = started["port"]

        def on_sas(_sas):
            self.server.approve_pairing()

        self.phone.pair("127.0.0.1", self.port, started["qr"], on_sas=on_sas)
        self.server.stop()
        self._start_sync()
        first = self.phone.sync("127.0.0.1", self.port, new_password=PC_PASS)
        self.assertEqual(first["route"], "done", first)
        self.server.stop()

    def _start_sync(self):
        if self.server.is_running():
            self.server.stop()
        started = self.server.start(MODE_SYNC, port=0)
        self.port = started["port"]
        self.phone.scan(started["qr"])

    def _rotate_master_key(self):
        """与 /api/kf_delete、/api/keyfile_disable、/api/change_master 走同一步：
        换盐派生新钥匙 → 重加密整库 → 重包库外的配对材料。"""
        old = self.repo._key
        salt = base64.b64encode(os.urandom(16)).decode()
        # 与真实路径一致：用户输的还是那句话，只是盐变了 → 主钥匙跟着变
        new = security.derive(PC_PASS, salt, n=KDF)
        self.repo.reencrypt_all(old, new, {
            "salt": salt,
            "kdf_n": str(KDF),
            "check": security.encrypt(new, "vault-ok"),
        })
        self.store.rekey(old, new)
        return new

    # -- 用例 ---------------------------------------------------------------
    def test_sync_still_works_after_master_key_rotation(self):
        """换钥匙后不重新配对，同步握手必须还能过（不再报 not_paired）。"""
        new_key = self._rotate_master_key()
        self.assertIsNotNone(self.store.unwrap_pair_key(new_key),
                             "换钥匙后配对密钥必须能用新钥匙解开")
        self._start_sync()
        try:
            res = self.phone.sync("127.0.0.1", self.port, new_password=PC_PASS)
        except RemoteError as exc:
            self.assertNotEqual(exc.code, "not_paired",
                                f"配对密钥没跟着换钥匙重包：{exc}")
            return
        # 两端钥匙不同代时会走「选保留哪一端」的分支，那也是一条正常路由，
        # 只要不是被配对密钥挡住就算过关。
        route = str(res.get("route") or "")
        self.assertTrue(route.startswith("key_generation") or
                        route in ("done", "conflict", "in_sync"), res)

    def test_rotation_without_rewrap_would_break(self):
        """反向证明：漏了重包这一步，配对密钥就再也解不开。

        这条不测产品代码，而是把故障模式钉在测试里——以后谁把 _rekey_everything
        拆掉、或某条新路径忘了调它，就会得到和 2026-11-30 那次一模一样的报错。
        """
        old = self.repo._key
        salt = base64.b64encode(os.urandom(16)).decode()
        new = security.derive(PC_PASS, salt, n=KDF)
        self.repo.reencrypt_all(old, new, {
            "salt": salt,
            "kdf_n": str(KDF),
            "check": security.encrypt(new, "vault-ok"),
        })
        # 故意不调 store.rekey
        self.assertIsNone(self.store.unwrap_pair_key(new),
                          "不重包的话旧配对密钥用新钥匙必然解不开——这正是当时的现象")


if __name__ == "__main__":
    unittest.main()
