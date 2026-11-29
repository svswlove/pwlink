#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：pwgraph 同步通道的 TLS 上下文构造与证书指纹提取（两种模式：配对单向、同步双向）。
设计初心：手机与电脑之间没有可用的域名，靠主机名校验等于自欺欺人。这里的信任模型是
          「证书指纹固定」：两端各自持有对方的完整自签证书，握手时只把它当作唯一信任锚，
          check_hostname 明确关掉。于是「能握手」本身就等于「对方证书是那一张」。
数据源与口径：证书与私钥由 sync_state.py 生成并落盘，本模块只读文件、造上下文；
              不生成密钥、不做持久化。
上下游调用关系：被 sync_server.py（监听）与 sync_client_sim.py（模拟手机）调用；
                依赖 sync_protocol.py 的指纹口径（sha256 of DER）。
"""
from __future__ import annotations

import hashlib
import ssl

from cryptography import x509
from cryptography.hazmat.primitives import serialization


def cert_der_from_pem(pem: str) -> bytes:
    return x509.load_pem_x509_certificate(pem.encode("ascii")).public_bytes(
        serialization.Encoding.DER)


def cert_sha256_from_pem(pem: str) -> str:
    return hashlib.sha256(cert_der_from_pem(pem)).hexdigest()


def make_server_context(cert_file: str, key_file: str,
                        peer_cert_pem: str | None = None) -> ssl.SSLContext:
    """服务端上下文。

    peer_cert_pem 为 None → 配对模式：只出证书，不要客户端证书。
    给了 peer_cert_pem → 同步模式：CERT_REQUIRED，且信任库里**只有**这台手机的证书，
    任何别的客户端在握手层就被顶回去，连 HTTP 都到不了。
    """
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.load_cert_chain(cert_file, key_file)
    ctx.check_hostname = False
    if peer_cert_pem:
        ctx.verify_mode = ssl.CERT_REQUIRED
        ctx.load_verify_locations(cadata=peer_cert_pem)
    else:
        ctx.verify_mode = ssl.CERT_NONE
    return ctx


def make_client_context(ca_cert_pem: str, expected_sha256: str = "",
                        cert_file: str | None = None, key_file: str | None = None) -> ssl.SSLContext:
    """客户端上下文（模拟手机 / 排障脚本用）。

    ca_cert_pem 是对方的完整自签证书——它就是唯一信任锚。
    expected_sha256 非空时还会再比一次指纹：cadata 已经固定了，这层是防「锚换错文件」。
    """
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.check_hostname = False          # 没有域名可校验，信任全靠证书本身
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.load_verify_locations(cadata=ca_cert_pem)
    if cert_file and key_file:
        ctx.load_cert_chain(cert_file, key_file)
    ctx._pwgraph_expected_sha256 = expected_sha256  # noqa: SLF001  仅供调用方自检
    return ctx


def peer_cert_der(sock: ssl.SSLSocket) -> bytes:
    der = sock.getpeercert(binary_form=True)
    if not der:
        raise ssl.SSLError("对端没有出示证书")
    return der


def peer_cert_sha256(sock: ssl.SSLSocket) -> str:
    return hashlib.sha256(peer_cert_der(sock)).hexdigest()


def peer_cert_pem(sock: ssl.SSLSocket) -> str:
    return ssl.DER_cert_to_PEM_cert(peer_cert_der(sock))
