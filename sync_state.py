#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 双端同步的「库外端侧状态」——本机身份、长期 TLS 证书、封装配对密钥、
      同步游标、双基线，以及改主密码时的原子联动换钥。
设计初心：这些数据一样都不能进加密库：整库下发会把它们覆盖成对方的；
          导出备份时更不能带出去（配对密钥 + 私钥一旦进导出包，等于把配对关系送人）。
          所以它们单独成目录，与库文件物理隔离，且只在解锁态才能解封。
数据源与口径：全部落在本机应用私有目录，不上网；唯一的外部输入是调用方给的
              主密钥与库容器字节。时间戳只用于展示与快照命名，不参与同步判定。
上下游调用关系：被 sync_server.py（配对、暂存区、基线轮换）与 app.py（改密联动）调用；
                依赖 sync_protocol.py 的子密钥派生口径，保证封装与基线用同一套标签。
"""
from __future__ import annotations

import base64
import datetime
import hashlib
import json
import os
import secrets

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.x509.oid import NameOID

import sync_protocol as proto

_BASE_MAGIC = b"PWBASE1"
_CERT_CN = "pwgraph-sync"
_CERT_DAYS = 3650


def _now_iso() -> str:
    return datetime.datetime.now().strftime("%Y-%m-%dT%H:%M:%S")


def _write_atomic(path: str, blob: bytes, mode: int | None = None):
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = f"{path}.{secrets.token_hex(4)}.tmp"
    with open(tmp, "wb") as f:
        f.write(blob)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
    if mode is not None:
        try:
            os.chmod(path, mode)
        except OSError:
            pass


def _read_bytes(path: str) -> bytes | None:
    try:
        with open(path, "rb") as f:
            return f.read()
    except FileNotFoundError:
        return None
    except OSError:
        return None


def _sha256(blob: bytes) -> str:
    return hashlib.sha256(blob).hexdigest()


class SyncStateStore:
    """同步端侧状态的唯一读写入口。任何字段改动都从这里走，别在别处拼路径。"""

    def __init__(self, state_dir: str):
        self.state_dir = os.path.abspath(state_dir)
        self.device_path = os.path.join(self.state_dir, "device.json")
        self.cert_path = os.path.join(self.state_dir, "tls_cert.pem")
        self.key_path = os.path.join(self.state_dir, "tls_key.pem")
        self.pair_key_path = os.path.join(self.state_dir, "pair_key.enc")
        self.state_path = os.path.join(self.state_dir, "sync_state.json")
        self.bases_dir = os.path.join(self.state_dir, "bases")
        self.journal_path = os.path.join(self.state_dir, "rekey_journal.json")

    # ------------------------------------------------------------------
    # 目录与身份
    # ------------------------------------------------------------------

    def ensure_dir(self):
        os.makedirs(self.state_dir, exist_ok=True)

    def _load_json(self, path: str, default: dict) -> dict:
        raw = _read_bytes(path)
        if not raw:
            return dict(default)
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            return dict(default)
        return data if isinstance(data, dict) else dict(default)

    def _save_json(self, path: str, data: dict):
        _write_atomic(path, json.dumps(data, ensure_ascii=False, indent=2).encode("utf-8"))

    def load_device(self) -> dict:
        return self._load_json(self.device_path, {"device_id": "", "peer": None})

    def save_device(self, data: dict):
        self._save_json(self.device_path, data)

    def ensure_device_id(self) -> str:
        """本机固定标识：只在本机存在，随库下发的永远是对方的库而不是它。"""
        data = self.load_device()
        did = str(data.get("device_id") or "")
        if did:
            return did
        did = secrets.token_hex(8)
        data["device_id"] = did
        self.save_device(data)
        return did

    def peer(self) -> dict | None:
        data = self.load_device()
        peer = data.get("peer")
        return peer if isinstance(peer, dict) and peer.get("device_id") else None

    def set_peer(self, peer_device_id: str, peer_cert_pem: str):
        data = self.load_device()
        data["device_id"] = data.get("device_id") or secrets.token_hex(8)
        data["peer"] = {
            "device_id": peer_device_id,
            "cert_pem": peer_cert_pem,
            "paired_at": _now_iso(),
        }
        self.save_device(data)

    def clear_peer(self):
        data = self.load_device()
        data["peer"] = None
        self.save_device(data)

    # ------------------------------------------------------------------
    # 长期 TLS 证书
    # ------------------------------------------------------------------

    def ensure_tls_identity(self) -> dict:
        """首次启用同步时生成长期自签证书（ECDSA P-256），之后一直复用。

        私钥以 PEM 明文落盘：它有 0600 权限且只在应用私有目录，加密它反而要求
        「先有钥匙才能拿钥匙」，陷入循环。真正守门的是系统账户隔离。
        """
        cert_pem = _read_bytes(self.cert_path)
        key_pem = _read_bytes(self.key_path)
        if cert_pem and key_pem:
            try:
                cert = x509.load_pem_x509_certificate(cert_pem)
                return {
                    "cert_pem": cert_pem.decode("ascii"),
                    "key_pem": key_pem.decode("ascii"),
                    "cert_der": cert.public_bytes(serialization.Encoding.DER),
                    "cert_sha256": proto.cert_der_sha256(
                        cert.public_bytes(serialization.Encoding.DER)),
                }
            except Exception:
                pass  # 文件坏了就重新生成，配对关系会失效，但比带着坏证书跑强

        key = ec.generate_private_key(ec.SECP256R1())
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, _CERT_CN)])
        now = datetime.datetime.now(datetime.timezone.utc)
        cert = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(subject)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=_CERT_DAYS))
            .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
            .sign(key, hashes.SHA256())
        )
        cert_pem_bytes = cert.public_bytes(serialization.Encoding.PEM)
        key_pem_bytes = key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        self.ensure_dir()
        _write_atomic(self.key_path, key_pem_bytes, mode=0o600)
        _write_atomic(self.cert_path, cert_pem_bytes)
        der = cert.public_bytes(serialization.Encoding.DER)
        return {
            "cert_pem": cert_pem_bytes.decode("ascii"),
            "key_pem": key_pem_bytes.decode("ascii"),
            "cert_der": der,
            "cert_sha256": proto.cert_der_sha256(der),
        }

    def cert_sha256(self) -> str:
        return self.ensure_tls_identity()["cert_sha256"]

    # ------------------------------------------------------------------
    # 配对密钥封装
    # ------------------------------------------------------------------

    def has_pair_key(self) -> bool:
        return os.path.isfile(self.pair_key_path)

    def wrap_pair_key(self, master_key: bytes, pair_key: bytes):
        """用主密钥派生的子密钥封装配对密钥；锁库即无法解封。"""
        if len(pair_key) != 32:
            raise ValueError("配对密钥长度必须是 32 字节")
        nonce = secrets.token_bytes(12)
        ct = AESGCM(proto.pair_key_wrap_key(master_key)).encrypt(nonce, pair_key, None)
        _write_atomic(self.pair_key_path, base64.b64encode(nonce + ct), mode=0o600)

    def unwrap_pair_key(self, master_key: bytes) -> bytes | None:
        raw = _read_bytes(self.pair_key_path)
        if not raw:
            return None
        try:
            blob = base64.b64decode(raw)
        except Exception:
            return None
        if len(blob) < 13:
            return None
        try:
            return AESGCM(proto.pair_key_wrap_key(master_key)).decrypt(blob[:12], blob[12:], None)
        except Exception:
            return None  # 主密码换过但没走出联动，封装就解不开了——这正是要暴露的状态

    def clear_pair_key(self):
        try:
            os.remove(self.pair_key_path)
        except OSError:
            pass

    # ------------------------------------------------------------------
    # 同步游标
    # ------------------------------------------------------------------

    _STATE_DEFAULT = {
        "last_sync_id": "",
        "prev_sync_id": "",
        "last_sync_rev": 0,
        "last_peer_digest": "",
        "sync_history": [],
        "seq": 0,
        "staged_meta": None,
    }

    def load_state(self) -> dict:
        data = self._load_json(self.state_path, self._STATE_DEFAULT)
        for k, v in self._STATE_DEFAULT.items():
            data.setdefault(k, v if not isinstance(v, (list, dict)) else type(v)())
        return data

    def save_state(self, **updates) -> dict:
        data = self.load_state()
        data.update(updates)
        self._save_json(self.state_path, data)
        return data

    def next_sync_id(self) -> str:
        """基线编号：sync_1 起步、单调递增，只做标识不做排序（判定靠内容摘要）。"""
        data = self.load_state()
        seq = int(data.get("seq") or 0) + 1
        self.save_state(seq=seq)
        return f"sync_{seq}"

    def record_baseline(self, sync_id: str, base_sync_id: str, digest: str,
                        peer_device_id: str = ""):
        data = self.load_state()
        history = list(data.get("sync_history") or [])
        history.append({
            "sync_id": sync_id,
            "base_sync_id": base_sync_id,
            "at": _now_iso(),
            "peer_device_id": peer_device_id,
            "digest": digest,
        })
        self.save_state(
            last_sync_id=sync_id,
            prev_sync_id=base_sync_id or data.get("prev_sync_id") or "",
            last_sync_rev=0,
            last_peer_digest=digest,
            sync_history=history[-50:],
        )

    def staged_meta(self) -> dict | None:
        meta = self.load_state().get("staged_meta")
        return meta if isinstance(meta, dict) and meta.get("plan_id") else None

    def set_staged(self, meta: dict):
        self.save_state(staged_meta=meta)

    def clear_staged(self):
        self.save_state(staged_meta=None)

    # ------------------------------------------------------------------
    # 双基线
    # ------------------------------------------------------------------

    def _base_path(self, slot: str) -> str:
        return os.path.join(self.bases_dir, f"base_{slot}.pwv")

    def write_base(self, master_key: bytes, payload: dict, slot: str):
        """基线快照：内容是脱敏的逻辑视图（密文位置只有指纹），外层用当前主密钥加密。

        外层加密而不加密内层，是因为改主密码时只需要把外层重新包一遍，
        基线本身（条目与指纹）跨世代依然有效。
        """
        raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        nonce = secrets.token_bytes(12)
        ct = AESGCM(proto.base_wrap_key(master_key)).encrypt(nonce, raw, _BASE_MAGIC)
        _write_atomic(self._base_path(slot), _BASE_MAGIC + nonce + ct, mode=0o600)

    def read_base(self, master_key: bytes, slot: str = "current") -> dict | None:
        raw = _read_bytes(self._base_path(slot))
        if not raw or raw[:len(_BASE_MAGIC)] != _BASE_MAGIC:
            return None
        body = raw[len(_BASE_MAGIC):]
        if len(body) < 13:
            return None
        try:
            plain = AESGCM(proto.base_wrap_key(master_key)).decrypt(body[:12], body[12:], _BASE_MAGIC)
            data = json.loads(plain.decode("utf-8"))
        except Exception:
            return None
        return data if isinstance(data, dict) else None

    def rotate_bases(self, master_key: bytes, new_payload: dict):
        """同步落盘后轮换：现行基线降级为上一代，新库成为现行基线。"""
        current = self.read_base(master_key, "current")
        if current is not None:
            self.write_base(master_key, current, "prev")
        self.write_base(master_key, new_payload, "current")

    def has_base(self, master_key: bytes, slot: str = "current") -> bool:
        return self.read_base(master_key, slot) is not None

    # ------------------------------------------------------------------
    # 改主密码联动
    # ------------------------------------------------------------------

    def rekey(self, old_master: bytes, new_master: bytes) -> dict:
        """主密码变更后重封装配对密钥与双基线。

        「原子」的含义：先把所有新密文全算在内存里，一个都没失败才开始落盘；
        落盘阶段写 journal，中途崩溃下次启动能把没换完的补齐（旧的已解不开了）。
        """
        items: list[tuple[str, bytes]] = []

        pair_key = self.unwrap_pair_key(old_master)
        if pair_key is not None:
            nonce = secrets.token_bytes(12)
            ct = AESGCM(proto.pair_key_wrap_key(new_master)).encrypt(nonce, pair_key, None)
            items.append((self.pair_key_path, base64.b64encode(nonce + ct)))

        for slot in ("current", "prev"):
            payload = self.read_base(old_master, slot)
            if payload is None:
                continue
            raw = json.dumps(payload, ensure_ascii=False,
                             separators=(",", ":")).encode("utf-8")
            nonce = secrets.token_bytes(12)
            ct = AESGCM(proto.base_wrap_key(new_master)).encrypt(nonce, raw, _BASE_MAGIC)
            items.append((self._base_path(slot), _BASE_MAGIC + nonce + ct))

        if not items:
            return {"rewrapped": 0, "pair_key": False, "bases": 0}

        self.ensure_dir()
        journal_items = []
        for path, blob in items:
            tmp = f"{path}.rekey.{secrets.token_hex(4)}.tmp"
            _write_atomic(tmp, blob, mode=0o600)
            journal_items.append({"tmp": tmp, "dst": path, "sha256": _sha256(blob)})
        self._save_json(self.journal_path, {"items": journal_items})
        done = self._drain_journal(journal_items)
        return {
            "rewrapped": done,
            "pair_key": pair_key is not None,
            "bases": sum(1 for p, _ in items if p.startswith(self.bases_dir)),
        }

    def _drain_journal(self, items: list[dict]) -> int:
        done = 0
        for item in items:
            dst = item["dst"]
            current = _read_bytes(dst)
            if current is not None and _sha256(current) == item["sha256"]:
                done += 1
                try:
                    os.remove(item["tmp"])
                except OSError:
                    pass
                continue
            if os.path.isfile(item["tmp"]):
                os.replace(item["tmp"], dst)
                done += 1
        try:
            os.remove(self.journal_path)
        except OSError:
            pass
        return done

    def recover_rekey(self) -> int:
        """启动时调用：把上次没换完的文件补齐，别让一半新一半旧的状态挂在那里。"""
        if not os.path.isfile(self.journal_path):
            return 0
        data = self._load_json(self.journal_path, {"items": []})
        items = [i for i in (data.get("items") or []) if isinstance(i, dict) and i.get("tmp")]
        if not items:
            try:
                os.remove(self.journal_path)
            except OSError:
                pass
            return 0
        return self._drain_journal(items)

    # ------------------------------------------------------------------
    # 诊断
    # ------------------------------------------------------------------

    def describe(self) -> dict:
        """面板用的一眼状态：不暴露任何密钥材料。"""
        state = self.load_state()
        peer = self.peer()
        return {
            "state_dir": self.state_dir,
            "device_id": self.load_device().get("device_id") or "",
            "has_cert": os.path.isfile(self.cert_path),
            "has_pair_key": self.has_pair_key(),
            "paired": bool(peer),
            "peer_device_id": (peer or {}).get("device_id", ""),
            "last_sync_id": state.get("last_sync_id") or "",
            "prev_sync_id": state.get("prev_sync_id") or "",
            "pending_staged": bool(self.staged_meta()),
            "history_count": len(state.get("sync_history") or []),
        }
