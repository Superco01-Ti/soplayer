/**
 * 探针：从已持久化的浏览器 profile 读回可用的夸克会话。
 *
 * 一次性 service_ticket 早已过期，但 profile 里的会话 cookie 是长期的 ——
 * 这正是「登录一次长期有效」的实现方式。这里以 headless 读原 profile，
 * 只取 cookie 并问服务器是否可用，读完立即关闭浏览器，不写任何东西。
 *
 * 用法：node scripts/probe-session.mjs
 */

import { homedir } from 'node:os'
import { join } from 'node:path'

const AUTH = 'file:///E:/DSH_zone/dsh-zhuiju/lib/cdp-login.js'
const { loginViaCdp } = await import(AUTH)

const profileDir = join(homedir(), '.dsh', 'zhuiju-data', 'browser-profile')

console.log(`profile: ${profileDir}`)
console.log('以 headless 读取会话，读完即关…')
console.log('')

const result = await loginViaCdp({
  profileDir,
  headless: true,
  timeoutMs: 45_000,
  url: 'https://pan.quark.cn/',
  onState: state => {
    if (state?.reason) console.log(`  [状态] ${state.reason}`)
  },
})

console.log('')
console.log(`ok=${result.ok}  reason=${result.reason ?? ''}`)
console.log(`昵称=${result.account?.nickname ?? '(无)'}  会员=${result.account?.memberType ?? '(无)'}`)
console.log(`cookie 长度=${String(result.cookie ?? '').length}`)

const checks = [
  ['读到账号信息', Boolean(result.account?.nickname)],
  ['拿到会话 cookie', String(result.cookie ?? '').length > 100],
]

let failed = 0
console.log('')
for (const [name, ok] of checks) {
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}`)
  if (!ok) failed += 1
}

console.log('')
console.log(failed === 0 ? `全部 ${checks.length} 项通过` : `${failed} 项失败`)
process.exit(failed === 0 ? 0 : 1)
