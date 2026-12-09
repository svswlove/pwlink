// 职责：实现「身份簿」视图，按邮箱/手机/他人号/闲置号筛选管理全部身份，点开任意身份一键拉出「全量换绑清单」，并支持长按弹出触屏底部操作面板。
// 设计初心：用 Material You 圆润搜索药丸、胶囊筛选行与高辨识「他人身份」警示卡片提升换号换绑排查体验，点击关联平台直接唤起全局账号详情弹窗。
// 数据源与口径：使用 VaultSnapshot.identities 与 links；支持身份增删改及向账号详情与图谱跳转。
// 上下游调用关系：作为主 Tab AppTab.IDENTITIES 在 PwGraphApp 中渲染。

package com.pwgraph.android.ui.identity

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.ui.IdentityFilterMode
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.PwEmptyState
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.theme.MaskedSensitiveText
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.pressScale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun IdentitiesScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val snap = vm.snapshot ?: return
    val haptic = LocalHapticFeedback.current
    var query by remember { mutableStateOf("") }
    var selectedIdentity by remember { mutableStateOf<IdentityItem?>(null) }
    var longPressedIdentity by remember { mutableStateOf<IdentityItem?>(null) }
    var editingIdentity by remember { mutableStateOf<IdentityItem?>(null) }
    var showEditor by remember { mutableStateOf(false) }

    val linksByIdent = remember(snap.links) {
        snap.links.groupBy { it.identityId }.mapValues { (_, list) -> list.map { it.accountId }.toSet() }
    }
    val accMap = remember(snap.accounts) { snap.accounts.associateBy { it.id } }

    val (_, accToIdent) = remember(snap.accounts, snap.identities) {
        VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
    }
    val identHostAccMap = remember(accToIdent) {
        accToIdent.entries.associate { (accId, ident) -> ident.id to accId }
    }

    val filtered = remember(snap.identities, vm.identityFilter, query, linksByIdent) {
        val q = query.trim().lowercase()
        snap.identities.filter { ident ->
            val cnt = linksByIdent[ident.id]?.size ?: 0
            val matchFilter = when (vm.identityFilter) {
                IdentityFilterMode.ALL -> true
                IdentityFilterMode.EMAIL -> ident.kind == "email"
                IdentityFilterMode.PHONE -> ident.kind == "phone"
                IdentityFilterMode.OTHER -> ident.ownership == "other"
                IdentityFilterMode.IDLE -> cnt == 0
            }
            if (!matchFilter) return@filter false
            if (q.isNotEmpty()) {
                val hay = "${ident.value} ${ident.label} ${ident.ownerNote} ${ident.note}".lowercase()
                if (q !in hay) return@filter false
            }
            true
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(PwRadius.pill),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(
                                1.dp,
                                if (query.isNotEmpty()) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PwSpacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(PwSpacing.xs),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (query.isEmpty()) {
                                        Text(
                                            "搜手机号 / 邮箱 / 归属人",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    BasicTextField(
                                        value = query,
                                        onValueChange = { query = it },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                AnimatedVisibility(
                                    visible = query.isNotEmpty(),
                                    enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.8f),
                                    exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.8f),
                                ) {
                                    IconButton(onClick = { query = "" }, modifier = Modifier.size(26.dp)) {
                                        Icon(Icons.Rounded.Close, contentDescription = "清除", modifier = Modifier.size(15.dp))
                                    }
                                }
                            }
                        }

                        PwStatusChip(
                            text = if (vm.privacyMask) "遮蔽" else "明文",
                            icon = if (vm.privacyMask) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            containerColor = if (vm.privacyMask) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            contentColor = if (vm.privacyMask) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = {
                                vm.touchActivity()
                                vm.togglePrivacyMask()
                            },
                        )
                    }

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(IdentityFilterMode.entries) { mode ->
                            FilterChip(
                                selected = vm.identityFilter == mode,
                                onClick = { vm.identityFilter = mode },
                                label = { Text(mode.label) },
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (filtered.isEmpty()) {
                val hasFilter = query.isNotBlank() || vm.identityFilter != IdentityFilterMode.ALL
                PwEmptyState(
                    icon = Icons.Rounded.People,
                    title = if (hasFilter) "没有匹配的手机或邮箱" else "身份簿还是空的",
                    subtitle = if (hasFilter) {
                        "尝试清空搜索词或切换上方筛选分类"
                    } else {
                        "登记常用手机号与邮箱后，销号换绑前可一键拉出所有关联平台清单"
                    },
                    actionLabel = if (hasFilter) "查看全部" else "新建身份",
                    onAction = {
                        if (hasFilter) {
                            query = ""
                            vm.identityFilter = IdentityFilterMode.ALL
                        } else {
                            editingIdentity = null
                            showEditor = true
                        }
                    },
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = PwSpacing.md,
                        end = PwSpacing.md,
                        top = PwSpacing.sm,
                        bottom = 88.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                ) {
                    items(filtered, key = { it.id }) { ident ->
                        val boundAccIds = linksByIdent[ident.id].orEmpty()
                        val hostAccId = identHostAccMap[ident.id]
                        val isOther = ident.ownership == "other"
                        val masked = vm.privacyMask && snap.privacyMaskConfig.fields.identities &&
                            ident.id !in vm.revealedIdentityIds
                        val isRevealedSingle = ident.id in vm.revealedIdentityIds

                        val cardInteraction = remember { MutableInteractionSource() }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateItem(placementSpec = PwMotion.itemPlacementSpring())
                                .pressScale(cardInteraction, pressedScale = 0.985f)
                                .clip(RoundedCornerShape(PwRadius.lg))
                                .combinedClickable(
                                    interactionSource = cardInteraction,
                                    indication = LocalIndication.current,
                                    onClick = { selectedIdentity = ident },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        longPressedIdentity = ident
                                    },
                                ),
                            shape = RoundedCornerShape(PwRadius.lg),
                            color = if (isOther) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            tonalElevation = 1.dp,
                            border = BorderStroke(
                                width = if (isOther) 1.5.dp else 1.dp,
                                color = if (isOther) {
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.72f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                                },
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(PwSpacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(PwRadius.md))
                                        .background(
                                            when {
                                                isOther -> MaterialTheme.colorScheme.errorContainer
                                                ident.kind == "phone" -> MaterialTheme.colorScheme.tertiaryContainer
                                                else -> MaterialTheme.colorScheme.secondaryContainer
                                            },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = when (ident.kind) {
                                            "phone" -> Icons.Rounded.PhoneAndroid
                                            "email" -> Icons.Rounded.Email
                                            else -> Icons.Rounded.Person
                                        },
                                        contentDescription = null,
                                        tint = when {
                                            isOther -> MaterialTheme.colorScheme.error
                                            ident.kind == "phone" -> MaterialTheme.colorScheme.tertiary
                                            else -> MaterialTheme.colorScheme.secondary
                                        },
                                    )
                                }
                                Spacer(Modifier.width(PwSpacing.md))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        MaskedSensitiveText(
                                            text = ident.value,
                                            masked = masked,
                                            placeholder = "${if (ident.kind == "phone") "手机" else "邮箱"} #${ident.id}",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (isOther) {
                                            PwStatusChip(
                                                text = "他人:${ident.ownerNote.ifEmpty { "代绑" }}",
                                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                                contentColor = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                    val sub = buildString {
                                        if (ident.label.isNotEmpty() && !masked) append("${ident.label} · ")
                                        append("已绑定 ${boundAccIds.size} 个平台")
                                        if (hostAccId != null) append(" · 原生主邮箱")
                                        if (boundAccIds.isEmpty()) append(" · 闲置")
                                    }
                                    Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (vm.privacyMask) {
                                    IconButton(onClick = { vm.toggleRevealIdentity(ident.id) }) {
                                        Icon(
                                            if (isRevealedSingle) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                            contentDescription = "单条点亮",
                                            tint = if (isRevealedSingle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = {
                editingIdentity = null
                showEditor = true
            },
            shape = RoundedCornerShape(PwRadius.lg),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(PwSpacing.lg),
        ) {
            Icon(Icons.Rounded.Add, contentDescription = "新建身份")
        }
    }

    // 点开任意手机/邮箱 -> 全量换绑清单 Bottom Sheet
    if (selectedIdentity != null) {
        val ident = selectedIdentity!!
        val boundAccs = linksByIdent[ident.id].orEmpty().mapNotNull { accMap[it] }
        val hostAcc = identHostAccMap[ident.id]?.let { accMap[it] }

        ModalBottomSheet(onDismissRequest = { selectedIdentity = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(ident.value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        if (ident.label.isNotEmpty()) {
                            Text(ident.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(onClick = {
                        selectedIdentity = null
                        vm.jumpToIdentityInGraph(ident.id)
                    }) { Icon(Icons.Rounded.Hub, contentDescription = "图谱中查看") }
                    IconButton(onClick = {
                        editingIdentity = ident
                        selectedIdentity = null
                        showEditor = true
                    }) { Icon(Icons.Rounded.Edit, contentDescription = "编辑身份") }
                }

                if (hostAcc != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(PwRadius.md),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedIdentity = null
                                onOpenAccountDetail(hostAcc.id)
                            },
                    ) {
                        Text(
                            text = "原生主邮箱账号：${hostAcc.platform}（${hostAcc.username}）· 点击进入主号详情",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(PwSpacing.md),
                        )
                    }
                }

                Text(
                    "已绑定的平台（${boundAccs.size} 个）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )

                if (boundAccs.isEmpty()) {
                    Text(
                        "该身份暂未绑定任何平台，可安全销户或闲置保留。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    boundAccs.forEach { acc ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(PwRadius.md),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedIdentity = null
                                    onOpenAccountDetail(acc.id)
                                },
                        ) {
                            Row(modifier = Modifier.padding(PwSpacing.md), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(acc.platform, fontWeight = FontWeight.SemiBold)
                                    if (acc.username.isNotBlank()) {
                                        Text(acc.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Icon(Icons.Rounded.ChevronRight, contentDescription = "去换绑", modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(PwSpacing.lg))
            }
        }
    }

    // 长按身份弹出手机端底部操作面板
    if (longPressedIdentity != null) {
        val ident = longPressedIdentity!!
        ModalBottomSheet(onDismissRequest = { longPressedIdentity = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.md),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("身份操作：${ident.value}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        longPressedIdentity = null
                        selectedIdentity = ident
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("查看全量换绑清单", modifier = Modifier.weight(1f)) }
                TextButton(
                    onClick = {
                        longPressedIdentity = null
                        vm.jumpToIdentityInGraph(ident.id)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("在关系图谱中定位", modifier = Modifier.weight(1f)) }
                TextButton(
                    onClick = {
                        editingIdentity = ident
                        longPressedIdentity = null
                        showEditor = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("编辑身份", modifier = Modifier.weight(1f)) }
                TextButton(
                    onClick = {
                        longPressedIdentity = null
                        vm.deleteIdentity(ident.id)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("删除身份", modifier = Modifier.weight(1f)) }
                Spacer(Modifier.height(PwSpacing.lg))
            }
        }
    }

    if (showEditor) {
        IdentityEditorDialog(
            editing = editingIdentity,
            onDismiss = { showEditor = false },
            onSave = { draft ->
                showEditor = false
                vm.saveIdentity(draft)
            },
        )
    }
}

@Composable
private fun IdentityEditorDialog(
    editing: IdentityItem?,
    onDismiss: () -> Unit,
    onSave: (IdentityDraft) -> Unit,
) {
    var kind by remember(editing) { mutableStateOf(editing?.kind ?: "email") }
    var value by remember(editing) { mutableStateOf(editing?.value.orEmpty()) }
    var label by remember(editing) { mutableStateOf(editing?.label.orEmpty()) }
    var isOther by remember(editing) { mutableStateOf(editing?.ownership == "other") }
    var ownerNote by remember(editing) { mutableStateOf(editing?.ownerNote.orEmpty()) }
    var note by remember(editing) { mutableStateOf(editing?.note.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing == null) "新建身份（手机 / 邮箱）" else "编辑身份") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("email" to "邮箱", "phone" to "手机", "other" to "其他").forEach { (k, lbl) ->
                        FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(lbl) })
                    }
                }
                OutlinedTextField(value, { value = it }, label = { Text("完整邮箱或手机号 *") }, singleLine = true)
                OutlinedTextField(label, { label = it }, label = { Text("简称标签（≤6 字图谱优先展示）") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = isOther, onCheckedChange = { isOther = it })
                    Text("标记为「他人身份」（图谱以红虚线框警示）")
                }
                if (isOther) {
                    OutlinedTextField(ownerNote, { ownerNote = it }, label = { Text("归属人说明（如 家人/同事）") }, singleLine = true)
                }
                OutlinedTextField(note, { note = it }, label = { Text("备注") })
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        IdentityDraft(
                            id = editing?.id,
                            kind = kind,
                            value = value,
                            label = label,
                            ownership = if (isOther) "other" else "self",
                            ownerNote = ownerNote,
                            note = note,
                        ),
                    )
                },
                enabled = value.trim().isNotEmpty(),
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
