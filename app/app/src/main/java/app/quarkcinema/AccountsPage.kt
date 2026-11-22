package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 支持的网盘。
 *
 * ## 为什么是一个枚举而不是一堆 if
 *
 * 每加一家网盘，要动的地方只有两处：这里加一项、
 * `AccountCard` 里加一个「已登录但还没接驱动」的说明。
 * 其余 UI（卡片、状态、点击行为）全部通用。
 *
 * 这是 Master 明确要求的「考虑后续新增功能的便捷性」。
 */
enum class DriveProvider(
    val label: String,
    /** 品牌色，卡片左侧图标用。 */
    val brand: androidx.compose.ui.graphics.Color,
    /**
     * 是否已经接入驱动。
     *
     * `false` 的项仍然显示、仍可点 —— 但点进去是「敬请期待」，
     * 而不是假装能用。**不隐藏未支持的项**：用户需要知道
     * 这产品在做哪些盘、哪几个已经在路上。
     */
    val implemented: Boolean,
) {
    QUARK("夸克网盘", androidx.compose.ui.graphics.Color(0xFF3D7EFF), implemented = true),
    ALIYUN("阿里云盘", androidx.compose.ui.graphics.Color(0xFFFF6A00), implemented = false),
    BAIDU("百度网盘", androidx.compose.ui.graphics.Color(0xFF2A5CFF), implemented = false),
    ONEDRIVE("OneDrive", androidx.compose.ui.graphics.Color(0xFF0078D4), implemented = false),
    ;

    companion object {
        /** 已接入的那些，按枚举顺序。 */
        val available: List<DriveProvider> get() = entries.filter { it.implemented }
    }
}

/**
 * 账号在某一家网盘上的状态。
 *
 * 三态是分开的，因为它们对应三种完全不同的用户动作：
 *
 * | 状态 | 卡片文案 | 点击后 |
 * |---|---|---|
 * | 未登录 | 「未登录」 | 拉起登录 |
 * | 已登录 | 昵称 + VIP 标 | 进网盘管理 |
 * | 未支持 | 「敬请期待」 | 什么都不做 |
 */
private sealed interface AccountState {
    data object NotLoggedIn : AccountState
    data class LoggedIn(
        val nickname: String,
        val memberType: String,
        /** 已用字节；0 表示没探测到，此时不显示容量。 */
        val usedBytes: Long = 0L,
        /** 总字节；0 表示没探测到。 */
        val totalBytes: Long = 0L,
    ) : AccountState {
        val hasCapacity: Boolean get() = totalBytes > 0
    }
    data object Unsupported : AccountState
}

/**
 * 「我的网盘」页：账号总览。
 *
 * ## 定位
 *
 * 它不是目录浏览，是**账号中心**。用户在这里看「我登了哪几个盘、
 * 是不是会员」，点某一张卡才进那一家的目录。
 *
 * 这样分层的理由：未来接第二个盘时，用户在同一个页面就能切换，
 * 而不是在目录里迷路。
 */
@Composable
fun AccountsPage(
    store: CookieStore,
    /** 登录态变化的版本号，用来触发重组。 */
    sessionVersion: Int,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onOpenDrive: () -> Unit,
    /** 打开媒体库（刮削聚合）。没识别过内容时进去是空页。 */
    onOpenLibrary: () -> Unit = {},
    onUnsupported: (DriveProvider) -> Unit,
    /** 打开某个自建资源源（WebDAV/SMB）的目录页。 */
    onOpenSource: (String) -> Unit = {},
) {
    val colors = LocalAppColors.current
    val appContext = LocalContext.current
    val externalStore = remember { ExternalSourceStore(appContext) }

    // 读一次登录态。sessionVersion 变化时重读 —— 这是唯一的失效信号
    val quarkState: AccountState = androidx.compose.runtime.remember(sessionVersion) {
        if (store.hasCookie) {
            AccountState.LoggedIn(
                nickname = store.nickname.ifBlank { "已登录" },
                memberType = store.memberType,
                usedBytes = store.usedBytes,
                totalBytes = store.totalBytes,
            )
        } else {
            AccountState.NotLoggedIn
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(12.dp))
            Text(
                "我的网盘",
                color = colors.textMain,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "登录后即可播放自己网盘里的内容",
                color = colors.textDim,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(18.dp))
        }

        /*
         * 媒体库入口。
         *
         * ## 为什么放在账号列表上面
         *
         * 这是「看片」的入口，账号卡是「配置」的入口。用户打开网盘页
         * 十次有九次是想看片，不是想管账号 —— 重要的放上面。
         *
         * ## 为什么不是底部第四个 Tab
         *
         * 媒体库依赖刮削结果，没配凭证 / 没识别过任何东西时它是一张
         * 空页。给它一个常驻 Tab 会让「点了什么都没」变成高频体验。
         * 做成入口，用户看到它有内容才点。
         */
        if (quarkState is AccountState.LoggedIn) {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.surface)
                        .clickable(onClick = onOpenLibrary)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "媒体库",
                            color = colors.textMain,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "已识别的影视聚合成海报墙",
                            color = colors.textDim,
                            fontSize = 11.sp,
                        )
                    }
                    Text("›", color = colors.textDim, fontSize = 20.sp)
                }
                Spacer(Modifier.height(14.dp))
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DriveProvider.entries.forEach { provider ->
                val state = when {
                    provider != DriveProvider.QUARK -> AccountState.Unsupported
                    else -> quarkState
                }
                AccountCard(
                    provider = provider,
                    state = state,
                    onClick = {
                        when {
                            provider != DriveProvider.QUARK -> onUnsupported(provider)
                            state is AccountState.LoggedIn -> onOpenDrive()
                            else -> onLogin()
                        }
                    },
                    onLogout = onLogout,
                )
            }

            // 自建资源服务（WebDAV / SMB）
            ExternalSourcesSection(
                store = externalStore,
                onOpenSource = onOpenSource,
            )
        }
    }
}

@Composable
private fun AccountCard(
    provider: DriveProvider,
    state: AccountState,
    onClick: () -> Unit,
    onLogout: () -> Unit,
) {
    val colors = LocalAppColors.current
    val clickable = state !is AccountState.Unsupported

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(12.dp))
            .clickable(enabled = clickable, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 品牌色圆点 —— 不引各家 logo 图片，一个色块足够区分
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(
                    provider.brand.copy(alpha = if (clickable) 1f else 0.35f),
                    RoundedCornerShape(10.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Cloud,
                contentDescription = null,
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    provider.label,
                    color = if (clickable) colors.textMain else colors.textDim,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (state is AccountState.LoggedIn) {
                    MemberBadge(state.memberType)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = when (state) {
                    is AccountState.LoggedIn -> state.nickname
                    AccountState.NotLoggedIn -> "未登录，点击登录"
                    AccountState.Unsupported -> "敬请期待"
                },
                color = colors.textDim,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            /*
             * 容量行。
             *
             * 只在**确实探测到**时显示 —— 老账号的 prefs 里可能还没有
             * 这两个值（这个字段是后加的），显示「0 B / 0 B」比不显示更糟。
             *
             * 主指标是**剩余空间**而不是已用：用户真正关心的是
             * 「我还能存多少」，这也是各家网盘 App 的一致做法。
             */
            if (state is AccountState.LoggedIn && state.hasCapacity) {
                Spacer(Modifier.height(4.dp))
                CapacityBar(state.usedBytes, state.totalBytes)
            }
        }

        when (state) {
            is AccountState.LoggedIn -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("›", color = colors.textDim, fontSize = 20.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "退出",
                    color = colors.danger,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .clickable(onClick = onLogout)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
            AccountState.NotLoggedIn -> Text(
                "登录",
                color = colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            AccountState.Unsupported -> Text(
                "未接入",
                color = colors.textDim.copy(alpha = 0.6f),
                fontSize = 11.sp,
            )
        }
    }
}

/** VIP 小标签。 */
@Composable
private fun MemberBadge(memberType: String) {
    val colors = LocalAppColors.current
    /*
     * 会员等级。
     *
     * `SUPER_VIP` 是夸克的 SVIP（实测接口原文），早先按
     * 「含 VIP 就算会员」一刀切，把 SVIP 和 VIP 显示成同一个样子，
     * 而且真正的会员类型因为查错接口一直是空串 —— 见 SessionProbe
     * 里的说明。
     */
    val (label, isVip) = when (memberType) {
        "SUPER_VIP" -> "SVIP" to true
        "Z_VIP" -> "超级会员" to true
        "VIP" -> "VIP" to true
        "MINI_VIP" -> "轻享" to true
        "" -> return          // 没探测到，不显示标签
        "UNPAID" -> "普通" to false
        else -> memberType to false
    }

    Spacer(Modifier.width(6.dp))
    Box(
        modifier = Modifier
            .background(
                if (isVip) colors.warning.copy(alpha = 0.18f) else colors.surfaceHigh,
                RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        Text(
            text = label,
            color = if (isVip) colors.warning else colors.textDim,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 容量条。
 *
 * ## 为什么剩余空间做主指标
 *
 * 用户关心的是「还能存多少」，不是「已经用了多少」——
 * 各家网盘 App 都是这么显示的。
 *
 * ## 为什么画条而不是只写数字
 *
 * 数字要说清「用了 2.1TB / 6.6TB」得读两遍；一条进度条
 * 扫一眼就知道还剩多少。两者一起给，信息最全。
 */
@Composable
private fun CapacityBar(usedBytes: Long, totalBytes: Long) {
    val colors = LocalAppColors.current
    val free = (totalBytes - usedBytes).coerceAtLeast(0L)
    val fraction = if (totalBytes > 0) {
        (usedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
    } else {
        0f
    }

    Column {
        Text(
            text = "剩余 ${formatCapacity(free)} / 共 ${formatCapacity(totalBytes)}",
            color = colors.textDim,
            fontSize = 10.sp,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(colors.surfaceHigh, RoundedCornerShape(1.5.dp)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(3.dp)
                    .background(
                        // 快满了变红，提醒该清理
                        if (fraction > 0.9f) colors.danger else colors.accent,
                        RoundedCornerShape(1.5.dp),
                    ),
            )
        }
    }
}

/**
 * 字节 → 人话。
 *
 * 用 1024 进制（TB/GB），保留一位小数；小于 1GB 时用 MB 更直观。
 */
private fun formatCapacity(bytes: Long): String {
    if (bytes <= 0L) return "0"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    val tb = gb / 1024.0
    return when {
        tb >= 1.0 -> String.format(java.util.Locale.US, "%.2f TB", tb)
        gb >= 1.0 -> String.format(java.util.Locale.US, "%.1f GB", gb)
        mb >= 1.0 -> String.format(java.util.Locale.US, "%.0f MB", mb)
        else -> String.format(java.util.Locale.US, "%.0f KB", kb)
    }
}

/**
 * 让开状态栏见各页面自己的 `statusBarsPadding()`。
 * 播放器不用它（自己隐藏系统栏）。
 */
