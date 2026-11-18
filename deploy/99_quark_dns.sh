#!/system/bin/sh
# 夸克域名 DNS 修护（APatch service.d 开机自启）
#
# ## 为什么需要
#
# 这台机器所在的路由器（192.168.1.1）把夸克域名解析到 127.0.0.1：
#
#   PING pan.quark.cn (127.0.0.1)   ← 指向手机自己，必然连不上
#
# 后果是 App 里所有夸克请求全部失败，登录页、网盘列表、播放全废。
# 这不是墙也不是 App 的问题，是路由器 DNS 的劫持行为。
#
# ## 做法
#
# 把发往 53 端口的 DNS 查询重定向到阿里 223.5.5.5。
# 不改 Private DNS 设置（试过 DoT 模式在 853 端口被拦），
# 也不改 hosts（只能固定单个 IP，CDN 会失效）。
#
# ## 为什么不拦 127.0.0.0/8
#
# 本机有代理链路（18791 网关等）在用 127.0.0.1 的 DNS 解析，
# 拦掉会连带打坏它们。所以先 RETURN 放行本地，再 DNAT 其余。
#
# 手动控制：
#   sh /data/adb/service.d/99_quark_dns.sh          # 应用规则
#   sh /data/adb/service.d/99_quark_dns.sh status   # 看当前规则
#   sh /data/adb/service.d/99_quark_dns.sh revert   # 撤销，回到系统默认
# 关闭自启：touch /data/local/quark-dns/disabled

TAG=quark-dns
DNS=223.5.5.5

log -t $TAG "boot hook"

DISABLED=/data/local/quark-dns/disabled
mkdir -p /data/local/quark-dns

apply_rules() {
  # 幂等：先删旧规则，避免重启后叠加多条
  del_rules

  # -I 1 逐条插到最前，所以最后插的在最上面
  # 顺序要求：先 DNAT，再 RETURN 本地段（RETURN 必须在 DNAT 前面才生效）
  iptables -t nat -I OUTPUT 1 -p udp --dport 53 -j DNAT --to-destination $DNS:53
  iptables -t nat -I OUTPUT 1 -p tcp --dport 53 -j DNAT --to-destination $DNS:53
  iptables -t nat -I OUTPUT 1 -p udp --dport 53 -d 127.0.0.0/8 -j RETURN
  iptables -t nat -I OUTPUT 1 -p tcp --dport 53 -d 127.0.0.0/8 -j RETURN
}

del_rules() {
  iptables -t nat -D OUTPUT -p udp --dport 53 -d 127.0.0.0/8 -j RETURN 2>/dev/null
  iptables -t nat -D OUTPUT -p tcp --dport 53 -d 127.0.0.0/8 -j RETURN 2>/dev/null
  iptables -t nat -D OUTPUT -p udp --dport 53 -j DNAT --to-destination $DNS:53 2>/dev/null
  iptables -t nat -D OUTPUT -p tcp --dport 53 -j DNAT --to-destination $DNS:53 2>/dev/null
}

case "$1" in
  status)
    echo "=== nat OUTPUT ==="
    iptables -t nat -L OUTPUT -n -v
    exit 0
    ;;
  revert)
    del_rules
    log -t $TAG "reverted to system default DNS"
    echo "已撤销 DNS 重定向，恢复系统默认"
    exit 0
    ;;
esac

[ -f "$DISABLED" ] && { log -t $TAG "disabled, skip"; exit 0; }

# 等 iptables 就绪（开机早期可能还没有 nat 表）
i=0
while [ $i -lt 20 ]; do
  if iptables -t nat -L OUTPUT -n >/dev/null 2>&1; then break; fi
  sleep 1
  i=$((i+1))
done

apply_rules
log -t $TAG "DNS redirected to $DNS"
