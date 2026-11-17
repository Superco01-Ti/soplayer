# quarkcinema

影视刮削与播放 App。用户搜片 → 后端找到公开夸克分享 → 转存进公共账号 → HLS 代理 → 客户端直接播。
**客户端永远拿不到任何夸克凭据。**

设计依据、播放器选型结论、容量约束见 [docs/架构.md](docs/架构.md)。

## 目录

```
server/            后端（Node，ESM，无需构建）
  src/search/      检索公开分享（kuakeku SSE）
  scripts/         可独立运行的验证与运维脚本
  var/             凭据与运行时数据（git 忽略）
docs/              权威文档
app/               Android 客户端（Media3）
```

## 快速验证

```bash
cd server

# 1. 检索层：真实上游，一个关键词，成立即停
node scripts/check-search.mjs 繁花

# 2. 登录夸克（必须由人操作：扫码/验证码）
node scripts/login.mjs

# 3. 会话是否可用
node scripts/probe-session.mjs

# 4. 某个分享链接能否解析出文件（只读，不转存）
node scripts/probe-share.mjs 4cb1bd70e3e2
```

## 已实测结论

| 项 | 结果 |
|---|---|
| 上游检索 | 单次约 19s 返回 255 条，全部为 `pan.quark.cn/s/*` |
| 超时标定 | 25s 空闲 / 90s 上限，不可收紧 |
| CDN 拦截 | 必须带 Cookie；UA+Referer 仍是 412 |
| `/file/play` | 返回 HLS 清单 + 下发 `__puus` |
| 播放器 | Media3（mpvKt/Next Player 闭源商用不成立） |

## 硬约束

- 公共账号剩约 1.6TB，走**临时转存 + 播完清理**，不做永久库
- 凭据只存 `server/var/`，已加入 `.gitignore`
- 不复用他人 profile 的登录态：本项目用自己的 `var/browser-profile`
