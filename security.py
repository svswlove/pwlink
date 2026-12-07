#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 密码本安全与密码学核心模块，提供密钥派生、AES-256-GCM 加解密、
      主密码缺口提示生成、RFC 6238 TOTP 动态口令计算、高强度密码生成与强度评估、
      认证防爆破限流器以及本地 HTTP 服务的 Host/Origin/CSRF 安全守卫。
设计初心：将所有密码学原语、口令策略与边界防护从 HTTP 路由中剥离出来，保证单向依赖
          与纯函数可测性，同时严格保持与既有 vault.db（scrypt + AES-GCM）字节级兼容。
数据源与口径：纯内存运算与标准库实现（hashlib.scrypt / hmac / secrets / base64 / urllib.parse），
              不直接读写 SQLite 文件，也不发起任何外部网络请求。
上下游调用关系：被 vault_db.py（加解密、TOTP 解析、强度评估）与 app.py（认证限流、
                提示计算、密码生成、请求合法性校验）直接导入调用；被 tests/test_pwgraph.py 覆盖。
"""
import base64
import hashlib
import hmac
import json
import math
import os
import re
import secrets
import struct
import subprocess
import threading
import time
from urllib.parse import parse_qs, unquote, urlparse

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

# 与既有 vault.db 保持字节级兼容的默认 KDF 参数；新建/改密统一升级到 SCRYPT_N_STRONG
SCRYPT_N = 2 ** 14
SCRYPT_N_STRONG = 2 ** 16
SCRYPT_R = 8
SCRYPT_P = 1
KEY_LEN = 32

_AMBIGUOUS_CHARS = set("0O1lI|`'\"")
_UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
_UPPER_ALL = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
_LOWER = "abcdefghijkmnopqrstuvwxyz"
_LOWER_ALL = "abcdefghijklmnopqrstuvwxyz"
_DIGITS = "23456789"
_DIGITS_ALL = "0123456789"
_SYMBOLS = "!@#$%^&*-_=+?"

_COMMON_WEAK_PATTERNS = (
    "123456",
    "12345678",
    "654321",
    "password",
    "qwerty",
    "asdfgh",
    "admin",
    "letmein",
    "welcome",
    "abc123",
    "111111",
    "000000",
)


def parse_kdf_n(raw) -> int:
    """解析库头里的 scrypt N 参数（仅接受 2^14 ~ 2^20 的 2 的幂），非法则回退旧默认值。"""
    try:
        v = int(raw)
    except (TypeError, ValueError):
        return SCRYPT_N
    if v < SCRYPT_N or v > (2 ** 20) or (v & (v - 1)) != 0:
        return SCRYPT_N
    return v


def derive(password: str, salt_b64: str, n: int | None = None) -> bytes:
    """使用 scrypt 从口令与 Base64 盐值派生 32 字节密钥。"""
    eff_n = parse_kdf_n(n) if n is not None else SCRYPT_N
    salt = base64.b64decode(salt_b64)
    maxmem = max(64 * 1024 * 1024, 256 * eff_n * SCRYPT_R)
    return hashlib.scrypt(
        password.encode("utf-8"),
        salt=salt,
        n=eff_n,
        r=SCRYPT_R,
        p=SCRYPT_P,
        maxmem=maxmem,
        dklen=KEY_LEN,
    )


def encrypt(key: bytes, text: str | None, cipher: AESGCM | None = None) -> str | None:
    """使用 AES-256-GCM（12 字节随机 nonce）加密文本并返回 Base64 字符串。"""
    if text is None or text == "":
        return None
    nonce = secrets.token_bytes(12)
    ct = (cipher or AESGCM(key)).encrypt(nonce, text.encode("utf-8"), None)
    return base64.b64encode(nonce + ct).decode("ascii")


def decrypt(key: bytes, blob: str | None, cipher: AESGCM | None = None) -> str:
    """解密 encrypt() 生成的 Base64 密文；空值返回空串。"""
    if not blob:
        return ""
    raw = base64.b64decode(blob)
    if len(raw) < 13:
        raise ValueError("invalid ciphertext")
    return (cipher or AESGCM(key)).decrypt(raw[:12], raw[12:], None).decode("utf-8")


def parse_positions(pos_raw) -> list[int]:
    """统一解析主密码提示露位配置（支持 list、JSON 字符串或中英文逗号分隔串）。"""
    if not pos_raw:
        return []
    if isinstance(pos_raw, str):
        s = pos_raw.strip()
        if s.startswith("["):
            try:
                import json
                arr = json.loads(s)
                if isinstance(arr, list):
                    pos_raw = arr
            except Exception:
                pass
        if isinstance(pos_raw, str):
            pos_raw = [x.strip() for x in pos_raw.replace("，", ",").split(",") if x.strip()]
    out = []
    seen = set()
    for p in pos_raw:
        try:
            v = int(p)
        except (TypeError, ValueError):
            continue
        if v >= 1 and v not in seen:
            seen.add(v)
            out.append(v)
    return out


def make_hint(pw: str, positions=None) -> str:
    """生成主密码打码提示。positions 为 1 起算位置列表；不传则默认第 2、中间、末位。"""
    n = len(pw)
    if n == 0:
        return ""
    parsed = parse_positions(positions)
    if parsed:
        idx = {p - 1 for p in parsed if 1 <= p <= n}
        if not idx:
            idx = {0}
    else:
        mid = n // 2 + 1
        idx = {1, mid - 1, n - 1}
    return "".join(ch if i in idx else "*" for i, ch in enumerate(pw))


def parse_totp_secret(raw: str) -> dict:
    """解析 otpauth://totp/... URI 或裸 Base32 密钥并校验合法性。"""
    s = (raw or "").strip()
    if not s:
        raise ValueError("TOTP 密钥不能为空")

    digits = 6
    period = 30
    algorithm = "SHA1"
    issuer = ""
    label = ""

    if s.lower().startswith("otpauth://"):
        parsed = urlparse(s)
        if parsed.netloc.lower() != "totp":
            raise ValueError("目前仅支持 otpauth://totp/ 类型动态口令")
        qs = parse_qs(parsed.query)
        secret_b32 = (qs.get("secret", [""])[0] or "").strip()
        label = unquote(parsed.path.lstrip("/"))
        issuer = (qs.get("issuer", [""])[0] or "").strip()
        if "digits" in qs:
            try:
                digits = int(qs["digits"][0])
            except ValueError as exc:
                raise ValueError("TOTP digits 参数无效") from exc
        if "period" in qs:
            try:
                period = int(qs["period"][0])
            except ValueError as exc:
                raise ValueError("TOTP period 参数无效") from exc
        if "algorithm" in qs:
            algorithm = (qs["algorithm"][0] or "SHA1").strip().upper()
    else:
        secret_b32 = s

    clean = re.sub(r"[\s\-]+", "", secret_b32).upper()
    if not clean:
        raise ValueError("TOTP Base32 密钥为空")
    padded = clean + "=" * ((8 - len(clean) % 8) % 8)
    try:
        key_bytes = base64.b32decode(padded, casefold=True)
    except Exception as exc:
        raise ValueError("TOTP 密钥不是合法的 Base32 编码") from exc
    if len(key_bytes) < 8:
        raise ValueError("TOTP 密钥长度过短")

    if digits not in (6, 7, 8):
        raise ValueError("TOTP 位数仅支持 6~8 位")
    if period <= 0 or period > 300:
        raise ValueError("TOTP 周期必须在 1~300 秒之间")
    if algorithm not in ("SHA1", "SHA256", "SHA512"):
        raise ValueError("TOTP 算法仅支持 SHA1/SHA256/SHA512")

    return {
        "secret": clean,
        "key_bytes": key_bytes,
        "digits": digits,
        "period": period,
        "algorithm": algorithm,
        "issuer": issuer,
        "label": label,
    }


def generate_totp_from_meta(meta: dict, now: float | None = None) -> dict:
    """基于已解析的 TOTP 元信息计算当前验证码与剩余秒数，避免批量计算重复解析。"""
    ts = time.time() if now is None else float(now)
    period = meta["period"]
    counter = int(ts // period)
    remaining = period - int(ts % period)
    if remaining <= 0:
        remaining = period

    hash_fn = {
        "SHA1": hashlib.sha1,
        "SHA256": hashlib.sha256,
        "SHA512": hashlib.sha512,
    }[meta["algorithm"]]
    msg = struct.pack(">Q", counter)
    digest = hmac.new(meta["key_bytes"], msg, hash_fn).digest()
    offset = digest[-1] & 0x0F
    code_int = struct.unpack(">I", digest[offset:offset + 4])[0] & 0x7FFFFFFF
    code = str(code_int % (10 ** meta["digits"])).zfill(meta["digits"])
    return {
        "code": code,
        "remaining": remaining,
        "period": period,
        "digits": meta["digits"],
        "algorithm": meta["algorithm"],
    }


def generate_totp(raw_secret: str, now: float | None = None) -> dict:
    """按 RFC 6238 计算当前 TOTP 验证码与倒计时剩余秒数。"""
    return generate_totp_from_meta(parse_totp_secret(raw_secret), now=now)


def generate_password(
    length: int = 16,
    upper: bool = True,
    lower: bool = True,
    digits: bool = True,
    symbols: bool = True,
    exclude_ambiguous: bool = True,
    mode: str = "random",
    segments: int = 4,
) -> str:
    """生成高熵随机密码或易读分段口令（使用 secrets 安全随机源）。"""
    sysrand = secrets.SystemRandom()

    if mode == "segments":
        seg_count = max(3, min(8, int(segments or 4)))
        seg_len = max(4, min(6, int(round(max(12, min(32, int(length or 16))) / seg_count))))
        pool = (_UPPER + _LOWER + _DIGITS) if exclude_ambiguous else (_UPPER_ALL + _LOWER_ALL + _DIGITS_ALL)
        parts = []
        for _ in range(seg_count):
            parts.append("".join(secrets.choice(pool) for _ in range(seg_len)))
        return "-".join(parts)

    length = max(6, min(64, int(length or 16)))
    groups = []
    if upper:
        groups.append(_UPPER if exclude_ambiguous else _UPPER_ALL)
    if lower:
        groups.append(_LOWER if exclude_ambiguous else _LOWER_ALL)
    if digits:
        groups.append(_DIGITS if exclude_ambiguous else _DIGITS_ALL)
    if symbols:
        groups.append("".join(c for c in _SYMBOLS if not (exclude_ambiguous and c in _AMBIGUOUS_CHARS)))

    if not groups:
        groups = [_LOWER, _DIGITS]

    all_chars = "".join(groups)
    chars = [secrets.choice(g) for g in groups[:length]]
    while len(chars) < length:
        chars.append(secrets.choice(all_chars))
    sysrand.shuffle(chars)
    return "".join(chars)


def evaluate_password(pw: str | None) -> dict:
    """评估密码强度，返回 score(0~4)、entropy、level 与 issues 提示列表。"""
    if not pw:
        return {"score": 0, "entropy": 0.0, "level": "missing", "issues": ["未设置密码"]}

    n = len(pw)
    has_lower = any("a" <= c <= "z" for c in pw)
    has_upper = any("A" <= c <= "Z" for c in pw)
    has_digit = any("0" <= c <= "9" for c in pw)
    has_symbol = any(not c.isalnum() for c in pw)
    kinds = sum((has_lower, has_upper, has_digit, has_symbol))

    charset_size = 0
    if has_lower:
        charset_size += 26
    if has_upper:
        charset_size += 26
    if has_digit:
        charset_size += 10
    if has_symbol:
        charset_size += 32
    if charset_size == 0:
        charset_size = 26

    unique_ratio = len(set(pw)) / n
    entropy = round(n * math.log2(charset_size) * (0.65 + 0.35 * unique_ratio), 1)

    issues = []
    lower_pw = pw.lower()
    if n < 8:
        issues.append("长度不足 8 位")
    elif n < 10:
        issues.append("建议至少 10 位")
    if kinds <= 1:
        issues.append("仅含单一字符类型")
    elif kinds == 2 and n < 12:
        issues.append("字符类型较少")
    if n >= 6 and unique_ratio < 0.45:
        issues.append("重复字符过多")
    if any(pat in lower_pw for pat in _COMMON_WEAK_PATTERNS):
        issues.append("包含常见弱口令片段")

    if n < 6 or any(pat in lower_pw for pat in _COMMON_WEAK_PATTERNS) or (n < 8 and kinds <= 2):
        score = 1
    elif entropy < 42 or n < 8 or kinds < 2:
        score = 2
    elif entropy < 64 or n < 11 or kinds < 3:
        score = 3
    else:
        score = 4

    level_map = {1: "weak", 2: "fair", 3: "good", 4: "strong"}
    return {
        "score": score,
        "entropy": entropy,
        "level": level_map[score],
        "issues": issues,
    }


class AuthRateLimiter:
    """内存态认证失败限流器，防止本地端口暴露期间的暴力枚举。"""

    def __init__(self):
        self._lock = threading.Lock()
        self._attempt_lock = threading.Lock()
        self._failures = 0
        self._locked_until = 0.0

    def guard(self):
        """串行化并发验密尝试，防止高并发请求同时绕过 check()->record_failure() 窗口。"""
        return self._attempt_lock

    def check(self) -> int:
        """若仍在冷却期，返回剩余等待秒数；允许尝试则返回 0。"""
        with self._lock:
            now = time.time()
            if now < self._locked_until:
                return max(1, int(math.ceil(self._locked_until - now)))
            return 0

    def record_failure(self) -> int:
        """记录一次失败；达到阈值时进入冷却并返回冷却秒数。"""
        with self._lock:
            self._failures += 1
            wait = 0
            if self._failures >= 10:
                wait = 60
            elif self._failures >= 7:
                wait = 30
            elif self._failures >= 5:
                wait = 15
            if wait > 0:
                self._locked_until = time.time() + wait
            return wait

    def record_success(self):
        """认证成功后清零失败计数。"""
        with self._lock:
            self._failures = 0
            self._locked_until = 0.0


def is_valid_host(host_header: str, port: int) -> bool:
    """校验 HTTP Host 头必须指向本机回环地址且端口匹配，防御 DNS Rebinding。"""
    raw = (host_header or "").strip().lower()
    if not raw:
        return False
    allowed_exact = {
        f"127.0.0.1:{port}",
        f"localhost:{port}",
        f"[::1]:{port}",
    }
    if raw in allowed_exact:
        return True
    if port == 80 and raw in {"127.0.0.1", "localhost", "[::1]"}:
        return True
    return False


def check_request_origin_and_csrf(
    headers,
    path: str,
    method: str,
    csrf_token: str,
    port: int,
    query_params: dict | None = None,
) -> tuple[bool, int, str]:
    """
    校验请求来源合法性与 CSRF Token。
    兼顾浏览器同源页面防护与本机脚本直连 /api/quick_add 的向后兼容。
    """
    host = headers.get("Host", "")
    if not is_valid_host(host, port):
        return False, 403, "forbidden host"

    sec_fetch_site = (headers.get("Sec-Fetch-Site") or "").strip().lower()
    if sec_fetch_site == "cross-site":
        return False, 403, "cross-site request blocked"

    origin = (headers.get("Origin") or "").strip().lower()
    if origin:
        allowed_origins = {
            f"http://127.0.0.1:{port}",
            f"http://localhost:{port}",
            f"http://[::1]:{port}",
        }
        if origin not in allowed_origins:
            return False, 403, "forbidden origin"

    if path in ("/", "/index.html", "/api/ping") or path.startswith("/static/"):
        return True, 200, ""

    if method == "GET" and path == "/api/status":
        return True, 200, ""

    token = (headers.get("X-PWGraph-Token") or "").strip()

    # /api/client_leave 由浏览器 navigator.sendBeacon 发出（无法带自定义头），使用 query token 鉴权
    if method == "POST" and path == "/api/client_leave":
        q_tok = ""
        if query_params and "token" in query_params:
            q_tok = (query_params["token"][0] or "").strip()
        if (q_tok and hmac.compare_digest(q_tok, csrf_token)) or (token and hmac.compare_digest(token, csrf_token)):
            return True, 200, ""
        return False, 403, "invalid csrf token"

    # 兼容 README §三·五：允许本机非浏览器脚本直连批量/单条写入，浏览器请求仍受 Origin + CSRF 约束
    if method == "POST" and path in ("/api/quick_add", "/api/quick_add_batch"):
        if token and hmac.compare_digest(token, csrf_token):
            return True, 200, ""
        if not origin and not sec_fetch_site:
            return True, 200, ""
        return False, 403, "invalid csrf token"

    if path.startswith("/api/"):
        if not token or not hmac.compare_digest(token, csrf_token):
            return False, 403, "invalid csrf token"

    return True, 200, ""

# ---------------------------------------------------------------------------
# 设备环境因子：把简易密码绑定到这台机器
# 设计：简易密码单独就能解开主钥匙，一旦只有 6 位数字，离线爆破几小时即破。
#      把本机硬件标识混进 KDF 输入后，攻击者必须同时猜中口令与这台机器的硬件组合，
#      而硬件组合在库文件里只以 sha256 指纹形式出现，无法反推。
# ---------------------------------------------------------------------------

# 厂商未烧录序列号时常见的占位值，出现即视为“取不到”
_PLACEHOLDER_ENV = {
    "", "none", "null", "0", "default string", "to be filled by o.e.m.",
    "system serial number", "base board serial number", "not applicable",
    "n/a", "unknown", "invalid", "123456789", "0123456789",
}


def _clean_env_value(raw) -> str:
    """清理单个环境取值：剔除占位符、过短值与几乎无信息量的重复串。"""
    s = str(raw or "").strip()
    if s.lower() in _PLACEHOLDER_ENV:
        return ""
    if len(s) < 4:
        return ""
    if len(set(s.upper())) <= 2:
        return ""
    return s


def _read_machine_guid() -> str:
    """注册表里的 Windows 机器标识：重装系统才变，读取不到 1 毫秒。"""
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Cryptography") as k:
            return _clean_env_value(winreg.QueryValueEx(k, "MachineGuid")[0])
    except Exception:
        return ""


def _read_volume_serial() -> str:
    """系统盘卷序列号：格式化才变。"""
    try:
        import ctypes
        sys_drive = (os.environ.get("SystemDrive") or "C:").rstrip("\\/") + "\\"
        vol = ctypes.c_ulong(0)
        ok = ctypes.windll.kernel32.GetVolumeInformationW(
            sys_drive, None, 0, ctypes.byref(vol), None, None, None, 0
        )
        return ("%08x" % (vol.value & 0xFFFFFFFF)) if ok and vol.value else ""
    except Exception:
        return ""


def _read_wmi_factors() -> dict:
    """主板序列号 / 系统盘序列号 / 机器 UUID；屏蔽子进程窗口。"""
    script = (
        "$f={param($v) if($null -eq $v){''}elseif($v -is [array]){[string]$v[0]}else{[string]$v}};"
        "$b=& $f (Get-CimInstance Win32_BaseBoard).SerialNumber;"
        "$d=& $f (Get-CimInstance Win32_DiskDrive | Where-Object {$_.Index -eq 0}).SerialNumber;"
        "$m=& $f (Get-CimInstance Win32_ComputerSystemProduct).UUID;"
        "Write-Output ($b + '|' + $d + '|' + $m)"
    )
    kwargs = {"capture_output": True, "text": True, "timeout": 15}
    if hasattr(subprocess, "CREATE_NO_WINDOW"):
        kwargs["creationflags"] = subprocess.CREATE_NO_WINDOW
    try:
        out = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", script], **kwargs
        )
        parts = (out.stdout or "").strip().split("|")
    except Exception:
        return {}
    res = {}
    for i, key in enumerate(("baseboard_sn", "disk_sn", "machine_uuid")):
        val = _clean_env_value(parts[i] if i < len(parts) else "")
        if val:
            res[key] = val
    return res


def collect_env_factors() -> dict:
    """采集本机环境因子；任一来源失败只跳过该项，绝不抛异常。"""
    factors = {}
    for key, reader in (("machine_guid", _read_machine_guid), ("volume_sn", _read_volume_serial)):
        try:
            val = reader()
        except Exception:
            val = ""
        if val:
            factors[key] = val
    try:
        factors.update(_read_wmi_factors())
    except Exception:
        pass
    return factors


def env_fingerprint(factors: dict | None = None) -> str:
    """把环境因子压成 64 位十六进制公开指纹（可落库用于检测变化）。"""
    data = collect_env_factors() if factors is None else factors
    if not data:
        return ""
    payload = json.dumps(data, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def env_kdf_secret(factors: dict | None = None) -> str:
    """从原始硬件因子派生独立于 env_fingerprint 的 KDF 绑定材料（仅驻留内存，绝不落库）。"""
    data = collect_env_factors() if factors is None else factors
    if not data:
        return ""
    payload = json.dumps(data, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(b"pwgraph-env-kdf-v3\x00" + payload.encode("utf-8")).hexdigest()


def derive_bound(password: str, salt_b64: str, env_hash: str, n: int | None = None) -> bytes:
    """把环境指纹混入口令后再派生：环境一变，算出来的钥匙就不是同一把。"""
    material = f"{password}\x1fenv:{env_hash}" if env_hash else password
    return derive(material, salt_b64, n=n)


def current_boot_id() -> str:
    """本次开机的标识（按分钟取整）：重启即变，关开程序不变。"""
    try:
        import ctypes
        ms = ctypes.windll.kernel32.GetTickCount64()
        return str(int(time.time() - ms / 1000) // 60)
    except Exception:
        return ""

# ---------------------------------------------------------------------------
# 口令规范化
# 中文输入法、表情符号在不同输入法/系统下可能产生不同的组合形式（NFC/NFD），
# 同一个“看起来一样”的密码会派生出不同密钥。统一在派生之前做 NFC 归一化。
# ---------------------------------------------------------------------------

def normalize_password(raw: str) -> str:
    """把用户输入的口令统一成 NFC 形式（表情、组合符号、全角字符都按码点稳定下来）。"""
    text = raw or ""
    try:
        import unicodedata
        return unicodedata.normalize("NFC", text)
    except Exception:
        return text


def password_candidates(raw: str) -> list:
    """解锁候选口令：先归一化，再补一个原样值，兼容迁移前录入的老库。"""
    norm = normalize_password(raw)
    if norm == (raw or ""):
        return [norm]
    return [norm, raw]


def replace_with_retry(src: str, dst: str, retries: int = 5, delay: float = 0.05):
    """Windows 上杀毒软件或同步客户端偶发短暂锁定文件，替换时做瞬时退避重试。"""
    for attempt in range(retries):
        try:
            os.replace(src, dst)
            return
        except OSError:
            if attempt == retries - 1:
                raise
            time.sleep(delay)


def atomic_write_bytes(path: str, blob: bytes, retries: int = 5, delay: float = 0.05):
    """原子写入二进制文件（写入同目录临时文件 -> fsync -> 重试 os.replace）。"""
    abs_path = os.path.abspath(path)
    parent = os.path.dirname(abs_path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp_path = f"{abs_path}.{secrets.token_hex(6)}.tmp"
    try:
        with open(tmp_path, "wb") as f:
            f.write(blob)
            f.flush()
            os.fsync(f.fileno())
        replace_with_retry(tmp_path, abs_path, retries=retries, delay=delay)
    finally:
        if os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass
