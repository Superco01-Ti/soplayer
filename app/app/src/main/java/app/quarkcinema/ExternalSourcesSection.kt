package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 自建资源服务（WebDAV / SMB）配置区。
 *
 * ## 放哪
 *
 * 账号页底部，和夸克账号卡分开 —— 两者性质不同：夸克是 OAuth，
 * 这里是用户自己填的地址和账号密码。
 *
 * ## 安全提示
 *
 * App 全局开了 usesCleartextTraffic（为了让内网 http WebDAV 能用），
 * 所以这里必须显著提示用户：HTTP 明文只适合内网，公网请配 HTTPS。
 */
@Composable
fun ExternalSourcesSection(
    store: ExternalSourceStore,
    onOpenSource: (String) -> Unit,
) {
    val colors = LocalAppColors.current
    val context = LocalContext.current

    // 版本号：增删源后 +1 触发重组（SP 不是 State）
    var version by remember { mutableStateOf(0) }
    val accounts = remember(version) { store.all() }

    var showAdd by remember { mutableStateOf(false) }
    var addingKind by remember { mutableStateOf(MediaSource.Kind.WEBDAV) }

    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "自建资源服务",
            color = colors.textDim,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        Text(
            "+ 添加",
            color = colors.accent,
            fontSize = 11.sp,
            modifier = Modifier.clickable { showAdd = true }.padding(4.dp),
        )
    }

    Spacer(Modifier.height(6.dp))
    Text(
        "接入自己的 WebDAV / SMB，像网盘一样浏览和播放。账号密码加密存储在本地。",
        color = colors.textDim.copy(alpha = 0.8f),
        fontSize = 10.sp,
        lineHeight = 14.sp,
    )

    // 明文风险提示（只要配了 http WebDAV 就显示）
    if (accounts.any { it.kind == MediaSource.Kind.WEBDAV && it.baseUrl.startsWith("http://", true) }) {
        Spacer(Modifier.height(6.dp))
        Text(
            "⚠ 你配置了 HTTP 明文地址：仅建议内网可信环境使用，公网请改用 HTTPS。",
            color = colors.warning,
            fontSize = 10.sp,
            lineHeight = 14.sp,
        )
    }

    accounts.forEach { account ->
        Spacer(Modifier.height(8.dp))
        ExternalSourceCard(
            account = account,
            onClick = { if (account.enabled) onOpenSource(account.id) },
            onToggle = {
                store.setEnabled(account.id, !account.enabled)
                version++
            },
            onDelete = {
                store.remove(account.id)
                version++
            },
        )
    }

    if (showAdd) {
        AddSourceDialog(
            kind = addingKind,
            onKindChange = { addingKind = it },
            onDismiss = { showAdd = false },
            onSave = { name, url, user, pass ->
                val id = store.newId(addingKind)
                val newAccount = when (addingKind) {
                    MediaSource.Kind.WEBDAV -> ExternalSourceStore.Account.webdav(id, name, url, user, pass)
                    MediaSource.Kind.SMB -> ExternalSourceStore.Account.smb(id, name, url, user, pass)
                    MediaSource.Kind.QUARK -> null
                }
                if (newAccount != null) {
                    store.save(newAccount)
                    version++
                }
                showAdd = false
            },
        )
    }
}

@Composable
private fun ExternalSourceCard(
    account: ExternalSourceStore.Account,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(12.dp))
            .clickable(enabled = account.enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(account.displayName, color = colors.textMain, fontSize = 14.sp)
            Spacer(Modifier.height(3.dp))
            Text(
                "${if (account.kind == MediaSource.Kind.WEBDAV) "WebDAV" else "SMB"} · ${account.baseUrl}",
                color = colors.textDim,
                fontSize = 10.sp,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            if (account.enabled) "进入" else "已停用",
            color = if (account.enabled) colors.accent else colors.textDim,
            fontSize = 11.sp,
            modifier = Modifier.clickable(onClick = onToggle).padding(4.dp),
        )
        Text(
            "删除",
            color = colors.warning,
            fontSize = 11.sp,
            modifier = Modifier.clickable(onClick = onDelete).padding(4.dp),
        )
    }
}

@Composable
private fun AddSourceDialog(
    kind: MediaSource.Kind,
    onKindChange: (MediaSource.Kind) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Unit,
) {
    val colors = LocalAppColors.current
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加资源服务", color = colors.textMain) },
        text = {
            Column {
                Row {
                    listOf(MediaSource.Kind.WEBDAV, MediaSource.Kind.SMB).forEach { k ->
                        Text(
                            if (k == MediaSource.Kind.WEBDAV) "WebDAV" else "SMB",
                            color = if (kind == k) colors.accent else colors.textDim,
                            fontSize = 13.sp,
                            fontWeight = if (kind == k) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier
                                .clickable { onKindChange(k) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("名称") }, singleLine = true,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = url, onValueChange = { url = it },
                    label = {
                        Text(if (kind == MediaSource.Kind.WEBDAV) "地址（https://…/dav）" else "地址（smb://主机/共享名）")
                    },
                    singleLine = true,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = user, onValueChange = { user = it },
                    label = { Text("用户名") }, singleLine = true,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it },
                    label = { Text("密码") }, singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isNotBlank() && url.isNotBlank()) onSave(name, url, user, pass)
            }) { Text("保存", color = colors.accent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = colors.textDim) }
        },
    )
}
