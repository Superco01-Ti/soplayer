/**
 * 从设备上取真机登录态，直接验夸克两个关键接口。
 *
 * 为什么在 PC 上验而不是在 App 里点：
 *   · `adb input tap` 在 Compose 列表上坐标不稳定，点不中
 *   · 这两个接口是整条链路的命门，值得脱离 UI 单独确认
 *
 * 只读：列网盘目录、取播放会话。不转存、不删除、不改任何东西。
 *
 * 用法：node scripts/probe-device-api.mjs
 */

import { execFileSync } from 'node:child_process'

const ADB = `${process.env.LOCALAPPDATA}\\Android\\Sdk\\platform-tools\\adb.exe`
const DEVICE = '192.168.1.16:5555'
const API = 'https://drive-pc.quark.cn/1/clouddrive'

const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

/** 从设备的 shared_prefs 里读 cookie。 */
function readCookie() {
  const xml = execFileSync(
    ADB,
    ['-s', DEVICE, 'shell', 'run-as app.quarkcinema cat shared_prefs/quark_session.xml'],
    { encoding: 'utf8' },
  )
  const m = xml.match(/<string name="cookie">([^<]+)<\/string>/)
  if (!m) throw new Error('设备上没找到 cookie，先在 App 里登录')
  return m[1]
}

function headers(cookie) {
  return {
    'user-agent': UA,
    origin: 'https://pan.quark.cn',
    referer: 'https://pan.quark.cn/',
    accept: 'application/json, text/plain, */*',
    cookie,
  }
}

async function main() {
  const cookie = readCookie()
  console.log(`cookie 长度 ${cookie.length}`)
  console.log('')

  // ---- 1. 列网盘根目录
  const sortUrl = `${API}/file/sort?pr=ucpro&fr=pc&pdir_fid=0&_page=1&_size=100&_fetch_total=1&_sort=file_type:asc,updated_at:desc`
  const sortRes = await fetch(sortUrl, { headers: headers(cookie) })
  const sortJson = await sortRes.json()

  console.log(`[列表] HTTP ${sortRes.status} status=${sortJson.status} code=${sortJson.code}`)
  if (sortJson.status !== 200) {
    console.log(`  失败: ${sortJson.message ?? ''}`)
  }

  const list = sortJson?.data?.list ?? []
  console.log(`[列表] 根目录 ${list.length} 个条目`)

  const videos = []
  for (const item of list.slice(0, 30)) {
    const isDir = item.dir === true || item.file_type === 0
    console.log(`  ${isDir ? '[目录]' : '[文件]'} ${item.file_name}  (${item.size ?? 0} B)`)
    if (!isDir) videos.push(item)
  }

  // ---- 2. 挑一个视频取播放会话
  const target = videos.find(v => /\.(mp4|mkv|ts|m2v|mov|avi)$/i.test(v.file_name ?? ''))
  console.log('')
  if (!target) {
    console.log('[播放] 根目录没有视频文件，跳过（先转存一个片子再试）')
    return
  }

  console.log(`[播放] 目标: ${target.file_name}  fid=${target.fid}`)
  const playUrl =
    `${API}/file/play?pr=ucpro&fr=pc&fid=${encodeURIComponent(target.fid)}&resolution=raw`
  const playRes = await fetch(playUrl, { headers: headers(cookie) })
  const playJson = await playRes.json()

  console.log(`[播放] HTTP ${playRes.status} status=${playJson.status} code=${playJson.code}`)
  if (playJson.status !== 200) {
    console.log(`  失败: ${playJson.message ?? ''}`)
    return
  }

  const dump = JSON.stringify(playJson.data ?? {})
  const urls = [...dump.matchAll(/"url":"([^"]+)"/g)].map(m => m[1].replaceAll('\\/', '/'))
  const manifest = urls.find(u => u.includes('video-play'))

  console.log(`[播放] 清单地址: ${manifest ? '已拿到' : '未拿到'}`)
  if (manifest) console.log(`  ${manifest.slice(0, 110)}…`)

  // __puus 是 CDN 校验的关键，看响应有没有下发
  const setCookie = playRes.headers.getSetCookie?.() ?? []
  const names = setCookie.map(c => c.split('=')[0])
  console.log(`[播放] 响应下发 cookie: ${names.join(', ') || '(无)'}`)
  console.log(`[播放] 含 __puus: ${names.includes('__puus') ? '是' : '否'}`)

  if (manifest) {
    // 拿清单验证 CDN 是否放行（只取前 1KB）
    const merged = mergePuus(cookie, setCookie)
    const probe = await fetch(manifest, {
      headers: { 'user-agent': UA, referer: 'https://pan.quark.cn/', cookie: merged, range: 'bytes=0-1023' },
    })
    console.log(`[CDN] 清单请求 HTTP ${probe.status}`)
    if (probe.status === 200 || probe.status === 206) {
      const text = await probe.text()
      console.log(`[CDN] 内容前 80 字符: ${text.slice(0, 80).replaceAll('\n', ' ')}`)
    }
  }
}

/** 把 /file/play 下发的 __puus 并进原 cookie。 */
function mergePuus(cookie, setCookie) {
  const jar = new Map()
  for (const pair of cookie.split(';')) {
    const i = pair.indexOf('=')
    if (i > 0) jar.set(pair.slice(0, i).trim(), pair.slice(i + 1).trim())
  }
  for (const raw of setCookie) {
    const first = raw.split(';')[0]
    const i = first.indexOf('=')
    if (i > 0) jar.set(first.slice(0, i).trim(), first.slice(i + 1).trim())
  }
  return [...jar.entries()].map(([k, v]) => `${k}=${v}`).join('; ')
}

main().catch(e => {
  console.error('失败:', e.message)
  process.exit(1)
})
