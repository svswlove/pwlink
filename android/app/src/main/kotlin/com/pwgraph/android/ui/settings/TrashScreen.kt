// 职责：实现独立全屏二级路由「回收站」页面，支持逐条恢复账号/身份、单条彻底抹除与清空回收站。
// 设计初心：把原本藏在同步卡片 AlertDialog 里的回收站解放为独立全屏页面，提供清晰的账号/身份标签、删除时间与动画列表交互。
// 数据源与口径：消费 PwGraphViewModel.trashItems（仅存本机加密库，不参与同步）。
// 上下游调用关系：由 SettingsCenterScreen 通过 SecondaryRoute.TRASH 唤起。

package com.pwgraph.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.ConfirmAlertDialog
import com.pwgraph.android.ui.common.PwEmptyState
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.common.PwTopBar
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing

@Composable
fun TrashScreen(
    vm: PwGraphViewModel,
    onBack: () -> Unit,
) {
    var confirmPurgeAll by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.refreshTrash()
    }

    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        PwTopBar(
            title = "回收站",
            subtitle = "仅存本机 · 最多保留最近 200 条",
            onBack = onBack,
            actions = {
                if (vm.trashItems.isNotEmpty()) {
                    IconButton(onClick = { confirmPurgeAll = true }) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = "清空回收站",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
        )

        if (vm.trashItems.isEmpty()) {
            PwEmptyState(
                icon = Icons.Rounded.DeleteOutline,
                title = "回收站是空的",
                subtitle = "删掉的账号与身份会先在这里留一份快照，可随时恢复或彻底抹除；回收站不参与双端同步。",
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(PwSpacing.md),
                verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(vm.trashItems, key = { it.id }) { item ->
                    val isAccount = item.entity == "account"
                    Surface(
                        shape = RoundedCornerShape(PwRadius.lg),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 1.dp,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(placementSpec = PwMotion.itemPlacementSpring()),
                    ) {
                        Row(
                            modifier = Modifier.padding(PwSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    PwStatusChip(
                                        text = if (isAccount) "账号" else "身份",
                                        containerColor = if (isAccount) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.secondaryContainer
                                        },
                                        contentColor = if (isAccount) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                    )
                                    Text(
                                        text = item.label.ifEmpty { "未命名" },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Text(
                                    text = "删除于 ${item.deletedAt.replace('T', ' ').take(16)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(PwSpacing.xs))
                            TextButton(onClick = { vm.restoreTrashItem(item.id) }) {
                                Icon(Icons.Rounded.RestoreFromTrash, null, Modifier.padding(end = 4.dp))
                                Text("恢复")
                            }
                            TextButton(
                                onClick = { vm.purgeTrashItem(item.id) },
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) {
                                Text("抹除")
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmPurgeAll) {
        ConfirmAlertDialog(
            title = "清空回收站？",
            message = "这 ${vm.trashItems.size} 条记录会从加密库中彻底抹除，无法再恢复。",
            confirmText = "确定清空",
            onDismiss = { confirmPurgeAll = false },
            onConfirm = {
                confirmPurgeAll = false
                vm.purgeTrashItem(null)
            },
        )
    }
}
