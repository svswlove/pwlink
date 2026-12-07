#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 电脑端的同步服务——局域网 HTTPS 监听、配对、解锁握手、四条路由分支、
      两阶段提交闭环，以及会话级的访问控制。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import ipaddress
import json
import os
import secrets
import socket
import ssl
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import security
import sync_apply
import sync_crossvault
import sync_mdns
import sync_merge
import sync_protocol as proto
import sync_tls
from sync_protocol import ProtocolError
from vault_db import VaultRepository

MODE_PAIRING = "pairing"
MODE_SYNC = "sync"

MAX_BODY = 32 * 1024 * 1024
MAX_FAILURES = 5
DEFAULT_IDLE = 300.0
SOCKET_IDLE_TIMEOUT = 60.0
SESSION_ACQUIRE_GRACE = 2.0
_TLS_HANDSHAKE_TIMEOUT = 15.0

DEFAULT_PORT = 47821
_PORT_SCAN = 20
_HOLD_STAGES = frozenset({
    "waiting_conflicts", "waiting_decision", "resolved_waiting_phone", "waiting_ack",
})
_HOLD_MAX = 1800.0


# ---------------------------------------------------------------------------
# 网络辅助
# ---------------------------------------------------------------------------

def is_private_ip(host: str) -> bool:
    """只放行回环与 RFC1918 私网；其余（含公网、IPv6 全球地址）一律不接。"""
    try:
        ip = ipaddress.ip_address(str(host).split("%")[0])
    except ValueError:
        return False
    if ip.version == 6:
        mapped = getattr(ip, "ipv4_mapped", None)
        if mapped is not None:
            ip = mapped
        else:
            return bool(ip.is_loopback)
    return bool(ip.is_loopback or ip.is_private)


def local_ipv4_addresses() -> list[str]:
    """列出本机可用于配对的私网 IPv4（物理网卡优先，复用 sync_mdns._local_ipv4）。"""
    out: list[str] = []
    for addr in sync_mdns._local_ipv4():
        try:
            ip = ipaddress.ip_address(addr)
        except ValueError:
            continue
        if ip.is_private and not (ip.is_loopback or ip.is_unspecified or ip.is_link_local) and addr not in out:
            out.append(addr)
    return out


# ---------------------------------------------------------------------------
# HTTP 骨架
# ---------------------------------------------------------------------------

class _SyncHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, handler, app: "SyncServer", ssl_ctx: ssl.SSLContext):
        self.sync_app = app
        self.ssl_ctx = ssl_ctx
        super().__init__(addr, handler)

    def get_request(self):
        """只做 accept + 来源白名单；TLS 握手放到工作线程，防止慢客户端卡死 accept 循环。"""
        sock, addr = self.socket.accept()
        if not is_private_ip(addr[0]):
            self.sync_app.note_failure("rejected_ip", addr[0])
            try:
                sock.close()
            except OSError:
                pass
            raise OSError(f"non-private source rejected: {addr[0]}")
        return sock, addr

    def process_request_thread(self, request, client_address):
        try:
            request.settimeout(_TLS_HANDSHAKE_TIMEOUT)
        except OSError:
            pass
        try:
            tls_sock = self.ssl_ctx.wrap_socket(request, server_side=True)
        except (ssl.SSLError, OSError) as exc:
            self.sync_app.note_failure("tls", f"{client_address[0]}: {exc}")
            self.shutdown_request(request)
            return

        if not self.sync_app.begin_session(wait_seconds=SESSION_ACQUIRE_GRACE):
            try:
                tls_sock.sendall(b"HTTP/1.1 409 Conflict\r\nContent-Length: 11\r\n"
                                 b"Connection: close\r\n\r\nserver busy")
            except OSError:
                pass
            self.shutdown_request(tls_sock)
            return

        try:
            tls_sock.settimeout(SOCKET_IDLE_TIMEOUT)
            super().process_request_thread(tls_sock, client_address)
        finally:
            self.sync_app.end_session()


_STATUS_FOR_CODE = {
    "invalid_pair_token": 401,
    "auth_failed": 401,
    "not_paired": 409,
    "locked": 423,
    "no_session": 409,
    "busy": 409,
    "unresolved": 409,
    "pair_in_progress": 409,
    "bad_choice": 400,
    "unsupported_choice": 400,
    "unsupported_conflict": 400,
    "digest_mismatch": 409,
    "not_ready": 409,
}


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "pwgraph-sync/1"
    sys_version = ""

    def log_message(self, fmt, *args):
        pass

    @property
    def app(self) -> "SyncServer":
        return self.server.sync_app

    def do_GET(self):
        self._dispatch("GET")

    def do_POST(self):
        self._dispatch("POST")

    def _dispatch(self, method: str):
        app = self.app
        app.touch()
        body = {}
        if method == "POST":
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                self._send_response_bytes(400, "application/json; charset=utf-8", b'{"error":"bad_length"}')
                return
            if length < 0 or length > MAX_BODY:
                self._send_response_bytes(413, "application/json; charset=utf-8", b'{"error":"body_too_large"}')
                return
            raw = self.rfile.read(length) if length else b""
            if raw:
                try:
                    body = json.loads(raw.decode("utf-8"))
                except Exception:
                    self._send_response_bytes(400, "application/json; charset=utf-8", b'{"error":"bad_json"}')
                    return
                if not isinstance(body, dict):
                    self._send_response_bytes(400, "application/json; charset=utf-8", b'{"error":"bad_json"}')
                    return

        try:
            status, payload = app.route(method, self.path, body, self.connection)
        except ProtocolError as exc:
            self._send_json({"error": exc.code, "message": str(exc)}, _STATUS_FOR_CODE.get(exc.code, 400))
            return
        except sync_apply.DigestMismatch as exc:
            self._send_json({"error": "digest_mismatch", "message": str(exc)}, 409)
            return
        except sync_apply.PlanNotReady as exc:
            self._send_json({"error": "not_ready", "message": str(exc)}, 409)
            return
        except Exception as exc:
            app.note_failure("internal", repr(exc))
            self._send_json({"error": "internal", "message": str(exc),
                             "trace": traceback.format_exc(limit=3)}, 500)
            return

        if isinstance(payload, (bytes, bytearray)):
            self._send_response_bytes(status, "application/octet-stream", bytes(payload))
        else:
            self._send_json(payload, status)

    def _send_json(self, obj, status: int = 200):
        blob = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self._send_response_bytes(status, "application/json; charset=utf-8", blob)

    def _send_response_bytes(self, status: int, content_type: str, blob: bytes):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(blob)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(blob)
        except OSError:
            pass


# ---------------------------------------------------------------------------
# 服务
# ---------------------------------------------------------------------------

class SyncServer:
    """一台电脑同一时间只跑一个同步服务；所有状态都在实例里，不藏模块级变量。"""

    def __init__(self, store, vault: VaultRepository, db_path: str | None = None,
                 bind: str = "0.0.0.0", idle_timeout: float = DEFAULT_IDLE,
                 max_failures: int = MAX_FAILURES):
        self._store = store
        self._vault = vault
        self._db_path = db_path or vault.db_path
        self._bind = bind
        self._idle_timeout = float(idle_timeout)
        self._max_failures = int(max_failures)

        self._httpd: _SyncHTTPServer | None = None
        self._thread: threading.Thread | None = None
        self._watchdog: threading.Thread | None = None
        self._mdns = None
        self._mode: str | None = None
        self._port = 0
        self._last_activity = time.time()

        self._gate = threading.Lock()
        self._fail_count = 0
        self._last_failure: dict | None = None
        self._fail_lock = threading.Lock()

        self._pair_token = ""
        self._pair: dict | None = None
        self._sess: dict | None = None
        self._lock = threading.RLock()

        self._stage = "idle"
        self._stage_detail = ""
        self._ui_choices: dict = {}

    # ------------------------------------------------------------------
    # 阶段状态（界面轮询用）
    # ------------------------------------------------------------------

    def _set_stage(self, stage: str, detail: str = ""):
        self._stage = stage
        self._stage_detail = detail

    def idle_deadline(self) -> float:
        return self._last_activity + self._idle_timeout

    def _vault_summary(self) -> dict | None:
        """只读 meta 与 COUNT(*)，避免界面每秒轮询 console_state 时全库解密。"""
        with self._vault._io_lock:
            key = getattr(self._vault, "_key", None)
            con = getattr(self._vault, "_mem_con", None)
            if key is None or con is None:
                return None

            def meta(k: str) -> str:
                row = con.execute("SELECT value FROM meta WHERE key=?", (k,)).fetchone()
                return (row[0] or "") if row else ""

            return {
                "vault_id": meta("vault_id"),
                "key_epoch": meta("key_epoch"),
                "accounts": int(con.execute("SELECT COUNT(*) FROM accounts").fetchone()[0]),
                "identities": int(con.execute("SELECT COUNT(*) FROM identities").fetchone()[0]),
                "categories": int(con.execute("SELECT COUNT(*) FROM categories").fetchone()[0]),
            }

    def console_state(self) -> dict:
        with self._lock:
            summary = None
            try:
                summary = self._vault_summary()
            except Exception:
                summary = None
            pairing = None
            if self._pair:
                pairing = {
                    "sas": self._pair["sas"],
                    "phone_device_id": self._pair["phone_device_id"],
                    "phone_cert_sha256": self._pair["phone_cert_sha256"],
                    "approved": self._pair["approved"],
                }
            decision = (self._sess or {}).get("decision")
            conflicts = ((self._sess or {}).get("plan") or {}).get("conflicts") or []
            state = {
                "running": self.is_running(),
                "mode": self._mode,
                "port": self._port,
                "stage": self._stage,
                "stage_detail": self._stage_detail,
                "idle_deadline": self.idle_deadline() if self.is_running() else 0,
                "failure": self.failure_state(),
                "paired": bool(self._store.peer()),
                "peer_device_id": (self._store.peer() or {}).get("device_id", ""),
                "pairing": pairing,
                "decision": decision,
                "conflicts": conflicts,
                "ui_choices": dict(self._ui_choices),
                "unlocked": summary is not None,
                "vault_id": (summary["vault_id"] if summary else ""),
                "key_epoch": (summary["key_epoch"] if summary else ""),
                "accounts": (summary["accounts"] if summary else 0),
                "identities": (summary["identities"] if summary else 0),
                "categories": (summary["categories"] if summary else 0),
                "staged": self._staged_summary(),
                "plan_stats": ((self._sess or {}).get("plan") or {}).get("stats") or {},
            }
            if self.is_running():
                state["qr"] = self.qr_payload()
            return state

    def submit_resolutions(self, choices: dict) -> bool:
        with self._lock:
            if not self._sess or not (self._sess.get("plan") or {}).get("conflicts"):
                return False
            self._ui_choices = dict(choices)
            self._set_stage("resolved_waiting_phone", "裁决已提交，等手机确认")
            return True

    def submit_decision(self, kind: str, choice: str, password: str = "") -> dict:
        sess = self._sess
        if not sess:
            raise ProtocolError("还没开始同步", "no_session")
        key = self._master_key()
        body = {"kind": kind, "choice": choice, "password": password}
        if kind == "generation":
            _status, payload = self._decide_generation(body, sess, key)
        elif kind == "cross_vault":
            _status, payload = self._decide_cross_vault(body, sess, key)
        else:
            raise ProtocolError(f"未知的裁决类型：{kind}", "bad_choice")
        self._set_stage("decision_done", "裁决已提交，等手机上传数据")
        return payload

    # ------------------------------------------------------------------
    # 生命周期
    # ------------------------------------------------------------------

    def start(self, mode: str = MODE_PAIRING, port: int = 0) -> dict:
        if self._httpd is not None:
            raise RuntimeError("同步服务已经在监听，先关闭再重开")
        if mode not in (MODE_PAIRING, MODE_SYNC):
            raise ValueError(f"未知模式：{mode}")

        peer = self._store.peer()
        if mode == MODE_SYNC and not peer:
            raise ProtocolError("还没有配对过的手机，先走配对", "not_paired")

        # 解除配对后回到配对模式：清理上一任配对留下的未提交暂存，防止新配对设备重放
        if mode == MODE_PAIRING and not peer:
            old_staged = self._store.staged_meta()
            if old_staged:
                if old_staged.get("path"):
                    sync_apply.discard_staged(old_staged["path"])
                self._store.clear_staged()

        self._store.ensure_tls_identity()
        ctx = sync_tls.make_server_context(
            self._store.cert_path, self._store.key_path,
            peer["cert_pem"] if mode == MODE_SYNC else None)

        self._pair_token = self._new_pair_token()
        self._pair = None
        self._sess = None
        self._mode = mode
        self._reset_failures()

        httpd = _SyncHTTPServer((self._bind, self._resolve_port(port)), _Handler, self, ctx)
        self._httpd = httpd
        self._port = httpd.server_address[1]
        self._last_activity = time.time()
        self._set_stage("listening", "等待手机连接" if mode == MODE_SYNC else "等待手机扫码")

        self._thread = threading.Thread(target=httpd.serve_forever,
                                        kwargs={"poll_interval": 0.2}, daemon=True)
        self._thread.start()
        if mode == MODE_SYNC:
            try:
                self._mdns = sync_mdns.MdnsAdvertiser(self._port)
                if not self._mdns.start():
                    self._mdns = None
            except Exception:
                self._mdns = None
        self._watchdog = threading.Thread(target=self._idle_loop, daemon=True)
        self._watchdog.start()
        return {"port": self._port, "mode": mode, "bind": self._bind, "qr": self.qr_payload()}

    def _shutdown_httpd(self, httpd: _SyncHTTPServer | None):
        if httpd is None:
            return
        try:
            httpd.shutdown()
        except Exception:
            pass
        try:
            httpd.server_close()
        except Exception:
            pass

    def stop(self):
        httpd = self._httpd
        self._httpd = None
        self._sess = None
        mdns = getattr(self, "_mdns", None)
        if mdns is not None:
            try:
                mdns.stop()
            except Exception:
                pass
            self._mdns = None
        self._set_stage("idle", "")
        if httpd is not None:
            if threading.current_thread() is self._thread:
                # 防止在 accept 线程内调用 httpd.shutdown() 自锁
                threading.Thread(target=self._shutdown_httpd, args=(httpd,), daemon=True).start()
            else:
                self._shutdown_httpd(httpd)

    def is_running(self) -> bool:
        return self._httpd is not None

    @property
    def port(self) -> int:
        return self._port

    @property
    def mode(self) -> str | None:
        return self._mode

    def touch(self):
        self._last_activity = time.time()

    def _idle_loop(self):
        while self._httpd is not None:
            time.sleep(1.0)
            if self._httpd is None:
                return
            idle_for = time.time() - self._last_activity
            limit = _HOLD_MAX if self._stage in _HOLD_STAGES else self._idle_timeout
            if idle_for > limit:
                self.stop()
                return

    def _resolve_port(self, requested: int) -> int:
        candidates: list[int] = []
        if requested:
            candidates.append(requested)
        pinned = os.environ.get("PWGRAPH_SYNC_RANDOM_PORT", "").strip() in ("1", "true", "yes")
        if pinned:
            return candidates[0] if candidates else 0
        if self._port and self._port not in candidates:
            candidates.append(self._port)
        if DEFAULT_PORT not in candidates:
            candidates.append(DEFAULT_PORT)
            candidates.extend(range(DEFAULT_PORT + 1, DEFAULT_PORT + _PORT_SCAN))
        for p in candidates:
            if self._port_is_free(p):
                return p
        return 0

    def _port_is_free(self, port: int) -> bool:
        probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            probe.bind((self._bind, port))
            return True
        except OSError:
            return False
        finally:
            probe.close()

    def qr_payload(self) -> dict:
        payload = {
            "protocol_version": proto.PROTOCOL_VERSION,
            "ips": local_ipv4_addresses(),
            "port": self._port,
            "pc_cert_sha256": self._store.cert_sha256(),
            "pc_device_id": self._store.ensure_device_id(),
        }
        if self._mode == MODE_PAIRING:
            payload["pair_token"] = self._pair_token
        return payload

    # ------------------------------------------------------------------
    # 访问控制
    # ------------------------------------------------------------------

    @staticmethod
    def _new_pair_token() -> str:
        return secrets.token_urlsafe(24)

    def begin_session(self, wait_seconds: float = 0.0) -> bool:
        if wait_seconds > 0:
            return self._gate.acquire(timeout=wait_seconds)
        return self._gate.acquire(blocking=False)

    def end_session(self):
        if self._gate.locked():
            try:
                self._gate.release()
            except RuntimeError:
                pass

    def _reset_failures(self):
        with self._fail_lock:
            self._fail_count = 0
            self._last_failure = None

    def note_failure(self, kind: str, detail: str = ""):
        with self._fail_lock:
            self._fail_count += 1
            self._last_failure = {"kind": kind, "detail": detail[:200],
                                  "at": time.time(), "count": self._fail_count}
            tripped = self._fail_count >= self._max_failures
        if tripped:
            self._pair_token = self._new_pair_token()
            self.stop()

    def failure_state(self) -> dict:
        with self._fail_lock:
            return {"count": self._fail_count, "last": self._last_failure,
                    "tripped": self._fail_count >= self._max_failures}

    # ------------------------------------------------------------------
    # 进程内接口
    # ------------------------------------------------------------------

    def pending_pairing(self) -> dict | None:
        with self._lock:
            if not self._pair:
                return None
            return {
                "sas": self._pair["sas"],
                "phone_device_id": self._pair["phone_device_id"],
                "phone_cert_sha256": self._pair["phone_cert_sha256"],
                "approved": self._pair["approved"],
            }

    def approve_pairing(self) -> bool:
        with self._lock:
            if not self._pair:
                return False
            self._pair["approved"] = True
            return True

    def reject_pairing(self):
        with self._lock:
            if self._pair:
                self._pair["rejected"] = True

    def pending_decision(self) -> dict | None:
        with self._lock:
            return self._sess.get("decision") if self._sess else None

    # ------------------------------------------------------------------
    # 库访问
    # ------------------------------------------------------------------

    def _master_key(self) -> bytes:
        with self._vault._io_lock:
            key = getattr(self._vault, "_key", None)
            con = getattr(self._vault, "_mem_con", None)
            if key is None or con is None:
                raise ProtocolError("电脑端密码库处于锁定状态，先解锁再同步", "locked")
            return key

    def _local_view(self):
        with self._vault._io_lock:
            key = getattr(self._vault, "_key", None)
            con = getattr(self._vault, "_mem_con", None)
            if key is None or con is None:
                raise ProtocolError("电脑端密码库处于锁定状态", "locked")
            return sync_merge.read_view_con(con, key, "pc")

    def _pc_state(self) -> tuple:
        view = self._local_view()
        st = self._store.load_state()
        header = getattr(self._vault, "_header_meta", None) or {}
        digest = proto.digest_of(view)
        is_empty = not (view.accounts or view.identities or view.categories or view.links)
        state = proto.state_header(view, header, st.get("last_sync_id") or "", digest, is_empty)
        state["prev_sync_id"] = st.get("prev_sync_id") or ""
        state["sync_history"] = st.get("sync_history") or []
        return view, state

    def _base_view(self, sync_id: str, key: bytes):
        st = self._store.load_state()
        slot = None
        if sync_id and sync_id == st.get("last_sync_id"):
            slot = "current"
        elif sync_id and sync_id == st.get("prev_sync_id"):
            slot = "prev"
        if not slot:
            return None
        data = self._store.read_base(key, slot)
        if not data:
            return None
        try:
            return proto.baseline_from_dict(data, f"base:{sync_id}")
        except Exception:
            return None

    # ------------------------------------------------------------------
    # 路由
    # ------------------------------------------------------------------

    def route(self, method: str, path: str, body: dict, sock) -> tuple:
        path = path.split("?", 1)[0].rstrip("/") or "/"
        table = {
            ("POST", "/pair/hello"): self._pair_hello,
            ("POST", "/pair/status"): self._pair_status,
            ("POST", "/pair/finish"): self._pair_finish,
            ("POST", "/sync/hello"): self._sync_hello,
            ("POST", "/sync/auth"): self._sync_auth,
            ("POST", "/sync/decide"): self._sync_decide,
            ("POST", "/sync/upload"): self._sync_upload,
            ("POST", "/sync/resolve"): self._sync_resolve,
            ("POST", "/sync/ack"): self._sync_ack,
            ("POST", "/sync/discard"): self._sync_discard,
            ("GET", "/sync/pending"): self._sync_pending,
            ("POST", "/sync/pending"): self._sync_pending,
            ("GET", "/sync/container"): self._sync_container,
            ("GET", "/sync/init_container"): self._sync_init_container,
            ("GET", "/sync/ping"): lambda _b, _s: (200, {"ok": True, "mode": self._mode}),
        }
        fn = table.get((method, path))
        if fn is None:
            raise ProtocolError(f"没有这个接口：{method} {path}", "not_found")
        return fn(body, sock)

    # ------------------------------------------------------------------
    # 配对
    # ------------------------------------------------------------------

    def _pair_hello(self, body: dict, sock):
        if self._mode != MODE_PAIRING:
            raise ProtocolError("当前不在配对模式", "wrong_mode")
        token = str(body.get("pair_token") or "")
        if not token or not hmac.compare_digest(token, self._pair_token):
            self.note_failure("pair_token", "配对码不匹配")
            raise ProtocolError("配对码不对，重新扫一次电脑上的二维码", "invalid_pair_token")

        phone_cert_pem = str(body.get("phone_cert_pem") or "")
        phone_device_id = str(body.get("phone_device_id") or "")
        phone_entropy_hex = str(body.get("phone_entropy") or "")
        if not phone_cert_pem or not phone_device_id or not phone_entropy_hex:
            raise ProtocolError("配对请求缺少证书、设备标识或随机熵", "bad_pair_request")
        try:
            phone_der = sync_tls.cert_der_from_pem(phone_cert_pem)
            phone_entropy = bytes.fromhex(phone_entropy_hex)
        except Exception as exc:
            raise ProtocolError(f"配对请求里的证书或熵不合法：{exc}", "bad_pair_request") from exc
        if len(phone_entropy) < 16:
            raise ProtocolError("配对熵太短", "bad_pair_request")

        ident = self._store.ensure_tls_identity()
        sas = proto.compute_sas(ident["cert_der"], phone_der, token)
        server_entropy = os.urandom(32)

        with self._lock:
            if self._pair and self._pair.get("approved"):
                raise ProtocolError("已有已核对的配对正在完成，请稍候", "pair_in_progress")
            self._pair = {
                "sas": sas,
                "phone_device_id": phone_device_id,
                "phone_cert_pem": phone_cert_pem,
                "phone_cert_sha256": proto.cert_der_sha256(phone_der),
                "phone_entropy": phone_entropy,
                "server_entropy": server_entropy,
                "pair_token": token,
                "approved": False,
                "rejected": False,
            }
        self._set_stage("pairing_pending", "等电脑端核对 6 位数字")
        return 200, {
            "ok": True,
            "sas": sas,
            "pc_cert_sha256": ident["cert_sha256"],
            "pc_cert_pem": ident["cert_pem"],
            "pc_device_id": self._store.ensure_device_id(),
            "server_entropy": server_entropy.hex(),
        }

    def _pair_status(self, body: dict, sock):
        with self._lock:
            if not self._pair:
                raise ProtocolError("没有正在进行的配对", "no_pairing")
            return 200, {"ok": True, "sas": self._pair["sas"],
                         "approved": self._pair["approved"],
                         "rejected": self._pair["rejected"]}

    def _pair_finish(self, body: dict, sock):
        with self._lock:
            pair = self._pair
            if not pair:
                raise ProtocolError("没有正在进行的配对", "no_pairing")
            if pair["rejected"]:
                raise ProtocolError("电脑端拒绝了这次配对", "rejected")
            if not pair["approved"]:
                raise ProtocolError("电脑端还没有核对这 6 位数字", "not_approved")
            req_dev = str(body.get("phone_device_id") or "")
            if req_dev and req_dev != pair["phone_device_id"]:
                raise ProtocolError("配对完成请求的设备标识不一致", "auth_failed")

            key = self._master_key()
            pair_key = proto.derive_pair_key(pair["phone_entropy"], pair["server_entropy"],
                                             pair["pair_token"])
            self._store.wrap_pair_key(key, pair_key)
            self._store.set_peer(pair["phone_device_id"], pair["phone_cert_pem"])
            self._pair = None
            # 立即使本次一次性配对码失效，堵住切同步模式前的 1s 重放窗口
            self._pair_token = self._new_pair_token()
        ident = self._store.ensure_tls_identity()
        self._reset_failures()
        self._set_stage("paired", "配对完成")
        threading.Thread(target=self._switch_to_sync_after_pair, daemon=True).start()
        return 200, {
            "ok": True,
            "pc_device_id": self._store.ensure_device_id(),
            "pc_cert_pem": ident["cert_pem"],
        }

    def _switch_to_sync_after_pair(self):
        time.sleep(1.0)
        try:
            if self._mode != MODE_PAIRING or not self._store.peer():
                return
            port = self._port
            self.stop()
            self.start(MODE_SYNC, port=port)
        except Exception as exc:
            traceback.print_exc()
            self.note_failure("mode_switch", f"配对后切同步模式失败：{exc}")

    # ------------------------------------------------------------------
    # 同步：握手与鉴权
    # ------------------------------------------------------------------

    def _peer_cert_sha(self, sock) -> str:
        try:
            return sync_tls.peer_cert_sha256(sock)
        except Exception as exc:
            raise ProtocolError(f"拿不到手机证书：{exc}", "no_peer_cert") from exc

    def _sess_or_fail(self) -> dict:
        with self._lock:
            if not self._sess:
                raise ProtocolError("还没有握手，先调 /sync/hello", "no_session")
            return self._sess

    def _authed_sess(self) -> dict:
        sess = self._sess_or_fail()
        if not sess.get("pair_key"):
            raise ProtocolError("还没有通过解锁验证", "auth_failed")
        return sess

    def _sync_hello(self, body: dict, sock):
        if self._mode != MODE_SYNC:
            raise ProtocolError("当前不在同步模式", "wrong_mode")
        peer = self._store.peer()
        if not peer:
            raise ProtocolError("还没有配对过的手机", "not_paired")
        self._master_key()

        nonce_phone = str(body.get("nonce_phone") or "")
        if not nonce_phone:
            raise ProtocolError("缺少会话随机数", "bad_hello")
        peer_sha = self._peer_cert_sha(sock)
        expected_sha = sync_tls.cert_sha256_from_pem(peer["cert_pem"])
        if peer_sha != expected_sha:
            self.note_failure("peer_cert", f"证书指纹不符：{peer_sha}")
            raise ProtocolError("这台手机的证书和配对时记录的不一致", "peer_mismatch")

        nonce_pc = proto.new_nonce()
        self._set_stage("connected", "已连接，正在校验解锁状态")
        with self._lock:
            self._sess = {
                "nonce_pc": nonce_pc,
                "nonce_phone": nonce_phone,
                "pc_cert_sha": self._store.cert_sha256(),
                "phone_cert_sha": peer_sha,
                "pair_key": None,
                "route": None,
                "plan": None,
                "remote_view": None,
                "choices": {},
                "staged_path": None,
                "intent": None,
                "decision": None,
                "require_peer_rekey": False,
            }
        return 200, {"ok": True, "nonce_pc": nonce_pc,
                     "pc_cert_sha256": self._store.cert_sha256(),
                     "protocol_version": proto.PROTOCOL_VERSION}

    def _sync_auth(self, body: dict, sock):
        sess = self._sess_or_fail()
        key = self._master_key()
        pair_key = self._store.unwrap_pair_key(key)
        if pair_key is None:
            self.note_failure("pair_key", "本地配对密钥解不开（可能改过主密码）")
            raise ProtocolError("本机配对密钥解不开，重新配对一次", "not_paired")

        view, pc_state = self._pc_state()
        ctx = proto.session_ctx(sess["pc_cert_sha"], sess["phone_cert_sha"],
                                sess["nonce_pc"], sess["nonce_phone"])

        phone_state = body.get("state") or {}
        if not isinstance(phone_state, dict) or not phone_state.get("vault_id"):
            raise ProtocolError("手机没有带上状态头", "bad_state")

        expect = proto.unlock_mac(pair_key, ctx, str(phone_state.get("vault_id") or ""))
        got = str(body.get("mac") or "")
        if not got or not hmac.compare_digest(got, expect):
            self.note_failure("unlock_mac", "解锁证明不匹配")
            raise ProtocolError("解锁验证没通过（对方锁着库或配对关系已失效）", "auth_failed")

        same_gen = proto.same_generation(pc_state, phone_state)
        blocked, why = proto.capability_block(pc_state, phone_state)
        if blocked:
            with self._lock:
                sess["pair_key"] = None
            raise ProtocolError(why, "peer_too_old")
        if same_gen:
            want = proto.epoch_mac(key, ctx, str(phone_state.get("vault_id") or ""),
                                   phone_state.get("key_epoch"), phone_state.get("key_id"))
            got_epoch = str(body.get("epoch_mac") or "")
            if not got_epoch or not hmac.compare_digest(got_epoch, want):
                self.note_failure("epoch_mac", "同世代增强校验不匹配")
                raise ProtocolError("两端在同一代但增强校验没通过", "auth_failed")

        staged = self._store.staged_meta()
        route, reason = proto.route_branch(pc_state, phone_state, staged)
        reuse_rekey = bool(staged and staged.get("require_peer_rekey"))
        with self._lock:
            sess["pair_key"] = pair_key
            sess["phone_state"] = phone_state
            sess["route"] = route
            sess["decision"] = None
            if reuse_rekey:
                sess["require_peer_rekey"] = True

        reply = {
            "ok": True,
            "route": route,
            "reason": reason,
            "pc_state": pc_state,
            "mac_pc": proto.unlock_mac(pair_key, ctx, view.vault_id),
            "staged": self._staged_summary(),
        }
        if same_gen:
            reply["epoch_mac_pc"] = proto.epoch_mac(key, ctx, view.vault_id,
                                                    pc_state["key_epoch"], pc_state["key_id"])
        if route == proto.ROUTE_KEY_GENERATION:
            with self._lock:
                sess["decision"] = {"kind": "generation",
                                    "pc": {"key_epoch": pc_state["key_epoch"],
                                           "key_id": pc_state["key_id"]},
                                    "phone": {"key_epoch": phone_state.get("key_epoch"),
                                              "key_id": phone_state.get("key_id")}}
            self._set_stage("waiting_decision", "两端主密码不在同一代，等电脑端选定")
        elif route == proto.ROUTE_CROSS_VAULT:
            with self._lock:
                sess["decision"] = {"kind": "cross_vault",
                                    "pc_vault_id": pc_state["vault_id"],
                                    "phone_vault_id": phone_state.get("vault_id")}
            self._set_stage("waiting_decision", "两端不是同一个库，等电脑端三选一")
        elif route == proto.ROUTE_INIT_FROM_PC:
            with self._lock:
                sess["intent"] = "override_pc"
            self._set_stage("receiving", "手机是空库，准备下发电脑主库")
        elif route == proto.ROUTE_IN_SYNC:
            self._set_stage("done", "两端已一致")
        else:
            self._set_stage("receiving", reason)
        self._reset_failures()
        return 200, reply

    # ------------------------------------------------------------------
    # 同步：世代与跨库裁决
    # ------------------------------------------------------------------

    def _sync_decide(self, body: dict, sock):
        sess = self._authed_sess()
        key = self._master_key()
        kind = str(body.get("kind") or "")
        if kind == "generation":
            return self._decide_generation(body, sess, key)
        if kind == "cross_vault":
            return self._decide_cross_vault(body, sess, key)
        raise ProtocolError(f"未知的裁决类型：{kind}", "bad_choice")

    def _decide_generation(self, body: dict, sess: dict, key: bytes):
        choice = str(body.get("choice") or "")
        if choice not in (proto.KEY_GEN_KEEP_PC, proto.KEY_GEN_KEEP_PHONE):
            raise ProtocolError("世代裁决只能选 pc 或 phone", "bad_choice")

        _view, pc_state = self._pc_state()
        phone_state = sess.get("phone_state") or {}
        nxt = proto.next_generation(pc_state, phone_state, choice)
        try:
            pc_epoch = int(pc_state.get("key_epoch") or 1)
            ph_epoch = int(phone_state.get("key_epoch") or 1)
        except (TypeError, ValueError):
            pc_epoch = ph_epoch = 1

        pc_wins_high = (choice == proto.KEY_GEN_KEEP_PC and pc_epoch > ph_epoch)
        phone_wins_high = (choice == proto.KEY_GEN_KEEP_PHONE and ph_epoch > pc_epoch)

        def _proven_key(header: dict, password: str) -> bytes:
            derived = sync_merge.derive_key(header, password) if header.get("salt") else None
            if derived is None:
                self.note_failure("gen_password", "世代裁决时输入的主密码不正确")
                raise ProtocolError("输入的密码没能解开那一代的容器头", "auth_failed")
            return derived

        key_from_phone = False
        if pc_wins_high:
            pass
        elif phone_wins_high:
            header = phone_state.get("container") or {}
            # 防止对端容器头声明极低 kdf_n 降级本机密钥强度
            safe_n = max(security.parse_kdf_n(header.get("kdf_n")), security.SCRYPT_N)
            safe_header = {"salt": str(header.get("salt") or ""),
                           "kdf_n": str(safe_n),
                           "check": str(header.get("check") or "")}
            new_key = _proven_key(safe_header, str(body.get("password") or ""))
            self._vault.reencrypt_all(
                key, new_key, safe_header,
                delete_fwrap=False,
                key_epoch_override=nxt["key_epoch"],
                key_id_override=nxt["key_id"])
            self._store.rekey(key, new_key)
            key = new_key
            key_from_phone = True
        else:
            header = ((pc_state if choice == proto.KEY_GEN_KEEP_PC else phone_state).get("container") or {})
            password = str(body.get("password") or "")
            proven = _proven_key(header, password)
            if choice == proto.KEY_GEN_KEEP_PC and not hmac.compare_digest(proven, key):
                raise ProtocolError("输入的密码和电脑当前主密码不是同一个", "auth_failed")
            new_salt = base64.b64encode(os.urandom(16)).decode("ascii")
            new_key = security.derive(password, new_salt, n=security.SCRYPT_N_STRONG)
            self._vault.reencrypt_all(
                key, new_key,
                {"salt": new_salt,
                 "kdf_n": str(security.SCRYPT_N_STRONG),
                 "check": security.encrypt(new_key, "vault-ok")},
                delete_fwrap=False,
                key_epoch_override=nxt["key_epoch"],
                key_id_override=nxt["key_id"])
            self._store.rekey(key, new_key)
            key = new_key
            key_from_phone = (choice == proto.KEY_GEN_KEEP_PHONE)

        # 只要手机不能继续用原盐/原主密钥打开下发容器（选 pc 或电脑重新生成了盐），都必须要求对端重派生
        require_peer_rekey = (choice == proto.KEY_GEN_KEEP_PC) or (not nxt["reuse_phone_header"])

        with self._lock:
            sess["route"] = proto.ROUTE_MERGE
            sess["decision"] = None
            sess["require_peer_rekey"] = require_peer_rekey
            sess["generation_choice"] = choice

        _, pc_state2 = self._pc_state()
        header = getattr(self._vault, "_header_meta", None) or {}
        return 200, {
            "ok": True,
            "route": proto.ROUTE_MERGE,
            "generation": nxt,
            "key_from_phone": key_from_phone,
            "require_peer_rekey": require_peer_rekey,
            "keyfile_reset_hint": False,
            "pc_state": pc_state2,
            "new_container": proto.container_header_public(header),
        }

    def _decide_cross_vault(self, body: dict, sess: dict, key: bytes):
        choice = str(body.get("choice") or "")
        if choice not in (proto.CROSS_VAULT_PC_WINS, proto.CROSS_VAULT_PHONE_WINS,
                          proto.CROSS_VAULT_MERGE):
            raise ProtocolError("跨库初始化只能选 pc / phone / merge", "bad_choice")
        with self._lock:
            sess["decision"] = None
            sess["cross_vault_choice"] = choice
            sess["require_peer_rekey"] = True
            if choice == proto.CROSS_VAULT_PC_WINS:
                sess["route"] = proto.ROUTE_INIT_FROM_PC
                sess["intent"] = "override_pc"
            else:
                sess["route"] = proto.ROUTE_MERGE
                sess["intent"] = ("override_phone" if choice == proto.CROSS_VAULT_PHONE_WINS
                                  else "cross_merge")
        return 200, {"ok": True, "route": sess["route"], "intent": sess["intent"],
                     "next": ("下载电脑库" if choice == proto.CROSS_VAULT_PC_WINS
                              else "上传手机逻辑快照")}

    # ------------------------------------------------------------------
    # 同步：上传、裁决与暂存
    # ------------------------------------------------------------------

    def _sync_upload(self, body: dict, sock):
        sess = self._authed_sess()
        key = self._master_key()
        intent = sess.get("intent") or "merge"
        phone_state = sess.get("phone_state") or {}
        expected_vault = str(phone_state.get("vault_id") or "")

        local_view = self._local_view()
        remote_view = proto.view_from_snapshot(body, key, "phone", local_view=local_view)
        if expected_vault and remote_view.vault_id != expected_vault:
            raise ProtocolError("上行快照的 vault_id 与握手声明不一致", "bad_snapshot")

        with self._lock:
            sess["remote_view"] = remote_view
            sess["plan"] = None
            sess["choices"] = {}

        base_sync_id = str(phone_state.get("last_sync_id") or "")

        if intent == "override_phone":
            plan = proto.build_override_plan(local_view, remote_view,
                                             base_sync_id=base_sync_id,
                                             target_sync_id=None)
            plan["meta_ops"] = {"vault_id": remote_view.vault_id}
            return self._finalize_plan(sess, plan)

        if intent == "cross_merge":
            merged = sync_crossvault.merge_cross_vault(local_view, remote_view)
            plan = proto.build_override_plan(local_view, merged["view"],
                                             base_sync_id=base_sync_id,
                                             target_sync_id=None)
            plan["meta_ops"] = {"vault_id": local_view.vault_id}
            plan["cross_vault_stats"] = merged["stats"]
            return self._finalize_plan(sess, plan)

        base_view = self._base_view(base_sync_id, key)
        plan = sync_merge.build_plan(base_view, local_view, remote_view,
                                     base_sync_id=base_sync_id or None,
                                     target_sync_id=None,
                                     vault_id=local_view.vault_id)
        with self._lock:
            sess["plan"] = plan
        if not plan.get("ready"):
            self._set_stage("waiting_conflicts", f"{len(plan['conflicts'])} 条冲突待裁决")
            return 200, {"ok": True, "route": "conflict",
                         "plan_id": plan["plan_id"],
                         "conflicts": plan["conflicts"],
                         "stats": plan["stats"]}
        return self._finalize_plan(sess, plan)

    def _sync_resolve(self, body: dict, sock):
        sess = self._authed_sess()
        plan = sess.get("plan")
        if not plan:
            raise ProtocolError("还没有生成合并计划，先上传快照", "no_plan")
        choices = body.get("choices") or {}
        if not isinstance(choices, dict):
            raise ProtocolError("裁决结果格式不对", "bad_choice")

        key = self._master_key()
        local_view = self._local_view()
        remote_view = sess.get("remote_view")
        if remote_view is None:
            raise ProtocolError("远端快照已丢失，请重新上传", "no_snapshot")

        local2, remote2, extra = proto.apply_resolutions(local_view, remote_view, plan, choices)
        base_sync_id = str((sess.get("phone_state") or {}).get("last_sync_id") or "")
        base_view = self._base_view(base_sync_id, key)
        plan2 = sync_merge.build_plan(base_view, local2, remote2,
                                      base_sync_id=base_sync_id or None,
                                      target_sync_id=None,
                                      vault_id=local2.vault_id)
        proto.merge_extra_operations(plan2, extra)
        plan2["stats"]["operations"] = len(plan2["operations"])
        plan2["inputs_digest"]["local"] = sync_merge.logical_digest(local_view)
        with self._lock:
            sess["plan"] = plan2
            sess["remote_view"] = remote2
            sess["choices"] = choices
        if not plan2.get("ready"):
            return 200, {"ok": True, "route": "conflict", "plan_id": plan2["plan_id"],
                         "conflicts": plan2["conflicts"], "stats": plan2["stats"]}
        return self._finalize_plan(sess, plan2)

    def _finalize_plan(self, sess: dict, plan: dict):
        key = self._master_key()
        old = self._store.staged_meta()
        if old and old.get("path"):
            sync_apply.discard_staged(old["path"])
        target_sync_id = self._store.next_sync_id()
        plan["target_sync_id"] = target_sync_id
        plan["meta_ops"] = {**(plan.get("meta_ops") or {}), "last_sync_id": target_sync_id}

        result = sync_apply.stage_apply(plan, self._db_path, key)
        staged_path = result["staged_path"]
        sha = result.get("sha256")
        size = result.get("size")
        if sha is None or size is None:
            with open(staged_path, "rb") as f:
                blob = f.read()
            sha = hashlib.sha256(blob).hexdigest()
            size = len(blob)

        meta = {
            "plan_id": plan["plan_id"],
            "base_sync_id": plan.get("base_sync_id") or "",
            "target_sync_id": target_sync_id,
            "sha256": sha,
            "expected_digest": plan["expected_digest"],
            "path": staged_path,
            "created_at": time.time(),
            "mode": plan.get("mode"),
            "meta_ops": plan.get("meta_ops") or {},
            "require_peer_rekey": bool(sess.get("require_peer_rekey")),
        }
        self._store.set_staged(meta)
        with self._lock:
            sess["staged_path"] = staged_path
            sess["plan"] = plan
            sess["route"] = "apply"
            sess["target_sync_id"] = target_sync_id
            self._ui_choices = {}
        self._set_stage("waiting_ack", "已下发，等手机落盘回执")
        return 200, {
            "ok": True,
            "route": "apply",
            "target_sync_id": target_sync_id,
            "container_sha256": sha,
            "expected_digest": plan["expected_digest"],
            "size": size,
            "base_sync_id": meta["base_sync_id"],
            "stats": plan.get("stats") or {},
            "meta_ops": plan.get("meta_ops") or {},
            "require_peer_rekey": bool(sess.get("require_peer_rekey")),
        }

    # ------------------------------------------------------------------
    # 同步：容器下载与回执
    # ------------------------------------------------------------------

    def _sync_container(self, body: dict, sock):
        self._authed_sess()
        meta = self._store.staged_meta()
        if not meta:
            raise ProtocolError("电脑上没有待下发的暂存包", "no_staged")
        path = meta.get("path")
        if not path or not os.path.isfile(path):
            raise ProtocolError("暂存包文件已不在，重新生成一份", "no_staged")
        with open(path, "rb") as f:
            return 200, f.read()

    def _sync_init_container(self, body: dict, sock):
        sess = self._authed_sess()
        if sess.get("intent") != "override_pc":
            raise ProtocolError("当前不是「电脑覆盖手机」的初始化流程", "wrong_mode")
        if not os.path.isfile(self._db_path):
            raise ProtocolError("电脑上的库文件不存在", "no_db")
        with open(self._db_path, "rb") as f:
            blob = f.read()
        view, _ = self._pc_state()
        digest = proto.digest_of(view)
        target = self._store.next_sync_id()
        self._store.set_staged({
            "plan_id": "init",
            "base_sync_id": "",
            "target_sync_id": target,
            "sha256": hashlib.sha256(blob).hexdigest(),
            "expected_digest": digest,
            "path": "",
            "mode": "init",
            "meta_ops": {},
            "require_peer_rekey": bool(sess.get("require_peer_rekey")),
        })
        with self._lock:
            sess["target_sync_id"] = target
        return 200, blob

    def _staged_summary(self) -> dict | None:
        meta = self._store.staged_meta()
        if not meta:
            return None
        return {k: meta.get(k) for k in
                ("target_sync_id", "base_sync_id", "sha256", "expected_digest", "mode",
                 "require_peer_rekey")}

    def _sync_ack(self, body: dict, sock):
        sess = self._authed_sess()
        key = self._master_key()
        meta = self._store.staged_meta()
        if not meta:
            raise ProtocolError("电脑上没有待提交的暂存包", "no_staged")

        target = str(body.get("target_sync_id") or "") or str(meta.get("target_sync_id") or "")
        if target != meta.get("target_sync_id"):
            raise ProtocolError("回执里的基线号和电脑记录的不一致", "bad_ack")
        applied = str(body.get("applied_digest") or "")
        expected_digest = str(meta.get("expected_digest") or "")
        if expected_digest and applied != expected_digest:
            raise ProtocolError("手机落盘后的摘要与计划声明的不一致，拒绝提交", "digest_mismatch")

        if meta.get("mode") == "init":
            commit = {"snapshot": ""}
        else:
            with self._vault._io_lock:
                commit = sync_apply.commit_staged(meta["path"], self._db_path)
                self._vault.close_vault()
                self._vault.open_vault(key)

        original = meta.get("base_sync_id") or ""
        peer = self._store.peer() or {}
        self._store.record_baseline(meta["target_sync_id"], original,
                                    expected_digest, peer.get("device_id", ""))
        self._store.rotate_bases(key, proto.baseline_to_dict(self._local_view()))
        self._store.clear_staged()

        with self._lock:
            sess["staged_path"] = None
            sess["route"] = proto.ROUTE_IN_SYNC
            sess["intent"] = None
            sess["require_peer_rekey"] = False
            self._ui_choices = {}
        self._reset_failures()
        self._set_stage("done", "同步完成")
        return 200, {"ok": True, "sync_id": meta["target_sync_id"],
                     "snapshot": commit.get("snapshot", "")}

    def _sync_pending(self, body: dict, sock):
        sess = self._authed_sess()
        with self._lock:
            return 200, {
                "ok": True,
                "stage": self._stage,
                "route": sess.get("route"),
                "decision": sess.get("decision"),
                "conflicts": ((sess.get("plan") or {}).get("conflicts") or []),
                "choices": dict(self._ui_choices),
                "require_peer_rekey": bool(sess.get("require_peer_rekey")),
                "staged": self._staged_summary(),
            }

    def _sync_discard(self, body: dict, sock):
        self._authed_sess()
        meta = self._store.staged_meta()
        if meta and meta.get("path"):
            sync_apply.discard_staged(meta["path"])
        self._store.clear_staged()
        with self._lock:
            if self._sess:
                self._sess["staged_path"] = None
                self._sess["plan"] = None
                self._sess["route"] = None
        return 200, {"ok": True}
