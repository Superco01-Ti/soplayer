package app.quarkcinema

import androidx.compose.foundation.background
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
    data class LoggedIn(val nickname: String, val memberType: String) : AccountState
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
    onUnsupported: (DriveProvider) -> Unit,
) {
    val colors = LocalAppColors.current

    // 读一次登录态。sessionVersion 变化时重读 —— 这是唯一的失效信号
    val quarkState: AccountState = androidx.compose.runtime.remember(sessionVersion) {
        if (store.hasCookie) {
            AccountState.LoggedIn(
                nickname = store.nickname.ifBlank { "已登录" },
                memberType = store.memberType,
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

        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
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
    val isVip = memberType.isNotBlank() &&
        (memberType.contains("VIP", true) || memberType.contains("SVIP", true))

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
            text = if (isVip) "VIP" else "普通",
            color = if (isVip) colors.warning else colors.textDim,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 让开状态栏见各页面自己的 `statusBarsPadding()`。
 * 播放器不用它（自己隐藏系统栏）。
 */
