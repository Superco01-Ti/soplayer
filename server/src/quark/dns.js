/**
 * quark-dns — 自带 DNS 的 HTTP 客户端。
 *
 * ## 为什么需要这个模块
 *
 * 这台机器上系统 DNS 对 `pan.quark.cn` 是坏的：
 *   - 系统解析器直接返回 `ECONNREFUSED`
 *   - 或者退化成 `127.0.0.1`（于是 WebView 报 ERR_CONNECTION_REFUSED）
 *   - 但同一时刻指定阿里 DNS 询问，能拿到真实 IP，直连 200
 *
 * 也就是说不是墙、不是封锁，是**本机 DNS 通路有问题**。
 * 与其要求用户去改系统 DNS/装 Magisk 模块（侵入、要重启、可能被系统更新冲掉），
 * 不如让插件自己解析：请求前自己查 IP，连 IP 但保留 SNI 与 Host。
 *
 * 这样插件在任何 DNS 环境下都能工作，也不需要 root 去改 hosts。
 *
 * ## 关键点：为什么连 IP 还得带 SNI
 *
 * HTTPS 握手时客户端要发 SNI（Server Name Indication），CDN 靠它决定
 * 出示哪张证书、路由到哪个后端。只连 IP 不带 SNI，轻则证书报错，
 * 重则被 CDN 回 403/404 —— 这个坑必须写下来，不然下次有人"优化"掉就炸。
 *
 * @module lib/quark-dns.js
 */

import { Resolver } from 'node:dns'
import { request as httpsRequest } from 'node:https'
import { request as httpRequest } from 'node:http'

/** 依次尝试的 DNS 服务器。阿里/腾讯都在国内可达且响应快。 */
const DNS_SERVERS = [
  ['223.5.5.5', '223.6.6.6'],      // 阿里
  ['119.29.29.29', '119.28.28.28'], // 腾讯
  ['114.114.114.114'],              // 114
]

/**
 * 解析出来的 IP 缓存。
 *
 * DNS 有 TTL，但这里不需要精确 —— 夸克的 CDN 是一组轮换 IP，
 * 缓存 5 分钟既避免每次都查，又不会长期钉死在某个可能失效的节点上。
 */
const CACHE_TTL_MS = 5 * 60 * 1000
const ipCache = new Map()

/** 用指定 DNS 服务器解析，按优先级轮。 */
function resolveWithServers(hostname) {
  return new Promise((resolve, reject) => {
    const errors = []
    let index = 0

    const attempt = () => {
      if (index >= DNS_SERVERS.length) {
        reject(new Error(`DNS 全部失败: ${errors.join(' / ')}`))
        return
      }
      const servers = DNS_SERVERS[index]
      index += 1

      const resolver = new Resolver()
      resolver.setServers(servers)
      // 限时：某些网络下 UDP 53 会被静默丢弃，不设超时会吊死。
      const timer = setTimeout(() => {
        resolver.cancel()
        errors.push(`${servers[0]}: 超时`)
        attempt()
      }, 4000)

      resolver.resolve4(hostname, (error, addresses) => {
        clearTimeout(timer)
        if (error || !Array.isArray(addresses) || addresses.length === 0) {
          errors.push(`${servers[0]}: ${error?.code ?? '无记录'}`)
          attempt()
          return
        }
        resolve(addresses)
      })
    }

    attempt()
  })
}

/**
 * 判断一个解析结果是不是"假地址"。
 *
 * 这台机器上系统解析器对 pan.quark.cn 不报错，而是**正常返回 `0.0.0.0`**。
 * 这是最阴险的一种坏法：不抛异常，于是任何只判 `try/catch` 的代码都会
 * 拿着 0.0.0.0 去连接，最后得到 `ECONNREFUSED`，看起来像网络故障，
 * 实际根因在 DNS。
 *
 * 所以这里必须对解析结果本身做体检：0.0.0.0、127.x、以及链路本地地址
 * 都不可能是公网 CDN 的有效地址，一律判为无效，继续走自解析。
 */
function isUsableAddress(address) {
  const value = String(address ?? '').trim()
  if (value === '') return false
  if (value === '0.0.0.0') return false
  if (/^127\./.test(value)) return false
  if (/^169\.254\./.test(value)) return false
  if (/^0\./.test(value)) return false
  return true
}

/**
 * 拿一个可用的 IP。
 *
 * 先试系统解析（正常机器上够用且快），但只要结果里全是假地址，
 * 就当成失败、走自解析。这个"结果校验"不能省 —— 见 isUsableAddress。
 */
export async function resolveHost(hostname) {
  const hit = ipCache.get(hostname)
  if (hit !== undefined && Date.now() - hit.at < CACHE_TTL_MS) {
    return hit.ips
  }

  let ips = null
  try {
    const { lookup } = await import('node:dns/promises')
    const result = await lookup(hostname, { all: true, family: 4 })
    const usable = Array.isArray(result)
      ? result.map(item => item.address).filter(isUsableAddress)
      : []
    if (usable.length > 0) ips = usable
  } catch {
    /* 系统 DNS 直接失败，走自解析 */
  }

  if (ips === null) {
    ips = (await resolveWithServers(hostname)).filter(isUsableAddress)
    if (ips.length === 0) {
      throw new Error(`${hostname} 解析结果不可用（全是 0.0.0.0/回环地址）`)
    }
  }

  ipCache.set(hostname, { ips, at: Date.now() })
  return ips
}

/**
 * 发一个 GET/POST 请求到指定 URL，自动处理「系统 DNS 坏掉」的情况。
 *
 * 和 `fetch` 的区别：fetch 用系统解析器，DNS 一坏就整体不可用。
 * 这里先自己解析出 IP，把 socket 目标换成 IP，但 Host 头与 SNI 保持原域名。
 */
export function quarkRequest(url, { method = 'GET', headers = {}, body, timeout = 20000 } = {}) {
  return new Promise((resolve, reject) => {
    let parsed
    try {
      parsed = new URL(url)
    } catch {
      reject(new Error(`无效 URL: ${String(url).slice(0, 100)}`))
      return
    }

    const hostname = parsed.hostname
    const isHttps = parsed.protocol === 'https:'
    const port = parsed.port !== '' ? Number(parsed.port) : isHttps ? 443 : 80

    resolveHost(hostname)
      .then(ips => {
        const ip = ips[0]
        const options = {
          // 连 IP，而不是域名 —— 这是绕开坏 DNS 的关键一步。
          host: ip,
          port,
          // SNI 必须保留原域名，否则 CDN 会给出错误证书或错误后端。
          servername: hostname,
          method,
          path: `${parsed.pathname}${parsed.search}`,
          headers: { ...headers, host: hostname },
          timeout,
          // 证书校验仍以域名为准：连的是 IP，但 servername 是域名，
          // Node 会用 servername 去校验证书，所以这里不需要关校验。
        }

        const send = isHttps ? httpsRequest : httpRequest
        const req = send(options, res => {
          const chunks = []
          res.on('data', chunk => chunks.push(chunk))
          res.on('end', () => {
            resolve({
              status: res.statusCode ?? 0,
              headers: res.headers,
              body: Buffer.concat(chunks),
              text() {
                return Buffer.concat(chunks).toString('utf8')
              },
            })
          })
          res.on('error', reject)
        })

        req.on('timeout', () => {
          req.destroy(new Error('请求超时'))
        })
        req.on('error', error => {
          // 换个 IP 再试一次：CDN 的多 A 记录里可能有个别节点不可达。
          const rest = ips.slice(1)
          if (rest.length > 0) {
            ipCache.set(hostname, { ips: rest, at: Date.now() })
          }
          reject(error)
        })

        if (body !== undefined) req.write(body)
        req.end()
      })
      .catch(reject)
  })
}

/**
 * JSON 请求的薄封装：解析失败时把原文带进错误里，
 * 免得调试时只看到 "Unexpected token" 却不知道服务端返回了什么。
 */
export async function quarkJson(url, options = {}) {
  const response = await quarkRequest(url, options)
  const text = response.text()
  let payload
  try {
    payload = JSON.parse(text)
  } catch {
    throw new Error(`非 JSON 响应 (HTTP ${response.status}): ${text.slice(0, 160)}`)
  }
  return { status: response.status, payload }
}

export const __test = { resolveWithServers, resolveHost, DNS_SERVERS }
