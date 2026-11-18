# DNS 修护（部署项，不进 App）

## 现象

这台机器所在的路由器（192.168.1.1）把夸克域名解析到 127.0.0.1：

```
PING pan.quark.cn (127.0.0.1)   <- 指向手机自己
```

后果：App 里所有夸克请求失败 —— 登录页、网盘列表、播放全废。

**这不是墙，也不是 App 的问题**，是路由器 DNS 的劫持行为。
手机端追剧插件里早记录过同一现象，并为此写了 `quark-dns.js`
（自带阿里 DNS 解析，连 IP 但保留 SNI）。

## 部署

脚本：`deploy/99_quark_dns.sh` → `/data/adb/service.d/99_quark_dns.sh`

开机由 APatch 的 service.d 自动执行，把 53 端口的 DNS 查询
DNAT 到阿里 223.5.5.5。

## 为什么是 iptables 而不是改设置

试过但不可行：

| 方案 | 结果 |
|---|---|
| Private DNS = hostname + dns.alidns.com | 853 端口被拦，解析失败 |
| ndc resolver setnetdns | 新 Android 已移除该命令 |
| 改 /system/etc/hosts | 只能固定单个 IP，CDN 轮换会失效 |
| iptables DNAT | ✅ 对全部 App 生效，不动系统配置 |

## 为什么不拦 127.0.0.0/8

本机有代理链路（18791 网关等）在用 127.0.0.1 的 DNS，
一并 DNAT 会打坏它们。所以先 RETURN 放行本地段，再 DNAT 其余。

## 手动控制

```sh
# 看当前规则
su -c 'sh /data/adb/service.d/99_quark_dns.sh status'

# 撤销，回到系统默认
su -c 'sh /data/adb/service.d/99_quark_dns.sh revert'

# 临时关闭自启（不想改 DNS 时）
su -c 'touch /data/local/quark-dns/disabled'
```

规则是幂等的：重复执行不会叠加多条。

## 验证

改进后：

```
pan.quark.cn       -> 203.119.174.13  ✅
drive-pc.quark.cn  -> 203.119.174.88  ✅
drive.quark.cn     -> 203.119.174.63  ✅
```
