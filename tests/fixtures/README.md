# 测试夹具：安卓端手写 DER 证书

`android_self_signed_cert.pem` / `android_self_signed_key.pem` 由安卓端
`SelfSignedCert.create()`（JCE + 手写 DER）真实生成，用来证明「Kotlin 签出来的证书
能被 OpenSSL / Python cryptography 零报错吃下去，并且能当 mTLS 客户端证书用」。

关于私钥：这是一张**一次性测试证书**，主题是虚构的 `CN=pwgraph-sync`，不对应任何真实设备、
任何真实账号、任何可访问的服务；它的唯一用途是在本机回环上跑一次 TLS 握手。
它不是凭据，随时可以删掉重新生成（`SyncStateUnitTest.exportCertificateForCrossLanguageCheck`
会把新生成的证书写到 `android/app/build/cross-check/`）。

重新生成并替换的步骤：

1. 跑 `./gradlew testDebugUnitTest --tests "com.pwgraph.android.SyncStateUnitTest"`
2. 从 `android/app/build/cross-check/` 取两个 pem 覆盖本目录同名文件
3. 跑 `pytest tests/test_android_cert_interop.py` 确认仍是绿的
