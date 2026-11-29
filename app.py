#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 本地 HTTP 服务主入口，负责静态页面托管、会话密钥与自动锁屏管理、
      多标签页/优雅退出守护、认证与防爆破、以及全量密码本、分类编排与关系图谱 API 路由。
设计初心：保持“双击启动即用、单文件夹便携、不联网仅监听 127.0.0.1”的零依赖体验，
          同时在服务层引入 Host/Origin/CSRF 防护、空闲自动清钥与规范模块化架构。
数据源与口径：通过 PWGRAPH_DB_PATH（默认 data/vault.db）接入 VaultRepository；
              密钥仅在解锁后驻留进程内存 STATE["key"]，锁定或超时后立即置空。
上下游调用关系：由 启动.bat 或命令行 pythonw app.py 拉起；下游调用 security.py 与
                vault_db.py；服务 static/index.html 与 static/app.js；支持本机脚本直连 /api/quick_add。
"""
import base64
import datetime
import hashlib
import hmac
import json
import os
import secrets
import socket
import sys
import threading
import time
import urllib.request
import webbrowser
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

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
    make_hint,
    normalize_password,
    parse_kdf_n,
    parse_positions,
    parse_totp_secret,
    password_candidates,
)
from vault_db import VaultRepository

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
STATE = {"key": None, "unlocked_at": 0.0, "last_active": 0.0}
PENDING = []
_PENDING_SEQ = 0
CLIENTS = {}  # client_id -> last_seen timestamp
_HANDLERS = []
SHUTDOWN_AT = {"t": 0.0}
CSRF_TOKEN = secrets.token_urlsafe(32)
RATE_LIMITER = AuthRateLimiter()
REPO = VaultRepository(DB_PATH)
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
}

# 这些 POST 是“解锁尝试”或清理操作，不算用户操作：不能被用来无限续命解锁态。
# 解锁/二次验证成功时由对应逻辑自己调 touch_activity()。
_ACTIVITY_EXEMPT_POST = {
    "/api/init", "/api/unlock", "/api/unlock_file", "/api/quick",
    "/api/reset_by_keyfile", "/api/change_master", "/api/quick_add", "/api/quick_add_batch",
    "/api/export", "/api/keyfile_create", "/api/clipboard_clear",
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


def _set_unlocked_state_locked(key: bytes) -> str:
    """在已持有 _LOCK 的前提下原子写入解锁密钥与会话令牌。"""
    now = time.time()
    token = secrets.token_urlsafe(32)
    STATE["key"] = key
    STATE["unlocked_at"] = now
    STATE["last_active"] = now
    SESSION["token"] = token
    return token


def _set_unlocked_state(key: bytes) -> str:
    """原子更新解锁密钥与浏览器会话令牌，避免解锁与签发令牌之间出现并发窗口。"""
    with _LOCK:
        return _set_unlocked_state_locked(key)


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
    "/api/custom_fields", "/api/history", "/api/backup_db",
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
    SESSION["token"] = None
    REPO.close_vault()
    _clear_sensitive_clipboard()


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
                            "PWlink —— 有未保存的暂存数据",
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
            extra["Content-Disposition"] = f'attachment; filename="{filename}"'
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
                pw_mode = (REPO.get_meta(con, "pw_mode") or "single").strip() or "single"
                try:
                    pw_groups = int(REPO.get_meta(con, "pw_groups") or 4)
                except (TypeError, ValueError):
                    pw_groups = 4
            with _LOCK:
                unlocked = STATE["key"] is not None
                pending_cnt = len(PENDING)
            env_now = _env_hash()
            resp = {
                "initialized": initialized,
                "unlocked": unlocked,
                "has_quick": has_quick,
                "has_keyfile": has_keyfile,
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
                "vault_encrypted": REPO.is_encrypted_container(),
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
            if cid:
                with _LOCK:
                    CLIENTS[cid] = time.time()
            return self._json({"ok": True})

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
            session = _set_unlocked_state(key)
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

            reset_keyfile = False
            if new:
                with REPO.connect() as con:
                    reset_keyfile = REPO.get_meta(con, "fwrap") is not None

            try:
                if new:
                    changed = REPO.reencrypt_all(
                        old_key,
                        new_key,
                        meta_updates,
                        delete_fwrap=True,
                        delete_meta_keys=tuple(delete_meta_keys),
                    )
                else:
                    REPO.update_meta_batch(meta_updates, delete_keys=tuple(delete_meta_keys))
                    changed = 0
            except Exception as exc:
                return self._json({"error": f"重加密失败，原库未受影响：{exc}"}, 500)

            session = _set_unlocked_state(new_key)
            _stamp_boot()
            return self._json({
                "ok": True,
                "hint": "",
                "quick_disabled": not quick_bound,
                "reencrypted": changed,
                "keyfile_reset": reset_keyfile,
            }, extra_headers={"Set-Cookie": _session_cookie_header(session)})

        if path == "/api/keyfile_create":
            key = self._require_key()
            if key is None:
                return
            ok, err_code, err_body = _verify_stepup_password(str(body.get("password") or ""), key)
            if not ok:
                return self._json(err_body, err_code)
            touch_activity()
            k = secrets.token_bytes(32)
            b64k = base64.b64encode(k).decode("ascii")
            fwrap = encrypt(k, base64.b64encode(key).decode("ascii"))
            with REPO.connect() as con:
                REPO.set_meta(con, "fwrap", fwrap)
            return self._json({"ok": True, "content": b64k})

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
            try:
                ttl = max(5, min(300, int(body.get("ttl") or 30)))
            except (TypeError, ValueError):
                ttl = 30
            if not _win32_set_clipboard(text, exclude_history=sensitive):
                return self._json({"ok": False, "native": False})
            if sensitive and text:
                digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
                with _CLIP_LOCK:
                    _CLIPBOARD["sha256"] = digest
                    _CLIPBOARD["clear_at"] = time.time() + ttl
            else:
                with _CLIP_LOCK:
                    _CLIPBOARD["sha256"] = ""
                    _CLIPBOARD["clear_at"] = 0.0
            return self._json({"ok": True, "native": True})

        if path == "/api/clipboard_clear":
            _clear_sensitive_clipboard()
            return self._json({"ok": True})

        if path == "/api/keyfile_disable":
            if self._require_key() is None:
                return
            with REPO.connect() as con:
                REPO.delete_meta(con, "fwrap")
            return self._json({"ok": True})

        if path == "/api/unlock_file":
            wait = RATE_LIMITER.check()
            if wait > 0:
                return self._json({"error": f"尝试次数过多，请 {wait} 秒后再试"}, 429)
            data = (body.get("data") or "").strip()
            try:
                k = base64.b64decode(data)
                if len(k) != 32:
                    raise ValueError
            except Exception:
                return self._json({"error": "密钥文件格式不对"}, 400)
            with REPO.connect() as con:
                fwrap = REPO.get_meta(con, "fwrap")
                check = REPO.get_meta(con, "check")
            if not fwrap:
                return self._json({"error": "还没启用密钥解锁"}, 400)
            try:
                mk = base64.b64decode(decrypt(k, fwrap))
                if decrypt(mk, check) != "vault-ok":
                    raise ValueError
            except Exception:
                RATE_LIMITER.record_failure()
                return self._json({"error": "密钥不对或文件已作废"}, 401)
            open_err = _open_vault_for_unlock(mk)
            if open_err:
                return self._json({"error": open_err}, 500)
            RATE_LIMITER.record_success()
            session = _set_unlocked_state(mk)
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
                k = base64.b64decode(data)
                if len(k) != 32:
                    raise ValueError
            except Exception:
                return self._json({"error": "密钥文件格式不对"}, 400)

            with REPO.connect() as con:
                fwrap = REPO.get_meta(con, "fwrap")
                check = REPO.get_meta(con, "check")
                old_pos = parse_positions(REPO.get_meta(con, "hint_positions"))
            if not fwrap:
                return self._json({"error": "没有可用的密钥文件"}, 400)
            try:
                old_key = base64.b64decode(decrypt(k, fwrap))
                if decrypt(old_key, check) != "vault-ok":
                    raise ValueError
            except Exception:
                RATE_LIMITER.record_failure()
                return self._json({"error": "密钥文件不对或已作废"}, 401)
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
            delete_meta_keys: list[str] = ["hint", "hint_positions"]
            quick_bound = _apply_quick_wrap_meta(meta_updates, delete_meta_keys, new_quick, new_key, env_now, env_secret)
            try:
                changed = REPO.reencrypt_all(
                    old_key,
                    new_key,
                    meta_updates,
                    delete_fwrap=True,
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

        if path == "/api/history_delete":
            if self._require_key() is None:
                return
            REPO.delete_history(
                history_id=body.get("id"),
                account_id=body.get("account_id"),
            )
            return self._json({"ok": True})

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


def focus_existing_window(title_marker: str = "PWlink") -> bool:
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

            ctypes.windll.kernel32.SetConsoleTitleW("PWlink - 关掉此窗口即退出")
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
    print(f"PWlink 已启动：{url}")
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
