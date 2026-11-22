# STRM 与网盘增量扫描调研

结论先行，然后是可复用的算法与来源。**本文的用途**：给「手动重刮要不要重列整棵树」这个问题提供依据。

---

## 〇、一句话结论

1. **STRM 对我们没有价值**——它是给 Emby/Jellyfin/Kodi 这类媒体服务器的「指针文件」，
   我们 App 自己就能播网盘文件，多一层文件系统只有坏处。
2. **但 STRM 生态里那套「网盘结构快照 + 指纹增量」值得整体照搬**：
   它是这一圈项目里唯一被真机验证过、能把「一轮请求数从 O(目录数) 降到 O(目录数/50)」的做法。
3. 夸克**没有**事件流/变更日志，只能轮询；但它的目录元数据
   `(updated_at, include_items)` 组合**足够**当变更判据——这是有真机实测数据支撑的（见 §3.3）。
4. 我们现在的「增量」只有一个判据：`dirName` 变了才重刮，且**只在目录被扫到时才检查**。
   目录改名/删除后如果它不再进候选集，绑定永远留着 —— 这是当前最大的缺口。

---

## 一、`.strm` 到底是什么

### 1.1 规范

没有标准组织规范，是**事实约定**（de facto）。三家的官方说法一致：

| 项 | 结论 | 来源 |
|---|---|---|
| 内容 | **一行纯文本**，一个 URL **或** 一个本地/网络路径 | Emby 官方文档、Kodi Wiki |
| 编码 | UTF-8 无 BOM（所有实现都按 utf-8 写） | 各家源码 |
| 行尾 | 可以不写 `\n`；读的时候按第一行取并 `TrimRight("\r")` | [AlistAutoStrm `readStrmFile`](https://github.com/imshuai/AlistAutoStrm) |
| 扩展名 | `.strm`，**文件名按对应内容类型命名**（电影名/剧集名 SxxExx），当成视频文件放在媒体库扫描范围内 | Emby 文档原文：「The naming convention of the .strm file name should follow the convention used for the associated content type」 |
| 元数据 | 同目录放同名 `.nfo` / 海报，和真视频一样 | Kodi Wiki |

Emby 官方给的可用内容形态（原文列举）：

```
http://host/path/stream
mms://host/path/stream
rtsp://host/path/stream
F:/Movies/Topgun (1986)/Topgun.mp4
\\EMBYSERVER\Movies\Topgun (1986)\Topgun.mp4
```

即：**http / https / mms / rtsp / 本地绝对路径 / UNC 路径**。WebDAV 走的是 `http(s)://user:pass@host/path` 或代理解析，SMB 走 UNC。

### 1.2 三家怎么处理

- **Emby**：文档明确支持，扫到 `.strm` 读内容当媒体源。协议支持范围 = Emby 本身支持的流协议。
- **Kodi**：同样纯文本一行 URL；`STRM files can also be added to the video library and can have cover art, summaries`，即能进库、能配 nfo。
- **Jellyfin**：官方 docs 里**没有**独立的 `.strm` 页面（2026-11 检索 `jellyfin.org` 未命中），
  但代码层支持，且有两个关键行为：
  - **扫描时不对 `.strm` 本身跑 ffprobe**（[PR #7443 `allow strm probe to succeed`](https://github.com/jellyfin/jellyfin/pull/7443)，
    `MediaInfoResolver` 不探测 `.strm`，`MediaEncoder` 改用 memorystream）→ 后果是**入库后没有时长/编码/分辨率**，
    媒体信息要等第一次播放才填。
  - `.strm` 的 external stream（外挂字幕/音轨）在扫描时不填充，
    所以 [PR #7529](https://github.com/jellyfin/jellyfin/pull/7529) 专门处理「preserve non-external streams between scans」。
  - 生态补丁：[JellySTRMprobe](https://github.com/firestaerter3/JellySTRMprobe) 插件就是来补「Jellyfin skips STRM files during library scans」这个坑。

**对我们的意义**：`.strm` 的语义是「把这个 URL 当成一个视频文件」。我们 App 里「一个 fid 指向一个可播文件」已经是同一件事，
不需要落地成文件。唯一可借鉴的是**命名即元数据**（`Movie (2021) [tmdbid-58956]` 这种把 ID 写进名字，
让匹配 100% 准确），这条 `docs/刮削.md` 附 B 已经记了。

---

## 二、主流工具怎么生成 STRM（对照表）

| 项目 | 目录结构 | 生成 nfo | 访问网盘方式 | 增量判据 |
|---|---|---|---|---|
| [tefuirZ/alist-strm](https://github.com/tefuirZ/alist-strm)（534★） | 镜像网盘层级（可 `create-sub-directory` 开关） | 可选下载（字幕/图片/元数据按扩展名） | WebDAV 递归 `ls` | **本地目录树 vs 缓存目录树逐项比 (name,size,mtime)** |
| [brian9909/alist-strm](https://hub.docker.com/r/brian9909/alist-strm) | 同上 | 同上 | WebDAV | **快扫**=目录树快照比对找多余/缺失；**慢扫**=逐个验证链接有效 |
| [imshuai/AlistAutoStrm](https://github.com/imshuai/AlistAutoStrm) | 镜像 + 可选扁平 | 可选（`alt-exts`） | Alist API `List` | **已处理过的远端目录跳过**（bolt DB 里 `records[remotePath]`） |
| [MoviePilot P115StrmHelper](https://github.com/DDSRem-Dev/MoviePilot-Plugins) | 本地目录 ↔ 网盘目录映射（`本地#网盘#1`） | 是（可下载 115 上的 nfo/图/字幕） | p115client | **生活事件流 + 修改时间补抓**；另有全量（导出目录树 + 一次列全部文件） |
| [indown/OpenStrm](https://github.com/indown/OpenStrm) | 任务目录 → 本地 strm 树 | 是（按扩展名下载） | 115 目录树导出 / 夸克逐层列 | **快照 diff + 目录指纹**（夸克）；12h 全量兜底 |
| [Cp0204/SmartStrm](https://github.com/Cp0204/SmartStrm) | 每任务一个生成目录 | 可选（同步模式保留本地刮削文件） | OpenList/WebDAV/夸克/115/… | **目录 mtime 检查**（remote dir mtime > local dir mtime 才下钻）、增量/同步两种模式 |
| CloudDrive2 | 不是 strm 生成器 | — | — | 它是**挂载层**；「文件通知」webhook 是会员功能，被别的工具消费 |

要点：

- **CloudDrive2 本身不生成 strm**。它的角色是「把网盘挂成本地目录」，以及提供「文件通知」webhook
  （`设置 → Webhook → 添加 Webhook`，需会员）。实时触发靠消费这个 webhook：
  [Auto_Symlink](https://github.com/longwangjiang/115_Auto_Symlink)、[Amane](https://sqzw-x.github.io/amane/user/libraries/)、
  SmartStrm Pro 都是这么做的。另外 CD2 有「下载链接需要签名」开关，开了之后**旧的 strm 里的链接会失效**。
- **nas-tools 不是 strm 工具**，它是「下载器监控 + 硬链接 + 重命名」，
  和 strm 无关，别在选型时混进来。
- 是否**同时生成 nfo**：所有项目都是「**下载网盘上已有的** nfo/图/字幕」，不是自己刮。
  自己刮的那部分交给 MoviePilot / TMDB 识别环节。

---

## 三、增量更新机制（核心）

### 3.1 五种判据，按可靠性排序

| 判据 | 谁在用 | 可靠性 | 适用 |
|---|---|---|---|
| **事件流**（网盘提供变更日志） | 115 生活事件（MoviePilot、Mi302） | ★★★★★ 精确到 id | 只有 115 有 |
| **目录指纹**（`updated_at` + 子项数） | OpenStrm（夸克） | ★★★★☆ 有 5.5s 节流洞 | 夸克可用 |
| **挂载层 webhook** | CD2 文件通知 → Auto_Symlink/Amane/SmartStrm | ★★★★☆ 需会员 | 有 CD2 时 |
| **本地树 vs 远端树集合 diff** | MoviePilot 增量、tefuirZ alist-strm | ★★★☆☆ 全量代价 | 兜底 |
| **目录 mtime 下钻剪枝** | SmartStrm「目录时间检查」 | ★★☆☆☆ 孙辈不冒泡会漏 | 加速手段 |

**SmartStrm 的 FAQ 自己写了这个坑**：

> 在某些盘中增修 `/aa/bb/cc/` 下的文件，只有目录 `cc` 的修改时间会更新，`aa` 和 `bb` 的修改时间不变，所以不会往下索引。

—— 这就是「目录 mtime 剪枝」的边界：**只能剪掉确定没变的子树，不能靠它发现深层变化**。

### 3.2 事件流怎么用（115 的样本，值得抄的是形状）

MoviePilot `helper/life/client.py` 的 `once_pull`：

```python
# 游标是 (from_time, from_id) 二元组
events_iterator = iter_life_behavior_once(
    client=self._client, from_time=from_time, from_id=from_id, cooldown=2, ...)

for event in reversed(events_batch):
    return_from_id   = int(event["id"])
    return_from_time = int(event["update_time"])
    if int(event["type"]) not in {1,2,5,6,14,17,18,20,22,23,24}:
        continue
    if type in (1,2,14,18,23):  self.create(event)   # 新增
    if type in (5,6):           self.move(event)     # 移动
    if type in (20,24):         self.rename(event)   # 重命名
    if type == 22:              self.remove(event)   # 删除
    if type == 17:              # 新建文件夹 → 直接写库
```

三条关键约束：

1. **事件只给 file_id，不给路径**。所以必须靠全量时建的 `file_id → 本机路径` 对照表反查
   （`_databasehelper.get_by_id(int(event["file_id"]))` → `file_item.get("path")`）。
   事件流不能单独存在，**必须配一份全量基线**。
2. **游标持久化**：`from_time`/`from_id` 存库，重启续读。事件保留期有限（115 约 1 万条），
   游标过期 → 自动降级全量。
3. **同名替换 ≠ 删除**：OpenStrm 在 diff 里专门标 `replaced: true`，
   「这个路径现在被另一个 id 占着」，删除阀门不管它。否则「删旧建新」的转存会被当成删除。

### 3.3 目录指纹怎么用（夸克，这是我们的主路径）

OpenStrm 的实测结论（`apps/backend/src/services/life/sources/fingerprint-walk.ts` 头注释 +
`.claude/plans/quark-monitor-incremental.md`）：

> 依据（2026-10-14 夸克真机实测）：目录的 `updated_at` 在直接子项新增/移入/改名时刷新，
> **删除/移出不刷新**，**孙辈的变化不往上冒**；子项数（`include_items`）随增删实时变。
> 所以 `(updated_at, 子项数)` 和上次一样，这个目录的直接子项就没变。
> 只有一个例外：刷新之后约 5.5 秒内的变化不再刷新它（节流）。

实测矩阵（原表）：

| 操作 | 父目录 `updated_at` | 父目录 `include_items` | 条目自己的 `updated_at` |
|---|---|---|---|
| 新建目录、秒传文件进来 | 刷新 | +1 | — |
| 原地改名（文件、目录都试了） | 刷新 | 不变 | 刷新 |
| 移入（文件、目录） | 目标刷新 | 目标 +1 | 刷新 |
| 移出（文件、目录） | 源**不变** | 源 −1 | — |
| 删除（文件、目录） | **不变** | −1 | — |
| 孙辈的任何变化 | 不变 | 不变 | — |

**所以指纹必须两个字段一起看**：只看 `updated_at` 会漏删除，只看 `include_items` 会漏改名。

一轮算法（`incrementalWalk`）：

```
1. 取指纹：快照里的根和所有目录，按路径批量取（夸克 POST /file/info/path_list，50 个一批）
   —— 子目录 > 100 个的大平铺目录不逐个问，直接列（一页 100 条比一批 50 个便宜）
2. 判脏，任一即列：
   a. 指纹 != 快照
   b. path_list 没回它，或回的 id != 快照的 id（改名 / 移走 / 被同名顶替）→ 列它的父目录
   c. 上一轮因「刚变过」而列的（recheck）→ 无条件再列一次（躲开 5.5s 节流窗口）
3. 列脏目录，列出来的子目录再比一次指纹：新的 / 变了的 / 带 recheck 的接着列（BFS）
4. 拼新树：列过的用新列表，没列的沿用快照子项（按 id 找回位置，搬过的改前缀）
5. diffSnapshot(prev, curr) → 事件，按「删除 → 搬动 → 新增」顺序交出
6. 这一轮一个目录都没列 → 不写快照、不出事件
```

`recheck` 那一条是最精妙的地方：**不比较本机时间和服务器时间**，只用「上一轮因为刚变过才列它」这个事实，
隔一轮（≥60s，远大于 5.5s）再列一次就一定看全。没有时钟偏差问题。

整棵列（首轮 / 旧格式快照 / 12h 兜底）顺带**自检**：
「指纹没变、也没挂 recheck 的目录，子项却变了」→ 记 warning「增量漏了 N 处」。
夸克哪天改规则，这条最先报警。

### 3.4 删除怎么处理（三种阀门，缺一不可）

| 阀门 | 谁 | 规则 |
|---|---|---|
| **比例阀** | OpenStrm | 一轮要删的超过快照 30%（且快照 ≥10 条）→ 先不删、只告警；下一轮还是这样才真删 |
| **比例阀 + 稳定性检查** | MoviePilot | 删除数 / 本地总数 > 阈值 → 收集 3 个数据点，用 CV 判稳定，稳定才删；否则重置计数器 |
| **失败即不删** | MoviePilot | 本轮有任何 strm 生成失败 / 本地扫描出错 → **整轮跳过清理**（`if not self.strm_fail_dict and ...`） |
| **列不出 ≠ 删了** | OpenStrm | 列目录失败**抛错**，不回空列表；「列到 0 条」才是真的空 |

还有一条细节（MoviePilot）：清理时**同名的兄弟文件归属**要先判定 ——
`X.nfo` 属于 `X.strm`，但如果同目录还有 `X-2.strm`，`X-2.nfo` 属于 `X-2`，不能跟着 `X` 删。

### 3.5 重命名怎么处理

- **有事件流**（115）：直接 `rename` 事件，fid 不变 → 本地文件 `shutil_move` 改名，
  连同同名 nfo/图/字幕一起搬（MoviePilot 注释：「不必重新刮削」）。
- **只有快照**（夸克）：按 **id 为身份** 对比，`old.path != new.path` 就是 rename/move，
  `parentOf(old) == parentOf(new)` 判 rename 还是 move；目录搬动做**拓扑排序**，
  成环的（互换、进出同一个被搬的目录）退化一个为「删旧位置 + 新位置重建」。
- **共同前提**：`fid`（网盘 id）稳定。改名不改 id，所以能识别为「同一个」。
  **这也是我们 `dirName` 比对方案的上限**——我们只有「名字变了」这一个信号，
  且只在扫到该目录时才比对，识别不了「目录被删/被移出候选集」。

### 3.6 有没有「变更日志 / 事件订阅」

- **115**：有（生活事件，`/life/behavior`），MoviePilot/Mi302 都实现成「轮询事件流」而非推送。
- **夸克**：**没有**。OpenStrm 的结论写得很直白：
  「病根不在没有目录树，而在没有增量信号」→ 所以走快照 + 指纹。
- **CloudDrive2**：有 webhook 推送（会员功能），但那是挂载层的，不是网盘原生。
- 所有项目**都是轮询**，没有一个用网盘推送订阅（网盘根本不提供）。

---

## 四、性能数据

### 4.1 OpenStrm 的实测（夸克，2026-10-14）

| | 改前（每轮整棵列） | 改后（指纹增量） |
|---|---|---|
| `/tv`（24 部剧，约 55 个目录）没变化的一轮 | 约 55 个请求、30 秒 | **2 个请求** |
| 一天 | 约 1.4 万（5.5 分钟一轮） | 约 2900（60 秒一轮）+ 两次整棵列 |
| 发现变化 | 5～6 分钟 | 1 分钟左右 |
| 1000 个目录没变化的一轮 | 1000 多个、8 分钟以上 | **20 个左右** |

关键常数：
- `path_list` **一次最多 50 个路径**（51 个就报 `Bad Parameter: [fids size limit]`），不存在的路径直接不回。
- 列目录一页 100 条（`_size=100`），半页/空页即最后一页。
- 账号级限流默认**每秒 2 个请求**（列目录、取直链、转存都算）。
- 整棵列兜底 **12 小时**一次。

### 4.2 我们的现状（`docs/刮削.md` 与代码）

- `LibraryScanner.scanAll`：串行 195 个目录实测 **6~8 分钟**；`SCAN_CONCURRENCY = 4` 后压到 **2 分钟以内**。
  每个目录两次网络往返（列目录 + 搜 TMDB）。
- `DriveSync`：`MAX_DIRS = 600`、`MAX_DEPTH = 5`、`CONCURRENCY = 6`，**每次全量**，`syncedAt` 只写不读。
- 缓存层：`DriveIndex`（`drive_index.json`）、`ScrapeStore`（`scrape_bindings.json`）、
  `MediaLibrary` 元信息（6 个月 TTL，TMDB 条款）、`SearchCache`、`DriveCache`。**全是 JSON，没有 SQLite。**

### 4.3 各家缓存层

| 项目 | 存储 |
|---|---|
| tefuirZ/alist-strm | SQLite（配置+任务）+ `cache/webdav_directory_cache_<id>.json`（目录树） |
| MoviePilot P115StrmHelper | 目录树存 **Redis SET+LIST**（`SDIFF` 做 diff）或 TXT；失败 OOM 时降级 TXT |
| AlistAutoStrm | BoltDB（key = sha1(raw_url)） |
| OpenStrm | SQLite `drive_snapshots`（JSON 列存 meta） |
| Mi302 | SQLite `data/library.db` |

**结论**：万级文件都上「集合运算」而不是逐条比。Redis `SDIFF` / TXT 排序后归并。

我们的 JSON 方案在现有量级（`MAX_DIRS = 600` / `MAX_DIRS = 120`）还没到瓶颈，
但有两处已经埋着 O(n²)：`MediaLibrary.buildCatalog` 的默认 `dirNameOf` 在 bindings 循环里
`firstOrNull`（`MediaLibrary.kt:316`），以及 `DriveIndex.pathOf` 逐级上溯。
真要上万条时，这两处先改，不用急着换 SQLite。

---

## 五、对我们场景的适配

### 5.1 现状盘点（已核实）

| 项 | 现状 | 缺口 |
|---|---|---|
| 网盘结构缓存 | `DriveIndex`（JSON），`syncedAt` 字段存在但**从不读** | 没有「上一轮快照」概念，每次 `sync()` 全量重列 |
| 增量判据 | 只有 `LibraryScanner` 里 `existing.dirName == name` | **只在目录进候选集时才检查**；目录改名/删除后绑定成孤儿 |
| 删除 | 无 | `removeSeries` 只有两处调用：`ScrapeService` 的「改名」路径、登出时的 `store.clear()`。**网盘删文件不会触发任何清理** |
| 重命名 | 靠 `dirName` 比对，fid 不变即认为是改名 → 重刮 | 无法区分「改名」和「移到别处」 |
| 夸克字段利用 | `listDrive` 只用 `updated_at` 做**排序** | 没解析 `include_items`，没用 `path_list` |
| 重刮粒度 | 手动触发 = 全库；`LibraryScanner` 靠绑定表跳过已识别的 | 没有「只重列变了的目录」这一层 |

### 5.2 判据设计（按优先级）

```
L0  目录指纹（最便宜，决定「要不要列」）
    fid 不变的前提下，比 (updated_at, include_items)
    批量取：POST /file/info/path_list，50 个路径/批
    一个都没变 → 这一轮 0 次 listDir，直接复用快照

L1  列出来的目录做快照 diff（按 fid 身份）
    新增 fid        → 新文件/新目录
    fid 在、名字变  → rename（本地重算集分配，不重搜 TMDB）
    fid 不在        → 删除/移出（进删除阀门）

L2  绑定表对账（决定「要不要重刮 TMDB」）
    绑定的 dirFid 不在快照里        → 孤儿，进阀门后作废
    绑定的 dirName != 快照里的名字  → 重刮这一条
    目录在、集分配覆盖不全          → 只补列该目录
```

**为什么是这个顺序**：L0 一次请求管 50 个目录，是唯一的「与库大小无关」的层；
L2 只在 L0/L1 出事件后才跑，且只跑受影响的目录。**TMDB 请求数 = 事件数，不是目录数**。

### 5.3 夸克能拿到的字段

> 以下字段清单来自 **OpenStrm 2026-10-14 的真机实测**（不是我们自己的实测）。
> 我们自己**尚未**验证 `path_list` 在我们的 cookie 下是否可用，见 §5.7。

`/file/sort`（列目录）每项：

```
fid, file_name, file_type（0=目录 1=文件）, dir(bool), size,
updated_at,        ← 直接子项新增/移入/改名 时刷新；删除/移出 不刷新
include_items,     ← 目录的直接子项数；删除/移出 时 -1；空目录不带这个字段
created_at,        ← 文件的原始创建时间（分享源的时间，不是落盘时间）
operated_at, update_view_at  ← ⚠ 访问时间，播放/取直链就变，不能当变更信号
```

`POST /file/info/path_list`，body `{file_path:[...], namespace:"0"}`：

- 回**完整条目**（含 `updated_at`、`include_items`），和列目录看到的一致
- **只认目录**，文件路径拿不到（文件还是得列父目录）
- 一次最多 50 个；不存在的路径直接不回
- 大小写和空格要精确

### 5.4 坑（按踩到的概率排序）

1. **别做 STRM**。我们不需要「一个文件代表一个视频」——`fid` 已经是这个抽象。
   在 Android 上落地几万个 `.strm` 只会带来：写存储权限、扫描慢、清理难、和现有 `DriveIndex` 重复。
2. **`update_view_at` / `operated_at` 不是变更信号**。OpenStrm 实测：取直链、播放就变，并且**往上冒**。
   用了它 → 看一集就重列整条路径。
3. **5.5 秒节流**。父目录刷新后 5.5 秒内的**改名**不刷新 `updated_at`（条数也不变，`include_items` 看不出来）。
   必须靠 `recheck`：因「变了」而列的目录，下一轮无条件再列一次。
4. **列目录失败不能当空目录**。抛错 vs 回空，这是「会不会误删用户绑定」的分界线。
5. **`include_items` 和实际条数可能不一致**。OpenStrm 的兜底是「同一个 id 在两处出现只认列过的那处」，
   并把旧父目录记脏下轮再看。
6. **大平铺目录**（>100 个子目录，典型是 `movie/`）：逐个问指纹不如直接列（一页 100 条 vs 一批 50 个路径）。
7. **`_total` 不可信**。OpenStrm 的注释：「`_total` 偶尔少算，只信它会把尾巴丢掉，同步会把对应的本地文件当多余删掉」。
   判据改成「半页/空页就是最后一页」。
8. **WebDAV / SMB 拿不到等价指纹**。我们现在 `parsePropfind` 只取 `getcontentlength`，
   SMB 只取 `endOfFile` —— 两者的 `getlastmodified` / `lastModified` 都**没解析**。
   要么补上（WebDAV 的 `getlastmodified` 是标准属性），要么这两个源保持全量。
9. **TMDB 缓存 6 个月**（条款约束）。快照/绑定是我们自己的数据不受限，但 `MediaLibrary.Meta` 受。

### 5.5 落地建议（最小 diff，按收益排序）

1. **`DriveIndex.Node` 加 `items: Int`**（`include_items`），`putReal` 带上；
   `DriveSync` 落盘时一起写。成本：一个字段。
2. **`DriveSync.sync` 拆成 `full()` / `incremental()`**：
   `incremental` 先 `path_list` 批量取指纹（50/批），只列指纹变了的目录；
   首次 / 快照缺 `items` / 距上次全量 > 12h → 走 `full()`。成本：一个 `QuarkApi.pathList` + 判脏逻辑。
3. **`DriveIndex.diff(prev): List<Change>`**，`Change = Create | Rename | Move | Remove`（按 fid 匹配）。
   这一步是纯内存，可以直接单测（照 `DriveIndexTest` 的形状）。
4. **绑定表加孤儿回收**：`ScrapeStore.reconcile(alive: Set<String>)`，
   删掉 `dirFid` 不在 `alive` 里的绑定 —— **必须带阀门**（一次删 > 30% 先不动，只记日志）。
5. **`LibraryScanner` 的候选集改成「快照里所有含媒体的目录」**，而不是「这一轮列出来的目录」。
   这样「目录被改名后不再进候选」的漏就堵上了。
6. **不要做的**：不做 `.strm` 落地、不做 SQLite 迁移（JSON 在几千条量级够用，
   真要换等有了实测瓶颈）、不做事件订阅（夸克没有）。

### 5.6 天花板与升级路径

| 现在不做 | 什么时候做 |
|---|---|
| SQLite 替代 JSON | 快照条目 > 2 万条，或单次 save 超过 200ms（先量） |
| WebDAV/SMB 指纹 | 这两个源的库也大到全量不可接受时；WebDAV 的 `getlastmodified` 是标准属性，成本低 |
| 后台定时增量 | 现在只有手动重刮；真要做必须守静默自动化三条（单例锁、留痕、不增殖） |
| 事件流 | 夸克永远没有；换到有事件流的网盘时按 §3.2 的形状接 |

---

### 5.7 落地前必须先验的三件事（都还没验）

按「最小量验证」的规矩，这三条各跑一次就够，成立即停：

| # | 假设 | 最小验证 | 判据 |
|---|---|---|---|
| 1 | `POST /file/info/path_list` 在我们的 cookie 下可用，且回 `include_items` | 拿 3 个已知目录的路径调一次 | 回了 `fid`/`updated_at`/`include_items`；51 个路径报 `Bad Parameter: [fids size limit]` 即可确认上限 |
| 2 | `updated_at` 刷新规则与 OpenStrm 实测一致（改名刷新、删除不刷新） | 在一个测试目录里：改一个文件名、删一个文件，各读一次父目录条目 | 改名后 `updated_at` 变；删除后只有 `include_items` 变 |
| 3 | 5.5 秒节流窗口在我们账号上也存在 | 连续两次改名间隔 2 秒，读父目录 | 若只记到第一次，节流存在 → `recheck` 必须做 |

**没验之前不要动 `DriveSync`**。`path_list` 万一不可用，整套指纹方案就得退回「整棵列 + 集合 diff」，
判据设计完全不同（见 §3.1 最后两行）。

---

## 附：来源

- Emby 官方 STRM 文档 — <https://embysupport.github.io/supportweb/articles/Strm-Files.html>
- Kodi Wiki「Internet video and audio streams」— <https://kodi.wiki/view/Internet_video_and_audio_streams>
- Jellyfin PR #7443「allow strm probe to succeed」— <https://github.com/jellyfin/jellyfin/pull/7443>
- Jellyfin PR #7529「Properly handle stream addition and removal for strm use cases」— <https://github.com/jellyfin/jellyfin/pull/7529>
- JellySTRMprobe（补 Jellyfin 扫描不探测 strm 的插件）— <https://github.com/firestaerter3/JellySTRMprobe>
- tefuirZ/alist-strm — <https://github.com/tefuirZ/alist-strm>
- brian9909/alist-strm（快扫/慢扫）— <https://hub.docker.com/r/brian9909/alist-strm>
- imshuai/AlistAutoStrm — <https://github.com/imshuai/AlistAutoStrm>
- MoviePilot P115StrmHelper（源码 `plugins.v3/p115strmhelper/helper/strm/increment.py`、`helper/life/client.py`、`utils/tree.py`）— <https://github.com/DDSRem-Dev/MoviePilot-Plugins>
- indown/OpenStrm（夸克指纹增量：`services/life/sources/fingerprint-walk.ts`、`services/quark/client.ts`、`.claude/plans/quark-monitor-incremental.md`）— <https://github.com/indown/OpenStrm>
- Cp0204/SmartStrm（目录时间检查 / 增量 vs 同步模式）— <https://smartstrm.github.io/module/tasks>、<https://smartstrm.github.io/help/faq>
- Mi302（115 生活事件 + 跟着删的完整行为规格）— <https://github-wiki-see.page/m/MiCat-S/Mi302/wiki/115-网盘与同步>
- CloudDrive2 webhook（会员功能）— <https://sqzw-x.github.io/amane/user/libraries/>
- AList STRM 虚拟驱动 — <https://alistgo.com/guide/drivers/strm.html>
- 夸克 `/file/sort` 响应字段（含 `updated_at`）— <https://github.com/zhaocongqi/clouddrive-auto-save/blob/main/docs/quark_apis.md>
