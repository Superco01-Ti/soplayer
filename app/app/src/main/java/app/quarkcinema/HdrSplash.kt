package app.quarkcinema

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import kotlin.math.cos
import kotlin.math.sin

/**
 * 起播时的 HDR / 杜比视界视觉提示。
 *
 * ## 做什么
 *
 * 识别到 HDR 或杜比片源时，在**画面正中**播一段约 2.4 秒的光效，
 * 让用户立刻知道「这片是高动态范围的」。
 *
 * ## 版权边界（重要，别改）
 *
 * | 格式 | 用的是什么 |
 * |---|---|
 * | 杜比视界 | **完全自绘**：紫蓝光晕 + 自设计的双弧标识 |
 * | HDR10 / HDR10+ / HLG | 格式**名称文字** + 自绘光效 |
 *
 * 为什么要这样分：
 *
 *   · Dolby Vision 的 Logo 是注册商标，官方 media kit 有使用条款
 *   · HDR10+ 的 Logo 要签 `HDR10+ Logo License Agreement`
 *     （hdr10plus.org 上有 PDF），成为 Adopter 才能使用认证标识
 *
 * 所以**不能**把任何官方图形文件塞进仓库。但显示「HDR10」这个
 * **格式名称**是描述性使用 —— 陈述事实「这段内容是 HDR10 编码的」，
 * 和用它的认证标识是两回事。
 *
 * 因此：HDR 走「官方风格的格式名排版」，杜比走「自设计图案」。
 * 既满足提示需求，又不碰认证标识。
 *
 * ## 动画节奏
 *
 * ```
 * 0.0s ─ 淡入 + 光晕扩散      420ms  FastOutSlowIn
 * 0.42s ─ 停留                 1200ms
 * 1.62s ─ 淡出                 620ms  线性
 * ```
 *
 * 2.4 秒是权衡：短于 1.5 秒用户还没注意就没了；长于 3 秒
 * 挡着画面看片，很烦。
 */
@Composable
fun HdrSplashOverlay(
    hdr: Mp4Probe.HdrType,
    /** 播完回调，调用方据此移除覆盖层。 */
    onFinished: () -> Unit,
) {
    /*
     * SDR 什么都不画。
     *
     * ## 这里不能直接调 onFinished()
     *
     * 组合期间调用回调会改状态 → 触发重组 → 再次进入组合 → 再次
     * 调用，形成重组死循环（Compose 会抛
     * 「Reading a state that was modified during composition」）。
     *
     * 交给 LaunchedEffect 在副作用阶段调，安全。实际上调用方
     * 已经过滤掉 SDR 了，这只是防御。
     */
    if (hdr == Mp4Probe.HdrType.SDR) {
        LaunchedEffect(hdr) { onFinished() }
        return
    }

    /*
     * 一个 0..1 的全局进度，驱动所有元素。
     *
     * 不拆成多个 Animatable：几段动画的节奏本来就是同步的，
     * 拆开反而要各自算延迟，容易对不齐。
     */
    val progress = remember { Animatable(0f) }

    LaunchedEffect(hdr) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = TOTAL_MS, easing = LinearEasing),
        )
        onFinished()
    }

    val p = progress.value
    val style = remember(hdr) { SplashStyle.of(hdr) }

    /*
     * 粒子。
     *
     * `remember(hdr)` 只生成一次 —— 每帧重算随机数会让粒子乱跳，
     * 看起来像噪点而不是粒子。
     *
     * 用固定种子的 `Random(42)` 而不是 `Random.Default`：同一部片子
     * 每次播放的粒子分布一致，视觉上是「一套设计」而不是每次不同。
     * 真要每次不同，把种子换成时间戳即可。
     */
    val particles = remember(hdr) { ParticleField.seeded(count = 54, seed = 42) }

    /*
     * 三段包络。
     *
     * 显式算而不是用多个 animateTo 串联，是为了让「淡入/停留/淡出」
     * 的比例一眼可调 —— 改 FADE_IN_MS 就够了。
     *
     * 先把进度换算成「已过毫秒」，后面所有判断都用毫秒，
     * 比用 0..1 的小数读起来直观得多。
     */
    val elapsedMs = p * TOTAL_MS

    val alpha = when {
        elapsedMs < FADE_IN_MS -> (elapsedMs / FADE_IN_MS).coerceIn(0f, 1f)
        elapsedMs > TOTAL_MS - FADE_OUT_MS ->
            ((TOTAL_MS - elapsedMs) / FADE_OUT_MS).coerceIn(0f, 1f)
        else -> 1f
    }

    // 光晕尺度：0.6 → 1.25，前 FADE_IN_MS 内完成，之后保持
    val growFraction = (elapsedMs / FADE_IN_MS).coerceIn(0f, 1f)
    val glowScale = 0.6f + 0.65f * FastOutSlowInEasing.transform(growFraction)

    // 横向光带扫过：全程线性推进，出画就看不见了
    val sweep = (p * 1.6f).coerceIn(0f, 1f)

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawGlow(style, alpha, glowScale)
            drawSweep(style, alpha, sweep)
            if (style.particles) {
                drawParticles(style, alpha, p, particles)
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            /*
             * 只有文字，没有图形标识。
             *
             * ## 为什么删掉了原来的自绘「双弧」图标
             *
             * 那个图标是我为了绕开 Dolby 双 D 商标而故意做的变形
             * （两个开口相对的弧 + 中心光点）。Master 一眼看出来了，
             * 并且说：如果是为了避版权，那不如不要图标。
             *
             * 这个判断是对的。那种「长得像但又刻意不敢像」的图形，
             * 两头不讨好：
             *   · 用户认不出它是杜比
             *   · 真较真起来，它仍然是在模仿一个注册商标的构图
             *
             * 而直接写「杜比视界」四个字是**描述性使用** ——
             * 陈述这段内容采用杜比视界格式，和冒用它的认证标识
             * 是两件事。所以纯文字既干净又稳当。
             */

            /*
             * 标题文字。
             *
             * ## 为什么要描边（三层叠）
             *
             * 中间那几帧 `alpha` 已经是 1f，也就是**完全不透明**的，
             * 但看起来仍然发虚 —— 问题不在透明度，而在**视觉重量**：
             *
             *   · 画面本身可能是暗色海面/夜空，亮色在暗底上对比度不够，
             *     笔画边缘会和背景糊在一起
             *   · 没有描边时字是「平贴」在画面上的，光晕从背后透过来，
             *     反而把字吃淡了
             *
             * ## 三层怎么叠
             *
             * ```
             * 第 1 层  大半径黑色模糊阴影   ← 把背景压暗，制造分离
             * 第 2 层  小半径黑色实心阴影   ← 描边感，笔画边界清晰
             * 第 3 层  主色填充             ← 压在最后，最亮最锐
             * ```
             *
             * 前两层都是阴影，不用 Stroke：Stroke 会吃掉笔画内的
             * 填充宽度，小字号下字会变瘦；阴影是往外的，不占笔画。
             *
             * ## 杜比要更重的黑
             *
             * Master 明确要求：光晕扫过去时，杜比视界主体要「映射出
             * 黑色阴影」，文字呈亮白色。
             *
             * 黑白配色下，文字和光晕都是白的 —— 如果阴影不够重，
             * 光带扫过的瞬间白字会直接融进白晕里，字就没了。
             *
             * 所以杜比的阴影比 HDR 那套**明显更实**（见下面两个
             * isDolby 分支）：黑得更黑，白字才立得住。
             *
             * 这才是黑白配色真正的技术难点 —— 不是调颜色，
             * 是处理「同色相遇」时的分离。
             */
            val titleSize = if (style.isDolby) 44.sp else 40.sp
            val titleSpacing = if (style.isDolby) 8.sp else 3.sp

            Box(contentAlignment = Alignment.Center) {
                // 第 1 层：大半径模糊，把背景压暗
                Text(
                    text = style.title,
                    color = Color.Black.copy(alpha = alpha * if (style.isDolby) 0.95f else 0.62f),
                    fontSize = titleSize,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = titleSpacing,
                    style = androidx.compose.ui.text.TextStyle(
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = alpha),
                            offset = Offset(0f, 0f),
                            // 杜比的晕更大：光带扫过时仍能托住字
                            blurRadius = if (style.isDolby) 44f else 28f,
                        ),
                    ),
                )
                // 第 2 层：小半径实心，做出描边效果
                Text(
                    text = style.title,
                    color = Color.Black.copy(alpha = alpha * if (style.isDolby) 0.98f else 0.70f),
                    fontSize = titleSize,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = titleSpacing,
                    style = androidx.compose.ui.text.TextStyle(
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = alpha),
                            offset = Offset(0f, 0f),
                            // 杜比的实心描边更厚：笔画边界更硬
                            blurRadius = if (style.isDolby) 6f else 3f,
                        ),
                    ),
                )
                // 第 3 层：主色，最亮
                Text(
                    text = style.title,
                    color = style.titleColor.copy(alpha = alpha),
                    fontSize = titleSize,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = titleSpacing,
                )
            }

            if (style.subtitle.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                /*
                 * 副标题也要有黑色托底。
                 *
                 * 主标题压住了，但副标题是 66% 透明度的白，
                 * 光带扫过时更容易糊掉。给它一层更紧的阴影。
                 */
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = style.subtitle,
                        color = Color.Black.copy(alpha = alpha * 0.85f),
                        fontSize = 12.sp,
                        letterSpacing = 2.sp,
                        style = androidx.compose.ui.text.TextStyle(
                            shadow = androidx.compose.ui.graphics.Shadow(
                                color = Color.Black.copy(alpha = alpha),
                                offset = Offset(0f, 0f),
                                blurRadius = if (style.isDolby) 14f else 8f,
                            ),
                        ),
                    )
                    Text(
                        text = style.subtitle,
                        color = style.titleColor.copy(alpha = alpha * 0.82f),
                        fontSize = 12.sp,
                        letterSpacing = 2.sp,
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------ 动画常量

/**
 * 整段时长（毫秒）。
 *
 * ## 为什么是 3200
 *
 * 早先 2400：淡入 420 + 停留 1360 + 淡出 620。真机上看，
 * 停留那 1.36 秒刚看清楚就开始淡了，有点「一闪而过」。
 *
 * 现在 3200：淡入 420 + 停留 2160 + 淡出 620。
 * 停留拉长到 2.16 秒，足够看清标题和粒子。
 *
 * 再长就不合适了 —— 3 秒以上开始挡着画面看片，用户会烦。
 */
private const val TOTAL_MS = 3_200
private const val FADE_IN_MS = 420
private const val FADE_OUT_MS = 620

/**
 * 一个格式对应的视觉参数。
 *
 * 集中在一处而不是散在各个 if 里：加格式时只加一行，
 * 而不是去三四个地方各补一个分支 —— 那种写法必漏。
 */
private data class SplashStyle(
    val title: String,
    val subtitle: String,
    val glow: Color,
    val accent: Color,
    /** 标题文字色。金色系格式用品牌暖色，杜比用近白。 */
    val titleColor: Color,
    /** 是否用自绘双弧标识（只有杜比用）。 */
    val isDolby: Boolean = false,
    /** 是否撒粒子（暖色格式更配粒子，杜比走光晕）。 */
    val particles: Boolean = false,
) {
    companion object {
        fun of(hdr: Mp4Probe.HdrType): SplashStyle = when (hdr) {
            /*
             * 杜比视界：纯黑白。
             *
             * ## 为什么改成黑白
             *
             * Master 定的：主体黑白，文字高亮扎实。
             *
             * 这个选择其实比紫蓝渐变更好 —— 杜比本身那种「高级感」
             * 就来自克制，紫色反而显得像消费电子的廉价炫光。
             * 黑白压住之后，文字成为唯一焦点，气质更对。
             *
             * glow = 白，accent = 略暗的白，靠明度差做层次 ——
             * 不用彩色的情况下，深浅关系就是全部的表现力。
             *
             * 不用粒子：黑白配撒粒子会像雪花噪点，破坏干净感。
             * 改为更强的光晕扩散，更沉。
             */
            Mp4Probe.HdrType.DOLBY_VISION -> SplashStyle(
                title = "杜比视界",
                subtitle = "DOLBY VISION",
                glow = Color(0xFFFFFFFF),
                accent = Color(0xFFB0B4BC),
                titleColor = Color(0xFFFFFFFF),
                isDolby = true,
            )

            /*
             * HDR10：金色。
             *
             * 标题用亮金而不是纯白 —— HDR 的通用观感是高亮暖调，
             * 白色在这套金橙光晕里反而像「没上色」。
             *
             * 金色分两层：标题用偏亮的 0xFFFFD54F 保证可读，
             * 粒子用偏深的 0xFFFFB020 才显得有颗粒层次。
             */
            Mp4Probe.HdrType.HDR10 -> SplashStyle(
                title = "HDR10",
                subtitle = "高动态范围",
                glow = Color(0xFFFFB020),
                accent = Color(0xFFFFE08A),
                titleColor = Color(0xFFFFE082),
                particles = true,
            )

            Mp4Probe.HdrType.HDR10_PLUS -> SplashStyle(
                title = "HDR10+",
                subtitle = "动态元数据 HDR",
                glow = Color(0xFFFFA726),
                accent = Color(0xFFFFD54F),
                titleColor = Color(0xFFFFD740),
                particles = true,
            )

            /*
             * HLG：青绿。
             *
             * HLG 是广播标准，观感偏自然/青绿（和 PQ 的高对比不同），
             * 用这个色系能把两者从视觉上区分开。
             */
            Mp4Probe.HdrType.HLG -> SplashStyle(
                title = "HLG",
                subtitle = "混合对数伽马",
                glow = Color(0xFF26C6DA),
                accent = Color(0xFF80DEEA),
                titleColor = Color(0xFFB2EBF2),
                particles = true,
            )

            Mp4Probe.HdrType.SDR -> SplashStyle(
                "", "", Color.Black, Color.Black, Color.White,
            )
        }
    }
}

// ------------------------------------------------------------ 绘制

/**
 * 中央光晕。
 *
 * 两层径向渐变叠出「从中心散开」的感觉：
 *   · 内层小而亮，像光源本体
 *   · 外层大而淡，像扩散出去的光晕
 */
private fun DrawScope.drawGlow(style: SplashStyle, alpha: Float, scale: Float) {
    if (alpha <= 0f) return
    val cx = size.width / 2f
    val cy = size.height / 2f
    val base = minOf(size.width, size.height) * 0.5f * scale

    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                style.accent.copy(alpha = 0.30f * alpha),
                style.glow.copy(alpha = 0.16f * alpha),
                Color.Transparent,
            ),
            center = Offset(cx, cy),
            radius = base * 0.85f,
        ),
        radius = base * 0.85f,
        center = Offset(cx, cy),
    )

    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                style.glow.copy(alpha = 0.20f * alpha),
                Color.Transparent,
            ),
            center = Offset(cx, cy),
            radius = base * 1.5f,
        ),
        radius = base * 1.5f,
        center = Offset(cx, cy),
    )
}

/**
 * 横向光带扫过。
 *
 * 一条比屏幕更宽的斜向渐变，从左推到右。
 * 之所以用斜的（而不是水平）：水平扫过像进度条，斜向才像光。
 */
private fun DrawScope.drawSweep(style: SplashStyle, alpha: Float, progress: Float) {
    if (alpha <= 0f || progress <= 0f || progress >= 1f) return

    val bandW = size.width * 0.28f
    val x = -bandW + (size.width + bandW * 2) * progress
    val skew = size.height * 0.35f

    val path = Path().apply {
        moveTo(x, 0f)
        lineTo(x + bandW, 0f)
        lineTo(x + bandW - skew, size.height)
        lineTo(x - skew, size.height)
        close()
    }

    drawPath(
        path = path,
        brush = Brush.horizontalGradient(
            colors = listOf(
                Color.Transparent,
                style.accent.copy(alpha = 0.10f * alpha),
                style.accent.copy(alpha = 0.22f * alpha),
                style.accent.copy(alpha = 0.10f * alpha),
                Color.Transparent,
            ),
            startX = x,
            endX = x + bandW,
        ),
    )
}

/**
 * 一粒金尘。
 *
 * 字段都是**归一化**的（0..1 或弧度），绘制时再乘画布尺寸 ——
 * 这样在不同屏幕上比例一致，不会在小屏挤成一团、大屏散得太开。
 *
 * @param angle  相对中心的方位角（弧度）
 * @param dist   起始距离（相对短边的比例）
 * @param size   半径（相对短边的比例）
 * @param rise   整个动画期间的上升量（相对短边的比例）
 * @param phase  相位偏移 0..1，让粒子不同步
 * @param bright 基础亮度 0..1
 */
private data class Particle(
    val angle: Float,
    val dist: Float,
    val size: Float,
    val rise: Float,
    val phase: Float,
    val bright: Float,
)

/**
 * 一团粒子。
 *
 * 用固定种子生成，保证「同一部片子每次看到的粒子一样」。
 */
private class ParticleField(private val items: List<Particle>) {

    /*
     * 不用 `operator fun forEach` —— Kotlin 不允许把保留的
     * `forEach` 定义成 operator（会报
     * 「illegal function name」）。普通方法名反而更清楚。
     */
    fun each(action: (Particle) -> Unit) = items.forEach(action)

    companion object {
        fun seeded(count: Int, seed: Long): ParticleField {
            val rnd = java.util.Random(seed)
            val list = ArrayList<Particle>(count)
            repeat(count) {
                list.add(
                    Particle(
                        angle = rnd.nextFloat() * 6.28318f,
                        /*
                         * 距离主要落在 0.35..1.15 之间 —— 中心区域
                         * 留给标题文字，粒子从文字外围散开。
                         *
                         * 少数（约 1/6）会落在 0.15 附近，作为
                         * 「近景粒子」，让层次更厚。
                         */
                        dist = if (rnd.nextInt(6) == 0) {
                            0.15f + rnd.nextFloat() * 0.2f
                        } else {
                            0.35f + rnd.nextFloat() * 0.8f
                        },
                        size = 0.002f + rnd.nextFloat() * 0.006f,
                        rise = 0.06f + rnd.nextFloat() * 0.22f,
                        phase = rnd.nextFloat(),
                        bright = 0.35f + rnd.nextFloat() * 0.65f,
                    )
                )
            }
            return ParticleField(list)
        }
    }
}

/**
 * 画金尘。
 *
 * ## 运动模型
 *
 * 每粒有三个独立运动，叠起来才有「浮尘」的随机感：
 *
 * ```
 * 径向  r = dist * (1 + 0.35 * t)        从中心缓慢散开
 * 上升  y -= rise * t                    整体上浮
 * 摇曳  x += sin(t*2π + phase*6.28) * 小量  左右轻摆
 * ```
 *
 * 只做径向扩散会很「爆炸」，只做上升又像雨。三者叠加才自然。
 *
 * ## 为什么用 drawCircle 而不是画路径
 *
 * 粒子半径只有 1~3 px，画路径反而要处理抗锯齿和 fill 规则，
 * 圆最省也最好看。
 */
private fun DrawScope.drawParticles(
    style: SplashStyle,
    alpha: Float,
    progress: Float,
    field: ParticleField,
) {
    if (alpha <= 0.01f) return

    val cx = size.width / 2f
    val cy = size.height / 2f
    val short = minOf(size.width, size.height)

    field.each { pt ->
        /*
         * 每粒的本地进度：加上 phase 偏移后取小数部分，
         * 于是它们处在循环的不同阶段，不会一起出现一起消失。
         */
        val t = (progress * (1.15f + pt.phase * 0.7f) + pt.phase) % 1f

        // 径向扩散
        val r = pt.dist * (1f + 0.35f * progress)
        val ang = pt.angle + progress * 0.35f

        val x = cx + cos(ang) * r * short
        // 上升 + 轻摆
        val sway = sin(t * 6.28318f + pt.phase * 6.28318f) * short * 0.012f
        val y = cy + sin(ang) * r * short - pt.rise * progress * short + sway

        /*
         * 亮度包络：进出时都淡。
         *
         * `sin(t*π)` 在 t=0 和 t=1 时都为 0，中间最亮 ——
         * 天然就是「从无到有再到无」，不用额外写淡入淡出。
         */
        val life = sin(t * 3.14159f)
        val a = (alpha * pt.bright * life * 0.85f).coerceIn(0f, 1f)
        if (a <= 0.01f) return@each

        val radius = pt.size * short

        /*
         * 三层叠出「金尘」而不是「小圆点」。
         *
         * ## 为什么要三层
         *
         * 早先两层（大柔光 + 小实点），截图里看着像一堆**硬边小圆**，
         * 缺少飘散感 —— 因为最里面那层是不透明的实心圆，
         * 边缘一刀切，视觉上就是「贴了个圆片」。
         *
         * 改成：外层散光 → 中层柔晕 → 内层亮心。
         * 三层半径递增、alpha 递减，眼睛看到的是一个渐隐的光点，
         * 而不是一个有边界的圆。这也是所有粒子系统画光点时的
         * 通用做法（等效于一次近似的径向渐变）。
         */
        drawCircle(
            color = style.accent.copy(alpha = a * 0.13f),
            radius = radius * 4.2f,
            center = Offset(x, y),
        )
        drawCircle(
            color = style.accent.copy(alpha = a * 0.30f),
            radius = radius * 2.1f,
            center = Offset(x, y),
        )
        // 亮心不用纯色：掺一点白，像真的在发光
        drawCircle(
            color = style.glow.copy(alpha = a * 0.95f),
            radius = radius * 0.85f,
            center = Offset(x, y),
        )
    }
}
