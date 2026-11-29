# VLC / LibVLC 许可与源码

本项目的播放内核不是官方 Maven 包，而是自己编译的 VLC：

```
app/app/libs/libvlc-dv-3.7.7.aar    仅 arm64-v8a，约 22MB
```

原因见 [`../docs/杜比视界.md`](../docs/杜比视界.md)：官方包不解 Dolby Vision，画面发紫发绿。

## 许可证

| 部分 | 许可证 |
|---|---|
| VLC 核心 | GNU General Public License v2.0 或更新 |
| LibVLC（含 Android 绑定 libvlcjni） | GNU Lesser General Public License v2.1 或更新 |
| 本项目对 VLC 的修改 | 同上，随 VLC 一同以 GPLv2+ / LGPLv2.1+ 提供 |

本项目整体以 GPLv2+ 发布（见根目录 [LICENSE](../LICENSE)），上述义务已被覆盖。

## 基线

**VLC 3.0.25**（官方源码：`https://download.videolan.org/pub/videolan/vlc/3.0.24/`
是最接近的已发布版本；3.0.25 对应 Git 的 `3.0.x` 分支，`configure.ac` 里
`AC_INIT(vlc, 3.0.25)`）。

## 这个 AAR 与官方版的差别

### 1. 杜比视界补丁

来自开源项目 **vlc-fel-android** 的补丁集，把 `mediacodec` 模块对 DV 的支持补上：

- MIME 换成 `video/dolby-vision`（官方只认 `video/hevc`）
- 把 DV profile 传进 `MediaFormat`（否则 Codec2 一律按 Profile 5 处理）

**可验证的证据**（直接查 AAR 里的二进制）：

```
jni/arm64-v8a/libvlc.so       含字符串 video/dolby-vision
jni/arm64-v8a/libdvfelplay.so 该补丁集引入的 FEL 播放库
```

### 2. 本项目自己的改动

| 文件 | 改动 | 目的 |
|---|---|---|
| `modules/video_output/android/display.c` | opaque 直通失败时由「致命退出」改为「警告后继续」 | 否则 DV 退回 gles2 渲染，画面紫绿 |
| `vlc_video_layout.xml`（AAR 内资源） | 字幕 stub 从 `1dp × 1dp` 改为 `match_parent` + center | 直通模式需要独立字幕 Surface 才能显示字幕 |

## 源码获取与重建

**本仓库不附带 VLC 源码树**（30MB+ 且与上游几乎一致，放进来只会撑大仓库）。

重建路径：

1. 取 VLC 3.0.25 源码（Git `3.0.x` 分支，或 3.0.24 发布包 + 其后提交）
2. 应用 vlc-fel-android 的杜比视界补丁集（该项目仓库里有完整 patch 与说明）
3. 按上面第 2 节改两处（`display.c` 与 `vlc_video_layout.xml`）
4. 按 [`../docs/杜比视界.md`](../docs/杜比视界.md) 的步骤交叉编译（NDK r27+，WSL 环境）

如果只需要一个能用的 DV 版本，也可以直接用本仓库的 AAR。

## 为什么不用官方 AAR

官方 `org.videolan.android:libvlc-all:3.7.7` 没有杜比视界支持；
VLC 4.0.0-eap 的 `.so` 字符串表里同样没有 `video/dolby-vision` MIME（实测扫过）。

软解、HDR、DV 的能力边界见 [`../docs/软解与HDR边界.md`](../docs/软解与HDR边界.md)。
