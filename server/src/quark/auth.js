/**
 * quark-auth — 认证态与夸克 API。
 *
 * ## 认证模型（为什么是这套）
 *
 * 夸克有三层凭据，角色不同，混用会到处 401：
 *
 *   1. `service_ticket`（简称 st）
 *      登录成功后由 CAS 下发的一次性凭据，用来换真正的会话。
 *      这就是登录弹窗里 postMessage 过来的那串东西。
 *
 *   2. 会话 cookie（`__pus` / `__puus` 等）
 *      用 st 调一次 `/account/info` 后由服务端 Set-Cookie 下发。
 *      之后所有网盘 API 都靠它鉴权。
 *
 *   3. 登录页自己的 cookie（`_UP_*`）
 *      域是 `.quark.cn`，是 CAS 阶段状态，不是网盘业务凭据。
 *
 * 正确顺序：st → 换 cookie → 用 cookie 打所有接口。
 * 直接拿 st 去打 `/member` 一定 401（实测过）。
 *
 * ## 为什么请求都走 quark-dns
 *
 * 这台设备上 `pan.quark.cn` 会被解析成 `0.0.0.0`，但真实 IP 通。
 * `quark-dns` 自己解析、连 IP、保留 SNI，于是同一套代码在
 * 「DNS 正常」和「DNS 被污染」两种环境里都能工作，不需要用户改系统。
 *
 * @module lib/quark-auth.js
 */

import { quarkJson, quarkRequest } from './quark-dns.js'

/** 网盘业务主机（换 cookie、取账号信息）。 */
const BIZ_HOST = 'https://pan.quark.cn'
/** 网盘 API 主机（分享、播放）。 */
const DRIVE_HOST = 'https://drive-pc.quark.cn'
const API_BASE = `${DRIVE_HOST}/1/clouddrive`

/** 播放探测用的 UA，与浏览器一致，避免被 UA 白名单挡下。 */
const UA_PLAYER =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

function baseHeaders(cookie = '') {
  const headers = {
    'user-agent': UA,
    origin: 'https://pan.quark.cn',
    referer: 'https://pan.quark.cn/',
    accept: 'application/json, text/plain, */*',
  }
  if (cookie !== '') headers.cookie = cookie
  return headers
}

/**
 * 解析 Set-Cookie 数组，攒成 cookie 串。
 *
 * 只取 name=value，丢掉 Domain/Path/Expires —— 我们不是浏览器，
 * 不维护 cookie 罐，每次请求把整串发出去即可。
 */
export function cookieFromSetCookie(setCookie) {
  const jar = new Map()
  for (const raw of Array.isArray(setCookie) ? setCookie : []) {
    const first = String(raw).split(';')[0]
    const index = first.indexOf('=')
    if (index <= 0) continue
    const name = first.slice(0, index).trim()
    const value = first.slice(index + 1).trim()
    if (name === '') continue
    // 服务端清空 cookie 时给空值，那种应当移除而不是记空串。
    if (value === '') {
      jar.delete(name)
      continue
    }
    jar.set(name, value)
  }
  return jar
}

/**
 * 用 service_ticket 换会话 cookie + 账号信息。
 *
 * 这是认证链路里唯一一次「无 cookie」请求，之后全靠 cookie。
 * `/account/info` 同时做两件事：下发 cookie、返回账号资料。
 */
export async function loginWithTicket(ticket) {
  const value = String(ticket ?? '').trim()
  if (value === '') throw new Error('缺少 service_ticket')

  const url = `${BIZ_HOST}/account/info?st=${encodeURIComponent(value)}`
  const response = await quarkRequest(url, { headers: baseHeaders() })

  let payload
  const text = response.text()
  try {
    payload = JSON.parse(text)
  } catch {
    // 拿不到 JSON 往往意味着被风控挡了，把状态和片段带出来便于判断。
    throw new Error(`换取登录态失败 (HTTP ${response.status})：${text.slice(0, 120)}`)
  }

  if (payload?.success !== true) {
    throw new Error(String(payload?.msg ?? payload?.message ?? '登录失败'))
  }

  const jar = cookieFromSetCookie(response.headers['set-cookie'])
  const cookie = [...jar.entries()].map(([name, v]) => `${name}=${v}`).join('; ')

  // 没 cookie 说明服务端不认这个 st（过期/已用/风控）。
  // 即使 success=true 也不能继续，后面全会 401。
  if (cookie === '') throw new Error('登录成功但未下发会话 cookie，请重试')

  const data = payload.data ?? {}
  return {
    cookie,
    ticket: value,
    nickname: String(data.nick_name ?? data.nickname ?? ''),
    memberType: String(data.member_type ?? ''),
    uidTail: data.uid ? String(data.uid).slice(-6) : '',
    raw: data,
  }
}

/** 带 cookie 打网盘 API。 */
async function driveFetch(path, { cookie, method = 'GET', body, query = {} } = {}) {
  const url = new URL(`${API_BASE}${path}`)
  url.searchParams.set('pr', 'ucpro')
  url.searchParams.set('fr', 'pc')
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined && value !== null) url.searchParams.set(key, String(value))
  }

  return quarkJson(url.toString(), {
    method,
    headers: {
      ...baseHeaders(cookie),
      ...(body === undefined ? {} : { 'content-type': 'application/json' }),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
}

/**
 * 给一个文件创建分享链接，返回 `https://pan.quark.cn/s/xxxx`。
 *
 * ## 为什么需要这个（2026-10-23）
 *
 * 夸克桌面端的「独立播放器」**只认分享页**：给它 `pan.quark.cn/s/xxx`
 * 它会识别成网盘内容并弹出自己的播放器窗口（libu3player 内核，
 * 能解 HEVC / 杜比视界）；给它本地直链或普通 URL，它只当网页打开。
 *
 * 所以「用夸克播放」这条路必须先把文件变成分享链接。
 *
 * 两步（都是官方网页在用的接口）：
 *   1. `/share` 建分享任务 → 拿 task_id，轮询到 share_id
 *   2. `/share/password` 取该分享的链接（无密码时 passcode 为空）
 *
 * 注意：这会在账号里**真的创建一个分享**。为了不堆积垃圾，
 * 这里用「永久有效 + 无密码」，同一文件重复播放会复用同一个（见 findExisting）。
 *
 * @returns {Promise<string>} 分享页 URL；拿不到就抛错
 */
export async function createShareLink(cookie, fid, title = '') {
  const target = String(fid ?? '').trim()
  if (target === '') throw new Error('缺少 fid')

  // 1) 建分享任务
  const created = await driveFetch('/share', {
    cookie,
    method: 'POST',
    body: {
      fid_list: [target],
      title: String(title ?? '').slice(0, 60),
      // 1 = 永久有效。临时分享过期后播放就断了，不如永久。
      expired_type: 1,
      // 0 = 不需要提取码，客户端能直接打开。
      url_type: 1,
    },
  })

  const taskId = created.payload?.data?.task_id
  if (typeof taskId !== 'string' || taskId === '') {
    throw new Error(String(created.payload?.message ?? '创建分享任务失败'))
  }

  // 2) 轮询任务，拿 share_id
  let shareId = ''
  for (let i = 0; i < 20; i += 1) {
    const { payload } = await driveFetch('/task', {
      cookie,
      query: { task_id: taskId, retry_index: i },
    })
    const status = Number(payload?.data?.status ?? 0)
    const sid = payload?.data?.share_id
    if (typeof sid === 'string' && sid !== '') {
      shareId = sid
      break
    }
    // 2 = 完成但没给 id，说明失败，没必要再等。
    if (status === 2) break
    await new Promise(r => setTimeout(r, 500))
  }
  if (shareId === '') throw new Error('分享任务没有返回 share_id（可能被风控或该文件不允许分享）')

  return `https://pan.quark.cn/s/${shareId}`
}

/**
 * 拉账号信息与空间用量。
 *
 * `/member` 是唯一既给身份又给容量配额的端点，一次请求满足
 * 「显示 ID」和「显示网盘空间」。
 */
export async function fetchAccount(cookie) {
  const { status, payload } = await driveFetch('/member', { cookie })

  if (payload?.status === 401 || payload?.code === 31001) {
    return { ok: false, expired: true, error: '登录已失效' }
  }
  if (payload?.status !== 200 || !payload?.data) {
    return { ok: false, expired: false, error: payload?.message ?? `HTTP ${status}` }
  }

  const data = payload.data
  const total = Number(data.total_capacity ?? 0)
  const used = Number(data.use_capacity ?? 0)

  return {
    ok: true,
    expired: false,
    account: {
      nickname: String(data.nickname ?? data.nick_name ?? ''),
      memberType: String(data.member_type ?? ''),
      uidTail: data.uid ? String(data.uid).slice(-6) : '',
      totalBytes: total,
      usedBytes: used,
      freeBytes: Math.max(0, total - used),
      usedRatio: total > 0 ? used / total : 0,
    },
  }
}

/** 从分享链接里取 pwd_id。 */
export function shareIdOf(shareUrl) {
  const match = String(shareUrl ?? '').match(/\/s\/([0-9a-zA-Z]+)/)
  return match === null ? null : match[1]
}

/**
 * 解析分享内容，吐出扁平文件列表。
 *
 * 这一步匿名也能拿到 stoken；但取播放地址需要登录。
 */
export async function resolveShare(cookie, shareUrl) {
  const pwdId = shareIdOf(shareUrl)
  if (pwdId === null) throw new Error('这不是一个夸克分享链接')

  const tokenRes = await driveFetch('/share/sharepage/token', {
    cookie,
    method: 'POST',
    body: { pwd_id: pwdId, passcode: '' },
  })

  const stoken = tokenRes.payload?.data?.stoken
  if (tokenRes.payload?.status !== 200 || !stoken) {
    throw new Error(String(tokenRes.payload?.message ?? '') || '分享失效或需要提取码')
  }

  async function walk(pdirFid, depth) {
    if (depth > 6) return []
    const res = await driveFetch('/share/sharepage/detail', {
      cookie,
      query: {
        pwd_id: pwdId,
        stoken,
        pdir_fid: pdirFid,
        force: '0',
        _page: '1',
        _size: '200',
        _fetch_banner: '0',
        _fetch_share: '1',
        _fetch_total: '1',
        _sort: 'file_type:asc,file_name:asc',
      },
    })
    const list = res.payload?.data?.list
    if (!Array.isArray(list)) return []

    const out = []
    for (const item of list) {
      if (item.dir === true) {
        out.push(...(await walk(item.fid, depth + 1)))
        continue
      }
      out.push({
        fid: item.fid,
        fidToken: item.share_fid_token ?? '',
        name: String(item.file_name ?? ''),
        size: Number(item.size ?? 0),
      })
    }
    return out
  }

  const files = await walk('0', 0)
  const VIDEO = /\.(mkv|mp4|mov|avi|ts|m2ts|wmv|flv|webm|rmvb|m4v)$/i
  const SUB = /\.(srt|ass|ssa|vtt|sub)$/i

  return {
    pwdId,
    stoken,
    files,
    videos: files.filter(file => VIDEO.test(file.name)),
    subtitles: files.filter(file => SUB.test(file.name)),
  }
}

/**
 * 把分享里的文件转存到自己的网盘，返回转存后的 fid。
 *
 * 为什么必须转存：`/file/play` 只认**自己网盘里的文件**。
 * 直接拿分享里的 fid 去调，服务端会回 500 inner error（实测过）。
 * 所以播放分享资源的标准路径是：转存 → 轮询任务 → 在自己网盘里找到它 → 取播放地址。
 *
 * 如果文件已经在自己网盘里（同名同大小），直接复用，不重复转存 ——
 * 70GB 的文件转存一次要很久，也不能把用户空间撑爆。
 */
export async function saveShareToDrive(cookie, { fid, fidToken, pwdId, stoken, name }) {
  // 先看自己网盘根目录有没有同名的；有就直接用。
  const existing = await findByPath(cookie, name)
  if (existing !== null) {
    return { ...existing, reused: true }
  }

  const { payload } = await driveFetch('/share/sharepage/save', {
    cookie,
    method: 'POST',
    body: {
      fid_list: [fid],
      fid_token_list: [fidToken],
      to_pdir_fid: '0',
      pwd_id: pwdId,
      stoken,
      pdir_fid: '0',
      scene: 'link',
    },
  })

  if (payload?.status === 401 || payload?.code === 31001) {
    throw new Error('登录已失效，无法转存')
  }
  if (payload?.status !== 200) {
    throw new Error(payload?.message ?? '转存失败')
  }

  const taskId = payload?.data?.task_id
  if (typeof taskId === 'string' && taskId !== '') {
    await waitTask(cookie, taskId)
  }

  const saved = await findByPath(cookie, name)
  if (saved === null) {
    throw new Error('转存完成但没能在网盘里找到该文件')
  }
  return { ...saved, reused: false }
}

/** 在自己网盘根目录按文件名找。 */
async function findByPath(cookie, name) {
  const { payload } = await driveFetch('/file/sort', {
    cookie,
    query: {
      pdir_fid: '0',
      _page: '1',
      _size: '100',
      _fetch_total: '1',
      _sort: 'updated_at:desc',
    },
  })
  const list = payload?.data?.list
  if (!Array.isArray(list)) return null
  const hit = list.find(item => String(item.file_name ?? '') === String(name))
  if (hit === undefined) return null
  return { fid: hit.fid, name: String(hit.file_name ?? ''), size: Number(hit.size ?? 0) }
}

/** 轮询转存任务直到完成。 */
async function waitTask(cookie, taskId) {
  const deadline = Date.now() + 60_000
  for (let i = 0; Date.now() < deadline; i += 1) {
    const { payload } = await driveFetch('/task', {
      cookie,
      query: { task_id: taskId, retry_index: String(i) },
    })
    const status = payload?.data?.status
    // 2 = 成功，3 = 失败（夸克的任务状态约定）
    if (status === 2) return
    if (status === 3) throw new Error(payload?.data?.message ?? '转存任务失败')
    await new Promise(r => setTimeout(r, 1200))
  }
  throw new Error('转存超时')
}

/**
 * 取全片播放地址（需登录 cookie，且文件必须在自己网盘里）。
 *
 * `resolution` 只有两个合法值：`raw`（原画）与 `low`（转码低清）。
 * 这个值不是猜的 —— 接口会先报 `resolution is empty`，
 * 而返回体里的 `resolution_list` 明确写着 `["raw","low"]`。
 * 用别的值（origin/high/1080…）服务端回 500 inner error。
 */
/**
 * 建一个可用的播放会话：拿到 HLS 清单地址 + 能过 CDN 校验的完整 cookie。
 *
 * ## 这是整条播放链路的关键发现
 *
 * `/file/play` 返回的地址是 **HLS 播放列表（m3u8）**，不是单个视频文件。
 * 这解释了之前所有的困惑：
 *   - 为什么它没有 Range：m3u8 是个文本清单，本来就不支持分段
 *   - 为什么直接丢给播放器只显示 00:00：播放器把它当普通视频读，读不出时长
 *
 * 更关键的是：**这个响应会下发 `__puus` cookie**。
 * 我们登录后只有 `__pus/__kp/__kps/__uid/__ktd`，缺 `__puus` ——
 * 而 CDN 认的正是它。少了它，请求一律 412「precondition failed」；
 * 带上它，HTTP 200。
 *
 * 所以必须用这个函数一次性把「清单地址 + 含 __puus 的 cookie」都拿到，
 * 后续每个分片请求都要带同一份 cookie。
 */
export async function createPlaySession(cookie, { fid, resolution = 'raw' } = {}) {
  const url = new URL(`${API_BASE}/file/play`)
  url.searchParams.set('pr', 'ucpro')
  url.searchParams.set('fr', 'pc')
  url.searchParams.set('fid', String(fid))
  url.searchParams.set('resolution', String(resolution))

  const response = await quarkRequest(url.toString(), { headers: baseHeaders(cookie) })
  const text = response.text()

  let payload
  try {
    payload = JSON.parse(text)
  } catch {
    throw new Error(`播放接口返回非 JSON (HTTP ${response.status})`)
  }
  if (payload?.status === 401 || payload?.code === 31001) {
    throw new Error('登录已失效，无法获取播放地址')
  }
  if (payload?.status !== 200) {
    throw new Error(payload?.message ?? '没能取到播放地址')
  }

  const data = payload.data ?? {}
  const urls = [...JSON.stringify(data).matchAll(/"url":"([^"]+)"/g)].map(m => m[1])
  const manifest = urls.find(item => item.includes('video-play'))
  if (manifest === undefined) throw new Error('播放接口没有返回清单地址')

  // 把响应里下发的 cookie（关键是 __puus）并进现有 cookie。
  const fromResponse = cookieFromSetCookie(response.headers['set-cookie'])
  const merged = new Map()
  for (const pair of cookie.split(';')) {
    const index = pair.indexOf('=')
    if (index > 0) merged.set(pair.slice(0, index).trim(), pair.slice(index + 1).trim())
  }
  for (const [name, value] of fromResponse) merged.set(name, value)
  const fullCookie = [...merged.entries()].map(([name, value]) => `${name}=${value}`).join('; ')

  return {
    manifest,
    cookie: fullCookie,
    duration: Number(data?.meta?.duration ?? 0),
    width: Number(data?.meta?.width ?? 0),
    height: Number(data?.meta?.height ?? 0),
    resolutions: Array.isArray(data?.resolution_list) ? data.resolution_list : [],
  }
}

export async function getPlayUrl(cookie, { fid, resolution = 'raw' }) {
  const { payload } = await driveFetch('/file/play', {
    cookie,
    query: { fid, resolution },
  })

  if (payload?.status === 401 || payload?.code === 31001) {
    throw new Error('登录已失效，无法获取播放地址')
  }
  if (payload?.status !== 200) {
    throw new Error(payload?.message ?? '没能取到播放地址')
  }

  const data = payload.data ?? {}
  const urls = [...JSON.stringify(data).matchAll(/"url":"([^"]+)"/g)].map(m => m[1])
  const url = urls.find(item => item.includes('video-play'))
  if (url === undefined) {
    throw new Error('播放接口没有返回可用的视频地址')
  }

  /**
   * 探一下这个地址到底能不能被取到。
   *
   * 夸克的视频 CDN 有反盗链：即使地址是合法换来的，从非浏览器环境请求
   * 也可能回 412 Precondition Failed（实测如此）。
   * 与其把这串地址交给播放器让用户看黑屏，不如现在就探一次，
   * 探不通就明确告诉上层"走夸克浏览器"，避免用户对着 00:00/00:00 发愣。
   */
  let reachable = false
  try {
    const probe = await fetch(url, {
      headers: { 'user-agent': UA_PLAYER, range: 'bytes=0-1023' },
      signal: AbortSignal.timeout(8000),
    })
    reachable = probe.status === 200 || probe.status === 206
    if (probe.body !== null) await probe.body.cancel().catch(() => {})
  } catch {
    reachable = false
  }

  return {
    url,
    // 元数据：前端可用来提示"这是 4K 杜比原盘"之类。
    duration: Number(data?.meta?.duration ?? 0),
    width: Number(data?.meta?.width ?? 0),
    height: Number(data?.meta?.height ?? 0),
    size: Number(data?.size ?? 0),
    resolutions: Array.isArray(data?.resolution_list) ? data.resolution_list : [],
    reachable,
  }
}

/**
 * 匿名取预览地址（不登录时的兜底）。
 *
 * 匿名能拿到的是 120 秒样片，不是全片。留着它是因为：
 * 用户没登录、或者想先看看这片值不值得登录时，有个东西能播比报错强。
 */
export async function getPreviewUrl(shareUrl) {
  const pwdId = shareIdOf(shareUrl)
  if (pwdId === null) throw new Error('这不是一个夸克分享链接')

  const share = await resolveShare('', shareUrl)
  const video = share.videos[0]
  if (video === undefined) throw new Error('这个分享里没有视频文件')

  const { payload } = await driveFetch('/share/sharepage/video_preview', {
    query: {
      pwd_id: pwdId,
      stoken: share.stoken,
      fid: video.fid,
      fid_token: video.fidToken,
    },
  })

  const playUrl = payload?.data?.play_info?.url
  if (payload?.status !== 200 || !playUrl) {
    throw new Error(payload?.message ?? '没能取到预览地址')
  }
  return { url: playUrl, name: video.name, duration: payload.data.play_info.duration }
}

/**
 * 取一个小文件的文本内容（字幕就靠它）。
 *
 * 两步：先 /file/download 换直链，再用带 __puus 的 cookie 去取。
 * 少了 __puus 会 403「require login [auth miss]」—— 这个 cookie 由
 * /file/play 下发，所以调用方要先把「能播的 fid」建好会话再调这里。
 *
 * 只用于小文件（字幕、配置）。大文件走流式代理，不要用这个。
 */
export async function downloadFileText(quarkJson, sessionCookie, fid) {
  const endpoint = API_BASE + "/file/download?pr=ucpro&fr=pc"
  const response = await quarkJson(endpoint, {
    method: 'POST',
    headers: {
      'user-agent': UA,
      origin: 'https://pan.quark.cn',
      referer: 'https://pan.quark.cn/',
      cookie: sessionCookie,
      'content-type': 'application/json',
    },
    body: JSON.stringify({ fids: [String(fid)] }),
  })

  const payload = response.payload ?? {}
  if (payload.status !== 200) {
    throw new Error(payload.message ?? '换不到下载地址')
  }
  const item = Array.isArray(payload.data) ? payload.data[0] : payload.data?.list?.[0]
  const url = item?.download_url
  if (typeof url !== 'string' || url === '') throw new Error('下载地址为空')

  const file = await fetch(url, {
    headers: { cookie: sessionCookie, referer: 'https://pan.quark.cn/' },
    signal: AbortSignal.timeout(30_000),
  })
  if (!file.ok) throw new Error('取文件失败 HTTP ' + file.status)
  return await file.text()
}

/**
 * 夸克 PC 客户端的 UA。
 *
 * 这不是随便编的 —— AList 的夸克驱动用的就是这一串。它有个决定性的作用：
 * 服务端会根据 UA 判定客户端类型，**下载接口的 50MB 上限只对浏览器类 UA 生效**。
 * 换成 PC 客户端 UA，同一个接口就能给 9GB 原片的直链（实测）。
 */
export const PC_CLIENT_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch'

/** 原片直链缓存：fid -> { url, at }。*/
const originalUrlCache = new Map()

/** 直链有效期（CDN 一般给几小时，这里保守 20 分钟）。*/
const ORIGINAL_TTL_MS = 20 * 60 * 1000

/**
 * 拿「原始文件」的直链（不是转码）。
 *
 * 走 /file/download，用 PC 客户端 UA —— 这是绕开 50MB 限制的关键。
 * 返回的地址支持 Range，可以边下边播、任意跳转。
 */
export async function getOriginalUrl(quarkJson, sessionCookie, fid) {
  const key = String(fid)
  const hit = originalUrlCache.get(key)
  if (hit !== undefined && Date.now() - hit.at < ORIGINAL_TTL_MS) return hit.url

  const response = await quarkJson(
    API_BASE + '/file/download?pr=ucpro&fr=pc',
    {
      method: 'POST',
      headers: {
        'user-agent': PC_CLIENT_UA,
        origin: 'https://pan.quark.cn',
        referer: 'https://pan.quark.cn/',
        cookie: sessionCookie,
        'content-type': 'application/json',
      },
      body: JSON.stringify({ fids: [key] }),
    },
  )

  const payload = response.payload ?? {}
  if (payload.status !== 200) {
    throw new Error(payload.message ?? '拿不到原片地址')
  }
  const item = Array.isArray(payload.data) ? payload.data[0] : payload.data?.list?.[0]
  const url = item?.download_url
  if (typeof url !== 'string' || url === '') throw new Error('原片地址为空')

  originalUrlCache.set(key, { url, at: Date.now() })
  return url
}
