#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：importer.py 的离线单元测试：格式识别、三种来源解析、平台名兜底、
      身份节点识别与去重键。全程纯文本进、纯数据出，不读库、不联网。

设计初心：导入是唯一会把外部数据灌进库的入口，解析错一条就等于把别人的数据
          写进用户库。所以边界情况（空行、缺列、加密导出、非登录类型）都必须钉死。

上下游调用关系：被测模块 importer.py；由 pytest 运行。
"""
import json
import os
import sys
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import importer  # noqa: E402


CHROME_CSV = (
    "name,url,username,password,note\n"
    "GitHub,https://github.com,me@example.com,secret123,\n"
    "知乎,https://www.zhihu.com,13800138000,\"pa,ss\"\"word\",备注一条\n"
)

FIREFOX_CSV = (
    '"url","username","password","httpRealm","formActionOrigin","guid","timeCreated","timeLastUsed","timePasswordChanged"\n'
    '"https://mail.example.com","tom@example.com","pw1","","https://mail.example.com","{abc}","2024-01-01","2024-01-02","2024-01-03"\n'
)

GENERIC_CSV = (
    "平台,账号,密码,网址,备注\n"
    "某某银行,6222user,pw0,https://bank.example.com,工资卡\n"
)

BITWARDEN_JSON = json.dumps({
    "encrypted": False,
    "folders": [{"id": "f1", "name": "工作"}],
    "items": [
        {
            "type": 1, "name": "GitHub", "folderId": "f1", "notes": "两步验证已开",
            "login": {
                "username": "me@example.com", "password": "secret123",
                "uris": [{"uri": "https://github.com"}],
                "totp": "otpauth://totp/GitHub:me?secret=JBSWY3DPEHPK3PXP",
            },
            "fields": [{"name": "恢复码", "value": "AAAA-BBBB", "type": 0}],
        },
        {"type": 2, "name": "安全笔记一条", "notes": "不该被导入"},
        {"type": 1, "name": "", "folderId": None, "login": {"username": "", "password": "", "uris": []}},
        {
            "type": 1, "name": "", "folderId": None,
            "login": {"username": "bob@example.com", "password": "x", "uris": [{"uri": "https://www.bobsite.cn/login"}]},
        },
    ],
}, ensure_ascii=False)


class FormatDetectTest(unittest.TestCase):
    def test_bitwarden_json(self):
        self.assertEqual(importer.detect_format("export.json", BITWARDEN_JSON), "bitwarden")

    def test_chrome_csv(self):
        self.assertEqual(importer.detect_format("passwords.csv", CHROME_CSV), "chrome_csv")

    def test_firefox_csv(self):
        self.assertEqual(importer.detect_format("logins.csv", FIREFOX_CSV), "firefox_csv")

    def test_unknown(self):
        self.assertEqual(importer.detect_format("x.txt", "这不是任何格式"), "unknown")


class CsvParseTest(unittest.TestCase):
    def test_chrome_with_quotes_and_comma(self):
        result = importer.parse_export("passwords.csv", CHROME_CSV)
        self.assertEqual(result.fmt, "chrome_csv")
        self.assertEqual(len(result.items), 2)
        first, second = result.items
        self.assertEqual(first.platform, "GitHub")
        self.assertEqual(first.username, "me@example.com")
        self.assertEqual(first.url, "https://github.com")
        self.assertEqual(second.password, 'pa,ss"word')
        self.assertEqual(second.note, "备注一条")

    def test_firefox_ignores_extra_columns(self):
        result = importer.parse_export("logins.csv", FIREFOX_CSV)
        self.assertEqual(len(result.items), 1)
        self.assertEqual(result.items[0].username, "tom@example.com")
        self.assertEqual(result.items[0].platform, "mail.example.com")

    def test_generic_csv_with_chinese_header(self):
        result = importer.parse_export("bank.csv", GENERIC_CSV)
        item = result.items[0]
        self.assertEqual(item.platform, "某某银行")
        self.assertEqual(item.username, "6222user")
        self.assertEqual(item.note, "工资卡")

    def test_missing_password_column_is_rejected(self):
        with self.assertRaises(ValueError) as ctx:
            importer.parse_export("bad.csv", "name,url,username\nA,https://a.com,u\n")
        self.assertIn("密码列", str(ctx.exception))

    def test_blank_rows_are_skipped_silently(self):
        text = "name,url,username,password\nA,https://a.com,u,p\n\n,,\n"
        result = importer.parse_export("x.csv", text)
        self.assertEqual(len(result.items), 1)


class BitwardenParseTest(unittest.TestCase):
    def test_login_items_and_folders(self):
        result = importer.parse_export("bitwarden.json", BITWARDEN_JSON)
        # type=2 跳过、空条目跳过 → 剩 2 条
        self.assertEqual(len(result.items), 2)
        self.assertEqual(result.skipped, 2)
        gh = result.items[0]
        self.assertEqual(gh.category, "工作")
        self.assertTrue(gh.totp.startswith("otpauth://"))
        self.assertEqual(len(gh.custom_fields), 1)
        self.assertEqual(gh.custom_fields[0]["label"], "恢复码")
        # 平台名缺失 → 用网址主机兜底，并去掉 www.
        second = result.items[1]
        self.assertEqual(second.platform, "bobsite.cn")

    def test_encrypted_export_is_rejected(self):
        text = json.dumps({"encrypted": True, "items": []})
        with self.assertRaises(ValueError) as ctx:
            importer.parse_export("bw.json", text)
        self.assertIn("未加密", str(ctx.exception))

    def test_empty_export_is_rejected(self):
        text = json.dumps({"encrypted": False, "items": [{"type": 2, "name": "笔记"}]})
        with self.assertRaises(ValueError):
            importer.parse_export("bw.json", text)


class IdentityGuessTest(unittest.TestCase):
    def test_email(self):
        self.assertEqual(importer.guess_identity("me@example.com"), ("email", "me@example.com"))

    def test_phone(self):
        self.assertEqual(importer.guess_identity("13800138000"), ("phone", "13800138000"))

    def test_random_username_is_not_an_identity(self):
        self.assertIsNone(importer.guess_identity("ghost_runner_88"))
        self.assertIsNone(importer.guess_identity("10086"))
        self.assertIsNone(importer.guess_identity(""))


class DedupeKeyTest(unittest.TestCase):
    def test_platform_and_username_lowercased(self):
        item = importer.ImportItem(platform="GitHub", username="Me@Example.com")
        self.assertEqual(importer.dedupe_key(item), ("github", "me@example.com"))

    def test_falls_back_to_host(self):
        item = importer.ImportItem(platform="", url="https://www.foo.com/login", username="u")
        self.assertEqual(importer.dedupe_key(item), ("foo.com", "u"))


class DecodeTest(unittest.TestCase):
    def test_utf8_bom_is_stripped(self):
        payload = "\ufeffname,url,username,password\nA,https://a.com,u,p\n".encode("utf-8")
        result = importer.parse_export("x.csv", payload)
        self.assertEqual(len(result.items), 1)

    def test_gbk_fallback(self):
        payload = "平台,账号,密码\n某某站,user,pw\n".encode("gbk")
        result = importer.parse_export("x.csv", payload)
        self.assertEqual(result.items[0].platform, "某某站")


if __name__ == "__main__":
    unittest.main()
