# SoPlayer

Android 影视播放器。把网盘里的片子当本地库来管：浏览、刮削成海报墙、直接播。

界面用 WebView 承载（设计稿即源码），播放内核是**自编译的 VLC 3.0.25**（带杜比视界补丁）。

## 能做什么

- **夸克网盘**：浏览目录、播放、选集、字幕（外挂 + 内嵌）
- **本地媒体**：手机里的视频与音乐，按可播放性过滤
- **影视刮削**：TMDB 取海报/简介/演职员，整理成媒体库
- **AI 字幕优化**：把机翻腔的字幕改写成人话（可选，需自备 AI Key）
- **杜比视界 / HDR**：DV 直通、HDR10 软解边界见 [`docs/软解与HDR边界.md`](docs/软解与HDR边界.md)

## 架构

```
design/ui-templates/     界面唯一源码（HTML/CSS/JS）
        │  gradle syncDesignUi
        ▼
app/src/main/assets/ui/  WebView 加载的产物（构建生成，勿手改）
app/src/main/assets/ui-bridge/   页面脚本 + 桥接

app/src/main/java/app/soplayer/
  WebUiHost.kt        WebView 池（4 个 tab + 1 个 sub，切换零重载）
  VlcEngine / VlcPlayerScreen   播放内核与播放页
  QuarkApi           网盘接口
  ScrapeRunner       TMDB 刮削
  SubtitlePolish     AI 字幕优化（算法 + 提示词）
```

## 数据与隐私

这个 App **不收集任何遥测**，没有账号体系，没有自有服务端。你的数据流向：

| 数据 | 存在哪 | 会发给谁 |
|---|---|---|
| 夸克 Cookie | 本机 SharedPreferences | 夸克网盘（每次请求带） |
| TMDB 凭证 | 本机 | TMDB |
| AI Key | 本机 | 你配置的 AI 服务商 |
| **字幕文本** | 本机缓存 | **你配置的 AI 服务商**（仅在点「AI 优化字幕」时） |
| 本机媒体列表 | 不落盘 | 不外发 |

**特别说明**：AI 字幕优化会把整集字幕文本发送到你配置的 AI 服务商。不想让字幕出本机就不要用这个功能。

所有凭据只存在本机，卸载即清空。项目里没有任何硬编码的密钥。

## 构建

```bash
cd app
./gradlew :app:assembleDebug
```

需要 JDK 21。产物在 `app/app/build/outputs/apk/debug/`。

界面改了设计稿后必须先让 Gradle 重新同步（`syncDesignUi` 有时会误判成 UP-TO-DATE）：

```bash
rm -rf app/app/build/generated/uiAssets
./gradlew :app:assembleDebug
```

## 许可

本项目整体以 **GNU General Public License v2.0 或更新版本**发布，全文见 [LICENSE](LICENSE)。

播放内核基于 **VLC 3.0.25**（GPLv2+）并打了杜比视界补丁，仓库里的
`app/app/libs/libvlc-dv-3.7.7.aar` 是这个衍生版本。基线版本、补丁来源与
我们自己的改动见 [`licenses/VLC.md`](licenses/VLC.md)。

第三方组件与其许可证：

| 组件 | 许可证 |
|---|---|
| VLC / LibVLC（含我们的 DV 补丁） | GPLv2+ / LGPLv2.1+ |
| AndroidX / Jetpack Compose | Apache-2.0 |
| OkHttp | Apache-2.0 |

## 文档

- [变更记录](CHANGELOG.md) · [架构](docs/架构.md) · [刮削](docs/刮削.md) · [调参手册](docs/调参手册.md)
- [杜比视界](docs/杜比视界.md) · [软解与 HDR 边界](docs/软解与HDR边界.md)
- [增量扫描与开发者模式](docs/增量扫描与开发者模式.md)

## 提交约定

每次推送到 GitHub 都要同时更新 [CHANGELOG.md](CHANGELOG.md)。

写法只记「使用者能感觉到的变化」——修了什么、加了什么能力。
内部重构、测试补齐、文档修订不占篇幅，那些看 git log 更全。
未发版的改动写在 `## [未发布]` 段；打 tag 时把那段改成版本号 + 日期。

## 免责

仅用于播放你有权访问的内容。网盘账号、第三方 API 的使用须遵守对应服务条款。
