// 职责：判断「库换了钥匙」以及由此引出的本机快捷解锁绑定是否需要失效——纯逻辑，不碰 Keystore。
// 设计初心：生物识别/PIN 绑定的是旧 master_key，用库指纹（salt:check）隔离存放。同步或冷备
//          把整库换成新盐新钥匙后，Keystore 里那条包装仍是旧钥匙：指纹验证会「通过」，随后解密
//          必然失败，用户只会看到一句莫名的「解锁失败」。所以落盘前后比一次钥匙身份，变了就主动解绑。
// 数据源与口径：钥匙身份 = (salt, key_epoch)：salt 变说明换了派生参数，key_epoch 变说明换过钥匙。
// 上下游调用关系：被 SyncApply/SyncClient（落盘判定）、PwGraphViewModel（解绑执行）与
//                QuickUnlockRulesTest（单测）使用。
package com.pwgraph.android.core.crypto

object KeyChangeRules {

    /** 落盘前后钥匙身份是否变了：salt 或 key_epoch 任一不同即视为换了钥匙。 */
    fun keyIdentityChanged(
        oldSalt: String,
        oldEpoch: String,
        newSalt: String,
        newEpoch: String,
    ): Boolean = oldSalt != newSalt || oldEpoch != newEpoch

    /**
     * 快捷解锁绑定是否必须失效：只有「确实换了钥匙」且「本机当前有绑定」才需要动手。
     * 没绑定就什么都不做——不能因为一次正常同步把用户没开过的功能标记成失效。
     */
    fun biometricBindingInvalidated(
        oldSalt: String,
        oldEpoch: String,
        newSalt: String,
        newEpoch: String,
        enrolled: Boolean,
    ): Boolean = enrolled && keyIdentityChanged(oldSalt, oldEpoch, newSalt, newEpoch)
}
