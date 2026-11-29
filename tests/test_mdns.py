# -*- coding: utf-8 -*-
"""mDNS 广播的纯逻辑测试：报文字段、名字编解码、问答匹配。

不发真多播包——多播在 CI/临时目录里的行为与网络环境强相关，真机上的发现能力由
M5-C 的真机验收负责；这里只钉住「报文编得对、该答的才答」。
"""
import struct

import sync_mdns as m


def test_name_roundtrip():
    name = "_pwgraph-sync._tcp.local"
    raw = m._encode_name(name)
    back, end = m._decode_name(raw, 0)
    assert back == name
    assert end == len(raw)


def test_response_header_and_answer_count():
    adv = m.MdnsAdvertiser(47821, host_label = "testhost") if False else m.MdnsAdvertiser(47821, "testhost")
    answers = adv._answers()
    pkt = adv._response(answers)
    qd, an = struct.unpack("!HH", pkt[4:8])
    assert qd == 0
    assert an == len(answers)
    # 第一问就是 SRV，端口必须是我们传进去的那个
    assert any(struct.pack("!H", 47821) in a for a in answers)


def test_answers_include_ptr_srv_txt():
    adv = m.MdnsAdvertiser(47821, "testhost")
    types = []
    for rec in adv._answers():
        _, off = m._decode_name(rec, 0)
        types.append(struct.unpack("!H", rec[off:off + 2])[0])
    assert m.TYPE_PTR in types
    assert m.TYPE_SRV in types
    assert m.TYPE_TXT in types


def test_query_matching():
    adv = m.MdnsAdvertiser(47821, "testhost")
    assert adv._matches(m.SERVICE_TYPE, m.TYPE_PTR)
    assert adv._matches(adv.service_name, m.TYPE_SRV)
    assert not adv._matches("_other._tcp.local", m.TYPE_PTR)
    assert not adv._matches(adv.service_name, m.TYPE_PTR)


def test_handle_query_answers_only_when_matched(monkeypatch):
    adv = m.MdnsAdvertiser(47821, "testhost")
    sent = []

    class FakeSock:
        def sendto(self, data, addr):
            sent.append(data)

    def query(name, qtype):
        body = m._encode_name(name) + struct.pack("!HH", qtype, 1)
        return struct.pack("!HHHHHH", 0, 0, 1, 0, 0, 0) + body

    adv._handle_query(query("_other._tcp.local", m.TYPE_PTR), ("1.2.3.4", 5353), FakeSock())
    assert sent == []
    adv._handle_query(query(m.SERVICE_TYPE, m.TYPE_PTR), ("1.2.3.4", 5353), FakeSock())
    assert len(sent) == 1
    qd, an = struct.unpack("!HH", sent[0][4:8])
    assert qd == 0 and an > 0
