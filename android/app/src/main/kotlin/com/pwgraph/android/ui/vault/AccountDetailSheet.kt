// 职责：实现账号详情 Bottom Sheet（明文密码三色高亮、2FA 环形倒计时、备用验证码、自定义字段、绑定的身份与原生主邮箱下游列表、15 条历史记录、换绑/改密弹窗与备用码批量导入弹窗）。
// 设计初心：集中呈现单账号完整凭据与安全上下文，并通过 SensitiveSurfaceGuard 确保明文露出期间强制开启 FLAG_SECURE。
// 数据源与口径：实时向 PwGraphViewModel.loadAccountDetails 请求解密明细，修改/删除均写回本地加密库。
// 上下游调用关系：由全局唯一宿主 AccountSheetHost（挂载于 PwGraphApp）弹出展示。

package com.pwgraph.android.ui.vault

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.RecoveryCodes
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.CredentialUpdateRequest
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.TotpCodeResult
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.ui.AccountFullDetail
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.ConfirmAlertDialog
import com.pwgraph.android.ui.common.PasswordGeneratorPanel
import com.pwgraph.android.ui.common.PwCountdownRing
import com.pwgraph.android.ui.common.SensitiveSurfaceGuard
import com.pwgraph.android.ui.theme.ColoredPasswordText
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.avatarColor
import com.pwgraph.android.ui.theme.avatarShortText
import com.pwgraph.android.ui.theme.categoryAccentColor
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountDetailBottomSheet(
    account: AccountSummary,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onLocateInGraph: () -> Unit,
    onOpenOtherAccount: (Long) -> Unit,
    onDelete: () -> Unit,
    onBackToOrigin: (() -> Unit)? = null,
) {
    var detail by remember(account.id) { mutableStateOf<AccountFullDetail?>(null) }
    var showPassword by remember(account.id) { mutableStateOf(false) }
    var showTotpCode by remember(account.id) { mutableStateOf(false) }
    var totpResult by remember(account.id) { mutableStateOf<TotpCodeResult?>(null) }
    var showHistory by remember(account.id) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    var detailReloadSeq by remember(account.id) { mutableIntStateOf(0) }
    var showAllRecoveryCodes by remember(account.id) { mutableStateOf(false) }
    var rcListExpanded by remember(account.id) { mutableStateOf(false) }
    var confirmDelRecoveryCode by remember(account.id) { mutableStateOf<String?>(null) }
    var updateCredInitialKind by remember(account.id) { mutableStateOf<String?>(null) }
    var showRecoveryCodesDialog by remember(account.id) { mutableStateOf(false) }
    var copiedPw by remember(account.id) { mutableStateOf(false) }
    var copiedTotp by remember(account.id) { mutableStateOf(false) }

    SensitiveSurfaceGuard(showPassword || showTotpCode || showAllRecoveryCodes, vm)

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

    LaunchedEffect(
        account.id,
        account.updatedAt,
        account.historyCount,
        account.recoveryCodesCount,
        detailReloadSeq,
    ) {
        detail = vm.loadAccountDetails(account.id)
    }

    LaunchedEffect(confirmDelRecoveryCode) {
        if (confirmDelRecoveryCode != null) {
            delay(3000L)
            confirmDelRecoveryCode = null
        }
    }

    val totpMeta = remember(detail?.totpSecret) {
        val sec = detail?.totpSecret.orEmpty()
        if (sec.isEmpty()) null else runCatching { TotpEngine.parseTotpSecret(sec) }.getOrNull()
    }
    LaunchedEffect(totpMeta) {
        if (totpMeta == null) {
            totpResult = null
            return@LaunchedEffect
        }
        while (true) {
            totpResult = runCatching { TotpEngine.generateTotpFromMeta(totpMeta) }.getOrNull()
            delay(1000L)
        }
    }

    val boundIdentities = remember(snap.links, snap.identities, account.id) {
        val ids = snap.links.filter { it.accountId == account.id }.map { it.identityId }.toSet()
        snap.identities.filter { it.id in ids }
    }

    val (_, accToIdent) = remember(snap.accounts, snap.identities) {
        VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
    }
    val mirroredIdent = accToIdent[account.id]
    val downstreamAccounts = remember(mirroredIdent, snap.links, snap.accounts) {
        if (mirroredIdent == null) emptyList()
        else {
            val downIds = snap.links.filter { it.identityId == mirroredIdent.id }.map { it.accountId }.toSet()
            snap.accounts.filter { it.id in downIds && it.id != account.id }
        }
    }

    val health = snap.audit.accountHealth[account.id]

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(PwSpacing.md),
        ) {
            if (onBackToOrigin != null) {
                TextButton(
                    onClick = onBackToOrigin,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("返回上一页")
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(PwRadius.md))
                        .background(avatarColor(account.platform)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(avatarShortText(account.platform), color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(PwSpacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.platform, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    if (account.category.isNotBlank()) {
                        Text(
                            account.category,
                            style = MaterialTheme.typography.labelMedium,
                            color = categoryAccentColor(account.category),
                        )
                    }
                }
                IconButton(onClick = { vm.togglePinAccount(account.id, !account.pinned) }) {
                    Icon(
                        imageVector = if (account.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        contentDescription = if (account.pinned) "取消置顶" else "置顶",
                        tint = if (account.pinned) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onLocateInGraph) {
                    Icon(Icons.Rounded.Hub, contentDescription = "在关系图谱中定位")
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = "编辑")
                }
                Box {
                    IconButton(onClick = { moreMenuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "更多操作")
                    }
                    DropdownMenu(expanded = moreMenuOpen, onDismissRequest = { moreMenuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("删除这个账号…", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                moreMenuOpen = false
                                confirmDelete = true
                            },
                        )
                    }
                }
            }

            if (health != null && health.issues.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.78f),
                    shape = RoundedCornerShape(PwRadius.md),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val tags = health.issues.map {
                        when (it) {
                            "reused" -> "⚠ 与其他 ${health.reusedCount - 1} 个账号共用密码"
                            "weak" -> "弱密码"
                            "missing_pw" -> "未设置密码"
                            "no_identity" -> "孤岛账号（未绑手机/邮箱）"
                            "other_identity" -> "绑定他人手机/邮箱"
                            "stale" -> "超过 365 天未改密"
                            else -> it
                        }
                    }
                    Text(
                        text = tags.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(PwSpacing.md),
                    )
                }
            }

            if (account.username.isNotBlank()) {
                DetailCopyRow(
                    label = "账号 / 用户名",
                    value = account.username,
                    onCopy = { vm.copySensitiveText("账号名", account.username) },
                )
            }

            // 密码行（字母/数字/符号三色高亮 + 安全剪贴板 + 平滑切换）
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(PwRadius.md),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(PwSpacing.md), verticalArrangement = Arrangement.spacedBy(PwSpacing.xs)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("密码", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        detail?.eval?.let { ev ->
                            if (ev.score > 0) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "强度 ${ev.score}/4 (${ev.entropy} bits)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (ev.score <= 2) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = { updateCredInitialKind = "password" },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text("更新", style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = { showPassword = !showPassword }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示/隐藏密码",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                copiedPw = true
                                vm.copySensitiveText("密码", detail?.password.orEmpty())
                            },
                            enabled = !detail?.password.isNullOrEmpty(),
                            modifier = Modifier.size(32.dp),
                        ) {
                            AnimatedContent(
                                targetState = copiedPw,
                                transitionSpec = {
                                    (fadeIn(tween(150)) + scaleIn(initialScale = 0.7f)) togetherWith fadeOut(tween(120))
                                },
                                label = "detail_pw_copy_icon",
                            ) { ok ->
                                Icon(
                                    imageVector = if (ok) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = "复制密码",
                                    tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                    val pw = detail?.password.orEmpty()
                    AnimatedContent(
                        targetState = Pair(pw.isEmpty(), showPassword),
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                        label = "detail_pw_visibility",
                    ) { (empty, revealed) ->
                        when {
                            empty -> Text("未设置密码", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            revealed -> ColoredPasswordText(password = pw, darkTheme = vm.darkTheme)
                            else -> Text("••••••••••••", fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }

            // 2FA 实时验证码（带环形倒计时 + 3位3位分段）
            if (totpResult != null) {
                val res = totpResult!!
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(PwRadius.md),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(PwSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PwSpacing.md),
                    ) {
                        PwCountdownRing(
                            remaining = res.remaining,
                            period = res.period,
                            size = 44.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("2FA 动态口令", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                            AnimatedContent(
                                targetState = Pair(showTotpCode, res.code),
                                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(130)) },
                                label = "detail_totp_code",
                            ) { (vis, code) ->
                                val formatted = if (vis) {
                                    if (code.length == 6) "${code.take(3)} ${code.drop(3)}" else code
                                } else {
                                    "••• •••"
                                }
                                Text(
                                    text = formatted,
                                    style = MaterialTheme.typography.headlineSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontFeatureSettings = "tnum",
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                        IconButton(onClick = { showTotpCode = !showTotpCode }) {
                            Icon(if (showTotpCode) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                        }
                        IconButton(onClick = {
                            copiedTotp = true
                            vm.copySensitiveText("2FA 验证码", res.code)
                        }) {
                            AnimatedContent(
                                targetState = copiedTotp,
                                transitionSpec = {
                                    (fadeIn(tween(150)) + scaleIn(initialScale = 0.7f)) togetherWith fadeOut(tween(120))
                                },
                                label = "detail_totp_copy_icon",
                            ) { ok ->
                                Icon(
                                    imageVector = if (ok) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = "复制验证码",
                                    tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }

            // 2FA 备用验证码
            val rcList = detail?.recoveryCodes.orEmpty()
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(PwRadius.md),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(PwSpacing.md), verticalArrangement = Arrangement.spacedBy(PwSpacing.xs)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (rcList.isEmpty()) "备用验证码" else "备用验证码 (${rcList.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (rcList.isNotEmpty()) {
                            TextButton(
                                onClick = { showAllRecoveryCodes = !showAllRecoveryCodes },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    if (showAllRecoveryCodes) "隐藏全部" else "显示全部",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        TextButton(
                            onClick = { showRecoveryCodesDialog = true },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text("+ 导入/管理", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (rcList.isEmpty()) {
                        Text(
                            text = "粘贴平台给的一次性备用验证码，自动拆分为单条，用完可一键删除",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val shownCodes = if (showAllRecoveryCodes || rcListExpanded) rcList else rcList.take(1)
                        shownCodes.forEach { code ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (showAllRecoveryCodes) code else "•".repeat(code.length.coerceAtMost(16)),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = { vm.copySensitiveText("备用验证码", code) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Rounded.ContentCopy,
                                        contentDescription = "复制",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                val confirming = confirmDelRecoveryCode == code
                                TextButton(
                                    onClick = {
                                        if (confirming) {
                                            confirmDelRecoveryCode = null
                                            vm.saveRecoveryCodes(
                                                account.id,
                                                rcList - code,
                                                "已删除该条备用验证码",
                                            ) { detailReloadSeq++ }
                                        } else {
                                            confirmDelRecoveryCode = code
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) {
                                    Text(
                                        text = if (confirming) "确认删" else "删除",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (confirming) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                        if (rcList.size > 1) {
                            TextButton(
                                onClick = { rcListExpanded = !rcListExpanded },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                            ) {
                                Text(
                                    if (rcListExpanded) "收起列表" else "展开全部 ${rcList.size} 条",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            // 自定义字段
            val customFields = detail?.customFields.orEmpty()
            if (customFields.isNotEmpty()) {
                Text("自定义字段", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                customFields.forEach { cf ->
                    var revealed by remember(cf.label, cf.value) { mutableStateOf(!cf.secret) }
                    DetailCopyRow(
                        label = cf.label,
                        value = if (revealed) cf.value else "••••••••",
                        onCopy = { vm.copySensitiveText(cf.label, cf.value) },
                        extraAction = if (cf.secret) {
                            {
                                IconButton(onClick = { revealed = !revealed }, modifier = Modifier.size(32.dp)) {
                                    Icon(if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, Modifier.size(18.dp))
                                }
                            }
                        } else null,
                    )
                }
            }

            // 绑定的身份（手机/邮箱）
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "绑定的手机 / 邮箱 (${boundIdentities.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        updateCredInitialKind = when {
                            boundIdentities.any { it.kind == "email" } -> "email"
                            boundIdentities.any { it.kind == "phone" } -> "phone"
                            else -> "email"
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text("更新/换绑", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (boundIdentities.isEmpty()) {
                Text(
                    text = "暂未绑定邮箱或手机号",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            boundIdentities.forEach { ident ->
                val isOther = ident.ownership == "other"
                Surface(
                    color = if (isOther) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(PwRadius.sm),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            vm.jumpToIdentityInGraph(ident.id)
                        },
                ) {
                    Row(modifier = Modifier.padding(PwSpacing.md), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${if (ident.kind == "phone") "手机" else "邮箱"}：${ident.value}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        if (isOther) {
                            Text("他人:${ident.ownerNote.ifEmpty { "代绑" }}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }

            if (downstreamAccounts.isNotEmpty()) {
                Text(
                    "使用此邮箱绑定的全部下游平台 (${downstreamAccounts.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                downstreamAccounts.forEach { da ->
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(PwRadius.sm),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenOtherAccount(da.id) },
                    ) {
                        Row(modifier = Modifier.padding(PwSpacing.md), verticalAlignment = Alignment.CenterVertically) {
                            Text(da.platform, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(da.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            if (account.url.isNotBlank()) {
                DetailCopyRow(
                    label = "网址",
                    value = account.url,
                    onCopy = { vm.copySensitiveText("网址", account.url) },
                )
            }
            if (account.note.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(PwRadius.sm),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(PwSpacing.md), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("备注", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(account.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }

            // 账号历史记录
            val hist = detail?.history.orEmpty()
            if (hist.isNotEmpty()) {
                OutlinedButton(
                    onClick = { showHistory = !showHistory },
                    shape = RoundedCornerShape(PwRadius.pill),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (showHistory) "收起账号历史记录 (${hist.size})" else "查看账号历史记录 (${hist.size})")
                }
                AnimatedVisibility(
                    visible = showHistory,
                    enter = PwMotion.expandVerticallySmooth(),
                    exit = PwMotion.shrinkVerticallySmooth(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        hist.forEach { item ->
                            val kindLabel = when (item.kind) {
                                "email" -> "邮箱"
                                "phone" -> "手机"
                                else -> "密码"
                            }
                            val kindColor = when (item.kind) {
                                "email" -> MaterialTheme.colorScheme.primary
                                "phone" -> MaterialTheme.colorScheme.secondary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(PwRadius.sm),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Surface(
                                        color = kindColor.copy(alpha = 0.14f),
                                        shape = RoundedCornerShape(PwRadius.xs),
                                    ) {
                                        Text(
                                            text = kindLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = kindColor,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.value,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontFamily = if (item.kind == "password") FontFamily.Monospace else null,
                                        )
                                        val meta = buildString {
                                            if (item.label.isNotBlank()) append("原标签：${item.label} · ")
                                            append("更换于 ${item.changedAt}")
                                        }
                                        Text(
                                            text = meta,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = { vm.copySensitiveText("历史$kindLabel", item.value) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.ContentCopy,
                                            contentDescription = "复制",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            vm.deleteHistoryEntry(item.id) { detailReloadSeq++ }
                                        },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.Delete,
                                            contentDescription = "删除该条历史",
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Text(
                "附件只在电脑端保存，手机上不显示，也不随同步走（详见「同步与备份」里的同步范围说明）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(PwSpacing.xl))
        }
    }

    val credKind = updateCredInitialKind
    if (credKind != null) {
        UpdateCredentialDialog(
            account = account,
            detail = detail,
            boundIdentities = boundIdentities,
            snap = snap,
            vm = vm,
            initialKind = credKind,
            onDismiss = { updateCredInitialKind = null },
            onDone = {
                updateCredInitialKind = null
                detailReloadSeq++
            },
        )
    }

    if (showRecoveryCodesDialog) {
        RecoveryCodesDialog(
            account = account,
            existingCodes = detail?.recoveryCodes.orEmpty(),
            vm = vm,
            onDismiss = { showRecoveryCodesDialog = false },
            onSaved = {
                showRecoveryCodesDialog = false
                detailReloadSeq++
            },
        )
    }

    if (confirmDelete) {
        ConfirmAlertDialog(
            title = "彻底删除「${account.platform}」？",
            message = "删除后将从加密库中永久抹除该账号、历史密码与关联关系，无法撤销。\n\n" +
                "附件不进回收站，会跟账号一起删掉；回收站里只留账号本身，不包含附件。",
            confirmText = "确认删除",
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
        )
    }
}

@Composable
private fun DetailCopyRow(
    label: String,
    value: String,
    onCopy: () -> Unit,
    extraAction: (@Composable () -> Unit)? = null,
) {
    var copied by remember(value) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1200L)
            copied = false
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(PwRadius.md),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = PwSpacing.md, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium)
            }
            extraAction?.invoke()
            IconButton(
                onClick = {
                    copied = true
                    onCopy()
                },
                modifier = Modifier.size(32.dp),
            ) {
                AnimatedContent(
                    targetState = copied,
                    transitionSpec = {
                        (fadeIn(tween(150)) + scaleIn(initialScale = 0.7f)) togetherWith fadeOut(tween(120))
                    },
                    label = "detail_row_copy_icon",
                ) { ok ->
                    Icon(
                        imageVector = if (ok) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = "复制",
                        tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateCredentialDialog(
    account: AccountSummary,
    detail: AccountFullDetail?,
    boundIdentities: List<IdentityItem>,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    initialKind: String,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val currentPw = detail?.password.orEmpty()

    var kind by remember(initialKind) {
        mutableStateOf(
            when (initialKind) {
                "email" -> "email"
                "phone" -> "phone"
                else -> "password"
            },
        )
    }

    var newPw by remember { mutableStateOf("") }
    var showNewPw by remember { mutableStateOf(false) }
    var showCurPw by remember { mutableStateOf(false) }
    var saveOldPw by remember { mutableStateOf(true) }
    var showGenPanel by remember { mutableStateOf(false) }
    SensitiveSurfaceGuard(showNewPw || showCurPw, vm)

    val boundSameKind = boundIdentities.filter { it.kind == kind }
    var oldIid by remember(kind, boundIdentities) { mutableStateOf(boundSameKind.firstOrNull()?.id) }
    var newValue by remember(kind) { mutableStateOf("") }
    var newLabel by remember(kind) { mutableStateOf("") }
    var saveOldIdent by remember(kind) { mutableStateOf(true) }

    val newPwEval = remember(newPw) { PasswordTools.evaluatePassword(newPw) }
    val boundIds = boundIdentities.map { it.id }.toSet()
    val pickable = snap.identities.filter { it.kind == kind && it.id !in boundIds }
    val canSubmit = if (kind == "password") newPw.isNotEmpty() else newValue.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (kind == "password") "更新「${account.platform}」密码"
                else "换绑${if (kind == "phone") "手机号" else "邮箱"}",
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = kind == "password",
                        onClick = { kind = "password" },
                        label = { Text("更新密码") },
                    )
                    FilterChip(
                        selected = kind == "email",
                        onClick = { kind = "email" },
                        label = { Text("更换邮箱") },
                    )
                    FilterChip(
                        selected = kind == "phone",
                        onClick = { kind = "phone" },
                        label = { Text("更换手机") },
                    )
                }
                HorizontalDivider()

                if (kind == "password") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "当前密码",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = when {
                                currentPw.isEmpty() -> "未设置"
                                showCurPw -> currentPw
                                else -> "••••••••"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        IconButton(
                            onClick = { showCurPw = !showCurPw },
                            enabled = currentPw.isNotEmpty(),
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                if (showCurPw) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示/隐藏当前密码",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    OutlinedTextField(
                        value = newPw,
                        onValueChange = { newPw = it },
                        label = { Text("新密码（强度 ${newPwEval.score}/4）") },
                        singleLine = true,
                        visualTransformation = if (showNewPw) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showNewPw = !showNewPw }) {
                                Icon(
                                    if (showNewPw) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = "显示/隐藏新密码",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(onClick = { showGenPanel = !showGenPanel }) {
                        Icon(Icons.Rounded.Key, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("强密码生成器")
                    }
                    AnimatedVisibility(
                        visible = showGenPanel,
                        enter = PwMotion.expandVerticallySmooth(),
                        exit = PwMotion.shrinkVerticallySmooth(),
                    ) {
                        PasswordGeneratorPanel(initialLength = 18f) { pw ->
                            newPw = pw
                            showNewPw = true
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveOldPw && currentPw.isNotEmpty(),
                            onCheckedChange = { saveOldPw = it },
                            enabled = currentPw.isNotEmpty(),
                        )
                        Text("将旧密码存入账号历史", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text(
                        text = "原绑定（可选替换）",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = oldIid == null,
                            onClick = { oldIid = null },
                            label = { Text("不替换，仅新增") },
                        )
                        boundSameKind.forEach { ident ->
                            FilterChip(
                                selected = oldIid == ident.id,
                                onClick = { oldIid = ident.id },
                                label = { Text(ident.label.ifEmpty { ident.value }) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = newValue,
                        onValueChange = { newValue = it },
                        label = { Text(if (kind == "phone") "新的手机号" else "新的邮箱") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (pickable.isNotEmpty()) {
                        Text(
                            text = "或选择已有身份",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            pickable.take(12).forEach { ident ->
                                AssistChip(
                                    onClick = {
                                        newValue = ident.value
                                        if (newLabel.isBlank()) newLabel = ident.label
                                    },
                                    label = { Text(ident.label.ifEmpty { ident.value }) },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = newLabel,
                        onValueChange = { newLabel = it },
                        label = { Text("标签（可选，便于在身份簿里辨认）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveOldIdent && oldIid != null,
                            onCheckedChange = { saveOldIdent = it },
                            enabled = oldIid != null,
                        )
                        Text(
                            text = if (kind == "phone") "将旧手机号存入账号历史" else "将旧邮箱存入账号历史",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val req = if (kind == "password") {
                        CredentialUpdateRequest(
                            accountId = account.id,
                            kind = "password",
                            newPassword = newPw,
                            saveOldToHistory = saveOldPw && currentPw.isNotEmpty(),
                        )
                    } else {
                        CredentialUpdateRequest(
                            accountId = account.id,
                            kind = kind,
                            oldIdentityId = oldIid,
                            newValue = newValue.trim(),
                            newLabel = newLabel.trim(),
                            saveOldToHistory = saveOldIdent && oldIid != null,
                        )
                    }
                    vm.updateAccountCredential(req) { onDone() }
                },
                enabled = canSubmit,
            ) { Text("确认更新") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecoveryCodesDialog(
    account: AccountSummary,
    existingCodes: List<String>,
    vm: PwGraphViewModel,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    SensitiveSurfaceGuard(true, vm)
    var raw by remember { mutableStateOf("") }
    var chunkChoice by remember { mutableIntStateOf(0) }
    var customLen by remember { mutableStateOf("") }
    var appendMode by remember(existingCodes) { mutableStateOf(existingCodes.isNotEmpty()) }
    var excludedCodes by remember { mutableStateOf(emptySet<String>()) }

    val customParsed = customLen.toIntOrNull()
    val effectiveChunk = if (customParsed != null && customParsed in 4..32) customParsed else chunkChoice
    val parsed = remember(raw, effectiveChunk) { RecoveryCodes.parse(raw, effectiveChunk) }
    val preview = parsed.codes.filter { it !in excludedCodes }
    val finalCodes = if (appendMode) RecoveryCodes.normalizeList(existingCodes + preview) else preview

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("备用验证码「${account.platform}」") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "把平台给的备用码整段粘贴进来，会自动拆成一条一条；粘连在一起也会按位宽切开。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = raw,
                    onValueChange = {
                        raw = it
                        excludedCodes = emptySet()
                    },
                    label = { Text("粘贴备用验证码") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 90.dp),
                )
                Text("切分方式", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = customParsed == null && chunkChoice == 0,
                        onClick = {
                            chunkChoice = 0
                            customLen = ""
                        },
                        label = { Text("自动识别") },
                    )
                    listOf(6, 8, 10).forEach { n ->
                        FilterChip(
                            selected = customParsed == null && chunkChoice == n,
                            onClick = {
                                chunkChoice = n
                                customLen = ""
                            },
                            label = { Text("$n 位") },
                        )
                    }
                }
                OutlinedTextField(
                    value = customLen,
                    onValueChange = { s -> customLen = s.filter { it.isDigit() }.take(2) },
                    label = { Text("自定义位宽（4–32，留空则用上面的选择）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val hint = buildString {
                    append("识别到 ${preview.size} 条")
                    if (parsed.autoChunk > 0) append("（自动按 ${parsed.autoChunk} 位切分）")
                    if (raw.isNotBlank() && preview.isEmpty()) append(" · 未识别到有效验证码")
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (raw.isNotBlank() && preview.isEmpty()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (preview.isNotEmpty()) {
                    Text("预览（点 × 剔除误识别）", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        preview.forEach { code ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 8.dp),
                                ) {
                                    Text(
                                        text = code,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    IconButton(
                                        onClick = { excludedCodes = excludedCodes + code },
                                        modifier = Modifier.size(26.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.Close,
                                            contentDescription = "剔除该条",
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (existingCodes.isNotEmpty()) {
                    Text("已有 ${existingCodes.size} 条", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = appendMode,
                            onClick = { appendMode = true },
                            label = { Text("追加合并") },
                        )
                        FilterChip(
                            selected = !appendMode,
                            onClick = { appendMode = false },
                            label = { Text("替换原有") },
                        )
                    }
                }
                if (finalCodes.isNotEmpty()) {
                    Text(
                        text = "保存后共 ${finalCodes.size} 条",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    vm.saveRecoveryCodes(
                        accountId = account.id,
                        codes = finalCodes,
                        toastMsg = "已保存 ${finalCodes.size} 条备用验证码",
                    ) { onSaved() }
                },
                enabled = finalCodes.isNotEmpty() || existingCodes.isNotEmpty(),
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
