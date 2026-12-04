#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 本地 HTTP 服务主入口，负责静态页面托管、会话密钥与自动锁屏管理、
      多标签页/优雅退出守护、认证与防爆破、以及全量密码本、分类编排与关系图谱 API 路由。
设计初心：保持“双击启动即用、单文件夹便携、只监听 127.0.0.1”的零依赖体验，
          同时在服务层引入 Host/Origin/CSRF 防护、空闲自动清钥与规范模块化架构；
          出网只有两处且都由你手动触发：主动点“检查更新”查一次 GitHub Releases 版本号；
          主动点“密码泄露检测”把密码的 SHA-1 前 5 位发给 HIBP（见 breach_check.py）。
数据源与口径：通过 PWGRAPH_DB_PATH（默认 data/vault.db）接入 VaultRepository；
              密钥仅在解锁后驻留进程内存 STATE["key"]，锁定或超时后立即置空。
上下游调用关系：由 启动.bat 或命令行 pythonw app.py 拉起；下游调用 security.py、
                vault_db.py 与 breach_check.py；服务 static/index.html 与 static/app.js；
                支持本机脚本直连 /api/quick_add。
                版本号与版本比较来自 version.py（桌面端与安卓端同口径）。
"""
import base64
import datetime
import hashlib
import hmac
import json
import os
import secrets
import socket
import sqlite3
import sys
import threading
import time
import urllib.error
import urllib.request
import webbrowser
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, urlparse

from security import (
    SCRYPT_N,
    SCRYPT_N_STRONG,
    AuthRateLimiter,
    check_request_origin_and_csrf,
    collect_env_factors,
    current_boot_id,
    decrypt,
    derive,
    derive_bound,
    encrypt,
    env_fingerprint,
    env_kdf_secret,
    evaluate_password,
    generate_password,
    generate_totp,
    is_valid_host,
    make_hint,
    normalize_password,
    parse_kdf_n,
    parse_positions,
    parse_totp_secret,
    password_candidates,
)
from vault_db import VaultRepository, CorruptedVaultRows
from version import APP_VERSION, is_newer
import breach_check
import importer
import keyfile_crypto as kf

# 打包成单文件 exe 时：静态资源在临时解包目录（_MEIPASS），数据库必须放在 exe 旁边，
# 否则每次启动都会落到新的临时目录，用户的数据就丢了。
if getattr(sys, "frozen", False):
    ROOT = os.path.dirname(os.path.abspath(sys.executable))
    BUNDLE = getattr(sys, "_MEIPASS", ROOT)
else:
    ROOT = os.path.dirname(os.path.abspath(__file__))
    BUNDLE = ROOT
DB_PATH = os.environ.get("PWGRAPH_DB_PATH") or os.path.join(ROOT, "data", "vault.db")
STATIC = os.path.join(BUNDLE, "static")
PORT = int(os.environ.get("PWGRAPH_PORT") or "8931")
PORT_FILE = os.path.join(os.path.dirname(os.path.abspath(DB_PATH)), ".port")
# 同一库目录只允许一个实例：用系统级文件锁，进程退出自动释放，不会留死锁
LOCK_FILE = os.path.join(os.path.dirname(os.path.abspath(DB_PATH)), ".instance.lock")
SYNC_CONFIG_FILE = os.path.join(os.path.dirname(os.path.abspath(DB_PATH)), ".sync_config.json")
SYNC_HISTORY_DIR = os.path.join(os.path.dirname(os.path.abspath(DB_PATH)), ".sync_history")
_SYNC_FILENAME = "pwgraph-sync.db"
_SYNC_HISTORY_MAX = 5
_INSTANCE_LOCK_HANDLE = None


def _db_id(path: str | None = None) -> str:
    """当前库路径的稳定短标识，避免不同库实例互相误认唤醒。"""
    norm = os.path.normcase(os.path.abspath(path or DB_PATH))
    return hashlib.sha256(norm.encode("utf-8")).hexdigest()[:16]

_LOCK = threading.Lock()
STATE = {"key": None, "unlocked_at": 0.0, "last_active": 0.0, "unlock_mode": ""}
PENDING = []
_PENDING_SEQ = 0
CLIENTS = {}  # client_id -> last_seen timestamp
_HANDLERS = []
SHUTDOWN_AT = {"t": 0.0}
CSRF_TOKEN = secrets.token_urlsafe(32)
RATE_LIMITER = AuthRateLimiter()
REPO = VaultRepository(DB_PATH)
# 泄露检测：一次只跑一个任务，进度与结果全在内存（不落库、不落盘）；
# 锁库/切库/退出统一由 _clear_key_state() 调 cancel_and_clear() 清干净。
BREACH = breach_check.BreachScanSession()
SERVER_PORT = PORT
# 局域网同步服务：一个进程一个，状态全在它身上；页面只轮询、不存状态
_SYNC_SERVER = {"srv": None}

# 浏览器会话 Cookie：解锁成功后下发，只存在浏览器里。
# 本机其它程序（包括 Agent 脚本）拿不到这个 Cookie，因此即使服务处于解锁态也调不动敏感接口。
SESSION_COOKIE = "pwsess"
SESSION = {"token": None}
# 本机环境指纹缓存：采集要走 WMI（约 0.5 秒），整个进程只算一次
ENV = {"hash": None, "factors": {}}


_ENV_LOCK = threading.Lock()


def _env_hash() -> str:
    """当前机器的环境指纹；采集失败时返回空串（降级为不绑定环境）。

    双检锁：并发请求同时进来时只采集一次，否则每个并发请求都会拉一遍 WMI。
    """
    if ENV["hash"] is None:
        with _ENV_LOCK:
            if ENV["hash"] is None:
                try:
                    factors = collect_env_factors()
                    ENV["factors"] = factors
                    ENV["hash"] = env_fingerprint(factors)
                except Exception:
                    ENV["factors"] = {}
                    ENV["hash"] = ""
    return ENV["hash"]


def _env_secret() -> str:
    """仅驻留内存的 KDF 绑定材料（与写入库的 qenv 密码学隔离，拿到 vault.db 无法离线反推）。"""
    env_hash = _env_hash()
    if not env_hash:
        return ""
    factors = ENV.get("factors") or {}
    if factors:
        return env_kdf_secret(factors)
    return hashlib.sha256(b"pwgraph-env-kdf-v3\x00" + env_hash.encode("utf-8")).hexdigest()


def _unlock_candidates(raw: str) -> list[str]:
    """兼顾 NFC 规范化、旧库原始 NFD 口令与首尾空格兼容，去重保序。"""
    text = raw or ""
    out = []
    for base in (text, text.strip()):
        for cand in password_candidates(base):
            if cand not in out:
                out.append(cand)
    return out


def _apply_quick_wrap_meta(
    meta_updates: dict[str, str],
    delete_keys: list[str],
    quick: str,
    master_key: bytes,
    env_now: str,
    env_secret: str,
) -> bool:
    """生成绑定本机硬件的简易密码包裹体；采集不到硬件特征时禁用简易密码并清除旧包裹体，绝不退化成可离线爆破的纯口令 wrap。"""
    if env_now and env_secret:
        qsalt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        master_b64 = base64.b64encode(master_key).decode("ascii")
        qkey = derive_bound(quick, qsalt, env_secret)
        meta_updates["qsalt"] = qsalt
        meta_updates["wrap"] = encrypt(qkey, master_b64)
        meta_updates["qver"] = "3"
        meta_updates["qenv"] = env_now
        return True
    delete_keys.extend(["qsalt", "wrap", "qver", "qenv"])
    return False


def _parse_purge_body(raw) -> dict | None:
    """解析「用户确认删掉的坏行」清单。

    形状不对就当没传：宁可停下来让用户重选，也不能自己猜着删库里的东西。
    """
    if not isinstance(raw, dict):
        return None
    out = {}
    for key in ("attachments", "trash"):
        items = raw.get(key)
        if not isinstance(items, (list, tuple)):
            continue
        ids = [int(x) for x in items if isinstance(x, int) and not isinstance(x, bool)]
        if ids:
            out[key] = ids
    return out or None


def _rekey_everything(
    old_key: bytes,
    new_key: bytes,
    meta_updates: dict,
    *,
    delete_fwrap: bool = False,
    delete_meta_keys: tuple = (),
    purge_corrupted: dict | None = None,
) -> tuple[int, bool]:
    """换主钥匙的唯一入口：库内重加密 + 库外配对材料重封。

    配对密钥与双基线是库外的独立文件，用主钥匙单独包着。只换库不换它们，
    下次同步会在握手时报「本机配对密钥解不开」——用户手里有主密码也只得重扫。
    以前每条换钥匙的路径各写各的，删救援密钥这一条就漏了；收成一个函数，
    以后新增换钥路径也不会再漏。返回 (重加密条数, 配对外壳是否一并迁移成功)。
    """
    changed = REPO.reencrypt_all(
        old_key, new_key, meta_updates,
        delete_fwrap=delete_fwrap,
        delete_meta_keys=tuple(delete_meta_keys),
        purge_corrupted=purge_corrupted,
    )
    store = None
    try:
        store = _sync_server()._store
        store.rekey(old_key, new_key)
        return changed, True
    except Exception:
        # 库已经换成新钥匙，配对外壳却没跟上：它已经再也解不开了。
        # 与其留一份读不出的文件让人猜，不如清掉，让下次同步衰衰地要求重配对。
        if store is not None:
            try:
                store.clear_pair_key()
            except Exception:
                pass
        return changed, False


def _open_vault_for_unlock(key: bytes) -> str | None:
    """挂载或升级加密库；若老库迁移失败，明确告知用户原库完好未变。"""
    was_legacy = False
    try:
        was_legacy = not REPO.is_encrypted_container()
    except Exception:
        was_legacy = False
    try:
        REPO.open_vault(key)
        return None
    except Exception as exc:
        if was_legacy:
            return f"密码库加密格式升级未完成，你的原密码库完好未变：{exc}"
        return "密码库密文校验失败，文件可能已损坏"


def _stamp_boot():
    """记下本次解锁时的开机标识，供“每次开机需主密码”判断。"""
    boot = current_boot_id()
    if not boot:
        return
    try:
        with REPO.connect() as con:
            if REPO.get_meta(con, "last_boot") != boot:
                REPO.set_meta(con, "last_boot", boot)
    except Exception:
        pass
# 以下路径不要求会话 Cookie：页面本体、健康探测、解锁链路、Agent 速记直连
SESSION_EXEMPT_PATHS = {
    "/", "/index.html",
    "/api/ping", "/api/status",
    "/api/init", "/api/unlock", "/api/unlock_file", "/api/quick",
    "/api/change_master", "/api/reset_by_keyfile",
    "/api/quick_add", "/api/quick_add_batch",
    "/api/client_heartbeat", "/api/client_leave",
    "/api/clipboard_clear",
    "/api/update_check",  # 纯出网查版本号，不带任何库内数据
}

# 这些 POST 是“解锁尝试”或清理操作，不算用户操作：不能被用来无限续命解锁态。
# 解锁/二次验证成功时由对应逻辑自己调 touch_activity()。
_ACTIVITY_EXEMPT_POST = {
    "/api/init", "/api/unlock", "/api/unlock_file", "/api/quick",
    "/api/reset_by_keyfile", "/api/change_master", "/api/quick_add", "/api/quick_add_batch",
    "/api/export", "/api/clipboard_clear",
    # 这三个都靠验主密码才动手：验失败不能顺手续命解锁态，否则敲错密码也能无限保活。
    # 验成功时各自会调 touch_activity()。
    "/api/kf_create", "/api/kf_delete", "/api/keyfile_disable",
}


def _as_str(value) -> str:
    """把 JSON 标量安全转成去空格的字符串；容器与布尔一律当空，避免下游类型崩溃。"""
    if value is None or isinstance(value, bool):
        return ""
    if isinstance(value, str):
        return value.strip()
    if isinstance(value, (int, float)):
        return str(value).strip()
    return ""


def _as_raw_str(value) -> str:
    """同 _as_str，但保留首尾空格（密码可能有空格）。"""
    if value is None or isinstance(value, bool):
        return ""
    if isinstance(value, str):
        return value
    if isinstance(value, (int, float)):
        return str(value)
    return ""


# ---------- 检查更新（只读 GitHub Releases，不发任何库内数据） ----------
UPDATE_CHECK_URL = "https://api.github.com/repos/svswlove/pwlink/releases/latest"
UPDATE_CHECK_TIMEOUT = 5
UPDATE_CHECK_CACHE_SECONDS = 60
_RELEASE_URL_PREFIX = "https://github.com/svswlove/pwlink/"
_UPDATE_CACHE: dict = {"at": 0.0, "payload": None}
_UPDATE_CACHE_LOCK = threading.Lock()


def _update_check_error(reason: str) -> dict:
    """统一的失败结构：前端只认 error 字段，不必处理状态码分支。"""
    return {
        "current": APP_VERSION,
        "latest": "",
        "latest_tag": "",
        "has_update": False,
        "url": "",
        "error": f"检查失败：{reason}",
    }


def parse_release_payload(obj) -> dict:
    """把 GitHub Releases API 的响应体解析成前端要的字段（纯函数，不联网、不抛异常）。"""
    if not isinstance(obj, dict):
        return _update_check_error("响应格式异常")
    tag = _as_str(obj.get("tag_name"))
    if not tag:
        return _update_check_error("发布信息缺少版本号")
    latest = tag[1:] if tag[:1] in ("v", "V") else tag
    url = _as_str(obj.get("html_url"))
    # 链接只认本仓库 Releases，防上游返回异常链接被前端直接渲染成可点地址
    if not url.startswith(_RELEASE_URL_PREFIX):
        url = ""
    return {
        "current": APP_VERSION,
        "latest": latest,
        "latest_tag": tag,
        "has_update": is_newer(latest, APP_VERSION),
        "url": url,
        "error": "",
    }


def fetch_latest_release(use_cache: bool = True) -> dict:
    """查询最新发布版本；断网/超时/HTTP 错/JSON 坏一律折成 error 字段，绝不抛给上层。

    带 60 秒缓存：检查更新是手动按钮，但连点或刷新页面会重复打 GitHub，
    未认证 IP 每小时只有 60 次额度，顺手挡一下。
    """
    now = time.time()
    if use_cache:
        with _UPDATE_CACHE_LOCK:
            if _UPDATE_CACHE["payload"] and now - _UPDATE_CACHE["at"] < UPDATE_CHECK_CACHE_SECONDS:
                return dict(_UPDATE_CACHE["payload"])
    payload = _fetch_latest_release_uncached()
    if not payload.get("error"):
        with _UPDATE_CACHE_LOCK:
            _UPDATE_CACHE["at"] = now
            _UPDATE_CACHE["payload"] = dict(payload)
    return payload


def _fetch_latest_release_uncached() -> dict:
    req = urllib.request.Request(
        UPDATE_CHECK_URL,
        headers={
            "User-Agent": f"PWLink/{APP_VERSION}",
            "Accept": "application/vnd.github+json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=UPDATE_CHECK_TIMEOUT) as resp:
            raw = resp.read()
    except urllib.error.HTTPError as exc:
        return _update_check_error(f"GitHub 返回 HTTP {exc.code}")
    except urllib.error.URLError:
        return _update_check_error("网络不可用或超时")
    except (TimeoutError, OSError):
        return _update_check_error("网络不可用或超时")
    except Exception:
        return _update_check_error("网络请求异常")
    try:
        obj = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return _update_check_error("返回内容不是合法 JSON")
    return parse_release_payload(obj)


def _keyfile_unwrap(keyfile_bytes: bytes) -> bytes | None:
    """用密钥文件解出它包裹的那把主钥匙；格式不对或与当前库对不上都返回 None。

    密钥文件包的就是它生成时那一代钥匙。改过主密码后它自然变成「只对旧备份有效」，
    库不会删它、也不会记历史；界面上用世代号与时间把这件事写明白。
    """
    with REPO.connect() as con:
        fwrap = REPO.get_meta(con, "fwrap")
        check = REPO.get_meta(con, "check")
    if not fwrap or not check:
        return None
    try:
        mk = base64.b64decode(decrypt(keyfile_bytes, fwrap))
        if decrypt(mk, check) != "vault-ok":
            return None
        return mk
    except Exception:
        return None


def _keyfile_master_key(raw: str) -> tuple[bytes, bytes] | None:
    """用密钥文件内容解出主钥匙；格式不对或与当前库对不上都返回 None。

    密钥文件是 32 字节随机数，容器头里的 fwrap 用它加密第一把主钥匙；
    密钥文件包的是它生成时那一代主钥匙。改过密码后它自然变成「只对旧备份有效」，
    库不删它、也不记历史；返回 (文件字节, 主钥匙)。
    """
    try:
        k = base64.b64decode((raw or "").strip())
        if len(k) != 32:
            return None
    except Exception:
        return None
    mk = _keyfile_unwrap(k)
    if mk is None:
        return None
    return k, mk


def _kf_v2_master_key(priv_raw: bytes) -> tuple[bytes | None, str]:
    """用 v2 私钥解出主钥匙，返回 (主钥匙, 失败码)。

    先算出 derived_pub 在 kf_entries 里精确匹配，不做盲试；
    这样能把「这份密钥没登记在本库」和「登记了但密封盒坏了」分开报。
    """
    with REPO.connect() as con:
        entries_raw = REPO.get_meta(con, "kf_entries")
        salt = REPO.get_meta(con, "salt") or ""
        check = REPO.get_meta(con, "check") or ""
    entry = kf.find_kf_entry(entries_raw, priv_raw)
    if entry is None:
        return None, "not_registered"
    try:
        box = base64.b64decode(entry["wrap"])
        return kf.unseal_master_key(box, priv_raw, salt, check), ""
    except kf.KeyfileError as exc:
        return None, exc.code
    except Exception:
        return None, "seal_mismatch"


def _kf_error_text(code: str, version: str) -> str:
    """把内部失败码翻成人话，分清楚「不是这把」与「文件坏了」。"""
    if code == "not_registered":
        return "该密钥未登记在当前库中（可能已被移除，或属于其他密码库）"
    if code == "low_order_point":
        return "密钥文件内容已损坏"
    if code == "bad_box":
        return "这把密钥的密封数据在库里已损坏，请用主密码解锁后重新登记一把"
    if code == "seal_mismatch":
        if version == "v1":
            return "密钥不对或文件已作废"
        return "这把密钥打不开当前库（库已换过主密码，或该文件已作废）"
    return "密钥文件格式不对"

# 暂存区上限：外部接口未认证就能写，必须有硬上限防止无限堆积
PENDING_LIMIT = 100
# 单次批量写入上限（与暂存上限一致，避免一次请求就填满）
PENDING_BATCH_MAX = 100


def _clean_pending_fields(raw) -> dict:
    """把一条外部账号数据清洗成暂存字段（不含 platform 校验与 created_at）。

    外部来源不可信：字段可能是数字、字典、超长文本，一律归一化并封顶。
    """
    if not isinstance(raw, dict):
        return {
            "username": "", "password": "", "url": "", "phone": "",
            "email": "", "note": "", "category": "",
        }
    return {
        "username": _as_str(raw.get("username"))[:500],
        "password": _as_raw_str(raw.get("password"))[:2000],
        "url": _as_str(raw.get("url"))[:1000],
        "phone": _as_str(raw.get("phone"))[:100],
        "email": _as_str(raw.get("email"))[:300],
        "note": _as_str(raw.get("note"))[:2000],
        "category": _as_str(raw.get("category"))[:100],
    }


def _pending_platform(raw) -> str:
    """取一条外部数据的平台名；空或超长返回空串（调用方当无效处理）。"""
    if not isinstance(raw, dict):
        return ""
    platform = _as_str(raw.get("platform"))
    if not platform or len(platform) > 200:
        return ""
    return platform


def _set_unlocked_state_locked(key: bytes, mode: str = "master") -> str:
    """在已持有 _LOCK 的前提下原子写入解锁密钥与会话令牌。

    mode 记下「这次是怎么进来的」，界面靠它决定要不要提醒重设主密码：
    用救援密钥进来的人，通常就是已经忘了主密码的人。
    """
    now = time.time()
    token = secrets.token_urlsafe(32)
    STATE["key"] = key
    STATE["unlocked_at"] = now
    STATE["last_active"] = now
    STATE["unlock_mode"] = mode
    SESSION["token"] = token
    return token


def _set_unlocked_state(key: bytes, mode: str = "master") -> str:
    """原子更新解锁密钥与浏览器会话令牌，避免解锁与签发令牌之间出现并发窗口。"""
    with _LOCK:
        return _set_unlocked_state_locked(key, mode)


def _session_cookie_header(token: str | None) -> str:
    if token:
        return f"{SESSION_COOKIE}={token}; Path=/; HttpOnly; SameSite=Strict"
    return f"{SESSION_COOKIE}=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"

DEFAULT_AUTO_LOCK_MINUTES = 15
# 空闲计时单位（秒/分钟）。仅测试用环境变量缩短，生产固定 60。
_IDLE_UNIT = float(os.environ.get("PWGRAPH_IDLE_SECONDS_PER_MIN", "60") or "60")
# 只有“用户主动查看数据”的 GET 才续命解锁态。
# 用白名单而不是黑名单：否则任何未知路径（包 404）都能拿来无限续命。
_ACTIVITY_GET = {
    "/api/graph", "/api/reveal", "/api/totp", "/api/totp_all",
    "/api/custom_fields", "/api/recovery_codes", "/api/history", "/api/backup_db",
    "/api/pending_list", "/api/sync/status",
}
# 这些 GET 不代表"人在操作"：探活、状态轮询、页面壳体、静态资源
# （供人工查阅用；代码里已改走白名单 _ACTIVITY_GET，不再依赖黑名单）

_CLIP_LOCK = threading.Lock()
_CLIPBOARD = {"sha256": "", "clear_at": 0.0}
_WIN32_CLIP_READY = False


def _get_win32_clip_libs():
    """初始化带 64 位显式指针签名的 Win32 剪贴板 API，避免 HGLOBAL 句柄截断崩溃。"""
    import ctypes
    from ctypes import wintypes

    global _WIN32_CLIP_READY
    kernel32 = ctypes.windll.kernel32
    user32 = ctypes.windll.user32
    if not _WIN32_CLIP_READY:
        kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
        kernel32.GlobalAlloc.restype = ctypes.c_void_p
        kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
        kernel32.GlobalLock.restype = ctypes.c_void_p
        kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
        kernel32.GlobalUnlock.restype = wintypes.BOOL
        kernel32.GlobalFree.argtypes = [ctypes.c_void_p]
        kernel32.GlobalFree.restype = ctypes.c_void_p
        user32.OpenClipboard.argtypes = [wintypes.HWND]
        user32.OpenClipboard.restype = wintypes.BOOL
        user32.EmptyClipboard.argtypes = []
        user32.EmptyClipboard.restype = wintypes.BOOL
        user32.CloseClipboard.argtypes = []
        user32.CloseClipboard.restype = wintypes.BOOL
        user32.SetClipboardData.argtypes = [wintypes.UINT, ctypes.c_void_p]
        user32.SetClipboardData.restype = ctypes.c_void_p
        user32.GetClipboardData.argtypes = [wintypes.UINT]
        user32.GetClipboardData.restype = ctypes.c_void_p
        user32.IsClipboardFormatAvailable.argtypes = [wintypes.UINT]
        user32.IsClipboardFormatAvailable.restype = wintypes.BOOL
        user32.RegisterClipboardFormatW.argtypes = [wintypes.LPCWSTR]
        user32.RegisterClipboardFormatW.restype = wintypes.UINT
        _WIN32_CLIP_READY = True
    return ctypes, kernel32, user32


def _open_clipboard_retry(user32, retries: int = 5, delay: float = 0.02) -> bool:
    for i in range(retries):
        if user32.OpenClipboard(None):
            return True
        if i < retries - 1:
            time.sleep(delay)
    return False


def _alloc_and_set_clip_bytes(ctypes, kernel32, user32, fmt: int, data: bytes) -> bool:
    h = kernel32.GlobalAlloc(0x0002, len(data))  # GMEM_MOVEABLE
    if not h:
        return False
    ptr = kernel32.GlobalLock(h)
    if not ptr:
        kernel32.GlobalFree(h)
        return False
    try:
        ctypes.memmove(ptr, data, len(data))
    finally:
        kernel32.GlobalUnlock(h)
    if not user32.SetClipboardData(fmt, h):
        kernel32.GlobalFree(h)
        return False
    return True


def _win32_set_clipboard(text: str, exclude_history: bool = True) -> bool:
    """用 Win32 原生剪贴板写入文本；敏感内容附带系统标记，禁止进入 Win+V 历史、剪贴板监听与云同步。"""
    if os.name != "nt":
        return False
    try:
        ctypes, kernel32, user32 = _get_win32_clip_libs()
        if not _open_clipboard_retry(user32):
            return False
        try:
            if not user32.EmptyClipboard():
                return False
            if not text:
                return True
            raw_utf16 = (text + "\x00").encode("utf-16-le")
            if not _alloc_and_set_clip_bytes(ctypes, kernel32, user32, 13, raw_utf16):  # CF_UNICODETEXT
                return False
            if exclude_history:
                zero_dword = b"\x00\x00\x00\x00"
                for fmt_name in (
                    "ExcludeClipboardContentFromMonitorProcessing",
                    "CanIncludeInClipboardHistory",
                    "CanUploadToCloudClipboard",
                ):
                    fmt_id = user32.RegisterClipboardFormatW(fmt_name)
                    if fmt_id:
                        _alloc_and_set_clip_bytes(ctypes, kernel32, user32, fmt_id, zero_dword)
            return True
        finally:
            user32.CloseClipboard()
    except Exception:
        return False


def _win32_get_clipboard_text() -> str | None:
    """只读获取当前系统剪贴板中的 Unicode 文本，供按哈希比对清理（避免误清用户新复制的内容）。"""
    if os.name != "nt":
        return None
    try:
        ctypes, kernel32, user32 = _get_win32_clip_libs()
        if not user32.IsClipboardFormatAvailable(13):
            return ""
        if not _open_clipboard_retry(user32):
            return None
        try:
            h = user32.GetClipboardData(13)
            if not h:
                return ""
            ptr = kernel32.GlobalLock(h)
            if not ptr:
                return None
            try:
                return ctypes.wstring_at(ptr)
            finally:
                kernel32.GlobalUnlock(h)
        finally:
            user32.CloseClipboard()
    except Exception:
        return None


def _clear_sensitive_clipboard() -> bool:
    """仅当系统剪贴板仍停留在由本程序写入的敏感文本时才清空，绝不误删用户后来复制的新内容。"""
    with _CLIP_LOCK:
        expected = _CLIPBOARD["sha256"]
        if not expected:
            _CLIPBOARD["clear_at"] = 0.0
            return False
        _CLIPBOARD["sha256"] = ""
        _CLIPBOARD["clear_at"] = 0.0
    cur_text = _win32_get_clipboard_text()
    if cur_text is None or not cur_text:
        return False
    cur_hash = hashlib.sha256(cur_text.encode("utf-8")).hexdigest()
    if not hmac.compare_digest(cur_hash, expected):
        return False
    return _win32_set_clipboard("", exclude_history=True)


def _maybe_clear_clipboard(now: float) -> bool:
    with _CLIP_LOCK:
        clear_at = _CLIPBOARD["clear_at"]
        has_hash = bool(_CLIPBOARD["sha256"])
    if has_hash and clear_at > 0 and now >= clear_at:
        return _clear_sensitive_clipboard()
    return False


def _verify_master_password(raw_pw: str) -> tuple[bool, int, dict]:
    """只认主密码的二次验密（不接受简易 PIN）。

    删除救援密钥必须走这一条：手机或电脑的 4~6 位 PIN 被人瞄一眼就知道，
    若能拿 PIN 删掉最后一把救援密钥，等于把用户的最后找回手段交给小偷。
    """
    wait = RATE_LIMITER.check()
    if wait > 0:
        return False, 429, {"error": f"尝试次数过多，请 {wait} 秒后再试", "code": "rate_limited"}
    if not (raw_pw or "").strip():
        return False, 401, {"error": "请输入主密码以确认操作", "code": "master_required"}
    with REPO.connect() as con:
        salt = REPO.get_meta(con, "salt")
        kdf_n = parse_kdf_n(REPO.get_meta(con, "kdf_n"))
        check = REPO.get_meta(con, "check")
    if not salt or not check:
        return False, 400, {"error": "尚未初始化"}
    for cand_pw in _unlock_candidates(raw_pw):
        try:
            if decrypt(derive(cand_pw, salt, n=kdf_n), check) == "vault-ok":
                RATE_LIMITER.record_success()
                return True, 200, {}
        except Exception:
            continue
    cooldown = RATE_LIMITER.record_failure()
    msg = f"主密码不对，请 {cooldown} 秒后再试" if cooldown else "主密码不对"
    return False, 401, {"error": msg, "code": "bad_master"}


def _verify_stepup_password(raw_pw: str, current_key: bytes) -> tuple[bool, int, dict]:
    """高危操作二次验密（支持本机有效 PIN 码或主密码，共用防爆破限流）。"""
    wait = RATE_LIMITER.check()
    if wait > 0:
        return False, 429, {"error": f"尝试次数过多，请 {wait} 秒后再试", "code": "rate_limited"}
    if not (raw_pw or "").strip():
        return False, 401, {"error": "请输入 PIN 码（简易密码）或主密码以确认操作", "code": "stepup_required"}

    with REPO.connect() as con:
        salt = REPO.get_meta(con, "salt")
        kdf_n = parse_kdf_n(REPO.get_meta(con, "kdf_n"))
        qsalt = REPO.get_meta(con, "qsalt")
        wrap = REPO.get_meta(con, "wrap")
        qver = (REPO.get_meta(con, "qver") or "").strip()

    cands = _unlock_candidates(raw_pw)
    env_now = _env_hash()
    env_secret = _env_secret()

    if qsalt and wrap and qver in ("2", "3"):
        bind_material = env_secret if qver == "3" else env_now
        if bind_material:
            for cand_pw in cands:
                try:
                    cand_key = base64.b64decode(decrypt(derive_bound(cand_pw, qsalt, bind_material), wrap))
                    if len(cand_key) == 32 and hmac.compare_digest(cand_key, current_key):
                        RATE_LIMITER.record_success()
                        return True, 200, {}
                except Exception:
                    continue

    if salt:
        for cand_pw in cands:
            try:
                k_cand = derive(cand_pw, salt, n=kdf_n)
                if hmac.compare_digest(k_cand, current_key):
                    RATE_LIMITER.record_success()
                    return True, 200, {}
            except Exception:
                continue

    cooldown = RATE_LIMITER.record_failure()
    msg = f"PIN 码或主密码不对，请 {cooldown} 秒后再试" if cooldown else "PIN 码或主密码不对"
    return False, 401, {"error": msg, "code": "stepup_failed"}


def touch_activity(refresh_idle: bool = True):
    """刷新最近活动时间并取消待执行的空闲退出。

    refresh_idle=False 用于窗口心跳：它只证明窗口还开着，不证明人在操作，
    因此不能续命解锁态，否则自动锁屏永远不会触发。
    """
    with _LOCK:
        SHUTDOWN_AT["t"] = 0.0
        if refresh_idle and STATE["key"] is not None:
            STATE["last_active"] = time.time()


def cancel_shutdown():
    SHUTDOWN_AT["t"] = 0.0


def _clear_key_state():
    STATE["key"] = None
    STATE["unlocked_at"] = 0.0
    STATE["last_active"] = 0.0
    # 解锁方式跟着一起清：下次进来重新记，别让上一轮的「用密钥解锁」提示串到下一轮
    STATE["unlock_mode"] = ""
    SESSION["token"] = None
    REPO.close_vault()
    _clear_sensitive_clipboard()
    # 锁库即作废可能还在跑的泄露扫描：不让任何后台线程拿着旧密码继续发包，
    # 也不让旧结果留到下一次解锁（切库时更不允许串到新会话）。
    BREACH.cancel_and_clear()


def _collect_breach_targets() -> dict:
    """读当前账号密码，按明文聚合成 {密码: [账号 id]}。

    只在已解锁时调用；单条解密失败直接跳过，不让一个坏条目拖垮整轮检测。
    返回的明文只在内存里活一轮，交给 BREACH.start() 后马上被拆成 5 位前缀 + 35 位后缀，
    不会进入任何响应体。
    """
    key = STATE["key"]
    if key is None:
        return {}
    pairs = []
    with REPO.connect() as con:
        rows = con.execute(
            "SELECT id, password_enc FROM accounts "
            "WHERE password_enc IS NOT NULL AND password_enc != ''"
        ).fetchall()
    for row in rows:
        try:
            plain = decrypt(key, row["password_enc"])
        except Exception:
            continue
        if plain:
            pairs.append((row["id"], plain))
    return breach_check.group_passwords(pairs)


def _import_existing_keys() -> set:
    """现有账号的去重键集合（平台 + 用户名，均小写），用于导入时跳过重复。"""
    keys = set()
    with REPO.connect() as con:
        rows = con.execute("SELECT platform, username FROM accounts").fetchall()
    for row in rows:
        keys.add(((row["platform"] or "").strip().lower(), (row["username"] or "").strip().lower()))
    return keys


def _identity_index() -> dict:
    """现有身份索引：(kind, value) -> id。"""
    with REPO.connect() as con:
        rows = con.execute("SELECT id, kind, value FROM identities").fetchall()
    return {(row["kind"], row["value"]): row["id"] for row in rows}


def _apply_import_items(key: bytes, items: list) -> dict:
    """把解析好的条目写进库：重复的跳过，邮箱/手机认成身份节点并联上账号。

    写库仍走 save_account 那条既有事务（密码历史、TOTP、自定义字段一次到位），
    不给导入另开一条写入路径——两条路径早晚会走歪。
    """
    existing = _import_existing_keys()
    identities = _identity_index()
    added = skipped = added_identities = 0
    for item in items:
        dedupe = importer.dedupe_key(item)
        if dedupe in existing:
            skipped += 1
            continue
        body = {
            "platform": item.platform,
            "username": item.username,
            "password": item.password,
            "url": item.url,
            "note": item.note,
            "category": item.category,
        }
        if item.totp:
            body["totp_secret"] = item.totp
        if item.custom_fields:
            body["custom_fields"] = item.custom_fields
        try:
            aid = REPO.save_account(key, body)
        except ValueError:
            # 单条写不进去（例如平台名为空）不能拖垮整批
            skipped += 1
            continue
        existing.add(dedupe)
        added += 1
        guess = importer.guess_identity(item.username)
        if guess:
            kind, value = guess
            iid = identities.get((kind, value))
            if iid is None:
                try:
                    iid = REPO.save_identity({"kind": kind, "value": value})
                    identities[(kind, value)] = iid
                    added_identities += 1
                except ValueError:
                    iid = None
            if iid:
                REPO.link(int(aid), int(iid))
    return {"added": added, "skipped": skipped, "added_identities": added_identities}


def _get_auto_lock_minutes() -> int:
    try:
        with REPO.connect() as con:
            raw = REPO.get_meta(con, "auto_lock_minutes")
        if raw is None:
            return DEFAULT_AUTO_LOCK_MINUTES
        val = int(raw)
        return max(0, min(240, val))
    except Exception:
        return DEFAULT_AUTO_LOCK_MINUTES


def _cleanup_port_file():
    """只删自己写的端口文件。

    两个实例共用同一库目录时，先退出的那个不能把后启动的端口记录删掉，
    否则下次双击就找不到活实例、又开一个新的。
    """
    try:
        if not os.path.isfile(PORT_FILE):
            return
        with open(PORT_FILE, "r", encoding="utf-8") as f:
            cur = f.read().strip()
        if cur and cur != str(SERVER_PORT):
            return
        os.remove(PORT_FILE)
    except OSError:
        pass


def _load_sync_dir() -> str:
    try:
        if not os.path.isfile(SYNC_CONFIG_FILE):
            return ""
        with open(SYNC_CONFIG_FILE, "r", encoding="utf-8") as f:
            obj = json.load(f)
        if isinstance(obj, dict):
            return str(obj.get("sync_dir") or "").strip()
    except Exception:
        pass
    return ""


def _replace_with_retry(src: str, dst: str, retries: int = 5, delay: float = 0.05):
    """Windows 上杀毒或云盘客户端短暂占用时做瞬时退避重试。"""
    for attempt in range(retries):
        try:
            os.replace(src, dst)
            return
        except OSError:
            if attempt == retries - 1:
                raise
            time.sleep(delay)


def _save_sync_dir(sync_dir: str):
    parent = os.path.dirname(os.path.abspath(SYNC_CONFIG_FILE))
    os.makedirs(parent, exist_ok=True)
    tmp_path = f"{SYNC_CONFIG_FILE}.{secrets.token_hex(4)}.tmp"
    try:
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump({"sync_dir": sync_dir}, f, ensure_ascii=False, indent=2)
            f.flush()
            os.fsync(f.fileno())
        _replace_with_retry(tmp_path, SYNC_CONFIG_FILE)
    finally:
        if os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def _detect_cloud_drive_candidates() -> list[str]:
    """探测常见云盘本地挂载目录（仅只读探测是否存在，绝不发起联网请求）。"""
    roots = [
        r"G:\我的云端硬盘",
        r"G:\My Drive",
        r"H:\我的云端硬盘",
        r"H:\My Drive",
        os.path.expandvars(r"%UserProfile%\Google Drive"),
        os.path.expandvars(r"%OneDrive%"),
    ]
    out = []
    seen = set()
    for r in roots:
        if not r or "%" in r or not os.path.isdir(r):
            continue
        cand = os.path.join(r, "密码本备份")
        norm = os.path.normcase(cand)
        if norm not in seen:
            seen.add(norm)
            out.append(cand)
        if len(out) >= 3:
            break
    return out


def _atomic_write_sync_file(target_path: str, blob: bytes):
    parent = os.path.dirname(os.path.abspath(target_path))
    os.makedirs(parent, exist_ok=True)
    tmp_path = f"{target_path}.{secrets.token_hex(5)}.tmp"
    try:
        with open(tmp_path, "wb") as f:
            f.write(blob)
            f.flush()
            os.fsync(f.fileno())
        _replace_with_retry(tmp_path, target_path)
    finally:
        if os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def _archive_sync_history(blob: bytes, prefix: str = "pwgraph"):
    """写入或覆盖前先在本机保留一份滚动历史快照（最多 _SYNC_HISTORY_MAX 份，绝不写进网盘同步目录）。"""
    os.makedirs(SYNC_HISTORY_DIR, exist_ok=True)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    name = f"{prefix}-{stamp}.db"
    target = os.path.join(SYNC_HISTORY_DIR, name)
    if os.path.exists(target):
        target = os.path.join(SYNC_HISTORY_DIR, f"{prefix}-{stamp}-{secrets.token_hex(2)}.db")
    _atomic_write_sync_file(target, blob)
    entries = []
    for fn in os.listdir(SYNC_HISTORY_DIR):
        if fn.endswith(".db"):
            full = os.path.join(SYNC_HISTORY_DIR, fn)
            if os.path.isfile(full):
                try:
                    entries.append((os.path.getmtime(full), fn, full))
                except OSError:
                    pass
    entries.sort(key=lambda x: (x[0], x[1]), reverse=True)
    for _, _, old_path in entries[_SYNC_HISTORY_MAX:]:
        try:
            os.remove(old_path)
        except OSError:
            pass


def _count_sync_history() -> int:
    if not os.path.isdir(SYNC_HISTORY_DIR):
        return 0
    try:
        return sum(
            1 for fn in os.listdir(SYNC_HISTORY_DIR)
            if fn.endswith(".db") and os.path.isfile(os.path.join(SYNC_HISTORY_DIR, fn))
        )
    except OSError:
        return 0


def _public_summary(summary: dict | None) -> dict | None:
    if not summary:
        return None
    return {
        "rev": int(summary.get("rev") or 0),
        "updated_at": summary.get("updated_at") or "",
        "edit_id": summary.get("edit_id") or "",
        "accounts": int(summary.get("accounts") or 0),
        "identities": int(summary.get("identities") or 0),
    }


def _sync_server():
    """同步服务单例。控据目录放在库文件旁边，与库物理隔离。"""
    if _SYNC_SERVER["srv"] is None:
        from sync_server import SyncServer
        from sync_state import SyncStateStore
        state_dir = os.path.join(os.path.dirname(os.path.abspath(DB_PATH)), "sync_state")
        _SYNC_SERVER["srv"] = SyncServer(SyncStateStore(state_dir), REPO, DB_PATH)
    return _SYNC_SERVER["srv"]


def _sync_qr_text(qr: dict) -> str:
    """二维码内容：紧凑串，手机扫到就能找到电脑。用短键名与 base64 指纹，把长度压在 v8 以内。"""
    raw = bytes.fromhex(qr["pc_cert_sha256"])
    fp = base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")
    payload = {"i": list(qr.get("ips") or [])[:2], "p": qr["port"], "f": fp}
    if qr.get("pair_token"):
        payload["t"] = qr["pair_token"]
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def _sync_console() -> dict:
    """界面唯一数据源：页面不存任何会话状态，全部现取现画，刷新也能回到当前步骤。"""
    from qr_code import QRCode
    srv = _sync_server()
    st = srv.console_state()
    st["adb_command"] = (f"adb reverse tcp:{st['port']} tcp:{st['port']}"
                         if st["running"] else "")
    st["qr_svg"] = ""
    st["qr_text"] = ""
    if st["running"] and st.get("qr"):
        text = _sync_qr_text(st["qr"])
        st["qr_text"] = text
        try:
            st["qr_svg"] = QRCode(text).svg(scale=6, border=3)
        except Exception as exc:   # 内容超长时界面要能看到原因，而不是空白
            st["qr_error"] = str(exc)
    return st


def _build_sync_status(key: bytes) -> dict:
    local = REPO.inspect_local_summary(key)
    sync_dir = _load_sync_dir()
    cloud = None
    history_count = _count_sync_history()
    if not sync_dir:
        relation = "unconfigured"
    elif not os.path.isdir(sync_dir):
        relation = "dir_missing"
    else:
        sync_file = os.path.join(sync_dir, _SYNC_FILENAME)
        if not os.path.isfile(sync_file):
            relation = "cloud_missing"
        else:
            try:
                with open(sync_file, "rb") as f:
                    raw = f.read()
                mtime_iso = datetime.datetime.fromtimestamp(
                    os.path.getmtime(sync_file), datetime.timezone.utc
                ).strftime("%Y-%m-%dT%H:%M:%SZ")
                cloud_sum, _ = VaultRepository.inspect_pwv1_bytes(raw, key=key)
                relation = VaultRepository.compare_freshness(local, cloud_sum)
                cloud = {**_public_summary(cloud_sum), "file_size": len(raw), "mtime": mtime_iso}
            except PermissionError:
                relation = "cloud_different_key"
                cloud = {"file_size": os.path.getsize(sync_file)}
            except Exception:
                relation = "cloud_corrupted"
                cloud = {"file_size": os.path.getsize(sync_file) if os.path.isfile(sync_file) else 0}
    needs_backup = bool(sync_dir and relation in ("local_newer", "cloud_missing", "diverged"))
    return {
        "sync_dir": sync_dir,
        "relation": relation,
        "needs_backup": needs_backup,
        "local": _public_summary(local),
        "cloud": cloud,
        "history_count": history_count,
        "candidates": _detect_cloud_drive_candidates(),
    }


def _pick_folder_dialog(initial_dir: str = "") -> str | None:
    """弹出系统文件夹选择器（仅 Windows），让用户直接挑选 Google Drive 等同步目录。"""
    if os.name != "nt":
        return None
    import subprocess
    ps = (
        "Add-Type -AssemblyName System.Windows.Forms;"
        "$d = New-Object System.Windows.Forms.FolderBrowserDialog;"
        "$d.Description = '选择云盘同步目录（如 Google Drive 我的云端硬盘下的文件夹）';"
        "$d.ShowNewFolderButton = $true;"
        "if ($env:PWGRAPH_INIT_DIR -and (Test-Path $env:PWGRAPH_INIT_DIR)) { $d.SelectedPath = $env:PWGRAPH_INIT_DIR };"
        "if ($d.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { [Console]::Out.Write($d.SelectedPath) }"
    )
    env = dict(os.environ)
    env["PWGRAPH_INIT_DIR"] = initial_dir if initial_dir and os.path.isdir(initial_dir) else ""
    kwargs = {"capture_output": True, "text": True, "encoding": "utf-8", "timeout": 120, "env": env}
    if hasattr(subprocess, "CREATE_NO_WINDOW"):
        kwargs["creationflags"] = subprocess.CREATE_NO_WINDOW
    try:
        res = subprocess.run(["powershell", "-NoProfile", "-STA", "-Command", ps], **kwargs)
        chosen = (res.stdout or "").strip()
        return chosen or None
    except Exception:
        return None


def _maybe_auto_lock(now: float) -> bool:
    """空闲超时则清掉解锁态；返回本次是否触发锁定。

    单独抽出来是为了能被测试直接调用：housekeeper 线程只在正式运行时启动，
    测试里不跑线程，靠这个函数验证“该锁的时候真的会锁”。
    """
    with _LOCK:
        if STATE["key"] is not None and STATE["last_active"] > 0:
            mins = _get_auto_lock_minutes()
            if mins > 0 and (now - STATE["last_active"]) >= mins * _IDLE_UNIT:
                _clear_key_state()
                return True
    return False


def housekeeper_loop():
    """后台守护循环：负责空闲自动锁定内存密钥，以及窗口关闭后的延迟优雅退出。"""
    while True:
        time.sleep(0.5)
        now = time.time()

        # 1. 空闲自动锁定（清除内存密钥）与敏感剪贴板到期擦除
        _maybe_auto_lock(now)
        _maybe_clear_clipboard(now)

        # 2. 清理超时失联客户端记录（>120 秒未心跳视为已关闭）
        with _LOCK:
            stale_cids = [cid for cid, ts in CLIENTS.items() if (now - ts) > 120]
            for cid in stale_cids:
                CLIENTS.pop(cid, None)
            lost_all = bool(stale_cids) and not CLIENTS
        # 页面全部失联（关窗时 leave 没送达也一样）：按关窗处理，宽限 3.5 秒退出
        if lost_all and not SHUTDOWN_AT["t"]:
            SHUTDOWN_AT["t"] = now + 3.5

        # 3. 延迟退出判定（有暂存账号或仍有活跃页面则取消）
        t = SHUTDOWN_AT["t"]
        if t and now >= t:
            with _LOCK:
                has_pending = len(PENDING) > 0
                has_clients = len(CLIENTS) > 0
            if has_pending or has_clients:
                SHUTDOWN_AT["t"] = 0.0
                continue
            _cleanup_port_file()
            os._exit(0)


def install_close_guard():
    """拦截控制台关闭：内存还有暂存账号时弹窗二次确认。"""
    if os.name != "nt":
        return
    try:
        import ctypes
        from ctypes import wintypes

        kernel32 = ctypes.windll.kernel32
        HANDLER = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.DWORD)

        def on_ctrl(ctrl_type):
            if ctrl_type in (2, 5, 6):
                n = len(PENDING)
                if n > 0:
                    try:
                        r = ctypes.windll.user32.MessageBoxW(
                            None,
                            f"还有 {n} 条账号暂存在内存里，还没写入密码库。\n关掉就全没了。\n\n确定要退出吗？",
                            "密码本 —— 有未保存的暂存数据",
                            0x00000004 | 0x00000030 | 0x00000100,
                        )
                        if r != 6:
                            return True
                    except Exception:
                        pass
                _cleanup_port_file()
            return False

        h = HANDLER(on_ctrl)
        _HANDLERS.append(h)
        kernel32.SetConsoleCtrlHandler(h, True)
    except Exception:
        pass


def commit_pending_items(key: bytes, indexes=None) -> int:
    """把暂存账号加密写入库。

    indexes=None 表示全部；传列表则只提交指定下标（待确认流程用）。
    使用稳定的 _pid 标识条目，避免并发写入/丢弃导致下标漂移；
    落库抛异常时保留有效暂存条目不静默丢数据。
    """
    global PENDING, _PENDING_SEQ
    with _LOCK:
        if not PENDING:
            return 0
        for item in PENDING:
            if isinstance(item, dict) and "_pid" not in item:
                _PENDING_SEQ += 1
                item["_pid"] = _PENDING_SEQ
        snapshot = list(PENDING)
        if indexes is None:
            picked = list(range(len(snapshot)))
        else:
            try:
                picked = sorted({int(i) for i in indexes})
            except (TypeError, ValueError):
                picked = []
            picked = [i for i in picked if 0 <= i < len(snapshot)]
        picked_entries = [(i, snapshot[i]) for i in picked]

    cleaned = []
    valid_pids = []
    invalid_pids = []
    drop_bad_non_dict = False
    for _, item in picked_entries:
        if not isinstance(item, dict):
            drop_bad_non_dict = True
            continue
        pid = item.get("_pid")
        platform = _as_str(item.get("platform"))
        if not platform:
            invalid_pids.append(pid)
            continue
        valid_pids.append(pid)
        cleaned.append({
            "platform": platform,
            "username": _as_str(item.get("username")),
            "password": _as_raw_str(item.get("password")),
            "url": _as_str(item.get("url")),
            "phone": _as_str(item.get("phone")),
            "email": _as_str(item.get("email")),
            "note": _as_str(item.get("note")),
            "category": _as_str(item.get("category")),
            "created_at": _as_str(item.get("created_at")),
        })

    if cleaned:
        try:
            committed = REPO.commit_pending(key, cleaned)
        except Exception:
            if invalid_pids or drop_bad_non_dict:
                bad_drop = set(invalid_pids)
                with _LOCK:
                    PENDING = [
                        x for x in PENDING
                        if isinstance(x, dict) and x.get("_pid") not in bad_drop
                    ]
            return 0
    else:
        committed = 0

    drop = set(valid_pids) | set(invalid_pids)
    with _LOCK:
        PENDING = [
            x for x in PENDING
            if isinstance(x, dict) and x.get("_pid") not in drop
        ]
    return committed


class Server(ThreadingHTTPServer):
    # Windows 下 SO_REUSEADDR 会允许双进程抢同一端口，必须禁用
    allow_reuse_address = False
    daemon_threads = True


class Handler(SimpleHTTPRequestHandler):
    server_version = "pwgraph/2.0"

    def log_message(self, fmt, *args):
        pass

    # ---------- 响应工具 ----------
    def _send_common_headers(self, ctype: str, length: int, is_html: bool = False, extra_headers: dict | None = None):
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(length))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        if is_html:
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self'; frame-ancestors 'none'",
            )
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)

    def _json(self, obj: dict, code: int = 200, extra_headers: dict | None = None):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self._send_common_headers("application/json; charset=utf-8", len(body), extra_headers=extra_headers)
        self.end_headers()
        self.wfile.write(body)

    def _bytes(self, data: bytes, ctype: str, filename: str | None = None, code: int = 200):
        self.send_response(code)
        extra = {}
        if filename:
            # 中文文件名走 RFC 5987：只给 filename= 会在多数浏览器上乱码
            ascii_fallback = filename.encode("ascii", "ignore").decode().strip() or "attachment"
            extra["Content-Disposition"] = (
                f'attachment; filename="{ascii_fallback}"; '
                f"filename*=UTF-8''{quote(filename)}"
            )
        self._send_common_headers(ctype, len(data), extra_headers=extra)
        self.end_headers()
        self.wfile.write(data)

    def _read_json(self) -> dict:
        try:
            n = int(self.headers.get("Content-Length") or 0)
            if n <= 0 or n > 16 * 1024 * 1024:
                return {}
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return {}

    def _require_key(self) -> bytes | None:
        with _LOCK:
            key = STATE["key"]
        if key is None:
            self._json({"error": "locked"}, 401)
            return None
        return key

    def _cookie_session(self) -> str:
        raw = self.headers.get("Cookie") or ""
        for part in raw.split(";"):
            name, _, value = part.strip().partition("=")
            if name == SESSION_COOKIE:
                return value.strip()
        return ""

    def _session_ok(self, path: str) -> bool:
        if path in SESSION_EXEMPT_PATHS or path.startswith("/static/"):
            return True
        with _LOCK:
            expected = SESSION["token"]
        if not expected:
            # fail-closed：没有会话令牌就是没有有效会话。
            return False
        return hmac.compare_digest(self._cookie_session(), expected)

    def _guard_request(self, path: str, method: str, qs: dict) -> bool:
        ok, code, msg = check_request_origin_and_csrf(
            self.headers,
            path,
            method,
            CSRF_TOKEN,
            SERVER_PORT,
            query_params=qs,
        )
        if not ok:
            self._json({"error": msg}, code)
            return False
        if not self._session_ok(path):
            self._json({"error": "session_expired", "hint": "浏览器会话已失效，请刷新页面或重新解锁"}, 401)
            return False
        return True

    def _serve_file(self, path: str, ctype: str):
        if not os.path.isfile(path):
            return self._json({"error": "not found"}, 404)
        with open(path, "rb") as f:
            data = f.read()
        is_html = ctype.startswith("text/html")
        full_ctype = ctype + ("; charset=utf-8" if ctype.startswith(("text", "application/javascript")) else "")
        self.send_response(200)
        self._send_common_headers(full_ctype, len(data), is_html=is_html)
        self.end_headers()
        self.wfile.write(data)

    def do_HEAD(self):
        # HEAD 只用来存活探测，不向外提供任何文件信息：
        # 否则 /data/vault.db、/app.py 这类路径能被逐个枚举是否存在。
        self.send_response(405)
        self.send_header("Allow", "GET, POST")
        self.send_header("Content-Length", "0")
        self.end_headers()

    # ---------- GET 路由 ----------
    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        qs = parse_qs(parsed.query)

        if not self._guard_request(path, "GET", qs):
            return

        # 只有“人真的在操作”才续命解锁态：状态轮询、页面壳体、静态资源、
        # 前端定时器发的自动刷新（X-PWGraph-Auto）都不算。
        # GET 用白名单：未知路径（含 404）不能拿来刷活跃。
        auto = (self.headers.get("X-PWGraph-Auto") or "").strip() == "1"
        if not auto and path in _ACTIVITY_GET:
            touch_activity()

        if path == "/" or path == "/index.html":
            return self._serve_file(os.path.join(STATIC, "index.html"), "text/html")

        if path.startswith("/static/"):
            rel = path[len("/static/"):]
            target = os.path.normpath(os.path.join(STATIC, rel))
            static_root = os.path.abspath(STATIC)
            if not os.path.abspath(target).startswith(static_root + os.sep) and os.path.abspath(target) != static_root:
                return self._json({"error": "forbidden"}, 403)
            ctype = (
                "application/javascript"
                if target.endswith(".js")
                else ("text/css" if target.endswith(".css") else "application/octet-stream")
            )
            return self._serve_file(target, ctype)

        if path == "/api/ping":
            if (qs.get("wake", ["0"])[0] or "").strip() == "1":
                cancel_shutdown()
            return self._json({"ok": True, "app": "pwgraph", "port": SERVER_PORT, "db_id": _db_id()})

        if path == "/api/status":
            with REPO.connect() as con:
                initialized = REPO.get_meta(con, "salt") is not None
                has_quick = REPO.get_meta(con, "qsalt") is not None
                has_keyfile = REPO.get_meta(con, "fwrap") is not None
                hint = REPO.get_meta(con, "hint") or ""
                name = REPO.get_meta(con, "name") or ""
                hint_pos = parse_positions(REPO.get_meta(con, "hint_positions"))
                qver = (REPO.get_meta(con, "qver") or "").strip()
                qenv = REPO.get_meta(con, "qenv") or ""
                boot_lock = (REPO.get_meta(con, "boot_lock") or "") == "1"
                hint_text = REPO.get_meta(con, "hint_text") or ""
                keyfile_created_at = REPO.get_meta(con, "fwrap_created_at") or ""
                key_created_at = REPO.get_meta(con, "key_created_at") or ""
                fwrap_epoch = (REPO.get_meta(con, "fwrap_key_epoch") or "").strip()
                key_epoch = (REPO.get_meta(con, "key_epoch") or "").strip()
                pw_mode = (REPO.get_meta(con, "pw_mode") or "single").strip() or "single"
                # 锁定态也能从明文头投影里数出登记了几把新版救援密钥（里面没有备注名）
                kf_count = len(kf.parse_kf_entries(REPO.get_meta(con, "kf_entries")))
                try:
                    pw_groups = int(REPO.get_meta(con, "pw_groups") or 4)
                except (TypeError, ValueError):
                    pw_groups = 4
            with _LOCK:
                unlocked = STATE["key"] is not None
                pending_cnt = len(PENDING)
                # 与 unlocked 同一把锁里读，避免出现「已锁但带着上一轮的解锁方式」的中间态
                unlock_mode = str(STATE.get("unlock_mode") or "") if unlocked else ""
            env_now = _env_hash()
            resp = {
                "initialized": initialized,
                "unlocked": unlocked,
                "has_quick": has_quick,
                "has_keyfile": has_keyfile,
                "kf_count": kf_count,
                # 这次是怎么进来的：keyfile 表示用户手上只有救援密钥，
                # 界面据此提醒他重设主密码——那种人往往已经忘了旧主密码。
                "unlock_mode": unlock_mode,
                "needs_quick_setup": initialized and unlocked and not has_quick,
                "hint": "",
                "pending": pending_cnt,
                "name": name,
                "auto_lock_minutes": _get_auto_lock_minutes(),
                "csrf_token": CSRF_TOKEN,
                "quick_env_bound": qver in ("2", "3"),
                "env_changed": bool(qver in ("2", "3") and qenv and env_now and qenv != env_now),
                "env_factors": len(ENV.get("factors") or {}) if env_now else 0,
                "boot_lock": boot_lock,
                "pw_mode": pw_mode,
                "pw_groups": max(2, min(8, pw_groups)),
                "hint_text": hint_text if has_quick else "",
                "keyfile_created_at": keyfile_created_at if has_keyfile else "",
                "key_created_at": key_created_at,
                # 密钥文件包的是哪一代钥匙；与当前世代不同 = 它打不开现在的库，只对旧备份有效
                "keyfile_stale": bool(has_keyfile and fwrap_epoch and key_epoch and fwrap_epoch != key_epoch),
                "vault_encrypted": REPO.is_encrypted_container(),
                "version": APP_VERSION,
            }
            return self._json(resp)

        if path == "/api/pending_list":
            if self._require_key() is None:
                return
            with _LOCK:
                items = [{
                    "idx": i,
                    "platform": _as_str(x.get("platform")),
                    "username": _as_str(x.get("username")),
                    "url": _as_str(x.get("url")),
                    "category": _as_str(x.get("category")),
                    "note": _as_str(x.get("note")),
                    "created_at": _as_str(x.get("created_at")),
                } for i, x in enumerate(PENDING) if isinstance(x, dict)]
            return self._json({"items": items, "count": len(items)})

        if path == "/api/breach_check/status":
            if self._require_key() is None:
                return
            return self._json(BREACH.snapshot())

        if path == "/api/trash":
            if self._require_key() is None:
                return
            return self._json({"items": REPO.list_trash()})

        if path == "/api/attachment/list":
            if self._require_key() is None:
                return
            try:
                account_id = int(qs.get("account_id", [""])[0])
            except (TypeError, ValueError):
                return self._json({"error": "缺少账号 id"}, 400)
            return self._json({"items": REPO.list_attachments(account_id)})

        if path == "/api/attachment":
            key = self._require_key()
            if key is None:
                return
            try:
                attachment_id = int(qs.get("id", [""])[0])
            except (TypeError, ValueError):
                return self._json({"error": "缺少附件 id"}, 400)
            try:
                att = REPO.get_attachment(key, attachment_id)
            except Exception:
                return self._json({"error": "附件解密失败，可能已损坏"}, 500)
            if att is None:
                return self._json({"error": "附件不存在"}, 404)
            return self._bytes(
                att["data"],
                att["mime"] or "application/octet-stream",
                att["name"] or "attachment",
            )

        if path == "/api/graph":
            key = self._require_key()
            if key is None:
                return
            return self._json(REPO.build_graph_and_audit(key))

        if path == "/api/reveal":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = int(qs.get("id", [""])[0])
            except ValueError:
                return self._json({"error": "invalid id"}, 400)
            try:
                pw = REPO.reveal_password(key, aid)
            except Exception:
                return self._json({"error": "decrypt failed"}, 500)
            if pw is None:
                return self._json({"error": "not found"}, 404)
            return self._json({"password": pw, "eval": evaluate_password(pw)})

        if path == "/api/totp":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = int(qs.get("id", [""])[0])
            except ValueError:
                return self._json({"error": "invalid id"}, 400)
            include_secret = qs.get("secret", ["0"])[0] == "1"
            try:
                res = REPO.get_totp(key, aid, include_secret=include_secret)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            except Exception:
                return self._json({"error": "decrypt failed"}, 500)
            if res is None:
                return self._json({"error": "not found"}, 404)
            return self._json(res)

        if path == "/api/totp_all":
            key = self._require_key()
            if key is None:
                return
            return self._json({"items": REPO.list_totp(key)})

        if path == "/api/custom_fields":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = int(qs.get("id", [""])[0])
            except ValueError:
                return self._json({"error": "invalid id"}, 400)
            try:
                fields = REPO.get_custom_fields(key, aid)
            except Exception:
                return self._json({"error": "decrypt failed"}, 500)
            if fields is None:
                return self._json({"error": "not found"}, 404)
            return self._json({"fields": fields})

        if path == "/api/recovery_codes":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = int(qs.get("id", [""])[0])
            except ValueError:
                return self._json({"error": "invalid id"}, 400)
            try:
                codes = REPO.get_recovery_codes(key, aid)
            except Exception:
                return self._json({"error": "decrypt failed"}, 500)
            if codes is None:
                return self._json({"error": "not found"}, 404)
            return self._json({"codes": codes})

        if path == "/api/history":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = int(qs.get("id", [""])[0])
            except ValueError:
                return self._json({"error": "invalid id"}, 400)
            items = REPO.get_history(key, aid)
            if items is None:
                return self._json({"error": "not found"}, 404)
            return self._json({"history": items})

        if path == "/api/export":
            return self._json({"error": "导出明文 JSON 需通过 POST 二次验证密码"}, 405)

        if path == "/api/backup_db":
            key = self._require_key()
            if key is None:
                return
            raw = REPO.backup_sqlite_bytes()
            stamp = datetime.date.today().isoformat()
            return self._bytes(raw, "application/octet-stream", filename=f"pwgraph-vault-{stamp}.db")

        if path == "/api/sync/console":
            key = self._require_key()
            if key is None:
                return
            return self._json(_sync_console())

        if path == "/api/sync/status":
            key = self._require_key()
            if key is None:
                return
            return self._json(_build_sync_status(key))

        return self._json({"error": "not found"}, 404)

    # ---------- POST 路由 ----------
    def do_POST(self):
        global PENDING, _PENDING_SEQ
        parsed = urlparse(self.path)
        path = parsed.path
        qs = parse_qs(parsed.query)

        if not self._guard_request(path, "POST", qs):
            return

        if path not in ("/api/shutdown", "/api/client_leave"):
            if path == "/api/client_heartbeat":
                # 心跳只续命服务，不续命解锁态
                touch_activity(refresh_idle=False)
            elif path in _ACTIVITY_EXEMPT_POST:
                # 解锁尝试（无论成败）不续命解锁态，否则错密码重试能无限保活
                pass
            elif (self.headers.get("X-PWGraph-Auto") or "").strip() != "1":
                touch_activity()

        body = self._read_json()
        if path != "/api/quick_add_batch" and not isinstance(body, dict):
            return self._json({"error": "请求体必须为 JSON 对象"}, 400)

        if path == "/api/client_heartbeat":
            cid = str(body.get("cid") or "").strip()
            with _LOCK:
                if cid:
                    CLIENTS[cid] = time.time()
                # 心跳顺带回报解锁态：空闲锁定发生在 housekeeper 线程里，前端收不到任何通知，
                # 不在这里告诉它，界面就会一直摆着已经解密的账号，直到下一次点击撞上 401。
                unlocked = STATE["key"] is not None
            return self._json({"ok": True, "unlocked": unlocked})

        if path == "/api/client_leave":
            cid = str((qs.get("cid", [""])[0]) or body.get("cid") or "").strip()
            with _LOCK:
                if cid:
                    CLIENTS.pop(cid, None)
                remaining_clients = len(CLIENTS)
                has_pending = len(PENDING) > 0
            if remaining_clients == 0 and not has_pending:
                SHUTDOWN_AT["t"] = time.time() + 3.5
            return self._json({"ok": True})

        if path == "/api/init":
            master = normalize_password((body.get("master") or "").strip())
            quick = normalize_password((body.get("quick") or "").strip())
            if len(master) < 8:
                return self._json({"error": "主密码至少 8 位"}, 400)
            if len(quick) < 4:
                return self._json({"error": "简易密码至少 4 位"}, 400)
            if quick == master:
                return self._json({"error": "简易密码不能和主密码一样"}, 400)

            env_now = _env_hash()
            env_secret = _env_secret()
            with _LOCK:
                with REPO.connect() as con:
                    if REPO.get_meta(con, "salt") is not None:
                        return self._json({"error": "already initialized"}, 400)
                salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
                key = derive(master, salt, n=SCRYPT_N_STRONG)

                quick_meta = {}
                quick_del = ["hint", "hint_positions"]
                quick_bound = _apply_quick_wrap_meta(quick_meta, quick_del, quick, key, env_now, env_secret)

                REPO.open_vault(key)
                with REPO.connect() as con:
                    REPO.set_meta(con, "salt", salt)
                    REPO.set_meta(con, "kdf_n", str(SCRYPT_N_STRONG))
                    REPO.set_meta(con, "check", encrypt(key, "vault-ok"))
                    REPO.set_meta(con, "key_created_at", str(int(time.time() * 1000)))
                    for mk, mv in quick_meta.items():
                        REPO.set_meta(con, mk, mv)
                    for dk in quick_del:
                        REPO.delete_meta(con, dk)
                    boot = current_boot_id()
                    if boot:
                        REPO.set_meta(con, "last_boot", boot)
                    if body.get("name"):
                        REPO.set_meta(con, "name", str(body["name"]).strip())
                    hint_text = str(body.get("hint_text") or "").strip()[:200]
                    if hint_text:
                        REPO.set_meta(con, "hint_text", hint_text)
                    if str(body.get("pw_mode") or "") == "words":
                        REPO.set_meta(con, "pw_mode", "words")
                        try:
                            groups = max(2, min(8, int(body.get("pw_groups") or 4)))
                        except (TypeError, ValueError):
                            groups = 4
                        REPO.set_meta(con, "pw_groups", str(groups))
                session = _set_unlocked_state_locked(key)
            committed = 0  # 暂存不再自动入库：解锁后由前端逐条确认
            return self._json({
                "ok": True,
                "hint": "",
                "quick_disabled": not quick_bound,
                "pending_committed": committed,
            }, extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/unlock":
            wait = RATE_LIMITER.check()
            if wait > 0:
                return self._json({"error": f"尝试次数过多，请 {wait} 秒后再试"}, 429)

            with REPO.connect() as con:
                salt = REPO.get_meta(con, "salt")
                kdf_n = parse_kdf_n(REPO.get_meta(con, "kdf_n"))
                check = REPO.get_meta(con, "check")
                qsalt = REPO.get_meta(con, "qsalt")
                wrap = REPO.get_meta(con, "wrap")
                qver = (REPO.get_meta(con, "qver") or "").strip()
                boot_lock = (REPO.get_meta(con, "boot_lock") or "") == "1"
                last_boot = REPO.get_meta(con, "last_boot") or ""
            if not salt:
                return self._json({"error": "尚未初始化"}, 400)
            raw_pw = body.get("password") or ""
            cands = _unlock_candidates(raw_pw)
            env_now = _env_hash()
            env_secret = _env_secret()
            boot_now = current_boot_id()

            # “每次开机需主密码”：开机标识不一致时，只拦所有版本简易密码，不拦主密码
            boot_blocked = bool(
                qsalt and wrap and boot_lock and last_boot and boot_now and boot_now != last_boot
            )

            if qsalt and wrap and not boot_blocked:
                master_key = None
                upgrade_from_pw = None
                for cand_pw in cands:
                    if qver == "3":
                        if env_secret:
                            try:
                                cand = base64.b64decode(decrypt(derive_bound(cand_pw, qsalt, env_secret), wrap))
                                if decrypt(cand, check) == "vault-ok":
                                    master_key = cand
                                    break
                            except Exception:
                                master_key = None
                    elif qver == "2":
                        if env_now:
                            try:
                                cand = base64.b64decode(decrypt(derive_bound(cand_pw, qsalt, env_now), wrap))
                                if decrypt(cand, check) == "vault-ok":
                                    master_key = cand
                                    upgrade_from_pw = normalize_password(cand_pw)
                                    break
                            except Exception:
                                master_key = None
                    elif env_now and env_secret:
                        # 旧库（未绑定环境）：仅在当前硬件特征可用时用纯口令解一次，成功后立即升级为 qver=3 隔离绑定
                        try:
                            cand = base64.b64decode(decrypt(derive(cand_pw, qsalt), wrap))
                            if decrypt(cand, check) == "vault-ok":
                                master_key = cand
                                upgrade_from_pw = normalize_password(cand_pw)
                                break
                        except Exception:
                            master_key = None
                if master_key is not None:
                    open_err = _open_vault_for_unlock(master_key)
                    if open_err:
                        return self._json({"error": open_err}, 500)
                    if upgrade_from_pw is not None and env_now and env_secret:
                        try:
                            with REPO.connect() as con2:
                                REPO.set_meta(con2, "wrap", encrypt(
                                    derive_bound(upgrade_from_pw, qsalt, env_secret),
                                    base64.b64encode(master_key).decode("ascii"),
                                ))
                                REPO.set_meta(con2, "qver", "3")
                                REPO.set_meta(con2, "qenv", env_now)
                        except Exception:
                            pass
                    RATE_LIMITER.record_success()
                    session = _set_unlocked_state(master_key)
                    _stamp_boot()
                    committed = 0  # 暂存不再自动入库
                    return self._json({"ok": True, "mode": "quick", "pending_committed": committed},
                                      extra_headers={"Set-Cookie": _session_cookie_header(session)})

            key = None
            for cand_pw in cands:
                try:
                    k_cand = derive(cand_pw, salt, n=kdf_n)
                    if decrypt(k_cand, check) == "vault-ok":
                        key = k_cand
                        break
                except Exception:
                    continue
            if key is None:
                cooldown = RATE_LIMITER.record_failure()
                if boot_blocked:
                    msg = (
                        f"刚重启过，需要先用主密码解锁一次（请 {cooldown} 秒后再试）"
                        if cooldown else "刚重启过，需要先用主密码解锁一次"
                    )
                    return self._json({
                        "error": msg,
                        "code": "boot_locked",
                    }, 403)
                msg = f"密码不对，请 {cooldown} 秒后再试" if cooldown else "密码不对"
                return self._json({"error": msg}, 401)

            open_err = _open_vault_for_unlock(key)
            if open_err:
                return self._json({"error": open_err}, 500)
            RATE_LIMITER.record_success()
            session = _set_unlocked_state(key)
            _stamp_boot()
            committed = 0  # 暂存不再自动入库
            return self._json({
                "ok": True,
                "mode": "master",
                "needs_quick_setup": qsalt is None,
                "pending_committed": committed,
            }, extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/quick":
            wait = RATE_LIMITER.check()
            if wait > 0:
                return self._json({"error": f"尝试次数过多，请 {wait} 秒后再试"}, 429)
            raw_master = body.get("master") or ""
            quick = normalize_password((body.get("quick") or "").strip())
            if len(quick) < 4:
                return self._json({"error": "简易密码至少 4 位"}, 400)

            with REPO.connect() as con:
                salt = REPO.get_meta(con, "salt")
                kdf_n = parse_kdf_n(REPO.get_meta(con, "kdf_n"))
                check = REPO.get_meta(con, "check")
                old_positions = parse_positions(REPO.get_meta(con, "hint_positions"))
            if not salt:
                return self._json({"error": "尚未初始化"}, 400)

            key = None
            matched_master = ""
            for cand_pw in _unlock_candidates(raw_master):
                try:
                    k_cand = derive(cand_pw, salt, n=kdf_n)
                    if decrypt(k_cand, check) == "vault-ok":
                        key = k_cand
                        matched_master = cand_pw
                        break
                except Exception:
                    continue
            if key is None:
                cooldown = RATE_LIMITER.record_failure()
                msg = f"主密码不对，请 {cooldown} 秒后再试" if cooldown else "主密码不对"
                return self._json({"error": msg}, 401)

            if quick == normalize_password(matched_master.strip()):
                return self._json({"error": "简易密码不能和主密码一样"}, 400)

            open_err = _open_vault_for_unlock(key)
            if open_err:
                return self._json({"error": open_err}, 500)
            RATE_LIMITER.record_success()
            env_now = _env_hash()
            env_secret = _env_secret()
            quick_meta = {}
            quick_del = ["hint", "hint_positions"]
            quick_bound = _apply_quick_wrap_meta(quick_meta, quick_del, quick, key, env_now, env_secret)
            REPO.update_meta_batch(quick_meta, delete_keys=tuple(quick_del))
            session = _set_unlocked_state(key, "quick")
            _stamp_boot()
            if not quick_bound:
                return self._json({
                    "error": "当前环境无法采集本机硬件特征，已停用简易密码以防离线爆破，请使用主密码解锁",
                    "code": "env_unavailable",
                }, 400, extra_headers={"Set-Cookie": _session_cookie_header(session)})
            committed = 0  # 暂存不再自动入库
            return self._json({"ok": True, "hint": "", "pending_committed": committed},
                              extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/change_master":
            wait = RATE_LIMITER.check()
            if wait > 0:
                return self._json({"error": f"尝试次数过多，请 {wait} 秒后再试"}, 429)
            raw_old = body.get("old") or ""
            new = normalize_password((body.get("new") or "").strip())
            quick = normalize_password((body.get("quick") or "").strip())
            positions = parse_positions(body.get("positions"))

            with REPO.connect() as con:
                salt = REPO.get_meta(con, "salt")
                kdf_n = parse_kdf_n(REPO.get_meta(con, "kdf_n"))
                check = REPO.get_meta(con, "check")
                old_pos = parse_positions(REPO.get_meta(con, "hint_positions"))
            if not salt:
                return self._json({"error": "尚未初始化"}, 400)

            old_key = None
            matched_old = ""
            for cand_pw in _unlock_candidates(raw_old):
                try:
                    k_cand = derive(cand_pw, salt, n=kdf_n)
                    if decrypt(k_cand, check) == "vault-ok":
                        old_key = k_cand
                        matched_old = cand_pw
                        break
                except Exception:
                    continue
            if old_key is None:
                cooldown = RATE_LIMITER.record_failure()
                msg = f"原主密码不对，请 {cooldown} 秒后再试" if cooldown else "原主密码不对"
                return self._json({"error": msg}, 401)
            RATE_LIMITER.record_success()

            if new:
                if len(new) < 8:
                    return self._json({"error": "新主密码至少 8 位"}, 400)
                if quick and quick == new:
                    return self._json({"error": "简易密码不能和主密码一样"}, 400)
                new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
                new_key = derive(new, new_salt, n=SCRYPT_N_STRONG)
            else:
                if quick and quick == normalize_password(matched_old.strip()):
                    return self._json({"error": "简易密码不能和主密码一样"}, 400)
                new_salt, new_key = salt, old_key

            meta_updates = {}
            if new:
                meta_updates["salt"] = new_salt
                meta_updates["kdf_n"] = str(SCRYPT_N_STRONG)
                meta_updates["check"] = encrypt(new_key, "vault-ok")
            if "hint_text" in body:
                meta_updates["hint_text"] = str(body.get("hint_text") or "").strip()[:200]
            if "pw_mode" in body:
                mode = "words" if str(body.get("pw_mode")) == "words" else "single"
                meta_updates["pw_mode"] = mode
                if mode == "words":
                    try:
                        groups = max(2, min(8, int(body.get("pw_groups") or 4)))
                    except (TypeError, ValueError):
                        groups = 4
                    meta_updates["pw_groups"] = str(groups)
            delete_meta_keys: list[str] = ["hint", "hint_positions"]
            quick_bound = True
            if quick:
                if len(quick) < 4:
                    return self._json({"error": "简易密码至少 4 位"}, 400)
                env_now = _env_hash()
                env_secret = _env_secret()
                quick_bound = _apply_quick_wrap_meta(meta_updates, delete_meta_keys, quick, new_key, env_now, env_secret)
            elif new:
                # 改了主密码但没重新传简易密码时，旧 wrap 仍包裹着 old_key，必须提示或要求传 quick
                return self._json({"error": "修改主密码时请同时输入当前或新的简易密码"}, 400)

            open_err = _open_vault_for_unlock(old_key)
            if open_err:
                return self._json({"error": open_err}, 500)

            # 已启用密钥文件时不需要它到场：库不记历史，密钥文件保留在原位，
            # 只把它的世代号与当前拉开，界面上会写明「它只对旧备份有效」。
            purge_corrupted = _parse_purge_body(body.get("purge_corrupted"))
            try:
                if new:
                    changed, sync_ok = _rekey_everything(
                        old_key,
                        new_key,
                        meta_updates,
                        delete_fwrap=False,
                        delete_meta_keys=tuple(delete_meta_keys),
                        purge_corrupted=purge_corrupted,
                    )
                else:
                    REPO.update_meta_batch(meta_updates, delete_keys=tuple(delete_meta_keys))
                    changed, sync_ok = 0, True
            except CorruptedVaultRows as exc:
                # 有解不开的密文行：整批已回滚，库一行未改。把清单交给用户，
                # 让他选「删掉这几条再改」或「先不改」——静默跳过等于把它们永久锁死。
                return self._json({
                    "error": str(exc),
                    "corrupted": [
                        {"table": t, "id": i, "reason": r} for t, i, r in exc.rows
                    ],
                    "can_purge": True,
                }, 409)
            except Exception as exc:
                return self._json({"error": f"重加密失败，原库未受影响：{exc}"}, 500)

            session = _set_unlocked_state(new_key)
            _stamp_boot()
            return self._json({
                "ok": True,
                "hint": "",
                "quick_disabled": not quick_bound,
                "reencrypted": changed,
                "sync_repair_needed": not sync_ok,
                "keyfile_reset": False,
            }, extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/update_check":
            # 手动检查更新：只问一次 GitHub，不碰库内任何数据；带 60 秒缓存
            return self._json(fetch_latest_release())

        if path == "/api/inspect_vault_file":
            if self._require_key() is None:
                return
            try:
                blob = base64.b64decode(str(body.get("data") or ""), validate=True)
            except Exception:
                return self._json({"error": "文件内容读不出来"}, 400)
            if not blob.startswith(b"PWGRAPH_VAULT_V1"):
                return self._json({"error": "这不是 pwgraph 的加密库文件"}, 400)
            try:
                meta, _nonce, _ct = VaultRepository._parse_pwv1_bytes(blob)
            except Exception as exc:
                return self._json({"error": f"库文件结构损坏：{exc}"}, 400)
            return self._json({
                "ok": True,
                "name": str(meta.get("name") or ""),
                "key_created_at": str(meta.get("key_created_at") or ""),
                "has_keyfile": bool(meta.get("fwrap")),
                "keyfile_created_at": str(meta.get("fwrap_created_at") or ""),
                "size": len(blob),
            })

        if path == "/api/import_vault_merge":
            # 把另一份库（手机库、旧备份）的数据并进当前库：跨库配对 + 两阶段落地，
            # 失败时当前库原样不动。外来容器只在内存里开，不落盘。
            key = self._require_key()
            if key is None:
                return
            try:
                blob = base64.b64decode(str(body.get("data") or ""), validate=True)
            except Exception:
                return self._json({"error": "文件内容读不出来"}, 400)
            if not blob.startswith(b"PWGRAPH_VAULT_V1"):
                return self._json({"error": "这不是 pwgraph 的加密库文件"}, 400)
            try:
                header_meta, nonce, ct = VaultRepository._parse_pwv1_bytes(blob)
            except Exception as exc:
                return self._json({"error": f"库文件结构损坏：{exc}"}, 400)

            import security as _security
            from sync_apply import (ApplyFailed, DigestMismatch, PlanNotReady,
                                    commit_staged, stage_apply)
            from sync_crossvault import merge_cross_vault
            from sync_merge import derive_key as derive_foreign_key
            from sync_merge import read_view_con
            from sync_protocol import build_override_plan

            # ① 先用当前会话钥匙试；② 解不开再按文件头 salt/kdf_n 用用户给的主密码派生。
            sqlite_bytes = None
            foreign_key = None
            try:
                sqlite_bytes = _security.AESGCM(key).decrypt(nonce, ct, b"PWGRAPH_VAULT_V1")
                foreign_key = key
            except Exception:
                sqlite_bytes = None
            if sqlite_bytes is None:
                password = str(body.get("password") or "")
                if password:
                    try:
                        cand = derive_foreign_key(header_meta, password)
                    except Exception:
                        cand = None
                    if cand is not None:
                        try:
                            sqlite_bytes = _security.AESGCM(cand).decrypt(
                                nonce, ct, b"PWGRAPH_VAULT_V1")
                            foreign_key = cand
                        except Exception:
                            sqlite_bytes = None
            if sqlite_bytes is None or foreign_key is None:
                return self._json(
                    {"error": "这个库文件的钥匙和当前主密码不同，请输入那个库的主密码"}, 401)

            con = sqlite3.connect(":memory:")
            try:
                con.deserialize(VaultRepository._normalize_sqlite_bytes(sqlite_bytes))
                con.row_factory = sqlite3.Row
                foreign_view = read_view_con(con, foreign_key, "外来库")
            except Exception as exc:
                return self._json({"error": f"这个库文件读不出来：{exc}"}, 400)
            finally:
                con.close()

            # 外来库用的是另一把钥匙时，密文要换成当前钥匙的，否则并进来也解不开。
            if foreign_key != key:
                try:
                    for acc in foreign_view.accounts.values():
                        for attr in ("password_enc", "totp_enc", "custom_fields_enc"):
                            enc = getattr(acc, attr) or ""
                            if enc:
                                setattr(acc, attr, encrypt(key, decrypt(foreign_key, enc)))
                    for hist in foreign_view.history.values():
                        if hist.password_enc:
                            hist.password_enc = encrypt(key, decrypt(foreign_key, hist.password_enc))
                except Exception:
                    return self._json(
                        {"error": "外来库里的密文解不开，已中止合并（当前库未改动）"}, 400)

            with REPO._io_lock:
                if REPO._mem_con is None:
                    return self._json({"error": "locked"}, 401)
                local_view = read_view_con(REPO._mem_con, key, "current")

            merged = merge_cross_vault(local_view, foreign_view)
            plan = build_override_plan(local_view, merged["view"],
                                       base_sync_id=None, target_sync_id=None)
            plan["meta_ops"] = {"vault_id": local_view.vault_id}
            try:
                staged = stage_apply(plan, REPO.db_path, key)
            except (PlanNotReady, DigestMismatch, ApplyFailed) as exc:
                return self._json({"error": f"暂存校验未通过，当前库原样未动：{exc}"}, 500)
            except Exception as exc:
                return self._json({"error": f"合并失败，当前库原样未动：{exc}"}, 500)
            if not staged.get("skipped"):
                try:
                    commit_staged(staged["staged_path"], REPO.db_path)
                except Exception as exc:
                    return self._json({"error": f"提交失败，当前库原样未动：{exc}"}, 500)
                # 正式库已换文件：内存实例要按新文件重挂，否则页面看到的还是旧数据
                REPO.close_vault()
                REPO.open_vault(key)
            stats = merged["stats"]
            return self._json({
                "ok": True,
                "stats": stats,
                "accounts": int(stats.get("accounts_total") or 0),
            })


        if path == "/api/keyfile_create":
            # 1.4.0 起不再签发旧版（v1，对称密钥）密钥文件。
            # 这类文件改密后必然失效，而我们无法替它重包（手上只有文件里的对称密钥的哈希形态）；
            # 继续签发只会源源不断地造出「下次改密就成废纸」的东西。
            # 旧文件仍然能用（/api/unlock_file 认 v1），只是不能再造新的。
            return self._json({
                "error": "旧版密钥文件已停止签发，请用「救援密钥」生成新版（改主密码后仍然有效）",
                "code": "v1_keyfile_retired",
            }, 410)

        if path == "/api/kf_list":
            if self._require_key() is None:
                return
            entries = REPO.list_kf_entries()
            with REPO.connect() as con:
                has_v1 = REPO.get_meta(con, "fwrap") is not None
                v1_at = REPO.get_meta(con, "fwrap_created_at") or ""
                v1_epoch = (REPO.get_meta(con, "fwrap_key_epoch") or "").strip()
                epoch = (REPO.get_meta(con, "key_epoch") or "1").strip()
            return self._json({
                "ok": True,
                "max": kf.KF_MAX,
                "entries": [
                    {"pub": e["pub"], "label": e["label"], "created_at": e["created_at"]}
                    for e in entries
                ],
                "v1": {
                    "present": has_v1,
                    "created_at": v1_at,
                    "stale": bool(has_v1 and v1_epoch and v1_epoch != epoch),
                },
            })

        if path == "/api/kf_create":
            key = self._require_key()
            if key is None:
                return
            # 只认主密码，不认 PIN：生成救援密钥等于给库开一道永久后门，
            # 被人瞄到的 4 位 PIN 不能换来这把后门。
            ok, err_code, err_body = _verify_master_password(str(body.get("password") or ""))
            if not ok:
                return self._json(err_body, err_code)
            label = str(body.get("label") or "").strip()[:40]
            touch_activity()
            with REPO.connect() as con:
                salt = REPO.get_meta(con, "salt") or ""
                check = REPO.get_meta(con, "check") or ""
                existing = kf.parse_kf_entries(REPO.get_meta(con, "kf_entries"))
            if len(existing) >= kf.KF_MAX:
                return self._json(
                    {"error": f"最多登记 {kf.KF_MAX} 把救援密钥，请先移除不再使用的"}, 400
                )
            priv, pub = kf.generate_keypair()
            try:
                box = kf.seal_master_key(key, pub, salt, check)
            except kf.KeyfileError as exc:
                return self._json({"error": f"封装失败：{exc}"}, 500)
            pub_b64 = base64.b64encode(pub).decode("ascii")
            try:
                entries = REPO.add_kf_entry(
                    pub_b64, base64.b64encode(box).decode("ascii"), label
                )
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({
                "ok": True,
                "content": kf.format_keyfile_v2(priv),
                "pub": pub_b64,
                "label": label,
                "count": len(entries),
                "max": kf.KF_MAX,
            })

        if path == "/api/kf_delete":
            key = self._require_key()
            if key is None:
                return
            # 删除只认主密码，不接受简易 PIN：PIN 被瞄一眼就没了，不能拿它毁掉最后找回手段。
            pw = str(body.get("password") or "")
            ok, err_code, err_body = _verify_master_password(pw)
            if not ok:
                return self._json(err_body, err_code)
            pub_b64 = str(body.get("pub") or "").strip()
            if not pub_b64:
                return self._json({"error": "缺少要移除的密钥"}, 400)
            entries = REPO.list_kf_entries()
            if not any(e["pub"] == pub_b64 for e in entries):
                return self._json({"error": "这把密钥不在清单里"}, 404)
            touch_activity()
            # 关键一步：只删公钥不够。小偷拿着丢掉的 U 盘 + 一份删除前的旧备份，
            # 能解出旧主钥匙；若库不换钥匙，他照样能开「已经删掉他那把钥匙的新库」。
            # 这里本来就要输主密码，顺手换盐值重派生、全库重加密，把这条路堵死。
            new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
            new_key = derive(pw, new_salt, n=SCRYPT_N_STRONG)
            left = [e for e in entries if e["pub"] != pub_b64]
            meta_updates = {
                "salt": new_salt,
                "kdf_n": str(SCRYPT_N_STRONG),
                "check": encrypt(new_key, "vault-ok"),
                # 新清单和盐值一起交给 reencrypt_all：删名单与换钥匙在同一个事务里落地，
                # 不会出现「密钥已删但库没换钥匙」的半截状态。
                # kf_sealed_salt / kf_sealed_check 由 reencrypt_all 独占维护，调用方不碰。
                "kf_entries": kf.serialize_kf_entries(left),
            }
            # 换钥匙后旧快捷密码的包裹体（wrap 包的是旧主钥匙）就失效了。
            # 此时手里只有主密码、没有 PIN，无法重包，只能一并清掉，
            # 让界面提示用户重新设置快捷密码（比留一个「输对 PIN 却报错」的残骸好）。
            try:
                changed, sync_ok = _rekey_everything(
                    key, new_key, meta_updates,
                    delete_meta_keys=("qsalt", "wrap", "qver", "qenv"),
                )
            except Exception as exc:
                return self._json({"error": f"移除失败，原库未受影响：{exc}"}, 500)
            with REPO.connect() as con:
                has_v1 = REPO.get_meta(con, "fwrap") is not None
            session = _set_unlocked_state(new_key)
            return self._json({
                "ok": True,
                "reencrypted": changed,
                "remaining": len(REPO.list_kf_entries()),
                # 换钥匙后旧快捷密码无法重包，已被清掉，界面要提示重设
                "quick_disabled": True,
                "sync_repair_needed": not sync_ok,
                # 旧版密钥文件（v1）没拿到文件本体，无法重封：轮换盐值后它只对旧备份有效
                "v1_stale": has_v1,
            }, extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/export":
            key = self._require_key()
            if key is None:
                return
            ok, err_code, err_body = _verify_stepup_password(str(body.get("password") or ""), key)
            if not ok:
                return self._json(err_body, err_code)
            touch_activity()
            return self._json(REPO.export_plain(key))

        if path == "/api/clipboard_copy":
            if self._require_key() is None:
                return
            text = body.get("text")
            if not isinstance(text, str):
                return self._json({"error": "文本格式无效"}, 400)
            if len(text) > 65536:
                return self._json({"error": "复制内容过长"}, 400)
            sensitive = bool(body.get("sensitive", True))
            raw_ttl = body.get("ttl")
            if raw_ttl is None:
                ttl = 30
            else:
                try:
                    parsed_ttl = int(raw_ttl)
                except (TypeError, ValueError):
                    parsed_ttl = 30
                # ttl <= 0 表示「保留防历史标记但关闭定时自动清空」（如密码生成器，避免输入时丢失）；锁库仍清除
                ttl = 0 if parsed_ttl <= 0 else max(5, min(300, parsed_ttl))
            if not _win32_set_clipboard(text, exclude_history=sensitive):
                return self._json({"ok": False, "native": False})
            if sensitive and text:
                digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
                with _CLIP_LOCK:
                    _CLIPBOARD["sha256"] = digest
                    _CLIPBOARD["clear_at"] = (time.time() + ttl) if ttl > 0 else 0.0
            else:
                with _CLIP_LOCK:
                    _CLIPBOARD["sha256"] = ""
                    _CLIPBOARD["clear_at"] = 0.0
            return self._json({"ok": True, "native": True})

        if path == "/api/clipboard_clear":
            _clear_sensitive_clipboard()
            return self._json({"ok": True})

        if path == "/api/keyfile_disable":
            key = self._require_key()
            if key is None:
                return
            with REPO.connect() as con:
                fwrap = REPO.get_meta(con, "fwrap")
                fwrap_epoch = (REPO.get_meta(con, "fwrap_key_epoch") or "").strip()
                epoch = (REPO.get_meta(con, "key_epoch") or "1").strip()
            if fwrap is None:
                return self._json({"ok": True})  # 本来就没有，幂等返回
            # 停用一把「还能开当前库」的密钥，等于作废一把钥匙：只删记录不换钥匙的话，
            # 丢失的 U 盘 + 停用前的旧备份仍能解出旧主钥匙，直接开停用后的库。
            # 世代号缺失的老记录按当代处理（保守）。
            needs_rotate = fwrap_epoch in ("", epoch)
            pw = str(body.get("password") or "")
            # 停用是「拆掉最后找回手段」：一律验主密码。
            # 旧的「给密钥文件当凭证」那条已废——已过期的旧文件本来就不该再有任何权限。
            ok, err_code, err_body = _verify_master_password(pw)
            if not ok:
                return self._json(err_body, err_code)
            touch_activity()
            if needs_rotate:
                new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
                new_key = derive(pw, new_salt, n=SCRYPT_N_STRONG)
                meta_updates = {
                    "salt": new_salt,
                    "kdf_n": str(SCRYPT_N_STRONG),
                    "check": encrypt(new_key, "vault-ok"),
                }
                try:
                    _changed, sync_ok = _rekey_everything(
                        key, new_key, meta_updates,
                        delete_fwrap=True,
                        delete_meta_keys=("qsalt", "wrap", "qver", "qenv"),
                    )
                except Exception as exc:
                    return self._json({"error": f"停用失败，原库未受影响：{exc}"}, 500)
                session = _set_unlocked_state(new_key)
                return self._json({"ok": True, "rotated": True, "quick_disabled": True,
                                   "sync_repair_needed": not sync_ok},
                                  extra_headers={"Set-Cookie": _session_cookie_header(session)})
            with REPO.connect() as con:
                REPO.delete_meta(con, "fwrap")
                REPO.delete_meta(con, "fwrap_created_at")
                REPO.delete_meta(con, "fwrap_key_epoch")
            return self._json({"ok": True, "rotated": False})

        if path == "/api/unlock_file":
            wait = RATE_LIMITER.check()
            if wait > 0:
                return self._json({"error": f"尝试次数过多，请 {wait} 秒后再试"}, 429)
            data = (body.get("data") or "").strip()
            try:
                version, raw32 = kf.parse_keyfile(data)
            except kf.KeyfileError:
                return self._json({"error": "密钥文件格式不对"}, 400)
            if version == "v2":
                mk, why = _kf_v2_master_key(raw32)
            else:
                with REPO.connect() as con:
                    if REPO.get_meta(con, "fwrap") is None:
                        return self._json(
                            {"error": "这是旧版（v1）密钥文件，当前库没有登记过它"}, 400
                        )
                pair = _keyfile_master_key(base64.b64encode(raw32).decode("ascii"))
                mk = pair[1] if pair else None
                why = "seal_mismatch"
            if mk is None:
                RATE_LIMITER.record_failure()
                return self._json({"error": _kf_error_text(why, version)}, 401)
            open_err = _open_vault_for_unlock(mk)
            if open_err:
                return self._json({"error": open_err}, 500)
            RATE_LIMITER.record_success()
            session = _set_unlocked_state(mk, "keyfile")
            _stamp_boot()
            committed = 0  # 暂存不再自动入库
            return self._json({"ok": True, "mode": "keyfile", "pending_committed": committed},
                              extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/reset_by_keyfile":
            wait = RATE_LIMITER.check()
            if wait > 0:
                return self._json({"error": f"尝试次数过多，请 {wait} 秒后再试"}, 429)
            data = (body.get("data") or "").strip()
            new_master = normalize_password((body.get("new_master") or "").strip())
            new_quick = normalize_password((body.get("new_quick") or "").strip())
            if len(new_master) < 8:
                return self._json({"error": "新主密码至少 8 位"}, 400)
            if len(new_quick) < 4:
                return self._json({"error": "新简易密码至少 4 位"}, 400)
            if new_master == new_quick:
                return self._json({"error": "简易密码不能和主密码一样"}, 400)
            try:
                version, raw32 = kf.parse_keyfile(data)
            except kf.KeyfileError:
                return self._json({"error": "密钥文件格式不对"}, 400)

            with REPO.connect() as con:
                fwrap = REPO.get_meta(con, "fwrap")
                check = REPO.get_meta(con, "check")
                old_pos = parse_positions(REPO.get_meta(con, "hint_positions"))
            if version == "v2":
                old_key, why = _kf_v2_master_key(raw32)
                if old_key is None:
                    RATE_LIMITER.record_failure()
                    return self._json({"error": _kf_error_text(why, "v2")}, 401)
                k = None
            else:
                if not fwrap:
                    return self._json({"error": "没有可用的密钥文件"}, 400)
                try:
                    old_key = base64.b64decode(decrypt(raw32, fwrap))
                    if decrypt(old_key, check) != "vault-ok":
                        raise ValueError
                except Exception:
                    RATE_LIMITER.record_failure()
                    return self._json({"error": "密钥文件不对或已作废"}, 401)
                k = raw32
            RATE_LIMITER.record_success()

            open_err = _open_vault_for_unlock(old_key)
            if open_err:
                return self._json({"error": open_err}, 500)

            new_salt = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
            new_key = derive(new_master, new_salt, n=SCRYPT_N_STRONG)
            env_now = _env_hash()
            env_secret = _env_secret()
            meta_updates = {
                "salt": new_salt,
                "kdf_n": str(SCRYPT_N_STRONG),
                "check": encrypt(new_key, "vault-ok"),
            }
            if k is not None:
                # 旧版对称密钥文件：重置后用它把新主钥匙重新包一遍，让它继续可用。
                # 新版（v2）不需要这一步：reencrypt_all 会用公钥自动重封 kf_entries。
                meta_updates["fwrap"] = encrypt(k, base64.b64encode(new_key).decode("ascii"))
            delete_meta_keys: list[str] = ["hint", "hint_positions"]
            quick_bound = _apply_quick_wrap_meta(meta_updates, delete_meta_keys, new_quick, new_key, env_now, env_secret)
            try:
                changed, sync_ok = _rekey_everything(
                    old_key,
                    new_key,
                    meta_updates,
                    delete_fwrap=False,
                    delete_meta_keys=tuple(delete_meta_keys),
                )
            except Exception as exc:
                return self._json({"error": f"重置失败，原库未受影响：{exc}"}, 500)

            session = _set_unlocked_state(new_key)
            _stamp_boot()
            committed = 0  # 暂存不再自动入库
            return self._json({
                "ok": True,
                "hint": "",
                "quick_disabled": not quick_bound,
                "reencrypted": changed,
                "sync_repair_needed": not sync_ok,
                "pending_committed": committed,
            }, extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/sync/start":
            key = self._require_key()
            if key is None:
                return
            srv = _sync_server()
            if not srv.is_running():
                # 没配对过就走配对；配对过就直接开同步模式（mTLS）
                mode = "sync" if srv._store.peer() else "pairing"
                try:
                    srv.start(mode, port=0)
                except Exception as exc:
                    return self._json({"error": str(exc)}, 500)
            return self._json(_sync_console())

        if path == "/api/sync/stop":
            if self._require_key() is None:
                return
            _sync_server().stop()
            return self._json(_sync_console())

        if path == "/api/sync/unpair":
            # 解除配对必须真清掉本机记着的对端。只停监听不够：下次「开始同步」
            # 还会按旧记录走同步模式（mTLS 只信那台旧手机的证书），
            # 手机重装/升级后换了证书就永远握手失败，表现为「扫码连不上」。
            if self._require_key() is None:
                return
            srv = _sync_server()
            srv.stop()
            srv._store.clear_peer()
            srv._store.clear_pair_key()
            return self._json(_sync_console())

        if path == "/api/sync/pair_approve":
            if self._require_key() is None:
                return
            ok = _sync_server().approve_pairing()
            return self._json({"ok": ok, **_sync_console()})

        if path == "/api/sync/pair_reject":
            if self._require_key() is None:
                return
            _sync_server().reject_pairing()
            return self._json(_sync_console())

        if path == "/api/sync/decide":
            if self._require_key() is None:
                return
            from sync_protocol import ProtocolError
            try:
                _sync_server().submit_decision(
                    str(body.get("kind") or ""),
                    str(body.get("choice") or ""),
                    str(body.get("password") or ""),
                )
            except ProtocolError as exc:
                return self._json({"error": str(exc), "code": exc.code}, 400)
            except Exception as exc:
                return self._json({"error": str(exc)}, 500)
            return self._json(_sync_console())

        if path == "/api/sync/resolve":
            if self._require_key() is None:
                return
            ok = _sync_server().submit_resolutions(body.get("choices") or {})
            return self._json({"ok": ok, **_sync_console()})

        if path == "/api/sync/cancel":
            if self._require_key() is None:
                return
            srv = _sync_server()
            try:
                srv._sync_discard({}, None)   # 作废暂存，双端零改动
            except Exception:
                pass
            srv.stop()
            return self._json(_sync_console())

        if path == "/api/shutdown":
            with _LOCK:
                pending_cnt = len(PENDING)
            if pending_cnt > 0:
                return self._json({"error": f"还有 {pending_cnt} 条暂存账号没写入库，先输密码解锁保存"}, 400)
            _clear_sensitive_clipboard()
            with _LOCK:
                CLIENTS.clear()
            SHUTDOWN_AT["t"] = time.time() + 1.5
            return self._json({"ok": True})

        if path == "/api/lock":
            with _LOCK:
                _clear_key_state()
            return self._json({"ok": True}, extra_headers={"Set-Cookie": _session_cookie_header(None)})

        if path == "/api/preferences":
            key = self._require_key()
            if key is None:
                return
            if "privacy_mask_config" in body:
                try:
                    REPO.save_privacy_mask_config(key, body.get("privacy_mask_config"))
                except ValueError as exc:
                    return self._json({"error": str(exc)}, 400)
            with REPO.connect() as con:
                if "name" in body:
                    REPO.set_meta(con, "name", str(body.get("name") or "").strip())
                if "auto_lock_minutes" in body:
                    try:
                        mins = max(0, min(240, int(body["auto_lock_minutes"])))
                    except (TypeError, ValueError):
                        return self._json({"error": "自动锁定时间格式无效"}, 400)
                    REPO.set_meta(con, "auto_lock_minutes", str(mins))
                if "boot_lock" in body:
                    REPO.set_meta(con, "boot_lock", "1" if body.get("boot_lock") else "0")
                boot_lock_saved = (REPO.get_meta(con, "boot_lock") or "") == "1"
                pm_saved = REPO._read_privacy_mask_config_con(con)
            return self._json({
                "ok": True,
                "auto_lock_minutes": _get_auto_lock_minutes(),
                "boot_lock": boot_lock_saved,
                "privacy_mask_config": pm_saved,
            })

        if path == "/api/account":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = REPO.save_account(key, body)
            except LookupError as exc:
                return self._json({"error": str(exc)}, 404)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, "id": aid})

        if path == "/api/account_update_credential":
            key = self._require_key()
            if key is None:
                return
            try:
                res = REPO.update_account_credential(key, body)
            except LookupError as exc:
                return self._json({"error": str(exc)}, 404)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json(res)

        if path == "/api/recovery_codes":
            key = self._require_key()
            if key is None:
                return
            try:
                aid = int(body.get("account_id"))
            except (TypeError, ValueError):
                return self._json({"error": "缺少有效账号 id"}, 400)
            raw_codes = body.get("codes")
            if not isinstance(raw_codes, list):
                return self._json({"error": "备用验证码列表格式无效"}, 400)
            try:
                saved = REPO.save_recovery_codes(key, aid, raw_codes)
            except LookupError as exc:
                return self._json({"error": str(exc)}, 404)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, "codes": saved})

        if path == "/api/account_pin":
            if self._require_key() is None:
                return
            try:
                aid = int(body.get("id"))
            except (TypeError, ValueError):
                return self._json({"error": "缺少有效账号 id"}, 400)
            if not REPO.pin_account(aid, bool(body.get("pinned"))):
                return self._json({"error": "账号不存在"}, 404)
            return self._json({"ok": True})

        if path == "/api/category_create":
            key = self._require_key()
            if key is None:
                return
            try:
                name = REPO.create_category(key, body.get("name"))
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, "name": name})

        if path == "/api/category_rename":
            key = self._require_key()
            if key is None:
                return
            try:
                res = REPO.rename_category(key, body.get("old_name"), body.get("new_name"))
            except LookupError as exc:
                return self._json({"error": str(exc)}, 404)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, **res})

        if path == "/api/category_delete":
            key = self._require_key()
            if key is None:
                return
            try:
                res = REPO.delete_category(key, body.get("name"))
            except LookupError as exc:
                return self._json({"error": str(exc)}, 404)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, **res})

        if path == "/api/category_reorder":
            key = self._require_key()
            if key is None:
                return
            try:
                order = REPO.reorder_categories(
                    key,
                    body.get("order"),
                    body.get("uncategorized_index"),
                )
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, "order": order})

        if path == "/api/accounts_batch_category":
            key = self._require_key()
            if key is None:
                return
            try:
                res = REPO.batch_set_category(
                    key,
                    body.get("account_ids"),
                    body.get("category"),
                )
            except LookupError as exc:
                return self._json({"error": str(exc)}, 404)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, **res})

        if path == "/api/quick_add":
            platform = _as_str(body.get("platform"))
            if not platform:
                return self._json({"error": "平台名不能为空"}, 400)
            if len(platform) > 200:
                return self._json({"error": "平台名过长（上限 200 字）"}, 400)
            with _LOCK:
                if len(PENDING) >= PENDING_LIMIT:
                    return self._json({"error": f"暂存区已满（{PENDING_LIMIT} 条），请先解锁入库"}, 429)
                _PENDING_SEQ += 1
                PENDING.append({
                    "_pid": _PENDING_SEQ,
                    "platform": platform,
                    **_clean_pending_fields(body),
                    "created_at": datetime.date.today().isoformat(),
                })
                n = len(PENDING)
            return self._json({"ok": True, "pending": n})

        if path == "/api/quick_add_batch":
            # 批量写入仍是“未认证 → 待确认区”，与单条完全同一条路；风险只在入库那一步，而那里有人工闸门。
            items = body.get("items") if isinstance(body, dict) else body
            if not isinstance(items, list):
                return self._json({"error": "需要一个数组，或用 {\"items\": [...]} 包裹"}, 400)
            if len(items) > PENDING_BATCH_MAX:
                return self._json({"error": f"单次最多 {PENDING_BATCH_MAX} 条，本次 {len(items)} 条"}, 400)
            added = 0
            skipped = 0
            today = datetime.date.today().isoformat()
            with _LOCK:
                for raw in items:
                    platform = _pending_platform(raw)
                    if not platform or len(PENDING) >= PENDING_LIMIT:
                        skipped += 1
                        continue
                    _PENDING_SEQ += 1
                    PENDING.append({
                        "_pid": _PENDING_SEQ,
                        "platform": platform,
                        **_clean_pending_fields(raw),
                        "created_at": today,
                    })
                    added += 1
                n = len(PENDING)
            return self._json({"ok": True, "added": added, "skipped": skipped, "pending": n})

        if path == "/api/pending_commit":
            key = self._require_key()
            if key is None:
                return
            committed = commit_pending_items(key, body.get("indexes"))
            with _LOCK:
                left = len(PENDING)
            return self._json({"ok": True, "committed": committed, "left": left})

        if path == "/api/pending_discard":
            if self._require_key() is None:
                return
            indexes = body.get("indexes")
            with _LOCK:
                if indexes is None:
                    PENDING = []
                else:
                    try:
                        drop = {int(i) for i in indexes}
                    except (TypeError, ValueError):
                        drop = set()
                    PENDING = [x for i, x in enumerate(PENDING) if i not in drop]
                left = len(PENDING)
            return self._json({"ok": True, "left": left})

        if path == "/api/account_delete":
            if self._require_key() is None:
                return
            REPO.delete_account(body.get("id"))
            return self._json({"ok": True})

        if path == "/api/identity":
            if self._require_key() is None:
                return
            try:
                iid = REPO.save_identity(body)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, "id": iid})

        if path == "/api/identity_delete":
            if self._require_key() is None:
                return
            REPO.delete_identity(body.get("id"))
            return self._json({"ok": True})

        if path == "/api/link":
            if self._require_key() is None:
                return
            aid, iid = body.get("account_id"), body.get("identity_id")
            if not aid or not iid:
                return self._json({"error": "缺少参数"}, 400)
            REPO.link(aid, iid, body.get("relation") or "bound")
            return self._json({"ok": True})

        if path == "/api/unlink":
            if self._require_key() is None:
                return
            aid, iid = body.get("account_id"), body.get("identity_id")
            REPO.unlink(aid, iid)
            return self._json({"ok": True})

        if path == "/api/attachment/upload":
            key = self._require_key()
            if key is None:
                return
            try:
                account_id = int(body.get("account_id"))
            except (TypeError, ValueError):
                return self._json({"error": "缺少账号 id"}, 400)
            try:
                raw = base64.b64decode(str(body.get("data") or ""), validate=True)
            except Exception:
                return self._json({"error": "附件内容不是合法的 base64"}, 400)
            try:
                res = REPO.add_attachment(
                    key, account_id,
                    str(body.get("name") or ""),
                    str(body.get("mime") or ""),
                    raw,
                )
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, **res})

        if path == "/api/attachment/delete":
            if self._require_key() is None:
                return
            try:
                attachment_id = int(body.get("id"))
            except (TypeError, ValueError):
                return self._json({"error": "缺少附件 id"}, 400)
            return self._json({"ok": REPO.delete_attachment(attachment_id)})

        if path == "/api/history_rollback":
            if self._require_key() is None:
                return
            try:
                aid = int(body.get("account_id"))
                hid = int(body.get("history_id"))
            except (TypeError, ValueError):
                return self._json({"error": "参数不完整"}, 400)
            try:
                REPO.rollback_password_history(aid, hid)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True})

        if path == "/api/history_delete":
            if self._require_key() is None:
                return
            REPO.delete_history(
                history_id=body.get("id"),
                account_id=body.get("account_id"),
            )
            return self._json({"ok": True})

        if path == "/api/breach_check/start":
            if self._require_key() is None:
                return
            groups = _collect_breach_targets()
            result = BREACH.start(groups)
            if result.get("error") == "running":
                return self._json({"error": "已有泄露检测在进行中"}, 409)
            if result.get("error") == "empty":
                return self._json({"error": "库里没有可检测的密码"}, 400)
            return self._json(result)

        if path == "/api/breach_check/cancel":
            if self._require_key() is None:
                return
            return self._json(BREACH.cancel())

        if path == "/api/generate_password":
            if self._require_key() is None:
                return
            pw = generate_password(
                length=body.get("length", 16),
                upper=body.get("upper", True),
                lower=body.get("lower", True),
                digits=body.get("digits", True),
                symbols=body.get("symbols", True),
                exclude_ambiguous=body.get("exclude_ambiguous", True),
                mode=body.get("mode", "random"),
                segments=body.get("segments", 4),
            )
            return self._json({"password": pw, "eval": evaluate_password(pw)})

        if path == "/api/evaluate_password":
            if self._require_key() is None:
                return
            pw = body.get("password") or ""
            return self._json(evaluate_password(pw))

        if path == "/api/totp_preview":
            # 临时验码：不落盘、不写日志，只做一次 RFC 6238 计算
            if self._require_key() is None:
                return
            raw = str(body.get("secret") or "")
            if len(raw) > 4096:
                return self._json({"error": "密钥输入过长"}, 400)
            try:
                meta = parse_totp_secret(raw)
                res = generate_totp(raw)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            res.update({
                "ok": True,
                "issuer": meta["issuer"],
                "label": meta["label"],
                "secret": meta["secret"],
            })
            return self._json(res)

        if path == "/api/import":
            key = self._require_key()
            if key is None:
                return
            try:
                stats = REPO.import_plain(
                    key,
                    body.get("data"),
                    mode=(body.get("mode") or "merge").strip(),
                )
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, **stats})

        if path == "/api/trash/restore":
            if self._require_key() is None:
                return
            try:
                trash_id = int(body.get("id"))
            except (TypeError, ValueError):
                return self._json({"error": "缺少回收站条目 id"}, 400)
            try:
                result = REPO.restore_trash(trash_id)
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            return self._json({"ok": True, **result})

        if path == "/api/trash/purge":
            if self._require_key() is None:
                return
            raw_id = body.get("id")
            if raw_id is None:
                count = REPO.purge_trash()
            else:
                try:
                    count = REPO.purge_trash(int(raw_id))
                except (TypeError, ValueError):
                    return self._json({"error": "id 无效"}, 400)
            return self._json({"ok": True, "purged": count})

        if path == "/api/import_file/preview":
            if self._require_key() is None:
                return
            try:
                result = importer.parse_export(
                    str(body.get("filename") or ""), body.get("content") or ""
                )
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            preview = [
                {
                    "platform": item.platform,
                    "username": item.username,
                    "url": item.url,
                    "category": item.category,
                    "has_password": bool(item.password),
                    "has_totp": bool(item.totp),
                }
                for item in result.items[:20]
            ]
            return self._json({"ok": True, **result.summary(), "preview": preview})

        if path == "/api/import_file/apply":
            key = self._require_key()
            if key is None:
                return
            try:
                result = importer.parse_export(
                    str(body.get("filename") or ""), body.get("content") or ""
                )
            except ValueError as exc:
                return self._json({"error": str(exc)}, 400)
            if len(result.items) > 500:
                # 每条都要全库序列化一次，整库越大越慢；过千条在 Windows 上容易被云盘/杀软拖成分钟级
                return self._json(
                    {"error": f"单次最多导入 500 条，本次 {len(result.items)} 条，请拆分后再导"}, 400
                )
            stats = _apply_import_items(key, result.items)
            return self._json({"ok": True, **stats, "format": result.fmt})

        if path == "/api/sync/pick_dir":
            if self._require_key() is None:
                return
            picked = _pick_folder_dialog(_load_sync_dir())
            return self._json({"ok": True, "path": picked or "", "canceled": not bool(picked)})

        if path == "/api/sync/config":
            key = self._require_key()
            if key is None:
                return
            raw_dir = str(body.get("sync_dir") or "").strip()
            if not raw_dir:
                _save_sync_dir("")
                return self._json({"ok": True, "status": _build_sync_status(key)})
            abs_dir = os.path.abspath(raw_dir)
            db_dir = os.path.dirname(os.path.abspath(DB_PATH))
            if os.path.normcase(abs_dir) == os.path.normcase(db_dir):
                return self._json({"error": "同步目录不能与本地库所在目录相同"}, 400)
            try:
                os.makedirs(abs_dir, exist_ok=True)
            except OSError as exc:
                return self._json({"error": f"同步目录无法访问或创建失败：{exc}"}, 400)
            _save_sync_dir(abs_dir)
            return self._json({"ok": True, "status": _build_sync_status(key)})

        if path == "/api/sync/push":
            key = self._require_key()
            if key is None:
                return
            sync_dir = _load_sync_dir()
            if not sync_dir:
                return self._json({"error": "尚未配置云盘同步目录"}, 400)
            try:
                os.makedirs(sync_dir, exist_ok=True)
            except OSError as exc:
                return self._json({"error": f"同步目录不可用：{exc}"}, 400)
            REPO.ensure_revision(key)
            st = _build_sync_status(key)
            rel = st["relation"]
            force = bool(body.get("force"))
            if rel == "in_sync" and not force:
                return self._json({"ok": True, "skipped": True, "message": "本机与云端已是同一版本，无需重复上传", "status": st})
            if rel in ("cloud_newer", "diverged", "cloud_different_key", "cloud_corrupted") and not force:
                msg_map = {
                    "cloud_newer": "云端版本比本机更新，直接上传会覆盖云端新改动",
                    "diverged": "本机与云端各自有独立修改，直接上传会覆盖云端记录",
                    "cloud_different_key": "云端现有备份使用了不同的主密码，请确认是否覆盖",
                    "cloud_corrupted": "云端现有备份无法识别或已损坏，请确认是否覆盖",
                }
                return self._json({
                    "error": msg_map[rel],
                    "code": "freshness_conflict",
                    "relation": rel,
                    "status": st,
                }, 409)
            sync_file = os.path.join(sync_dir, _SYNC_FILENAME)
            if os.path.isfile(sync_file):
                try:
                    with open(sync_file, "rb") as f:
                        _archive_sync_history(f.read(), prefix="pwgraph")
                except OSError as exc:
                    return self._json({
                        "error": f"无法创建本机回滚快照，已取消本次上传：{exc}",
                        "code": "archive_failed",
                    }, 507)
            blob = REPO.backup_sqlite_bytes()
            _atomic_write_sync_file(sync_file, blob)
            return self._json({"ok": True, "skipped": False, "status": _build_sync_status(key)})

        if path == "/api/sync/pull":
            key = self._require_key()
            if key is None:
                return
            sync_dir = _load_sync_dir()
            if not sync_dir:
                return self._json({"error": "尚未配置云盘同步目录"}, 400)
            sync_file = os.path.join(sync_dir, _SYNC_FILENAME)
            if not os.path.isfile(sync_file):
                return self._json({"error": "云端同步目录中还没有备份文件"}, 404)
            with open(sync_file, "rb") as f:
                raw = f.read()
            cloud_pw = str(body.get("cloud_password") or "")
            try:
                cloud_sum, restored_key = VaultRepository.inspect_pwv1_bytes(
                    raw, key=key, password=cloud_pw or None
                )
            except PermissionError:
                return self._json({
                    "error": "云端备份使用了不同的主密码，请输入该备份的主密码进行验证",
                    "code": "cloud_different_key",
                }, 422)
            except ValueError as exc:
                return self._json({
                    "error": f"云端备份文件损坏或尚未同步完整，已拒绝恢复：{exc}",
                    "code": "cloud_corrupted",
                }, 400)

            local = REPO.inspect_local_summary(key)
            rel = VaultRepository.compare_freshness(local, cloud_sum)
            force = bool(body.get("force"))
            if rel == "in_sync" and not force:
                return self._json({
                    "ok": True,
                    "skipped": True,
                    "message": "本机已是最新版本，无需恢复",
                    "status": _build_sync_status(key),
                })
            if rel in ("local_newer", "diverged") and not force:
                msg = (
                    "本机版本比云端更新，直接恢复会丢失本机未备份的新改动"
                    if rel == "local_newer"
                    else "本机与云端各自有独立修改，直接恢复会覆盖本机记录"
                )
                return self._json({
                    "error": msg,
                    "code": "freshness_conflict",
                    "relation": rel,
                    "status": {
                        "sync_dir": sync_dir,
                        "relation": rel,
                        "needs_backup": True,
                        "local": _public_summary(local),
                        "cloud": {**_public_summary(cloud_sum), "file_size": len(raw)},
                        "history_count": _count_sync_history(),
                    },
                }, 409)

            try:
                _archive_sync_history(REPO.backup_sqlite_bytes(), prefix="before-restore")
            except OSError as exc:
                return self._json({
                    "error": f"无法创建本机回滚快照，已取消本次恢复：{exc}",
                    "code": "archive_failed",
                }, 507)
            REPO.replace_with_pwv1_bytes(raw, restored_key)
            with _LOCK:
                STATE["key"] = restored_key
            return self._json({"ok": True, "skipped": False, "status": _build_sync_status(restored_key)})

        return self._json({"error": "not found"}, 404)


def port_free(p: int) -> bool:
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind(("127.0.0.1", p))
        return True
    except OSError:
        return False
    finally:
        s.close()


def probe_pwgraph_port(p: int, expected_db_id: str | None = None, wake: bool = False) -> bool:
    """确认指定端口上是否运行着同库 pwgraph 实例（防止误唤醒无关服务或跨库实例）。"""
    try:
        suffix = "/api/ping?wake=1" if wake else "/api/ping"
        req = urllib.request.Request(
            f"http://127.0.0.1:{p}{suffix}",
            headers={"Host": f"127.0.0.1:{p}"},
        )
        with urllib.request.urlopen(req, timeout=0.4) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            if data.get("app") != "pwgraph":
                return False
            if expected_db_id is not None:
                return data.get("db_id") == expected_db_id
            return True
    except Exception:
        return False


def acquire_instance_lock() -> bool:
    """抢同一个库目录的实例锁。Windows 用 msvcrt 独占锁，进程退出自动释放。

    没有这把锁时，快速双击两次会同时通过“查有没有实例”的检查，
    两个进程各自绑不同端口、连同一个库，互相覆盖 .port。

    返回 False 只表示“确实被另一个进程占着”；锁机制本身不可用（如目录缺失）
    一律返回 True 放行——宁可少一层竞态保护，也不能让密码本打不开。
    """
    global _INSTANCE_LOCK_HANDLE
    if os.name != "nt":
        return True
    try:
        import msvcrt
    except ImportError:
        return True
    try:
        os.makedirs(os.path.dirname(LOCK_FILE), exist_ok=True)
        handle = open(LOCK_FILE, "a+b")
    except OSError:
        return True
    try:
        handle.seek(0)
        msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
    except OSError:
        handle.close()
        return False
    _INSTANCE_LOCK_HANDLE = handle
    return True


def find_running_port(wake: bool = False) -> int | None:
    candidates = []
    if os.path.isfile(PORT_FILE):
        try:
            with open(PORT_FILE, "r", encoding="utf-8") as f:
                candidates.append(int(f.read().strip()))
        except Exception:
            pass
    if PORT not in candidates:
        candidates.append(PORT)
    db_id = _db_id()
    for p in candidates:
        if probe_pwgraph_port(p, expected_db_id=db_id, wake=wake):
            return p
    return None


def focus_existing_window(title_marker: str = "密码本") -> bool:
    """唤醒已打开的 Chrome/Edge --app 密码本窗口，避免重复双击越开越多。"""
    if os.name != "nt":
        return False
    try:
        import ctypes
        from ctypes import wintypes

        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        found = [0]
        WNDENUMPROC = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)

        def on_win(hwnd, _lparam):
            if not user32.IsWindowVisible(hwnd):
                return True
            cls_buf = ctypes.create_unicode_buffer(128)
            user32.GetClassNameW(hwnd, cls_buf, 128)
            if not cls_buf.value.startswith("Chrome_WidgetWin_"):
                return True
            length = user32.GetWindowTextLengthW(hwnd)
            if length <= 0:
                return True
            txt_buf = ctypes.create_unicode_buffer(length + 1)
            user32.GetWindowTextW(hwnd, txt_buf, length + 1)
            if title_marker in txt_buf.value:
                found[0] = hwnd
                return False
            return True

        cb = WNDENUMPROC(on_win)
        user32.EnumWindows(cb, 0)
        hwnd = found[0]
        if not hwnd:
            return False

        SW_SHOW, SW_RESTORE = 5, 9
        user32.ShowWindow(hwnd, SW_RESTORE if user32.IsIconic(hwnd) else SW_SHOW)
        fg = user32.GetForegroundWindow()
        fg_tid = user32.GetWindowThreadProcessId(fg, None) if fg else 0
        cur_tid = kernel32.GetCurrentThreadId()
        attached = bool(fg_tid and fg_tid != cur_tid and user32.AttachThreadInput(cur_tid, fg_tid, True))
        try:
            user32.BringWindowToTop(hwnd)
            user32.SetForegroundWindow(hwnd)
        finally:
            if attached:
                user32.AttachThreadInput(cur_tid, fg_tid, False)
        return True
    except Exception:
        return False


def open_app_window(url: str) -> bool:
    """用 Chrome / Edge 的 --app 模式开无地址栏独立应用窗口。"""
    import subprocess

    candidates = [
        os.path.expandvars(r"%ProgramFiles%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%LocalAppData%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"),
        os.path.expandvars(r"%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"),
    ]
    for exe in candidates:
        if os.path.isfile(exe):
            try:
                subprocess.Popen([exe, f"--app={url}", "--window-size=1360,900"])
                return True
            except Exception:
                continue
    return False


def _present_app_window(url: str):
    """已有密码本窗口则置顶唤醒，没有才新建应用窗口。"""
    if focus_existing_window():
        return
    if not open_app_window(url):
        webbrowser.open(url)


def main():
    global SERVER_PORT
    running_port = find_running_port(wake=True)
    if running_port:
        url = f"http://127.0.0.1:{running_port}/"
        if os.environ.get("PWGRAPH_NO_OPEN") != "1":
            _present_app_window(url)
        return

    # 没有活实例：先抢实例锁，堵住“两个进程同时通过检查”的竞态
    if not acquire_instance_lock():
        # 别人刚抢到，再找一次，找到就直接用它的窗口
        for _ in range(20):
            time.sleep(0.15)
            running_port = find_running_port(wake=True)
            if running_port:
                url = f"http://127.0.0.1:{running_port}/"
                if os.environ.get("PWGRAPH_NO_OPEN") != "1":
                    _present_app_window(url)
                return
        print("已有另一个密码本实例占用本库（锁文件被占用），请先关掉它。")
        sys.exit(1)

    if os.name == "nt":
        try:
            import ctypes

            ctypes.windll.kernel32.SetConsoleTitleW("密码本 - 关掉此窗口即退出")
        except Exception:
            pass

    REPO.init_db()
    install_close_guard()
    threading.Thread(target=housekeeper_loop, daemon=True).start()

    port = PORT
    httpd = None
    for _ in range(30):
        if port_free(port):
            try:
                httpd = Server(("127.0.0.1", port), Handler)
                break
            except OSError:
                pass
        port += 1
    if httpd is None:
        print("没有可用端口")
        sys.exit(1)

    SERVER_PORT = port
    try:
        os.makedirs(os.path.dirname(PORT_FILE), exist_ok=True)
        with open(PORT_FILE, "w", encoding="utf-8") as f:
            f.write(str(port))
    except OSError:
        pass

    url = f"http://127.0.0.1:{port}/"
    print(f"密码本 已启动：{url}")
    print("用完了直接关掉窗口就行；想挂着就最小化。")
    print(f"数据已保存在 {DB_PATH}")
    if os.environ.get("PWGRAPH_NO_OPEN") != "1":
        threading.Timer(0.6, lambda: open_app_window(url) or webbrowser.open(url)).start()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        _cleanup_port_file()


if __name__ == "__main__":
    main()
