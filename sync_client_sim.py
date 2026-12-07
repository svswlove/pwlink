#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：PWLink 手机端同步行为的 Python 模拟器——配对、mTLS 同步、世代裁决、落盘与回执。
设计初心：M4 是协议落地，但安卓端还没接。要验证协议只能先把「手机会怎么做」写成一份
          可复跑的参照实现：它按同样的规则解自己的库、算同样的摘要、在同样的地方拒绝。
          这份代码同时是安卓端实现者的对照物——每一处判断都对应协议文档的一节。
数据源与口径：手机库用与桌面完全相同的 PWV1 容器格式；端侧状态用 SyncStateStore；
              证书信任走「先握手后比对指纹」，因为真机上手机手里只有二维码里的那串 sha256。
上下游调用关系：被 tests/test_sync_m4.py 当作「手机」使用；依赖 sync_server.py 起的服务端。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import http.client
import json
import os
import secrets
import sqlite3
import ssl
import time

from cryptography.exceptions import InvalidTag

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import security
import sync_merge
import sync_protocol as proto
import sync_tls
from sync_state import SyncStateStore, _write_atomic
from vault_db import _PWV1_MAGIC, VaultRepository


class RemoteError(RuntimeError):
    """服务端明确拒绝；code 与 HTTP 响应里的 error 字段一致。"""

    def __init__(self, code: str, message: str = "", status: int = 0):
        super().__init__(f"{code}: {message}" if message else code)
        self.code = code
        self.message = message
        self.status = status


class PhoneSimulator:
    """一台手机的替身：有自己的库、自己的证书、自己的同步游标。"""

    def __init__(self, workdir: str, password: str, device_id: str | None = None,
                 kdf_n: int | None = None):
        self.workdir = os.path.abspath(workdir)
        os.makedirs(self.workdir, exist_ok=True)
        self.db_path = os.path.join(self.workdir, "vault.db")
        self.store = SyncStateStore(os.path.join(self.workdir, "sync_state"))
        self.store.ensure_dir()
        self.vault = VaultRepository(self.db_path, state_dir=os.path.join(self.workdir, "local"))
        self.password = password
        self._new_salt = ""
        self.kdf_n = int(kdf_n or security.SCRYPT_N_STRONG)
        self.key = security.derive(password, self._ensure_salt(), n=self.kdf_n)
        self.ident = self.store.ensure_tls_identity()
        self.cert_sha = self.ident["cert_sha256"]
        if device_id:
            data = self.store.load_device()
            data["device_id"] = device_id
            self.store.save_device(data)
        self.device_id = self.store.ensure_device_id()
        self.expected_pc_sha = ""
        self.pc_device_id = ""

    # ------------------------------------------------------------------
    # 本地库
    # ------------------------------------------------------------------

    def _ensure_salt(self) -> str:
        """新手机自己造盐；老库沿用容器头里的盐。"""
        if os.path.isfile(self.db_path):
            with open(self.db_path, "rb") as f:
                header, _, _ = VaultRepository._parse_pwv1_bytes(f.read())
            if header.get("salt"):
                return header["salt"]
        salt = base64.b64encode(os.urandom(16)).decode("ascii")
        self._new_salt = salt
        return salt

    def unlock(self):
        """解锁：首次解锁会建库并写盐与校验串。"""
        if not os.path.isfile(self.db_path):
            self.vault.open_vault(self.key)
            with self.vault.connect() as con:
                self.vault.set_meta(con, "salt", self._new_salt)
                self.vault.set_meta(con, "kdf_n", str(self.kdf_n))
                self.vault.set_meta(con, "check", security.encrypt(self.key, "vault-ok"))
            return
        self.vault.open_vault(self.key)

    def lock(self):
        self.vault.close_vault()

    def change_password(self, new_password: str):
        """手机本地改主密码：世代号自动 +1，配对密钥与基线跟着重封装。"""
        old_key = self.key
        new_salt = base64.b64encode(os.urandom(16)).decode("ascii")
        new_key = security.derive(new_password, new_salt, n=security.SCRYPT_N_STRONG)
        self.unlock()
        self.vault.reencrypt_all(old_key, new_key, {
            "salt": new_salt,
            "kdf_n": str(security.SCRYPT_N_STRONG),
            "check": security.encrypt(new_key, "vault-ok"),
        }, delete_fwrap=True)
        self.store.rekey(old_key, new_key)
        self.key = new_key
        self.password = new_password

    def add_account(self, platform: str, username: str, password: str,
                    category: str = "", note: str = "") -> int:
        self.unlock()
        return self.vault.save_account(self.key, {
            "platform": platform, "username": username, "password": password,
            "category": category, "note": note,
        })

    def set_account_password(self, username: str, new_password: str) -> bool:
        """改一个账号的密码：模拟「两端各自改了同一个账号」。"""
        self.unlock()
        with self.vault.connect() as con:
            row = con.execute("SELECT * FROM accounts WHERE username=?", (username,)).fetchone()
        if not row:
            return False
        self.vault.save_account(self.key, {
            "id": row["id"], "platform": row["platform"], "username": row["username"],
            "url": row["url"] or "", "category": row["category"] or "",
            "note": row["note"] or "", "password": new_password,
        })
        return True

    def delete_account_by_username(self, username: str) -> int:
        self.unlock()
        with self.vault.connect() as con:
            row = con.execute("SELECT id FROM accounts WHERE username=?", (username,)).fetchone()
        if not row:
            return 0
        self.vault.delete_account(int(row["id"]))
        return 1

    def account_count(self) -> int:
        self.unlock()
        with self.vault.connect() as con:
            return int(con.execute("SELECT COUNT(*) FROM accounts").fetchone()[0])

    def view(self):
        with self.vault._io_lock:
            con = self.vault._mem_con
            if con is None:
                self.unlock()
                con = self.vault._mem_con
            return sync_merge.read_view_con(con, self.key, "phone")

    def snapshot(self) -> dict:
        return proto.view_to_snapshot(self.view(), self.key)

    def state_header(self) -> dict:
        view = self.view()
        st = self.store.load_state()
        header = getattr(self.vault, "_header_meta", None) or {}
        digest = proto.digest_of(view)
        is_empty = not (view.accounts or view.identities or view.categories or view.links)
        return proto.state_header(view, header, st.get("last_sync_id") or "", digest, is_empty)

    # ------------------------------------------------------------------
    # HTTP
    # ------------------------------------------------------------------

    def _open(self, host: str, port: int, client_cert: bool = False):
        """连上电脑并立刻比对证书指纹：真机上手机手里只有二维码里的那一串 sha256。"""
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_3
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE       # 先握手、拿到证书再钉指纹，真机也是这个顺序
        if client_cert:
            ctx.load_cert_chain(self.store.cert_path, self.store.key_path)
        conn = http.client.HTTPSConnection(host, port, context=ctx, timeout=20)
        conn.connect()
        try:
            der = conn.sock.getpeercert(binary_form=True)
        except Exception as exc:
            conn.close()
            raise RemoteError("no_peer_cert", str(exc)) from exc
        got = hashlib.sha256(der).hexdigest()
        if not self.expected_pc_sha or got != self.expected_pc_sha:
            conn.close()
            raise RemoteError("pc_cert_mismatch",
                              f"电脑证书指纹不符：拿到 {got[:16]}，期望 {self.expected_pc_sha[:16]}")
        return conn

    @staticmethod
    def _post(conn, path: str, payload: dict) -> dict:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        conn.request("POST", path, body=raw,
                     headers={"Content-Type": "application/json",
                              "Content-Length": str(len(raw))})
        resp = conn.getresponse()
        data = resp.read()
        if resp.status >= 400:
            try:
                info = json.loads(data.decode("utf-8"))
            except Exception:
                info = {}
            raise RemoteError(info.get("error") or f"http_{resp.status}",
                              info.get("message") or "", resp.status)
        return json.loads(data.decode("utf-8")) if data else {}

    @staticmethod
    def _get(conn, path: str) -> bytes:
        conn.request("GET", path)
        resp = conn.getresponse()
        data = resp.read()
        if resp.status >= 400:
            try:
                info = json.loads(data.decode("utf-8"))
            except Exception:
                info = {}
            raise RemoteError(info.get("error") or f"http_{resp.status}",
                              info.get("message") or "", resp.status)
        return data

    # ------------------------------------------------------------------
    # 配对
    # ------------------------------------------------------------------

    def scan(self, qr: dict):
        """扫二维码：只记下证书指纹与电脑标识，真正的信任在第一次握手里校验。"""
        self.expected_pc_sha = str(qr.get("pc_cert_sha256") or "")
        self.pc_device_id = str(qr.get("pc_device_id") or "")

    def pair(self, host: str, port: int, qr: dict, on_sas=None) -> dict:
        """配对：出熵 → 拿电脑的核对码 → 等用户在电脑上点允许 → 落盘配对密钥。"""
        self.scan(qr)
        phone_entropy = os.urandom(32)
        conn = self._open(host, port)
        try:
            hello = self._post(conn, "/pair/hello", {
                "protocol_version": proto.PROTOCOL_VERSION,
                "phone_device_id": self.device_id,
                "phone_cert_pem": self.ident["cert_pem"],
                "pair_token": qr["pair_token"],
                "phone_entropy": phone_entropy.hex(),
            })
            sas = hello["sas"]
            pc_cert_pem = hello.get("pc_cert_pem") or ""
            if pc_cert_pem:
                pc_der = sync_tls.cert_der_from_pem(pc_cert_pem)
                if proto.cert_der_sha256(pc_der) != self.expected_pc_sha:
                    raise RemoteError("pc_cert_mismatch", "配对响应里的电脑证书指纹不符")
                expected_sas = proto.compute_sas(pc_der, self.ident["cert_der"], qr["pair_token"])
                if not hmac.compare_digest(sas, expected_sas):
                    raise RemoteError("sas_mismatch", "手机本地计算的配对码与电脑不一致")
            if on_sas:
                on_sas(sas)

            deadline = time.time() + 20
            approved = False
            while time.time() < deadline:
                st = self._post(conn, "/pair/status", {})
                if st.get("rejected"):
                    raise RemoteError("paired_rejected", "电脑端拒绝了这次配对")
                if st.get("approved"):
                    approved = True
                    break
                time.sleep(0.05)
            if not approved:
                raise RemoteError("pair_timeout", "电脑端迟迟没有核对配对码")

            final = self._post(conn, "/pair/finish", {})
        finally:
            conn.close()

        pair_key = proto.derive_pair_key(phone_entropy,
                                         bytes.fromhex(hello["server_entropy"]),
                                         qr["pair_token"])
        self.unlock()
        self.store.wrap_pair_key(self.key, pair_key)
        self.store.set_peer(final.get("pc_device_id") or self.pc_device_id,
                            "pc")   # 手机侧不存电脑证书 PEM，只认指纹
        self.pc_device_id = final.get("pc_device_id") or self.pc_device_id
        return {"sas": sas, "pc_device_id": self.pc_device_id}

    # ------------------------------------------------------------------
    # 同步
    # ------------------------------------------------------------------

    def open_session(self, host: str, port: int):
        conn = self._open(host, port, client_cert=True)
        nonce_phone = proto.new_nonce()
        hello = self._post(conn, "/sync/hello", {"nonce_phone": nonce_phone})
        pair_key = self.store.unwrap_pair_key(self.key)
        if pair_key is None:
            conn.close()
            raise RemoteError("no_pair_key", "手机侧配对密钥解不开")
        state = self.state_header()
        ctx = proto.session_ctx(hello["pc_cert_sha256"], self.cert_sha,
                                hello["nonce_pc"], nonce_phone)
        body = {
            "mac": proto.unlock_mac(pair_key, ctx, state["vault_id"]),
            "epoch_mac": proto.epoch_mac(self.key, ctx, state["vault_id"],
                                         state["key_epoch"], state["key_id"]),
            "state": state,
        }
        auth = self._post(conn, "/sync/auth", body)
        pc_vault = str((auth.get("pc_state") or {}).get("vault_id") or "")
        want = proto.unlock_mac(pair_key, ctx, pc_vault)
        if not hmac.compare_digest(str(auth.get("mac_pc") or ""), want):
            conn.close()
            raise RemoteError("auth_failed", "电脑的解锁证明不匹配，可能连到了伪装的服务")
        return conn, ctx, pair_key, auth

    def _poll_pc(self, conn, predicate, timeout: float = 90.0, interval: float = 0.15):
        """电脑端可能由人在界面上裁决：手机这边等着就行，不靠猜。"""
        deadline = time.time() + timeout
        while time.time() < deadline:
            st = self._post(conn, "/sync/pending", {})
            if predicate(st):
                return st
            time.sleep(interval)
        raise RemoteError("pc_timeout", "电脑端迟迟没有完成裁决")

    def sync(self, host: str, port: int, choices: dict | None = None,
             generation_choice: str | None = None,
             generation_password: str | None = None,
             cross_vault_choice: str | None = None,
             new_password: str | None = None,
             wait_for_pc: bool = False,
             on_conflicts=None, on_decision=None) -> dict:
        """跑完一次同步：握手 → 按分支走 → 需要时上传快照 → 落盘 → 回执。"""
        conn, ctx, pair_key, auth = self.open_session(host, port)
        try:
            route = auth["route"]
            result = {"route": route, "reason": auth.get("reason", "")}

            if route == proto.ROUTE_IN_SYNC:
                return result

            if route == proto.ROUTE_KEY_GENERATION:
                result["decision"] = auth.get("pc_state", {})
                if on_decision:
                    on_decision("key_generation", auth)
                if generation_choice:
                    decided = self._post(conn, "/sync/decide", {
                        "kind": "generation", "choice": generation_choice,
                        "password": generation_password or "",
                    })
                    result["generation"] = decided.get("generation")
                    route = decided["route"]
                elif wait_for_pc:
                    st = self._poll_pc(conn, lambda s: not s.get("decision"))
                    route = st.get("route") or proto.ROUTE_MERGE
                    result["generation"] = st.get("decision_result")
                else:
                    result["needs"] = "generation_decision"
                    return result

            if route == proto.ROUTE_CROSS_VAULT:
                if on_decision:
                    on_decision("cross_vault", auth)
                if cross_vault_choice:
                    decided = self._post(conn, "/sync/decide", {
                        "kind": "cross_vault", "choice": cross_vault_choice})
                    route = decided["route"]
                    result["intent"] = decided.get("intent")
                elif wait_for_pc:
                    st = self._poll_pc(conn, lambda s: not s.get("decision"))
                    route = st.get("route") or proto.ROUTE_MERGE
                else:
                    result["needs"] = "cross_vault_decision"
                    result["decision"] = auth.get("pc_state", {})
                    return result

            if route == proto.ROUTE_COMMIT_PENDING:
                # 手机已经落过盘，只是回执丢了：直接把现在的摘要交上去让电脑补交。
                applied = proto.digest_of(self.view())
                ack = self._post(conn, "/sync/ack", {
                    "target_sync_id": "", "applied_digest": applied})
                self._record(ack.get("sync_id", ""), "", applied)
                result.update({"route": "done", "sync_id": ack.get("sync_id")})
                return result

            if route == proto.ROUTE_RESEND_STAGED:
                blob = self._get(conn, "/sync/container")
                meta = self._staged_from_pc_state(auth)
                if meta.get("sha256") and hashlib.sha256(blob).hexdigest() != meta["sha256"]:
                    raise RemoteError("container_corrupt", "重发的容器与登记的哈希不一致")
                applied = self.apply_container(blob, meta, new_password=new_password)
                ack = self._post(conn, "/sync/ack", dict(meta, applied_digest=applied))
                self._record(meta["target_sync_id"], meta.get("base_sync_id", ""), applied)
                result.update({"route": "done", "sync_id": ack.get("sync_id")})
                return result

            if route == proto.ROUTE_INIT_FROM_PC:
                blob = self._get(conn, "/sync/init_container")
                self._install_init(blob, new_password)
                applied = proto.digest_of(self.view())
                ack = self._post(conn, "/sync/ack", {
                    "target_sync_id": "", "applied_digest": applied})
                self._record(ack.get("sync_id", ""), "", applied)
                result.update({"route": "done", "sync_id": ack.get("sync_id"),
                               "digest": applied})
                return result

            payload = self.snapshot()
            plan = self._post(conn, "/sync/upload", payload)
            if plan.get("route") == "conflict":
                if on_conflicts:
                    on_conflicts(plan["conflicts"])
                if not choices and wait_for_pc:
                    # 电脑端界面上裁决：手机这边等它把人做出的选择送过来
                    st = self._poll_pc(conn, lambda s: bool(s.get("choices")))
                    choices = st.get("choices") or {}
                if not choices:
                    result.update({"route": "conflict", "conflicts": plan["conflicts"],
                                   "needs": "conflict_choices"})
                    return result
                plan = self._post(conn, "/sync/resolve", {"choices": choices})

            blob = self._get(conn, "/sync/container")
            meta = {
                "target_sync_id": plan["target_sync_id"],
                "base_sync_id": plan.get("base_sync_id") or "",
                "sha256": plan["container_sha256"],
                "expected_digest": plan["expected_digest"],
            }
            if hashlib.sha256(blob).hexdigest() != meta["sha256"]:
                raise RemoteError("container_corrupt", "下载到的容器与声明的哈希不一致")
            applied = self.apply_container(blob, meta, new_password=new_password)
            # 先记基线号再发回执：库已经变了，回执只是通知。回执丢了下次才能识别成 commit_pending
            self._record(meta["target_sync_id"], meta["base_sync_id"], applied)
            ack = self._post(conn, "/sync/ack", {
                "target_sync_id": meta["target_sync_id"],
                "applied_digest": applied,
            })
            result.update({"route": "done", "sync_id": ack.get("sync_id"),
                           "digest": applied,
                           "require_peer_rekey": bool(plan.get("require_peer_rekey")),
                           "meta_ops": plan.get("meta_ops") or {}})
            return result
        finally:
            try:
                conn.close()
            except Exception:
                pass

    @staticmethod
    def _staged_from_pc_state(auth: dict) -> dict:
        staged = (auth.get("staged") or {})
        return {"target_sync_id": staged.get("target_sync_id", ""),
                "base_sync_id": staged.get("base_sync_id", ""),
                "sha256": staged.get("sha256", ""),
                "expected_digest": staged.get("expected_digest", "")}

    # ------------------------------------------------------------------
    # 落盘
    # ------------------------------------------------------------------

    def _derive_from_container(self, blob: bytes, password: str) -> tuple[dict, bytes]:
        header, _, _ = VaultRepository._parse_pwv1_bytes(blob)
        key = sync_merge.derive_key(header, password)
        if key is None:
            raise RemoteError("bad_password", "这个密码解不开下发的容器")
        return header, key

    def _install_init(self, blob: bytes, password: str | None):
        """首次初始化：手机整库换成电脑库（手机是空库时才允许走到这里）。

        下发的是电脑加密的容器，手机必须用电脑的主密码解开——这正是「单向初始化」的
        含义：从此这台手机用电脑的主密码。手机上输错一次就不动本地库。
        """
        if self.account_count() > 0:
            raise RemoteError("not_empty", "手机本地不是空库，不能直接接受单向初始化")
        if not password:
            raise RemoteError("need_password", "首次接管电脑主库要在手机上输入电脑的主密码")
        _, key = self._derive_from_container(blob, password)
        self._verify_or_raise(blob, key)
        old_key = self.key
        self.key = key
        self._replace_db(blob)
        if key != old_key:
            self.store.rekey(old_key, key)
        self.password = password

    def _verify_or_raise(self, blob: bytes, key: bytes) -> str:
        header, nonce, ct = VaultRepository._parse_pwv1_bytes(blob)
        sqlite_bytes = AESGCM(key).decrypt(nonce, ct, _PWV1_MAGIC)
        con = sqlite3.connect(":memory:")
        try:
            con.deserialize(VaultRepository._normalize_sqlite_bytes(sqlite_bytes))
            con.row_factory = sqlite3.Row
            view = sync_merge.read_view_con(con, key, "incoming")
            return proto.digest_of(view)
        finally:
            con.close()

    def _replace_db(self, blob: bytes):
        self.lock()
        _write_atomic(self.db_path, blob)
        self.vault.open_vault(self.key)
    def _try_verify(self, blob: bytes, key: bytes):
        try:
            return self._verify_or_raise(blob, key)
        except InvalidTag:
            return None
        except Exception:
            return None

    def _resolve_open_key(self, blob: bytes, new_password: str | None):
        """找出能打开这个容器的钥匙。

        三种情况都要能过：同世代（当前钥匙）、同代分叉（同一密码换了盐）、
        电脑胜出（换了密码，用户刚在手机上输入）。所以按「新密码 → 当前钥匙 → 当前密码」
        顺序试，第一个解得开且摘要对得上的就用它。全程不落盘任何密钥材料。
        """
        header, _, _ = VaultRepository._parse_pwv1_bytes(blob)
        tried: list[tuple[str, bytes]] = []
        if new_password:
            derived = sync_merge.derive_key(header, new_password)
            if derived:
                tried.append(("new_password", derived))
        tried.append(("current_key", self.key))
        derived = sync_merge.derive_key(header, self.password)
        if derived and all(derived != k for _, k in tried):
            tried.append(("current_password", derived))

        for label, key in tried:
            digest = self._try_verify(blob, key)
            if digest is not None:
                return key, digest, label
        raise RemoteError("bad_password",
                          "下发的容器用当前密码和刚输入的密码都打不开")

    def apply_container(self, blob: bytes, meta: dict,
                        new_password: str | None = None) -> str:
        """验证后落盘，返回实际落地摘要。验证不过就不动本地库。"""
        expected = meta.get("expected_digest") or ""
        key, applied, how = self._resolve_open_key(blob, new_password)
        if expected and applied != expected:
            raise RemoteError("digest_mismatch",
                              f"下发容器落地后摘要 {applied[:12]} 与声明 {expected[:12]} 不一致")

        old_key = self.key
        self.key = key            # 先切钥匙再重开库，否则 open_vault 会拿旧钥匙解新容器
        self._replace_db(blob)
        if key != old_key:
            self.store.rekey(old_key, key)
            if new_password:
                self.password = new_password
        return applied

    def _record(self, sync_id: str, base_sync_id: str, digest: str):
        data = self.store.load_state()
        self.store.save_state(
            last_sync_id=sync_id,
            prev_sync_id=base_sync_id or data.get("prev_sync_id") or "",
            last_peer_digest=digest,
        )
