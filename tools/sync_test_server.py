#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：把桌面同步服务包成一个「可被测试进程驱动」的小命令行程序，供安卓 Kotlin 集成测试拉起。
设计初心：跨语言联调最难的是「谁来点什么」。真人在浏览器上点按钮没法进自动化，所以这里把
          四个面板的动作（确认配对、世代裁决、冲突裁决）做成 stdin 命令：Kotlin 测试写一行，
          服务端执行，回一行。这样测的就是真服务端、真 TLS、真落盘，只把鼠标换成了管道。
数据源与口径：库文件、状态目录都由参数给，测试用临时目录；不碰任何生产数据。
上下游调用关系：被 android 的 SyncIntegrationTest 用 ProcessBuilder 拉起。
用法：
    python tools/sync_test_server.py --db <path> --password <pw> --state-dir <dir> [--accounts N]
    启动后打印 `READY <db> <state_dir>`，之后逐行读命令、逐行回答。
命令：
    START PAIRING | START SYNC | STOP
    APPROVE | REJECT
    DECIDE generation <pc|phone> [password]
    DECIDE cross_vault <pc|phone|merge>
    RESOLVE {"0":"local","1":"remote"}
    STATE            -> 一行 JSON（console_state 的裁剪版）
    ACCOUNTS         -> 电脑端账号数
    CHANGE PASSWORD <new>   -> 电脑端改主密码（模拟另一台机器先改密）
"""
import argparse
import base64
import json
import os
import sys
import traceback

_REPO_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _REPO_DIR not in sys.path:
    sys.path.insert(0, _REPO_DIR)

import security  # noqa: E402
from sync_server import MODE_PAIRING, MODE_SYNC, SyncServer  # noqa: E402
from sync_state import SyncStateStore  # noqa: E402
from vault_db import VaultRepository  # noqa: E402

# 管道两端都是 UTF-8：CI 的 Windows runner 控制台默认 cp1252，不显式设会把中文输出写崩
for _stream in (sys.stdout, sys.stdin, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass


def _out(*parts):
    print(" ".join(str(p) for p in parts), flush=True)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--password", required=True)
    ap.add_argument("--state-dir", required=True)
    ap.add_argument("--accounts", type=int, default=0)
    ap.add_argument("--kdf-n", type=int, default=security.SCRYPT_N)
    args = ap.parse_args(argv)

    os.makedirs(os.path.dirname(os.path.abspath(args.db)), exist_ok=True)
    repo = VaultRepository(args.db, state_dir=os.path.join(args.state_dir, "local"))
    salt = base64.b64encode(os.urandom(16)).decode("ascii")
    key = security.derive(args.password, salt, n=args.kdf_n)
    repo.open_vault(key)
    with repo.connect() as con:
        repo.set_meta(con, "salt", salt)
        repo.set_meta(con, "kdf_n", str(args.kdf_n))
        repo.set_meta(con, "check", security.encrypt(key, "vault-ok"))

    for i in range(args.accounts):
        repo.save_account(key, {"platform": f"平台{i}", "username": f"user{i}",
                                "password": f"pw-{i}"})

    store = SyncStateStore(args.state_dir)
    server = SyncServer(store, repo, args.db, bind="127.0.0.1", idle_timeout=1800)
    started = server.start(MODE_PAIRING)
    _out("READY", started["port"], args.db, args.state_dir)

    for raw in sys.stdin:
        line = raw.strip()
        if not line:
            continue
        try:
            parts = line.split(" ", 1)
            cmd = parts[0].upper()
            rest = parts[1] if len(parts) > 1 else ""

            if cmd == "STOP":
                server.stop()
                _out("OK stopped")
                break
            if cmd == "START":
                mode = MODE_SYNC if rest.strip().upper() == "SYNC" else MODE_PAIRING
                server.stop()
                started = server.start(mode)
                _out("OK started", started["port"], mode)
                continue
            if cmd == "APPROVE":
                _out("OK" if server.approve_pairing() else "ERR no_pending_pair")
                continue
            if cmd == "REJECT":
                server.reject_pairing()
                _out("OK")
                continue
            if cmd == "DECIDE":
                bits = rest.split(" ", 2)
                kind = bits[0]
                choice = bits[1] if len(bits) > 1 else ""
                password = bits[2] if len(bits) > 2 else ""
                payload = server.submit_decision(kind, choice, password)
                _out("OK", json.dumps({"require_peer_rekey": payload.get("require_peer_rekey"),
                                       "generation": payload.get("generation")},
                                      ensure_ascii=False))
                continue
            if cmd == "RESOLVE":
                choices = json.loads(rest)
                _out("OK" if server.submit_resolutions(choices) else "ERR no_conflicts")
                continue
            if cmd == "STATE":
                st = server.console_state()
                slim = {k: st.get(k) for k in
                        ("running", "mode", "port", "stage", "stage_detail", "paired",
                         "conflicts", "decision", "ui_choices", "vault_id", "key_epoch",
                         "accounts", "staged")}
                _out("OK", json.dumps(slim, ensure_ascii=False))
                continue
            if cmd == "ACCOUNTS":
                st = server.console_state()
                _out("OK", st.get("accounts", 0))
                continue
            if cmd == "LOCK":
                server.stop()
                repo.close_vault()
                _out("OK locked")
                continue
            if cmd == "TOMBSTONES":
                # 电脑端墓碑表：给集成测试验证「保留修改版后墓碑已撤销」用
                with repo.connect() as con:
                    rows = con.execute(
                        "SELECT entity_type, entity_uid FROM tombstones").fetchall()
                _out("OK", json.dumps([{"type": r[0], "uid": r[1]} for r in rows],
                                      ensure_ascii=False))
                continue
            if cmd == "SHOW":
                # SHOW <username> -> 该账号的明文密码（仅测试用，库在临时目录）
                username = rest.strip()
                with repo.connect() as con:
                    row = con.execute(
                        "SELECT id FROM accounts WHERE username=?", (username,)).fetchone()
                if not row:
                    _out("ERR no_such_account")
                    continue
                pw = repo.reveal_password(server._master_key(), int(row["id"]))
                _out("OK", json.dumps({"id": int(row["id"]), "password": pw},
                                      ensure_ascii=False))
                continue
            if cmd == "DELETE":
                # DELETE <username>：模拟电脑端的人在本机删掉一个账号
                username = rest.strip()
                with repo.connect() as con:
                    row = con.execute(
                        "SELECT id FROM accounts WHERE username=?", (username,)).fetchone()
                if not row:
                    _out("ERR no_such_account")
                    continue
                repo.delete_account(int(row["id"]))
                _out("OK")
                continue
            if cmd == "SETPASS":
                # SETPASS <username> <new password>：模拟电脑端改了一个账号的密码
                bits = rest.split(" ", 1)
                username, new_pw = bits[0], (bits[1] if len(bits) > 1 else "")
                with repo.connect() as con:
                    row = con.execute("SELECT * FROM accounts WHERE username=?",
                                      (username,)).fetchone()
                if not row:
                    _out("ERR no_such_account")
                    continue
                repo.save_account(server._master_key(), {
                    "id": row["id"], "platform": row["platform"],
                    "username": row["username"], "url": row["url"] or "",
                    "category": row["category"] or "", "note": row["note"] or "",
                    "password": new_pw,
                })
                _out("OK")
                continue
            if cmd == "QR":
                # 把手机扫码需要的东西直接给测试，不用真去扫屏幕
                qr = server.qr_payload()
                _out("OK", json.dumps({
                    "port": qr.get("port"),
                    "pc_cert_sha256": qr.get("pc_cert_sha256"),
                    "pair_token": qr.get("pair_token", ""),
                    "ips": qr.get("ips", []),
                }, ensure_ascii=False))
                continue
            if cmd == "CHANGE":
                # CHANGE PASSWORD <new>
                new_pw = rest.split(" ", 1)[1] if " " in rest else rest
                old_key = server._master_key()
                new_salt = base64.b64encode(os.urandom(16)).decode("ascii")
                new_key = security.derive(new_pw, new_salt, n=args.kdf_n)
                repo.reencrypt_all(old_key, new_key, {
                    "salt": new_salt, "kdf_n": str(args.kdf_n),
                    "check": security.encrypt(new_key, "vault-ok")}, delete_fwrap=True)
                store.rekey(old_key, new_key)
                _out("OK")
                continue
            _out("ERR unknown_command", cmd)
        except Exception as exc:      # noqa: BLE001
            _out("ERR", repr(exc))
            traceback.print_exc(file=sys.stderr)
            sys.stderr.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
