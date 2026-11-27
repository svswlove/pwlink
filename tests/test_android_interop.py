#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph Windows <-> Android 跨端双向字节级互通自动化集成测试。
设计初心：在完全隔离的 tempfile.TemporaryDirectory() 中，用 Python VaultRepository 生成含账号、
          身份、绑定、原生邮箱、2FA、自定义字段、15 条历史密码、分组排序、Windows 简易密码
          wrap 头与救援密钥的 PWV1 容器，交由编译后的 Kotlin InteropCliRunner 解锁、读写、
          安全删组、递增 vault_rev 并写回，再用 Python 回读验证全字段无损且 Windows quick wrap 完好。
数据源与口径：严禁触碰生产 data/vault.db；仅使用虚拟测试数据与临时目录。
上下游调用关系：导入仓库根目录的 security.py 与 vault_db.py；调用 Gradle 编译后的 JVM 互通桥。
"""
import base64
import json
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
import vault_db  # noqa: E402
from vault_db import VaultRepository  # noqa: E402


def _find_java_exe() -> str:
    java_home = os.environ.get("JAVA_HOME") or os.path.expanduser(os.path.join("~", "jdk", "jdk-17.0.2"))
    cand = os.path.join(java_home, "bin", "java.exe" if os.name == "nt" else "java")
    if os.path.isfile(cand):
        return cand
    found = shutil.which("java")
    if found:
        return found
    raise FileNotFoundError("未找到可用的 java 可执行文件，请设置 JAVA_HOME")


def _interop_classpath_file() -> str:
    local_app = os.environ.get("LOCALAPPDATA") or tempfile.gettempdir()
    return os.path.join(local_app, "pwgraph-android-build", "app", "interop_classpath.txt")


class TestAndroidPwv1Interop(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.db_path = os.path.join(self.tmp.name, "interop_vault.db")

    def test_python_to_android_to_python_pwv1_roundtrip(self):
        cp_file = _interop_classpath_file()
        self.assertTrue(
            os.path.isfile(cp_file),
            f"缺少 Android JVM 类路径清单 {cp_file}，请先运行 build_android.ps1 或 :app:writeInteropClasspath",
        )
        classpath = open(cp_file, "r", encoding="utf-8").read().strip()
        java_exe = _find_java_exe()

        # 1. Python 侧初始化带助记词模式、Windows 硬件绑定简易密码 wrap、.key 救援密钥与完整业务数据的 PWV1 库
        master_pw = "DemoWord1Alpha!DemoWord2Beta#"
        quick_pin = "4321"
        win_env_secret = "interop-test-env-secret-hash"
        win_env_hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        repo = VaultRepository(self.db_path)
        repo.init_db()
        salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        master_key = security.derive(master_pw, salt, n=security.SCRYPT_N_STRONG)
        qsalt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        qkey = security.derive_bound(quick_pin, qsalt, win_env_secret)
        wrap = security.encrypt(qkey, base64.b64encode(master_key).decode("ascii"))
        kf_bytes = secrets.token_bytes(32)
        kf_b64 = base64.b64encode(kf_bytes).decode("ascii")
        fwrap = security.encrypt(kf_bytes, base64.b64encode(master_key).decode("ascii"))

        repo.open_vault(master_key)
        repo.update_meta_batch(
            {
                "salt": salt,
                "kdf_n": str(security.SCRYPT_N_STRONG),
                "check": security.encrypt(master_key, "vault-ok"),
                "qsalt": qsalt,
                "wrap": wrap,
                "qver": "3",
                "qenv": win_env_hash,
                "fwrap": fwrap,
                "boot_lock": "1",
                "last_boot": "29876543",
                "pw_mode": "words",
                "pw_groups": "4",
                "name": "跨端测试库",
                "hint_text": "两个演示单词拼接",
            }
        )

        # 写入账号、历史密码、TOTP、自定义字段、身份、原生邮箱宿主与分组排序
        totp_uri = "otpauth://totp/Example:demo@example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8&period=30&algorithm=SHA1"
        acc1 = repo.save_account(
            master_key,
            {
                "platform": "GitHub",
                "username": "demo_dev",
                "password": "InitialSecret!111",
                "url": "https://github.example.com",
                "category": "Dev",
                "note": "primary dev account",
                "pinned": True,
                "totp_secret": totp_uri,
                "custom_fields": [{"label": "BackupCode", "value": "ABCD-1234", "secret": True}],
                "new_identities": [
                    {"kind": "email", "value": "demo_owner@gmail.com", "ownership": "self"},
                    {"kind": "phone", "value": "13800001234", "ownership": "other"},
                ],
            },
        )
        # 触发密码历史记录
        repo.save_account(
            master_key,
            {
                "id": acc1,
                "platform": "GitHub",
                "username": "demo_dev",
                "password": "SecondSecret!222",
                "url": "https://github.example.com",
                "category": "Dev",
                "note": "primary dev account",
                "pinned": True,
            },
        )
        # 原生邮箱主账号（测试智能合一）
        repo.save_account(
            master_key,
            {
                "platform": "Gmail",
                "username": "demo_owner@gmail.com",
                "password": "SecondSecret!222",  # 与 GitHub 共用密码
                "category": "Mail",
            },
        )
        repo.create_category(master_key, "EmptyGroup")
        repo.reorder_categories(master_key, ["Dev", "Mail", "EmptyGroup"], uncategorized_index=1)
        rev_before = repo.inspect_local_summary(master_key)["rev"]
        repo.close_vault()

        raw_before = open(self.db_path, "rb").read()
        hdr_before, _, _ = VaultRepository._parse_pwv1_bytes(raw_before)

        # 2. 交由编译后的 Kotlin VaultRepository 执行解锁、验证、增改与回写
        argfile = os.path.join(self.tmp.name, "java_args.txt")
        with open(argfile, "w", encoding="utf-8") as f:
            f.write(f"-cp\n{classpath}\n")

        proc = subprocess.run(
            [java_exe, f"@{argfile}", "com.pwgraph.android.InteropCliRunner", "roundtrip", self.db_path, master_pw, kf_b64],
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=60,
        )
        self.assertEqual(proc.returncode, 0, f"Kotlin InteropCliRunner failed:\nSTDOUT:{proc.stdout}\nSTDERR:{proc.stderr}")

        droid_res = json.loads(proc.stdout.strip().splitlines()[-1])
        self.assertTrue(droid_res["ok"])
        self.assertEqual(droid_res["keyfile_accounts"], 2)
        self.assertTrue(droid_res["status_has_quick"])
        self.assertTrue(droid_res["status_has_keyfile"])
        self.assertEqual(droid_res["status_pw_mode"], "words")
        self.assertEqual(droid_res["status_pw_groups"], 4)
        self.assertEqual(droid_res["first_pw"], "SecondSecret!222")
        self.assertEqual(droid_res["first_cf_count"], 1)
        self.assertEqual(droid_res["first_hist_count"], 1)
        self.assertEqual(droid_res["totp_before_count"], 1)
        self.assertEqual(droid_res["totp_rfc_vector"], "94287082")
        self.assertEqual(droid_res["deleted_cat_moved_count"], 1)
        self.assertGreater(droid_res["rev_after"], rev_before)

        # 3. Python 端校验写回后的 PWV1 容器头与全量数据无损互通
        raw_after = open(self.db_path, "rb").read()
        self.assertTrue(raw_after.startswith(b"PWGRAPH_VAULT_V1"))
        hdr_after, _, _ = VaultRepository._parse_pwv1_bytes(raw_after)

        # 公开头严格白名单且绝不泄露私有元数据
        self.assertTrue(set(hdr_after.keys()).issubset(vault_db._PUBLIC_HEADER_META_KEYS))
        for pkey in vault_db._PRIVATE_META_KEYS:
            self.assertNotIn(pkey, hdr_after)

        # ⚠️ Windows 简易密码包裹体必须原样保留且仍能解出同一把 master_key
        for win_key in ("qsalt", "wrap", "qver", "qenv", "boot_lock", "last_boot", "fwrap"):
            self.assertEqual(hdr_after[win_key], hdr_before[win_key], f"Windows header field {win_key} altered!")

        qkey_again = security.derive_bound(quick_pin, hdr_after["qsalt"], win_env_secret)
        recovered_mk = base64.b64decode(security.decrypt(qkey_again, hdr_after["wrap"]))
        self.assertEqual(recovered_mk, master_key)

        # Python VaultRepository 解锁回读 Android 修改后的数据
        py_repo2 = VaultRepository(self.db_path)
        py_repo2.open_vault(recovered_mk)
        snap = py_repo2.build_graph_and_audit(recovered_mk)
        summary = py_repo2.inspect_local_summary(recovered_mk)
        self.assertGreater(summary["rev"], rev_before)
        self.assertEqual(summary["edit_id"], droid_res["edit_id_after"])

        # 原有 2 个 + Android 新增 AndroidBridgeApp + 安全删组保留的 TempCatSurvivor = 4 个账号
        self.assertEqual(len(snap["accounts"]), 4)
        by_platform = {a["platform"]: a for a in snap["accounts"]}
        self.assertIn("AndroidBridgeApp", by_platform)
        self.assertIn("TempCatSurvivor", by_platform)
        self.assertEqual(by_platform["TempCatSurvivor"]["category"], "")
        self.assertNotIn("TempAndroidCat", snap["categories"])
        self.assertEqual(snap["categories"][0], "MobileGroup")
        self.assertEqual(snap["uncategorized_index"], 0)
        self.assertTrue(snap["privacy_mask_config"]["fields"]["url"])

        # 核对 Android 新增账号的密码、TOTP、自定义字段与首条账号的历史密码链
        droid_acc_id = by_platform["AndroidBridgeApp"]["id"]
        self.assertEqual(py_repo2.reveal_password(recovered_mk, droid_acc_id), "DroidSecret#2026!")
        self.assertTrue(py_repo2.get_totp(recovered_mk, droid_acc_id)["has_totp"])
        self.assertEqual(py_repo2.get_custom_fields(recovered_mk, droid_acc_id)[0]["value"], "884422")

        self.assertEqual(py_repo2.reveal_password(recovered_mk, acc1), "UpdatedFromAndroid#99")
        hist_after = py_repo2.get_history(recovered_mk, acc1)
        self.assertEqual([h["password"] for h in hist_after], ["SecondSecret!222", "InitialSecret!111"])

        py_repo2.close_vault()


if __name__ == "__main__":
    unittest.main(verbosity=2)
