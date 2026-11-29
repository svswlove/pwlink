#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：M5-C 真机验收里抓出的三类缺陷的回归测试——连接卫生、网卡排序、地址记忆。
设计初心：这三条都是「只有真机/多网卡环境才发作」的问题，靠人工验收挡不住回退，
          必须钉成自动化用例：空闲连接占位导致 409 busy、虚拟网卡抢到二维码与 mDNS 首位。
数据源与口径：真起 HTTPS 服务、真握手、真落盘；网卡排序用假 psutil 构造 tun + WLAN 两种网卡。
上下游调用关系：被 pytest 收集；复用 test_sync_m4 的电脑/手机模拟基座。
"""
import socket
import sys
import time
import types
import unittest
from unittest import mock

import sync_mdns
import sync_server
from test_sync_m4 import PairedBase


# ===========================================================================
# 一、连接卫生：空闲连接必须被回收，顺序多请求不得误触发 409 busy
# ===========================================================================


class TestConnectionHygiene(PairedBase):
    """单会话设计下，一条挂死的 keep-alive 会永久占住唯一会话位——真机上表现为「服务器忙」。"""

    def test_idle_connection_is_reclaimed(self):
        # 超时是在 accept 时设到 socket 上的，所以要在整个用例期间生效（不能只包住 connect）
        old = sync_server.SOCKET_IDLE_TIMEOUT
        sync_server.SOCKET_IDLE_TIMEOUT = 0.5
        self.addCleanup(setattr, sync_server, "SOCKET_IDLE_TIMEOUT", old)

        # 一个字节都不发，模拟手机被系统杀掉后留下的半死连接
        idle = self.phone._open("127.0.0.1", self.port, client_cert=True)
        try:
            deadline = time.time() + 5
            while time.time() < deadline and not self.server._gate.locked():
                time.sleep(0.05)
            self.assertTrue(self.server._gate.locked(), "空闲连接没有占到会话位")
            while time.time() < deadline and self.server._gate.locked():
                time.sleep(0.05)
            self.assertFalse(self.server._gate.locked(), "空闲连接没有被回收，会话位仍被占着")
        finally:
            try:
                idle.close()
            except Exception:
                pass

        # 回收之后，正常同步必须能拿到会话位，而不是 409 busy
        r = self.phone.sync("127.0.0.1", self.port)
        self.assertIn(r["route"], ("in_sync", "done"), r)

    def test_sequential_requests_on_fresh_connections(self):
        # 安卓端每次请求都带 Connection: close，等价于「一请求一连接」。
        # 这里连做四次：只要有一次被当成并发连接（busy），就说明会话位没在请求结束时归还。
        from sync_client_sim import RemoteError

        for idx in range(4):
            conn = self.phone._open("127.0.0.1", self.port, client_cert=True)
            try:
                try:
                    self.phone._post(conn, "/sync/hello", {})
                except RemoteError as exc:
                    self.assertNotEqual(exc.code, "busy",
                                        f"第 {idx + 1} 次请求被当成并发连接：{exc.code}")
            finally:
                conn.close()

    def test_sync_twice_in_a_row(self):
        # 连续两次完整同步：第二次不得因为第一次的收尾没做完而报 busy
        first = self.phone.sync("127.0.0.1", self.port)
        second = self.phone.sync("127.0.0.1", self.port)
        self.assertIn(first["route"], ("in_sync", "done"), first)
        self.assertIn(second["route"], ("in_sync", "done"), second)


# ===========================================================================
# 二、网卡排序：物理网卡必须排在虚拟网卡（tun / VPN）前面
# ===========================================================================


class _FakeAddr:
    def __init__(self, family, address):
        self.family = family
        self.address = address


class _FakeStats:
    def __init__(self, up=True):
        self.isup = up


def _fake_psutil(interfaces):
    """interfaces: {网卡名: [ip, ...]}；构造出 psutil 的最小接口。"""
    addrs = {name: [_FakeAddr(socket.AF_INET, ip) for ip in ips] for name, ips in interfaces.items()}
    stats = {name: _FakeStats(True) for name in interfaces}
    return types.SimpleNamespace(
        AF_INET=socket.AF_INET,
        net_if_addrs=lambda: addrs,
        net_if_stats=lambda: stats,
    )


class TestLocalAddressOrdering(unittest.TestCase):
    """装了 VPN（tun）的机器上，二维码与 mDNS 都必须先报物理网卡地址。"""

    INTERFACES = {
        "singbox_tun": ["172.18.0.1"],
        "WLAN 2": ["192.168.3.38"],
    }

    def _with_psutil(self, interfaces=None):
        stub = _fake_psutil(interfaces or self.INTERFACES)
        return mock.patch.dict(sys.modules, {"psutil": stub})

    def test_physical_interface_first(self):
        with self._with_psutil():
            ips = sync_mdns._local_ipv4()
        self.assertEqual(ips, ["192.168.3.38", "172.18.0.1"], ips)

    def test_mdns_answers_put_physical_first(self):
        with self._with_psutil():
            adv = sync_mdns.MdnsAdvertiser(47821, "testhost")
        a_records = []
        for rec in adv._answers():
            _, off = sync_mdns._decode_name(rec, 0)
            rtype = int.from_bytes(rec[off:off + 2], "big")
            rdlen = int.from_bytes(rec[off + 8:off + 10], "big")
            if rtype == sync_mdns.TYPE_A:
                a_records.append(".".join(str(b) for b in rec[off + 10:off + 10 + rdlen]))
        self.assertEqual(a_records[:2], ["192.168.3.38", "172.18.0.1"], a_records)

    def test_qr_address_list_puts_physical_first(self):
        # 安卓端取 qr.ips 的第一条去连（firstOrNull），顺序即正确性
        with self._with_psutil():
            ips = sync_server.local_ipv4_addresses()
        self.assertEqual(ips[0], "192.168.3.38", ips)
        self.assertIn("172.18.0.1", ips)

    def test_link_local_and_loopback_dropped(self):
        with self._with_psutil({
            "WLAN 2": ["192.168.3.38", "169.254.10.64"],
            "Loopback": ["127.0.0.1"],
            "singbox_tun": ["172.18.0.1"],
        }):
            ips = sync_server.local_ipv4_addresses()
        self.assertNotIn("169.254.10.64", ips)
        self.assertNotIn("127.0.0.1", ips)
        self.assertEqual(ips[0], "192.168.3.38")


if __name__ == "__main__":
    unittest.main()
