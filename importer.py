#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：把常见密码管理器的导出文件解析成 PWLink 的统一条目结构（ImportItem），
      为「从别家迁进来」提供可预演、可去重的导入入口。

设计初心：
  1) 迁移是能不能用起来的第一道门——新用户不可能手抄几百条。竞品全都有导入，
     我们只能导自家 JSON，等于把所有人挡在门外。
  2) 解析与写库分成两步：解析只产出纯数据，写库仍走 save_account 那条既有事务。
     解析跑错最多得到一份预览，不会污染库。
  3) 只认「登录类」条目：银行卡、身份、安全笔记在别的工具里是另一套模型，
     硬塞进账号表只会把关系图谱搅乱。
  4) 平台名缺失时用网址主机名兜底——空平台的条目在列表里等于废条目。

数据源与口径：
  - Bitwarden / Vaultwarden 未加密 JSON 导出（type=1 登录项；加密导出直接拒绝并提示）
  - Chrome / Edge / Firefox 的密码 CSV
  - 通用 CSV（表头模糊匹配，兼容中文列名）
  统一口径：平台名取 name/title，用户名取 username/login，密码取 password，
  网址取 url/uri，备注取 note/notes。

上下游调用关系：
  - app.py 的 /api/import_file/preview 与 /api/import_file/apply
  - tests/test_importer.py（不读库、不联网，纯文本进纯数据出）
"""
import csv
import io
import json
import re
from dataclasses import dataclass, field
from urllib.parse import urlparse

# 只导出登录类：Bitwarden 的 type 1 就是 login
_BITWARDEN_LOGIN = 1

# 通用 CSV 的表头同义词（小写后匹配）
_COLUMN_ALIASES = {
    "platform": ("name", "title", "site", "sitename", "platform", "平台", "名称", "网站"),
    "username": ("username", "login", "login_username", "account", "user", "email", "账号", "用户名", "邮箱"),
    "password": ("password", "pass", "密码"),
    "url": ("url", "uri", "website", "site_url", "login_uri", "网址", "链接"),
    "note": ("note", "notes", "comment", "备注", "说明"),
    "totp": ("totp", "otp", "otpauth", "otp_secret", "两步验证"),
}


@dataclass
class ImportItem:
    """一条待导入的登录项；字段名与 save_account 的入参保持一致。"""
    platform: str = ""
    username: str = ""
    password: str = ""
    url: str = ""
    note: str = ""
    category: str = ""
    totp: str = ""
    custom_fields: list = field(default_factory=list)


@dataclass
class ParseResult:
    fmt: str = "unknown"
    items: list = field(default_factory=list)
    skipped: int = 0
    warnings: list = field(default_factory=list)

    def summary(self) -> dict:
        return {
            "format": self.fmt,
            "total": len(self.items),
            "skipped": self.skipped,
            "warnings": list(self.warnings),
            "with_totp": sum(1 for i in self.items if i.totp),
            "with_password": sum(1 for i in self.items if i.password),
            "category_count": len({i.category for i in self.items if i.category}),
        }


def _clean(value) -> str:
    return str(value or "").strip()


def _host_of(url: str) -> str:
    """从网址里取主机名当平台名：www. 去掉，端口去掉。"""
    raw = _clean(url)
    if not raw:
        return ""
    if "://" not in raw:
        raw = "https://" + raw
    try:
        host = urlparse(raw).hostname or ""
    except ValueError:
        return ""
    host = host.lower()
    if host.startswith("www."):
        host = host[4:]
    return host


def _text_of(payload: bytes | str) -> str:
    """统一解码：优先 UTF-8（含 BOM），失败退回 GBK（中文 Windows 导出常见）。"""
    if isinstance(payload, str):
        return payload.lstrip("\ufeff")
    if payload.startswith(b"\xef\xbb\xbf"):
        return payload.decode("utf-8-sig", errors="replace")
    try:
        return payload.decode("utf-8")
    except UnicodeDecodeError:
        return payload.decode("gbk", errors="replace")


def detect_format(filename: str, text: str) -> str:
    """按文件名 + 内容特征判格式；判不出返回 unknown。"""
    name = (filename or "").lower()
    head = text.lstrip()[:2000]
    if head.startswith("{"):
        try:
            obj = json.loads(text)
            if isinstance(obj, dict) and isinstance(obj.get("items"), list):
                return "bitwarden"
        except (ValueError, TypeError):
            pass
    first_line = head.splitlines()[0] if head else ""
    lowered = first_line.lower().replace("\ufeff", "").strip()
    if "httprealm" in lowered or "formactionorigin" in lowered:
        return "firefox_csv"
    if lowered.startswith("name,url,username,password") or (
        "url" in lowered and "username" in lowered and "password" in lowered
    ):
        return "chrome_csv"
    if "," in first_line:
        return "generic_csv"
    if name.endswith(".json"):
        return "bitwarden"
    return "unknown"


# ---------------- Bitwarden / Vaultwarden ----------------


def parse_bitwarden(text: str) -> ParseResult:
    """解析 Bitwarden 未加密 JSON 导出。"""
    result = ParseResult(fmt="bitwarden")
    try:
        obj = json.loads(text)
    except ValueError as exc:
        raise ValueError("JSON 解析失败，文件可能已损坏") from exc
    if not isinstance(obj, dict):
        raise ValueError("不是 Bitwarden 导出格式")
    if obj.get("encrypted"):
        raise ValueError("这是 Bitwarden 的加密导出，请改导「未加密 JSON」再试")

    folders = {}
    for folder in obj.get("folders") or []:
        if isinstance(folder, dict) and folder.get("id"):
            folders[str(folder["id"])] = _clean(folder.get("name"))

    items = obj.get("items")
    if not isinstance(items, list):
        raise ValueError("导出文件里没有 items 列表")

    for raw in items:
        if not isinstance(raw, dict):
            result.skipped += 1
            continue
        if raw.get("type") != _BITWARDEN_LOGIN:
            result.skipped += 1
            continue
        login = raw.get("login") or {}
        platform = _clean(raw.get("name"))
        username = _clean(login.get("username"))
        password = _clean(login.get("password"))
        uris = login.get("uris") or []
        url = ""
        for entry in uris:
            if isinstance(entry, dict) and _clean(entry.get("uri")):
                url = _clean(entry.get("uri"))
                break
        if not platform:
            platform = _host_of(url)
        if not platform and not username:
            result.skipped += 1
            continue
        totp = _clean(login.get("totp"))
        item = ImportItem(
            platform=platform or username,
            username=username,
            password=password,
            url=url,
            note=_clean(raw.get("notes")),
            category=folders.get(str(raw.get("folderId")), ""),
            totp=totp,
        )
        # Bitwarden 的自定义字段一并带过来（文本与隐藏类）
        for fld in raw.get("fields") or []:
            if not isinstance(fld, dict):
                continue
            label = _clean(fld.get("name"))
            value = _clean(fld.get("value"))
            if label and value:
                item.custom_fields.append({
                    "label": label,
                    "value": value,
                    "secret": fld.get("type") == 1,
                })
        result.items.append(item)
    return result


# ---------------- CSV 系列 ----------------


def _map_columns(header: list) -> dict:
    """把表头映射成统一字段名；认不出的列忽略。"""
    mapping = {}
    lowered = [(_clean(col).lower().replace("\ufeff", "")) for col in header]
    for target, aliases in _COLUMN_ALIASES.items():
        for idx, col in enumerate(lowered):
            if col in aliases:
                mapping[target] = idx
                break
    return mapping


def parse_csv(text: str, fmt: str = "generic_csv") -> ParseResult:
    """解析 Chrome / Edge / Firefox / 通用 CSV。"""
    result = ParseResult(fmt=fmt)
    try:
        reader = csv.reader(io.StringIO(text))
        rows = list(reader)
    except csv.Error as exc:
        raise ValueError("CSV 解析失败：%s" % exc) from exc
    if not rows:
        return result
    header = rows[0]
    mapping = _map_columns(header)
    if "password" not in mapping:
        raise ValueError("没有找到密码列，无法导入（表头：%s）" % ", ".join(header[:8]))

    for row in rows[1:]:
        if not row or not any(_clean(c) for c in row):
            continue

        def pick(name: str) -> str:
            idx = mapping.get(name)
            if idx is None or idx >= len(row):
                return ""
            return _clean(row[idx])

        platform = pick("platform")
        username = pick("username")
        password = pick("password")
        url = pick("url")
        if not platform:
            platform = _host_of(url)
        if not platform and not username:
            result.skipped += 1
            continue
        result.items.append(ImportItem(
            platform=platform or username,
            username=username,
            password=password,
            url=url,
            note=pick("note"),
            totp=pick("totp"),
        ))
    return result


# ---------------- 统一入口 ----------------


def parse_export(filename: str, payload: bytes | str) -> ParseResult:
    """按内容判格式并解析；无法识别时抛 ValueError，让上层给出人话提示。"""
    text = _text_of(payload)
    if not text.strip():
        raise ValueError("文件是空的")
    fmt = detect_format(filename, text)
    if fmt == "bitwarden":
        result = parse_bitwarden(text)
    elif fmt in ("chrome_csv", "firefox_csv", "generic_csv"):
        result = parse_csv(text, fmt)
    else:
        raise ValueError("认不出这是什么格式，目前支持 Bitwarden JSON、Chrome/Edge/Firefox CSV 和通用 CSV")
    if not result.items:
        raise ValueError("没有可导入的登录条目（可能全是银行卡/安全笔记之类的其他类型）")
    return result


# ---------------- 去重键 ----------------


_EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
_PHONE_RE = re.compile(r"^1[3-9]\d{9}$")


def dedupe_key(item: ImportItem) -> tuple:
    """库内查重用的键：平台 + 用户名（都小写）；平台缺失时退到网址主机。"""
    platform = (item.platform or _host_of(item.url) or "").strip().lower()
    return platform, (item.username or "").strip().lower()


def guess_identity(username: str):
    """把用户名认成身份节点：只认合法邮箱与 11 位手机号，其余一律不建。

    宁可不认，也不要让图谱被一串随机账号名灌满——身份节点的价值在于「真实可换绑」。
    """
    value = _clean(username)
    if not value:
        return None
    if _EMAIL_RE.match(value):
        return "email", value
    if _PHONE_RE.match(value):
        return "phone", value
    return None
