// 职责：密码库顶部搜索药丸与显性控制栏（视图切换、排序菜单、置顶筛选、分体隐私遮罩开关）。
// 设计初心：用 Material You 圆润药丸与显性可点击控件替代旧版拼凑工具栏与隐蔽长按，让高频筛选与隐私粒度配置一目了然。
// 数据源与口径：直接读写 PwGraphViewModel 筛选、排序、布局与隐私状态。
// 上下游调用关系：被 VaultScreen 顶部调用。

package com.pwgraph.android.ui.vault

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.VaultLayoutMode
import com.pwgraph.android.ui.VaultSortMode
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.pressScale

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VaultTopControls(
    vm: PwGraphViewModel,
    issueCount: Int,
    onOpenPrivacyConfig: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    var sortMenuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PwSpacing.md, vertical = PwSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
        ) {
            // 统一圆角搜索药丸
            Surface(
                shape = RoundedCornerShape(PwRadius.pill),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (vm.searchQuery.isNotEmpty()) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    },
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PwSpacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = if (vm.searchQuery.isNotEmpty()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(19.dp),
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (vm.searchQuery.isEmpty()) {
                            Text(
                                text = "搜索平台、账号、邮箱、手机或备注…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = vm.searchQuery,
                            onValueChange = {
                                vm.touchActivity()
                                vm.searchQuery = it
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AnimatedVisibility(
                        visible = vm.searchQuery.isNotEmpty(),
                        enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.8f),
                        exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.8f),
                    ) {
                        IconButton(
                            onClick = { vm.searchQuery = "" },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清除搜索",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            // 显性功能胶囊行：视图切换 / 排序 / 置顶 / 风险 / 隐私分体胶囊
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm),
            ) {
                // 1) 列表 / 卡片矩阵切换胶囊
                val layoutInteraction = remember { MutableInteractionSource() }
                val isMatrix = vm.vaultLayoutMode == VaultLayoutMode.MATRIX
                val layoutBg by animateColorAsState(
                    targetValue = if (isMatrix) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    animationSpec = PwMotion.snappySpring(),
                    label = "layout_pill_bg",
                )
                Surface(
                    shape = RoundedCornerShape(PwRadius.pill),
                    color = layoutBg,
                    border = BorderStroke(
                        1.dp,
                        if (isMatrix) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
                    modifier = Modifier
                        .pressScale(layoutInteraction, pressedScale = 0.96f)
                        .clip(RoundedCornerShape(PwRadius.pill))
                        .clickable(
                            interactionSource = layoutInteraction,
                            indication = LocalIndication.current,
                        ) {
                            vm.touchActivity()
                            vm.setVaultLayout(
                                if (isMatrix) VaultLayoutMode.LIST else VaultLayoutMode.MATRIX,
                            )
                        },
                ) {
                    AnimatedContent(
                        targetState = isMatrix,
                        transitionSpec = {
                            fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                        },
                        label = "layout_toggle_label",
                    ) { matrix ->
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = if (matrix) Icons.Rounded.GridView else Icons.AutoMirrored.Rounded.ViewList,
                                contentDescription = "切换视图",
                                tint = if (matrix) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = if (matrix) "矩阵" else "列表",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (matrix) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // 2) 排序下拉胶囊
                Box {
                    val sortInteraction = remember { MutableInteractionSource() }
                    val sortLabel = when (vm.vaultSortMode) {
                        VaultSortMode.PLATFORM -> "平台"
                        VaultSortMode.UPDATED -> "修改"
                        VaultSortMode.RECENT -> "创建"
                    }
                    Surface(
                        shape = RoundedCornerShape(PwRadius.pill),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .pressScale(sortInteraction, pressedScale = 0.96f)
                            .clip(RoundedCornerShape(PwRadius.pill))
                            .clickable(
                                interactionSource = sortInteraction,
                                indication = LocalIndication.current,
                            ) { sortMenuExpanded = true },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Sort,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = sortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "选择排序",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = sortMenuExpanded,
                        onDismissRequest = { sortMenuExpanded = false },
                    ) {
                        VaultSortMode.entries.forEach { mode ->
                            val picked = vm.vaultSortMode == mode
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = mode.label,
                                        fontWeight = if (picked) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                trailingIcon = if (picked) {
                                    {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    vm.touchActivity()
                                    vm.vaultSortMode = mode
                                    sortMenuExpanded = false
                                },
                            )
                        }
                    }
                }

                // 3) 置顶筛选胶囊
                val pinInteraction = remember { MutableInteractionSource() }
                val pinBg by animateColorAsState(
                    targetValue = if (vm.onlyPinnedFilter) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    animationSpec = PwMotion.snappySpring(),
                    label = "pin_filter_bg",
                )
                Surface(
                    shape = RoundedCornerShape(PwRadius.pill),
                    color = pinBg,
                    border = BorderStroke(
                        1.dp,
                        if (vm.onlyPinnedFilter) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
                    modifier = Modifier
                        .pressScale(pinInteraction, pressedScale = 0.96f)
                        .clip(RoundedCornerShape(PwRadius.pill))
                        .clickable(
                            interactionSource = pinInteraction,
                            indication = LocalIndication.current,
                        ) {
                            vm.touchActivity()
                            vm.onlyPinnedFilter = !vm.onlyPinnedFilter
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (vm.onlyPinnedFilter) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                            contentDescription = "只看置顶",
                            tint = if (vm.onlyPinnedFilter) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "置顶",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (vm.onlyPinnedFilter) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                // 4) 仅风险账号筛选胶囊（库内存在风险项或已激活时展示）
                if (issueCount > 0 || vm.onlyIssuesFilter) {
                    val issueInteraction = remember { MutableInteractionSource() }
                    val issueBg by animateColorAsState(
                        targetValue = if (vm.onlyIssuesFilter) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        animationSpec = PwMotion.snappySpring(),
                        label = "issue_filter_bg",
                    )
                    Surface(
                        shape = RoundedCornerShape(PwRadius.pill),
                        color = issueBg,
                        border = BorderStroke(
                            1.dp,
                            if (vm.onlyIssuesFilter) MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier
                            .pressScale(issueInteraction, pressedScale = 0.96f)
                            .clip(RoundedCornerShape(PwRadius.pill))
                            .clickable(
                                interactionSource = issueInteraction,
                                indication = LocalIndication.current,
                            ) {
                                vm.touchActivity()
                                vm.onlyIssuesFilter = !vm.onlyIssuesFilter
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = "仅看风险",
                                tint = if (vm.onlyIssuesFilter) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = "风险 $issueCount",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (vm.onlyIssuesFilter) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // 5) 分体隐私控制胶囊：[👁 遮蔽/明文 | ▾ 设置遮蔽字段]
                val privBg by animateColorAsState(
                    targetValue = if (vm.privacyMask) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    animationSpec = PwMotion.snappySpring(),
                    label = "privacy_pill_bg",
                )
                val eyeInteraction = remember { MutableInteractionSource() }
                val cfgInteraction = remember { MutableInteractionSource() }
                Surface(
                    shape = RoundedCornerShape(PwRadius.pill),
                    color = privBg,
                    border = BorderStroke(
                        1.dp,
                        if (vm.privacyMask) MaterialTheme.colorScheme.primary.copy(alpha = 0.42f)
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            modifier = Modifier
                                .pressScale(eyeInteraction, pressedScale = 0.95f)
                                .combinedClickable(
                                    interactionSource = eyeInteraction,
                                    indication = LocalIndication.current,
                                    onClick = {
                                        vm.touchActivity()
                                        vm.togglePrivacyMask()
                                    },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onOpenPrivacyConfig()
                                    },
                                )
                                .padding(start = 10.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (vm.privacyMask) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "切换隐私遮罩",
                                tint = if (vm.privacyMask) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = if (vm.privacyMask) "遮蔽" else "明文",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (vm.privacyMask) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(18.dp)
                                .background(
                                    if (vm.privacyMask) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                    else MaterialTheme.colorScheme.outlineVariant,
                                ),
                        )
                        Box(
                            modifier = Modifier
                                .pressScale(cfgInteraction, pressedScale = 0.92f)
                                .clickable(
                                    interactionSource = cfgInteraction,
                                    indication = LocalIndication.current,
                                ) {
                                    vm.touchActivity()
                                    onOpenPrivacyConfig()
                                }
                                .padding(start = 6.dp, end = 9.dp, top = 7.dp, bottom = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "配置隐私遮蔽字段",
                                tint = if (vm.privacyMask) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
