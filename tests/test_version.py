"""职责：守住 version.py 的版本比较语义与 /api/update_check 的纯解析函数，全程不联网。

设计初心：版本比较是「要不要提示更新」的唯一判据，两端（桌面/安卓）必须同口径；
          解析函数一旦联网就变成不可测，所以网络与解析分开，这里只碰纯函数。
数据源与口径：直接 import version.py 与 app.py；不启动服务、不读真实密码库。
上下游调用关系：被 pytest 收集；version.py 是版本号唯一来源。
"""
import os
import sys
import tempfile

import pytest

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)

from version import APP_VERSION, is_newer, parse_version  # noqa: E402

# 导入 app 只为拿 parse_release_payload：先把库路径指到临时位置，绝不碰真实库
_PREV_DB_PATH = os.environ.get("PWGRAPH_DB_PATH")
os.environ["PWGRAPH_DB_PATH"] = os.path.join(tempfile.gettempdir(), "pwgraph_test_version_vault.db")
try:
    import app as app_mod  # noqa: E402
finally:
    if _PREV_DB_PATH is None:
        os.environ.pop("PWGRAPH_DB_PATH", None)
    else:
        os.environ["PWGRAPH_DB_PATH"] = _PREV_DB_PATH


@pytest.mark.parametrize("candidate,current,expected", [
    ("1.3.2", "1.3.1", True),
    ("1.3.1", "1.3.2", False),
    ("1.3.10", "1.3.1", True),
    ("1.3.1", "1.3.10", False),
    ("v1.3.1", "1.3.1", False),
    ("1.3.1", "V1.3.1", False),
    ("1.3.1-rc", "1.3.1", False),   # 预发布比同号正式版旧
    ("1.3.1", "1.3.1-rc", True),
    ("1.4", "1.4.0", False),        # 末尾 0 不算差异
    ("1.4.0", "1.4", False),
    ("", "", False),
    ("", "1.0", False),
    ("abc", "1.0", False),
    ("1.0", "abc", False),          # 解析不了的串不提示更新，不靠 0 兜底
    ("1.3.2-rc1", "1.3.1", True),  # 预发布也比上一版新
    ("1.3.2-rc2", "1.3.2-rc1", True),   # 同号预发布按数字比，rc2 > rc1
    ("1.3.2-rc1", "1.3.2-rc10", False),
    ("1.3.2-beta", "1.3.2-rc1", False),  # beta 排在 rc 前
    ("v1.3.2+win64", "1.3.1", True),    # +build 元数据忽略
    ("1.3.2+win64", "1.3.2", False),
])
def test_is_newer(candidate, current, expected):
    assert is_newer(candidate, current) is expected


def test_parse_version_normalizes_prefix_and_trailing_zeros():
    assert parse_version("v1.3.1") == parse_version("1.3.1")
    assert parse_version("1.4") == parse_version("1.4.0")
    assert parse_version("1.3.1-rc") < parse_version("1.3.1")
    assert parse_version("1.3.10") > parse_version("1.3.1")


def test_parse_version_handles_garbage_without_raising():
    assert parse_version("") is None
    assert parse_version(None) is None
    assert parse_version("nightly") is None
    assert parse_version("1.x.3") is None   # 非数字段直接判无效，不用 0 冒充
    assert isinstance(parse_version("abc"), type(None))


def test_parse_release_payload_normal_body():
    out = app_mod.parse_release_payload({
        "tag_name": "v1.3.2",
        "html_url": "https://github.com/svswlove/pwlink/releases/tag/v1.3.2",
    })
    assert set(out) == {"current", "latest", "latest_tag", "has_update", "url", "error"}
    assert out["current"] == APP_VERSION
    assert out["latest"] == "1.3.2"
    assert out["latest_tag"] == "v1.3.2"
    assert out["has_update"] is is_newer("1.3.2", APP_VERSION)
    assert out["url"] == "https://github.com/svswlove/pwlink/releases/tag/v1.3.2"
    assert out["error"] == ""
    # 固定一个无论如何都更新的版本号，避免 APP_VERSION 上调后这条断言失去意义
    assert app_mod.parse_release_payload({"tag_name": "v999.0.0"})["has_update"] is True


@pytest.mark.parametrize("payload", [
    {"html_url": "https://example.com"},   # 缺 tag_name
    {"tag_name": ""},                       # 空 tag_name
    {"tag_name": None},
    None,
    ["v1.3.2"],
    "v1.3.2",
])
def test_parse_release_payload_bad_body(payload):
    out = app_mod.parse_release_payload(payload)
    assert out["current"] == APP_VERSION
    assert out["latest"] == ""
    assert out["latest_tag"] == ""
    assert out["has_update"] is False
    assert out["url"] == ""
    assert out["error"].startswith("检查失败：")


def test_parse_release_payload_never_touches_network(monkeypatch):
    def _boom(*args, **kwargs):
        raise AssertionError("parse_release_payload 不该发起任何网络请求")

    monkeypatch.setattr(app_mod.urllib.request, "urlopen", _boom)
    out = app_mod.parse_release_payload({"tag_name": "v1.3.2", "html_url": "https://example.com"})
    assert out["latest"] == "1.3.2"
    assert out["error"] == ""
