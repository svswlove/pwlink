#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：守住 Android 用的黄金向量与桌面实现一致——协议改了却忘了重跑导出工具时，这里亮红灯。
设计初心：向量文件是「两端逐字节对齐」的唯一凭据。它一旦过期，安卓端测的其实是旧协议，
          而且照样全绿——这种「绿着的错」比红更危险。所以把「重新算一遍再比对」做成测试。
数据源与口径：直接调用 tools/export_golden_vectors.build_vectors()，与磁盘文件逐字段比对。
上下游调用关系：被 pytest 收集；依赖 tools/export_golden_vectors.py。
"""
import json
import os
import sys

import pytest

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)
_TOOLS_DIR = os.path.join(_REPO_DIR, "tools")
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

import export_golden_vectors as exp  # noqa: E402


def test_golden_vectors_file_matches_current_implementation():
    with open(exp.OUT_PATH, encoding="utf-8") as f:
        on_disk = json.load(f)
    fresh = json.loads(json.dumps(exp.build_vectors(), ensure_ascii=False))
    assert on_disk == fresh, (
        "golden_vectors.json 与当前实现不一致——协议改过了，请重跑 "
        "`python tools/export_golden_vectors.py` 并提交更新后的向量文件"
    )


def test_golden_vectors_cover_all_sections():
    data = exp.build_vectors()
    for section in ("sas", "pair_key", "pair_key_wrap", "unlock_mac",
                    "epoch_mac", "logical_digest"):
        assert data.get(section), f"向量缺少 {section} 段"


def test_golden_vectors_have_no_placeholder_text():
    """向量是数据文件，混进模板占位符就说明生成脚本被手改过。"""
    with open(exp.OUT_PATH, encoding="utf-8") as f:
        raw = f.read()
    assert "{{" not in raw and "}}" not in raw


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-q"]))
