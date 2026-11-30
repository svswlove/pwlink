#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：同步握手能力位与救援密钥清单的拦截规则。
设计初心：旧端（v1.3.1 及以前）不认识 kf_entries，拿到新库会把明文头里这一键丢掉；
          用户直到「忘了主密码那天」才发现 U 盘里的文件打不开。所以这条规则不是锦上添花，
          它是整套救援密钥能不能真正兑现的前提，必须单独锁死。
数据源与口径：纯函数级测试，不启服务、不碰磁盘库。
上下游调用关系：被 pytest 收集；对应 sync_protocol.state_header / capability_block。
"""
import os
import sys

PWGRAPH_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PWGRAPH_DIR not in sys.path:
    sys.path.insert(0, PWGRAPH_DIR)

import sync_protocol as proto  # noqa: E402
from sync_merge import View  # noqa: E402


def _view(**kw):
    base = dict(vault_id="v1", key_epoch="3", key_id="k1", vault_rev=7)
    base.update(kw)
    return View(**base)


def _state(has_kf=False, caps=("kf_v2",)):
    return {"vault_id": "v1", "has_kf": has_kf, "capabilities": list(caps)}


def test_state_header_declares_capability_and_kf_flag():
    hdr = {"salt": "s", "kdf_n": "65536", "check": "c",
           "kf_entries": '[{"pub":"a","wrap":"b","created_at":"1"}]'}
    st = proto.state_header(_view(), hdr, "", "d", False)
    assert st["capabilities"] == ["kf_v2"]
    assert st["has_kf"] is True
    # 只暴露解锁必需的最小头参数，清单本体不出网
    assert st["container"] == {"salt": "s", "kdf_n": "65536", "check": "c"}


def test_state_header_without_kf():
    st = proto.state_header(_view(), {"salt": "s"}, "", "d", True)
    assert st["has_kf"] is False


def test_state_header_tolerates_broken_kf_json():
    st = proto.state_header(_view(), {"kf_entries": "not json"}, "", "d", False)
    assert st["has_kf"] is False


def test_blocked_when_peer_lacks_capability():
    blocked, why = proto.capability_block(_state(has_kf=True), _state(caps=()))
    assert blocked and "手机端" in why
    blocked, why = proto.capability_block(_state(caps=()), _state(has_kf=True, caps=()))
    assert blocked and "电脑端" in why


def test_allowed_when_both_support():
    assert proto.capability_block(_state(has_kf=True), _state(has_kf=True)) == (False, "")


def test_allowed_when_no_kf_at_all():
    """两端都没有救援密钥时，旧端照样能同步——不能因为升级就把老用户挡在门外。"""
    assert proto.capability_block(_state(caps=()), _state(caps=())) == (False, "")


def test_missing_capabilities_field_treated_as_old():
    pc = {"vault_id": "v1", "has_kf": True}
    assert proto.capability_block(pc, {"vault_id": "v1"})[0] is True
