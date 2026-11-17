/**
 * 验证「换 stoken → 列根目录 → 列子目录」这条链路。
 *
 * 这是修 `guest missing pwd_id or stoken` 的确定性验证：
 * 不靠 UI 坐标，直接打 API。单个分享、串行、失败即停 —— 不压测。
 *
 * 用法：node scripts/probe-share-chain.mjs <shareId>
 */

import { execFileSync } from 'node:child_process'

const ADB = `${process.env.LOCALAPPDATA}\\Android\\Sdk\\platform-tools\\adb.exe`
const DEVICE = '192.168.1.16:5555'
const API = 'https://drive-pc.quark.cn/1/clouddrive'
const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

const shareId = process.argv[2]
if (!shareId) {
  console.error('用法: node scripts/probe-share-chain.mjs <shareId>')
  process.exit(1)
}

function readCookie() {
  const xml = execFileSync(
    ADB,
    ['-s', DEVICE, 'shell', 'run-as app.quarkcinema cat shared_prefs/quark_session.xml'],
    { encoding: 'utf8' },
  )
  const m = xml.match(/<string name="cookie">([^<]+)<\/string>/)
  if (!m) throw new Error('设备上没找到 cookie')
  return m[1]
}

const cookie = readCookie()
const H = {
  'user-agent': UA,
  origin: 'https://pan.quark.cn',
  referer: 'https://pan.quark.cn/',
  accept: 'application/json, text/plain, */*',
  cookie,
}

async function json(url, init = {}) {
  const res = await fetch(url, { headers: H, ...init })
  return res.json()
}

async function main() {
  console.log(`shareId: ${shareId}`)
  console.log('')

  // ① 换 stoken —— 这就是之前漏掉的一步
  const token = await json(
    `${API}/share/sharepage/token?pr=ucpro&fr=pc`,
    {
      method: 'POST',
      headers: { ...H, 'content-type': 'application/json; charset=utf-8' },
      body: JSON.stringify({ pwd_id: shareId, passcode: '' }),
    },
  )
  const stoken = token?.data?.stoken ?? ''
  console.log(`[token] status=${token.status} code=${token.code} stoken=${stoken ? '拿到' : '空'}`)
  if (token.status !== 200 || !stoken) {
    console.log(`  失败: ${token.message ?? ''}`)
    return
  }

  // ② 列根目录
  const root = await listDir(stoken, '0')
  if (!root) return

  // ③ 有子目录就列第一个子目录
  const firstDir = root.find(x => x.isDir)
  if (firstDir) {
    console.log(`\n[子目录] ${firstDir.name}`)
    const sub = await listDir(stoken, firstDir.fid)
    if (sub) console.log(`  共 ${sub.length} 个条目`)
  } else {
    console.log('\n[子目录] 根目录没有子目录，跳过')
  }
}

async function listDir(stoken, pdirFid) {
  const q = new URLSearchParams({
    pr: 'ucpro', fr: 'pc',
    pwd_id: shareId, stoken,
    pdir_fid: pdirFid,
    force: '0', _page: '1', _size: '200',
    _fetch_banner: '0', _fetch_share: '1', _fetch_total: '1',
    _sort: 'file_type:asc,file_name:asc',
  })
  const data = await json(`${API}/share/sharepage/detail?${q}`)
  const label = pdirFid === '0' ? '根目录' : `子目录 ${pdirFid.slice(0, 8)}`

  console.log(`[${label}] status=${data.status} code=${data.code}`)
  if (data.status !== 200) {
    console.log(`  失败: ${data.message ?? ''}`)
    return null
  }

  const list = data?.data?.list ?? []
  console.log(`[${label}] ${list.length} 个条目`)
  for (const item of list.slice(0, 12)) {
    const isDir = item.dir === true || item.file_type === 0
    console.log(`  ${isDir ? '[目录]' : '[文件]'} ${(item.file_name ?? '').slice(0, 60)}`)
  }
  return list.map(x => ({ ...x, isDir: x.dir === true || x.file_type === 0 }))
}

main().catch(e => {
  console.error('失败:', e.message)
  process.exit(1)
})
