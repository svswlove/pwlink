// 职责：渲染 Material You 卡片风的账号列表行组件，保持 2～3 层高辨识信息密度，并提供 1 键复制密码 / 1 键复制 2FA / 单条点亮 / 置顶 / 长按多选。
// 设计初心：把手机端最高频的「搜到账号直接复制密码或 2FA」收敛为单次点击直达，同时克制徽章堆叠，避免平台名被挤断。
// 数据源与口径：展示数据来源于 AccountSummary、IdentityItem 与 VaultSnapshot.audit；支持按隐私字段配置局部遮罩。
// 上下游调用关系：被 VaultScreen 与 MatrixClustersView 复用。

package com.pwgraph.android.ui.vault

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.ui.theme.MaskedSensitiveText
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.avatarColor
import com.pwgraph.android.ui.theme.avatarShortText
import com.pwgraph.android.ui.theme.categoryAccentColor
import com.pwgraph.android.ui.theme.pressScale
import kotlinx.coroutines.delay

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun AccountRowCard(
    account: AccountSummary,
    boundIdents: List<IdentityItem>,
    snap: VaultSnapshot,
    globalPrivacyMask: Boolean,
    privacyMask: Boolean,
    isRevealedSingle: Boolean,
    selected: Boolean,
    inSelectionMode: Boolean,
    modifier: Modifier = Modifier,
    onToggleSingleReveal: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onTogglePin: () -> Unit,
    onQuickCopyPassword: () -> Unit,
    onQuickCopyTotp: () -> Unit,
) {
    val fields = snap.privacyMaskConfig.fields
    val maskPlat = privacyMask && fields.platform
    val maskUser = privacyMask && fields.username
    val maskIdent = privacyMask && fields.identities
    val maskCat = privacyMask && fields.category

    val health = snap.audit.accountHealth[account.id]
    val hasRisk = health != null && health.issues.any { it in setOf("reused", "weak", "missing_pw") }

    val displayPlatform = if (maskPlat) "账号 #${account.id}" else account.platform
    val catColor = categoryAccentColor(account.category)

    var copiedPw by remember(account.id) { mutableStateOf(false) }
    var copiedTotp by remember(account.id) { mutableStateOf(false) }
    LaunchedEffect(copiedPw) {
        if (copiedPw) {
            delay(1200L)
            copiedPw = false
        }
    }
    LaunchedEffect(copiedTotp) {
        if (copiedTotp) {
            delay(1200L)
            copiedTotp = false
        }
    }

    val cardInteraction = remember { MutableInteractionSource() }
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        animationSpec = PwMotion.snappySpring(),
        label = "acc_card_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        },
        animationSpec = tween(180),
        label = "acc_card_border",
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .pressScale(cardInteraction, pressedScale = 0.985f)
            .clip(RoundedCornerShape(PwRadius.lg))
            .combinedClickable(
                interactionSource = cardInteraction,
                indication = LocalIndication.current,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = RoundedCornerShape(PwRadius.lg),
        color = containerColor,
        tonalElevation = if (selected) 2.dp else 1.dp,
        border = BorderStroke(if (selected) 1.8.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = PwSpacing.md, vertical = PwSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inSelectionMode) {
                Checkbox(checked = selected, onCheckedChange = { onClick() })
                Spacer(Modifier.width(PwSpacing.xxs))
            }

            // 品牌圆润头像
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(PwRadius.md))
                    .background(if (maskPlat) MaterialTheme.colorScheme.surfaceContainerHighest else avatarColor(account.platform)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (maskPlat) "••" else avatarShortText(account.platform),
                    color = if (maskPlat) MaterialTheme.colorScheme.onSurfaceVariant else Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
            }

            Spacer(Modifier.width(PwSpacing.md))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // 第 1 行：平台名 + 置顶星标 + 风险小圆点
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = displayPlatform,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (account.pinned) {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = "已置顶",
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    if (hasRisk) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error),
                        )
                    }
                }

                // 第 2 行：用户名 + 精简分类 / 2FA（可点复制） / 备用码胶囊
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (account.username.isNotBlank()) {
                        MaskedSensitiveText(
                            text = account.username,
                            masked = maskUser,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (account.category.isNotBlank()) {
                        Surface(
                            color = catColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(PwRadius.pill),
                        ) {
                            Text(
                                text = if (maskCat) "••" else account.category,
                                style = MaterialTheme.typography.labelSmall,
                                color = catColor,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (account.hasTotp) {
                        val totpInteraction = remember { MutableInteractionSource() }
                        Surface(
                            color = if (copiedTotp) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier
                                .pressScale(totpInteraction, pressedScale = 0.93f)
                                .clip(RoundedCornerShape(PwRadius.pill))
                                .clickable(
                                    interactionSource = totpInteraction,
                                    indication = LocalIndication.current,
                                ) {
                                    copiedTotp = true
                                    onQuickCopyTotp()
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                if (copiedTotp) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondary,
                                        modifier = Modifier.size(11.dp),
                                    )
                                }
                                Text(
                                    text = if (copiedTotp) "已复制" else "2FA",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (copiedTotp) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }
                    if (account.recoveryCodesCount > 0) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.8f),
                            shape = RoundedCornerShape(PwRadius.pill),
                        ) {
                            Text(
                                text = "备${account.recoveryCodesCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                // 第 3 行：绑定身份胶囊最多 2 个 + "+N"
                if (boundIdents.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        boundIdents.take(2).forEach { ident ->
                            val isOther = ident.ownership == "other"
                            val txt = if (maskIdent) {
                                if (ident.kind == "phone") "手机•••" else "邮箱•••"
                            } else {
                                ident.label.ifEmpty { ident.value }
                            }
                            Surface(
                                color = if (isOther) {
                                    MaterialTheme.colorScheme.errorContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                shape = RoundedCornerShape(PwRadius.xs),
                            ) {
                                Text(
                                    text = txt,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isOther) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (boundIdents.size > 2) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(PwRadius.xs),
                            ) {
                                Text(
                                    text = "+${boundIdents.size - 2}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.width(PwSpacing.xs))

            // 右侧快捷操作区：1 键复制密码 + 置顶/单条点亮
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (account.hasPassword && !inSelectionMode) {
                    val copyInteraction = remember { MutableInteractionSource() }
                    val copyBg by animateColorAsState(
                        targetValue = if (copiedPw) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        },
                        animationSpec = tween(180),
                        label = "quick_copy_pw_bg",
                    )
                    Surface(
                        color = copyBg,
                        shape = RoundedCornerShape(PwRadius.sm),
                        modifier = Modifier
                            .size(34.dp)
                            .pressScale(copyInteraction, pressedScale = 0.9f)
                            .clip(RoundedCornerShape(PwRadius.sm))
                            .clickable(
                                interactionSource = copyInteraction,
                                indication = LocalIndication.current,
                            ) {
                                copiedPw = true
                                onQuickCopyPassword()
                            },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AnimatedContent(
                                targetState = copiedPw,
                                transitionSpec = {
                                    (fadeIn(tween(150)) + scaleIn(initialScale = 0.7f)) togetherWith fadeOut(tween(120))
                                },
                                label = "copy_pw_icon",
                            ) { ok ->
                                Icon(
                                    imageVector = if (ok) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = "快捷复制密码",
                                    tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(onClick = onTogglePin, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = if (account.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                            contentDescription = "置顶",
                            tint = if (account.pinned) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    if (globalPrivacyMask) {
                        IconButton(onClick = onToggleSingleReveal, modifier = Modifier.size(28.dp)) {
                            Icon(
                                imageVector = if (isRevealedSingle) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                contentDescription = "单条临时点亮",
                                tint = if (isRevealedSingle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
