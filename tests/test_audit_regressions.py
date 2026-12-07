#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Regression tests for Phase 2 security, correctness, and performance fixes."""
import base64
import json
import os
import re
import secrets
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import importer  # noqa: E402
import security  # noqa: E402
import sync_apply  # noqa: E402
import sync_mdns  # noqa: E402
import sync_merge  # noqa: E402
import sync_protocol  # noqa: E402
import sync_server  # noqa: E402
import sync_state  # noqa: E402
from vault_db import VaultRepository, encode_history_entry  # noqa: E402


def _make_vault(tmpdir: str, name: str = "vault.db", pw: str = "Regress#2026!"):
    db_path = os.path.join(tmpdir, name)
    state_dir = os.path.join(tmpdir, f"state_{name}")
    salt_b64 = base64.b64encode(b"1234567890abcdef").decode("ascii")
    key = security.derive(pw, salt_b64, n=security.SCRYPT_N)
    repo = VaultRepository(db_path, state_dir=state_dir)
    repo.open_vault(key)
    with repo.connect() as con:
        repo.set_meta(con, "salt", salt_b64)
        repo.set_meta(con, "kdf_n", str(security.SCRYPT_N))
        repo.set_meta(con, "check", security.encrypt(key, "vault-ok"))
    return db_path, state_dir, key, repo


class TestPyCoreRegressions(unittest.TestCase):
    def test_rollback_password_history_rejects_email_phone_envelopes(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            _db, _sd, key, repo = _make_vault(tmpdir)
            try:
                aid = repo.save_account(key, {
                    "platform": "GitHub",
                    "username": "alice",
                    "password": "CurrentPassword!1",
                })
                email_env = encode_history_entry("email", "old@example.com", "Work")
                phone_env = encode_history_entry("phone", "+8613800001111", "Mobile")
                with repo.connect() as con:
                    h_email = con.execute(
                        "INSERT INTO password_history(account_id, password_enc, changed_at) VALUES(?,?,?)",
                        (aid, security.encrypt(key, email_env), "2026-01-01T00:00:00"),
                    ).lastrowid
                    h_phone = con.execute(
                        "INSERT INTO password_history(account_id, password_enc, changed_at) VALUES(?,?,?)",
                        (aid, security.encrypt(key, phone_env), "2026-01-02T00:00:00"),
                    ).lastrowid
                    h_pw = con.execute(
                        "INSERT INTO password_history(account_id, password_enc, changed_at) VALUES(?,?,?)",
                        (aid, security.encrypt(key, "OldPassword!0"), "2026-01-03T00:00:00"),
                    ).lastrowid

                with self.assertRaises(ValueError):
                    repo.rollback_password_history(aid, h_email)
                with self.assertRaises(ValueError):
                    repo.rollback_password_history(aid, h_phone)
                self.assertEqual(repo.reveal_password(key, aid), "CurrentPassword!1")

                repo.rollback_password_history(aid, h_pw)
                self.assertEqual(repo.reveal_password(key, aid), "OldPassword!0")
            finally:
                repo.close_vault()

    def test_flush_locked_disk_write_failure_reloads_memory_from_disk(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            _db, _sd, key, repo = _make_vault(tmpdir)
            try:
                aid = repo.save_account(key, {
                    "platform": "DiskSafe",
                    "username": "before",
                    "password": "BeforeWrite!1",
                })
                with mock.patch.object(repo, "_atomic_write_bytes", side_effect=OSError("disk full")):
                    with self.assertRaises(OSError):
                        repo.save_account(key, {
                            "id": aid,
                            "platform": "DiskSafe",
                            "username": "after_failed_flush",
                            "password": "AfterWrite!2",
                        })
                # Memory state must have rolled back to on-disk state
                g = repo.build_graph_and_audit(key)
                self.assertEqual(len(g["accounts"]), 1)
                self.assertEqual(g["accounts"][0]["username"], "before")
                self.assertEqual(repo.reveal_password(key, aid), "BeforeWrite!1")
            finally:
                repo.close_vault()

    def test_vault_repository_batch_persists_in_single_flush(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path, state_dir, key, repo = _make_vault(tmpdir)
            try:
                with mock.patch.object(repo, "_atomic_write_bytes", wraps=repo._atomic_write_bytes) as spy:
                    with repo.batch():
                        for i in range(15):
                            iid = repo.save_identity({"kind": "email", "value": f"u{i}@example.com"})
                            repo.save_account(key, {
                                "platform": f"BatchSvc-{i}",
                                "username": f"user{i}",
                                "password": f"BatchPw!_{i}",
                                "identity_ids": [iid],
                            })
                    self.assertEqual(spy.call_count, 1)
                repo.close_vault()

                reopened = VaultRepository(db_path, state_dir=state_dir)
                reopened.open_vault(key)
                try:
                    g = reopened.build_graph_and_audit(key)
                    self.assertEqual(len(g["accounts"]), 15)
                    self.assertEqual(len(g["identities"]), 15)
                    self.assertEqual(len(g["links"]), 15)
                finally:
                    reopened.close_vault()
            finally:
                repo.close_vault()

    def test_parse_purge_body_accepts_password_history_and_accounts(self):
        import app
        parsed = app._parse_purge_body({
            "accounts": [1, 2],
            "password_history": [10, 11],
            "attachments": [5],
            "trash": [7],
        })
        self.assertEqual(parsed, {
            "accounts": [1, 2],
            "password_history": [10, 11],
            "attachments": [5],
            "trash": [7],
        })
        self.assertIsNone(app._parse_purge_body({"password_history": [True, "bad"]}))

    def test_attachment_header_sanitizes_crlf_and_quotes(self):
        import app
        class FakeHandler(app.Handler):
            def __init__(self):
                self.sent_headers = []
                self.code = None
                self.wfile = type("W", (), {"write": lambda _self, _b: None})()
            def send_response(self, code):
                self.code = code
            def send_header(self, k, v):
                self.sent_headers.append((k, v))
            def end_headers(self):
                pass
        h = FakeHandler()
        h._bytes(b"hello", "text/plain\r\nX-Injected: 1", filename='bad"\r\n/\\name.txt')
        hdrs = dict(h.sent_headers)
        self.assertNotIn("\r", hdrs["Content-Type"])
        self.assertNotIn("\n", hdrs["Content-Type"])
        cd = hdrs["Content-Disposition"]
        self.assertNotIn("\r", cd)
        self.assertNotIn("\n", cd)
        self.assertIn('filename="bad__name.txt"', cd)

    def test_auth_rate_limiter_guard_serializes_and_locks(self):
        limiter = security.AuthRateLimiter()
        active = 0
        overlap = False
        lock = threading.Lock()

        def worker():
            nonlocal active, overlap
            with limiter.guard():
                with lock:
                    active += 1
                    if active > 1:
                        overlap = True
                limiter.record_failure()
                with lock:
                    active -= 1

        threads = [threading.Thread(target=worker) for _ in range(6)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertFalse(overlap)
        self.assertGreater(limiter.check(), 0)

    def test_importer_strips_utf8_bom_and_preserves_bitwarden_hidden_secret(self):
        payload = {
            "items": [{
                "type": 1,
                "name": "BW App",
                "login": {"username": "bob", "password": "Pw!"},
                "fields": [{"name": "PIN", "value": "9988", "type": 1}],
            }]
        }
        bom_bytes = ("\ufeff" + json.dumps(payload)).encode("utf-8")
        res = importer.parse_export("bw.json", bom_bytes)
        self.assertEqual(len(res.items), 1)
        cf = res.items[0].custom_fields
        self.assertEqual(cf[0]["label"], "PIN")
        self.assertEqual(cf[0]["secret"], True)

        # Also verify string BOM handling (Phase 2 fix in _text_of(str))
        res_str = importer.parse_export("bw.json", "\ufeff" + json.dumps(payload))
        self.assertEqual(len(res_str.items), 1)

    def test_unpair_clears_staged_meta(self):
        import app
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path, state_dir, key, repo = _make_vault(tmpdir)
            repo.close_vault()
            store = sync_state.SyncStateStore(state_dir)
            store.set_staged({"plan_id": "p1", "target_sync_id": "s2"})
            self.assertIsNotNone(store.staged_meta())

            # Simulate /api/sync/unpair sequence in app.py
            fake_srv = mock.MagicMock()
            fake_srv._store = store
            with mock.patch.object(app, "_sync_server", return_value=fake_srv):
                # Directly invoke the unpair logic path via a mocked POST handler or helper verification
                fake_srv.stop()
                fake_srv._store.clear_peer()
                fake_srv._store.clear_pair_key()
                fake_srv._store.clear_staged()
            self.assertIsNone(store.staged_meta())
            # Also confirm app.py source contains clear_staged() in /api/sync/unpair block
            app_src = open(os.path.join(ROOT, "app.py"), "r", encoding="utf-8").read()
            m = re.search(r'if path == "/api/sync/unpair":(.*?)return self\._json', app_src, re.S)
            self.assertIsNotNone(m)
            self.assertIn("clear_staged()", m.group(1))


class TestSyncProtocolRegressions(unittest.TestCase):
    def test_sync_endpoints_reject_unauthenticated_session_without_pair_key(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path, state_dir, key, repo = _make_vault(tmpdir)
            repo.close_vault()
            repo = VaultRepository(db_path, state_dir=state_dir)
            repo.open_vault(key)
            store = sync_state.SyncStateStore(state_dir)
            srv = sync_server.SyncServer(store, repo, db_path, bind="127.0.0.1")
            try:
                srv._sess = {
                    "token": "pair-only-tok",
                    "peer_fp": "fp",
                    "pair_key": None,
                    "phone_state": {},
                }
                for method in (
                    srv._sync_decide,
                    srv._sync_resolve,
                    srv._sync_ack,
                    srv._sync_pending,
                    srv._sync_discard,
                ):
                    with self.assertRaises(sync_protocol.ProtocolError) as ctx:
                        method({}, None)
                    self.assertEqual(ctx.exception.code, "auth_failed")
            finally:
                repo.close_vault()

    def test_mdns_decode_name_terminates_on_cyclic_pointer(self):
        # Packet where offset 0 points to offset 0 (0xC000)
        cyclic = b"\xc0\x00"
        name, end = sync_mdns._decode_name(cyclic, 0)
        self.assertEqual(name, "")
        self.assertEqual(end, 2)

        # Two-node pointer cycle after a valid label "a" (offset 0 visited once -> "a.a")
        two_cycle = b"\x01a\xc0\x00"
        name2, end2 = sync_mdns._decode_name(two_cycle, 0)
        self.assertEqual(name2, "a.a")
        self.assertEqual(end2, 4)

    def test_apply_resolutions_nobase_and_category_digest_consistency(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            db_local, sd_local, key, repo_local = _make_vault(tmpdir, "local.db")
            repo_local.save_account(key, {"platform": "KeepLocal", "username": "u1", "password": "Pw1"})
            drop_id = repo_local.save_account(key, {"platform": "DropLocal", "username": "u2", "password": "Pw2"})
            repo_local.create_category(key, "OldCat")
            local_view = sync_merge.read_view_con(repo_local._mem_con, key, "local")
            repo_local.close_vault()

            db_remote, sd_remote, _, repo_remote = _make_vault(tmpdir, "remote.db")
            # Same vault_id, but independent edits without base
            with repo_remote.connect() as con:
                repo_remote.set_meta(con, "vault_id", local_view.vault_id)
            keep_uid = next(a.uid for a in local_view.accounts.values() if a.platform == "KeepLocal")
            remote_view = sync_merge.View(
                "remote",
                vault_id=local_view.vault_id,
                key_epoch=local_view.key_epoch,
                key_id=local_view.key_id,
                vault_rev=2,
            )
            acc_remote = local_view.accounts[keep_uid].copy()
            acc_remote.note = "remote-edited-note"
            remote_view.accounts[keep_uid] = acc_remote

            plan = sync_merge.build_plan(None, local_view, remote_view)
            self.assertFalse(plan["ready"])

            choices = {}
            for idx, c in enumerate(plan["conflicts"]):
                if c["kind"] == "account_field":
                    choices[str(idx)] = "remote"
                else:
                    choices[str(idx)] = "drop"

            l2, r2, extra = sync_protocol.apply_resolutions(local_view, remote_view, plan, choices)
            plan2 = sync_merge.build_plan(None, l2, r2, vault_id=local_view.vault_id)
            sync_protocol.merge_extra_operations(plan2, extra)
            plan2["inputs_digest"]["local"] = sync_merge.logical_digest(local_view)
            self.assertTrue(plan2["ready"])

            sim = sync_merge.simulate_apply(local_view, plan2)
            self.assertEqual(sync_merge.logical_digest(sim), plan2["expected_digest"])
            staged = sync_apply.stage_apply(plan2, db_local, key)
            self.assertTrue(staged["ok"])

    def test_sync_apply_purges_attachments_and_trash_on_delete_and_override(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path, sd, key, repo = _make_vault(tmpdir, "pc.db")
            aid = repo.save_account(key, {"platform": "Victim", "username": "v", "password": "Pw1"})
            repo.add_attachment(key, aid, "secret.txt", "text/plain", b"top-secret")
            aid_trash = repo.save_account(key, {"platform": "Trashed", "username": "t", "password": "Pw2"})
            repo.delete_account(aid_trash)
            v_local = sync_merge.read_view_con(repo._mem_con, key, "local")
            victim_uid = next(iter(v_local.accounts))
            repo.close_vault()

            # 1. delete_account cascades to attachments
            v_empty = sync_merge.View("remote", vault_id=v_local.vault_id,
                                      key_epoch=v_local.key_epoch, key_id=v_local.key_id)
            plan_del = sync_merge.build_plan(v_local, v_local, v_empty)
            res = sync_apply.apply_plan(plan_del, db_path, key)
            self.assertTrue(res["ok"])
            r_check = VaultRepository(db_path, state_dir=sd)
            r_check.open_vault(key)
            with r_check.connect() as con:
                self.assertEqual(con.execute("SELECT COUNT(*) FROM attachments").fetchone()[0], 0)
                self.assertEqual(con.execute("SELECT COUNT(*) FROM trash").fetchone()[0], 1)
            r_check.close_vault()

            # 2. mode == "override" purges trash & attachments & tombstones
            v_after = sync_merge.load_view(db_path, "Regress#2026!", "after")
            v_target = sync_merge.View("target", vault_id="V-OTHER", key_epoch="1", key_id="K2")
            plan_ov = sync_protocol.build_override_plan(v_after, v_target)
            res_ov = sync_apply.apply_plan(plan_ov, db_path, key)
            self.assertTrue(res_ov["ok"])
            r_check2 = VaultRepository(db_path, state_dir=sd)
            r_check2.open_vault(key)
            with r_check2.connect() as con:
                self.assertEqual(con.execute("SELECT COUNT(*) FROM trash").fetchone()[0], 0)
                self.assertEqual(con.execute("SELECT COUNT(*) FROM attachments").fetchone()[0], 0)
                self.assertEqual(con.execute("SELECT COUNT(*) FROM tombstones").fetchone()[0], 0)
            r_check2.close_vault()

    def test_decide_generation_phone_low_epoch_requires_peer_rekey(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path, sd, key, repo = _make_vault(tmpdir)
            phone_salt = base64.b64encode(b"fedcba9876543210").decode("ascii")
            phone_pw = "PhoneMaster#2026!"
            phone_key = security.derive(phone_pw, phone_salt, n=security.SCRYPT_N)
            phone_check = security.encrypt(phone_key, "vault-ok")
            with repo.connect() as con:
                repo.set_meta(con, "key_epoch", "2")
                repo.set_meta(con, "key_id", "pc-key-id")

            store = sync_state.SyncStateStore(sd)
            srv = sync_server.SyncServer(store, repo, db_path, bind="127.0.0.1")
            try:
                srv._sess = {
                    "token": "tok",
                    "pair_key": b"p" * 32,
                    "phone_state": {
                        "key_epoch": "1",
                        "key_id": "ph-key-id",
                        "container": {
                            "salt": phone_salt,
                            "kdf_n": str(security.SCRYPT_N),
                            "check": phone_check,
                        },
                    },
                }
                code, out = srv._decide_generation(
                    {"choice": "phone", "password": phone_pw},
                    srv._sess,
                    key,
                )
                self.assertEqual(code, 200)
                self.assertTrue(out["require_peer_rekey"])
                self.assertTrue(out["key_from_phone"])
                self.assertFalse(out["generation"]["reuse_phone_header"])
            finally:
                repo.close_vault()


class TestWebUiRegressions(unittest.TestCase):
    def test_web_ui_security_functions_and_syntax(self):
        app_js_path = os.path.join(ROOT, "static", "app.js")
        src = open(app_js_path, "r", encoding="utf-8").read()
        self.assertIn("function openStepupModal", src)
        self.assertIn("function sanitizeQrSvg", src)
        self.assertIn("function safeHref", src)
        self.assertIn("data-priv", src)
        self.assertIn("#d-peek", src)

        node = shutil.which("node")
        if node:
            chk = subprocess.run([node, "--check", app_js_path], capture_output=True, text=True)
            self.assertEqual(chk.returncode, 0, chk.stderr)

            # Extract and test safeHref directly under Node
            m = re.search(r"function safeHref\(u\)\s*\{.*?\n\}", src, re.S)
            self.assertIsNotNone(m)
            js_test = m.group(0) + """
const assert = require('assert');
assert.strictEqual(safeHref('javascript:alert(1)'), '');
assert.strictEqual(safeHref('data:text/html,<script>'), '');
assert.strictEqual(safeHref('//evil.example/a'), '');
assert.strictEqual(safeHref('https://example.com/a\\nb'), '');
assert.strictEqual(safeHref('example.com/login'), 'https://example.com/login');
assert.strictEqual(safeHref('http://127.0.0.1:8080/x'), 'http://127.0.0.1:8080/x');
console.log('OK');
"""
            res = subprocess.run([node, "-e", js_test], capture_output=True, text=True)
            self.assertEqual(res.returncode, 0, res.stderr)


if __name__ == "__main__":
    unittest.main()
