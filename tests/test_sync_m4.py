#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：M4 传输层与同步协议状态机的端到端测试——真起 HTTPS 服务、真做 TLS 握手、真落盘。
设计初心：M4 的错误几乎都不是「抛异常」型，而是「静默算错」型：MAC 少一个字节两边都算不出来、
          世代分叉被当成普通合并、回执丢了就当没同步过。所以这里全部用真实网络与真实库跑，
          断言只看两端最终的库内容与状态文件，不看中间返回值。
数据源与口径：每个用例独立临时目录，跑完即删；密钥派生降到 2^14 提速，协议逻辑不受影响。
上下游调用关系：被 pytest 收集；依赖 sync_server.py、sync_client_sim.py、sync_apply.py。
"""
import base64
import os
import ssl
import tempfile
import time
import unittest

import security
import sync_apply
import sync_merge
import sync_protocol as proto
from sync_client_sim import PhoneSimulator, RemoteError
from sync_server import MODE_PAIRING, MODE_SYNC, SyncServer, is_private_ip
from sync_state import SyncStateStore
from vault_db import VaultRepository

PC_PASS = "pc-master-9f2a"
PHONE_PASS = "phone-master-4c81"
KDF = security.SCRYPT_N


def _make_pc(root: str, password: str = PC_PASS):
    db = os.path.join(root, "vault.db")
    repo = VaultRepository(db, state_dir=os.path.join(root, "pc_local"))
    salt = base64.b64encode(os.urandom(16)).decode()
    key = security.derive(password, salt, n=KDF)
    repo.open_vault(key)
    with repo.connect() as con:
        repo.set_meta(con, "salt", salt)
        repo.set_meta(con, "kdf_n", str(KDF))
        repo.set_meta(con, "check", security.encrypt(key, "vault-ok"))
    return repo, key, db


def _account_by_username(repo: VaultRepository, username: str):
    with repo.connect() as con:
        row = con.execute("SELECT * FROM accounts WHERE username=?", (username,)).fetchone()
    return dict(row) if row else None


def _set_pc_password(repo: VaultRepository, key: bytes, username: str, new_password: str):
    row = _account_by_username(repo, username)
    if not row:
        raise AssertionError(f"电脑上没有 {username}")
    repo.save_account(key, {
        "id": row["id"], "platform": row["platform"], "username": row["username"],
        "url": row["url"] or "", "category": row["category"] or "",
        "note": row["note"] or "", "password": new_password,
        "pinned": row["pinned"] or 0,
    })


def _pc_accounts(repo: VaultRepository, key: bytes) -> dict:
    with repo._io_lock:
        view = sync_merge.read_view_con(repo._mem_con, key, "pc")
    return view.accounts


class _Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = self.tmp.name
        self.pc_repo, self.pc_key, self.pc_db = _make_pc(self.root)
        self.store = SyncStateStore(os.path.join(self.root, "pc_state"))
        self.server = SyncServer(self.store, self.pc_repo, self.pc_db,
                                 bind="127.0.0.1", idle_timeout=600)
        self.addCleanup(self.server.stop)
        self.phone = PhoneSimulator(os.path.join(self.root, "phone"), PHONE_PASS, kdf_n=KDF)
        self.port = 0
        self.qr = {}

    # -- 电脑侧 --
    def pc_key_now(self) -> bytes:
        """当前生效的主密钥；改过密就跟着变，不用测试自己去追。"""
        key = getattr(self.pc_repo, "_key", None)
        return key if key is not None else self.pc_key

    def pc_add(self, platform: str, username: str, password: str):
        self.pc_repo.save_account(self.pc_key_now(), {
            "platform": platform, "username": username, "password": password})

    def pc_change_password(self, new_password: str):
        old = self.pc_key_now()
        new_salt = base64.b64encode(os.urandom(16)).decode()
        new_key = security.derive(new_password, new_salt, n=KDF)
        self.pc_repo.reencrypt_all(old, new_key, {
            "salt": new_salt, "kdf_n": str(KDF),
            "check": security.encrypt(new_key, "vault-ok")}, delete_fwrap=True)
        self.store.rekey(old, new_key)
        return new_key

    # -- 服务 --
    def start_pairing(self):
        if self.server.is_running():
            self.server.stop()
        started = self.server.start(MODE_PAIRING, port=0)
        self.port = started["port"]
        self.qr = started["qr"]
        return started

    def start_sync(self):
        if self.server.is_running():
            self.server.stop()
        started = self.server.start(MODE_SYNC, port=0)
        self.port = started["port"]
        self.phone.scan(started["qr"])
        return started

    def pair(self):
        self.start_pairing()
        seen = {}

        def on_sas(sas):
            seen["phone"] = sas
            pending = self.server.pending_pairing()
            seen["pc"] = pending["sas"] if pending else None
            self.server.approve_pairing()

        res = self.phone.pair("127.0.0.1", self.port, self.qr, on_sas=on_sas)
        self.server.stop()
        return res, seen

    def raw_post(self, path: str, body: dict):
        conn = self.phone._open("127.0.0.1", self.port)
        try:
            return self.phone._post(conn, path, body)
        finally:
            conn.close()


class BareBase(_Base):
    """只搭好电脑与手机，不配对——安全闸门类用例从这里出发。"""


class PairedBase(_Base):
    """配对 + 手机空库初始化完成；大多数同步用例站在这个基线上。"""

    def setUp(self):
        super().setUp()
        self.pc_add("GitHub", "alice", "gh-pass-1")
        self.pc_add("B站", "bili", "bili-pass-1")
        self.pair()
        self.start_sync()
        r = self.phone.sync("127.0.0.1", self.port, new_password=PC_PASS)
        assert r["route"] == "done", r
        self.assert_sync_base = r


# ===========================================================================
# 一、配对与安全闸门
# ===========================================================================

class TestPairingSecurity(BareBase):

    def test_sas_same_on_both_sides(self):
        res, seen = self.pair()
        self.assertEqual(seen["phone"], seen["pc"])
        self.assertEqual(len(seen["phone"]), 6)
        self.assertTrue(seen["phone"].isdigit())
        self.assertEqual(res["sas"], seen["phone"])

    def test_pair_persists_pair_key_and_peer(self):
        self.pair()
        self.assertTrue(self.store.has_pair_key())
        self.assertIsNotNone(self.store.peer())
        self.assertIsNotNone(self.store.unwrap_pair_key(self.pc_key_now()))

    def test_wrong_pair_token_rejected(self):
        self.start_pairing()
        self.phone.scan(self.qr)
        bad = dict(self.qr, pair_token="not-the-right-token")
        with self.assertRaises(RemoteError) as ctx:
            self.phone.pair("127.0.0.1", self.port, bad)
        self.assertEqual(ctx.exception.code, "invalid_pair_token")

    def test_five_failures_stop_server_and_rotate_token(self):
        self.start_pairing()
        self.phone.scan(self.qr)
        old_token = self.qr["pair_token"]
        for _ in range(5):
            with self.assertRaises(RemoteError):
                self.raw_post("/pair/hello", {
                    "phone_device_id": self.phone.device_id,
                    "phone_cert_pem": self.phone.ident["cert_pem"],
                    "pair_token": "wrong",
                    "phone_entropy": os.urandom(32).hex(),
                })
        self.assertFalse(self.server.is_running())
        self.assertNotEqual(self.server.qr_payload().get("pair_token"), old_token)

    def test_unpaired_client_rejected_at_tls(self):
        """陌生手机的证书不在信任库里：TLS 层就顶回去，拿不到任何服务。

        TLS 1.3 下客户端会先认为握手完成（服务端随后发 alert），所以客户端侧可能
        连得上、但第一个请求必定失败；服务端侧则一定会记一次 TLS 握手失败。
        """
        self.pair()                       # 先配一台
        self.start_sync()
        before = self.server.failure_state()["count"]
        stranger = PhoneSimulator(os.path.join(self.root, "stranger"), "x-pass", kdf_n=KDF)
        stranger.scan({"pc_cert_sha256": self.store.cert_sha256(), "pc_device_id": ""})
        rejected = False
        try:
            conn = stranger._open("127.0.0.1", self.port, client_cert=True)
            try:
                stranger._post(conn, "/sync/ping", {})
            finally:
                conn.close()
        except Exception:
            rejected = True
        self.assertTrue(rejected, "陌生手机不该能用上同步服务")
        # 失败计数由 accept 线程写入，客户端这边报错时服务端可能还在收尾；
        # 给它一个短窗口再断言，避免在慢机器上把「晚到几毫秒」误判成「没记」。
        deadline = time.time() + 5.0
        while time.time() < deadline and self.server.failure_state()["count"] <= before:
            time.sleep(0.05)
        st = self.server.failure_state()
        self.assertGreater(st["count"], before,
                           "服务端应该在 TLS 握手阶段就把这次连接计为失败；实际记录："
                           + repr(st.get("last")))

    def test_locked_vault_rejects_handshake(self):
        self.pair()
        self.start_sync()
        self.pc_repo.close_vault()
        with self.assertRaises(RemoteError) as ctx:
            self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(ctx.exception.code, "locked")

    def test_locked_phone_is_rejected(self):
        """手机锁着库就拿不到解封态配对密钥，解锁证明这一步必须顶回去。"""
        self.pair()
        self.start_sync()
        self.phone.lock()
        self.phone.store.clear_pair_key()
        with self.assertRaises(RemoteError) as ctx:
            self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(ctx.exception.code, "no_pair_key")

    def test_private_ip_filter(self):
        for good in ("127.0.0.1", "192.168.3.38", "10.1.2.3", "172.18.0.1", "::1"):
            self.assertTrue(is_private_ip(good), good)
        for bad in ("8.8.8.8", "1.1.1.1", "2001:4860:4860::8888", "not-an-ip", ""):
            self.assertFalse(is_private_ip(bad), bad)


# ===========================================================================
# 二、常规双向同步
# ===========================================================================

class TestRegularSync(PairedBase):

    def test_in_sync_fast_path(self):
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "in_sync")
        self.assertEqual(self.phone.account_count(), 2)

    def test_phone_only_change(self):
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(len(_pc_accounts(self.pc_repo, self.pc_key_now())), 3)
        self.assertEqual(self.phone.account_count(), 3)

    def test_pc_only_change(self):
        self.pc_add("微信", "wx-user", "wx-pass")
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(self.phone.account_count(), 3)

    def test_both_change_different_entities(self):
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        self.pc_add("微信", "wx-user", "wx-pass")
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(self.phone.account_count(), 4)
        self.assertEqual(len(_pc_accounts(self.pc_repo, self.pc_key_now())), 4)

    def test_both_change_same_value_no_conflict(self):
        self.phone.add_account("知乎", "zhihu-user", "same-pass")
        self.phone.sync("127.0.0.1", self.port)
        self.pc_add("知乎", "zhihu-user", "same-pass")      # 同名同值，uid 不同
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertIn(r["route"], ("done", "in_sync"))

    def test_conflict_then_two_phase_commit(self):
        """两端改同一个账号的密码：必须停下来要裁决，裁决后两阶段提交成功、双基线轮换。"""
        self.phone.add_account("知乎", "zhihu-user", "v1")
        self.phone.sync("127.0.0.1", self.port)

        _set_pc_password(self.pc_repo, self.pc_key_now(), "zhihu-user", "pc-v2")
        self.phone.set_account_password("zhihu-user", "phone-v2")

        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "conflict")
        kinds = {c["kind"] for c in r["conflicts"]}
        self.assertIn("account_field", kinds)

        choices = {str(i): "local" for i in range(len(r["conflicts"]))}
        r2 = self.phone.sync("127.0.0.1", self.port, choices=choices)
        self.assertEqual(r2["route"], "done")

        state = self.store.load_state()
        self.assertEqual(len(state["sync_history"]), 3)   # init + 第一次 + 冲突裁决
        self.assertTrue(self.store.read_base(self.pc_key_now(), "prev"))

    def test_baseline_rotation(self):
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        self.phone.sync("127.0.0.1", self.port)
        state = self.store.load_state()
        self.assertTrue(state["last_sync_id"])
        self.assertTrue(state["prev_sync_id"])
        self.assertTrue(self.store.read_base(self.pc_key_now(), "current"))
        self.assertTrue(self.store.read_base(self.pc_key_now(), "prev"))


# ===========================================================================
# 三、断线恢复
# ===========================================================================

class TestReconnectRecovery(PairedBase):

    def test_resend_after_container_never_arrived(self):
        """暂存包生成了但没送到手机：重连应直接重发，不重新算计划、不重新裁决。"""
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        conn, _ctx, _pk, _auth = self.phone.open_session("127.0.0.1", self.port)
        plan = self.phone._post(conn, "/sync/upload", self.phone.snapshot())
        self.assertEqual(plan["route"], "apply")
        staged_id = plan["target_sync_id"]
        conn.close()                       # 模拟传到一半断线

        self.start_sync()
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(r["sync_id"], staged_id)   # 复用的是同一份暂存包

    def test_commit_after_ack_lost(self):
        """手机已落盘但回执丢了：重连后电脑应识别 target_sync_id 直接补交。"""
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        conn, _ctx, _pk, _auth = self.phone.open_session("127.0.0.1", self.port)
        plan = self.phone._post(conn, "/sync/upload", self.phone.snapshot())
        blob = self.phone._get(conn, "/sync/container")
        meta = {"target_sync_id": plan["target_sync_id"],
                "base_sync_id": plan.get("base_sync_id") or "",
                "sha256": plan["container_sha256"],
                "expected_digest": plan["expected_digest"]}
        applied = self.phone.apply_container(blob, meta)
        self.phone._record(meta["target_sync_id"], meta["base_sync_id"], applied)
        conn.close()                       # 回执没发出去

        self.start_sync()
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(r["sync_id"], meta["target_sync_id"])
        self.assertFalse(self.store.staged_meta())
        self.assertEqual(len(_pc_accounts(self.pc_repo, self.pc_key_now())), 3)


# ===========================================================================
# 四、跨世代
# ===========================================================================

class TestKeyGeneration(PairedBase):

    def test_phone_wins_with_higher_epoch(self):
        self.phone.change_password("phone-new-pass")
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        r = self.phone.sync("127.0.0.1", self.port,
                            generation_choice="phone",
                            generation_password="phone-new-pass")
        self.assertEqual(r["route"], "done", r)
        self.assertFalse(r["require_peer_rekey"])

        # 电脑现在应该能用手机那一代的密码打开
        header, _, _ = VaultRepository._parse_pwv1_bytes(open(self.pc_db, "rb").read())
        self.assertIsNotNone(sync_merge.derive_key(header, "phone-new-pass"))
        self.assertEqual(self.phone.account_count(), 3)

    def test_pc_wins_requires_peer_rekey(self):
        self.pc_change_password("pc-new-pass")
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        r = self.phone.sync("127.0.0.1", self.port,
                            generation_choice="pc",
                            generation_password="pc-new-pass",
                            new_password="pc-new-pass")
        self.assertEqual(r["route"], "done", r)
        self.assertTrue(r["require_peer_rekey"])
        # 手机已被换成电脑那一代：用电脑新密码能解开手机库
        from sync_client_sim import PhoneSimulator as _P
        probe = _P(self.root + "/phone", "pc-new-pass", kdf_n=KDF)
        probe.unlock()
        self.assertEqual(probe.account_count(), 3)

    def test_same_epoch_fork_bumps_epoch(self):
        """两端各自离线改密：世代号撞在一起但 key_id 不同，必须升到 max+1。"""
        salt_before = self.server._pc_state()[1]["container"]["salt"]
        self.phone.change_password("fork-pass-phone")
        self.pc_change_password("fork-pass-pc")
        pc_epoch = int(self.server._pc_state()[1]["key_epoch"])
        ph_epoch = int(self.phone.state_header()["key_epoch"])
        self.assertEqual(pc_epoch, ph_epoch)          # 确实撞在同一代
        pc_key_id = self.server._pc_state()[1]["key_id"]
        ph_key_id = self.phone.state_header()["key_id"]
        self.assertNotEqual(pc_key_id, ph_key_id)     # 但已经不是同一代了

        r = self.phone.sync("127.0.0.1", self.port,
                            generation_choice="phone",
                            generation_password="fork-pass-phone")
        self.assertEqual(r["route"], "done", r)
        _, pc_state = self.server._pc_state()
        self.assertEqual(int(pc_state["key_epoch"]), pc_epoch + 1)
        # 升代后两端回到同一代：盐与 key_id 由电脑重新生成，手机上跟着换
        self.assertNotEqual(pc_state["container"]["salt"], salt_before)
        self.assertNotIn(pc_state["key_id"], (pc_key_id, ph_key_id))
        self.assertEqual(pc_state["key_id"], self.phone.state_header()["key_id"])

    def test_low_epoch_winner_also_bumps(self):
        """电脑世代更高却仍选电脑：也不能让世代号往回退。"""
        self.pc_change_password("pc-higher-pass")
        r = self.phone.sync("127.0.0.1", self.port,
                            generation_choice="pc",
                            generation_password="pc-higher-pass",
                            new_password="pc-higher-pass")
        self.assertEqual(r["route"], "done", r)
        _, pc_state = self.server._pc_state()
        self.assertGreaterEqual(int(pc_state["key_epoch"]), 2)


# ===========================================================================
# 五、初始化与冷备分支
# ===========================================================================

class TestInitAndColdRestore(_Base):

    def test_empty_phone_takes_pc_vault(self):
        self.pc_add("GitHub", "alice", "gh-pass")
        self.pair()
        self.start_sync()
        r = self.phone.sync("127.0.0.1", self.port, new_password=PC_PASS)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(self.phone.account_count(), 1)
        self.assertEqual(self.store.load_state()["last_sync_id"], "sync_1")

    def test_cross_vault_three_way_required(self):
        """两端都非空且 vault_id 不同：必须先三选一，不能自己猜。"""
        self.pc_add("GitHub", "alice", "gh-pass")
        self.pc_repo.close_vault()
        self.pc_repo.open_vault(self.pc_key_now())
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")   # 配对前手机已有数据
        self.pair()
        self.start_sync()
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertEqual(r["needs"], "cross_vault_decision")

    def test_cross_vault_merge_dedups_by_business_key(self):
        self.pc_add("GitHub", "alice", "gh-pass")
        self.pc_add("共同", "same-user", "pc-version")
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        self.phone.add_account("共同", "same-user", "phone-version")
        self.pair()
        self.start_sync()
        # 跨库合并后整库以电脑为准，手机要改认电脑的主密码（初始化时输一次）
        r = self.phone.sync("127.0.0.1", self.port, cross_vault_choice="merge",
                            new_password=PC_PASS)
        self.assertEqual(r["route"], "done", r)
        self.assertEqual(len(_pc_accounts(self.pc_repo, self.pc_key_now())), 3)
        # 同名账号合并成一条，电脑侧内容为准，手机侧不同的密码进历史
        self.assertEqual(self.phone.account_count(), 3)

    def test_cold_restore_goes_no_base(self):
        """手机 last_sync_id 被清空（冷备恢复态）：必须降级为无基线全量对照。"""
        self.pc_add("GitHub", "alice", "gh-pass")
        self.pair()
        self.start_sync()
        self.phone.sync("127.0.0.1", self.port, new_password=PC_PASS)

        self.phone.store.save_state(last_sync_id="", prev_sync_id="")
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertIn(r["route"], ("merge_no_base", "conflict"))
        self.assertIn("没有共同基线", r.get("reason", ""))


# ===========================================================================
# 六、无明文残留
# ===========================================================================

# ===========================================================================
# 七、电脑端界面驱动（页面点选 → 手机继续）
# ===========================================================================

class TestDesktopUiDriven(PairedBase):
    """验证「人在浏览器上裁决、手机只管等」这条路径——页面不存状态，全靠后端。"""

    def test_conflict_resolved_from_console(self):
        import threading
        import time as _t

        self.phone.add_account("知乎", "zhihu-user", "v1")
        self.phone.sync("127.0.0.1", self.port)
        _set_pc_password(self.pc_repo, self.pc_key_now(), "zhihu-user", "pc-v2")
        self.phone.set_account_password("zhihu-user", "phone-v2")

        result = {}

        def run():
            try:
                result["r"] = self.phone.sync("127.0.0.1", self.port, wait_for_pc=True)
            except Exception as exc:      # noqa: BLE001
                result["err"] = exc

        worker = threading.Thread(target=run, daemon=True)
        worker.start()

        conflicts = []
        for _ in range(400):
            state = self.server.console_state()
            if state["conflicts"]:
                conflicts = state["conflicts"]
                self.assertEqual(state["stage"], "waiting_conflicts")
                break
            _t.sleep(0.05)
        self.assertTrue(conflicts, "电脑端应该能看到待裁决项")

        choices = {str(i): "local" for i in range(len(conflicts))}
        self.assertTrue(self.server.submit_resolutions(choices))
        worker.join(30)
        self.assertNotIn("err", result, result.get("err"))
        self.assertEqual(result["r"]["route"], "done", result["r"])
        self.assertEqual(self.server.console_state()["stage"], "done")

    def test_generation_decided_from_console(self):
        import threading
        import time as _t

        self.phone.change_password("ui-phone-pass")
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        result = {}

        def run():
            try:
                result["r"] = self.phone.sync("127.0.0.1", self.port, wait_for_pc=True)
            except Exception as exc:      # noqa: BLE001
                result["err"] = exc

        worker = threading.Thread(target=run, daemon=True)
        worker.start()

        decision = None
        for _ in range(400):
            state = self.server.console_state()
            if state["decision"]:
                decision = state["decision"]
                break
            _t.sleep(0.05)
        self.assertTrue(decision, "电脑端应该看到世代裁决请求")
        self.assertEqual(decision["kind"], "generation")

        self.server.submit_decision("generation", "phone", "ui-phone-pass")
        worker.join(40)
        self.assertNotIn("err", result, result.get("err"))
        self.assertEqual(result["r"]["route"], "done", result["r"])
        self.assertEqual(self.phone.account_count(), 3)

    def test_console_state_survives_refresh(self):
        """页面刷新 = 重新拉一次 console；只要后端状态在，就能回到同一步。"""
        self.phone.add_account("知乎", "zhihu-user", "zh-pass")
        self.phone.sync("127.0.0.1", self.port)
        state = self.server.console_state()
        for key in ("running", "stage", "paired", "vault_id", "accounts",
                    "key_epoch", "staged", "conflicts", "decision"):
            self.assertIn(key, state)
        self.assertNotIn("pair_key", state)        # 密钥材料绝不出网
        self.assertNotIn("master", str(state).lower())


class TestNoPlaintextResidue(PairedBase):

    PLAIN = "ZZZPLAINMARKER9f2a"

    def test_no_plaintext_on_disk(self):
        self.phone.add_account("Sensitive", "marker-user", self.PLAIN)
        self.phone.sync("127.0.0.1", self.port)
        self.pc_add("Sensitive2", "marker-user2", self.PLAIN)
        self.phone.sync("127.0.0.1", self.port)

        needle = self.PLAIN.encode()
        hits = []
        for base, _dirs, files in os.walk(self.root):
            for name in files:
                path = os.path.join(base, name)
                try:
                    with open(path, "rb") as f:
                        if needle in f.read():
                            hits.append(path)
                except OSError:
                    continue
        self.assertEqual(hits, [], f"这些文件里有明文密码：{hits}")

    def test_staged_file_is_encrypted_container(self):
        self.phone.add_account("Sensitive", "marker-user", self.PLAIN)
        conn, _ctx, _pk, _auth = self.phone.open_session("127.0.0.1", self.port)
        self.phone._post(conn, "/sync/upload", self.phone.snapshot())
        conn.close()
        staged = self.store.staged_meta()
        self.assertTrue(staged and staged.get("path"))
        with open(staged["path"], "rb") as f:
            blob = f.read()
        self.assertTrue(blob.startswith(b"PWGRAPH_VAULT_V1"))
        self.assertNotIn(self.PLAIN.encode(), blob)


if __name__ == "__main__":
    unittest.main()
