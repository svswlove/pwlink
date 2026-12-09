// 职责：实现分组管理与拖拽排序面板、分组重命名弹窗、批量改分组 Sheet 及隐私遮蔽字段配置 Sheet。
// 设计初心：把触屏分组整理与隐私粒度设置做成独立、圆润、可复用的 Material You 底部面板，严格遵守删组绝不删号铁律。
// 数据源与口径：接收 VaultSnapshot 与有序分组槽位，变更回调交由 PwGraphViewModel 持久化。
// 上下游调用关系：CategoryManagerBottomSheet / CategoryNameDialog / BatchMoveCategorySheet 被 VaultScreen 调用；PrivacyMaskConfigSheet 被 PwGraphApp 全局挂载。

package com.pwgraph.android.ui.vault

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.pwgraph.android.core.model.PrivacyMaskConfig
import com.pwgraph.android.core.model.PrivacyMaskFields
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.categoryAccentColor

@Composable
internal fun CategoryManagerBottomSheet(
    snap: VaultSnapshot,
    orderedSlots: List<String>,
    onDismiss: () -> Unit,
    onCreateCategory: () -> Unit,
    onRenameCategory: (String) -> Unit,
    onDeleteCategory: (String) -> Unit,
    onSaveOrder: (List<String>, Int?) -> Unit,
) {
    val slots = remember(orderedSlots) { mutableStateListOf<String>().apply { addAll(orderedSlots) } }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val rowHeightPx = with(LocalDensity.current) { 52.dp.toPx() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 620.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "分组管理与排序",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onCreateCategory) { Text("+ 新建分组") }
                    }
                    Text(
                        "长按任意一行上下拖动即可换位；含「未分类」锚点；删除分组绝不删除任何账号。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    slots.forEach { key ->
                        val isUncat = key == "__uncat__"
                        val label = if (isUncat) "未分类（系统兜底）" else key
                        val dragging = draggingKey == key
                        Surface(
                            color = if (dragging) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(PwRadius.sm),
                            shadowElevation = if (dragging) 8.dp else 0.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .zIndex(if (dragging) 1f else 0f)
                                .graphicsLayer { translationY = if (dragging) dragOffset else 0f },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pointerInput(key, slots.size) {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = {
                                                draggingKey = key
                                                dragOffset = 0f
                                            },
                                            onDragEnd = {
                                                draggingKey = null
                                                dragOffset = 0f
                                            },
                                            onDragCancel = {
                                                draggingKey = null
                                                dragOffset = 0f
                                            },
                                            onDrag = { change, amount ->
                                                change.consume()
                                                dragOffset += amount.y
                                                val cur = slots.indexOf(key)
                                                if (cur >= 0) {
                                                    if (dragOffset > rowHeightPx * 0.6f && cur < slots.lastIndex) {
                                                        val item = slots.removeAt(cur)
                                                        slots.add(cur + 1, item)
                                                        dragOffset -= rowHeightPx
                                                    } else if (dragOffset < -rowHeightPx * 0.6f && cur > 0) {
                                                        val item = slots.removeAt(cur)
                                                        slots.add(cur - 1, item)
                                                        dragOffset += rowHeightPx
                                                    }
                                                }
                                            },
                                        )
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("≡", fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(10.dp))
                                Text(label, modifier = Modifier.weight(1f), fontWeight = if (isUncat) FontWeight.Normal else FontWeight.Medium)
                                if (!isUncat) {
                                    IconButton(onClick = { onRenameCategory(key) }) {
                                        Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp))
                                    }
                                    IconButton(onClick = { onDeleteCategory(key) }) {
                                        Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = {
                            val uncatIdx = slots.indexOf("__uncat__").takeIf { it >= 0 }
                            val named = slots.filter { it != "__uncat__" }
                            onSaveOrder(named, uncatIdx)
                            onDismiss()
                        },
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("保存分组顺序") }
                    Spacer(Modifier.height(PwSpacing.lg))
                }
            }
        }
    }
}

@Composable
internal fun CategoryNameDialog(
    title: String,
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(60) },
                label = { Text("分组名称（≤60 字）") },
                singleLine = true,
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name.trim()) },
                enabled = name.trim().isNotEmpty() && name.trim() != "未分类",
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BatchMoveCategorySheet(
    categories: List<String>,
    selectedCount: Int,
    onDismiss: () -> Unit,
    onSelectCategory: (String) -> Unit,
) {
    var customCat by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.md),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("批量调整 $selectedCount 个账号的分组", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = customCat,
                    onValueChange = { customCat = it },
                    label = { Text("输入新分组名并移入") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { onSelectCategory(customCat.trim()) },
                    enabled = customCat.trim().isNotEmpty(),
                ) { Text("移入") }
            }
            OutlinedButton(
                onClick = { onSelectCategory("") },
                shape = RoundedCornerShape(PwRadius.pill),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("归回「未分类」")
            }
            categories.forEach { cat ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(PwRadius.sm),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectCategory(cat) },
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(categoryAccentColor(cat)))
                        Spacer(Modifier.width(10.dp))
                        Text(cat, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Spacer(Modifier.height(PwSpacing.lg))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PrivacyMaskConfigSheet(
    current: PrivacyMaskConfig,
    onDismiss: () -> Unit,
    onSave: (PrivacyMaskConfig) -> Unit,
) {
    var defaultOn by remember(current) { mutableStateOf(current.defaultOn) }
    var username by remember(current) { mutableStateOf(current.fields.username) }
    var identities by remember(current) { mutableStateOf(current.fields.identities) }
    var url by remember(current) { mutableStateOf(current.fields.url) }
    var platform by remember(current) { mutableStateOf(current.fields.platform) }
    var category by remember(current) { mutableStateOf(current.fields.category) }

    val anySelected = username || identities || url || platform || category

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("隐私小眼睛毛玻璃遮罩配置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("解锁后默认开启遮罩", modifier = Modifier.weight(1f))
                Switch(checked = defaultOn, onCheckedChange = { defaultOn = it })
            }
            HorizontalDivider()
            MaskFieldCheckRow("账号 / 用户名", username) { username = it }
            MaskFieldCheckRow("绑定手机 / 邮箱", identities) { identities = it }
            MaskFieldCheckRow("网址域名", url) { url = it }
            MaskFieldCheckRow("平台名与图标（默认不遮蔽）", platform) { platform = it }
            MaskFieldCheckRow("分类名称（默认不遮蔽）", category) { category = it }

            Button(
                onClick = {
                    onSave(
                        PrivacyMaskConfig(
                            defaultOn = defaultOn,
                            fields = PrivacyMaskFields(username, identities, url, platform, category),
                        ),
                    )
                },
                enabled = anySelected,
                shape = RoundedCornerShape(PwRadius.pill),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (anySelected) "加密保存配置" else "请至少勾选一项")
            }
            Spacer(Modifier.height(PwSpacing.lg))
        }
    }
}

@Composable
private fun MaskFieldCheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PwRadius.xs))
            .clickable { onChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
