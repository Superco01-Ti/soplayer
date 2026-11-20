package app.quarkcinema

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * 免编译调参通道。
 *
 * ## 用法
 *
 * ```bash
 * # 改一个值
 * adb shell am broadcast -a app.qc.config --es k subtitleScale --ef v 1.4
 *
 * # 看当前所有值
 * adb shell am broadcast -a app.qc.config --es k dump
 *
 * # 恢复默认
 * adb shell am broadcast -a app.qc.config --es k reset
 * ```
 *
 * 改完**立刻生效**（`PlayerConfig` 用 `mutableStateOf`，
 * 读它的 Composable 自动重组），不用重编译、不用重启。
 *
 * ## 安全边界
 *
 * **只在 debug 构建注册。**
 *
 * 这个通道能让任何人通过 adb 改播放器行为 —— 虽然改的都是
 * 视觉参数（字号/阈值/透明度），没有提权风险，但 release 包
 * 留一个可写配置的入口没有意义，也增加攻击面。
 *
 * `BuildConfig.DEBUG` 在 release 编译期就是 false，
 * R8 会把整个类连同注册代码一起摇掉。
 */
object ConfigChannel {

    const val ACTION = "app.qc.config"

    private var registered = false
    private var receiver: BroadcastReceiver? = null

    /**
     * 注册通道。只在 debug 生效。
     */
    fun install(context: Context) {
        if (!BuildConfig.DEBUG) return
        if (registered) return
        registered = true

        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION) return

                val key = intent.getStringExtra("k") ?: return

                when (key) {
                    "dump" -> {
                        android.util.Log.i("ConfigChannel", "当前配置: ${PlayerConfig.dump()}")
                        return
                    }
                    "reset" -> {
                        PlayerConfig.reset(ctx)
                        android.util.Log.i("ConfigChannel", "已重置: ${PlayerConfig.dump()}")
                        return
                    }
                }

                val value = intent.getFloatExtra("v", Float.NaN)
                if (value.isNaN()) {
                    android.util.Log.w("ConfigChannel", "缺少数值：--ef v <number>")
                    return
                }

                val ok = PlayerConfig.set(key, value, ctx)
                if (ok) {
                    android.util.Log.i(
                        "ConfigChannel",
                        "已改 $key=$value → ${PlayerConfig.dump()}",
                    )
                } else {
                    android.util.Log.w("ConfigChannel", "未知配置项: $key")
                }
            }
        }

        receiver = r

        val filter = IntentFilter(ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(r, filter)
            }
            android.util.Log.i("ConfigChannel", "调参通道已开启（action=$ACTION）")
        }.onFailure {
            android.util.Log.w("ConfigChannel", "注册失败: ${it.message}")
        }
    }

    fun uninstall(context: Context) {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        registered = false
    }
}
