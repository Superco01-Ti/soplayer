# 软解 / HDR / 杜比视界的边界

> 结论先行。改解码相关代码前先读这篇，尤其是「软解开关」和「杜比视界的三种结局」两节。

## 1. 一句话结论

| 片源 | 设备有对应硬解 | 设备**没有**硬解 |
|---|---|---|
| H.264 / HEVC 8bit SDR | 硬解，正常 | **软解可用**，1080p 无压力 |
| HDR10 / HLG（HEVC 10bit） | 硬解直通，正常 | **软解可用**（实测 4K 10bit 出画正常） |
| 杜比视界 Profile 8/7（带 HDR10 基础层） | DV 硬解或普通 HEVC 硬解，正常 | **按 HDR10 解**，颜色正常但丢 DV 动态元数据 |
| 杜比视界 Profile 5（无基础层） | DV 硬解，正常 | **无解**，软解必偏色（紫绿） |

## 2. 软解开关（写错就等于没切）

**正确**：

```kotlin
DecoderMode.SOFTWARE -> listOf(":codec=avcodec", ":avcodec-hw=none")
```

- `:codec=avcodec` —— 只允许 libavcodec 模块，把 `mediacodec` 排除在候选外
- `:avcodec-hw=none` —— 再关掉 ffmpeg 自己的硬解后端

**错误（曾经踩过）**：`:codec=all`。

`--codec` 是**模块优先级列表**，`all` 的语义是「按默认顺序尝试所有模块」——
`mediacodec` 仍排在前面，所以照样走硬解。表现就是「软解按钮点了没用」。

> 这个错值来自 libVLC 官方 `Media.setHWDecoderEnabled(false, …)` 的实现，
> 照抄那段代码就会中招。

### 怎么确认真的在软解

不看 UI，看线程名：

```
adb shell top -H -p $(pidof app.quarkcinema)
```

- 软解 → `av:hevc:df3` / `av:hevc:df4`（ffmpeg 解码线程），4K 60fps 时整进程 ~300% CPU
- 硬解 → `CodecLooper` / `c2.qti.*` 相关线程，CPU 低

## 3. 杜比视界的三种结局

VLC 的 DV 支持靠**自编译补丁 + mediacodec opaque 直通**：
解码器直接把帧写进显示 Surface，VLC 不碰画面，颜色由硬件还原。

软解路径是 `avcodec` 解 → `swscale` 转，**没有任何一层认识 IPTPQc2**，
所以 DV 一旦软解，像素会被当 YCbCr 解释 → 偏色。

因此代码里对 DV **强制硬解**（优先级高于用户选择），并且在画质抽屉里把
**软解档位置灰、点不动**（`QualityDrawer(doviBlocksSoftware = isDoviSource)`）。

两处都要：进页面算一次 `resolved` 只管首帧，用户从抽屉里改档位会绕过它——
所以面板本身必须拦，不能只靠"算一次"。

### 设备不支持 DV 硬解时怎么办

判据是 `DisplayCapabilities` 能不能解这个编码：

1. **Profile 8/7**：有 HDR10 兼容基础层 → 让普通 HEVC 解码器解基础层，
   画面正常（只是没有 DV 的动态元数据）。实测 MobLand S01 就是这条路径：
   日志 `MkvProbe: 杜比视界：profile=8` → 实际用 `c2.qti.hevc.decoder` → 画面正常。
2. **Profile 5**：没有基础层，任何非 DV 解码器都还原不出颜色。
   此时最优解是**明确提示用户**，而不是硬播出一屏紫绿。

## 4. 现状与已知缺口

- 软解档位已修好（`:codec=avcodec` + `:avcodec-hw=none`），实测生效。
- DV 强制硬解逻辑已在，UI 有提示。
- **缺口**：DV 补丁没把 profile 传给 `MediaFormat` —— 实测日志是
  `mime=video/hevc codec=c2.qti.hevc.decoder dovi_profile=0x0`，
  而正确形态应是 `mime=video/dolby-vision codec=c2.qti.dv.decoder dovi_profile=0x20`
  （见 `杜比视界.md` 第 2 节）。
  Profile 8 因为能降级成 HDR10 所以看不出问题；**Profile 5 会因此直接偏色**。
  排查方向：`MkvProbe` 解出的 profile 有没有真的传到 `MediaFormat`。

## 5. 实测记录（2026-11-29，Redmi 骁龙）

| 片源 | 模式 | 结果 |
|---|---|---|
| 本机 1080p H.264 | 软解 | 正常，`av:hevc` 线程未起（H.264 走 `av:h264`） |
| 网盘 `4K 60Fps HDR` (HEVC 10bit HDR10) | 软解 | 正常出画；线程 `av:hevc:df3/df4`，整进程 307% CPU |
| 网盘 `MobLand S01E01 DV HDR` (Profile 8) | 自动 | 强制硬解；`profile=8` 但走了 `hevc.decoder`，画面正常 |
