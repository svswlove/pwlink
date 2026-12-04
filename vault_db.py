#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph SQLite 仓储层，负责 WAL 模式连接管理、老库无损迁移、账号/身份/绑定
      与分组排序持久化 CRUD、密码变更历史留存、TOTP 与自定义字段密文读写、原子全库重加密、
      内存态安全审计分析（重复密码分组/弱密码/孤岛检测）、JSON 导入导出与在线热备。
设计初心：将所有数据库事务与领域计算收口到单一仓储类中，支持通过 db_path 参数注入
          隔离测试库，并确保修改主密码时的重加密全程原子、失败不毁库。
数据源与口径：读写 data/vault.db（或 PWGRAPH_DB_PATH 指定的隔离库）；所有密码、TOTP
              密钥、自定义字段与分组排序元数据均只存加密载荷内，明文绝不落入未加密头。
上下游调用关系：下游依赖 security.py（encrypt/decrypt/evaluate_password/parse_totp_secret/generate_totp）；
                上游被 app.py 的 HTTP Handler 与 tests/test_pwgraph.py 直接调用。
"""
import base64
import contextlib
import datetime
import hashlib
import json
import os
import re
import secrets
import sqlite3
import struct
import tempfile
import threading
import time

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import keyfile_crypto as kf
from security import (
    decrypt,
    derive,
    encrypt,
    evaluate_password,
    generate_totp,
    parse_kdf_n,
    parse_totp_secret,
    password_candidates,
)

_PWV1_MAGIC = b"PWGRAPH_VAULT_V1"
_SQLITE_MAGIC = b"SQLite format 3\x00"
_MAX_HEADER_BYTES = 1024 * 1024

# 双端共享的逻辑复用约定（零 Schema 破坏，同步层按字段密文摘要与密文重封原生兼容）：
# 1. 邮箱/手机历史借用 password_history.password_enc：加固定前缀区分密码明文；
# 2. 2FA 备用验证码借用 custom_fields_enc 中固定保留名条目存 JSON 数组。
HISTORY_ENVELOPE_PREFIX = "\x1fpwg_hist_v1:"
RECOVERY_CODES_FIELD_LABEL = "__pwg_recovery_codes__"

_RC_LINE_PREFIX_RE = re.compile(r"^(?:\d{1,2}[.)、:：\]]|[-•*·●▪])\s*")
_RC_ALNUM_RE = re.compile(r"^[A-Za-z0-9]+$")
_RC_TWO_GROUP_LINE_RE = re.compile(r"^([A-Za-z0-9]{3,6})\s+([A-Za-z0-9]{3,6})$")
_RC_HYPHEN_PAIR_PATTERNS = (
    re.compile(r"[A-Za-z0-9]{4}-[A-Za-z0-9]{4}"),
    re.compile(r"[A-Za-z0-9]{5}-[A-Za-z0-9]{5}"),
)
_RC_TOKEN_SPLIT_RE = re.compile(r"[,;|，；\s]+")
_RC_EDGE_PUNCT_RE = re.compile(r"^[^A-Za-z0-9]+|[^A-Za-z0-9]+$")


def encode_history_entry(kind: str, value: str, label: str = "") -> str:
    """将历史条目（password/email/phone）编码为可写入 password_enc 的明文载荷。"""
    k = (kind or "password").strip().lower()
    if k not in ("password", "email", "phone"):
        k = "password"
    if k == "password":
        return str(value or "")
    payload = {"kind": k, "value": str(value or "").strip(), "label": str(label or "").strip()}
    return HISTORY_ENVELOPE_PREFIX + json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def decode_history_entry(plain: str) -> dict:
    """解析 password_history 解密后的明文载荷：兼容无前缀的旧密码及信封封装的邮箱/手机历史。"""
    raw = str(plain or "")
    if raw.startswith(HISTORY_ENVELOPE_PREFIX):
        try:
            obj = json.loads(raw[len(HISTORY_ENVELOPE_PREFIX):])
            if isinstance(obj, dict):
                k = str(obj.get("kind") or "").strip().lower()
                if k in ("email", "phone", "password"):
                    return {
                        "kind": k,
                        "value": str(obj.get("value") or ""),
                        "label": str(obj.get("label") or ""),
                    }
        except Exception:
            pass
    return {"kind": "password", "value": raw, "label": ""}


def normalize_recovery_codes_list(raw_codes) -> list[str]:
    """清洗并去重保序备用验证码列表（最多 200 条，单条 ≤64 字符）。"""
    if not isinstance(raw_codes, list):
        return []
    out: list[str] = []
    seen: set[str] = set()
    for item in raw_codes:
        s = str(item or "").strip()[:64]
        if not s or s in seen:
            continue
        seen.add(s)
        out.append(s)
        if len(out) >= 200:
            break
    return out


def parse_recovery_codes(raw_text: str, chunk_len: int = 0) -> tuple[list[str], int]:
    """从粘贴文本解析备用验证码列表，支持自动拆串、连字符/空格格式保留与无分隔符粘连按位切分。

    返回 (codes, auto_chunk)：当未指定 chunk_len 但触发等长切分时，auto_chunk 为推断位宽，否则为 0。
    """
    text = str(raw_text or "").replace("\r\n", "\n").replace("\r", "\n").strip()
    if not text:
        return [], 0

    try:
        req_chunk = int(chunk_len or 0)
    except (TypeError, ValueError):
        req_chunk = 0

    if req_chunk > 0:
        w = max(4, min(32, req_chunk))
        stripped = re.sub(r"[^A-Za-z0-9]", "", text)
        parts = [stripped[i:i + w] for i in range(0, len(stripped), w) if stripped[i:i + w]]
        return normalize_recovery_codes_list(parts), w

    tokens: list[str] = []
    for raw_line in text.split("\n"):
        line = _RC_LINE_PREFIX_RE.sub("", raw_line.strip()).strip()
        if not line:
            continue
        # 若去掉常见中文、标点、空白后仍不足 4 个字母数字，则视作纯说明文字跳过
        alnum_only = re.sub(r"[^A-Za-z0-9]", "", line)
        if len(alnum_only) < 4:
            continue
        # 如 Google 常见 "1234 5678" 格式整行保留为单条（归一化中间单空格）
        m_two = _RC_TWO_GROUP_LINE_RE.match(line)
        if m_two:
            tokens.append(f"{m_two.group(1)} {m_two.group(2)}")
            continue
        for seg in _RC_TOKEN_SPLIT_RE.split(line):
            tok = _RC_EDGE_PUNCT_RE.sub("", seg.strip())
            tok = _RC_LINE_PREFIX_RE.sub("", tok)
            if not tok:
                continue
            alnum_tok = re.sub(r"[^A-Za-z0-9]", "", tok)
            if len(alnum_tok) < 4:
                continue
            tokens.append(tok)

    auto_chunk = 0
    if len(tokens) == 1 and len(tokens[0]) >= 16:
        single = tokens[0]
        # 只处理「成对连字符组被粘连」的情形（如 abcd-1234 紧跟 efgh-5678 中间没有分隔符），
        # 单条多段连字符恢复码整体保留为一条，绝不拆散。
        for pair_re in _RC_HYPHEN_PAIR_PATTERNS:
            hyph_parts = pair_re.findall(single)
            if len(hyph_parts) >= 2 and "".join(hyph_parts) == single:
                tokens = hyph_parts
                break
        if len(tokens) == 1 and _RC_ALNUM_RE.match(single):
            total_len = len(single)
            for k in (8, 10, 6, 12, 9, 7):
                if total_len % k == 0 and 2 <= total_len // k <= 32:
                    tokens = [single[i:i + k] for i in range(0, total_len, k)]
                    auto_chunk = k
                    break

    return normalize_recovery_codes_list(tokens), auto_chunk
# 同步版本号/修改历史/未分类排序位置/隐私遮罩范围配置只存加密 SQLite 内，绝不写进未加密的 PWV1 容器头
_PRIVATE_META_KEYS = frozenset({
    "vault_rev",
    "vault_updated_at",
    "vault_edit_id",
    "vault_edit_history",
    "cat_uncat_index",
    "privacy_mask_config",
})
DEFAULT_PRIVACY_MASK_FIELDS = {
    "username": True,
    "identities": True,
    "url": False,
    "platform": False,
    "category": False,
}
# PWV1 明文容器头采用严格白名单：只保留锁定态解锁与登录页必需的最小公开参数
_PUBLIC_HEADER_META_KEYS = frozenset({
    "salt",
    "kdf_n",
    "check",
    "qsalt",
    "wrap",
    "qver",
    "qenv",
    "fwrap",
    "boot_lock",
    "last_boot",
    "pw_mode",
    "pw_groups",
    "name",
    "hint_text",
    # 当前这把主钥匙的生成时间（毫秒）。放公开头是为了不输密码就能读：
    # 手上有多个旧备份时，靠它比对哪一把 U 盘密钥能开哪一份。
    "key_created_at",
    # 密钥文件自己的生成时间（毫秒），同样放公开头，比对旧备份与 U 盘里的密钥时要用
    "fwrap_created_at",
    # 这把密钥包的是第几代钥匙（key_epoch）。与当前世代不同 = 它打不开现在的库，只对旧备份有效。
    "fwrap_key_epoch",
    # 新版（X25519）救援密钥清单。明文头只投影 pub/wrap/created_at，备注名只留加密区。
    # 放公开头是为了锁定态就能确认「手上这份 .key 是不是本库登记的」。
    "kf_entries",
})
_DEPRECATED_META_KEYS = frozenset({"hint", "hint_positions"})


_NATIVE_EMAIL_HOSTS = (
    (("@gmail.com", "@googlemail.com"), ("谷歌", "google", "gmail")),
    (("@163.com", "@126.com", "@yeah.net"), ("网易", "163", "126", "yeah")),
    (("@qq.com", "@foxmail.com"), ("qq", "腾讯", "foxmail")),
    (("@outlook.com", "@hotmail.com", "@live.com"), ("outlook", "hotmail", "微软", "microsoft")),
    (("@icloud.com",), ("icloud", "apple", "苹果")),
)


def is_native_email_account(platform: str, username: str) -> bool:
    """判断账号本身是否为对应域名邮箱的原生宿主账号（避免再给自己建同名邮箱自环）。"""
    u = (username or "").strip().lower()
    p = (platform or "").strip().lower()
    if "@" not in u or not p:
        return False
    for domains, keywords in _NATIVE_EMAIL_HOSTS:
        if any(u.endswith(d) for d in domains) and any(k in p for k in keywords):
            return True
    return False


class CorruptedVaultRows(Exception):
    """换钥匙时发现解不开的密文行。

    这一类错误必须 Fail-Closed：整批回滚、一行不改，把清单交给上层，
    由用户选「先删掉这几条已损坏的数据再改」或「先不改」。
    静默跳过是最坏的做法——库换成了新钥匙，那几行还带着旧钥匙的密文，从此永久打不开。
    """

    def __init__(self, rows):
        # rows: [(table, row_id, reason), ...]
        self.rows = list(rows)
        super().__init__(f"有 {len(self.rows)} 条已损坏的数据解不开，已取消本次改密")


class VaultRepository:
    """封装 pwgraph 全库加密容器（PWV1）及内存 SQLite 仓储与审计逻辑。"""

    MAX_HISTORY_PER_ACCOUNT = 15  # 仅 UI 默认折叠展示条数；库内不再按此截断

    def __init__(self, db_path: str, state_dir: str | None = None):
        self.db_path = db_path
        self._io_lock = threading.RLock()
        self._key: bytes | None = None
        self._mem_con: sqlite3.Connection | None = None
        self._header_meta: dict[str, str] = {}
        self._device_id: str | None = None
        # 设备标识属于「这台机器上的这个应用」，不属于某个库。同目录多库（例如同步副本）
        # 必须用不同 state_dir，否则会被当成同一台设备。
        self._state_dir = state_dir or os.path.dirname(os.path.abspath(db_path))

    def _local_state_path(self) -> str:
        """端侧私有状态文件：与库分开存放，**绝不随库同步或导出**。

        为什么不能放进 meta：同步采用「电脑合并后整库下发覆盖手机」，手机上的 meta 会被
        整个换成电脑的。设备身份存在库里就变成对方的，配对凭据与本地基线也会跟着错位。
        """
        return os.path.join(self._state_dir, ".device_state.json")

    def _write_local_state(self, device_id: str) -> bool:
        path = self._local_state_path()
        try:
            parent = os.path.dirname(path)
            if parent:
                os.makedirs(parent, exist_ok=True)
            tmp_path = f"{path}.{secrets.token_hex(4)}.tmp"
            with open(tmp_path, "w", encoding="utf-8") as f:
                json.dump({"device_id": device_id}, f, ensure_ascii=False, indent=2)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_path, path)
            return True
        except OSError:
            return False

    def _load_device_id(self) -> str:
        """读端侧设备标识；没有就生成并落盘。写不进去时退化为内存值，不阻断解锁。"""
        if self._device_id:
            return self._device_id
        device_id = ""
        try:
            with open(self._local_state_path(), "r", encoding="utf-8") as f:
                obj = json.load(f)
            if isinstance(obj, dict):
                device_id = str(obj.get("device_id") or "").strip()
        except (OSError, ValueError):
            device_id = ""
        if not device_id:
            device_id = self._new_uid()
            self._write_local_state(device_id)
        self._device_id = device_id
        return device_id

    def _open_raw(self) -> sqlite3.Connection:
        """打开底层旧版 SQLite 连接（仅用于尚未迁移的 legacy_sqlite）。"""
        con = sqlite3.connect(self.db_path, timeout=10.0)
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA journal_mode=WAL")
        con.execute("PRAGMA synchronous=NORMAL")
        con.execute("PRAGMA foreign_keys=ON")
        con.execute("PRAGMA busy_timeout=5000")
        con.execute("PRAGMA secure_delete=ON")
        return con

    def _file_kind(self) -> str:
        if not os.path.isfile(self.db_path) or os.path.getsize(self.db_path) == 0:
            return "empty"
        with open(self.db_path, "rb") as f:
            head = f.read(16)
        if head == _PWV1_MAGIC:
            return "pwv1"
        if head == _SQLITE_MAGIC:
            return "legacy_sqlite"
        raise ValueError("密码库文件格式损坏或不受支持")

    def is_encrypted_container(self) -> bool:
        try:
            return self._file_kind() == "pwv1"
        except (OSError, ValueError):
            return False

    @staticmethod
    def _parse_pwv1_bytes(raw: bytes) -> tuple[dict[str, str], bytes, bytes]:
        hdr_off = len(_PWV1_MAGIC)
        if len(raw) < hdr_off + 4 + 12 + 16 or not raw.startswith(_PWV1_MAGIC):
            raise ValueError("密码库容器头无效")
        hdr_len = struct.unpack(">I", raw[hdr_off:hdr_off + 4])[0]
        body_off = hdr_off + 4 + hdr_len
        if hdr_len <= 0 or hdr_len > _MAX_HEADER_BYTES or body_off + 12 + 16 > len(raw):
            raise ValueError("密码库容器头长度越界")
        obj = json.loads(raw[hdr_off + 4:body_off].decode("utf-8"))
        if not isinstance(obj, dict) or not isinstance(obj.get("meta"), dict):
            raise ValueError("密码库容器元数据无效")
        meta = {str(k): str(v) for k, v in obj["meta"].items() if v is not None}
        nonce = raw[body_off:body_off + 12]
        ct = raw[body_off + 12:]
        return meta, nonce, ct

    @staticmethod
    def _build_pwv1_bytes(header_meta: dict[str, str], sqlite_bytes: bytes, key: bytes) -> bytes:
        header_bytes = json.dumps(
            {"format": 1, "meta": header_meta},
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        if len(header_bytes) > _MAX_HEADER_BYTES:
            raise ValueError("密码库元数据头过大")
        nonce = secrets.token_bytes(12)
        ct = AESGCM(key).encrypt(nonce, sqlite_bytes, _PWV1_MAGIC)
        return _PWV1_MAGIC + struct.pack(">I", len(header_bytes)) + header_bytes + nonce + ct

    @staticmethod
    def _replace_with_retry(src: str, dst: str, retries: int = 5, delay: float = 0.05):
        """Windows 上杀毒软件或同步客户端偶发短暂锁定文件，替换时做瞬时退避重试。"""
        for attempt in range(retries):
            try:
                os.replace(src, dst)
                return
            except OSError:
                if attempt == retries - 1:
                    raise
                time.sleep(delay)

    def _atomic_write_bytes(self, blob: bytes):
        parent = os.path.dirname(os.path.abspath(self.db_path))
        os.makedirs(parent, exist_ok=True)
        tmp_path = f"{self.db_path}.{secrets.token_hex(6)}.tmp"
        try:
            with open(tmp_path, "wb") as f:
                f.write(blob)
                f.flush()
                os.fsync(f.fileno())
            self._replace_with_retry(tmp_path, self.db_path)
        except Exception:
            if os.path.exists(tmp_path):
                try:
                    os.remove(tmp_path)
                except OSError:
                    pass
            raise

    @staticmethod
    def _secure_unlink(path: str):
        """尽力覆写零字节后删除旧明文附属文件（-wal/-shm）。"""
        if not os.path.isfile(path):
            return
        try:
            size = os.path.getsize(path)
            if size > 0:
                with open(path, "r+b") as f:
                    f.write(b"\x00" * min(size, 4 * 1024 * 1024))
                    f.flush()
                    os.fsync(f.fileno())
            os.remove(path)
        except OSError:
            pass

    @staticmethod
    def _configure_mem_con(con: sqlite3.Connection):
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA foreign_keys=ON")
        con.execute("PRAGMA secure_delete=ON")

    @staticmethod
    def _new_uid() -> str:
        """跨端稳定标识：16 位十六进制随机串，与本地自增 id 无关。"""
        return secrets.token_hex(8)

    # 跨端外键：(子表, 子表列, 父表, 子表里指向父表自增 id 的列)
    # 自增 id 各端自增、含义不同，所以跨端一律只认父表的 uid。
    _SYNC_FK = (
        ("links", "account_uid", "accounts", "account_id"),
        ("links", "identity_uid", "identities", "identity_id"),
        ("password_history", "account_uid", "accounts", "account_id"),
    )

    def _ensure_sync_identity(self, con: sqlite3.Connection) -> bool:
        """补齐跨端同步需要的稳定标识：业务表 uid / device_id、外键 uuid、库级 vault_id。

        设计取舍：
        - uid 用 SQL 的 hex(randomblob(8)) 逐行生成，不走 Python 循环——几千行也只是一条 UPDATE，
          同一事务内原子完成；碰撞概率 2^-64，另有唯一索引兜底。
        - 只补不改：已有 uid 一律保留。迁移与重跑都幂等，返回 False 表示这次零写入。
        - 挂在写盘前（_ensure_schema 与 _flush_locked）而不是逐个改 INSERT：commit_pending、
          import_json、安卓端写入的记录都能被兜住，不会漏某条路径。
        - 外键列（links.account_uid 等）在每次写盘前按父表 uid 回填，父行已不存在时保持 NULL
          且不重复重试，避免悬空引用被反复「修补」。
        - digest 不含 uid（见 _summarize_con）：不能让「补 uid」把两端判成 diverged。
        - 设备标识不进 meta：同步整库下发会把它覆盖成对方的。本机 device_id 存库外
          .device_state.json，业务表只记录「这行最后由哪台设备写」。
        """
        changed = False
        for table in ("accounts", "identities", "links", "categories"):
            cols = {r[1] for r in con.execute(f"PRAGMA table_info({table})")}
            if "uid" not in cols:
                con.execute(f"ALTER TABLE {table} ADD COLUMN uid TEXT")
                changed = True
            if "device_id" not in cols:
                con.execute(f"ALTER TABLE {table} ADD COLUMN device_id TEXT")
                changed = True
            if table == "links" and "updated_at" not in cols:
                con.execute("ALTER TABLE links ADD COLUMN updated_at TEXT")
                changed = True

        # 密码历史条目也要跨端去重（按 账号 uid + 明文值），所以自成一类实体
        ph_cols = {r[1] for r in con.execute("PRAGMA table_info(password_history)")}
        if "uid" not in ph_cols:
            con.execute("ALTER TABLE password_history ADD COLUMN uid TEXT")
            changed = True
        if "account_uid" not in ph_cols:
            con.execute("ALTER TABLE password_history ADD COLUMN account_uid TEXT")
            changed = True

        link_cols = {r[1] for r in con.execute("PRAGMA table_info(links)")}
        for col in ("account_uid", "identity_uid"):
            if col not in link_cols:
                con.execute(f"ALTER TABLE links ADD COLUMN {col} TEXT")
                changed = True

        for table in ("accounts", "identities", "links", "categories", "password_history"):
            cur = con.execute(
                f"UPDATE {table} SET uid = lower(hex(randomblob(8))) WHERE uid IS NULL OR uid = ''"
            )
            if cur.rowcount:
                changed = True
            try:
                con.execute(f"CREATE UNIQUE INDEX IF NOT EXISTS idx_{table}_uid ON {table}(uid)")
            except sqlite3.IntegrityError:
                # 理论上不会发生；真撞了就把重复项重发一遍，保证迁移能继续而不是卡死
                con.execute(
                    f"UPDATE {table} SET uid = lower(hex(randomblob(8))) WHERE rowid IN ("
                    f"SELECT rowid FROM {table} GROUP BY uid HAVING COUNT(*) > 1)"
                )
                con.execute(f"CREATE UNIQUE INDEX IF NOT EXISTS idx_{table}_uid ON {table}(uid)")
                changed = True

        for child, col, parent, fk in self._SYNC_FK:
            cur = con.execute(
                f"UPDATE {child} SET {col} = (SELECT uid FROM {parent} WHERE {parent}.id = {child}.{fk}) "
                f"WHERE ({col} IS NULL OR {col} = '') "
                f"AND EXISTS (SELECT 1 FROM {parent} WHERE {parent}.id = {child}.{fk})"
            )
            if cur.rowcount:
                changed = True

        row = con.execute("SELECT value FROM meta WHERE key='vault_id'").fetchone()
        if not row or not (row[0] or "").strip():
            con.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('vault_id', ?)",
                (self._new_uid(),),
            )
            changed = True

        # M1 曾把设备标识写在 meta 里：整库下发会覆盖它，这里迁到库外并沿用旧值，
        # 让业务表里已写下的 device_id 语义保持连续。
        legacy_row = con.execute("SELECT value FROM meta WHERE key='device_id'").fetchone()
        if legacy_row is not None:
            legacy = (legacy_row[0] or "").strip()
            con.execute("DELETE FROM meta WHERE key='device_id'")
            changed = True
            if legacy and not os.path.isfile(self._local_state_path()):
                self._device_id = legacy
                self._write_local_state(legacy)

        # 密码库世代：主密码每重加密一次进一代（初始 1），key_id 每代唯一。
        # 两端各自改密 → 世代号可能相同但 key_id 不同，这正是「世代分叉」的判定依据。
        epoch_row = con.execute("SELECT value FROM meta WHERE key='key_epoch'").fetchone()
        if not epoch_row or not (epoch_row[0] or "").strip():
            con.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('key_epoch', '1')")
            changed = True
        key_row = con.execute("SELECT value FROM meta WHERE key='key_id'").fetchone()
        if not key_row or not (key_row[0] or "").strip():
            con.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('key_id', ?)",
                (self._new_uid(),),
            )
            changed = True

        # device_id 记「这行最后由哪台设备写」，同样只补不改；NULL 表示来源未知
        device_id = self._load_device_id()
        for table in ("accounts", "identities", "links", "categories"):
            cur = con.execute(
                f"UPDATE {table} SET device_id = ? WHERE device_id IS NULL OR device_id = ''",
                (device_id,),
            )
            if cur.rowcount:
                changed = True
        return changed

    def _ensure_schema(self, con: sqlite3.Connection) -> bool:
        tables_before = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        con.executescript(
            """
            CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE IF NOT EXISTS identities(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              kind TEXT NOT NULL DEFAULT 'email',
              value TEXT NOT NULL,
              label TEXT,
              ownership TEXT NOT NULL DEFAULT 'self',
              owner_note TEXT,
              note TEXT
            );
            CREATE TABLE IF NOT EXISTS accounts(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              platform TEXT NOT NULL,
              username TEXT,
              password_enc TEXT,
              url TEXT,
              category TEXT,
              note TEXT
            );
            CREATE TABLE IF NOT EXISTS links(
              account_id INTEGER NOT NULL,
              identity_id INTEGER NOT NULL,
              relation TEXT NOT NULL DEFAULT 'bound',
              PRIMARY KEY(account_id, identity_id)
            );
            CREATE TABLE IF NOT EXISTS password_history(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id INTEGER NOT NULL,
              password_enc TEXT NOT NULL,
              changed_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS categories(
              name TEXT PRIMARY KEY,
              sort_order INTEGER NOT NULL DEFAULT 0,
              created_at TEXT,
              updated_at TEXT
            );
            CREATE INDEX IF NOT EXISTS idx_pw_hist_acc ON password_history(account_id, id DESC);
            CREATE INDEX IF NOT EXISTS idx_links_acc ON links(account_id);
            CREATE INDEX IF NOT EXISTS idx_links_ident ON links(identity_id);
            CREATE TABLE IF NOT EXISTS tombstones(
              entity_type TEXT NOT NULL,
              entity_uid TEXT NOT NULL,
              deleted_by TEXT,
              deleted_rev INTEGER,
              acked_sync_id TEXT,
              acked_at TEXT,
              PRIMARY KEY(entity_type, entity_uid)
            );
            CREATE TABLE IF NOT EXISTS trash(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              entity TEXT NOT NULL,
              entity_uid TEXT,
              label TEXT,
              payload TEXT NOT NULL,
              deleted_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS attachments(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id INTEGER NOT NULL,
              account_uid TEXT,
              name TEXT NOT NULL,
              mime TEXT,
              size INTEGER NOT NULL DEFAULT 0,
              data_enc BLOB NOT NULL,
              created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_attach_acc ON attachments(account_id);
            """
        )
        # 墓碑表本身不算「同步标识变更」，但它被创建时也要落盘一次
        schema_changed = bool(
            {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")} - tables_before
        )
        acc_cols = {r[1] for r in con.execute("PRAGMA table_info(accounts)")}
        for col, col_def in (
            ("created_at", "TEXT"),
            ("updated_at", "TEXT"),
            ("pinned", "INTEGER NOT NULL DEFAULT 0"),
            ("totp_enc", "TEXT"),
            ("custom_fields_enc", "TEXT"),
        ):
            if col not in acc_cols:
                con.execute(f"ALTER TABLE accounts ADD COLUMN {col} {col_def}")

        id_cols = {r[1] for r in con.execute("PRAGMA table_info(identities)")}
        for col, col_def in (
            ("created_at", "TEXT"),
            ("updated_at", "TEXT"),
        ):
            if col not in id_cols:
                con.execute(f"ALTER TABLE identities ADD COLUMN {col} {col_def}")

        sync_changed = self._ensure_sync_identity(con)
        return sync_changed or schema_changed

    @staticmethod
    def _serialize_mem_con(mem_con: sqlite3.Connection) -> bytes:
        raw = mem_con.serialize()
        # 老库若处于 WAL 模式（page1[18:20] == b"\x02\x02"），backup 后序列化仍会带 WAL 标记导致 :memory: deserialize 失败，需归一为标准单页格式
        if len(raw) >= 20 and raw[:16] == _SQLITE_MAGIC and raw[18:20] == b"\x02\x02":
            raw = raw[:18] + b"\x01\x01" + raw[20:]
        return raw

    @staticmethod
    def _normalize_sqlite_bytes(sqlite_bytes: bytes) -> bytes:
        if len(sqlite_bytes) >= 20 and sqlite_bytes[:16] == _SQLITE_MAGIC and sqlite_bytes[18:20] == b"\x02\x02":
            return sqlite_bytes[:18] + b"\x01\x01" + sqlite_bytes[20:]
        return sqlite_bytes

    @staticmethod
    def _project_public_meta(meta: dict[str, str]) -> dict[str, str]:
        """按白名单筛选公开头字段；kf_entries 只留 pub/wrap/created_at，剔掉备注名。"""
        out = {
            str(k): str(v)
            for k, v in meta.items()
            if v is not None and str(k) in _PUBLIC_HEADER_META_KEYS
        }
        if "kf_entries" in out:
            projected = kf.project_kf_entries(out["kf_entries"])
            if projected == "[]":
                out.pop("kf_entries")  # 清空后不留空数组，头尽量小
            else:
                out["kf_entries"] = projected
        return out

    @staticmethod
    def _extract_header_meta(con: sqlite3.Connection) -> dict[str, str]:
        rows = con.execute("SELECT key, value FROM meta").fetchall()
        return VaultRepository._project_public_meta(
            {str(r["key"]): str(r["value"]) for r in rows if r["value"] is not None}
        )

    @classmethod
    def _mount_pwv1_con(cls, mem_con: sqlite3.Connection, header_meta: dict[str, str]) -> dict[str, str]:
        """将旧容器头里的非白名单设置（如 auto_lock_minutes）迁入加密区，并按白名单对齐头字段。"""
        # 加密区里的 kf_entries 带备注名，比明文头的投影更全；先把它留住再覆写
        mem_kf_row = mem_con.execute("SELECT value FROM meta WHERE key='kf_entries'").fetchone()
        mem_kf = str(mem_kf_row[0] or "") if mem_kf_row is not None else ""
        for mk, mv in header_meta.items():
            if mk not in _PUBLIC_HEADER_META_KEYS and mk not in _DEPRECATED_META_KEYS:
                mem_con.execute("INSERT OR IGNORE INTO meta(key, value) VALUES(?,?)", (mk, mv))
        wipe_keys = tuple(_PUBLIC_HEADER_META_KEYS | _DEPRECATED_META_KEYS)
        placeholders = ",".join("?" for _ in wipe_keys)
        mem_con.execute(f"DELETE FROM meta WHERE key IN ({placeholders})", wipe_keys)
        public_header = cls._project_public_meta(header_meta)
        for mk, mv in public_header.items():
            mem_con.execute("INSERT OR REPLACE INTO meta(key, value) VALUES(?,?)", (mk, mv))
        if mem_kf.strip() and kf.parse_kf_entries(mem_kf):
            # 以加密区为准：头里的投影只是兜底（旧端可能把整个键抹了）
            mem_con.execute(
                "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_entries', ?)", (mem_kf,)
            )
            public_header["kf_entries"] = kf.project_kf_entries(mem_kf)
        mem_con.commit()
        return public_header

    @classmethod
    def _verify_pwv1_roundtrip(cls, blob: bytes, key: bytes, expected_accounts: int, expected_identities: int):
        """落盘替换老库前在内存中完整解密回读一次，核对核心表行数一致才放行写盘。"""
        _, nonce, ct = cls._parse_pwv1_bytes(blob)
        sqlite_bytes = AESGCM(key).decrypt(nonce, ct, _PWV1_MAGIC)
        check_con = sqlite3.connect(":memory:")
        try:
            check_con.deserialize(sqlite_bytes)
            got_acc = check_con.execute("SELECT COUNT(*) FROM accounts").fetchone()[0]
            got_id = check_con.execute("SELECT COUNT(*) FROM identities").fetchone()[0]
            if got_acc != expected_accounts or got_id != expected_identities:
                raise RuntimeError("迁移自检未通过，已中止覆盖原库")
        finally:
            check_con.close()

    def _flush_locked(self):
        if self._mem_con is None or self._key is None:
            return
        # 写盘前兜底补齐跨端标识：任何插入路径（含导入、安卓写入）都不会落出无 uid 的记录
        self._ensure_sync_identity(self._mem_con)
        self._mem_con.execute("DELETE FROM meta WHERE key IN ('hint', 'hint_positions')")
        self._mem_con.commit()
        header_meta = self._extract_header_meta(self._mem_con)
        sqlite_bytes = self._serialize_mem_con(self._mem_con)
        blob = self._build_pwv1_bytes(header_meta, sqlite_bytes, self._key)
        self._atomic_write_bytes(blob)
        self._header_meta = header_meta

    def _write_header_only_locked(self, header_meta: dict[str, str]):
        filtered = self._project_public_meta(header_meta)
        with open(self.db_path, "rb") as f:
            raw = f.read()
        _, nonce, ct = self._parse_pwv1_bytes(raw)
        header_bytes = json.dumps(
            {"format": 1, "meta": filtered},
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        if len(header_bytes) > _MAX_HEADER_BYTES:
            raise ValueError("密码库元数据头过大")
        blob = _PWV1_MAGIC + struct.pack(">I", len(header_bytes)) + header_bytes + nonce + ct
        self._atomic_write_bytes(blob)
        self._header_meta = filtered

    # ---------------------------------------------------------------- 救援密钥（X25519 清单）
    def _heal_kf_locked(self, disk_header: dict[str, str] | None = None) -> bool:
        """解锁后两阶段自愈：先用当前钥匙重封过期密封盒，再把明文头对齐加密区。

        旧版客户端不认识 kf_entries，可能把它从明文头抹掉，也可能改了主密码却没重封。
        加密区的公钥清单还在，手里又有当前主钥匙，当场重封就能救活，不用插 U 盘。

        判过期不能只看盐值：密封盒的 AAD 同时绑了 salt 与 check，只要 check 变了
        （例如某条路径改了 KDF 参数或恢复时被重写），密封盒就已经解不开。
        所以 salt 与 check 任一不同、或清单里有条目被解析丢弃（说明损坏），都要重封。
        disk_header 是刚从盘上读到的明文头：拿它比才能发现「盘上的头已经缺了字段」。
        返回是否需要刷盘。
        """
        con, key = self._mem_con, self._key
        if con is None or key is None:
            return False
        raw = self.get_meta(con, "kf_entries")
        entries = kf.parse_kf_entries(raw)
        if not entries:
            return False
        salt = self.get_meta(con, "salt") or ""
        check = self.get_meta(con, "check") or ""
        sealed_salt = self.get_meta(con, "kf_sealed_salt") or ""
        sealed_check = self.get_meta(con, "kf_sealed_check") or ""
        stale = sealed_salt != salt or sealed_check != check
        if not stale and any(not kf.has_valid_wrap(e) for e in entries):
            # 密封盒坏了但公钥还在：留着，用当前主钥匙重封就能救回来
            stale = True
        if not stale:
            # 条目被解析丢弃（wrap 截断/空值）时 parse 会少算，这里用原始条数对照一下
            try:
                raw_items = json.loads(raw) if isinstance(raw, str) else raw
                if isinstance(raw_items, list) and len(raw_items) != len(entries):
                    stale = True
            except Exception:
                stale = True
        dirty = False
        if stale:
            resealed = []
            for entry in entries:
                try:
                    box = kf.seal_master_key(key, base64.b64decode(entry["pub"]), salt, check)
                except Exception:
                    continue
                resealed.append({**entry, "wrap": base64.b64encode(box).decode("ascii")})
            if not resealed:
                return False  # 一条都封不上说明库本身有问题，不拿空表覆盖
            entries = resealed
            self.set_meta(con, "kf_entries", kf.serialize_kf_entries(entries))
            self.set_meta(con, "kf_sealed_salt", salt)
            self.set_meta(con, "kf_sealed_check", check)
            dirty = True
        if kf.project_kf_entries(entries) != kf.project_kf_entries((disk_header or {}).get("kf_entries") or ""):
            dirty = True  # 明文头被抹过或落后，刷盘时按加密区重新投影
        return dirty

    def list_kf_entries(self) -> list[dict]:
        """列出已登记的救援密钥（含备注名，仅解锁态可用）。"""
        with self.connect() as con:
            return kf.parse_kf_entries(self.get_meta(con, "kf_entries"))

    def add_kf_entry(self, pub_b64: str, wrap_b64: str, label: str = "",
                     created_at: str | None = None) -> list[dict]:
        """登记一把救援密钥；重复或超过上限抛 ValueError。"""
        with self.connect() as con:
            entries = kf.parse_kf_entries(self.get_meta(con, "kf_entries"))
            if any(e["pub"] == pub_b64 for e in entries):
                raise ValueError("这把密钥已经登记过了")
            if len(entries) >= kf.KF_MAX:
                raise ValueError(f"最多登记 {kf.KF_MAX} 把救援密钥，请先移除不用的")
            entries.append({
                "pub": pub_b64,
                "wrap": wrap_b64,
                "created_at": created_at or str(int(time.time() * 1000)),
                "label": label,
            })
            self.set_meta(con, "kf_entries", kf.serialize_kf_entries(entries))
            self.set_meta(con, "kf_sealed_salt", self.get_meta(con, "salt") or "")
            self.set_meta(con, "kf_sealed_check", self.get_meta(con, "check") or "")
            return kf.parse_kf_entries(self.get_meta(con, "kf_entries"))

    def open_vault(self, key: bytes) -> bool:
        """解锁时挂载内存 SQLite 库；若为老版明文头库（legacy_sqlite），自动迁移为全库密文 PWV1。"""
        with self._io_lock:
            if self._mem_con is not None and self._key == key:
                return False
            if self._mem_con is not None:
                try:
                    self._mem_con.close()
                except Exception:
                    pass
                self._mem_con = None
                self._key = None

            kind = self._file_kind()
            if kind == "pwv1":
                with open(self.db_path, "rb") as f:
                    raw = f.read()
                header_meta, nonce, ct = self._parse_pwv1_bytes(raw)
                sqlite_bytes = self._normalize_sqlite_bytes(AESGCM(key).decrypt(nonce, ct, _PWV1_MAGIC))
                needs_header_scrub = any(k not in _PUBLIC_HEADER_META_KEYS for k in header_meta)
                mem_con = sqlite3.connect(":memory:", check_same_thread=False)
                try:
                    mem_con.deserialize(sqlite_bytes)
                    self._configure_mem_con(mem_con)
                    schema_changed = self._ensure_schema(mem_con)
                    public_header = self._mount_pwv1_con(mem_con, header_meta)
                except Exception:
                    mem_con.close()
                    raise
                self._key = key
                self._mem_con = mem_con
                self._header_meta = public_header
                healed = self._heal_kf_locked(header_meta)
                if needs_header_scrub or schema_changed or healed:
                    self._flush_locked()
                return False

            if kind == "legacy_sqlite":
                src = sqlite3.connect(self.db_path, timeout=10.0)
                mem_con = sqlite3.connect(":memory:", check_same_thread=False)
                try:
                    src.backup(mem_con)
                finally:
                    src.close()
                try:
                    self._configure_mem_con(mem_con)
                    self._ensure_schema(mem_con)
                    mem_con.execute("DELETE FROM meta WHERE key IN ('hint', 'hint_positions')")
                    mem_con.commit()
                    exp_acc = mem_con.execute("SELECT COUNT(*) FROM accounts").fetchone()[0]
                    exp_id = mem_con.execute("SELECT COUNT(*) FROM identities").fetchone()[0]
                    header_meta = self._extract_header_meta(mem_con)
                    blob = self._build_pwv1_bytes(header_meta, self._serialize_mem_con(mem_con), key)
                    self._verify_pwv1_roundtrip(blob, key, exp_acc, exp_id)
                    self._atomic_write_bytes(blob)
                    self._key = key
                    self._mem_con = mem_con
                    self._header_meta = header_meta
                except Exception:
                    self._key = None
                    self._mem_con = None
                    mem_con.close()
                    raise
                self._secure_unlink(self.db_path + "-wal")
                self._secure_unlink(self.db_path + "-shm")
                return True

            # empty: 新库建内存库并落盘首个加密容器
            mem_con = sqlite3.connect(":memory:", check_same_thread=False)
            try:
                self._configure_mem_con(mem_con)
                self._ensure_schema(mem_con)
                for mk, mv in self._header_meta.items():
                    mem_con.execute("INSERT INTO meta(key, value) VALUES(?,?)", (mk, mv))
                mem_con.commit()
                self._key = key
                self._mem_con = mem_con
                self._heal_kf_locked()
                self._flush_locked()
            except Exception:
                self._key = None
                self._mem_con = None
                mem_con.close()
                raise
            return False

    def close_vault(self):
        """锁定时销毁内存 SQLite 实例并清零密钥引用。"""
        with self._io_lock:
            if self._mem_con is not None:
                try:
                    self._mem_con.close()
                except Exception:
                    pass
                self._mem_con = None
            self._key = None

    def _ensure_mounted(self, key: bytes):
        with self._io_lock:
            if self._mem_con is None or self._key != key:
                self.open_vault(key)

    @contextlib.contextmanager
    def connect(self):
        """上下文管理器：解锁态操作内存库并在发生写入时原子刷写 PWV1；锁定态只操作公开 meta 头。"""
        with self._io_lock:
            if self._mem_con is not None:
                changes_before = self._mem_con.total_changes
                try:
                    yield self._mem_con
                    self._mem_con.commit()
                    if self._mem_con.total_changes != changes_before:
                        self._flush_locked()
                except Exception:
                    self._mem_con.rollback()
                    raise
                return

            kind = self._file_kind()
            if kind == "legacy_sqlite":
                con = self._open_raw()
                try:
                    yield con
                    con.commit()
                except Exception:
                    con.rollback()
                    raise
                finally:
                    con.close()
                return

            if kind == "pwv1":
                with open(self.db_path, "rb") as f:
                    raw = f.read()
                header_meta, _, _ = self._parse_pwv1_bytes(raw)
            else:
                header_meta = dict(self._header_meta)

            tmp_con = sqlite3.connect(":memory:")
            self._configure_mem_con(tmp_con)
            tmp_con.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)")
            for mk, mv in header_meta.items():
                tmp_con.execute("INSERT INTO meta(key, value) VALUES(?,?)", (mk, mv))
            tmp_con.commit()
            try:
                yield tmp_con
                tmp_con.commit()
                new_meta = {
                    str(r["key"]): str(r["value"])
                    for r in tmp_con.execute("SELECT key, value FROM meta").fetchall()
                    if r["value"] is not None and str(r["key"]) in _PUBLIC_HEADER_META_KEYS
                }
                if new_meta != header_meta:
                    if kind == "pwv1":
                        self._write_header_only_locked(new_meta)
                    else:
                        self._header_meta = new_meta
            except Exception:
                tmp_con.rollback()
                raise
            finally:
                tmp_con.close()

    def init_db(self):
        """确保库目录存在；不提前写入未加密的空 SQLite 文件。"""
        os.makedirs(os.path.dirname(os.path.abspath(self.db_path)), exist_ok=True)
        with self._io_lock:
            kind = self._file_kind()
            if kind == "pwv1":
                with open(self.db_path, "rb") as f:
                    raw = f.read()
                self._header_meta, _, _ = self._parse_pwv1_bytes(raw)

    @staticmethod
    def get_meta(con: sqlite3.Connection, key: str, default=None):
        row = con.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()
        return row["value"] if row else default

    @staticmethod
    def set_meta(con: sqlite3.Connection, key: str, value: str):
        con.execute(
            "INSERT INTO meta(key,value) VALUES(?,?) "
            "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (key, value),
        )

    @staticmethod
    def delete_meta(con: sqlite3.Connection, key: str):
        con.execute("DELETE FROM meta WHERE key=?", (key,))

    @staticmethod
    def _now_iso() -> str:
        return datetime.datetime.now().isoformat(timespec="seconds")

    @staticmethod
    def _today_iso() -> str:
        return datetime.date.today().isoformat()

    def _record_password_history(self, con: sqlite3.Connection, account_id: int, old_enc: str | None):
        """追加历史密码，不做库内截断。

        同步层按「账号 uid + 明文密码值」只增求并集；一旦这里按 15 条硬删，
        满 16 条后两端摘要会不一致，被删的条目还会被对端并集复活。
        展示条数由 UI 控制（MAX_HISTORY_PER_ACCOUNT 仅作界面默认折叠条数）。
        """
        if not old_enc:
            return
        con.execute(
            "INSERT INTO password_history(account_id, password_enc, changed_at) VALUES(?,?,?)",
            (account_id, old_enc, self._now_iso()),
        )

    @staticmethod
    def _utc_now_iso() -> str:
        return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    def _bump_revision_con(self, con: sqlite3.Connection):
        """递增库内加密修订号与血缘轨迹，供手动云端同步校验新鲜度。"""
        try:
            rev = int(self.get_meta(con, "vault_rev") or 0)
        except (TypeError, ValueError):
            rev = 0
        try:
            hist = json.loads(self.get_meta(con, "vault_edit_history") or "[]")
            if not isinstance(hist, list):
                hist = []
        except Exception:
            hist = []
        edit_id = secrets.token_hex(6)
        hist = [str(x) for x in hist[-49:] if x] + [edit_id]
        self.set_meta(con, "vault_rev", str(rev + 1))
        self.set_meta(con, "vault_updated_at", self._utc_now_iso())
        self.set_meta(con, "vault_edit_id", edit_id)
        self.set_meta(con, "vault_edit_history", json.dumps(hist, separators=(",", ":")))

    def ensure_revision(self, key: bytes):
        """确保库内已有修订标识（兼容首次开启同步前的存量库）。"""
        self._ensure_mounted(key)
        with self.connect() as con:
            cur_id = self.get_meta(con, "vault_edit_id") or ""
            try:
                cur_rev = int(self.get_meta(con, "vault_rev") or 0)
            except (TypeError, ValueError):
                cur_rev = 0
            if not cur_id or cur_rev <= 0:
                self._bump_revision_con(con)

    @staticmethod
    def _normalize_category_input(raw: str | None) -> str:
        """归一化分类名称：去除空白，并将空白或「未分类」统一转为 ''。"""
        s = (raw or "").strip() if isinstance(raw, str) else (str(raw).strip() if raw is not None else "")
        if not s or s == "未分类":
            return ""
        return s

    def _materialize_categories_con(self, con: sqlite3.Connection, now: str | None = None):
        """将 accounts 中尚未入表的存量命名分类物化到 categories 表，按历史默认数量降序排位。"""
        existing = {
            str(r["name"])
            for r in con.execute("SELECT name FROM categories").fetchall()
        }
        rows = con.execute(
            "SELECT TRIM(category) AS cat, COUNT(*) AS cnt "
            "FROM accounts "
            "WHERE category IS NOT NULL AND TRIM(category) != '' AND TRIM(category) != '未分类' "
            "GROUP BY TRIM(category) "
            "ORDER BY cnt DESC, cat COLLATE NOCASE ASC"
        ).fetchall()
        missing = [str(r["cat"]) for r in rows if str(r["cat"]) not in existing]
        if not missing:
            return
        max_row = con.execute("SELECT COALESCE(MAX(sort_order), -1) FROM categories").fetchone()
        next_order = int(max_row[0]) + 1 if max_row and max_row[0] is not None else 0
        ts = now or self._now_iso()
        for name in missing:
            con.execute(
                "INSERT OR IGNORE INTO categories(name, sort_order, created_at, updated_at) VALUES(?,?,?,?)",
                (name, next_order, ts, ts),
            )
            next_order += 1

    def _ensure_category_exists_con(self, con: sqlite3.Connection, name: str, now: str | None = None) -> bool:
        """若命名分类尚不在 categories 表中则追加到末尾，返回是否新建。"""
        clean = self._normalize_category_input(name)
        if not clean:
            return False
        if con.execute("SELECT 1 FROM categories WHERE name=?", (clean,)).fetchone():
            return False
        max_row = con.execute("SELECT COALESCE(MAX(sort_order), -1) FROM categories").fetchone()
        next_order = int(max_row[0]) + 1 if max_row and max_row[0] is not None else 0
        ts = now or self._now_iso()
        con.execute(
            "INSERT INTO categories(name, sort_order, created_at, updated_at) VALUES(?,?,?,?)",
            (clean, next_order, ts, ts),
        )
        return True

    @classmethod
    def _read_ordered_categories_con(cls, con: sqlite3.Connection) -> tuple[list[str], int | None]:
        """只读获取有序命名分类列表与「未分类」锚点位置（不触发写盘）。"""
        has_tbl = con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='categories'"
        ).fetchone()
        saved: list[str] = []
        if has_tbl:
            saved = [
                str(r["name"])
                for r in con.execute("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC").fetchall()
                if r["name"] and str(r["name"]) != "未分类"
            ]
        saved_set = set(saved)
        acc_rows = con.execute(
            "SELECT TRIM(category) AS cat, COUNT(*) AS cnt "
            "FROM accounts "
            "WHERE category IS NOT NULL AND TRIM(category) != '' AND TRIM(category) != '未分类' "
            "GROUP BY TRIM(category)"
        ).fetchall()
        extra = [
            (str(r["cat"]), int(r["cnt"]))
            for r in acc_rows
            if str(r["cat"]) not in saved_set
        ]
        extra.sort(key=lambda kv: (-kv[1], kv[0].lower()))
        ordered = saved + [k for k, _ in extra]
        raw_uncat = cls.get_meta(con, "cat_uncat_index")
        uncat_idx = None
        if raw_uncat is not None and str(raw_uncat).strip() != "":
            try:
                v = int(raw_uncat)
                if v >= 0:
                    uncat_idx = v
            except (TypeError, ValueError):
                uncat_idx = None
        return ordered, uncat_idx

    @staticmethod
    def normalize_privacy_mask_config(raw, strict: bool = False) -> dict:
        """归一化全局隐私毛玻璃遮罩配置（默认仅遮蔽账号名与绑定手机/邮箱，平台与分类默认不遮蔽）。"""
        obj = raw
        if isinstance(raw, str):
            s = raw.strip()
            if s:
                try:
                    obj = json.loads(s)
                except Exception:
                    obj = {}
            else:
                obj = {}
        if not isinstance(obj, dict):
            obj = {}
        default_on = bool(obj.get("default_on", True))
        raw_fields = obj.get("fields") if isinstance(obj.get("fields"), dict) else {}
        fields = {
            k: bool(raw_fields.get(k, dv))
            for k, dv in DEFAULT_PRIVACY_MASK_FIELDS.items()
        }
        if not any(fields.values()):
            if strict:
                raise ValueError("请至少勾选一项需要遮蔽的内容")
            fields = dict(DEFAULT_PRIVACY_MASK_FIELDS)
        return {"default_on": default_on, "fields": fields}

    @classmethod
    def _read_privacy_mask_config_con(cls, con: sqlite3.Connection) -> dict:
        return cls.normalize_privacy_mask_config(cls.get_meta(con, "privacy_mask_config"), strict=False)

    def save_privacy_mask_config(self, key: bytes, raw_cfg) -> dict:
        """持久化全局隐私毛玻璃遮罩设置到加密 SQLite meta 表，并递增修订号。"""
        if not isinstance(raw_cfg, dict):
            raise ValueError("隐私遮罩配置格式无效")
        normalized = self.normalize_privacy_mask_config(raw_cfg, strict=True)
        serialized = json.dumps(normalized, ensure_ascii=False, separators=(",", ":"))
        self._ensure_mounted(key)
        with self.connect() as con:
            cur_raw = self.get_meta(con, "privacy_mask_config") or ""
            if cur_raw != serialized:
                self.set_meta(con, "privacy_mask_config", serialized)
                self._bump_revision_con(con)
        return normalized

    @classmethod
    def _summarize_con(cls, con: sqlite3.Connection) -> dict:
        try:
            rev = int(cls.get_meta(con, "vault_rev") or 0)
        except (TypeError, ValueError):
            rev = 0
        updated_at = cls.get_meta(con, "vault_updated_at") or ""
        edit_id = cls.get_meta(con, "vault_edit_id") or ""
        try:
            hist = json.loads(cls.get_meta(con, "vault_edit_history") or "[]")
            if not isinstance(hist, list):
                hist = []
        except Exception:
            hist = []
        acc_rows = con.execute(
            "SELECT id, platform, username, url, category, note, COALESCE(pinned, 0), updated_at, "
            "(password_enc IS NOT NULL), (totp_enc IS NOT NULL), (custom_fields_enc IS NOT NULL) "
            "FROM accounts ORDER BY id"
        ).fetchall()
        id_rows = con.execute(
            "SELECT id, kind, value, label, ownership, owner_note, note, updated_at "
            "FROM identities ORDER BY id"
        ).fetchall()
        lnk_rows = con.execute(
            "SELECT account_id, identity_id, relation FROM links ORDER BY account_id, identity_id"
        ).fetchall()
        hist_cnt = con.execute("SELECT COUNT(*) FROM password_history").fetchone()[0]
        has_cat_tbl = con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='categories'"
        ).fetchone()
        cat_rows = (
            con.execute("SELECT name, sort_order FROM categories ORDER BY sort_order, name").fetchall()
            if has_cat_tbl
            else []
        )
        uncat_idx = cls.get_meta(con, "cat_uncat_index") or ""
        pm_cfg = cls.get_meta(con, "privacy_mask_config") or ""
        digest_src = json.dumps(
            {
                "a": [list(r) for r in acc_rows],
                "i": [list(r) for r in id_rows],
                "l": [list(r) for r in lnk_rows],
                "h": hist_cnt,
                "c": [list(r) for r in cat_rows],
                "cu": uncat_idx,
                "pm": pm_cfg,
            },
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        return {
            "rev": rev,
            "updated_at": updated_at,
            "edit_id": edit_id,
            "edit_history": [str(x) for x in hist if x],
            "accounts": len(acc_rows),
            "identities": len(id_rows),
            "content_hash": hashlib.sha256(digest_src).hexdigest(),
        }

    def inspect_local_summary(self, key: bytes) -> dict:
        """读取当前内存密码库的修订号与摘要。"""
        self._ensure_mounted(key)
        with self._io_lock:
            return self._summarize_con(self._mem_con)

    @classmethod
    def inspect_pwv1_bytes(
        cls,
        raw: bytes,
        key: bytes | None = None,
        password: str | None = None,
    ) -> tuple[dict, bytes]:
        """校验并读取一份 PWV1 备份容器的内容摘要（不修改本地库）。"""
        header_meta, nonce, ct = cls._parse_pwv1_bytes(raw)
        sqlite_bytes = None
        matched_key = None
        if key is not None:
            try:
                sqlite_bytes = AESGCM(key).decrypt(nonce, ct, _PWV1_MAGIC)
                matched_key = key
            except Exception:
                sqlite_bytes = None
        if sqlite_bytes is None and password:
            salt = header_meta.get("salt") or ""
            check = header_meta.get("check") or ""
            kdf_n = parse_kdf_n(header_meta.get("kdf_n"))
            if salt and check:
                cands = []
                for base in (password, password.strip()):
                    for c in password_candidates(base):
                        if c not in cands:
                            cands.append(c)
                for cand in cands:
                    try:
                        k_cand = derive(cand, salt, n=kdf_n)
                        if decrypt(k_cand, check) == "vault-ok":
                            sqlite_bytes = AESGCM(k_cand).decrypt(nonce, ct, _PWV1_MAGIC)
                            matched_key = k_cand
                            break
                    except Exception:
                        continue
        if sqlite_bytes is None or matched_key is None:
            raise PermissionError("云端备份密钥不匹配")

        tmp_con = sqlite3.connect(":memory:")
        try:
            tmp_con.deserialize(cls._normalize_sqlite_bytes(sqlite_bytes))
            cls._configure_mem_con(tmp_con)
            tables = {
                r[0] for r in tmp_con.execute("SELECT name FROM sqlite_master WHERE type='table'")
            }
            if not {"meta", "accounts", "identities"}.issubset(tables):
                raise ValueError("密码库结构不完整")
            return cls._summarize_con(tmp_con), matched_key
        except PermissionError:
            raise
        except Exception as exc:
            raise ValueError("密码库密文内部损坏") from exc
        finally:
            tmp_con.close()

    @staticmethod
    def compare_freshness(local: dict, cloud: dict) -> str:
        """比较本地与云端版本的血缘新鲜度：in_sync / local_newer / cloud_newer / diverged。"""
        l_id = local.get("edit_id") or ""
        c_id = cloud.get("edit_id") or ""
        l_rev = int(local.get("rev") or 0)
        c_rev = int(cloud.get("rev") or 0)
        if l_id and c_id and l_id == c_id:
            return "in_sync"
        if not l_id and not c_id:
            return "in_sync" if local.get("content_hash") == cloud.get("content_hash") else "diverged"
        if c_id and c_id in (local.get("edit_history") or []) and l_rev > c_rev:
            return "local_newer"
        if l_id and l_id in (cloud.get("edit_history") or []) and c_rev > l_rev:
            return "cloud_newer"
        if (not c_id or not l_id) and local.get("content_hash") == cloud.get("content_hash"):
            return "in_sync"
        return "diverged"

    def replace_with_pwv1_bytes(self, raw: bytes, key: bytes):
        """校验并用云端 PWV1 快照原子替换当前本地库及内存实例。"""
        header_meta, nonce, ct = self._parse_pwv1_bytes(raw)
        sqlite_bytes = self._normalize_sqlite_bytes(AESGCM(key).decrypt(nonce, ct, _PWV1_MAGIC))
        needs_header_scrub = any(k not in _PUBLIC_HEADER_META_KEYS for k in header_meta)
        with self._io_lock:
            mem_con = sqlite3.connect(":memory:", check_same_thread=False)
            try:
                mem_con.deserialize(sqlite_bytes)
                self._configure_mem_con(mem_con)
                schema_changed = self._ensure_schema(mem_con)
                public_header = self._mount_pwv1_con(mem_con, header_meta)
                if needs_header_scrub or schema_changed:
                    mem_con.execute("DELETE FROM meta WHERE key IN ('hint', 'hint_positions')")
                    mem_con.commit()
                    blob = self._build_pwv1_bytes(self._extract_header_meta(mem_con), self._serialize_mem_con(mem_con), key)
                else:
                    blob = raw
                self._atomic_write_bytes(blob)
            except Exception:
                mem_con.close()
                raise
            if self._mem_con is not None:
                try:
                    self._mem_con.close()
                except Exception:
                    pass
            self._mem_con = mem_con
            self._key = key
            self._header_meta = public_header

    def commit_pending(self, key: bytes, pending_items: list[dict]) -> int:
        """把内存暂存的账号批量加密落库并自动查重/创建绑定身份。"""
        if not pending_items:
            return 0
        self._ensure_mounted(key)
        count = 0
        today = self._today_iso()
        now = self._now_iso()
        with self.connect() as con:
            self._materialize_categories_con(con, now)
            for item in pending_items:
                pw_enc = encrypt(key, item["password"]) if isinstance(item.get("password"), str) and item["password"] else None
                cat = self._normalize_category_input(item.get("category"))
                if cat:
                    self._ensure_category_exists_con(con, cat, now)
                cur = con.execute(
                    "INSERT INTO accounts(platform,username,url,category,note,password_enc,created_at,updated_at) "
                    "VALUES(?,?,?,?,?,?,?,?)",
                    (
                        item.get("platform", ""),
                        item.get("username", ""),
                        item.get("url", ""),
                        cat,
                        item.get("note", ""),
                        pw_enc,
                        item.get("created_at") or today,
                        now,
                    ),
                )
                aid = cur.lastrowid
                uname_lower = (item.get("username") or "").strip().lower()
                is_host = is_native_email_account(item.get("platform", ""), uname_lower)
                for kind, val in (("phone", item.get("phone")), ("email", item.get("email"))):
                    val = (val or "").strip()
                    if not val:
                        continue
                    if kind == "email" and is_host and val.lower() == uname_lower:
                        continue
                    row = con.execute(
                        "SELECT id FROM identities WHERE kind=? AND lower(value)=lower(?)",
                        (kind, val),
                    ).fetchone()
                    if row:
                        iid = row["id"]
                    else:
                        iid = con.execute(
                            "INSERT INTO identities(kind,value,ownership,created_at,updated_at) "
                            "VALUES(?,?,?,?,?)",
                            (kind, val, "self", today, now),
                        ).lastrowid
                    con.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        (aid, iid, "bound"),
                    )
                count += 1
            if count > 0:
                self._bump_revision_con(con)
        return count

    def save_account(self, key: bytes, body: dict) -> int:
        """新增或编辑账号，并在同一事务中同步密码历史、TOTP、自定义字段及身份绑定。"""
        self._ensure_mounted(key)
        aid = body.get("id")
        platform = (body.get("platform") or "").strip()
        if not platform:
            raise ValueError("平台名不能为空")

        username = (body.get("username") or "").strip()
        url = (body.get("url") or "").strip()
        category = self._normalize_category_input(body.get("category"))
        note = (body.get("note") or "").strip()
        today = self._today_iso()
        now = self._now_iso()

        # 提前校验 TOTP 与自定义字段，避免写入半截出错
        totp_supplied = "totp_secret" in body
        totp_enc = None
        if totp_supplied:
            raw_totp = (body.get("totp_secret") or "").strip()
            if raw_totp:
                parse_totp_secret(raw_totp)
                totp_enc = encrypt(key, raw_totp)

        cf_supplied = "custom_fields" in body
        cleaned_cf = []
        if cf_supplied:
            raw_cf = body.get("custom_fields") or []
            if not isinstance(raw_cf, list):
                raise ValueError("自定义字段格式无效")
            for item in raw_cf:
                if not isinstance(item, dict):
                    continue
                lbl = str(item.get("label") or "").strip()
                val = str(item.get("value") or "").strip()
                # 防止普通自定义字段误占或伪造备用验证码保留名
                if lbl == RECOVERY_CODES_FIELD_LABEL:
                    continue
                if not lbl and not val:
                    continue
                cleaned_cf.append({
                    "label": lbl or "字段",
                    "value": val,
                    "secret": bool(item.get("secret")),
                })

        rc_supplied = "recovery_codes" in body
        cleaned_rc: list[str] = []
        if rc_supplied:
            raw_rc = body.get("recovery_codes")
            if raw_rc is None:
                cleaned_rc = []
            elif isinstance(raw_rc, list):
                cleaned_rc = normalize_recovery_codes_list(raw_rc)
            elif isinstance(raw_rc, str):
                cleaned_rc, _ = parse_recovery_codes(raw_rc)
            else:
                raise ValueError("备用验证码格式无效")

        record_pw_hist = bool(body.get("record_password_history", True))

        with self.connect() as con:
            self._materialize_categories_con(con, now)
            if category:
                self._ensure_category_exists_con(con, category, now)
            old_cf_enc = None
            if aid:
                existing = con.execute(
                    "SELECT id, password_enc, custom_fields_enc FROM accounts WHERE id=?", (aid,)
                ).fetchone()
                if not existing:
                    raise LookupError("账号不存在")
                con.execute(
                    "UPDATE accounts SET platform=?,username=?,url=?,category=?,note=?,updated_at=? WHERE id=?",
                    (platform, username, url, category, note, now, aid),
                )
                old_enc = existing["password_enc"]
                old_cf_enc = existing["custom_fields_enc"]
            else:
                pinned = 1 if body.get("pinned") else 0
                cur = con.execute(
                    "INSERT INTO accounts(platform,username,url,category,note,password_enc,pinned,created_at,updated_at) "
                    "VALUES(?,?,?,?,?,?,?,?,?)",
                    (platform, username, url, category, note, None, pinned, today, now),
                )
                aid = cur.lastrowid
                old_enc = None

            if "pinned" in body and aid:
                con.execute("UPDATE accounts SET pinned=? WHERE id=?", (1 if body.get("pinned") else 0, aid))

            if body.get("clear_password"):
                if record_pw_hist:
                    self._record_password_history(con, aid, old_enc)
                con.execute("UPDATE accounts SET password_enc=NULL, updated_at=? WHERE id=?", (now, aid))
            elif "password" in body and body.get("password") not in (None, "", "\u2022" * 8):
                new_plain = str(body["password"])
                same_as_old = False
                if old_enc:
                    try:
                        same_as_old = decrypt(key, old_enc) == new_plain
                    except Exception:
                        same_as_old = False
                if not same_as_old:
                    if record_pw_hist:
                        self._record_password_history(con, aid, old_enc)
                    con.execute(
                        "UPDATE accounts SET password_enc=?, updated_at=? WHERE id=?",
                        (encrypt(key, new_plain), now, aid),
                    )

            if totp_supplied:
                con.execute("UPDATE accounts SET totp_enc=?, updated_at=? WHERE id=?", (totp_enc, now, aid))
            if cf_supplied or rc_supplied:
                cur_normal, cur_rc = self._split_custom_fields_enc(key, old_cf_enc, ignore_errors=True)
                final_normal = cleaned_cf if cf_supplied else cur_normal
                final_rc = cleaned_rc if rc_supplied else cur_rc
                final_cf_enc = self._pack_custom_fields_enc(key, final_normal, final_rc)
                con.execute("UPDATE accounts SET custom_fields_enc=?, updated_at=? WHERE id=?", (final_cf_enc, now, aid))

            # 可选全量同步已有身份勾选
            if "identity_ids" in body and isinstance(body.get("identity_ids"), list):
                wanted = []
                for x in body["identity_ids"]:
                    try:
                        wanted.append(int(x))
                    except (TypeError, ValueError):
                        continue
                current = [
                    r["identity_id"]
                    for r in con.execute("SELECT identity_id FROM links WHERE account_id=?", (aid,))
                ]
                for iid in set(current) - set(wanted):
                    con.execute("DELETE FROM links WHERE account_id=? AND identity_id=?", (aid, iid))
                for iid in wanted:
                    con.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        (aid, iid, "bound"),
                    )

            # 可选顺手新建并绑定身份（手机号 / 邮箱）
            if isinstance(body.get("new_identities"), list):
                is_host = is_native_email_account(platform, username)
                for item in body["new_identities"]:
                    if not isinstance(item, dict):
                        continue
                    kind = (item.get("kind") or "email").strip()
                    val = (item.get("value") or "").strip()
                    if not val:
                        continue
                    if kind == "email" and is_host and val.lower() == username.lower():
                        continue
                    row = con.execute(
                        "SELECT id FROM identities WHERE kind=? AND lower(value)=lower(?)",
                        (kind, val),
                    ).fetchone()
                    if row:
                        iid = row["id"]
                    else:
                        iid = con.execute(
                            "INSERT INTO identities(kind,value,ownership,created_at,updated_at) VALUES(?,?,?,?,?)",
                            (kind, val, (item.get("ownership") or "self").strip(), today, now),
                        ).lastrowid
                    con.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        (aid, iid, "bound"),
                    )
            self._bump_revision_con(con)
        return int(aid)

    def pin_account(self, account_id: int, pinned: bool) -> bool:
        with self.connect() as con:
            cur = con.execute(
                "UPDATE accounts SET pinned=? WHERE id=?",
                (1 if pinned else 0, account_id),
            )
            if cur.rowcount > 0:
                self._bump_revision_con(con)
                return True
            return False

    def create_category(self, key: bytes, name: str, allow_existing: bool = False) -> str:
        """新建分组（允许空分组持久化），保留并递增同步修订号。"""
        clean = (name or "").strip() if isinstance(name, str) else ""
        if not clean:
            raise ValueError("分组名称不能为空")
        if len(clean) > 60:
            raise ValueError("分组名称不能超过 60 个字")
        if clean == "未分类":
            raise ValueError("「未分类」为系统默认分组名称")
        self._ensure_mounted(key)
        now = self._now_iso()
        with self.connect() as con:
            self._materialize_categories_con(con, now)
            if con.execute("SELECT 1 FROM categories WHERE name=?", (clean,)).fetchone():
                if not allow_existing:
                    raise ValueError("该分组已存在")
                return clean
            self._ensure_category_exists_con(con, clean, now)
            self._bump_revision_con(con)
        return clean

    def rename_category(self, key: bytes, old_name: str, new_name: str) -> dict:
        """重命名分组并同步更新组内全部账号分类（若新名已存在则自动合并）。"""
        old_clean = (old_name or "").strip() if isinstance(old_name, str) else ""
        new_clean = (new_name or "").strip() if isinstance(new_name, str) else ""
        if not new_clean:
            raise ValueError("新分组名称不能为空")
        if len(new_clean) > 60:
            raise ValueError("分组名称不能超过 60 个字")
        if new_clean == "未分类":
            raise ValueError("「未分类」为系统默认分组名称")
        self._ensure_mounted(key)
        now = self._now_iso()
        with self.connect() as con:
            self._materialize_categories_con(con, now)
            if old_clean in ("", "未分类"):
                cur = con.execute(
                    "UPDATE accounts SET category=?, updated_at=? "
                    "WHERE category IS NULL OR TRIM(category)='' OR TRIM(category)='未分类'",
                    (new_clean, now),
                )
                cat_created = self._ensure_category_exists_con(con, new_clean, now)
                if cur.rowcount > 0 or cat_created:
                    self._bump_revision_con(con)
                return {"name": new_clean, "updated_accounts": cur.rowcount}

            if old_clean == new_clean:
                return {"name": new_clean, "updated_accounts": 0}

            old_in_cat = con.execute("SELECT 1 FROM categories WHERE name=?", (old_clean,)).fetchone()
            old_in_acc = con.execute("SELECT 1 FROM accounts WHERE category=?", (old_clean,)).fetchone()
            if not old_in_cat and not old_in_acc:
                raise LookupError("原分组不存在")

            target_exists = con.execute("SELECT 1 FROM categories WHERE name=?", (new_clean,)).fetchone()
            if target_exists:
                con.execute("DELETE FROM categories WHERE name=?", (old_clean,))
                rows = con.execute("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC").fetchall()
                for idx, r in enumerate(rows):
                    con.execute("UPDATE categories SET sort_order=? WHERE name=?", (idx, r["name"]))
            elif old_in_cat:
                con.execute(
                    "UPDATE categories SET name=?, updated_at=? WHERE name=?",
                    (new_clean, now, old_clean),
                )
            else:
                self._ensure_category_exists_con(con, new_clean, now)

            cur = con.execute(
                "UPDATE accounts SET category=?, updated_at=? WHERE category=?",
                (new_clean, now, old_clean),
            )
            self._bump_revision_con(con)
            return {"name": new_clean, "updated_accounts": cur.rowcount}

    def delete_category(self, key: bytes, name: str) -> dict:
        """删除分组：仅移除分组并将原组内账号归回「未分类」，绝不删除任何账号本身。"""
        clean = (name or "").strip() if isinstance(name, str) else ""
        if not clean or clean == "未分类":
            raise ValueError("「未分类」是默认兜底分组，不能删除")
        self._ensure_mounted(key)
        now = self._now_iso()
        with self.connect() as con:
            self._materialize_categories_con(con, now)
            del_cnt = con.execute("DELETE FROM categories WHERE name=?", (clean,)).rowcount
            acc_cur = con.execute(
                "UPDATE accounts SET category='', updated_at=? WHERE category=?",
                (now, clean),
            )
            if del_cnt == 0 and acc_cur.rowcount == 0:
                raise LookupError("分组不存在")
            rows = con.execute("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC").fetchall()
            for idx, r in enumerate(rows):
                con.execute("UPDATE categories SET sort_order=? WHERE name=?", (idx, r["name"]))
            self._bump_revision_con(con)
            return {"deleted": clean, "moved_to_uncategorized": acc_cur.rowcount}

    def reorder_categories(
        self,
        key: bytes,
        order: list,
        uncategorized_index: int | None = None,
    ) -> list[str]:
        """持久化侧边栏命名分组顺序与「未分类」锚点位置（仅写入加密 SQLite 内）。"""
        if not isinstance(order, list):
            raise ValueError("排序列表格式无效")
        cleaned: list[str] = []
        seen: set[str] = set()
        for raw in order:
            c = self._normalize_category_input(raw)
            if not c or c in seen:
                continue
            if len(c) > 60:
                raise ValueError("分组名称不能超过 60 个字")
            seen.add(c)
            cleaned.append(c)

        new_uncat_str: str | None = None
        if uncategorized_index is not None and not isinstance(uncategorized_index, bool):
            try:
                new_uncat_str = str(max(0, int(uncategorized_index)))
            except (TypeError, ValueError) as exc:
                raise ValueError("未分类排序位置无效") from exc

        self._ensure_mounted(key)
        now = self._now_iso()
        with self.connect() as con:
            self._materialize_categories_con(con, now)
            cur_names = [
                str(r["name"])
                for r in con.execute("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC").fetchall()
            ]
            cur_set = set(cur_names)
            cur_uncat = self.get_meta(con, "cat_uncat_index")
            final_order = list(cleaned)
            for cname in cur_names:
                if cname not in seen:
                    final_order.append(cname)
            if new_uncat_str is None:
                new_uncat_str = cur_uncat

            if final_order != cur_names or new_uncat_str != cur_uncat:
                for idx, cname in enumerate(final_order):
                    if cname in cur_set:
                        con.execute(
                            "UPDATE categories SET sort_order=?, updated_at=? WHERE name=?",
                            (idx, now, cname),
                        )
                    else:
                        con.execute(
                            "INSERT INTO categories(name, sort_order, created_at, updated_at) VALUES(?,?,?,?)",
                            (cname, idx, now, now),
                        )
                if new_uncat_str is not None:
                    self.set_meta(con, "cat_uncat_index", new_uncat_str)
                self._bump_revision_con(con)
            return final_order

    def batch_set_category(self, key: bytes, account_ids: list, category: str | None) -> dict:
        """批量修改多个账号的所属分组（支持归回「未分类」或顺手创建新分组）。"""
        if not isinstance(account_ids, list) or not account_ids:
            raise ValueError("请先选择至少一个账号")
        ids: list[int] = []
        seen_ids: set[int] = set()
        for raw_id in account_ids:
            if isinstance(raw_id, bool):
                continue
            try:
                aid = int(raw_id)
            except (TypeError, ValueError):
                continue
            if aid > 0 and aid not in seen_ids:
                seen_ids.add(aid)
                ids.append(aid)
        if not ids:
            raise ValueError("请先选择至少一个账号")

        raw_cat = (category or "").strip() if isinstance(category, str) else (str(category).strip() if category is not None else "")
        if len(raw_cat) > 60:
            raise ValueError("分组名称不能超过 60 个字")
        cat = self._normalize_category_input(raw_cat)

        self._ensure_mounted(key)
        now = self._now_iso()
        placeholders = ",".join("?" for _ in ids)
        with self.connect() as con:
            matched_cnt = con.execute(
                f"SELECT COUNT(*) FROM accounts WHERE id IN ({placeholders})",
                tuple(ids),
            ).fetchone()[0]
            if matched_cnt == 0:
                raise LookupError("未找到所选账号")
            self._materialize_categories_con(con, now)
            cat_created = self._ensure_category_exists_con(con, cat, now) if cat else False
            cur = con.execute(
                f"UPDATE accounts SET category=?, updated_at=? WHERE id IN ({placeholders}) AND COALESCE(category, '') != ?",
                (cat, now, *ids, cat),
            )
            if cur.rowcount > 0 or cat_created:
                self._bump_revision_con(con)
            return {"category": cat, "updated": cur.rowcount, "total_selected": matched_cnt}

    def _best_effort_wal_truncate(self):
        """仅在尚未迁移的 legacy_sqlite 模式下截断 WAL，PWV1 容器全程无外部 WAL。"""
        with self._io_lock:
            if self._mem_con is not None:
                return
            try:
                if self._file_kind() != "legacy_sqlite":
                    return
            except (OSError, ValueError):
                return
        try:
            con = sqlite3.connect(self.db_path, timeout=2.0, isolation_level=None)
            try:
                con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            finally:
                con.close()
        except sqlite3.Error:
            pass

    def save_identity(self, body: dict) -> int:
        iid = body.get("id")
        kind = (body.get("kind") or "email").strip()
        if kind not in ("email", "phone", "other"):
            kind = "other"
        value = (body.get("value") or "").strip()
        if not value:
            raise ValueError("邮箱/号码不能为空")
        label = (body.get("label") or "").strip()
        ownership = (body.get("ownership") or "self").strip()
        if ownership not in ("self", "other"):
            ownership = "self"
        owner_note = (body.get("owner_note") or "").strip()
        note = (body.get("note") or "").strip()
        now = self._now_iso()
        today = self._today_iso()

        with self.connect() as con:
            if iid:
                con.execute(
                    "UPDATE identities SET kind=?,value=?,label=?,ownership=?,owner_note=?,note=?,updated_at=? WHERE id=?",
                    (kind, value, label, ownership, owner_note, note, now, iid),
                )
            else:
                cur = con.execute(
                    "INSERT INTO identities(kind,value,label,ownership,owner_note,note,created_at,updated_at) "
                    "VALUES(?,?,?,?,?,?,?,?)",
                    (kind, value, label, ownership, owner_note, note, today, now),
                )
                iid = cur.lastrowid
            self._bump_revision_con(con)
        return int(iid)

    # ---------- 回收站 ----------
    # 设计：删账号/身份时先把整条快照（含密码历史与绑定关系）写进 trash 表，再做原来的真删。
    # 这样同步语义完全不变（删就是删，另一端不会因为「表里还在」把条目推回来），
    # 回收站只是本机一份可恢复的备份；跨端同步来的删除也会在删的那一端进回收站。

    TRASH_LIMIT = 200

    def _snapshot_account_con(self, con: sqlite3.Connection, account_id: int) -> dict | None:
        row = con.execute("SELECT * FROM accounts WHERE id=?", (account_id,)).fetchone()
        if row is None:
            return None
        history = [dict(r) for r in con.execute(
            "SELECT password_enc, changed_at FROM password_history WHERE account_id=? ORDER BY id",
            (account_id,),
        )]
        links = [dict(r) for r in con.execute(
            "SELECT l.relation, l.identity_uid, i.uid AS ident_uid "
            "FROM links l LEFT JOIN identities i ON i.id = l.identity_id "
            "WHERE l.account_id=?",
            (account_id,),
        )]
        for link in links:
            # uid 回填是写盘时才做的，删得早的时候外键列可能还是空，用父表 uid 兜底
            if not link.get("identity_uid"):
                link["identity_uid"] = link.get("ident_uid") or ""
        return {"account": dict(row), "history": history, "links": links}

    def _snapshot_identity_con(self, con: sqlite3.Connection, identity_id: int) -> dict | None:
        row = con.execute("SELECT * FROM identities WHERE id=?", (identity_id,)).fetchone()
        if row is None:
            return None
        links = [dict(r) for r in con.execute(
            "SELECT l.relation, l.account_uid, a.uid AS acc_uid "
            "FROM links l LEFT JOIN accounts a ON a.id = l.account_id "
            "WHERE l.identity_id=?",
            (identity_id,),
        )]
        for link in links:
            if not link.get("account_uid"):
                link["account_uid"] = link.get("acc_uid") or ""
        return {"identity": dict(row), "links": links}

    def _push_trash_con(self, con: sqlite3.Connection, entity: str, entity_uid: str,
                        label: str, payload: dict) -> None:
        con.execute(
            "INSERT INTO trash(entity, entity_uid, label, payload, deleted_at) VALUES(?,?,?,?,?)",
            (entity, entity_uid or "", label or "", json.dumps(payload, ensure_ascii=False), self._now_iso()),
        )
        # 回收站只留最近 N 条，超出的按先进先出清掉（否则库会越删越大）
        overflow = con.execute("SELECT COUNT(*) FROM trash").fetchone()[0] - self.TRASH_LIMIT
        if overflow > 0:
            con.execute(
                "DELETE FROM trash WHERE id IN (SELECT id FROM trash ORDER BY id LIMIT ?)",
                (overflow,),
            )

    # ---------- 加密附件 ----------
    # 设计：附件不进回收站（否则一次误删账号就背上一大块体积），删账号时一并硬删；
    # 加密用库密钥单独封一层（每条独立 nonce + AAD 区分用途），跟着 PWV1 容器一起落盘。
    # 体积上限写死，是因为 PWV1 每次任意写入都要全库 serialize + 重新加密 + 整文件替换：
    # 附件越多，每一次日常修改都越慢。
    ATTACH_MAX_BYTES = 2 * 1024 * 1024
    ATTACH_MAX_PER_ACCOUNT = 10
    ATTACH_MAX_TOTAL_BYTES = 20 * 1024 * 1024
    _ATTACH_AAD = b"pwgraph-attachment-v1"

    def _seal_bytes(self, key: bytes, data: bytes) -> bytes:
        nonce = secrets.token_bytes(12)
        return nonce + AESGCM(key).encrypt(nonce, data, self._ATTACH_AAD)

    def _open_bytes(self, key: bytes, blob: bytes) -> bytes:
        raw = bytes(blob)
        if len(raw) <= 12:
            raise ValueError("附件数据已损坏")
        return AESGCM(key).decrypt(raw[:12], raw[12:], self._ATTACH_AAD)

    def _rekey_enc_fields(self, node, old_key: bytes, new_key: bytes) -> bool:
        """把快照 JSON 里所有 *_enc 字段换成新钥匙的密文；返回是否真的改过。

        用于换主密码时同步重封回收站里的快照：快照是整行备份，里面嵌着密码/2FA/
        2FA／自定义字段的字段级密文，不跟着换就会变成解不开的废数据。
        任一字段解不开就直接把异常抛给上层——不能局部成功、局部跳过。
        """
        changed = False
        if isinstance(node, dict):
            for k, v in list(node.items()):
                if isinstance(v, str) and k.endswith("_enc") and v:
                    node[k] = encrypt(new_key, decrypt(old_key, v))
                    changed = True
                elif isinstance(v, (dict, list)):
                    changed = self._rekey_enc_fields(v, old_key, new_key) or changed
        elif isinstance(node, list):
            for item in node:
                changed = self._rekey_enc_fields(item, old_key, new_key) or changed
        return changed

    def add_attachment(self, key: bytes, account_id: int, name: str, mime: str, data: bytes) -> dict:
        """新增一个加密附件；超限直接报人话，不做静默截断。"""
        self._ensure_mounted(key)
        label = (name or "").strip()
        if not label:
            raise ValueError("附件名不能为空")
        if not data:
            raise ValueError("附件是空的")
        if len(data) > self.ATTACH_MAX_BYTES:
            raise ValueError(f"单个附件不能超过 {self.ATTACH_MAX_BYTES // (1024 * 1024)} MB")
        with self.connect() as con:
            acc = con.execute("SELECT uid FROM accounts WHERE id=?", (account_id,)).fetchone()
            if acc is None:
                raise ValueError("账号不存在")
            count = con.execute(
                "SELECT COUNT(*) FROM attachments WHERE account_id=?", (account_id,)
            ).fetchone()[0]
            if count >= self.ATTACH_MAX_PER_ACCOUNT:
                raise ValueError(f"每个账号最多 {self.ATTACH_MAX_PER_ACCOUNT} 个附件")
            total = con.execute("SELECT COALESCE(SUM(size),0) FROM attachments").fetchone()[0]
            if total + len(data) > self.ATTACH_MAX_TOTAL_BYTES:
                raise ValueError(
                    f"附件总量不能超过 {self.ATTACH_MAX_TOTAL_BYTES // (1024 * 1024)} MB，请先删掉一些"
                )
            cur = con.execute(
                "INSERT INTO attachments(account_id, account_uid, name, mime, size, data_enc, created_at) "
                "VALUES(?,?,?,?,?,?,?)",
                (account_id, acc["uid"], label, (mime or "").strip(), len(data),
                 self._seal_bytes(key, data), self._now_iso()),
            )
            new_id = int(cur.lastrowid)
            self._bump_revision_con(con)
        return {"id": new_id, "name": label, "size": len(data)}

    def list_attachments(self, account_id: int) -> list[dict]:
        """列表只给元信息，不回传密文——UI 不需要，也没必要把几 MB 塞进 JSON。"""
        with self.connect() as con:
            rows = con.execute(
                "SELECT id, name, mime, size, created_at FROM attachments WHERE account_id=? ORDER BY id",
                (account_id,),
            ).fetchall()
        return [dict(r) for r in rows]

    def get_attachment(self, key: bytes, attachment_id: int) -> dict | None:
        self._ensure_mounted(key)
        with self.connect() as con:
            row = con.execute(
                "SELECT id, name, mime, size, data_enc FROM attachments WHERE id=?", (attachment_id,)
            ).fetchone()
        if row is None:
            return None
        return {
            "id": row["id"],
            "name": row["name"],
            "mime": row["mime"] or "",
            "size": row["size"],
            "data": self._open_bytes(key, row["data_enc"]),
        }

    def delete_attachment(self, attachment_id: int) -> bool:
        with self.connect() as con:
            count = con.execute("DELETE FROM attachments WHERE id=?", (attachment_id,)).rowcount
            if count:
                self._bump_revision_con(con)
        return bool(count)

    def delete_account(self, account_id: int):
        """删除账号：先把整条快照放进回收站，再做原来的真删。"""
        with self.connect() as con:
            snapshot = self._snapshot_account_con(con, account_id)
            if snapshot is None:
                return
            self._push_trash_con(
                con, "account",
                str(snapshot["account"].get("uid") or ""),
                str(snapshot["account"].get("platform") or ""),
                snapshot,
            )
            c1 = con.execute("DELETE FROM password_history WHERE account_id=?", (account_id,)).rowcount
            c2 = con.execute("DELETE FROM links WHERE account_id=?", (account_id,)).rowcount
            # 附件不进回收站：一个账号最多 2MB×10，背进快照会让回收站失控，
            # 删除确认框里会明确告知「附件一起删」。
            con.execute("DELETE FROM attachments WHERE account_id=?", (account_id,))
            c3 = con.execute("DELETE FROM accounts WHERE id=?", (account_id,)).rowcount
            if c1 or c2 or c3:
                self._bump_revision_con(con)
        self._best_effort_wal_truncate()

    def list_trash(self) -> list[dict]:
        """回收站列表：只给摘要，不回传 payload（里面是整条密文与历史）。"""
        with self.connect() as con:
            rows = con.execute(
                "SELECT id, entity, entity_uid, label, deleted_at FROM trash ORDER BY id DESC"
            ).fetchall()
        return [dict(r) for r in rows]

    def restore_trash(self, trash_id: int) -> dict:
        """把一条回收站记录恢复成正式条目。

        能恢复多少算多少：身份节点可能已经被单独删掉，那一部分绑定就跳过；
        原 uid 已存在（另一端已经恢复或重建过）时直接拒绝，不让同一账号变成两份。
        """
        with self.connect() as con:
            row = con.execute("SELECT * FROM trash WHERE id=?", (trash_id,)).fetchone()
            if row is None:
                raise ValueError("回收站里没有这条记录")
            entity = row["entity"]
            payload = json.loads(row["payload"])
            if entity == "account":
                acc = dict(payload.get("account") or {})
                if not acc:
                    raise ValueError("这条快照已损坏，无法恢复")
                uid = str(acc.get("uid") or "")
                if uid and con.execute("SELECT 1 FROM accounts WHERE uid=?", (uid,)).fetchone():
                    raise ValueError("这个账号已经恢复过，或已在另一端重建，不用再恢复")
                # 老库快照可能没有 uid：先补齐再插，后面的密码历史与绑定才能挂到同一个 uid 上
                if not uid:
                    uid = self._new_uid()
                    acc["uid"] = uid
                # 快照是历史版本写的，列可能已经变了，按当前表结构过滤，不让旧快照直接报错
                valid_cols = {r[1] for r in con.execute("PRAGMA table_info(accounts)")}
                if "updated_at" in valid_cols:
                    acc["updated_at"] = self._now_iso()   # 恢复等于一次写入，时间要刷新
                cols = [k for k in acc.keys() if k != "id" and k in valid_cols]
                placeholders = ",".join("?" for _ in cols)
                cur = con.execute(
                    f"INSERT INTO accounts({','.join(cols)}) VALUES({placeholders})",
                    tuple(acc.get(k) for k in cols),
                )
                new_id = int(cur.lastrowid)
                for item in payload.get("history") or []:
                    con.execute(
                        "INSERT INTO password_history(account_id, account_uid, password_enc, changed_at) "
                        "VALUES(?,?,?,?)",
                        (new_id, uid or None, item.get("password_enc"), item.get("changed_at")),
                    )
                link_cols = {r[1] for r in con.execute("PRAGMA table_info(links)")}
                relinked = 0
                for link in payload.get("links") or []:
                    identity_uid = str(link.get("identity_uid") or "")
                    if not identity_uid:
                        continue
                    ident = con.execute(
                        "SELECT id FROM identities WHERE uid=?", (identity_uid,)
                    ).fetchone()
                    if ident is None:
                        continue
                    # 跨端外键列一并写回：否则这条绑定再次被删除时快照会丢身份引用
                    sql_cols = ["account_id", "identity_id", "relation"]
                    values = [new_id, ident["id"], link.get("relation") or "bound"]
                    if "account_uid" in link_cols:
                        sql_cols.append("account_uid")
                        values.append(uid)
                    if "identity_uid" in link_cols:
                        sql_cols.append("identity_uid")
                        values.append(identity_uid)
                    con.execute(
                        f"INSERT OR IGNORE INTO links({','.join(sql_cols)}) "
                        f"VALUES({','.join('?' for _ in sql_cols)})",
                        tuple(values),
                    )
                    relinked += 1
                con.execute("DELETE FROM trash WHERE id=?", (trash_id,))
                self._bump_revision_con(con)
                return {"entity": "account", "id": new_id, "links": relinked}
            if entity == "identity":
                ident_raw = dict(payload.get("identity") or {})
                if not ident_raw:
                    raise ValueError("这条快照已损坏，无法恢复")
                uid = str(ident_raw.get("uid") or "")
                if uid and con.execute("SELECT 1 FROM identities WHERE uid=?", (uid,)).fetchone():
                    raise ValueError("这个身份已经恢复过，不用再恢复")
                if not uid:
                    uid = self._new_uid()
                    ident_raw["uid"] = uid
                valid_cols = {r[1] for r in con.execute("PRAGMA table_info(identities)")}
                if "updated_at" in valid_cols:
                    ident_raw["updated_at"] = self._now_iso()
                cols = [k for k in ident_raw.keys() if k != "id" and k in valid_cols]
                placeholders = ",".join("?" for _ in cols)
                cur = con.execute(
                    f"INSERT INTO identities({','.join(cols)}) VALUES({placeholders})",
                    tuple(ident_raw.get(k) for k in cols),
                )
                new_id = int(cur.lastrowid)
                link_cols = {r[1] for r in con.execute("PRAGMA table_info(links)")}
                relinked = 0
                for link in payload.get("links") or []:
                    account_uid = str(link.get("account_uid") or "")
                    if not account_uid:
                        continue
                    acc = con.execute(
                        "SELECT id FROM accounts WHERE uid=?", (account_uid,)
                    ).fetchone()
                    if acc is None:
                        continue
                    sql_cols = ["account_id", "identity_id", "relation"]
                    values = [acc["id"], new_id, link.get("relation") or "bound"]
                    if "account_uid" in link_cols:
                        sql_cols.append("account_uid")
                        values.append(account_uid)
                    if "identity_uid" in link_cols:
                        sql_cols.append("identity_uid")
                        values.append(uid)
                    con.execute(
                        f"INSERT OR IGNORE INTO links({','.join(sql_cols)}) "
                        f"VALUES({','.join('?' for _ in sql_cols)})",
                        tuple(values),
                    )
                    relinked += 1
                con.execute("DELETE FROM trash WHERE id=?", (trash_id,))
                self._bump_revision_con(con)
                return {"entity": "identity", "id": new_id, "links": relinked}
            raise ValueError("未知的回收站类型")

    def purge_trash(self, trash_id: int | None = None) -> int:
        """彻底删除回收站里的条目；传 None 则清空。回收站不参与同步，所以不动 revision。"""
        with self.connect() as con:
            if trash_id is None:
                count = con.execute("DELETE FROM trash").rowcount
            else:
                count = con.execute("DELETE FROM trash WHERE id=?", (trash_id,)).rowcount
        return int(count)

    def delete_identity(self, identity_id: int):
        """删除身份：同样先快照进回收站，再真删。"""
        with self.connect() as con:
            snapshot = self._snapshot_identity_con(con, identity_id)
            if snapshot is None:
                return
            self._push_trash_con(
                con, "identity",
                str(snapshot["identity"].get("uid") or ""),
                str(snapshot["identity"].get("value") or ""),
                snapshot,
            )
            c1 = con.execute("DELETE FROM links WHERE identity_id=?", (identity_id,)).rowcount
            c2 = con.execute("DELETE FROM identities WHERE id=?", (identity_id,)).rowcount
            if c1 or c2:
                self._bump_revision_con(con)
        self._best_effort_wal_truncate()

    def rollback_password_history(self, account_id: int, history_id: int) -> dict:
        """把某条历史密码退回成当前密码。

        回滚前先把当前密码写进历史，所以这一步本身也可逆；目标那条历史用完即删，
        避免同一串密码在列表里同时出现两份。
        """
        with self.connect() as con:
            row = con.execute(
                "SELECT id, password_enc FROM password_history WHERE id=? AND account_id=?",
                (history_id, account_id),
            ).fetchone()
            if row is None:
                raise ValueError("找不到这条历史记录")
            acc = con.execute("SELECT uid, password_enc FROM accounts WHERE id=?", (account_id,)).fetchone()
            if acc is None:
                raise ValueError("账号不存在")
            current = acc["password_enc"]
            now = self._now_iso()
            if current:
                con.execute(
                    "INSERT INTO password_history(account_id, account_uid, password_enc, changed_at) "
                    "VALUES(?,?,?,?)",
                    (account_id, acc["uid"], current, now),
                )
            con.execute(
                "UPDATE accounts SET password_enc=?, updated_at=? WHERE id=?",
                (row["password_enc"], now, account_id),
            )
            con.execute("DELETE FROM password_history WHERE id=?", (history_id,))
            self._bump_revision_con(con)
        self._best_effort_wal_truncate()
        return {"account_id": account_id}

    def link(self, account_id: int, identity_id: int, relation: str = "bound"):
        with self.connect() as con:
            cur = con.execute(
                "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                (account_id, identity_id, relation or "bound"),
            )
            if cur.rowcount > 0:
                self._bump_revision_con(con)

    def unlink(self, account_id: int, identity_id: int):
        with self.connect() as con:
            cur = con.execute("DELETE FROM links WHERE account_id=? AND identity_id=?", (account_id, identity_id))
            if cur.rowcount > 0:
                self._bump_revision_con(con)

    def reveal_password(self, key: bytes, account_id: int) -> str | None:
        self._ensure_mounted(key)
        with self.connect() as con:
            row = con.execute("SELECT password_enc FROM accounts WHERE id=?", (account_id,)).fetchone()
        if not row:
            return None
        return decrypt(key, row["password_enc"])

    def get_totp(self, key: bytes, account_id: int, include_secret: bool = False) -> dict | None:
        self._ensure_mounted(key)
        with self.connect() as con:
            row = con.execute("SELECT totp_enc FROM accounts WHERE id=?", (account_id,)).fetchone()
        if not row:
            return None
        if not row["totp_enc"]:
            return {"has_totp": False}
        secret = decrypt(key, row["totp_enc"])
        res = generate_totp(secret)
        res["has_totp"] = True
        if include_secret:
            res["secret"] = secret
        return res

    def list_totp(self, key: bytes) -> list[dict]:
        """批量计算全部已存 2FA 账号的当前验证码，单条密钥损坏不影响其余条目。"""
        self._ensure_mounted(key)
        with self.connect() as con:
            rows = con.execute(
                "SELECT id, platform, username, url, category, totp_enc, COALESCE(pinned, 0) AS pinned "
                "FROM accounts WHERE totp_enc IS NOT NULL AND totp_enc != '' "
                "ORDER BY COALESCE(pinned, 0) DESC, platform COLLATE NOCASE"
            ).fetchall()
        items: list[dict] = []
        for r in rows:
            base = {
                "id": r["id"],
                "platform": r["platform"],
                "username": r["username"],
                "url": r["url"],
                "category": r["category"],
                "pinned": bool(r["pinned"]),
            }
            try:
                secret = decrypt(key, r["totp_enc"])
                meta = parse_totp_secret(secret)
                res = generate_totp(secret)
            except Exception:
                base["error"] = "密钥无法解析"
                items.append(base)
                continue
            base.update({
                "has_totp": True,
                "code": res["code"],
                "remaining": res["remaining"],
                "period": res["period"],
                "digits": res["digits"],
                "algorithm": res["algorithm"],
                "issuer": meta["issuer"],
                "label": meta["label"],
            })
            items.append(base)
        return items

    @staticmethod
    def _split_custom_fields_enc(
        key: bytes, cf_enc: str | None, ignore_errors: bool = False
    ) -> tuple[list[dict], list[str]]:
        """将 accounts.custom_fields_enc 拆分为 (普通自定义字段列表, 备用验证码列表)。"""
        if not cf_enc:
            return [], []
        try:
            plain = decrypt(key, cf_enc)
            data = json.loads(plain)
        except Exception:
            if ignore_errors:
                return [], []
            raise
        if not isinstance(data, list):
            return [], []
        normal: list[dict] = []
        recovery: list[str] = []
        for item in data:
            if not isinstance(item, dict):
                continue
            lbl = str(item.get("label") or "").strip()
            if lbl == RECOVERY_CODES_FIELD_LABEL:
                try:
                    arr = json.loads(str(item.get("value") or "[]"))
                except Exception:
                    arr = []
                recovery = normalize_recovery_codes_list(arr)
            else:
                normal.append(item)
        return normal, recovery

    @staticmethod
    def _pack_custom_fields_enc(
        key: bytes, normal_fields: list[dict], recovery_codes: list[str]
    ) -> str | None:
        """将普通自定义字段与备用验证码打包加密回 custom_fields_enc 单个 JSON 数组列。"""
        items: list[dict] = [
            f for f in (normal_fields or [])
            if isinstance(f, dict) and str(f.get("label") or "").strip() != RECOVERY_CODES_FIELD_LABEL
        ]
        cleaned_rc = normalize_recovery_codes_list(recovery_codes)
        if cleaned_rc:
            items.append({
                "label": RECOVERY_CODES_FIELD_LABEL,
                "value": json.dumps(cleaned_rc, ensure_ascii=False, separators=(",", ":")),
                "secret": True,
            })
        if not items:
            return None
        return encrypt(key, json.dumps(items, ensure_ascii=False))

    def get_custom_fields(self, key: bytes, account_id: int) -> list[dict] | None:
        self._ensure_mounted(key)
        with self.connect() as con:
            row = con.execute("SELECT custom_fields_enc FROM accounts WHERE id=?", (account_id,)).fetchone()
        if not row:
            return None
        normal, _ = self._split_custom_fields_enc(key, row["custom_fields_enc"], ignore_errors=False)
        return normal

    def get_recovery_codes(self, key: bytes, account_id: int) -> list[str] | None:
        """读取指定账号的 2FA 备用验证码列表；账号不存在返回 None。"""
        self._ensure_mounted(key)
        with self.connect() as con:
            row = con.execute("SELECT custom_fields_enc FROM accounts WHERE id=?", (account_id,)).fetchone()
        if not row:
            return None
        _, recovery = self._split_custom_fields_enc(key, row["custom_fields_enc"], ignore_errors=False)
        return recovery

    def save_recovery_codes(self, key: bytes, account_id: int, codes: list[str]) -> list[str]:
        """更新账号的备用验证码列表（保留原有普通自定义字段，密文写回并推进修订号）。"""
        self._ensure_mounted(key)
        cleaned = normalize_recovery_codes_list(codes)
        now = self._now_iso()
        with self.connect() as con:
            row = con.execute("SELECT id, custom_fields_enc FROM accounts WHERE id=?", (account_id,)).fetchone()
            if not row:
                raise LookupError("账号不存在")
            normal, _ = self._split_custom_fields_enc(key, row["custom_fields_enc"], ignore_errors=True)
            cf_enc = self._pack_custom_fields_enc(key, normal, cleaned)
            con.execute(
                "UPDATE accounts SET custom_fields_enc=?, updated_at=? WHERE id=?",
                (cf_enc, now, account_id),
            )
            self._bump_revision_con(con)
        return cleaned

    def get_history(self, key: bytes, account_id: int) -> list[dict] | None:
        self._ensure_mounted(key)
        with self.connect() as con:
            exists = con.execute("SELECT 1 FROM accounts WHERE id=?", (account_id,)).fetchone()
            if not exists:
                return None
            rows = con.execute(
                "SELECT id, password_enc, changed_at FROM password_history WHERE account_id=? ORDER BY id DESC",
                (account_id,),
            ).fetchall()
        items = []
        for r in rows:
            try:
                plain = decrypt(key, r["password_enc"])
                entry = decode_history_entry(plain)
            except Exception:
                entry = {"kind": "password", "value": "", "label": ""}
            items.append({
                "id": r["id"],
                "kind": entry["kind"],
                "value": entry["value"],
                # password 字段保持等于 value，向后兼容旧测试/旧调用方
                "password": entry["value"],
                "label": entry["label"],
                "changed_at": r["changed_at"],
            })
        return items

    def update_account_credential(self, key: bytes, body: dict) -> dict:
        """专用「更新凭据」入口：支持更新账号密码 / 换绑邮箱 / 换绑手机号，并按勾选决定是否归档旧值到历史。"""
        self._ensure_mounted(key)
        try:
            aid = int(body.get("account_id"))
        except (TypeError, ValueError) as exc:
            raise ValueError("缺少有效账号 id") from exc

        kind = str(body.get("kind") or "").strip().lower()
        if kind not in ("password", "email", "phone"):
            raise ValueError("不支持的更新类型（仅支持 password / email / phone）")
        save_old = bool(body.get("save_old_to_history", True))
        today = self._today_iso()
        now = self._now_iso()

        with self.connect() as con:
            acc = con.execute(
                "SELECT id, platform, username, password_enc FROM accounts WHERE id=?", (aid,)
            ).fetchone()
            if not acc:
                raise LookupError("账号不存在")

            if kind == "password":
                new_pw = body.get("new_password")
                if not isinstance(new_pw, str) or not new_pw:
                    raise ValueError("新密码不能为空")
                old_enc = acc["password_enc"]
                if old_enc:
                    try:
                        if decrypt(key, old_enc) == new_pw:
                            raise ValueError("新密码与当前密码一致")
                    except ValueError:
                        raise
                    except Exception:
                        pass
                archived = False
                if save_old and old_enc:
                    self._record_password_history(con, aid, old_enc)
                    archived = True
                con.execute(
                    "UPDATE accounts SET password_enc=?, updated_at=? WHERE id=?",
                    (encrypt(key, new_pw), now, aid),
                )
                self._bump_revision_con(con)
                return {
                    "ok": True,
                    "account_id": aid,
                    "kind": kind,
                    "archived_old": archived,
                    "new_identity_id": None,
                }

            # kind in ("email", "phone")
            raw_new_iid = body.get("new_identity_id")
            new_iid: int | None = None
            if raw_new_iid not in (None, "", 0):
                try:
                    cand_id = int(raw_new_iid)
                except (TypeError, ValueError) as exc:
                    raise ValueError("目标身份 id 无效") from exc
                target_row = con.execute(
                    "SELECT id, kind, value FROM identities WHERE id=?", (cand_id,)
                ).fetchone()
                if not target_row:
                    raise LookupError("目标邮箱/手机号不存在")
                if target_row["kind"] != kind:
                    raise ValueError("目标身份类型不匹配")
                new_iid = int(target_row["id"])
            else:
                new_val = str(body.get("new_value") or "").strip()
                if not new_val:
                    raise ValueError("新的邮箱或手机号不能为空")
                exist_row = con.execute(
                    "SELECT id FROM identities WHERE kind=? AND lower(value)=lower(?)",
                    (kind, new_val),
                ).fetchone()
                if exist_row:
                    new_iid = int(exist_row["id"])
                else:
                    new_label = str(body.get("new_label") or "").strip()
                    new_own = str(body.get("new_ownership") or "self").strip()
                    if new_own not in ("self", "other"):
                        new_own = "self"
                    new_iid = int(con.execute(
                        "INSERT INTO identities(kind,value,label,ownership,created_at,updated_at) "
                        "VALUES(?,?,?,?,?,?)",
                        (kind, new_val, new_label, new_own, today, now),
                    ).lastrowid)

            raw_old_iid = body.get("old_identity_id")
            archived = False
            if raw_old_iid not in (None, "", 0):
                try:
                    old_iid = int(raw_old_iid)
                except (TypeError, ValueError) as exc:
                    raise ValueError("原绑定身份 id 无效") from exc
                if old_iid == new_iid:
                    raise ValueError("新绑定与当前绑定一致，无需更新")
                link_row = con.execute(
                    "SELECT 1 FROM links WHERE account_id=? AND identity_id=?", (aid, old_iid)
                ).fetchone()
                if not link_row:
                    raise LookupError("原绑定关系不存在")
                old_ident = con.execute(
                    "SELECT id, kind, value, label FROM identities WHERE id=?", (old_iid,)
                ).fetchone()
                if save_old and old_ident and str(old_ident["value"] or "").strip():
                    env_plain = encode_history_entry(
                        str(old_ident["kind"] or kind),
                        str(old_ident["value"] or ""),
                        str(old_ident["label"] or ""),
                    )
                    self._record_password_history(con, aid, encrypt(key, env_plain))
                    archived = True
                # 仅解除该账号与旧身份的绑定，不删 identities 表本身（其他账号可能仍在用）
                con.execute("DELETE FROM links WHERE account_id=? AND identity_id=?", (aid, old_iid))

            con.execute(
                "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                (aid, new_iid, "bound"),
            )
            con.execute("UPDATE accounts SET updated_at=? WHERE id=?", (now, aid))
            self._bump_revision_con(con)
            return {
                "ok": True,
                "account_id": aid,
                "kind": kind,
                "archived_old": archived,
                "new_identity_id": new_iid,
            }

    def delete_history(self, history_id: int | None = None, account_id: int | None = None):
        with self.connect() as con:
            cnt = 0
            if history_id:
                cnt = con.execute("DELETE FROM password_history WHERE id=?", (history_id,)).rowcount
            elif account_id:
                cnt = con.execute("DELETE FROM password_history WHERE account_id=?", (account_id,)).rowcount
            if cnt > 0:
                self._bump_revision_con(con)
        self._best_effort_wal_truncate()

    def update_meta_batch(
        self,
        meta_updates: dict[str, str],
        delete_keys: tuple[str, ...] = (),
    ):
        """在同一事务内批量更新或删除 meta 配置项（未改主密码时避免全表重加密）。"""
        with self.connect() as con:
            for k, v in meta_updates.items():
                self.set_meta(con, k, v)
            for k in delete_keys:
                self.delete_meta(con, k)

    def reencrypt_all(
        self,
        old_key: bytes,
        new_key: bytes,
        meta_updates: dict[str, str],
        delete_fwrap: bool = False,
        delete_meta_keys: tuple[str, ...] = (),
        key_epoch_override: str | None = None,
        key_id_override: str | None = None,
        purge_corrupted: dict | None = None,
    ) -> int:
        """
        原子重加密全部密文字段并切换容器外层主密钥（主密码变更或密钥文件重置时调用）。
        先在内存解密并预生成全部新密文，确认无一失败后再在同一事务内更新并原子刷盘，
        任何异常均整事务回滚且恢复原密钥，确保不毁库。

        purge_corrupted：用户已看过坏行清单、明确同意删除的条目，形如
        {"attachments": [id, ...], "trash": [id, ...]}。不传则碰到任何解不开的行
        直接抛 CorruptedVaultRows（整批回滚、一行不改）。
        """
        purge = purge_corrupted or {}
        purge_attach = set(purge.get("attachments") or ())
        purge_trash = set(purge.get("trash") or ())
        purge_hist = set(purge.get("password_history") or ())
        corrupted: list[tuple[str, int, str]] = []
        with self._io_lock:
            self._ensure_mounted(old_key)
            con = self._mem_con
            prev_key = self._key
            try:
                acc_rows = con.execute(
                    "SELECT id, password_enc, totp_enc, custom_fields_enc FROM accounts"
                ).fetchall()
                hist_rows = con.execute(
                    "SELECT id, password_enc FROM password_history"
                ).fetchall()

                new_acc_updates = []
                changed = 0
                for r in acc_rows:
                    pw_new = r["password_enc"]
                    totp_new = r["totp_enc"]
                    cf_new = r["custom_fields_enc"]
                    touched = False
                    if r["password_enc"]:
                        plain = decrypt(old_key, r["password_enc"])
                        pw_new = encrypt(new_key, plain)
                        changed += 1
                        touched = True
                    if r["totp_enc"]:
                        t_plain = decrypt(old_key, r["totp_enc"])
                        totp_new = encrypt(new_key, t_plain)
                        touched = True
                    if r["custom_fields_enc"]:
                        cf_plain = decrypt(old_key, r["custom_fields_enc"])
                        cf_new = encrypt(new_key, cf_plain)
                        touched = True
                    if touched:
                        new_acc_updates.append((pw_new, totp_new, cf_new, r["id"]))

                new_hist_updates = []
                for r in hist_rows:
                    hid = r["id"]
                    if hid in purge_hist:
                        continue
                    if r["password_enc"]:
                        try:
                            plain = decrypt(old_key, r["password_enc"])
                            new_hist_updates.append((encrypt(new_key, plain), hid))
                        except Exception:
                            # 解不开就是不参与重封，但绝不能默默放过：整批会因它而取消
                            corrupted.append(("password_history", hid, "历史密码密文解不开"))

                # 附件与回收站里的密文同样要跟着换钥匙：漏了它们，换完主密码后附件打不开、
                # 回收站恢复出来的密码/2FA/自定义字段全是解不开的旧密文（数据看似还在，其实已废）。
                new_attach_updates = []
                for r in con.execute("SELECT id, data_enc FROM attachments").fetchall():
                    rid = r["id"]
                    if rid in purge_attach:
                        continue
                    try:
                        plain = self._open_bytes(old_key, r["data_enc"])
                        new_attach_updates.append((self._seal_bytes(new_key, plain), rid))
                    except Exception:
                        corrupted.append(("attachments", rid, "附件密文解不开"))

                new_trash_updates = []
                for r in con.execute("SELECT id, payload FROM trash").fetchall():
                    rid = r["id"]
                    if rid in purge_trash:
                        continue
                    try:
                        payload = json.loads(r["payload"])
                        if self._rekey_enc_fields(payload, old_key, new_key):
                            new_trash_updates.append((json.dumps(payload, ensure_ascii=False), rid))
                    except Exception:
                        corrupted.append(("trash", rid, "回收站快照里的密文解不开"))

                # 关键一步：只要有一行解不开，整批取消，库里一行也不改。
                # 否则旧密钥随新密钥写盘而销毁，那几行就永久变成死密文，而用户还以为改密成功了。
                if corrupted:
                    raise CorruptedVaultRows(corrupted)

                # 用户确认过的坏行，到这里才真正删掉（删除和后续更新同属一次写盘）
                for rid in purge_attach:
                    con.execute("DELETE FROM attachments WHERE id=?", (rid,))
                for rid in purge_trash:
                    con.execute("DELETE FROM trash WHERE id=?", (rid,))
                for rid in purge_hist:
                    con.execute("DELETE FROM password_history WHERE id=?", (rid,))

                for pw_new, totp_new, cf_new, aid in new_acc_updates:
                    con.execute(
                        "UPDATE accounts SET password_enc=?, totp_enc=?, custom_fields_enc=? WHERE id=?",
                        (pw_new, totp_new, cf_new, aid),
                    )
                for pw_new, hid in new_hist_updates:
                    con.execute(
                        "UPDATE password_history SET password_enc=? WHERE id=?",
                        (pw_new, hid),
                    )
                for blob_new, atid in new_attach_updates:
                    con.execute("UPDATE attachments SET data_enc=? WHERE id=?", (blob_new, atid))
                for payload_new, tid in new_trash_updates:
                    con.execute("UPDATE trash SET payload=? WHERE id=?", (payload_new, tid))
                for k, v in meta_updates.items():
                    self.set_meta(con, k, v)
                for k in delete_meta_keys:
                    self.delete_meta(con, k)
                # 换钥匙后救援密钥必须跟着重封：密封盒是拿当前主钥匙 + salt/check 做的，
                # 不重封的话，用户改完密码 U 盘里的文件就全成了废纸。
                # 重封只用公钥，不需要 U 盘到场。
                kf_entries = kf.parse_kf_entries(self.get_meta(con, "kf_entries"))
                new_salt = str(meta_updates.get("salt") or self.get_meta(con, "salt") or "")
                new_check = str(meta_updates.get("check") or self.get_meta(con, "check") or "")
                if not kf_entries:
                    # 清单被清空：三个配套键一起删，别在库和明文头里留空数组与孤儿标记
                    for orphan in ("kf_entries", "kf_sealed_salt", "kf_sealed_check"):
                        self.delete_meta(con, orphan)
                else:
                    resealed = []
                    for entry in kf_entries:
                        box = kf.seal_master_key(
                            new_key, base64.b64decode(entry["pub"]), new_salt, new_check
                        )
                        resealed.append({**entry, "wrap": base64.b64encode(box).decode("ascii")})
                    self.set_meta(con, "kf_entries", kf.serialize_kf_entries(resealed))
                    self.set_meta(con, "kf_sealed_salt", new_salt)
                    self.set_meta(con, "kf_sealed_check", new_check)
                # 主密码/密钥重加密 = 库进入新的一代：世代号递增、换新 key_id。
                # vault_id 不变——同一个库换了密码，仍然是同一个库。
                # 跨世代同步采纳对方那一代时（高世代胜出），必须沿用对方的 epoch/key_id，
                # 所以留两个覆盖口；不传时行为与原先完全一致。
                try:
                    epoch = int(self.get_meta(con, "key_epoch") or 1)
                except (TypeError, ValueError):
                    epoch = 1
                next_epoch = key_epoch_override or str(epoch + 1)
                if delete_fwrap:
                    self.delete_meta(con, "fwrap")
                    self.delete_meta(con, "fwrap_created_at")
                    self.delete_meta(con, "fwrap_key_epoch")
                elif "fwrap" in meta_updates:
                    # 本次重加密顺手换了新的密钥文件包裹：它包的就是新钥匙，记下世代号
                    self.set_meta(con, "fwrap_key_epoch", next_epoch)
                # 换钥匙但没重包密钥文件：不删、不改，让它自然变成「只对旧备份有效」，
                # 界面上会把这件事写明白，不静默丢。
                self._bump_revision_con(con)
                self.set_meta(con, "key_epoch", next_epoch)
                self.set_meta(con, "key_id", key_id_override or self._new_uid())
                # 换钥匙同时刷新它的出生时间：旧备份靠这个时间对新旧，找对 U 盘密钥。
                self.set_meta(con, "key_created_at", str(int(time.time() * 1000)))
                con.commit()
                self._key = new_key
                self._flush_locked()
                return changed
            except Exception:
                self._key = prev_key
                try:
                    con.rollback()
                except Exception:
                    pass
                raise

    def build_graph_and_audit(self, key: bytes) -> dict:
        """查询全量图谱数据，并在进程内存安全域内完成密码强度与复用体检分析。"""
        self._ensure_mounted(key)
        with self.connect() as con:
            acc_rows = con.execute(
                "SELECT id, platform, username, url, category, note, created_at, updated_at, "
                "COALESCE(pinned, 0) AS pinned, password_enc, custom_fields_enc, "
                "(totp_enc IS NOT NULL AND totp_enc != '') AS has_totp, "
                "(SELECT COUNT(*) FROM password_history ph WHERE ph.account_id = accounts.id) AS history_count "
                "FROM accounts ORDER BY COALESCE(pinned, 0) DESC, platform COLLATE NOCASE"
            ).fetchall()
            identities = [dict(r) for r in con.execute("SELECT * FROM identities ORDER BY kind, value")]
            links = [dict(r) for r in con.execute("SELECT account_id, identity_id, relation FROM links")]
            ordered_categories, uncat_index = self._read_ordered_categories_con(con)
            pm_cfg = self._read_privacy_mask_config_con(con)

        identity_map = {i["id"]: i for i in identities}
        links_by_acc = {}
        for l in links:
            links_by_acc.setdefault(l["account_id"], []).append(l["identity_id"])

        today = datetime.date.today()
        hash_groups = {}
        accounts = []
        eval_cache = {}

        for r in acc_rows:
            d = dict(r)
            pw_enc = d.pop("password_enc", None)
            cf_enc = d.pop("custom_fields_enc", None)
            has_pw = bool(pw_enc)
            normal_cf, recovery_codes = self._split_custom_fields_enc(key, cf_enc, ignore_errors=True)
            d["has_password"] = has_pw
            d["has_totp"] = bool(d.get("has_totp"))
            d["has_custom_fields"] = len(normal_cf) > 0
            d["has_recovery_codes"] = len(recovery_codes) > 0
            d["recovery_codes_count"] = len(recovery_codes)
            d["pinned"] = bool(d.get("pinned"))
            d["history_count"] = int(d.get("history_count") or 0)
            accounts.append(d)

            if has_pw:
                try:
                    plain = decrypt(key, pw_enc)
                except Exception:
                    plain = ""
                if plain:
                    digest = hashlib.sha256(plain.encode("utf-8")).hexdigest()
                    hash_groups.setdefault(digest, []).append(d["id"])
                    eval_cache[d["id"]] = evaluate_password(plain)
                else:
                    eval_cache[d["id"]] = evaluate_password("")
            else:
                eval_cache[d["id"]] = evaluate_password("")

        reused_groups = []
        reused_map = {}
        gid = 1
        for digest, aids in sorted(hash_groups.items(), key=lambda kv: (-len(kv[1]), kv[1][0])):
            if len(aids) >= 2:
                reused_groups.append({"group_id": gid, "account_ids": aids, "count": len(aids)})
                for aid in aids:
                    reused_map[aid] = len(aids)
                gid += 1

        account_health = {}
        weak_accounts = 0
        missing_pw_accounts = 0
        unlinked_accounts = 0
        other_identity_accounts = 0
        totp_accounts = 0
        pinned_accounts = 0

        for a in accounts:
            aid = a["id"]
            ev = eval_cache[aid]
            issues = []
            if not a["has_password"] or ev["level"] == "missing":
                issues.append("missing_pw")
                missing_pw_accounts += 1
            elif ev["score"] <= 2:
                issues.append("weak")
                weak_accounts += 1

            reused_cnt = reused_map.get(aid, 0)
            if reused_cnt >= 2:
                issues.append("reused")

            bound_ids = links_by_acc.get(aid, [])
            if not bound_ids:
                issues.append("no_identity")
                unlinked_accounts += 1
            elif any((identity_map.get(iid) or {}).get("ownership") == "other" for iid in bound_ids):
                issues.append("other_identity")
                other_identity_accounts += 1

            date_str = (a.get("updated_at") or a.get("created_at") or "")[:10]
            if len(date_str) == 10 and a["has_password"]:
                try:
                    dt = datetime.date.fromisoformat(date_str)
                    if (today - dt).days > 365:
                        issues.append("stale")
                except ValueError:
                    pass

            if a["has_totp"]:
                totp_accounts += 1
            if a["pinned"]:
                pinned_accounts += 1

            account_health[str(aid)] = {
                "score": ev["score"],
                "level": ev["level"],
                "strength_issues": ev["issues"],
                "issues": issues,
                "reused_count": reused_cnt,
            }

        total = len(accounts)
        reused_accounts = len(reused_map)
        if total == 0:
            health_score = 100
        else:
            penalty = (
                (reused_accounts / total) * 42
                + (weak_accounts / total) * 28
                + (missing_pw_accounts / total) * 24
                + (unlinked_accounts / total) * 6
            )
            bonus = (totp_accounts / total) * 8
            health_score = max(0, min(100, round(100 - penalty + bonus)))

        return {
            "accounts": accounts,
            "identities": identities,
            "links": links,
            "categories": ordered_categories,
            "uncategorized_index": uncat_index,
            "privacy_mask_config": pm_cfg,
            "audit": {
                "summary": {
                    "health_score": health_score,
                    "total_accounts": total,
                    "total_identities": len(identities),
                    "total_links": len(links),
                    "reused_accounts": reused_accounts,
                    "reused_groups_count": len(reused_groups),
                    "weak_accounts": weak_accounts,
                    "missing_pw_accounts": missing_pw_accounts,
                    "unlinked_accounts": unlinked_accounts,
                    "other_identity_accounts": other_identity_accounts,
                    "totp_accounts": totp_accounts,
                    "pinned_accounts": pinned_accounts,
                },
                "reused_groups": reused_groups,
                "account_health": account_health,
            },
        }

    def export_plain(self, key: bytes) -> dict:
        """全量导出明文 JSON，向后兼容旧版导出字段并附带 TOTP/自定义字段与分类排序。"""
        self._ensure_mounted(key)
        with self.connect() as con:
            accounts = [dict(r) for r in con.execute("SELECT * FROM accounts ORDER BY id")]
            identities = [dict(r) for r in con.execute("SELECT * FROM identities ORDER BY id")]
            links = [dict(r) for r in con.execute("SELECT * FROM links")]
            ordered_categories, _ = self._read_ordered_categories_con(con)
            pm_cfg = self._read_privacy_mask_config_con(con)
        for a in accounts:
            a["password"] = decrypt(key, a.pop("password_enc", None))
            totp_enc = a.pop("totp_enc", None)
            cf_enc = a.pop("custom_fields_enc", None)
            a["totp_secret"] = decrypt(key, totp_enc) if totp_enc else ""
            # 普通自定义字段与 2FA 备用验证码分列导出：保留名条目绝不外泄到 custom_fields
            normal_cf, rc = self._split_custom_fields_enc(key, cf_enc, ignore_errors=True)
            a["custom_fields"] = normal_cf
            a["recovery_codes"] = rc
        return {
            "version": 2,
            "exported_at": self._now_iso(),
            "accounts": accounts,
            "identities": identities,
            "links": links,
            "categories": ordered_categories,
            "privacy_mask_config": pm_cfg,
        }

    def import_plain(self, key: bytes, data: dict, mode: str = "merge") -> dict:
        """导入 JSON 备份（支持按平台+用户名与身份值合并去重，并同步分类顺序）。"""
        if not isinstance(data, dict) or not isinstance(data.get("accounts"), list):
            raise ValueError("导入文件缺少 accounts 数组")
        self._ensure_mounted(key)

        raw_accounts = data.get("accounts") or []
        raw_identities = data.get("identities") or []
        raw_links = data.get("links") or []
        raw_categories = data.get("categories") or []
        raw_pm_cfg = data.get("privacy_mask_config")
        today = self._today_iso()
        now = self._now_iso()

        added_identities = 0
        added_accounts = 0
        skipped_accounts = 0
        added_links = 0
        added_categories = 0
        imported_pm = False

        old_id_to_new_ident = {}
        old_id_to_new_acc = {}

        with self.connect() as con:
            self._materialize_categories_con(con, now)
            if isinstance(raw_pm_cfg, dict) and not self.get_meta(con, "privacy_mask_config"):
                norm_pm = self.normalize_privacy_mask_config(raw_pm_cfg, strict=False)
                self.set_meta(
                    con,
                    "privacy_mask_config",
                    json.dumps(norm_pm, ensure_ascii=False, separators=(",", ":")),
                )
                imported_pm = True
            if isinstance(raw_categories, list):
                for raw_cat in raw_categories:
                    c_name = self._normalize_category_input(raw_cat)
                    if c_name and len(c_name) <= 60:
                        if self._ensure_category_exists_con(con, c_name, now):
                            added_categories += 1

            existing_idents = {}
            for r in con.execute("SELECT id, kind, value FROM identities"):
                existing_idents[(r["kind"], r["value"].strip().lower())] = r["id"]

            for ident in raw_identities:
                if not isinstance(ident, dict):
                    continue
                kind = (ident.get("kind") or "email").strip()
                val = (ident.get("value") or "").strip()
                if not val:
                    continue
                k = (kind, val.lower())
                if k in existing_idents:
                    new_iid = existing_idents[k]
                else:
                    cur = con.execute(
                        "INSERT INTO identities(kind,value,label,ownership,owner_note,note,created_at,updated_at) "
                        "VALUES(?,?,?,?,?,?,?,?)",
                        (
                            kind,
                            val,
                            (ident.get("label") or "").strip(),
                            (ident.get("ownership") or "self").strip(),
                            (ident.get("owner_note") or "").strip(),
                            (ident.get("note") or "").strip(),
                            ident.get("created_at") or today,
                            ident.get("updated_at") or now,
                        ),
                    )
                    new_iid = cur.lastrowid
                    existing_idents[k] = new_iid
                    added_identities += 1
                if ident.get("id") is not None:
                    old_id_to_new_ident[ident["id"]] = new_iid

            existing_accs = {}
            for r in con.execute("SELECT id, platform, username FROM accounts"):
                existing_accs[((r["platform"] or "").strip().lower(), (r["username"] or "").strip().lower())] = r["id"]

            for acc in raw_accounts:
                if not isinstance(acc, dict):
                    continue
                platform = (acc.get("platform") or "").strip()
                if not platform:
                    continue
                username = (acc.get("username") or "").strip()
                key_pair = (platform.lower(), username.lower())
                if mode == "merge" and key_pair in existing_accs:
                    if acc.get("id") is not None:
                        old_id_to_new_acc[acc["id"]] = existing_accs[key_pair]
                    skipped_accounts += 1
                    continue

                pw_plain = acc.get("password") or ""
                totp_plain = (acc.get("totp_secret") or "").strip()
                totp_enc = None
                if totp_plain:
                    try:
                        parse_totp_secret(totp_plain)
                        totp_enc = encrypt(key, totp_plain)
                    except Exception:
                        totp_enc = None
                cf = acc.get("custom_fields")
                normal_cf = [
                    f for f in (cf if isinstance(cf, list) else [])
                    if isinstance(f, dict) and str(f.get("label") or "").strip() != RECOVERY_CODES_FIELD_LABEL
                ]
                # 兼容旧导出：备用码可能混在 custom_fields 的保留名条目里
                rc_extra: list[str] = []
                if isinstance(cf, list):
                    for f in cf:
                        if isinstance(f, dict) and str(f.get("label") or "").strip() == RECOVERY_CODES_FIELD_LABEL:
                            try:
                                rc_extra.extend(json.loads(str(f.get("value") or "[]")))
                            except Exception:
                                pass
                rc_from_col = acc.get("recovery_codes")
                rc_new = rc_from_col if isinstance(rc_from_col, list) else []
                cf_enc = self._pack_custom_fields_enc(key, normal_cf, normalize_recovery_codes_list(rc_new + rc_extra))
                acc_cat = self._normalize_category_input(acc.get("category"))
                if acc_cat and len(acc_cat) <= 60:
                    if self._ensure_category_exists_con(con, acc_cat, now):
                        added_categories += 1

                cur = con.execute(
                    "INSERT INTO accounts(platform,username,password_enc,url,category,note,pinned,totp_enc,custom_fields_enc,created_at,updated_at) "
                    "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        platform,
                        username,
                        encrypt(key, pw_plain) if pw_plain else None,
                        (acc.get("url") or "").strip(),
                        acc_cat,
                        (acc.get("note") or "").strip(),
                        1 if acc.get("pinned") else 0,
                        totp_enc,
                        cf_enc,
                        acc.get("created_at") or today,
                        acc.get("updated_at") or now,
                    ),
                )
                new_aid = cur.lastrowid
                existing_accs[key_pair] = new_aid
                added_accounts += 1
                if acc.get("id") is not None:
                    old_id_to_new_acc[acc["id"]] = new_aid

            for lnk in raw_links:
                if not isinstance(lnk, dict):
                    continue
                new_aid = old_id_to_new_acc.get(lnk.get("account_id"))
                new_iid = old_id_to_new_ident.get(lnk.get("identity_id"))
                if new_aid and new_iid:
                    cur = con.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        (new_aid, new_iid, lnk.get("relation") or "bound"),
                    )
                    added_links += cur.rowcount
            if added_accounts or added_identities or added_links or added_categories or imported_pm:
                self._bump_revision_con(con)

        return {
            "added_accounts": added_accounts,
            "skipped_accounts": skipped_accounts,
            "added_identities": added_identities,
            "added_links": added_links,
            "added_categories": added_categories,
        }

    def backup_sqlite_bytes(self) -> bytes:
        """生成一致性全库加密容器快照字节流（可直接同步至云盘冷备份）。"""
        with self._io_lock:
            if self._mem_con is not None and self._key is not None:
                header_meta = self._extract_header_meta(self._mem_con)
                return self._build_pwv1_bytes(header_meta, self._serialize_mem_con(self._mem_con), self._key)
            if self._file_kind() == "pwv1":
                with open(self.db_path, "rb") as f:
                    return f.read()

        fd, tmp_path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        try:
            with self.connect() as src:
                dst = sqlite3.connect(tmp_path)
                try:
                    src.backup(dst)
                finally:
                    dst.close()
            with open(tmp_path, "rb") as f:
                return f.read()
        finally:
            if os.path.exists(tmp_path):
                try:
                    os.remove(tmp_path)
                except OSError:
                    pass
