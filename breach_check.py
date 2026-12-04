#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：桌面端「密码是否已泄露」在线比对（HIBP Pwned Passwords k-匿名 Range API）的纯逻辑层：
      当前密码去重分组、SHA-1 前缀分桶、按桶取件、三态结果归并，以及一次扫描的任务控制。

设计初心：
  1) 本地体检（信息熵、常见弱口令片段、长度/字符类型、复用分组）拦不住「看着很强、
     但已经在别的网站泄露过」的密码；这一层只能拿全库比对。HIBP 的 Range API 只收
     SHA-1 前 5 位（1/1,048,576 的桶），是 1Password / Bitwarden 同口径的业界做法，
     既不需要自建泄露库，也不需要 API Key。
  2) 结果一律只驻留内存：不写库、不写文件、不写日志，连「上次检测时间」都不留。
     任何落盘的时间戳或前缀，都会在磁盘上留下「某时查过哪些密码桶」的侧信道。
  3) 失败必须是一等公民：超时 / 503 / 断网单独计数，绝不折叠成「未泄露」——
     否则这个功能只会制造虚假安全感。
  4) 不阻塞本地 Web UI：扫描跑在后台线程里，前端轮询进度；锁库或切库时用代际号
     让旧线程立刻失效，杜绝「库已锁、后台还在发旧密码」和「换库后旧结果串进新会话」。

数据源与口径：
  - 只查 accounts 表当前密码，不查 password_history：历史密码已经换掉，查它只会把
    请求量放大十几倍，还多暴露一份「密码规模」轮廓。
  - 请求 GET https://api.pwnedpasswords.com/range/{SHA1 前5位大写}，必须带
    Add-Padding: true（响应补到 800~1000 行，填充行 count=0）与固定 User-Agent
    （HIBP 缺 UA 会直接回 403）。响应体每行形如 SUFFIX:COUNT，本地拿后 35 位比对。
  - 前缀只出现在内存变量里，绝不进异常消息、日志、响应体。

上下游调用关系：
  - app.py：/api/breach_check/start|status|cancel 三个路由；锁库/切库/退出时调
    `BreachScanSession.cancel_and_clear()`。
  - tests/test_breach_check.py：注入假的 query_fn，不联网即可验证分桶、去重、三态与取消。
"""
import hashlib
import random
import secrets
import threading
import time
import urllib.error
import urllib.request

from version import APP_VERSION

# HIBP Pwned Passwords 前缀桶接口（免费、无 API Key、无限速，但对缺 UA 的请求回 403）
HIBP_RANGE_URL = "https://api.pwnedpasswords.com/range/"
# 官方要求的 User-Agent 形态：应用名 + 版本，不含任何个人信息
HIBP_USER_AGENT = f"PWLink/{APP_VERSION}"
# 单桶请求超时。宁可判失败让用户重试，也不许拖住整轮扫描。
DEFAULT_TIMEOUT = 5.0
# 并发与批次抖动：并发上限压住 Cloudflare 挑战概率，抖动打散流量特征。
DEFAULT_CONCURRENCY = 3
DEFAULT_JITTER = (0.08, 0.22)
# 单次响应读取上限（带 padding 后约 800~1000 行、几十 KB；512KB 是防恶意响应的硬顶）
_MAX_BODY_BYTES = 512 * 1024

# 三态：命中 / 未命中 / 未完成。三者必须分开计数，前端也要分开显示。
STATUS_IDLE = "idle"
STATUS_RUNNING = "running"
STATUS_DONE = "done"
STATUS_CANCELLED = "cancelled"


def split_sha1(password: str) -> tuple[str, str]:
    """把密码算成 HIBP 要的形态：5 位大写十六进制前缀 + 35 位后缀。"""
    digest = hashlib.sha1(password.encode("utf-8")).hexdigest().upper()
    return digest[:5], digest[5:]


def group_passwords(password_pairs) -> dict:
    """把 (账号 id, 明文密码) 序列聚合成 {明文: [账号 id, ...]}。

    同一个密码被多个账号复用时只会查一次，命中后天然就是「连坐清单」。
    """
    groups: dict[str, list[int]] = {}
    for account_id, plain in password_pairs:
        if not plain:
            continue
        groups.setdefault(plain, []).append(account_id)
    for ids in groups.values():
        ids.sort()
    return groups


def build_buckets(groups: dict) -> dict:
    """把 {明文: [id]} 分成 {5 位前缀: [(35 位后缀, [id]), ...]}。

    不同密码撞到同一前缀（极少数）时并进同一个桶，一次请求就能覆盖。
    """
    buckets: dict[str, list[tuple[str, list[int]]]] = {}
    for plain, ids in groups.items():
        prefix, suffix = split_sha1(plain)
        buckets.setdefault(prefix, []).append((suffix, list(ids)))
    return buckets


def parse_range_body(text: str) -> dict:
    """解析 HIBP 的 SUFFIX:COUNT 文本。

    带 Add-Padding 时响应里会混入 count=0 的随机填充行，必须丢掉；坏行直接跳过，
    不让一条脏数据毁掉整桶结果。
    """
    out: dict[str, int] = {}
    for line in text.splitlines():
        suffix, _, count_text = line.strip().partition(":")
        if not suffix or not count_text:
            continue
        try:
            count = int(count_text.strip())
        except ValueError:
            continue
        if count > 0:
            out[suffix.strip().upper()] = count
    return out


def query_hibp_prefix(prefix: str, timeout: float = DEFAULT_TIMEOUT):
    """查一个前缀桶，返回 {后缀: 泄露次数}；任何异常返回 None。

    刻意不抛异常、不打印、不把 URL 拼进错误消息：`urllib` 的 HTTPError 与未捕获
    traceback 都会带完整请求 URL（含前缀），一旦落到崩溃日志或终端就等于泄密。
    """
    if not prefix:
        return None
    request = urllib.request.Request(
        f"{HIBP_RANGE_URL}{prefix}",
        headers={
            "User-Agent": HIBP_USER_AGENT,
            "Add-Padding": "true",
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            # 多读一个字节：读满了说明响应被截断，宁可判失败，也不能把丢掉的后缀
            # 当成「未命中」——那会把真正的泄露报成安全。
            raw = response.read(_MAX_BODY_BYTES + 1)
    except Exception:
        # 超时 / 403 / 503 / TLS / DNS 一律算「这一次没查成」，由调用方计入失败。
        return None
    if len(raw) > _MAX_BODY_BYTES:
        return None
    try:
        parsed = parse_range_body(raw.decode("utf-8", errors="replace"))
    except Exception:
        return None
    if not parsed:
        # 开着 Add-Padding 时每个桶应有 800~1000 行，空体只能是异常；当失败处理。
        return None
    return parsed


def _idle_state() -> dict:
    return {
        "scan_id": "",
        "status": STATUS_IDLE,
        "total": 0,
        "checked": 0,
        "hit_count": 0,
        "clean_count": 0,
        "failed_count": 0,
        "hits": [],
        "failed_ids": [],
        "started_at": 0.0,
        "finished_at": 0.0,
    }


class BreachScanSession:
    """一次泄露扫描的内存态控制器（进程内单例，锁库即清空）。

    对外只暴露三种操作：start / snapshot / cancel；锁库与退出走 cancel_and_clear。
    所有结果里都不含明文密码、完整哈希或 5 位前缀——只留账号 id 与命中次数。
    """

    def __init__(self, query_fn=None, concurrency: int = DEFAULT_CONCURRENCY,
                 jitter=DEFAULT_JITTER, timeout: float = DEFAULT_TIMEOUT):
        self._query = query_fn or query_hibp_prefix
        self._concurrency = max(1, int(concurrency))
        self._jitter = jitter
        self._timeout = timeout
        self._lock = threading.Lock()
        # 每一轮扫描用全新的 Event：旧线程永远拿不到新事件，不会被新一轮的 clear() 复活
        self._cancel = threading.Event()
        self._thread: threading.Thread | None = None
        # 代际号：锁库/清空时 +1，后台线程每次写结果前核对，不一致就立刻停手
        self._generation = 0
        self._state = _idle_state()

    # ---------- 对外只读 ----------

    def snapshot(self) -> dict:
        """返回当前状态副本；hits/failed_ids 深拷贝，调用方改不到内部状态。"""
        with self._lock:
            state = dict(self._state)
            state["hits"] = [
                {"count": int(hit["count"]), "account_ids": list(hit["account_ids"])}
                for hit in self._state["hits"]
            ]
            state["failed_ids"] = list(self._state["failed_ids"])
            return state

    # ---------- 生命周期 ----------

    def start(self, password_groups: dict) -> dict:
        """启动一次扫描。已有任务在跑时直接拒绝，不排队（排队只会让状态更难解释）。"""
        with self._lock:
            if self._state["status"] == STATUS_RUNNING:
                return {"error": "running", "scan_id": self._state["scan_id"]}
            buckets = build_buckets(password_groups)
            total = sum(len(ids) for ids in password_groups.values())
            if total == 0:
                return {"error": "empty"}
            # 换上新事件之前先把旧的 set 掉：上一轮若还没退出，让它尽快看到取消，
            # 不靠「代际号对不上」这一道兜底。
            self._cancel.set()
            self._generation += 1
            generation = self._generation
            cancel_event = threading.Event()
            self._cancel = cancel_event
            self._state = {
                **_idle_state(),
                "scan_id": secrets.token_hex(8),
                "status": STATUS_RUNNING,
                "total": total,
                "started_at": time.time(),
            }
            scan_id = self._state["scan_id"]
        worker = threading.Thread(
            target=self._run,
            args=(buckets, generation, cancel_event),
            name="breach-scan",
            daemon=True,
        )
        self._thread = worker
        worker.start()
        return {"scan_id": scan_id, "total": total, "buckets": len(buckets)}

    def cancel(self) -> dict:
        """停止扫描，但保留已经查完的结果供查看。"""
        with self._lock:
            self._cancel.set()
            if self._state["status"] == STATUS_RUNNING:
                self._state["status"] = STATUS_CANCELLED
                self._state["finished_at"] = time.time()
            return self.snapshot_locked()

    def cancel_and_clear(self) -> None:
        """锁库 / 切库 / 退出时调用：停线程、作废代际、清空全部结果与队列引用。"""
        with self._lock:
            self._cancel.set()
            self._generation += 1
            self._state = _idle_state()

    def snapshot_locked(self) -> dict:
        """已持锁时用的轻量快照（只给 cancel 内部用）。"""
        state = dict(self._state)
        state["hits"] = [
            {"count": int(hit["count"]), "account_ids": list(hit["account_ids"])}
            for hit in self._state["hits"]
        ]
        state["failed_ids"] = list(self._state["failed_ids"])
        return state

    # ---------- 后台线程 ----------

    def _alive(self, generation: int, cancel_event: threading.Event) -> bool:
        return generation == self._generation and not cancel_event.is_set()

    def _run(self, buckets: dict, generation: int, cancel_event: threading.Event) -> None:
        items = list(buckets.items())
        cursor = 0
        in_flight: list[tuple[threading.Thread, dict]] = []

        def worker(prefix: str, entries, out: dict):
            if not self._alive(generation, cancel_event):
                out["skipped"] = True
                return
            out["data"] = self._query(prefix, self._timeout)

        try:
            while cursor < len(items) or in_flight:
                while cursor < len(items) and len(in_flight) < self._concurrency:
                    if not self._alive(generation, cancel_event):
                        raise _Cancelled()
                    prefix, entries = items[cursor]
                    cursor += 1
                    slot: dict = {"prefix": prefix, "entries": entries}
                    thread = threading.Thread(
                        target=worker, args=(prefix, entries, slot), daemon=True
                    )
                    thread.start()
                    in_flight.append((thread, slot))

                if not in_flight:
                    break
                thread, slot = in_flight.pop(0)
                thread.join()
                if not self._alive(generation, cancel_event):
                    raise _Cancelled()
                self._absorb(slot, generation)

                low, high = self._jitter
                if high > 0:
                    time.sleep(random.uniform(low, high))
        except _Cancelled:
            pass
        finally:
            with self._lock:
                if generation == self._generation:
                    if self._state["status"] == STATUS_RUNNING:
                        self._state["status"] = (
                            STATUS_CANCELLED if cancel_event.is_set() else STATUS_DONE
                        )
                    self._state["finished_at"] = time.time()

    def _absorb(self, slot: dict, generation: int) -> None:
        """把一次前缀查询的结果并进状态。data 为 None 表示这一桶没查成。"""
        entries = slot.get("entries") or []
        data = slot.get("data")
        with self._lock:
            if generation != self._generation:
                return
            for suffix, ids in entries:
                count = 0 if data is None else int(data.get(suffix, 0) or 0)
                if data is None:
                    self._state["failed_count"] += len(ids)
                    self._state["failed_ids"].extend(ids)
                elif count > 0:
                    self._state["hit_count"] += len(ids)
                    self._state["hits"].append({"count": count, "account_ids": list(ids)})
                else:
                    self._state["clean_count"] += len(ids)
                self._state["checked"] += len(ids)
            self._state["failed_ids"].sort()


class _Cancelled(Exception):
    """内部信号：代际失效或用户取消，立刻退出工作循环。"""
