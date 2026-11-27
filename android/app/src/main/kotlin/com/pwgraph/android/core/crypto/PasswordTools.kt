// 职责：实现高强度密码生成器（随机高熵模式与易读分段模式）与密码强度评估器。
// 设计初心：与桌面端 security.py 保持完全一致的字符池、默认排除易混淆字符 0O1lI 及熵值评分模型。
// 数据源与口径：使用 SecureRandom；evaluatePassword 返回 score(0..4)、entropy、level 与中文 issues 提示。
// 上下游调用关系：被 VaultRepository（安全体检）、密码生成器弹窗与单元测试调用。

package com.pwgraph.android.core.crypto

import com.pwgraph.android.core.model.PasswordEvaluation
import java.security.SecureRandom
import kotlin.math.log2
import kotlin.math.roundToInt

enum class PasswordCharKind {
    LETTER,
    DIGIT,
    SYMBOL,
}

object PasswordTools {
    private val AMBIGUOUS_CHARS = setOf('0', 'O', '1', 'l', 'I', '|', '`', '\'', '"')
    private const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val UPPER_ALL = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val LOWER = "abcdefghijkmnopqrstuvwxyz"
    private const val LOWER_ALL = "abcdefghijklmnopqrstuvwxyz"
    private const val DIGITS = "23456789"
    private const val DIGITS_ALL = "0123456789"
    private const val SYMBOLS = "!@#\$%^&*-_=+?"

    private val COMMON_WEAK_PATTERNS = listOf(
        "123456",
        "12345678",
        "654321",
        "password",
        "qwerty",
        "asdfgh",
        "admin",
        "letmein",
        "welcome",
        "abc123",
        "111111",
        "000000",
    )

    private val secureRandom = SecureRandom()

    fun generatePassword(
        length: Int = 16,
        upper: Boolean = true,
        lower: Boolean = true,
        digits: Boolean = true,
        symbols: Boolean = true,
        excludeAmbiguous: Boolean = true,
        mode: String = "random",
        segments: Int = 4,
    ): String {
        if (mode == "segments") {
            val segCount = segments.coerceIn(3, 8)
            val clampedLen = length.coerceIn(12, 32)
            val segLen = ((clampedLen.toDouble() / segCount).roundToInt()).coerceIn(4, 6)
            val pool = if (excludeAmbiguous) {
                UPPER + LOWER + DIGITS
            } else {
                UPPER_ALL + LOWER_ALL + DIGITS_ALL
            }
            return (0 until segCount).joinToString("-") {
                buildString(segLen) {
                    repeat(segLen) {
                        append(pool[secureRandom.nextInt(pool.length)])
                    }
                }
            }
        }

        val effLen = length.coerceIn(6, 64)
        val groups = ArrayList<String>(4)
        if (upper) groups.add(if (excludeAmbiguous) UPPER else UPPER_ALL)
        if (lower) groups.add(if (excludeAmbiguous) LOWER else LOWER_ALL)
        if (digits) groups.add(if (excludeAmbiguous) DIGITS else DIGITS_ALL)
        if (symbols) {
            groups.add(SYMBOLS.filterNot { excludeAmbiguous && it in AMBIGUOUS_CHARS })
        }
        if (groups.isEmpty()) {
            groups.add(LOWER)
            groups.add(DIGITS)
        }

        val allChars = groups.joinToString("")
        val chars = ArrayList<Char>(effLen)
        for (g in groups.take(effLen)) {
            chars.add(g[secureRandom.nextInt(g.length)])
        }
        while (chars.size < effLen) {
            chars.add(allChars[secureRandom.nextInt(allChars.length)])
        }
        // Fisher-Yates shuffle with SecureRandom
        for (i in chars.lastIndex downTo 1) {
            val j = secureRandom.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return String(chars.toCharArray())
    }

    fun evaluatePassword(pw: String?): PasswordEvaluation {
        if (pw.isNullOrEmpty()) {
            return PasswordEvaluation(
                score = 0,
                entropy = 0.0,
                level = "missing",
                issues = listOf("未设置密码"),
            )
        }

        val n = pw.length
        val hasLower = pw.any { it in 'a'..'z' }
        val hasUpper = pw.any { it in 'A'..'Z' }
        val hasDigit = pw.any { it in '0'..'9' }
        val hasSymbol = pw.any { !it.isLetterOrDigit() }
        val kinds = listOf(hasLower, hasUpper, hasDigit, hasSymbol).count { it }

        var charsetSize = 0
        if (hasLower) charsetSize += 26
        if (hasUpper) charsetSize += 26
        if (hasDigit) charsetSize += 10
        if (hasSymbol) charsetSize += 32
        if (charsetSize == 0) charsetSize = 26

        val uniqueRatio = pw.toSet().size.toDouble() / n.toDouble()
        val rawEntropy = n * log2(charsetSize.toDouble()) * (0.65 + 0.35 * uniqueRatio)
        val entropy = (rawEntropy * 10.0).roundToInt() / 10.0

        val issues = ArrayList<String>()
        val lowerPw = pw.lowercase()
        if (n < 8) {
            issues.add("长度不足 8 位")
        } else if (n < 10) {
            issues.add("建议至少 10 位")
        }
        if (kinds <= 1) {
            issues.add("仅含单一字符类型")
        } else if (kinds == 2 && n < 12) {
            issues.add("字符类型较少")
        }
        if (n >= 6 && uniqueRatio < 0.45) {
            issues.add("重复字符过多")
        }
        val hasWeakPattern = COMMON_WEAK_PATTERNS.any { it in lowerPw }
        if (hasWeakPattern) {
            issues.add("包含常见弱口令片段")
        }

        val score = when {
            n < 6 || hasWeakPattern || (n < 8 && kinds <= 2) -> 1
            entropy < 42.0 || n < 8 || kinds < 2 -> 2
            entropy < 64.0 || n < 11 || kinds < 3 -> 3
            else -> 4
        }
        val level = when (score) {
            1 -> "weak"
            2 -> "fair"
            3 -> "good"
            else -> "strong"
        }
        return PasswordEvaluation(score = score, entropy = entropy, level = level, issues = issues)
    }

    fun classifyChar(ch: Char): PasswordCharKind = when {
        ch in '0'..'9' -> PasswordCharKind.DIGIT
        ch.isLetter() -> PasswordCharKind.LETTER
        else -> PasswordCharKind.SYMBOL
    }
}
