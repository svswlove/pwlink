"""职责：程序版本号唯一来源。桌面端界面、/api/status、检查更新与打包脚本都从这里读。

设计初心：版本比较是「要不要提示更新」的唯一判据，桌面端与安卓端必须同口径，
          所以解析规则写死在这里，两端照抄；解析失败一律返回 None，绝不用 0 冒充。
数据源与口径：GitHub Releases 的 tag（形如 v1.3.2 / v1.3.2-rc1 / v1.3.2+win64）。
上下游调用关系：被 app.py（/api/status、/api/update_check）、packaging/build.ps1
                （只读 APP_VERSION 文本）与 tests/test_version.py 使用。
"""
import re

APP_VERSION = "1.4.0"

# 严格形态：可选前导 v/V，数字段，可选 -预发布，可选 +构建元数据
_VER_RE = re.compile(
    r"^[vV]?(\d+(?:\.\d+)*)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$"
)


def parse_version(text: str):
    """把版本串解析成可比较的键；非法串返回 None（绝不静默当成 0）。

    键结构：(数字元组, 正式版标记, 预发布段元组)
    - 末尾 0 忽略（1.4 == 1.4.0）。
    - 正式版标记：1 = 正式版，0 = 预发布，同号时预发布排在前。
    - 预发布段按「数字/字母」拆开比较：rc2 < rc10，beta < rc。
    - +build 元数据按 semver 语义忽略。
    """
    raw = str(text or "").strip()
    m = _VER_RE.match(raw)
    if not m:
        return None
    nums = [int(x) for x in m.group(1).split(".")]
    while len(nums) > 1 and nums[-1] == 0:
        nums.pop()
    pre = m.group(2)
    if not pre:
        return (tuple(nums), 1, ())
    parts = tuple(
        (0, int(tok)) if tok.isdigit() else (1, tok.lower())
        for tok in re.findall(r"\d+|[A-Za-z]+", pre)
    )
    return (tuple(nums), 0, parts)


def is_newer(candidate: str, current: str) -> bool:
    """candidate 是否严格新于 current；任一边解析不了都返回 False（不提示更新）。"""
    c = parse_version(current)
    n = parse_version(candidate)
    if c is None or n is None:
        return False
    return n > c
