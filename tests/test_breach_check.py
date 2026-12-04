#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：breach_check.py 的离线单元测试：SHA-1 分桶、密码去重分组、响应解析、
      三态归并（命中/未命中/未完成）、取消与锁库清空。全程注入假查询函数，不联网。

设计初心：泄露检测的价值全在「失败不能算安全」这一条上，所以三态必须被测试钉死；
          同时把「不落盘、不留明文」变成可断言的行为（结果里只有账号 id 与次数）。

数据源与口径：全部使用构造数据，不读 data/vault.db，不发起任何 HTTP 请求。

上下游调用关系：被测模块 breach_check.py；由 pytest / unittest discover 运行。
"""
import os
import sys
import threading
import time
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import breach_check as bc  # noqa: E402


def _wait_done(session, timeout=5.0):
    """等后台扫描进入终态，超时直接判失败（避免测试挂死）。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        state = session.snapshot()
        if state["status"] in (bc.STATUS_DONE, bc.STATUS_CANCELLED):
            return state
        time.sleep(0.01)
    raise AssertionError(f"扫描未在 {timeout}s 内结束：{session.snapshot()['status']}")


class Sha1SplitTest(unittest.TestCase):
    def test_known_vector(self):
        prefix, suffix = bc.split_sha1("password")
        self.assertEqual(prefix, "5BAA6")
        self.assertEqual(suffix, "1E4C9B93F3F0682250B6CF8331B7EE68FD8")

    def test_prefix_is_five_uppercase_hex(self):
        prefix, suffix = bc.split_sha1("把中文和符号也一起算 ✅")
        self.assertEqual(len(prefix), 5)
        self.assertEqual(len(suffix), 35)
        self.assertEqual(prefix, prefix.upper())


class GroupAndBucketTest(unittest.TestCase):
    def test_same_password_merges_into_one_group(self):
        groups = bc.group_passwords([(3, "aaa"), (1, "aaa"), (2, "bbb"), (4, "")])
        self.assertEqual(groups, {"aaa": [1, 3], "bbb": [2]})

    def test_each_password_keeps_full_suffix(self):
        buckets = bc.build_buckets({"aaa": [1], "bbb": [2]})
        self.assertEqual(sum(len(entries) for entries in buckets.values()), 2)
        for entries in buckets.values():
            for suffix, _ids in entries:
                self.assertEqual(len(suffix), 35)

    def test_same_prefix_merges_into_one_bucket(self):
        # 两个不同密码撞到同一前缀（极少数）时必须并进一个桶，一次请求覆盖两条
        original = bc.split_sha1
        bc.split_sha1 = lambda pw: ("AAAAA", pw.ljust(35, "0"))
        try:
            buckets = bc.build_buckets({"aaa": [1], "bbb": [2]})
        finally:
            bc.split_sha1 = original
        self.assertEqual(list(buckets.keys()), ["AAAAA"])
        self.assertEqual(len(buckets["AAAAA"]), 2)


class ParseBodyTest(unittest.TestCase):
    def test_padding_rows_are_dropped(self):
        body = "AAAA:0\r\nBBBB:42\r\nCCCC:0\r\n"
        self.assertEqual(bc.parse_range_body(body), {"BBBB": 42})

    def test_bad_lines_are_skipped(self):
        body = "garbage\n\nDDDD:not-a-number\nEEEE:7\n"
        self.assertEqual(bc.parse_range_body(body), {"EEEE": 7})


class ScanSessionTest(unittest.TestCase):
    def _session(self, answer):
        """answer: 前缀 -> dict 或 None，模拟命中/失败。"""
        calls = []

        def fake_query(prefix, timeout):
            calls.append(prefix)
            return answer.get(prefix)

        session = bc.BreachScanSession(query_fn=fake_query, concurrency=1, jitter=(0, 0))
        return session, calls

    def test_hit_and_clean_are_counted_separately(self):
        groups = {"password": [1, 2], "strong-unique-pw": [3]}
        prefix_hit, suffix_hit = bc.split_sha1("password")
        prefix_ok, _ = bc.split_sha1("strong-unique-pw")
        answer = {
            prefix_hit: {suffix_hit: 12345},
            prefix_ok: {},
        }
        session, _calls = self._session(answer)
        result = session.start(groups)
        self.assertNotIn("error", result)
        state = _wait_done(session)
        self.assertEqual(state["status"], bc.STATUS_DONE)
        self.assertEqual(state["total"], 3)
        self.assertEqual(state["checked"], 3)
        self.assertEqual(state["hit_count"], 2)      # password 被两个账号共用
        self.assertEqual(state["clean_count"], 1)
        self.assertEqual(state["failed_count"], 0)
        self.assertEqual(len(state["hits"]), 1)
        self.assertEqual(state["hits"][0]["count"], 12345)
        self.assertEqual(state["hits"][0]["account_ids"], [1, 2])

    def test_failure_never_counts_as_safe(self):
        groups = {"password": [1]}
        prefix, _ = bc.split_sha1("password")
        session, _calls = self._session({prefix: None})   # 模拟超时/503
        session.start(groups)
        state = _wait_done(session)
        self.assertEqual(state["failed_count"], 1)
        self.assertEqual(state["failed_ids"], [1])
        self.assertEqual(state["clean_count"], 0)
        self.assertEqual(state["hit_count"], 0)

    def test_results_carry_no_secrets(self):
        groups = {"password": [1]}
        prefix, suffix = bc.split_sha1("password")
        session, _calls = self._session({prefix: {suffix: 9}})
        session.start(groups)
        state = _wait_done(session)
        blob = repr(state)
        self.assertNotIn("password", blob)
        self.assertNotIn(prefix, blob)
        self.assertNotIn(suffix, blob)

    def test_empty_library_is_rejected(self):
        session, _calls = self._session({})
        self.assertEqual(session.start({}), {"error": "empty"})

    def test_cancel_and_clear_wipes_everything(self):
        groups = {"password": [1]}
        prefix, suffix = bc.split_sha1("password")
        session, _calls = self._session({prefix: {suffix: 9}})
        session.start(groups)
        _wait_done(session)
        session.cancel_and_clear()
        state = session.snapshot()
        self.assertEqual(state["status"], bc.STATUS_IDLE)
        self.assertEqual(state["hits"], [])
        self.assertEqual(state["total"], 0)

    def test_stale_generation_cannot_write_back(self):
        """模拟锁库后旧线程还想写结果：代际号变了就一个字都不许落地。"""
        session, _calls = self._session({})
        slot = {"entries": [(bc.split_sha1("x")[1], [1])], "data": {"what": 1}}
        before = session.snapshot()
        session.cancel_and_clear()
        session._absorb(slot, generation=0)   # 拿旧代际号写
        after = session.snapshot()
        self.assertEqual(after["checked"], before["checked"])
        self.assertEqual(after["hits"], [])


class ScanGuardTest(unittest.TestCase):
    """扫描的两类守卫：网络层不能把异常当安全；多代际之间不能互相污染状态。"""

    class _FakeResponse:
        def __init__(self, body: bytes):
            self._body = body

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

        def read(self, n=-1):
            return self._body if n is None or n < 0 else self._body[:n]

    def _with_body(self, body: bytes):
        original = bc.urllib.request.urlopen
        bc.urllib.request.urlopen = lambda *a, **k: self._FakeResponse(body)
        return original

    def test_empty_body_counts_as_failure(self):
        original = self._with_body(b"")
        try:
            self.assertIsNone(bc.query_hibp_prefix("5BAA6"), "空响应必须算未完成，不能算未命中")
        finally:
            bc.urllib.request.urlopen = original

    def test_truncated_body_counts_as_failure(self):
        body = (b"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA:1\n" * 20000)
        self.assertGreater(len(body), bc._MAX_BODY_BYTES)
        original = self._with_body(body)
        try:
            self.assertIsNone(bc.query_hibp_prefix("5BAA6"), "超长响应被截断时不能当成查完了")
        finally:
            bc.urllib.request.urlopen = original

    def test_normal_body_is_parsed(self):
        original = self._with_body(b"BBBB:42\r\nCCCC:0\r\n")
        try:
            self.assertEqual(bc.query_hibp_prefix("5BAA6"), {"BBBB": 42})
        finally:
            bc.urllib.request.urlopen = original


    def test_slow_old_scan_cannot_flip_new_status(self):
        """上一轮还卡在网络请求时又开新扫描：旧线程退出不能把新扫描的状态冲掉。"""
        release_old = threading.Event()
        release_new = threading.Event()

        def make_query(release):
            def query(prefix, timeout):
                release.wait(3.0)
                return {}
            return query

        session = bc.BreachScanSession(query_fn=make_query(release_old), concurrency=1, jitter=(0, 0))
        first = session.start({"aaa": [1]})
        self.assertNotIn("error", first)
        time.sleep(0.05)

        session.cancel_and_clear()          # 锁库场景
        session._query = make_query(release_new)   # 新扫描也卡住，否则测不到旧线程的收尾
        second = session.start({"bbb": [2]})
        self.assertNotIn("error", second)
        self.assertNotEqual(first["scan_id"], second["scan_id"])

        release_old.set()                    # 只放旧线程，让它跑完 finally
        time.sleep(0.4)
        mid = session.snapshot()
        self.assertEqual(mid["scan_id"], second["scan_id"])
        self.assertEqual(mid["status"], bc.STATUS_RUNNING, "旧线程不得把新扫描标成已结束")
        self.assertEqual(mid["checked"], 0, "旧线程不得往新扫描里写计数")

        release_new.set()                    # 新扫描正常完成
        state = _wait_done(session)
        self.assertEqual(state["scan_id"], second["scan_id"], "状态必须属于新扫描")
        self.assertEqual(state["status"], bc.STATUS_DONE)
        self.assertEqual(state["total"], 1)
        self.assertEqual(state["clean_count"], 1, "新扫描的结果不能被旧线程冲掉")


if __name__ == "__main__":
    unittest.main()
