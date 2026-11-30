// 职责：用桌面端导出的黄金向量逐字节校验新版（X25519）救援密钥实现，并覆盖所有拒绝路径。
// 设计初心：跨端互通的密钥文件只差一个字节就打不开，而且失败时只会说「密钥不对」，
//          事后极难倒推是 KDF info、AAD 拼接还是 Base64 换行错了。所以中间值（共享密钥、
//          HKDF 钥匙、AAD、92 字节盒子）全部单独比对，哪一步偏了当场就能定位。
//          负向用例同样重要：翻转任意一段密文、换错私钥、长度差一字节都必须拒绝，
//          否则「能解开」可能只是因为校验根本没生效。
// 数据源与口径：android/app/src/test/resources/keyfile_v2_golden.json，由桌面端
//              tests/vectors/keyfile_v2_golden.json 原样复制，禁止手工编辑。
// 上下游调用关系：被 Gradle JVM 单测（testDebugUnitTest）收集；依赖 core/crypto/KeyfileCrypto.kt。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.KeyfileCrypto
import com.pwgraph.android.core.crypto.KeyfileException
import com.pwgraph.android.core.crypto.KfEntry
import com.pwgraph.android.core.sync.hasKfEntries
import com.pwgraph.android.core.sync.kfCapabilityBlocked
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class KeyfileCryptoTest {

    private val vector: JsonObject by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("keyfile_v2_golden.json")
            ?: error("找不到 keyfile_v2_golden.json，先从 tests/vectors 复制到 test/resources")
        Json.parseToJsonElement(stream.readBytes().toString(Charsets.UTF_8)).jsonObject
    }

    private fun str(key: String): String =
        vector[key]?.jsonPrimitive?.content ?: error("向量缺少字段 $key")

    private fun hex(s: String): ByteArray =
        if (s.isEmpty()) ByteArray(0) else s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun recipientPriv() = hex(str("recipient_priv"))
    private fun recipientPub() = hex(str("recipient_pub"))
    private fun ephPriv() = hex(str("eph_priv"))
    private fun ephPub() = hex(str("eph_pub"))

    /** 断言抛出指定错误码的 KeyfileException；错误码是两端唯一对齐的契约，比消息更该锁死。 */
    private fun expectKf(code: String, block: () -> Unit) {
        try {
            block()
        } catch (e: KeyfileException) {
            assertEquals("错误码不对（${e.message}）", code, e.code)
            return
        } catch (e: Throwable) {
            fail("抛出的不是 KeyfileException：$e")
            return
        }
        fail("应当抛 KeyfileException($code)")
    }

    // ---------------------------------------------------------------- 黄金向量

    @Test
    fun keypairAndSharedSecretMatchVector() {
        assertEquals(str("recipient_pub"), KeyfileCrypto.pubFromPriv(recipientPriv()).toHex())
        assertEquals(str("eph_pub"), KeyfileCrypto.pubFromPriv(ephPriv()).toHex())
        // 共享密钥是两端唯一无法各自推导的中间值，先钉死它
        assertEquals(str("shared"), KeyfileCrypto.sharedSecret(ephPriv(), recipientPub()).toHex())
        assertEquals(str("shared"), KeyfileCrypto.sharedSecret(recipientPriv(), ephPub()).toHex())
    }

    @Test
    fun hkdfKeyAndAadMatchVector() {
        val shared = KeyfileCrypto.sharedSecret(ephPriv(), recipientPub())
        assertEquals(
            str("hkdf_key"),
            KeyfileCrypto.deriveWrapKey(shared, ephPub(), recipientPub()).toHex(),
        )
        val aad = KeyfileCrypto.buildAad(str("salt"), str("check"), ephPub(), recipientPub())
        assertEquals(str("aad"), aad.toHex())
    }

    @Test
    fun sealedBoxMatchesVectorByteForByte() {
        val box = KeyfileCrypto.sealMasterKey(
            masterKey = hex(str("master_key")),
            pubRaw = recipientPub(),
            salt = str("salt"),
            check = str("check"),
            ephPriv = ephPriv(),
            nonce = hex(str("nonce")),
        )
        assertEquals("密封盒必须定长 92 字节", 92, box.size)
        assertEquals(str("box"), box.toHex())
        assertEquals(str("box_b64"), b64(box))

        val back = KeyfileCrypto.unsealMasterKey(box, recipientPriv(), str("salt"), str("check"))
        assertEquals(str("master_key"), back.toHex())
    }

    @Test
    fun keyfileTextMatchesVector() {
        val text = KeyfileCrypto.formatKeyfileV2(recipientPriv())
        assertEquals(str("keyfile_v2"), text)
        assertFalse("必须无换行", text.contains("\n") || text.contains("\r"))

        val (version, raw) = KeyfileCrypto.parseKeyfile(text)
        assertEquals("v2", version)
        assertEquals(str("recipient_priv"), raw.toHex())
    }

    // ---------------------------------------------------------------- 拒绝路径

    @Test
    fun tamperedBoxIsRejectedAtEverySegment() {
        val box = hex(str("box"))
        // 0 = eph_pub 首字节，32 = nonce 首字节，44 = 密文首字节，91 = tag 末字节
        for (idx in intArrayOf(0, 32, 44, 91)) {
            val bad = box.copyOf()
            bad[idx] = (bad[idx].toInt() xor 0x01).toByte()
            expectKf("seal_mismatch") {
                KeyfileCrypto.unsealMasterKey(bad, recipientPriv(), str("salt"), str("check"))
            }
        }
    }

    @Test
    fun wrongPrivateKeyOrAadIsRejected() {
        val box = hex(str("box"))
        // 换一把私钥：算出的 pub 不同，KDF info 与 AAD 都变，必然解不开
        expectKf("seal_mismatch") {
            KeyfileCrypto.unsealMasterKey(box, ephPriv(), str("salt"), str("check"))
        }
        // salt/check 是 AAD 的一部分：换库或换世代都该解不开，防止密封盒被整体搬运
        expectKf("seal_mismatch") {
            KeyfileCrypto.unsealMasterKey(box, recipientPriv(), "b3RoZXJzYWx0", str("check"))
        }
        expectKf("seal_mismatch") {
            KeyfileCrypto.unsealMasterKey(box, recipientPriv(), str("salt"), "b3RoZXJjaGVjaw==")
        }
    }

    @Test
    fun boxLengthMustBeExactly92() {
        val box = hex(str("box"))
        for (len in intArrayOf(91, 93)) {
            val bad = if (len < box.size) box.copyOf(len) else box + byteArrayOf(0)
            expectKf("bad_box") {
                KeyfileCrypto.unsealMasterKey(bad, recipientPriv(), str("salt"), str("check"))
            }
        }
        expectKf("bad_box") {
            KeyfileCrypto.unsealMasterKey(null, recipientPriv(), str("salt"), str("check"))
        }
    }

    @Test
    fun lowOrderPublicKeyIsRejectedExplicitly() {
        // 全零公钥是低阶点：BC 不报错，只回全零共享密钥，必须我们自己拦
        expectKf("low_order_point") {
            KeyfileCrypto.sharedSecret(recipientPriv(), ByteArray(32))
        }
    }

    @Test
    fun keyfileParsingToleratesBomAndCrlf() {
        val text = str("keyfile_v2")
        val body = text.substring(KeyfileCrypto.KEYFILE_V2_PREFIX.length)
        val windows = "\uFEFF" + KeyfileCrypto.KEYFILE_V2_PREFIX + body.chunked(20).joinToString("\r\n")
        val (version, raw) = KeyfileCrypto.parseKeyfile(windows)
        assertEquals("v2", version)
        assertEquals(str("recipient_priv"), raw.toHex())
    }

    @Test
    fun bareBase64IsParsedAsLegacyV1() {
        val bare = b64(recipientPriv())
        val (version, raw) = KeyfileCrypto.parseKeyfile(bare)
        assertEquals("v1", version)
        assertEquals(str("recipient_priv"), raw.toHex())
    }

    @Test
    fun illegalPrefixAndBadBodiesAreRejected() {
        // 不认识的版本前缀不会被猜成裸 Base64：整段按 v1 解析，冒号先让 Base64 校验失败
        expectKf("bad_format") { KeyfileCrypto.parseKeyfile("pwlink-kf-v1:AAAA") }
        expectKf("bad_format") { KeyfileCrypto.parseKeyfile("not base64 at all!") }
        expectKf("empty") { KeyfileCrypto.parseKeyfile("   ") }
        expectKf("empty") { KeyfileCrypto.parseKeyfile(null) }
        // 合法 Base64 但只有 16 字节：长度不对，不能当成钥匙用
        expectKf("bad_length") { KeyfileCrypto.parseKeyfile(b64(ByteArray(16))) }
        // 前缀正确、后段却被截断
        expectKf("bad_length") {
            KeyfileCrypto.parseKeyfile(KeyfileCrypto.KEYFILE_V2_PREFIX + b64(ByteArray(31)))
        }
    }

    // ---------------------------------------------------------------- kf_entries 清单

    private fun sampleEntries(): String = """[
        {"pub":"${b64(recipientPub())}","wrap":"${str("box_b64")}",
         "created_at":"1700000000000","label":"书房抽屉"},
        {"pub":"${b64(ephPub())}","wrap":"${str("box_b64")}","created_at":"1700000000001","label":""}
    ]"""

    @Test
    fun entriesRoundTripWithStableJsonShape() {
        val entries = KeyfileCrypto.parseEntries(sampleEntries())
        assertEquals(2, entries.size)
        assertEquals("书房抽屉", entries[0].label)
        assertEquals("1700000000001", entries[1].createdAt)

        // 键序固定为 created_at / label / pub / wrap，无空格——与桌面端 sort_keys+separators 一致
        val expected = "[{\"created_at\":\"1700000000000\",\"label\":\"书房抽屉\"," +
            "\"pub\":\"${b64(recipientPub())}\",\"wrap\":\"${str("box_b64")}\"}," +
            "{\"created_at\":\"1700000000001\",\"label\":\"\"," +
            "\"pub\":\"${b64(ephPub())}\",\"wrap\":\"${str("box_b64")}\"}]"
        assertEquals(expected, KeyfileCrypto.serializeEntries(entries))
    }

    @Test
    fun projectionDropsLabelForPublicHeader() {
        val projected = KeyfileCrypto.projectEntries(sampleEntries())
        assertFalse("明文头绝不能带备注名", projected.contains("label"))
        assertFalse(projected.contains("书房抽屉"))
        val expected = "[{\"created_at\":\"1700000000000\"," +
            "\"pub\":\"${b64(recipientPub())}\",\"wrap\":\"${str("box_b64")}\"}," +
            "{\"created_at\":\"1700000000001\"," +
            "\"pub\":\"${b64(ephPub())}\",\"wrap\":\"${str("box_b64")}\"}]"
        assertEquals(expected, projected)
    }

    @Test
    fun invalidEntriesAreDroppedNotFatal() {
        // 坏 wrap 长度、重复公钥、非对象条目、非数字时间：都只丢这一条，不能让整份清单炸掉
        val raw = """[
            {"pub":"${b64(recipientPub())}","wrap":"AAAA","created_at":"1","label":"短盒子"},
            {"pub":"${b64(recipientPub())}","wrap":"${str("box_b64")}","created_at":"2","label":"重复"},
            {"pub":"${b64(ephPub())}","wrap":"${str("box_b64")}","created_at":"not-a-number","label":"x"},
            "junk"
        ]"""
        val entries = KeyfileCrypto.parseEntries(raw)
        // 第一条 wrap 只有 3 字节被丢；第二条是它的「重复公钥」但前一条已丢，所以留下
        assertEquals(2, entries.size)
        assertEquals(b64(recipientPub()), entries[0].pub)
        assertEquals("2", entries[0].createdAt)
        assertEquals(b64(ephPub()), entries[1].pub)
        assertEquals("0", entries[1].createdAt)
        assertTrue(KeyfileCrypto.parseEntries("not json").isEmpty())
        assertTrue(KeyfileCrypto.parseEntries("").isEmpty())
        assertTrue(KeyfileCrypto.parseEntries(null).isEmpty())
    }

    @Test
    fun findByPubMatchesOnlyRegisteredKey() {
        val entries = KeyfileCrypto.parseEntries(sampleEntries())
        assertEquals(b64(recipientPub()), KeyfileCrypto.findByPub(entries, recipientPriv())?.pub)
        assertNull(KeyfileCrypto.findByPub(entries, hex(str("master_key"))))
        assertEquals(
            b64(recipientPub()),
            KeyfileCrypto.findByPub(sampleEntries(), recipientPriv())?.pub,
        )
    }

    @Test
    fun freshKeypairSealsAndUnseals() {
        // 不靠向量也要能自洽：随机 eph/nonce 封一把、用对应私钥解回来
        val (priv, pub) = KeyfileCrypto.generateKeypair()
        val mk = ByteArray(32) { it.toByte() }
        val box = KeyfileCrypto.sealMasterKey(mk, pub, "c2FsdA==", "Y2hlY2s=")
        assertEquals(92, box.size)
        val back = KeyfileCrypto.unsealMasterKey(box, priv, "c2FsdA==", "Y2hlY2s=")
        assertEquals(mk.toHex(), back.toHex())
        // 每次封装的 eph_pub 都不同：同一把主钥匙不会产出相同盒子
        val box2 = KeyfileCrypto.sealMasterKey(mk, pub, "c2FsdA==", "Y2hlY2s=")
        assertFalse(box.contentEquals(box2))
    }

    @Test
    fun projectionNeverEscapesSlash() {
        // Base64 里 "/" 与 "+" 很常见；有的序列化器会把 "/" 转成 "\/"，
        // 字符串一比就会每轮同步都误判「头落后」而重写整个容器，所以一不能转义、二要按字段比。
        val wrap = str("box_b64")
        assertTrue("用法前提：向量里确实含 / 与 +", wrap.contains('/') && wrap.contains('+'))
        val entries = listOf(KfEntry(b64(recipientPub()), wrap, "1700000000000", "备注"))
        val projected = KeyfileCrypto.projectEntries(entries)
        assertFalse("投影里不能出现 \\/", projected.contains("\\/"))
        assertTrue(projected.contains("/"))
        // 另一端写成 \/ 时，语义比较必须仍然判等
        val escaped = projected.replace("/", "\\/")
        assertTrue(
            "转义风格不同不应算头落后",
            KeyfileCrypto.headerProjectionEquals(entries, KeyfileCrypto.parseEntries(escaped)),
        )
    }

    @Test
    fun hasKfTreatsEmptyArrayAsNoEntries() {
        assertFalse(hasKfEntries(null))
        assertFalse(hasKfEntries(""))
        assertFalse(hasKfEntries("[]"))
        assertFalse(hasKfEntries("  [ ]  "))
        assertFalse(hasKfEntries("not json"))
        assertTrue(hasKfEntries(sampleEntries()))
    }

    @Test
    fun oldPcWithoutCapabilityIsBlockedOnlyWhenPhoneHasKf() {
        // 本机有清单、电脑没声明 kf_v2 → 拦（旧电脑会用无清单的容器覆盖手机）
        assertTrue(kfCapabilityBlocked(hasKf = true, pcCapabilities = emptyList()))
        assertTrue(kfCapabilityBlocked(hasKf = true, pcCapabilities = listOf("other")))
        assertFalse(kfCapabilityBlocked(hasKf = true, pcCapabilities = listOf("kf_v2")))
        // 本机没清单就不拦：旧电脑照样能用
        assertFalse(kfCapabilityBlocked(hasKf = false, pcCapabilities = emptyList()))
    }

    @Test
    fun entriesKeepCodePointTruncationForLabels() {
        val longLabel = "钥".repeat(45)
        val entries = listOf(KfEntry(b64(recipientPub()), str("box_b64"), "1", longLabel))
        assertEquals(40, KeyfileCrypto.parseEntries(KeyfileCrypto.serializeEntries(entries))[0].label.length)
    }
}
