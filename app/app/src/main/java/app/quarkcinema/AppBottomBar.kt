package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 底部导航。
 *
 * ## 只做三个 Tab
 *
 * 搜索 / 我的网盘 / 设置。三个是刻意收敛的 —— 底部栏超过 5 个
 * 就得考虑「更多」，而 3 个是最容易单手够到的布局。
 *
 * ## 加新 Tab 的成本
 *
 * 加一项到 [Tab] 枚举 + 在 `when` 里给一个图标，别的都不用动：
 * 布局、选中态、点击回调全是数据驱动的。
 *
 * ## 为什么不显示角标
 *
 * 三个页面都是「工具」而不是「消息」，没有未读数需要表达。
 * 等真有（比如网盘同步进度）再加，不预先做空壳。
 */
enum class Tab(val label: String, val icon: ImageVector) {
    SEARCH("搜索", Icons.Default.Search),

    /**
     * 媒体库。
     *
     * 2026-11-25 从「网盘页里的子页」提成常驻 Tab（对齐设计稿四 Tab）。
     * 理由：海报墙是看片主入口，天天要点；网盘管理是装好就不动的配置。
     */
    LIBRARY("媒体库", Icons.Default.GridView),
    ACCOUNTS("网盘", Icons.Default.Cloud),
    SETTINGS("设置", Icons.Default.Settings),
}

@Composable
fun AppBottomBar(
    current: Tab,
    onSelect: (Tab) -> Unit,
) {
    val colors = LocalAppColors.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            /*
             * 让开系统导航条。
             *
             * 手势条 / 三键导航会盖住底部图标，不 padding 就点不到了。
             * 用 inset 而不是写死高度：手势条和虚拟键的高度差别很大。
             */
            .navigationBarsPadding()
            .height(54.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        Tab.entries.forEach { tab ->
            val selected = tab == current
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clickable { onSelect(tab) }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = tab.icon,
                    contentDescription = tab.label,
                    tint = if (selected) colors.accent else colors.textDim,
                    modifier = Modifier.size(20.dp),
                )
                androidx.compose.foundation.layout.Spacer(
                    Modifier.height(3.dp),
                )
                Text(
                    text = tab.label,
                    color = if (selected) colors.accent else colors.textDim,
                    fontSize = 10.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

/** 当前 [Screen] 对应哪个 Tab；子页（目录/文件/播放）返回 null。 */
fun Screen.tabOf(): Tab? = when (this) {
    is Screen.Search -> Tab.SEARCH
    is Screen.Library -> Tab.LIBRARY
    is Screen.Accounts -> Tab.ACCOUNTS
    is Screen.Settings -> Tab.SETTINGS
    else -> null
}
