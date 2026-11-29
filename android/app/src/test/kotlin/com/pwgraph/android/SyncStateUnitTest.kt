// 职责：验证安卓端「库外状态目录」——本机标识、长期自签证书、配对密钥封装、同步游标与冷备标记。
// 设计初心：这些东西错了不会立刻报错，只会在真机同步那一刻才暴露（证书链验不过、配对密钥解不开、
//          冷备导入后把电脑的好数据盖回去）。所以全部在 JVM 单测里直接造真证书、真加解密来验。
// 数据源与口径：临时目录；证书用 JCE 自己生成再自己验证，不依赖任何外部 CA。
// 上下游调用关系：依赖 core/sync/AndroidSyncState.kt；被 testDebugUnitTest 收集。

package com.pwgraph.android

import com.pwgraph.android.core.sync.AndroidSyncState
import com.pwgraph.android.core.sync.SelfSignedCert
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class SyncStateUnitTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private fun newState(): AndroidSyncState =
        AndroidSyncState(tmpFolder.newFolder("sync_state"))

    @Test
    fun deviceIdIsStableAndSixteenHex() {
        val state = newState()
        val first = state.ensureDeviceId()
        assertEquals(16, first.length)
        assertTrue(Regex("^[0-9a-f]{16}$").matches(first))
        assertEquals("重开不能换设备标识，否则会把自己的历史写成别人的", first, state.ensureDeviceId())

        val reopened = AndroidSyncState(File(state.certFile.parentFile!!.absolutePath))
        assertEquals(first, reopened.ensureDeviceId())
    }

    @Test
    fun selfSignedCertificateIsValidAndPinned() {
        val state = newState()
        val ident = state.ensureTlsIdentity()

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(ident.certDer)) as X509Certificate
        cert.checkValidity()
        cert.verify(cert.publicKey)                       // 自签：自己验自己
        assertEquals("自签证书的 issuer 必须等于 subject",
            cert.subjectX500Principal, cert.issuerX500Principal)
        assertTrue("commonName 应该是 pwgraph-sync",
            cert.subjectX500Principal.name.contains("pwgraph-sync"))

        // 指纹必须与 DER 的 sha256 一致，配对二维码里带的就是它
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(ident.certDer).joinToString("") { "%02x".format(it) }
        assertEquals(expected, ident.certSha256)
        assertEquals(64, ident.certSha256.length)
    }

    @Test
    fun certificateIsReusedAcrossCalls() {
        val state = newState()
        val a = state.ensureTlsIdentity()
        val b = state.ensureTlsIdentity()
        assertEquals("同一台手机不该每开一次就换一张证书", a.certSha256, b.certSha256)
        assertArrayEquals(a.certDer, b.certDer)
        assertTrue(b.keyPem.contains("BEGIN PRIVATE KEY"))
    }

    @Test
    fun privateKeyCanBeReloadedFromPem() {
        val state = newState()
        state.ensureTlsIdentity()
        val key = SelfSignedCert.loadPrivateKey(state.keyFile.readText(Charsets.US_ASCII))
        assertEquals("EC", key.algorithm)
    }

    @Test
    fun pairKeyWrapsAndUnwraps() {
        val state = newState()
        val master = ByteArray(32) { it.toByte() }
        val pairKey = ByteArray(32) { (255 - it).toByte() }
        state.wrapPairKey(master, pairKey)

        assertTrue(state.hasPairKey())
        assertArrayEquals(pairKey, state.unwrapPairKey(master))

        val wrongMaster = ByteArray(32) { 7 }
        assertNull("别的主密钥不该解得开", state.unwrapPairKey(wrongMaster))
    }

    @Test
    fun onMasterPasswordChangedRewraps() {
        val state = newState()
        val oldMaster = ByteArray(32) { 1 }
        val newMaster = ByteArray(32) { 2 }
        val pairKey = ByteArray(32) { 3 }
        state.wrapPairKey(oldMaster, pairKey)

        assertTrue(state.onMasterPasswordChanged(oldMaster, newMaster))
        assertNull("旧主密钥换完之后不该还能解", state.unwrapPairKey(oldMaster))
        assertArrayEquals(pairKey, state.unwrapPairKey(newMaster))
    }

    @Test
    fun onMasterPasswordChangedReportsFailureWhenOldWrapIsGone() {
        val state = newState()
        // 没先封装过：说明旧封装已失效，要返回 false 让上层提示重新配对
        assertFalse(state.onMasterPasswordChanged(ByteArray(32) { 1 }, ByteArray(32) { 2 }))
    }

    @Test
    fun syncStateRoundTripsAndColdRestoreMarks() {
        val state = newState()
        assertEquals("", state.loadState().lastSyncId)

        state.recordSynced("sync_3", 12, "192.168.3.38", 41234)
        val after = state.loadState()
        assertEquals("sync_3", after.lastSyncId)
        assertEquals(12, after.lastSyncRev)
        assertEquals("192.168.3.38", after.lastIp)
        assertEquals(41234, after.lastPort)
        assertFalse(after.coldRestorePending)

        state.markColdRestorePending()
        val cold = state.loadState()
        assertEquals("冷备恢复必须清空基线号，强制走无基线对照", "", cold.lastSyncId)
        assertTrue(cold.coldRestorePending)
        assertEquals("冷备恢复不该丢上次连过的地址", "192.168.3.38", cold.lastIp)
    }

    @Test
    fun peerRecordKeepsCertAndSurvivesDeviceIdRead() {
        val state = newState()
        val selfId = state.ensureDeviceId()
        state.setPeer("1122334455667788", "-----BEGIN CERTIFICATE-----\nAAA\n-----END CERTIFICATE-----\n")
        assertEquals("1122334455667788", state.peerDeviceId())
        assertTrue(state.peerCertPem().contains("BEGIN CERTIFICATE"))
        assertEquals("设置对端不能把本机标识改掉", selfId, state.ensureDeviceId())

        state.clearPeer()
        assertEquals("", state.peerDeviceId())
        assertNotEquals("", state.ensureDeviceId())
    }

    @Test
    fun exportCertificateForCrossLanguageCheck() {
        // 手写 DER 到底能不能被 OpenSSL（Python cryptography）吃下去，靠桌面端那份测试验。
        // 这里把一份真实生成的证书与私钥落到 build/ 下，供人工取一份提交为固定样本。
        val state = newState()
        val ident = state.ensureTlsIdentity()
        val outDir = File("build/cross-check").apply { mkdirs() }
        File(outDir, "android_self_signed_cert.pem").writeText(ident.certPem, Charsets.US_ASCII)
        File(outDir, "android_self_signed_key.pem").writeText(ident.keyPem, Charsets.US_ASCII)
        println("导出证书到 ${outDir.absolutePath}，SHA-256=${ident.certSha256}")
        assertTrue(File(outDir, "android_self_signed_cert.pem").length() > 200)
    }
}
