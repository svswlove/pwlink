// 职责：实现「身份簿」视图，按邮箱/手机/他人号/闲置号筛选管理全部身份，点开任意身份一键拉出「全量换绑清单」，并支持长按弹出触屏底部操作面板。
// 设计初心：解决换手机号、销户、换主邮箱前不知绑过多少平台的痛点，且在界面中醒目标注他人代绑身份。
// 数据源与口径：使用 VaultSnapshot.identities 与 links；支持身份增删改及向账号详情与图谱跳转。
// 上下游调用关系：作为主 Tab IDENTITIES 在 PwGraphApp 中渲染。

package com.pwgraph.android.ui.identity

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.ui.AppTab
import com.pwgraph.android.ui.IdentityFilterMode
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.theme.MaskedSensitiveText
import com.pwgraph.android.ui.vault.AccountDetailBottomSheet
import com.pwgraph.android.ui.vault.AccountEditorDialog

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
    // 身份页内直接弹账号详情，不跳回首页
    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAcc by remember { mutableStateOf<AccountSummary?>(null) }
    var showEditor2 by remember { mutableStateOf(false) }

    val linksByIdent = remember(snap.links) {
        snap.links.groupBy { it.identityId }.mapValues { (_, list) -> list.map { it.accountId }.toSet() }
    }
    val accMap = remember(snap.accounts) { snap.accounts.associateBy { it.id } }

    // 含原生邮箱主账号自持平台统计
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("搜手机号 / 邮箱 / 归属人") },
                        leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { vm.togglePrivacyMask() }) {
                        Icon(
                            if (vm.privacyMask) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = "隐私小眼睛",
                        )
                    }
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

            HorizontalDivider()

            if (filtered.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("没有匹配的手机或邮箱身份", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 84.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered, key = { it.id }) { ident ->
                        val boundAccIds = linksByIdent[ident.id].orEmpty()
                        val hostAccId = identHostAccMap[ident.id]
                        val isOther = ident.ownership == "other"
                        val masked = vm.privacyMask && snap.privacyMaskConfig.fields.identities &&
                            ident.id !in vm.revealedIdentityIds
                        val isRevealedSingle = ident.id in vm.revealedIdentityIds

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .then(
                                    if (isOther) Modifier.border(1.5.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(14.dp))
                                    else Modifier,
                                )
                                .combinedClickable(
                                    onClick = { selectedIdentity = ident },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        longPressedIdentity = ident
                                    },
                                ),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            when {
                                                isOther -> MaterialTheme.colorScheme.errorContainer
                                                ident.kind == "phone" -> Color(0xFFFFF3DC)
                                                else -> Color(0xFFE6F7EE)
                                            },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = when (ident.kind) {
                                            "phone" -> Icons.Default.PhoneAndroid
                                            "email" -> Icons.Default.Email
                                            else -> Icons.Default.Person
                                        },
                                        contentDescription = null,
                                        tint = when {
                                            isOther -> MaterialTheme.colorScheme.error
                                            ident.kind == "phone" -> Color(0xFFD97706)
                                            else -> Color(0xFF16A34A)
                                        },
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        MaskedSensitiveText(
                                            text = ident.value,
                                            masked = masked,
                                            placeholder = "${if (ident.kind == "phone") "手机" else "邮箱"} #${ident.id}",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        )
                                        if (isOther) {
                                            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(6.dp)) {
                                                Text(
                                                    text = "他人:${ident.ownerNote.ifEmpty { "代绑" }}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }
                                    val sub = buildString {
                                        if (ident.label.isNotEmpty() && !masked) append("${ident.label} · ")
                                        append("已绑定 ${boundAccIds.size} 个平台")
                                        if (hostAccId != null) append(" · 已合并原生主邮箱")
                                        if (boundAccIds.isEmpty()) append(" · 闲置")
                                    }
                                    Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { vm.toggleRevealIdentity(ident.id) }) {
                                    Icon(
                                        if (isRevealedSingle) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                        contentDescription = "单条点亮",
                                    )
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
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
        ) {
            Icon(Icons.Default.Add, contentDescription = "新建身份")
        }
    }

    // 点开任意手机/邮箱 -> 一键拉出「全量换绑清单」Bottom Sheet
    if (selectedIdentity != null) {
        val ident = selectedIdentity!!
        val boundAccs = linksByIdent[ident.id].orEmpty().mapNotNull { accMap[it] }
        val hostAcc = identHostAccMap[ident.id]?.let { accMap[it] }

        ModalBottomSheet(onDismissRequest = { selectedIdentity = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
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
                    }) { Icon(Icons.Default.Hub, contentDescription = "图谱中查看") }
                    IconButton(onClick = {
                        editingIdentity = ident
                        selectedIdentity = null
                        showEditor = true
                    }) { Icon(Icons.Default.Edit, contentDescription = "编辑身份") }
                }

                if (hostAcc != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedIdentity = null
                                detailAccountId = hostAcc.id
                            },
                    ) {
                        Text(
                            text = "原生主邮箱账号：${hostAcc.platform}（${hostAcc.username}）· 点击进入主号详情",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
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
                    Text("该身份暂未绑定任何平台，可安全销户或闲置保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    boundAccs.forEach { acc ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedIdentity = null
                                    detailAccountId = acc.id
                                },
                        ) {
                            Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(acc.platform, fontWeight = FontWeight.SemiBold)
                                    if (acc.username.isNotBlank()) {
                                        Text(acc.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                // 不提供「解绑」：误删旧绑定后，想再绑新号码往往要先验旧号码，一删就死锁。
                                // 换绑统一走「点开账号改绑定」，旧值被新值替换而不是消失。
                                Icon(Icons.Default.ChevronRight, contentDescription = "去换绑", modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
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
                    .padding(horizontal = 20.dp, vertical = 12.dp),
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
                Spacer(Modifier.height(16.dp))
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

    // 身份页内的账号详情弹窗（不切 Tab，关掉回到身份页）
    val detailAcc = detailAccountId?.let { id -> snap.accounts.find { it.id == id } }
    if (detailAcc != null) {
        AccountDetailBottomSheet(
            account = detailAcc,
            snap = snap,
            vm = vm,
            onDismiss = { detailAccountId = null },
            onEdit = {
                detailAccountId = null
                editingAcc = detailAcc
                showEditor = true
            },
            onLocateInGraph = {
                vm.graphSelectedNodeId = "a${detailAcc.id}"
                vm.activeTab = AppTab.GRAPH
                detailAccountId = null
            },
            onOpenOtherAccount = { target -> detailAccountId = target },
            onDelete = {
                detailAccountId = null
                vm.deleteAccount(detailAcc.id)
            },
        )
    }

    if (showEditor2 && editingAcc != null) {
        AccountEditorDialog(
            editing = editingAcc,
            defaultCategory = editingAcc?.category.orEmpty(),
            snap = snap,
            vm = vm,
            onDismiss = { showEditor2 = false },
            onSaved = { newId ->
                showEditor2 = false
                detailAccountId = newId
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
