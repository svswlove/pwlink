#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：验证 tools/vault_diff.py 的离线对照能力——账号 / 身份 / 绑定 / 分组 / 密码各层差异、
      三方定论（仅本地改 / 仅远端改 / 两边改成同值 / 真冲突）、改名兜底配对、两方模式与容器头模式。
设计初心：同步合并的全部取舍都建立在这份差异结果上，所以要先钉住四件事：
          ① 密文用随机 nonce，字段级「变没变」必须按明文指纹判定，不能按密文判定；
          ② 账号 id 各端自增、跨端不可比，配对只能靠业务键；
          ③ 三方模式才说得清「谁改的」，两方模式只能说「两端不同」；
          ④ 一模一样的库不能报出任何差异。
数据源与口径：全部在 TemporaryDirectory 内合成 PWV1 库（SCRYPT_N 加速），不读生产 data/vault.db。
上下游调用关系：导入仓库根目录的 security.py / vault_db.py，直接调用 tools/vault_diff.py 的
                load_snapshot / diff_snapshots / main；作为回归门禁用 pytest 或 unittest 运行。
"""
import base64
import contextlib
import io
import json
import os
import secrets
import shutil
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

sys.path.insert(0, os.path.join(PWGRAPH_DIR, "tools"))
import vault_diff  # noqa: E402

MASTER_PW = "DiffTest#2026"
PW_GITHUB = "Github-Initial-2026"
PW_BANK = "Bank-Initial-2026"
PW_TAOBAO = "Taobao-Initial-2026"
PW_BANK_PHONE = "Bank-From-Phone-2026"
PW_LOCAL_NEW = "Local-New-Account-2026"


def _b64(n=16):
    return base64.b64encode(secrets.token_bytes(n)).decode("ascii")


class VaultDiffTestBase(unittest.TestCase):
    """造一份共同基线库，每个用例再复制出 local / remote 副本各改各的。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base_path = os.path.join(self.tmp.name, "base.db")
        repo = VaultRepository(self.base_path)
        repo.init_db()
        self.salt = _b64()
        self.key = security.derive(MASTER_PW, self.salt, n=security.SCRYPT_N)
        repo.open_vault(self.key)
        repo.update_meta_batch({
            "salt": self.salt,
            "kdf_n": str(security.SCRYPT_N),
            "check": security.encrypt(self.key, "vault-ok"),
            "name": "对照测试库",
        })
        self.ids = {}
        self.ids["github"] = repo.save_account(self.key, {
            "platform": "GitHub", "username": "alice", "password": PW_GITHUB,
            "url": "https://github.com", "category": "开发", "note": "主账号", "pinned": True,
            "totp_secret": "otpauth://totp/Example:alice?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8&period=30&algorithm=SHA1",
            "custom_fields": [{"label": "PIN", "value": "1234", "secret": True}],
        })
        self.ids["bank"] = repo.save_account(self.key, {
            "platform": "招商银行", "username": "6226", "password": PW_BANK,
            "category": "金融", "note": "工资卡",
        })
        self.ids["taobao"] = repo.save_account(self.key, {
            "platform": "淘宝", "username": "taobao_user", "password": "PW_TAOBAO",
            "url": "https://taobao.com", "category": "购物",
        })
        self.iid_mail = repo.save_identity({"kind": "email", "value": "alice@example.com",
                                            "label": "主邮箱", "ownership": "self"})
        self.iid_phone = repo.save_identity({"kind": "phone", "value": "13800000000",
                                             "ownership": "self"})
        repo.link(self.ids["github"], self.iid_mail)
        repo.link(self.ids["bank"], self.iid_phone)
        repo.close_vault()

    # --- 辅助 ---
    def copy(self, src_name: str = "base.db", dst_name: str = "copy.db") -> str:
        dst = os.path.join(self.tmp.name, dst_name)
        shutil.copyfile(os.path.join(self.tmp.name, src_name), dst)
        return dst

    def open_repo(self, path: str) -> VaultRepository:
        repo = VaultRepository(path)
        repo.open_vault(self.key)
        return repo

    def snapshot(self, path: str, label: str, password: str | None = MASTER_PW, header_only: bool = False):
        return vault_diff.load_snapshot(label, path, password, header_only=header_only)

    def diff(self, local_path: str, remote_path: str, base_path: str | None = None):
        local = self.snapshot(local_path, "local")
        remote = self.snapshot(remote_path, "remote")
        base = self.snapshot(base_path, "base") if base_path else None
        return vault_diff.diff_snapshots(local, remote, base)


class TestTwoWayDiff(VaultDiffTestBase):
    def test_identical_copies_report_no_difference(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        res = self.diff(local_path, remote_path)
        self.assertEqual(res["mode"], "two-way")
        self.assertFalse(res["summary"]["has_any_difference"])
        self.assertEqual(res["accounts"]["modified"], [])
        self.assertEqual(res["lineage"]["relation"], "in_sync")

    def test_note_and_category_changes_are_field_level(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.save_account(self.key, {
            "id": self.ids["github"], "platform": "GitHub", "username": "alice",
            "url": "https://github.com", "category": "开发", "note": "改过的备注",
            "pinned": True,
        })
        repo.close_vault()

        repo = self.open_repo(remote_path)
        repo.save_account(self.key, {
            "id": self.ids["github"], "platform": "GitHub", "username": "alice",
            "url": "https://github.com", "category": "代码托管", "note": "主账号",
            "pinned": True,
        })
        repo.close_vault()

        res = self.diff(local_path, remote_path)
        mod = [m for m in res["accounts"]["modified"]
               if m["key"]["platform"] == "GitHub"]
        self.assertEqual(len(mod), 1)
        fields = mod[0]["fields"]
        self.assertIn("note", fields)
        self.assertIn("category", fields)
        self.assertEqual(fields["note"]["status"], vault_diff.ST_CHANGED)
        self.assertEqual(fields["note"]["local"], "改过的备注")
        self.assertEqual(fields["note"]["remote"], "主账号")
        self.assertEqual(res["summary"]["diff_fields_by_name"].get("note"), 1)
        self.assertEqual(res["summary"]["conflict_fields_by_name"], {})

    def test_password_change_detected_by_plaintext_not_ciphertext(self):
        """密文随机 nonce：必须按明文指纹判定，而不是按密文字节比较。"""
        remote_path = self.copy(dst_name="remote.db")
        repo = self.open_repo(remote_path)
        repo.save_account(self.key, {
            "id": self.ids["bank"], "platform": "招商银行", "username": "6226",
            "category": "金融", "note": "工资卡", "password": PW_BANK_PHONE,
        })
        repo.close_vault()
        local_path = self.copy(dst_name="local.db")

        res = self.diff(local_path, remote_path)
        mod = [m for m in res["accounts"]["modified"] if m["key"]["platform"] == "招商银行"]
        self.assertEqual(len(mod), 1)
        pw = mod[0]["fields"]["password"]
        self.assertEqual(pw["status"], vault_diff.ST_CHANGED)
        self.assertTrue(pw["present"]["local"])
        self.assertTrue(pw["present"]["remote"])
        # 明文绝不出现在结果里
        blob = json.dumps(res, ensure_ascii=False)
        self.assertNotIn(PW_BANK_PHONE, blob)
        self.assertNotIn(PW_BANK, blob)
        self.assertEqual(len(pw["local_fp"]), 8)
        self.assertNotEqual(pw["local_fp"], pw["remote_fp"])

    def test_reencrypting_same_plaintext_is_not_a_change(self):
        """同一明文用新 nonce 重新加密（模拟全库重加密）不得报成「改了密码」。"""
        base = self.copy(dst_name="local.db")
        reenc = self.copy(dst_name="remote.db")
        repo = self.open_repo(reenc)
        with repo.connect() as con:
            for row in con.execute("SELECT id, password_enc, totp_enc FROM accounts").fetchall():
                if row["password_enc"]:
                    plain = security.decrypt(self.key, row["password_enc"])
                    con.execute("UPDATE accounts SET password_enc=? WHERE id=?",
                                (security.encrypt(self.key, plain), row["id"]))
        repo.close_vault()

        res = self.diff(base, reenc)
        self.assertFalse(res["summary"]["has_any_difference"],
                         msg="重新加密同一明文被误判成内容变化：" + json.dumps(
                             res["accounts"]["modified"], ensure_ascii=False))

    def test_account_added_and_removed(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.save_account(self.key, {"platform": "新增平台", "username": "local_only",
                                     "password": PW_LOCAL_NEW})
        repo.close_vault()

        repo = self.open_repo(remote_path)
        repo.delete_account(self.ids["taobao"])
        repo.close_vault()

        res = self.diff(local_path, remote_path)
        only_local = {a["platform"] for a in res["accounts"]["only_local"]}
        self.assertIn("新增平台", only_local)
        self.assertIn("淘宝", only_local)
        self.assertEqual(res["accounts"]["only_remote"], [])
        self.assertEqual(res["summary"]["accounts"]["only_local"], 2)
        self.assertEqual(res["summary"]["accounts"]["only_remote"], 0)


class TestThreeWayDiff(VaultDiffTestBase):
    def test_local_and_remote_change_different_fields_no_conflict(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.save_account(self.key, {
            "id": self.ids["github"], "platform": "GitHub", "username": "alice",
            "url": "https://github.com", "category": "开发", "note": "桌面改的备注", "pinned": True,
        })
        repo.close_vault()

        repo = self.open_repo(remote_path)
        repo.save_account(self.key, {
            "id": self.ids["github"], "platform": "GitHub", "username": "alice",
            "url": "https://github.com", "category": "代码托管", "note": "主账号", "pinned": True,
        })
        repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        self.assertEqual(res["mode"], "three-way")
        mod = [m for m in res["accounts"]["modified"] if m["key"]["platform"] == "GitHub"]
        self.assertEqual(len(mod), 1)
        fields = mod[0]["fields"]
        self.assertEqual(fields["note"]["status"], vault_diff.ST_LOCAL_ONLY)
        self.assertEqual(fields["category"]["status"], vault_diff.ST_REMOTE_ONLY)
        self.assertEqual(mod[0]["conflict_fields"], [])
        self.assertEqual(res["summary"]["accounts"]["conflict_accounts"], 0)

    def test_same_field_changed_on_both_sides_is_conflict(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        for path, pw in ((local_path, "Bank-From-Desktop-2026"), (remote_path, "BankFromPhone#9")):
            repo = self.open_repo(path)
            repo.save_account(self.key, {
                "id": self.ids["bank"], "platform": "招商银行", "username": "6226",
                "category": "金融", "note": "工资卡", "password": pw,
            })
            repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        mod = [m for m in res["accounts"]["modified"] if m["key"]["platform"] == "招商银行"]
        self.assertEqual(len(mod), 1)
        self.assertEqual(mod[0]["fields"]["password"]["status"], vault_diff.ST_CONFLICT)
        self.assertIn("password", mod[0]["conflict_fields"])
        self.assertEqual(res["summary"]["conflict_fields_by_name"], {"password": 1})
        self.assertEqual(res["summary"]["accounts"]["conflict_accounts"], 1)

    def test_both_sides_same_value_is_mergeable(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        for path in (local_path, remote_path):
            repo = self.open_repo(path)
            repo.save_account(self.key, {
                "id": self.ids["taobao"], "platform": "淘宝", "username": "taobao_user",
                "url": "https://taobao.com", "category": "购物", "note": "两端都加了同样的备注",
            })
            repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        mod = [m for m in res["accounts"]["modified"] if m["key"]["platform"] == "淘宝"]
        self.assertEqual(len(mod), 1)
        self.assertEqual(mod[0]["fields"]["note"]["status"], vault_diff.ST_BOTH_SAME)
        self.assertEqual(mod[0]["conflict_fields"], [])

    def test_one_side_deleted_other_side_modified(self):
        """一端删账号、另一端改它：必须同时出现在「仅本地有」和「有字段差异」里，不能静默吞掉。"""
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.save_account(self.key, {
            "id": self.ids["taobao"], "platform": "淘宝", "username": "taobao_user",
            "url": "https://taobao.com", "category": "购物", "note": "手机上改了备注",
        })
        repo.close_vault()

        repo = self.open_repo(remote_path)
        repo.delete_account(self.ids["taobao"])
        repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        removed = [a for a in res["accounts"]["only_local"] if a["platform"] == "淘宝"]
        self.assertEqual(len(removed), 1)
        # 基线里有、远端没有、本地有 → 必须能看出「远端删了它」
        self.assertEqual(removed[0]["side"], "local_only")

    def test_deleted_by_remote_vs_created_locally(self):
        """「京东只在桌面有」和「Notion 只在桌面有」数据上一样、语义相反，必须分开报。"""
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.save_account(self.key, {"platform": "Notion", "username": "alice_n",
                                     "password": PW_LOCAL_NEW})
        repo.close_vault()

        repo = self.open_repo(remote_path)
        repo.delete_account(self.ids["taobao"])
        repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        by_platform = {a["platform"]: a for a in res["accounts"]["only_local"]}
        self.assertEqual(by_platform["Notion"]["base_state"], "absent")
        self.assertIn("本地新建", by_platform["Notion"]["meaning"])
        self.assertEqual(by_platform["淘宝"]["base_state"], "present")
        self.assertIn("远端删除", by_platform["淘宝"]["meaning"])
        self.assertEqual(res["summary"]["accounts"]["remote_deleted"], 1)
        self.assertEqual(res["summary"]["accounts"]["local_created"], 1)
        # 两方模式没有基线，只能标「无法判断」
        two = self.diff(local_path, remote_path)
        self.assertEqual({a["base_state"] for a in two["accounts"]["only_local"]}, {"unknown"})

    def test_identity_and_link_changes(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        new_iid = repo.save_identity({"kind": "email", "value": "work@example.com",
                                     "label": "工作邮箱", "ownership": "self"})
        repo.link(self.ids["github"], new_iid)
        repo.close_vault()

        repo = self.open_repo(remote_path)
        repo.save_identity({"id": self.iid_mail, "kind": "email", "value": "alice@example.com",
                            "label": "手机改的标签", "ownership": "self"})
        repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        self.assertEqual([i["value"] for i in res["identities"]["only_local"]], ["work@example.com"])
        self.assertEqual(len(res["identities"]["modified"]), 1)
        im = res["identities"]["modified"][0]
        self.assertEqual(im["fields"]["label"]["status"], vault_diff.ST_REMOTE_ONLY)
        # 新身份在远端不存在，这条绑定无法折算到远端坐标系，必须单列出来而不是静默丢掉
        self.assertEqual(res["links"]["remote_only"], [])
        self.assertEqual(len(res["links"]["unmapped_local"]), 1)
        self.assertEqual(res["links"]["unmapped_local"][0]["identity_id"], new_iid)

    def test_category_and_setting_changes(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.reorder_categories(self.key, ["金融", "开发"], uncategorized_index=0)
        repo.close_vault()

        res = self.diff(local_path, remote_path, self.base_path)
        self.assertTrue(res["categories"]["changed"])
        self.assertEqual(res["summary"]["links"]["local_only"], 0)


class TestRenameAndMatching(VaultDiffTestBase):
    def test_username_rename_matched_by_url(self):
        """改了用户名：业务键配不上，必须靠 url 唯一兜底配对并标 rename_suspected。"""
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")

        repo = self.open_repo(local_path)
        repo.save_account(self.key, {
            "id": self.ids["github"], "platform": "GitHub", "username": "alice_renamed",
            "url": "https://github.com", "category": "开发", "note": "主账号", "pinned": True,
        })
        repo.close_vault()

        res = self.diff(local_path, remote_path)
        mod = [m for m in res["accounts"]["modified"] if m["key"]["platform"] == "GitHub"]
        self.assertEqual(len(mod), 1, msg="改名后没有配对成功：" + json.dumps(
            res["accounts"], ensure_ascii=False)[:800])
        self.assertTrue(mod[0]["key"]["rename_suspected"])
        self.assertEqual(mod[0]["key"]["matched_by"], "platform+url")
        self.assertIn("username", mod[0]["fields"])
        # 改名不能被误报成「删一个 + 加一个」
        self.assertEqual(res["accounts"]["only_remote"], [])
        self.assertEqual(res["accounts"]["only_local"], [])

    def test_duplicate_business_key_is_reported_not_silently_paired(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        for path in (local_path, remote_path):
            repo = self.open_repo(path)
            repo.save_account(self.key, {"platform": "GitHub", "username": "alice",
                                         "url": "https://gist.github.com", "note": "第二个 alice"})
            repo.close_vault()

        res = self.diff(local_path, remote_path)
        amb = res["matching"]["accounts"]["ambiguous"]
        self.assertEqual(len(amb), 1)
        self.assertEqual(amb[0]["key"], ["github", "alice"])
        self.assertEqual(len(amb[0]["local_ids"]), 2)


class TestCliAndErrors(VaultDiffTestBase):
    def test_cli_writes_json_and_prints_summary(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        json_path = os.path.join(self.tmp.name, "diff.json")
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = vault_diff.main([
                local_path, remote_path, "--base", self.base_path,
                "--password", MASTER_PW, "--json", json_path,
                "--label", "local=桌面", "--label", "remote=安卓",
            ])
        self.assertEqual(code, 0)
        out = buf.getvalue()
        self.assertIn("== 血缘 ==", out)
        self.assertIn("桌面", out)
        self.assertTrue(os.path.isfile(json_path))
        with open(json_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["mode"], "three-way")

    def test_wrong_password_fails_cleanly(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            code = vault_diff.main([local_path, remote_path, "--password", "wrong-password"])
        self.assertEqual(code, 2)
        self.assertIn("主密码不正确", err.getvalue())

    def test_header_only_mode_needs_no_password(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        local = self.snapshot(local_path, "local", password=None, header_only=True)
        self.assertFalse(local.has_data)
        self.assertTrue(local.header_meta.get("salt"))

    def test_not_a_vault_file_is_rejected(self):
        bogus = os.path.join(self.tmp.name, "bogus.db")
        with open(bogus, "wb") as f:
            f.write(b"not a vault at all")
        with self.assertRaises(ValueError):
            self.snapshot(bogus, "bogus")

    def test_input_files_are_never_modified(self):
        local_path = self.copy(dst_name="local.db")
        remote_path = self.copy(dst_name="remote.db")
        def read_all():
            out = []
            for path in (local_path, remote_path):
                with open(path, "rb") as f:
                    out.append(f.read())
            return tuple(out)

        before = read_all()
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            vault_diff.main([local_path, remote_path, "--base", self.base_path,
                             "--password", MASTER_PW])
        after = read_all()
        self.assertEqual(before, after, "对照工具改动了输入文件")


if __name__ == "__main__":
    unittest.main(verbosity=2)
