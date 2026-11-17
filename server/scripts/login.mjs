/**
 * 登录夸克网盘，把长期会话落到 server/var/session.json。
 *
 * ## 为什么要这一步
 *
 * 夸克有三层凭据：一次性 `service_ticket`、会话 cookie、登录页 cookie。
 * 只有会话 cookie 是长期的，而且它**必须由一个真实登录动作产生** ——
 * 扫码或验证码无法由程序代替。
 *
 * 所以这个脚本只做一件事：开一个受控浏览器窗口，你登录，它读 cookie，
 * 验证可用后写盘，然后自己关掉窗口。
 *
 * ## 窗口消失的正常时序
 *
 * 读到可用会话后会等几秒再关，让你看到「已登录」的反馈；
 * 如果它一闪而过就没了，说明 profile 里本来就有有效会话（那是好事）。
 *
 * 用法：node scripts/login.mjs
 */

import { mkdirSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = dirname(fileURLToPath(import.meta.url))
const VAR_DIR = join(HERE, '..', 'var')
const SESSION_PATH = join(VAR_DIR, 'session.json')

// 本项目自己的 profile，与 dsh-zhuiju 的分开，互不干扰。
const PROFILE_DIR = join(VAR_DIR, 'browser-profile')

const AUTH = 'file:///E:/DSH_zone/dsh-zhuiju/lib/cdp-login.js'
const { loginViaCdp } = await import(AUTH)

mkdirSync(PROFILE_DIR, { recursive: true })

console.log('打开夸克网盘登录窗口…')
console.log('请在窗口里完成登录（扫码 / 账号密码都行），成功后窗口会自己关。')
console.log(`profile 将持久化在: ${PROFILE_DIR}`)
console.log('')

let lastReason = ''

const result = await loginViaCdp({
  profileDir: PROFILE_DIR,
  headless: false,
  timeoutMs: 300_000,
  url: 'https://pan.quark.cn/',
  onState: state => {
    const reason = String(state?.reason ?? '')
    if (reason !== '' && reason !== lastReason) {
      lastReason = reason
      console.log(`  [状态] ${reason}`)
    }
  },
})

console.log('')

if (!result.ok) {
  console.error(`登录未完成: ${result.reason ?? '未知原因'}`)
  process.exit(1)
}

const account = result.account ?? {}

/** 只存长期会话与账号标识，不存一次性票据。 */
const session = {
  cookie: result.cookie,
  nickname: String(account.nickname ?? ''),
  memberType: String(account.memberType ?? ''),
  uidTail: String(account.uidTail ?? ''),
  savedAt: new Date().toISOString(),
}

writeFileSync(SESSION_PATH, JSON.stringify(session, null, 2), 'utf8')

console.log(`登录成功: ${session.nickname || '(无昵称)'}  会员=${session.memberType || '(未知)'}`)
console.log(`会话已写入: ${SESSION_PATH}`)

// 顺手验一次这个会话真能打接口，而不只是格式对。
const { probeSession } = await import(AUTH)
const probed = await probeSession(session.cookie)

console.log('')
console.log(`会话可用性: ${probed.usable ? 'PASS' : 'FAIL'}  ${probed.reason ?? ''}`)
process.exit(probed.usable ? 0 : 1)
