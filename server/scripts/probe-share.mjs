/**
 * 探针：只读验证「分享链接 → 文件列表」这一环。
 *
 * 不转存、不创建分享、不改账号里任何东西 —— 只调分享详情接口。
 * 复用 dsh-zhuiju 已跑通的 quark-auth 实现，验证的是能力存在，
 * 不是重写它。通过后再决定哪些函数搬进本项目。
 *
 * 用法：node scripts/probe-share.mjs <shareId 或完整分享 URL>
 */

import { readFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { join } from 'node:path'

const TICKET_PATH = join(homedir(), '.dsh', 'zhuiju-data', 'ticket.json')

// 动态 import 追剧插件内核，避免把它的路径写死进我们自己的源码依赖。
const AUTH = 'file:///E:/DSH_zone/dsh-zhuiju/lib/quark-auth.js'
const { loginWithTicket, resolveShare } = await import(AUTH)

const input = process.argv[2] ?? '4cb1bd70e3e2'
const shareUrl = /^https?:/i.test(input) ? input : `https://pan.quark.cn/s/${input}`

const raw = JSON.parse(readFileSync(TICKET_PATH, 'utf8'))
const ticket = String(raw?.ticket ?? '').trim()
if (ticket === '') {
  console.error('ticket.json 里没有 ticket 字段，先登录一次')
  process.exit(2)
}

console.log(`账号: ${raw?.nickname ?? '(未知)'}  票据来源: ${raw?.source ?? '(未知)'}`)
console.log(`目标分享: ${shareUrl}`)
console.log('')

const session = await loginWithTicket(ticket)
console.log(`换取会话: OK  uid尾号=${session.uidTail}  会员=${session.memberType}`)

const resolved = await resolveShare(session.cookie, shareUrl)

// resolveShare 的返回结构按文件树展开，这里做容错打印。
const files = Array.isArray(resolved?.files) ? resolved.files : []
const flat = []

function walk(list, prefix) {
  for (const node of list ?? []) {
    const name = String(node?.file_name ?? node?.name ?? '')
    const isDir = node?.dir === true || node?.file_type === 0
    const size = Number(node?.size ?? 0)
    flat.push({ name: `${prefix}${name}`, isDir, size, fid: node?.fid })
    if (isDir && Array.isArray(node?.children)) walk(node.children, `${prefix}${name}/`)
  }
}

walk(files, '')

console.log(`解析结果: ${files.length} 个顶层条目 / ${flat.length} 个节点`)
console.log('')

for (const node of flat.slice(0, 25)) {
  const kind = node.isDir ? '[目录]' : `${(node.size / 1024 / 1024).toFixed(1)} MB`
  console.log(`  ${kind.padEnd(12)} ${node.name}`)
}

if (flat.length > 25) console.log(`  … 还有 ${flat.length - 25} 个`)

const videoLike = flat.filter(n => !n.isDir && /\.(mp4|mkv|ts|m2ts|avi|mov|flv|webm)$/i.test(n.name))

console.log('')
console.log(`视频文件: ${videoLike.length} 个`)

const checks = [
  ['换到了会话 cookie', session.cookie.length > 0],
  ['解析出文件条目', files.length > 0],
  ['找到至少一个视频文件', videoLike.length > 0],
]

let failed = 0
for (const [name, ok] of checks) {
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}`)
  if (!ok) failed += 1
}

console.log('')
console.log(failed === 0 ? `全部 ${checks.length} 项通过` : `${failed} 项失败`)
console.log('（本次未转存、未创建分享，账号内容无变化）')
process.exit(failed === 0 ? 0 : 1)
