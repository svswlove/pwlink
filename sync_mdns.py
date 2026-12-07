#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：在局域网里把「正在等同步的电脑」广播出去（mDNS/DNS-SD，服务类型 _pwgraph-sync._tcp）。
设计初心：手机同步有 5 级连接降级，第 2 级是系统 NsdManager 发现。要让它真的能发现，
          电脑端必须主动广播；而环境里没有 zeroconf 包，也不该为一个可选通道加运行时依赖，
          所以这里用标准库自写一个够用的 mDNS 应答器（只做 PTR/SRV/TXT/A 四类记录）。
数据源与口径：服务类型与安卓 platform/MdnsDiscovery.SERVICE_TYPE 必须一致。
上下游调用关系：被 sync_server.SyncServer.start()/stop() 拉起与停止；不参与同步协议本身，
              广播失败绝不影响同步（找不到就降级到扫码/手输/USB）。
"""
from __future__ import annotations

import ipaddress
import socket
import struct
import threading
import time

SERVICE_TYPE = "_pwgraph-sync._tcp.local"
MDNS_ADDR = "224.0.0.251"
MDNS_PORT = 5353

TYPE_A = 1
TYPE_PTR = 12
TYPE_TXT = 16
TYPE_SRV = 33
TYPE_ANY = 255
CLASS_IN = 1
CACHE_FLUSH = 0x8000


def _encode_name(name: str) -> bytes:
    out = b""
    for label in name.strip(".").split("."):
        if not label:
            continue
        raw = label.encode("utf-8")
        if len(raw) > 63:
            raw = raw[:63]
        out += bytes([len(raw)]) + raw
    return out + b"\x00"


def _decode_name(data: bytes, offset: int) -> tuple[str, int]:
    labels = []
    jumped = False
    end = offset
    visited: set[int] = set()
    while len(visited) < 64:
        if offset >= len(data):
            break
        length = data[offset]
        if length == 0:
            offset += 1
            if not jumped:
                end = offset
            break
        if length & 0xC0 == 0xC0:          # 压缩指针
            if offset + 2 > len(data):
                break
            pointer = struct.unpack("!H", data[offset:offset + 2])[0] & 0x3FFF
            if pointer in visited or pointer >= len(data):
                break
            visited.add(pointer)
            if not jumped:
                end = offset + 2
            jumped = True
            offset = pointer
            continue
        if length & 0xC0 != 0:              # 保留标签位（EDNS/非法长度）
            break
        labels.append(data[offset + 1:offset + 1 + length].decode("utf-8", "ignore"))
        offset += 1 + length
        if not jumped:
            end = offset
    return ".".join(labels), end


def _record(name: str, rtype: int, rdata: bytes, ttl: int = 120,
            flush: bool = False) -> bytes:
    cls = CLASS_IN | (CACHE_FLUSH if flush else 0)
    return (_encode_name(name) + struct.pack("!HHIH", rtype, cls, ttl, len(rdata)) + rdata)


def _local_ipv4() -> list[str]:
    """返回本机可广播的 IPv4，物理网卡地址排在前面。

    顺序很重要：安卓 NsdManager 解析 SRV 后往往只取第一条 A 记录去连。装了 VPN /
    虚拟网卡时，默认路由常指向 tun（如 singbox_tun 172.18.0.1），那个地址手机根本连不上，
    所以虚拟网卡的地址一律排到后面，并且不参与首条。
    """
    virtual_hints = (
        "tun", "tap", "vpn", "wireguard", "tailscale", "zerotier", "docker", "veth",
        "hyper-v", "vmware", "virtualbox", "wsl", "loopback", "bluetooth", "蓝牙",
    )
    physical: list[str] = []
    virtual: list[str] = []
    try:
        import psutil   # 可选依赖：拿不到网卡名就退回老逻辑
    except Exception:
        psutil = None
    if psutil is not None:
        try:
            stats = psutil.net_if_stats()
            for name, addrs in psutil.net_if_addrs().items():
                st = stats.get(name)
                if st is not None and not st.isup:
                    continue
                low = name.lower()
                is_virtual = any(h in low for h in virtual_hints)
                for a in addrs:
                    if getattr(a, "family", None) != socket.AF_INET:
                        continue
                    ip = str(a.address or "")
                    if not ip or ip.startswith("127.") or ip.startswith("169.254."):
                        continue
                    if not _is_private(ip):
                        continue
                    bucket = virtual if is_virtual else physical
                    if ip not in physical and ip not in virtual:
                        bucket.append(ip)
        except Exception:
            physical, virtual = [], []
    if physical or virtual:
        return physical + virtual

    out: list[str] = []
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("8.8.8.8", 80))     # 不发包，只为让系统选出出口网卡
        out.append(probe.getsockname()[0])
    except Exception:
        pass
    finally:
        probe.close()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in out and not ip.startswith("127."):
                out.append(ip)
    except Exception:
        pass
    return [ip for ip in out if _is_private(ip)]


def _is_private(ip: str) -> bool:
    try:
        return ipaddress.ip_address(ip).is_private
    except Exception:
        return False


class MdnsAdvertiser:
    """一个最小的 mDNS 应答器：只要有人问 _pwgraph-sync._tcp，就报出自己的地址与端口。"""

    def __init__(self, port: int, host_label: str | None = None):
        self.port = int(port)
        base = (host_label or socket.gethostname() or "pwlink").split(".")[0]
        safe = "".join(ch for ch in base if ch.isalnum() or ch in "-_") or "pwlink"
        self.instance = f"PWLink {safe}"
        self.host = f"{safe}.local"
        self.service_name = f"{self.instance}.{SERVICE_TYPE}"
        self.ips = _local_ipv4()
        self._stop = threading.Event()
        self._sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._announce_thread: threading.Thread | None = None

    # ---------- 报文 ----------
    def _answers(self) -> list[bytes]:
        recs = [
            _record(SERVICE_TYPE, TYPE_PTR, _encode_name(self.service_name)),
            _record(self.service_name, TYPE_SRV,
                    struct.pack("!HHH", 0, 0, self.port) + _encode_name(self.host),
                    flush=True),
            _record(self.service_name, TYPE_TXT, b"\x04v=1.0", flush=True),
        ]
        for ip in self.ips:
            recs.append(_record(self.host, TYPE_A, socket.inet_aton(ip), flush=True))
        return recs

    def _response(self, answers: list[bytes]) -> bytes:
        header = struct.pack("!HHHHHH", 0, 0x8400, 0, len(answers), 0, 0)
        return header + b"".join(answers)

    def _matches(self, qname: str, qtype: int) -> bool:
        name = qname.lower().rstrip(".")
        if qtype == TYPE_ANY:
            return name in (SERVICE_TYPE.lower(), self.service_name.lower(),
                            self.host.lower())
        if qtype == TYPE_PTR:
            return name == SERVICE_TYPE.lower()
        if qtype == TYPE_SRV:
            return name == self.service_name.lower()
        if qtype == TYPE_TXT:
            return name == self.service_name.lower()
        if qtype == TYPE_A:
            return name == self.host.lower()
        return False

    # ---------- 生命周期 ----------
    def start(self) -> bool:
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
            except (AttributeError, OSError):
                pass
            sock.bind(("", MDNS_PORT))
            group = socket.inet_aton(MDNS_ADDR)
            # 每个本机地址都加入一次组播：多网卡（含 VPN / 虚拟网卡）时，只在默认网卡加入
            # 会漏收局域网那一路的查询，而应答又会从默认网卡出去，对方永远收不到。
            joined = 0
            for ip in (self.ips or []):
                try:
                    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                                    group + socket.inet_aton(ip))
                    joined += 1
                except OSError:
                    continue
            if not joined:
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                                group + struct.pack("!I", 0))
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
            sock.settimeout(0.5)
            self._sock = sock
        except Exception:
            self._sock = None
            return False
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()
        self._announce_thread = threading.Thread(target=self._announce, daemon=True)
        self._announce_thread.start()
        return True

    def stop(self):
        self._stop.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except Exception:
                pass
            self._sock = None
        for t in (self._thread, self._announce_thread):
            if t is not None:
                t.join(timeout=2)
        self._thread = None
        self._announce_thread = None

    # ---------- 内部 ----------
    def _send_all(self, sock, payload: bytes):
        """按每个本机地址各发一次组播。

        只发一次的话，内核按路由表挑默认网卡（装了 VPN / 虚拟机常是虚拟网卡），
        局域网那头的手机就永远收不到应答。多发的几份由 mDNS 对端去重，不影响正确性。
        """
        targets = [ip for ip in (self.ips or []) if ip]
        sent_any = False
        for ip in targets:
            try:
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF,
                                socket.inet_aton(ip))
            except Exception:
                continue
            try:
                sock.sendto(payload, (MDNS_ADDR, MDNS_PORT))
                sent_any = True
            except Exception:
                continue
        if not sent_any:
            try:
                sock.sendto(payload, (MDNS_ADDR, MDNS_PORT))
            except Exception:
                pass

    def _announce(self):
        # 开机主动喊两次：有些系统不会立刻来问
        for _ in range(2):
            if self._stop.is_set():
                return
            try:
                if self._sock is not None:
                    self._send_all(self._sock, self._response(self._answers()))
            except Exception:
                pass
            if self._stop.wait(1.0):
                return

    def _loop(self):
        while not self._stop.is_set():
            sock = self._sock
            if sock is None:
                return
            try:
                data, addr = sock.recvfrom(9000)
            except socket.timeout:
                continue
            except OSError:
                return
            if len(data) < 12:
                continue
            try:
                self._handle_query(data, addr, sock)
            except Exception:
                continue

    def _handle_query(self, data: bytes, addr, sock: socket.socket):
        flags, qdcount = struct.unpack("!HH", data[2:6])
        if (flags & 0x8000) or qdcount <= 0:
            return
        offset = 12
        hit = False
        for _ in range(qdcount):
            qname, offset = _decode_name(data, offset)
            if offset + 4 > len(data):
                break
            qtype, _qclass = struct.unpack("!HH", data[offset:offset + 4])
            offset += 4
            if self._matches(qname, qtype):
                hit = True
        if not hit:
            return
        # 只应答，不转发别人的应答（简化：不看 answer 段）
        self._send_all(sock, self._response(self._answers()))
