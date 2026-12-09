// 职责：定义 pwgraph Android 版的 Material You 浅色/深色双主题、分类色板、密码字符类型彩色高亮组件与柔滑隐私遮罩展示组件。
// 设计初心：让手机端在浅色/深色双主题下均保持高对比度、柔和 tonal 卡片质感与触控可辨识度，并严格对齐桌面端色板与密码数字蓝/符号琥珀/字母正文三色规则。
// 数据源与口径：色板与分类配色对齐 static/style.css 与 static/app.js；字符分类复用 PasswordTools.classifyChar。
// 上下游调用关系：被 PwGraphApp 与全部业务视图页面复用。

package com.pwgraph.android.ui.theme

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.crypto.PasswordCharKind
import com.pwgraph.android.core.crypto.PasswordTools

private val LightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF059669),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD1FAE5),
    onSecondaryContainer = Color(0xFF065F46),
    tertiary = Color(0xFFD97706),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF991B1B),
    background = Color(0xFFF3F6FC),
    onBackground = Color(0xFF16181F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF16181F),
    surfaceVariant = Color(0xFFEAF0FA),
    onSurfaceVariant = Color(0xFF4B5568),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F9FE),
    surfaceContainer = Color(0xFFEEF2FA),
    surfaceContainerHigh = Color(0xFFE5ECF7),
    surfaceContainerHighest = Color(0xFFDCE5F4),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF0B162C),
    primaryContainer = Color(0xFF1E3A8A),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFF34D399),
    onSecondary = Color(0xFF053B2C),
    secondaryContainer = Color(0xFF064E3B),
    onSecondaryContainer = Color(0xFFD1FAE5),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF451A03),
    tertiaryContainer = Color(0xFF451A03),
    onTertiaryContainer = Color(0xFFFEF3C7),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF5C1919),
    onErrorContainer = Color(0xFFFEE2E2),
    background = Color(0xFF0D1017),
    onBackground = Color(0xFFEEF1F7),
    surface = Color(0xFF161B27),
    onSurface = Color(0xFFEEF1F7),
    surfaceVariant = Color(0xFF20283B),
    onSurfaceVariant = Color(0xFF9CA8BE),
    surfaceContainerLowest = Color(0xFF0B0E14),
    surfaceContainerLow = Color(0xFF131823),
    surfaceContainer = Color(0xFF1A2030),
    surfaceContainerHigh = Color(0xFF21293C),
    surfaceContainerHighest = Color(0xFF293249),
    outline = Color(0xFF334155),
    outlineVariant = Color(0xFF252E42),
)

private val CAT_COLOR_MAP = mapOf(
    "邮箱" to Color(0xFF16A34A),
    "开发" to Color(0xFF2563EB),
    "交易" to Color(0xFFEA580C),
    "服务器" to Color(0xFF7C3AED),
    "卡商" to Color(0xFFDB2777),
    "网盘" to Color(0xFF0891B2),
    "工具" to Color(0xFFCA8A04),
    "网络" to Color(0xFF0284C7),
    "账号" to Color(0xFF64748B),
)

private val CAT_FALLBACK_COLORS = CAT_COLOR_MAP.values.toList()

fun categoryAccentColor(category: String): Color {
    if (category.isBlank()) return Color(0xFF64748B)
    CAT_COLOR_MAP[category]?.let { return it }
    var h = 0u
    for (ch in category) {
        h = h * 31u + ch.code.toUInt()
    }
    return CAT_FALLBACK_COLORS[(h % CAT_FALLBACK_COLORS.size.toUInt()).toInt()]
}

private val AVATAR_COLORS = listOf(
    Color(0xFF2563EB),
    Color(0xFF0891B2),
    Color(0xFF7C3AED),
    Color(0xFF059669),
    Color(0xFFD97706),
    Color(0xFFDB2777),
    Color(0xFF4F46E5),
    Color(0xFF0D9488),
)

fun avatarColor(name: String): Color {
    var h = 0u
    val s = name.ifEmpty { "?" }
    for (ch in s) {
        h = h * 33u + ch.code.toUInt()
    }
    return AVATAR_COLORS[(h % AVATAR_COLORS.size.toUInt()).toInt()]
}

fun avatarShortText(name: String): String {
    val s = name.trim()
    if (s.isEmpty()) return "?"
    val match = Regex("^[A-Za-z0-9]+").find(s)
    return if (match != null) match.value.take(2).uppercase() else s.take(1)
}

@Composable
fun PwGraphTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = PwTypography,
        shapes = PwShapes,
        content = content,
    )
}

@Composable
fun ColoredPasswordText(
    password: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium.copy(
        fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum",
    ),
    darkTheme: Boolean = false,
) {
    // 双端统一规则：数字蓝 + 符号琥珀 + 字母高对比正文色
    val digitColor = if (darkTheme) Color(0xFF60A5FA) else Color(0xFF2563EB)
    val symbolColor = if (darkTheme) Color(0xFFFBBF24) else Color(0xFFD97706)
    val letterColor = MaterialTheme.colorScheme.onSurface

    val annotated = buildAnnotatedString {
        for (ch in password) {
            val col = when (PasswordTools.classifyChar(ch)) {
                PasswordCharKind.DIGIT -> digitColor
                PasswordCharKind.SYMBOL -> symbolColor
                PasswordCharKind.LETTER -> letterColor
            }
            withStyle(SpanStyle(color = col, fontWeight = FontWeight.SemiBold)) {
                append(ch)
            }
        }
    }
    Text(
        text = annotated,
        style = style.copy(fontFeatureSettings = "tnum"),
        modifier = modifier,
    )
}

@Composable
fun MaskedSensitiveText(
    text: String,
    masked: Boolean,
    modifier: Modifier = Modifier,
    placeholder: String = "••••••",
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = MaterialTheme.colorScheme.onSurface,
    maxLines: Int = 1,
) {
    AnimatedContent(
        targetState = masked,
        transitionSpec = {
            fadeIn(tween(180)) togetherWith fadeOut(tween(140))
        },
        modifier = modifier,
        label = "masked_sensitive_text",
    ) { isMasked ->
        if (!isMasked) {
            Text(
                text = text,
                style = style,
                color = color,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(PwRadius.xs))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = placeholder,
                    style = style.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}
