// 职责：实现认证失败指数冷却限流器，防止解锁密码、手机 PIN 与高危二次验密遭连续暴力尝试。
// 设计初心：与桌面端 AuthRateLimiter 保持一致的 5/7/10 次失败冷却阈值（15s / 30s / 60s）。
// 数据源与口径：纯内存线程安全计数；支持外部注入时钟函数便于单元测试。
// 上下游调用关系：被 PwGraphViewModel 的门禁解锁、生物识别回退 PIN 验证及高危导出二次验密调用。

package com.pwgraph.android.core.crypto

import kotlin.math.ceil

class AuthRateLimiter(
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    private val lock = Any()
    private var failures = 0
    private var lockedUntil = 0.0

    fun check(): Int = synchronized(lock) {
        val now = nowSeconds()
        if (now < lockedUntil) {
            ceil(lockedUntil - now).toInt().coerceAtLeast(1)
        } else {
            0
        }
    }

    fun recordFailure(): Int = synchronized(lock) {
        failures += 1
        val wait = when {
            failures >= 10 -> 60
            failures >= 7 -> 30
            failures >= 5 -> 15
            else -> 0
        }
        if (wait > 0) {
            lockedUntil = nowSeconds() + wait
        }
        wait
    }

    fun recordSuccess() = synchronized(lock) {
        failures = 0
        lockedUntil = 0.0
    }
}
