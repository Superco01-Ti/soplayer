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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 重命名弹窗。
 *
 * ## 为什么用「盖住全屏 + 居中卡片」而不是 BottomSheet
 *
 * 重命名是**打断式**操作：改名前得看清原名字、想清新名字。
 * 从底部滑出的抽屉会露出下半屏的列表，视线被旁边的条目牵走。
 *
 * 一块居中的卡片，加上背后压暗，把注意力收到「改这一个名字」上。
 * 这也是各家文件管理器重命名时的通用做法。
 *
 * ## 输入框为什么要 `TextFieldValue` 而不是 `String`
 *
 * 改名时最常见的动作是「只改后面几个字」，用户希望一进来
 * 光标就在末尾、最好是扩展名之前。
 *
 * `TextFieldValue` 带着 `selection`，能在弹窗打开时把光标
 * 直接放到「扩展名前的那个位置」，用户不用先点一下再移动光标。
 * 用裸 `String` 做不到这件事。
 */
@Composable
fun RenameDialog(
    entry: DriveEntry,
    /** 执行重命名。返回错误消息，null 表示成功。 */
    onSubmit: suspend (newName: String) -> String?,
    onDismiss: () -> Unit,
) {
    val colors = LocalAppColors.current
    val focus = remember { FocusRequester() }

    /*
     * 初始光标位置：扩展名之前。
     *
     * `lastIndexOf('.')` 找到最后一个点；找不到（或点在开头）
     * 就把光标放末尾 —— 那是「没有扩展名」的普通文件。
     */
    val initialSelection = remember(entry.name) {
        val dot = entry.name.lastIndexOf('.')
        if (dot > 0) dot else entry.name.length
    }

    var value by remember(entry.fid) {
        mutableStateOf(
            TextFieldValue(
                text = entry.name,
                selection = androidx.compose.ui.text.TextRange(initialSelection),
            ),
        )
    }

    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    /*
     * 打开就聚焦并弹键盘。
     *
     * `LaunchedEffect(Unit)` 在首次组合后跑一次 —— 此时视图已经挂上，
     * `requestFocus()` 才会生效。在 `remember` 里调会因为视图还没
     * attach 而无效。
     */
    LaunchedEffect(Unit) {
        focus.requestFocus()
    }

    val name = value.text.trim()
    val canSubmit = !busy && name.isNotEmpty() && name != entry.name

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable { if (!busy) onDismiss() }
            /*
             * `imePadding` 让卡片在键盘弹出时整体上移，
             * 否则输入框会被键盘挡住一半。
             */
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .fillMaxWidth()
                .background(colors.surface, RoundedCornerShape(14.dp))
                /*
                 * 卡片自己不响应穿透点击。
                 *
                 * 外层那个 `clickable` 是「点空白关闭」，
                 * 卡片必须吃掉落在自己身上的点击，否则点到
                 * 卡片内部空白处也会把弹窗关掉 —— 输入时手滑
                 * 一下就白改了。
                 */
                .clickable(enabled = false) {}
                .padding(20.dp),
        ) {
            Text(
                text = if (entry.isDir) "重命名文件夹" else "重命名文件",
                color = colors.textMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )

            Spacer(Modifier.height(14.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.bg, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            ) {
                BasicTextField(
                    value = value,
                    onValueChange = {
                        value = it
                        error = null
                    },
                    textStyle = TextStyle(
                        color = colors.textMain,
                        fontSize = 15.sp,
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.accent),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focus),
                )
            }

            /*
             * 扩展名提示。
             *
             * 只「提示」不「阻止」—— 用户可能真想改扩展名。
             * 但改了之后播放器可能认不出它，说一句比不说好。
             */
            if (!entry.isDir) {
                val oldExt = entry.name.substringAfterLast('.', "")
                val newExt = name.substringAfterLast('.', "")
                if (oldExt.isNotEmpty() && newExt != oldExt) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "扩展名从 .$oldExt 改成了 .${newExt.ifEmpty { "（无）" }}，" +
                            "可能影响播放识别",
                        color = colors.warning,
                        fontSize = 11.sp,
                    )
                }
            }

            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(text = it, color = colors.danger, fontSize = 12.sp)
            }

            Spacer(Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "取消",
                    color = colors.textDim,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clickable(enabled = !busy) { onDismiss() }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
                Spacer(Modifier.width(4.dp))
                Box(
                    modifier = Modifier
                        .background(
                            if (canSubmit) colors.accent else colors.surfaceHigh,
                            RoundedCornerShape(8.dp),
                        )
                        .clickable(enabled = canSubmit) {
                            busy = true
                            error = null
                        }
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        /*
                         * 提交中：转圈 + 不响应点击。
                         *
                         * 用 16dp 的小圈，和文字同高 —— 不要用大圈，
                         * 那会让按钮突然撑大、卡片跳一下。
                         */
                        CircularProgressIndicator(
                            modifier = Modifier.height(16.dp).width(16.dp),
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text(
                            text = "确定",
                            color = if (canSubmit) Color.White else colors.textDim,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }

    /*
     * 真正执行提交。
     *
     * 放在独立的 LaunchedEffect 里而不是 `clickable` 的 lambda 里：
     * 后者不是协程作用域，没法 `suspend`。
     *
     * 依赖 `busy` —— 点确定时把它置 true，这里才启动。
     */
    LaunchedEffect(busy, name) {
        if (!busy || name.isEmpty() || name == entry.name) return@LaunchedEffect
        val err = onSubmit(name)
        if (err == null) {
            onDismiss()
        } else {
            error = err
            busy = false
        }
    }
}
