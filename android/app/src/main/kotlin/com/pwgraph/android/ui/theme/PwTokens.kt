// 职责：定义 pwgraph Android 端 Material You 卡片风的 Spacing / Radius / Shapes / Typography Tokens 与统一 Motion 动效物理规范。
// 设计初心：用一套可复用的设计标尺与弹簧物理曲线消除各页面间距/圆角/动效割裂，同时保持对系统无障碍减弱动效的尊重。
// 数据源与口径：纯 UI 视觉与动画常量；色板对齐 PwGraphTheme 与桌面端 static/style.css。
// 上下游调用关系：被 PwGraphTheme、PwScaffoldKit 与全部 UI 页面复用。

package com.pwgraph.android.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object PwSpacing {
    val xxs = 4.dp
    val xs = 6.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
}

object PwRadius {
    val xs = 8.dp
    val sm = 12.dp
    val md = 16.dp
    val lg = 20.dp
    val xl = 26.dp
    val pill = 999.dp
}

val PwShapes = Shapes(
    extraSmall = RoundedCornerShape(PwRadius.xs),
    small = RoundedCornerShape(PwRadius.sm),
    medium = RoundedCornerShape(PwRadius.md),
    large = RoundedCornerShape(PwRadius.lg),
    extraLarge = RoundedCornerShape(28.dp),
)

val PwTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.1).sp,
    ),
    titleLarge = TextStyle(
        fontSize = 19.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.Bold,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
)

object PwMotion {
    val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)
    val StandardEasing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)

    fun <T> gentleSpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.82f,
        stiffness = 420f,
    )

    fun <T> snappySpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.78f,
        stiffness = 560f,
    )

    fun <T> expressiveSpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.72f,
        stiffness = 380f,
    )

    fun layoutSpring(): FiniteAnimationSpec<IntSize> = spring(
        dampingRatio = 0.86f,
        stiffness = 440f,
    )

    fun itemPlacementSpring(): FiniteAnimationSpec<IntOffset> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 420f,
    )

    fun tabTransition(forward: Boolean): ContentTransform {
        val dir = if (forward) 1 else -1
        return (
            slideInHorizontally(
                animationSpec = tween(250, easing = EmphasizedDecelerate),
                initialOffsetX = { fullWidth -> dir * (fullWidth / 14) },
            ) + fadeIn(
                animationSpec = tween(240, easing = StandardEasing),
            ) + scaleIn(
                initialScale = 0.985f,
                animationSpec = tween(240, easing = EmphasizedDecelerate),
            )
        ) togetherWith (
            slideOutHorizontally(
                animationSpec = tween(160, easing = EmphasizedAccelerate),
                targetOffsetX = { fullWidth -> -dir * (fullWidth / 18) },
            ) + fadeOut(
                animationSpec = tween(140, easing = StandardEasing),
            )
        )
    }

    fun routeTransition(entering: Boolean): ContentTransform {
        return if (entering) {
            (
                slideInHorizontally(
                    animationSpec = tween(300, easing = EmphasizedDecelerate),
                    initialOffsetX = { fullWidth -> (fullWidth * 0.14f).toInt() },
                ) + fadeIn(
                    animationSpec = tween(240, easing = StandardEasing),
                ) + scaleIn(
                    initialScale = 0.97f,
                    animationSpec = tween(280, easing = EmphasizedDecelerate),
                )
            ) togetherWith (
                fadeOut(animationSpec = tween(170, easing = StandardEasing)) +
                    scaleOut(targetScale = 0.96f, animationSpec = tween(200, easing = EmphasizedAccelerate))
            )
        } else {
            (
                fadeIn(animationSpec = tween(220, easing = StandardEasing)) +
                    scaleIn(initialScale = 0.97f, animationSpec = tween(240, easing = EmphasizedDecelerate))
            ) togetherWith (
                slideOutHorizontally(
                    animationSpec = tween(240, easing = EmphasizedAccelerate),
                    targetOffsetX = { fullWidth -> (fullWidth * 0.16f).toInt() },
                ) + fadeOut(animationSpec = tween(180, easing = StandardEasing))
            )
        }
    }

    fun gateWorkspaceTransition(unlocking: Boolean): ContentTransform {
        return if (unlocking) {
            (
                fadeIn(animationSpec = tween(320, easing = EmphasizedDecelerate)) +
                    scaleIn(initialScale = 0.95f, animationSpec = tween(340, easing = EmphasizedDecelerate))
            ) togetherWith (
                fadeOut(animationSpec = tween(180, easing = EmphasizedAccelerate)) +
                    scaleOut(targetScale = 1.03f, animationSpec = tween(200, easing = EmphasizedAccelerate))
            )
        } else {
            (
                fadeIn(animationSpec = tween(240, easing = StandardEasing)) +
                    scaleIn(initialScale = 0.98f, animationSpec = tween(240, easing = EmphasizedDecelerate))
            ) togetherWith (
                fadeOut(animationSpec = tween(180, easing = EmphasizedAccelerate))
            )
        }
    }

    fun expandVerticallySmooth(): EnterTransition =
        expandVertically(
            animationSpec = tween(240, easing = EmphasizedDecelerate),
            expandFrom = Alignment.Top,
        ) + fadeIn(animationSpec = tween(200, easing = StandardEasing))

    fun shrinkVerticallySmooth(): ExitTransition =
        shrinkVertically(
            animationSpec = tween(190, easing = EmphasizedAccelerate),
            shrinkTowards = Alignment.Top,
        ) + fadeOut(animationSpec = tween(150, easing = StandardEasing))
}

/**
 * 触控微压缩放修饰符：调用方需将同一个 [interactionSource] 传入 clickable / combinedClickable。
 */
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.975f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 620f),
        label = "press_scale",
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
