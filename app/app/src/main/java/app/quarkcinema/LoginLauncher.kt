package app.quarkcinema

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * 登录入口：拉起 [LoginWebActivity]，拿回 cookie。
 *
 * ## 这里为什么这么薄
 *
 * 登录界面本身不在 Compose 里 —— 它由独立 Activity 承载 WebView。
 * 原因是 Compose 的 `AndroidView` 包裹 WebView 时，点表单输入框不会弹
 * 软键盘，试了焦点、windowSoftInputMode、imePadding 都没有解决。
 * 换独立 Activity 后正常。详见 `LoginWebActivity` 的类注释。
 *
 * 所以这个文件只做一件事：把 Activity 的结果接回 Compose 状态。
 */
@Composable
fun rememberLoginLauncher(
    onLoggedIn: (String) -> Unit,
): () -> Unit {
    val context = androidx.compose.ui.platform.LocalContext.current

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val cookie = result.data?.getStringExtra(LoginWebActivity.EXTRA_COOKIE).orEmpty()
            if (cookie.isNotEmpty()) onLoggedIn(cookie)
        }
    }

    return remember(context) {
        { launcher.launch(LoginWebActivity.newIntent(context)) }
    }
}
