#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
职责：验证明安卓端「JCE + 手写 DER」签出来的 X.509 证书，OpenSSL（Python cryptography / ssl）
      能零报错解析，并且能作为 mTLS 客户端证书完成一次 TLS 1.3 双向握手。
设计初心：手写 DER 最容易翻车的三处——正数 INTEGER 少了前导 0x00、版本号写成 v1、
          有效期编码用错 UTCTime/GeneralizedTime——它们都不会在 Kotlin 侧报错，只会在
          真机连电脑那一刻被 OpenSSL 顶回来。所以这里用桌面这套「真会拒人的实现」来当裁判。
数据源与口径：tests/fixtures/android_self_signed_cert.pem 由安卓单测真实生成并提交，
              生成步骤见同目录 README。私钥是一次性测试夹具，不对应任何真实设备或账号。
上下游调用关系：被 pytest 收集；固定样本失效时按 README 重新生成。
"""
import os
import socket
import ssl
import threading

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

_HERE = os.path.dirname(os.path.abspath(__file__))
CERT_PATH = os.path.join(_HERE, "fixtures", "android_self_signed_cert.pem")
KEY_PATH = os.path.join(_HERE, "fixtures", "android_self_signed_key.pem")


def _load_android_identity():
    with open(CERT_PATH, "rb") as f:
        cert_pem = f.read()
    with open(KEY_PATH, "rb") as f:
        key_pem = f.read()
    return (x509.load_pem_x509_certificate(cert_pem),
            serialization.load_pem_private_key(key_pem, password=None),
            cert_pem,
            key_pem)


def test_certificate_parses_without_error():
    cert, key, _, _ = _load_android_identity()
    assert cert.version == x509.Version.v3, "证书必须是 v3，否则扩展字段会被忽略"
    assert cert.subject == cert.issuer, "自签证书的 issuer 必须等于 subject"
    assert cert.subject.get_attributes_for_oid(NameOID.COMMON_NAME)[0].value == "pwgraph-sync"
    assert isinstance(cert.public_key(), ec.EllipticCurvePublicKey)
    assert cert.public_key().curve.name == "secp256r1"
    assert isinstance(key, ec.EllipticCurvePrivateKey)


def test_certificate_serial_and_integer_encoding():
    """序列号必须是正整数——手写 DER 忘了补前导 0x00 时，OpenSSL 会解出负数。"""
    cert, _, _, _ = _load_android_identity()
    assert cert.serial_number > 0
    assert cert.serial_number.bit_length() <= 64


def test_validity_window_is_sane():
    cert, _, _, _ = _load_android_identity()
    span_days = (cert.not_valid_after_utc - cert.not_valid_before_utc).days
    assert 3000 <= span_days <= 3700, f"有效期应在 10 年左右，实际 {span_days} 天"
    from datetime import datetime, timezone
    now = datetime.now(timezone.utc)
    assert cert.not_valid_before_utc <= now <= cert.not_valid_after_utc


def test_self_signature_verifies():
    cert, _, _, _ = _load_android_identity()
    cert.public_key().verify(
        cert.signature, cert.tbs_certificate_bytes,
        ec.ECDSA(hashes.SHA256()),
    )


def test_extension_basic_constraints():
    cert, _, _, _ = _load_android_identity()
    bc = cert.extensions.get_extension_for_class(x509.BasicConstraints)
    assert bc.value.ca is True, "要当信任锚用，必须标 ca=True"


def _make_pc_identity(tmp_dir):
    """临时造一张「电脑」证书，让安卓那张当客户端证书去握它。"""
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "pwgraph-pc-test")])
    import datetime
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (x509.CertificateBuilder()
            .subject_name(subject).issuer_name(subject)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=365))
            .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
            .sign(key, hashes.SHA256()))
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    cert_path = os.path.join(tmp_dir, "pc_cert.pem")
    key_path = os.path.join(tmp_dir, "pc_key.pem")
    with open(cert_path, "wb") as f:
        f.write(cert_pem)
    with open(key_path, "wb") as f:
        f.write(key_pem)
    return cert_pem, cert_path, key_path


def test_android_cert_completes_real_mtls_handshake(tmp_path):
    """真起一个 TLS 1.3 服务端、CERT_REQUIRED、只信任安卓这张证书，跑一次完整握手。"""
    _, _, android_cert_pem, _ = _load_android_identity()
    pc_cert_pem, pc_cert_path, pc_key_path = _make_pc_identity(str(tmp_path))

    server_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    server_ctx.load_cert_chain(pc_cert_path, pc_key_path)
    server_ctx.verify_mode = ssl.CERT_REQUIRED
    server_ctx.load_verify_locations(cadata=android_cert_pem.decode("ascii"))

    client_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    client_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    client_ctx.check_hostname = False
    client_ctx.verify_mode = ssl.CERT_REQUIRED
    client_ctx.load_verify_locations(cadata=pc_cert_pem.decode("ascii"))
    client_ctx.load_cert_chain(CERT_PATH, KEY_PATH)

    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind(("127.0.0.1", 0))
    listener.listen(1)
    port = listener.getsockname()[1]
    result = {}

    def serve():
        try:
            raw, _ = listener.accept()
            try:
                tls = server_ctx.wrap_socket(raw, server_side=True)
            except Exception as exc:
                result["server_error"] = exc
                raw.close()
                return
            try:
                result["peer_der"] = tls.getpeercert(binary_form=True)
                result["version"] = tls.version()
                tls.sendall(b"pong")
                tls.recv(16)
            finally:
                tls.close()
        finally:
            listener.close()

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()

    client = socket.create_connection(("127.0.0.1", port), timeout=10)
    tls_client = client_ctx.wrap_socket(client, server_hostname="pwgraph-pc-test")
    try:
        tls_client.sendall(b"ping")
        assert tls_client.recv(16) == b"pong"
        assert tls_client.version() == "TLSv1.3"
    finally:
        tls_client.close()
    thread.join(timeout=10)

    assert "server_error" not in result, f"服务端握手失败：{result.get('server_error')}"
    assert result.get("version") == "TLSv1.3"
    import hashlib
    got = hashlib.sha256(result["peer_der"]).hexdigest()
    android_pem = _load_android_identity()[2]
    expected = hashlib.sha256(x509.load_pem_x509_certificate(android_pem).public_bytes(
        serialization.Encoding.DER)).hexdigest()
    assert got == expected, "服务端看到的客户端证书指纹应等于安卓那张证书"


def test_unrelated_certificate_is_rejected(tmp_path):
    """换一张证书来握手必须被顶回去——否则说明信任锚根本没用上。"""
    _, _, android_cert_pem, _ = _load_android_identity()
    pc_cert_pem, pc_cert_path, pc_key_path = _make_pc_identity(str(tmp_path))

    stranger_key = ec.generate_private_key(ec.SECP256R1())
    import datetime
    now = datetime.datetime.now(datetime.timezone.utc)
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "stranger")])
    stranger = (x509.CertificateBuilder()
                .subject_name(subject).issuer_name(subject)
                .public_key(stranger_key.public_key())
                .serial_number(x509.random_serial_number())
                .not_valid_before(now - datetime.timedelta(days=1))
                .not_valid_after(now + datetime.timedelta(days=365))
                .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
                .sign(stranger_key, hashes.SHA256()))
    stranger_cert = os.path.join(str(tmp_path), "stranger_cert.pem")
    stranger_keyp = os.path.join(str(tmp_path), "stranger_key.pem")
    with open(stranger_cert, "wb") as f:
        f.write(stranger.public_bytes(serialization.Encoding.PEM))
    with open(stranger_keyp, "wb") as f:
        f.write(stranger_key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption()))

    server_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    server_ctx.load_cert_chain(pc_cert_path, pc_key_path)
    server_ctx.verify_mode = ssl.CERT_REQUIRED
    server_ctx.load_verify_locations(cadata=android_cert_pem.decode("ascii"))

    client_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    client_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    client_ctx.check_hostname = False
    client_ctx.verify_mode = ssl.CERT_NONE
    client_ctx.load_cert_chain(stranger_cert, stranger_keyp)

    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind(("127.0.0.1", 0))
    listener.listen(1)
    port = listener.getsockname()[1]
    state = {}

    def serve():
        try:
            raw, _ = listener.accept()
            try:
                server_ctx.wrap_socket(raw, server_side=True)
                state["accepted"] = True
            except Exception as exc:
                state["rejected"] = exc
            finally:
                raw.close()
        finally:
            listener.close()

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()
    try:
        client = socket.create_connection(("127.0.0.1", port), timeout=10)
        try:
            tls = client_ctx.wrap_socket(client, server_hostname="x")
            try:
                tls.sendall(b"x")
                tls.recv(8)
            except OSError:
                pass
            finally:
                tls.close()
        except Exception:
            pass
    finally:
        thread.join(timeout=10)

    assert not state.get("accepted"), "陌生证书不该被服务端接受"


if __name__ == "__main__":
    raise SystemExit(pytest.main([__file__, "-q"]))
