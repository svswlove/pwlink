// 职责：快捷解锁护栏的纯逻辑回归测试——7 天未验主密码必须回退、改密后绑定自动失效。
// 设计初心：这两条是发布包上的安全承诺，但依赖 Android Keystore 的完整流程跑不进 JVM 单测，
//          所以把「判定」抽成纯函数钉住，Keystore 部分只负责执行。
// 数据源与口径：MAX_VERIFY_AGE_MS = 7 天；库指纹 = sha256(salt:check) 前 24 位。
// 上下游调用关系：被测代码在 platform/KeystoreQuickUnlock.kt。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.KeyChangeRules
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.platform.KeystoreQuickUnlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickUnlockRulesTest {

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun neverVerifiedCountsAsStale() {
        assertTrue(KeystoreQuickUnlock.isVerifyStale(0L, 1_000_000L))
    }

    @Test
    fun sixDaysIsStillFresh() {
        val now = 1_000L * day
        assertFalse(KeystoreQuickUnlock.isVerifyStale(now - 6 * day, now))
    }

    @Test
    fun eightDaysForcesReverify() {
        val now = 1_000L * day
        assertTrue(KeystoreQuickUnlock.isVerifyStale(now - 8 * day, now))
    }

    @Test
    fun exactlySevenDaysIsStillAccepted() {
        // 边界：正好 7 天不算过期，超过才回退（与实现里的 ">" 一致）
        val now = 1_000L * day
        assertFalse(KeystoreQuickUnlock.isVerifyStale(now - 7 * day, now))
    }

    @Test
    fun rekeyChangesVaultFingerprintSoOldBindingIsUseless() {
        // 改密/rekey 会换 salt，库指纹随之变化：旧 alias 与旧记录都匹配不上，等于自动解绑
        val before = VaultCrypto.sha256Hex("salt-A:check-A").take(24)
        val after = VaultCrypto.sha256Hex("salt-B:check-B").take(24)
        assertNotEquals(before, after)
        assertEquals(24, before.length)
    }

    // ---------------------------------------------------------------- 落盘后钥匙身份变了

    @Test
    fun saltChangeInvalidatesBinding() {
        // 电脑删救援密钥时会换盐：Keystore 里那旧 master_key 已解不开新库，绑定必须作废
        assertTrue(
            KeyChangeRules.biometricBindingInvalidated(
                oldSalt = "c2FsdC1B", oldEpoch = "3",
                newSalt = "c2FsdC1C", newEpoch = "3",
                enrolled = true,
            ))
    }

    @Test
    fun epochChangeInvalidatesBinding() {
        // 盐可以不变而只换一代钥匙（跨世代采纳）：同样解不开，不能只盯 salt
        assertTrue(
            KeyChangeRules.biometricBindingInvalidated(
                oldSalt = "c2FsdC1B", oldEpoch = "3",
                newSalt = "c2FsdC1B", newEpoch = "4",
                enrolled = true,
            ))
    }

    @Test
    fun unchangedIdentityKeepsBinding() {
        // 常态合并（不限代、不换钥）：什么都没变就不该动用户的指纹绑定
        assertFalse(
            KeyChangeRules.biometricBindingInvalidated(
                oldSalt = "c2FsdC1B", oldEpoch = "3",
                newSalt = "c2FsdC1B", newEpoch = "3",
                enrolled = true,
            ))
    }

    @Test
    fun noEnrollmentNeverInvalidates() {
        // 本机没开指纹/PIN：即使换了钥匙也不该弹「已失效」提示
        assertFalse(
            KeyChangeRules.biometricBindingInvalidated(
                oldSalt = "a", oldEpoch = "1", newSalt = "b", newEpoch = "2", enrolled = false,
            ))
    }
}
