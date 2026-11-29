#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：验证 M2 合并计划引擎（sync_merge.py）的三方比对与计划产出：字段级定论、实体级删改冲突、
      分类引用完整性、同名分类与重复绑定的语义去重、密码历史并集、无基线模式与摘要确定性。
设计初心：合并计划是整条同步链里唯一会「替人决定丢弃什么」的地方，算错一次就是丢密码。
          所以每个判定分支都用测试钉死，且每次都要验「计划自洽」——把计划应用一遍算出的摘要，
          必须等于计划里声明的 expected_digest，否则说明计划内部前后矛盾。
数据源与口径：全部在内存里直接构造逻辑视图（不造库文件、不读生产库），只有 load_view 一项
              用临时目录里的真实 PWV1 库验证读取口径。
上下游调用关系：导入 sync_merge.py；作为 M2 验收与后续 M3 落地前的回归门禁。
"""
import base64
import os
import secrets
import sys
import tempfile
import unittest

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import security  # noqa: E402
import sync_merge as M  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

MASTER_PW = "MergeTest#2026"


# ---------------------------------------------------------------------------
# 构造辅助
# ---------------------------------------------------------------------------

def acc(uid, **kw):
    d = dict(platform="GitHub", username="alice", url="", category="", note="", pinned="0",
             password_enc="enc-" + uid, totp_enc="", custom_fields_enc="",
             password_fp="pw-" + uid, totp_fp="", custom_fields_fp="")
    d.update(kw)
    return M.Account(uid=uid, **d)


def ident(uid, **kw):
    d = dict(kind="email", value="a@example.com", label="", ownership="self",
             owner_note="", note="")
    d.update(kw)
    return M.Identity(uid=uid, **d)


def link(uid, account_uid, identity_uid, relation="bound"):
    return M.Link(uid=uid, account_uid=account_uid, identity_uid=identity_uid, relation=relation)


def cat(uid, name, sort_order="0"):
    return M.Category(uid=uid, name=name, sort_order=sort_order)


def hist(uid, account_uid, fp, enc="", changed_at=""):
    return M.HistoryEntry(uid=uid, account_uid=account_uid, password_enc=enc or ("enc-" + uid),
                          password_fp=fp, changed_at=changed_at or uid)


def view(label, accounts=(), identities=(), links=(), categories=(), history=()):
    v = M.View(label, vault_id="V-test", key_epoch="1", key_id="K-test", vault_rev=10)
    for x in accounts:
        v.accounts[x.uid] = x
    for x in identities:
        v.identities[x.uid] = x
    for x in links:
        v.links[(x.account_uid, x.identity_uid)] = x
    for x in categories:
        v.categories[x.uid] = x
    for x in history:
        v.history[x.uid] = x
    return v


class PlanTestBase(unittest.TestCase):
    def assertPlanSelfConsistent(self, plan, local):
        """计划必须自洽：把 operations 应用一遍得到的摘要 = plan.expected_digest。"""
        applied = M.simulate_apply(local, plan)
        self.assertEqual(M.logical_digest(applied), plan["expected_digest"],
                         "计划应用后的摘要与 expected_digest 不一致，说明 operations 漏项或多项")

    def assertIdempotent(self, plan, local):
        """同一份计划应用两次，结果与一次相同。"""
        once = M.simulate_apply(local, plan)
        twice = M.simulate_apply(once, plan)
        self.assertEqual(M.logical_digest(once), M.logical_digest(twice), "计划不幂等")


# ---------------------------------------------------------------------------
# 1 字段级三方合并
# ---------------------------------------------------------------------------

class TestFieldLevelMerge(PlanTestBase):
    def test_single_side_change_adopted_without_conflict(self):
        base = view("base", [acc("a1", note="旧", password_fp="p1")])
        local = view("local", [acc("a1", note="桌面改的", password_fp="p1")])
        remote = view("remote", [acc("a1", note="旧", category="开发", password_fp="p1")])

        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"], plan["conflicts"])
        self.assertEqual(plan["mode"], "three-way")
        self.assertPlanSelfConsistent(plan, local)

        merged = M.simulate_apply(local, plan).accounts["a1"]
        self.assertEqual(merged.note, "桌面改的")
        self.assertEqual(merged.category, "开发")

    def test_both_sides_same_value_is_auto(self):
        base = view("b", [acc("a1", note="原")])
        local = view("l", [acc("a1", note="都改成这个")])
        remote = view("r", [acc("a1", note="都改成这个")])
        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"])
        self.assertEqual(plan["conflicts"], [])
        self.assertPlanSelfConsistent(plan, local)

    def test_both_sides_different_value_conflicts(self):
        base = view("b", [acc("a1", note="原")])
        local = view("l", [acc("a1", note="桌面的")])
        remote = view("r", [acc("a1", note="手机的")])
        plan = M.build_plan(base, local, remote)
        self.assertFalse(plan["ready"])
        kinds = [(c["kind"], c["fields"][0]["kind"], c["fields"][0]["field"]) for c in plan["conflicts"]]
        self.assertIn(("account_field", "field", "note"), kinds)
        self.assertPlanSelfConsistent(plan, local)

    def test_secret_field_compared_by_plaintext_fingerprint(self):
        """密文不同但明文相同（重新加密）不算改；明文不同才算冲突。"""
        base = view("b", [acc("a1", password_enc="encA", password_fp="same")])
        local = view("l", [acc("a1", password_enc="encB", password_fp="same")])
        remote = view("r", [acc("a1", password_enc="encC", password_fp="same")])
        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"], "密文变了但明文没变，不该报冲突")

        local2 = view("l", [acc("a1", password_enc="encB", password_fp="pwLocal")])
        remote2 = view("r", [acc("a1", password_enc="encC", password_fp="pwRemote")])
        plan2 = M.build_plan(base, local2, remote2)
        self.assertFalse(plan2["ready"])
        self.assertEqual(plan2["conflicts"][0]["fields"][0]["field"], "password")
        # 冲突项只出指纹，不出明文
        self.assertEqual(plan2["conflicts"][0]["fields"][0]["local"], "pwLocal")

    def test_required_field_emptied_by_either_side_conflicts(self):
        base = view("b", [acc("a1", platform="GitHub")])
        local = view("l", [acc("a1", platform="")])
        remote = view("r", [acc("a1", platform="GitHub")])
        plan = M.build_plan(base, local, remote)
        self.assertFalse(plan["ready"])
        self.assertEqual(plan["conflicts"][0]["fields"][0]["kind"], "required_empty")

        # 两边都空也要拦（必填不能为空）
        plan2 = M.build_plan(base, view("l", [acc("a1", platform="")]),
                             view("r", [acc("a1", platform="")]))
        self.assertFalse(plan2["ready"])


# ---------------------------------------------------------------------------
# 2 实体级删改冲突
# ---------------------------------------------------------------------------

class TestDeleteModifyConflict(PlanTestBase):
    def test_delete_propagates_when_other_side_untouched(self):
        base = view("b", [acc("a1")])
        local = view("l", [acc("a1")])
        remote = view("r", [])
        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"])
        self.assertEqual([(o["op"], o["uid"], o["tombstone"]) for o in plan["operations"]],
                         [("delete_account", "a1", True)])
        self.assertEqual(M.simulate_apply(local, plan).accounts, {})

    def test_delete_vs_modify_is_conflict_not_delete(self):
        """一端删、另一端改过：绝不能删除优先，必须停下来让人选。"""
        base = view("b", [acc("a1")])
        local = view("l", [acc("a1", note="改过")])
        remote = view("r", [])
        plan = M.build_plan(base, local, remote)
        self.assertFalse(plan["ready"])
        self.assertEqual(plan["conflicts"][0]["kind"], "delete_modify")
        self.assertEqual(plan["conflicts"][0]["options"], ["confirm_delete", "keep_modified"])
        # 冲突未决时不得自动删除
        self.assertFalse([o for o in plan["operations"] if o["op"] == "delete_account"])

    def test_keep_modified_option_offers_tombstone_removal(self):
        """选「保留修改版」时必须能撤销墓碑，否则下次同步又被删。"""
        base = view("b", [acc("a1")])
        local = view("l", [acc("a1", note="改过")])
        remote = view("r", [])
        plan = M.build_plan(base, local, remote)
        conflict = plan["conflicts"][0]
        self.assertIn("keep_modified", conflict["options"])
        # 撤销墓碑的操作形状（M3 执行时填入）
        removal = {"op": "remove_tombstone", "entity": "account", "uid": "a1"}
        applied = M.simulate_apply(local, {"operations": [removal]})
        self.assertEqual(len(applied.accounts), 1)


# ---------------------------------------------------------------------------
# 3 分类引用完整性
# ---------------------------------------------------------------------------

class TestCategoryIntegrity(PlanTestBase):
    def test_deleting_referenced_category_is_conflict(self):
        base = view("b", [acc("a1", category="金融")], categories=[cat("c1", "金融")])
        local = view("l", [acc("a1", category="金融")], categories=[cat("c1", "金融")])
        # 远端删了分类但账号还挂着旧分类名（真实库里可能由外部工具或旧版本造成）
        remote = view("r", [acc("a1", category="金融")], categories=[])
        plan = M.build_plan(base, local, remote)
        kinds = {c["kind"] for c in plan["conflicts"]}
        self.assertIn("orphan_category", kinds)

    def test_renamed_category_without_account_update_is_orphan(self):
        """分类改名但账号没跟着改：账号引用悬空，必须拦下。"""
        base = view("b", [acc("a1", category="旧组")], categories=[cat("c1", "旧组")])
        local = view("l", [acc("a1", category="新组")], categories=[cat("c1", "旧组")])
        remote = view("r", [acc("a1", category="旧组")], categories=[cat("c1", "旧组")])
        plan = M.build_plan(base, local, remote)
        self.assertFalse(plan["ready"])
        self.assertIn("orphan_category", {c["kind"] for c in plan["conflicts"]})

    def test_renamed_category_with_accounts_updated_is_clean(self):
        base = view("b", [acc("a1", category="旧组")], categories=[cat("c1", "旧组")])
        local = view("l", [acc("a1", category="新组")], categories=[cat("c1", "新组")])
        remote = view("r", [acc("a1", category="旧组")], categories=[cat("c1", "旧组")])
        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"], plan["conflicts"])
        self.assertPlanSelfConsistent(plan, local)

    def test_free_text_category_never_reported_as_orphan(self):
        """老库里账号上的自由文本（从未进过 categories 表）不该被误报孤儿。"""
        base = view("b", [acc("a1", category="随便写的")])
        local = view("l", [acc("a1", category="随便写的")], categories=[cat("c1", "开发")])
        remote = view("r", [acc("a1", category="随便写的")], categories=[cat("c1", "开发")])
        plan = M.build_plan(base, local, remote)
        self.assertEqual([c for c in plan["conflicts"] if c["kind"] == "orphan_category"], [])


# ---------------------------------------------------------------------------
# 4 语义去重
# ---------------------------------------------------------------------------

class TestSemanticDedupe(PlanTestBase):
    def test_same_named_category_created_on_both_sides_merges(self):
        base = view("b", [])
        local = view("l", [], categories=[cat("c-local", "新组")])
        remote = view("r", [], categories=[cat("c-remote", "新组")])
        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"], plan["conflicts"])
        merged = M.simulate_apply(local, plan)
        self.assertEqual(len(merged.categories), 1, "同名分类没有合并成一条")
        self.assertEqual(list(merged.categories)[0], "c-local", "应保留电脑侧 uid")
        self.assertIn(("merge_category_uid", "c-remote"),
                      [(o["op"], o.get("from_uid")) for o in plan["operations"]])

    def test_same_link_created_on_both_sides_merges(self):
        base = view("b", [acc("a1")], identities=[ident("i1")])
        local = view("l", [acc("a1")], identities=[ident("i1")],
                     links=[link("l1", "a1", "i1")])
        remote = view("r", [acc("a1")], identities=[ident("i1")],
                      links=[link("l2", "a1", "i1")])
        plan = M.build_plan(base, local, remote)
        merged = M.simulate_apply(local, plan)
        self.assertEqual(len(merged.links), 1, "同一对账号/身份重复建了绑定")
        self.assertNotIn("l2", {l.uid for l in merged.links.values()})


# ---------------------------------------------------------------------------
# 5 密码历史
# ---------------------------------------------------------------------------

class TestPasswordHistory(PlanTestBase):
    def test_union_by_plaintext_fingerprint(self):
        base = view("b", [acc("a1")], history=[hist("h1", "a1", "fpOld")])
        local = view("l", [acc("a1")], history=[hist("h1", "a1", "fpOld")])
        remote = view("r", [acc("a1")], history=[hist("h2", "a1", "fpNew")])
        plan = M.build_plan(base, local, remote)
        merged = M.simulate_apply(local, plan)
        self.assertEqual(len(merged.history), 2)
        self.assertIn(("append_history", "h2"),
                      [(o["op"], o.get("uid")) for o in plan["operations"]])
        self.assertPlanSelfConsistent(plan, local)

    def test_same_history_on_both_sides_does_not_duplicate(self):
        base = view("b", [acc("a1")], history=[hist("h1", "a1", "fpOld")])
        local = view("l", [acc("a1")], history=[hist("h1", "a1", "fpOld")])
        remote = view("r", [acc("a1")], history=[hist("h1-remote", "a1", "fpOld")])
        plan = M.build_plan(base, local, remote)
        merged = M.simulate_apply(local, plan)
        self.assertEqual(len(merged.history), 1)
        self.assertIn(("merge_history_uid", "h1-remote"),
                      [(o["op"], o.get("from_uid")) for o in plan["operations"]])

    def test_history_cascades_when_account_deleted(self):
        base = view("b", [acc("a1")], history=[hist("h1", "a1", "fpOld")])
        local = view("l", [acc("a1")], history=[hist("h1", "a1", "fpOld")])
        remote = view("r", [], history=[])
        plan = M.build_plan(base, local, remote)
        self.assertEqual([o["op"] for o in plan["operations"]], ["delete_account"])
        self.assertEqual(M.simulate_apply(local, plan).history, {})

    def test_password_conflict_does_not_auto_write_history(self):
        """当前密码冲突时，被放弃一侧的密码要等人工裁决后才补记，计划里不能自作主张。"""
        base = view("b", [acc("a1", password_fp="pw0")], history=[])
        local = view("l", [acc("a1", password_fp="pwL")], history=[])
        remote = view("r", [acc("a1", password_fp="pwR")], history=[])
        plan = M.build_plan(base, local, remote)
        self.assertFalse(plan["ready"])
        self.assertEqual([o["op"] for o in plan["operations"] if o["op"] == "append_history"], [])


# ---------------------------------------------------------------------------
# 6 无基线模式与摘要确定性
# ---------------------------------------------------------------------------

class TestNoBaseAndDigest(PlanTestBase):
    def test_no_base_differs_everywhere_conflicts(self):
        local = view("l", [acc("a1", note="桌面")])
        remote = view("r", [acc("a1", note="手机")])
        plan = M.build_plan(None, local, remote)
        self.assertEqual(plan["mode"], "no-base")
        self.assertFalse(plan["ready"])
        self.assertEqual(plan["conflicts"][0]["fields"][0]["field"], "note")

    def test_no_base_single_side_presence_is_pending(self):
        local = view("l", [acc("a1")])
        remote = view("r", [acc("a2")])
        plan = M.build_plan(None, local, remote)
        presence = [c for c in plan["conflicts"] if c["kind"] == "presence"]
        self.assertEqual(len(presence), 2)
        self.assertEqual({c["only_in"] for c in presence}, {"local", "remote"})

    def test_digest_ignores_order_and_timestamps(self):
        a1 = acc("a1", created_at="2026-01-01", updated_at="2026-01-01T00:00:00")
        a2 = acc("a2", created_at="2026-02-02", updated_at="2026-02-02T00:00:00")
        v1 = view("v1", [a1, a2])
        # 同样内容、不同插入顺序、不同时间戳
        b1 = acc("a1", created_at="2027-01-01", updated_at="2027-01-01T00:00:00")
        b2 = acc("a2", created_at="2027-02-02", updated_at="2027-02-02T00:00:00")
        v2 = view("v2", [b2, b1])
        self.assertEqual(M.logical_digest(v1), M.logical_digest(v2),
                         "摘要不应受插入顺序与时间戳影响")

    def test_digest_changes_when_content_changes(self):
        v1 = view("v1", [acc("a1", note="A")])
        v2 = view("v2", [acc("a1", note="B")])
        self.assertNotEqual(M.logical_digest(v1), M.logical_digest(v2))

    def test_identical_inputs_produce_ready_empty_plan(self):
        base = view("b", [acc("a1")], identities=[ident("i1")], links=[link("l1", "a1", "i1")])
        local = view("l", [acc("a1")], identities=[ident("i1")], links=[link("l1", "a1", "i1")])
        remote = view("r", [acc("a1")], identities=[ident("i1")], links=[link("l1", "a1", "i1")])
        plan = M.build_plan(base, local, remote)
        self.assertTrue(plan["ready"])
        self.assertEqual(plan["operations"], [])
        self.assertEqual(plan["expected_digest"], M.logical_digest(local))

    def test_plan_id_is_content_addressed(self):
        base = view("b", [acc("a1", note="原")])
        local = view("l", [acc("a1", note="桌面")])
        remote = view("r", [acc("a1", note="原")])
        p1 = M.build_plan(base, local, remote)
        p2 = M.build_plan(base, local, remote)
        self.assertEqual(p1["plan_id"], p2["plan_id"], "同一组输入应产出同一 plan_id")
        remote2 = view("r", [acc("a1", note="手机又改过")])
        p3 = M.build_plan(base, local, remote2)
        self.assertNotEqual(p1["plan_id"], p3["plan_id"])

    def test_plan_is_idempotent(self):
        base = view("b", [acc("a1", note="原")], categories=[cat("c1", "开发")])
        local = view("l", [acc("a1", note="桌面")], categories=[cat("c1", "开发")])
        remote = view("r", [acc("a1", note="原", category="开发")],
                      categories=[cat("c1", "开发"), cat("c2", "新增")])
        plan = M.build_plan(base, local, remote)
        self.assertPlanSelfConsistent(plan, local)
        self.assertIdempotent(plan, local)


# ---------------------------------------------------------------------------
# 读取真实容器
# ---------------------------------------------------------------------------

class TestLoadViewFromVault(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = os.path.join(self.tmp.name, "vault.db")
        repo = VaultRepository(self.path)
        repo.init_db()
        salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        key = security.derive(MASTER_PW, salt, n=security.SCRYPT_N)
        repo.open_vault(key)
        repo.update_meta_batch({"salt": salt, "kdf_n": str(security.SCRYPT_N),
                                "check": security.encrypt(key, "vault-ok")})
        self.aid = repo.save_account(key, {"platform": "GitHub", "username": "alice",
                                          "password": "InitialSecret!111"})
        self.iid = repo.save_identity({"kind": "email", "value": "alice@example.com"})
        repo.link(self.aid, self.iid)
        repo.save_account(key, {"id": self.aid, "platform": "GitHub", "username": "alice",
                                "password": "SecondSecret!222"})
        repo.close_vault()

    def test_load_view_maps_by_uid_and_hides_plaintext(self):
        v = M.load_view(self.path, MASTER_PW, "桌面")
        self.assertEqual(len(v.accounts), 1)
        a = next(iter(v.accounts.values()))
        self.assertTrue(a.uid)
        self.assertEqual(a.platform, "GitHub")
        self.assertEqual(len(a.password_fp), 16)
        # 指纹不可反推，也不该等于明文
        self.assertNotIn("SecondSecret!222", a.password_fp)
        self.assertEqual(len(v.identities), 1)
        self.assertEqual(len(v.links), 1)
        self.assertEqual(len(v.history), 1, "改过一次密码，历史应有 1 条")

    def test_digest_is_stable_across_reads(self):
        v1 = M.load_view(self.path, MASTER_PW, "a")
        v2 = M.load_view(self.path, MASTER_PW, "b")
        self.assertEqual(M.logical_digest(v1), M.logical_digest(v2))

    def test_wrong_password_rejected(self):
        with self.assertRaises(PermissionError):
            M.load_view(self.path, "wrong-password")


if __name__ == "__main__":
    unittest.main(verbosity=2)
