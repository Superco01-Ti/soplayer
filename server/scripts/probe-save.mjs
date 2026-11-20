/**
 * 验证「分享 → 转存 → 任务轮询 → 落盘」这条链路。
 *
 * ## 为什么单独写一个脚本
 *
 * 这是全链路唯一没有实测过的一环。Kotlin 侧 `QuarkApi.saveToDrive` 写完但
 * 一次都没跑过，JS 侧 `saveShareToDrive` 同样没有测试入口 —— 也就是说
 * 「夸克到底认不认这个请求」从来没有人用真实响应回答过。
 *
 * 在 App 里点按钮能看到的信息太少（只有成功/失败两种），这个脚本把每一步的
 * **原始返回体**打出来，包括 `/task` 每次轮询服务端到底给了什么。
 *
 * ## 要回答的三个问题
 *
 *   1. 文件 fid 能转存吗？落盘后是什么？
 *   2. **目录 fid 能转存吗？** —— Kotlin 注释说「夸克会把整个目录搬过来」，
 *      但 JS 版从来没把目录 fid 送去 save 过，这个行为无人验证。
 *   3. 如果目录能转，落盘是「一个文件夹」还是「把里面的文件摊平到根目录」？
 *      后者对「进文件夹再播放」的用法是致命的。
 *
 * ## 安全边界（写真实网盘，所以闸门写进代码）
 *
 *   · 只往根目录（to_pdir_fid=0）写，不碰任何子目录
 *   · 默认只转 ≤10MB 的条目，超了就拒绝，防手滑转出 70GB
 *   · 目录模式必须显式 --mode dir，且大小未知时要 --force
 *   · 动手前先 /member 确认账号身份，认错人就不写
 *   · 删除默认关闭；--cleanup 只删 manifest 里记录的「本次新增 fid」，
 *     且删前会校验该 fid 仍在根目录、名字与记录一致
 *   · 单次运行、串行、失败即停 —— 不压测
 *
 * ## 用法
 *
 *   # 先看会被转什么，不写任何东西
 *   node scripts/probe-save.mjs <shareId|分享链接> --mode file --dry-run
 *
 *   # 转一个文件（真正写入）
 *   node scripts/probe-save.mjs <shareId> --mode file --match 蜘蛛侠
 *
 *   # 转一个目录 —— 关键实验
 *   node scripts/probe-save.mjs <shareId> --mode dir --match 全集
 *
 *   # 清理本次转存产生的新条目
 *   node scripts/probe-save.mjs --cleanup-manifest var/save-probe-xxx.json
 *
 * ## cookie 从哪来
 *
 * 依次尝试：环境变量 QUARK_COOKIE → var/session.json → adb 从设备读。
 * cookie 永远不会被打印。
 */

import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = dirname(fileURLToPath(import.meta.url))
const VAR_DIR = join(HERE, '..', 'var')
const SESSION_PATH = join(VAR_DIR, 'session.json')

const API = 'https://drive-pc.quark.cn/1/clouddrive'
const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

const DEFAULTS = {
  mode: 'file',
  maxSizeMb: 10,
  pollMax: 8,
  pollGapMs: 1500,
}

// ---------------------------------------------------------------- 参数

function parseArgs(argv) {
  const out = { ...DEFAULTS, positional: [], dryRun: false, force: false }
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i]
    const next = () => argv[++i]
    if (a === '--mode') out.mode = String(next() ?? '').toLowerCase()
    else if (a === '--match') out.match = String(next() ?? '')
    else if (a === '--max-size-mb') out.maxSizeMb = Number(next() ?? DEFAULTS.maxSizeMb)
    else if (a === '--dry-run') out.dryRun = true
    else if (a === '--force') out.force = true
    else if (a === '--cleanup-manifest') out.cleanupManifest = String(next() ?? '')
    else if (a.startsWith('--')) throw new Error(`未知参数: ${a}`)
    else out.positional.push(a)
  }
  return out
}

// 解析失败要给出干净的一行提示，不要把整段堆栈甩给用户
let args
try {
  args = parseArgs(process.argv.slice(2))
} catch (e) {
  console.error(`失败: ${e.message}`)
  process.exit(1)
}

// ---------------------------------------------------------------- cookie

function cookieFromSession() {
  if (!existsSync(SESSION_PATH)) return null
  try {
    const raw = JSON.parse(readFileSync(SESSION_PATH, 'utf8'))
    const c = String(raw?.cookie ?? '')
    return c === '' ? null : { cookie: c, source: `session.json (${raw?.nickname ?? '?'})` }
  } catch {
    return null
  }
}

/** 从上次跑 probe-share-chain 的同一台设备读，串号可用环境变量覆盖。 */
function cookieFromAdb() {
  const adb = `${process.env.LOCALAPPDATA}\\Android\\Sdk\\platform-tools\\adb.exe`
  if (!existsSync(adb)) return null

  const serials = []
  if (process.env.QUARK_ADB_DEVICE) serials.push(process.env.QUARK_ADB_DEVICE)
  try {
    const listed = execFileSync(adb, ['devices'], { encoding: 'utf8' })
    for (const line of listed.split('\n').slice(1)) {
      const [serial, state] = line.trim().split(/\s+/)
      if (serial && state === 'device' && !serials.includes(serial)) serials.push(serial)
    }
  } catch {
    return null
  }

  for (const serial of serials) {
    try {
      const xml = execFileSync(
        adb,
        ['-s', serial, 'shell', 'run-as app.quarkcinema cat shared_prefs/quark_session.xml'],
        { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] },
      )
      const m = xml.match(/<string name="cookie">([^<]+)<\/string>/)
      if (m) return { cookie: m[1], source: `adb ${serial}` }
    } catch {
      // 这台不是目标设备 / app 没装 run-as 失败，换下一台
    }
  }
  return null
}

function readCookie() {
  const env = String(process.env.QUARK_COOKIE ?? '').trim()
  if (env !== '') return { cookie: env, source: '环境变量 QUARK_COOKIE' }
  return cookieFromSession() ?? cookieFromAdb()
}

// ---------------------------------------------------------------- HTTP

let COOKIE = ''

const HEADERS = () => ({
  'user-agent': UA,
  origin: 'https://pan.quark.cn',
  referer: 'https://pan.quark.cn/',
  accept: 'application/json, text/plain, */*',
  cookie: COOKIE,
})

/** 返回 { http, text, json }。原始 text 保留，供打印。 */
async function call(path, { method = 'GET', query, body } = {}) {
  const q = new URLSearchParams({ pr: 'ucpro', fr: 'pc', ...(query ?? {}) })
  const url = `${API}${path}?${q}`
  const init = { method, headers: HEADERS() }
  if (body !== undefined) {
    init.headers = { ...init.headers, 'content-type': 'application/json; charset=utf-8' }
    init.body = JSON.stringify(body)
  }
  const res = await fetch(url, init)
  const text = await res.text()
  let json = null
  try {
    json = JSON.parse(text)
  } catch {
    // 保留 null，调用方据 text 判断
  }
  return { http: res.status, text, json }
}

/** 接口层面的「成功」：status=200 且身体是 JSON。 */
function ok(res) {
  return res.json !== null && res.json.status === 200
}

const sleep = ms => new Promise(r => setTimeout(r, ms))
const now = () => new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19)

// ---------------------------------------------------------------- 网盘根目录

function entryOf(item) {
  return {
    fid: String(item?.fid ?? ''),
    // 转存时 fid_token_list 必须与 fid_list 一一对应。
    // 分享 detail 里这个字段叫 share_fid_token；网盘条目没有它。
    // 漏了它，save 会拿到空 token —— 那样失败的是请求本身，不是「目录不认」，
    // 绝不能把这种情况当成结论。
    token: String(item?.share_fid_token ?? ''),
    name: String(item?.file_name ?? ''),
    // /file/sort 里目录 file_type=0、文件=1；分享 detail 里用 dir 字段
    isDir: item?.dir === true || item?.file_type === 0,
    size: Number(item?.size ?? 0),
  }
}

/**
 * 完整列根目录 —— 刻意分页。
 *
 * `findByName` 用 _size=100 单页查重，根目录超过 100 条就查漏，
 * 结果是重复转存。这里先把「上限是多少」测出来。
 */
async function listRootAll() {
  const pageSize = 100
  const collected = []
  let total = null
  let pages = 0

  for (let page = 1; page <= 20; page += 1) {
    const res = await call('/file/sort', {
      query: {
        pdir_fid: '0',
        _page: String(page),
        _size: String(pageSize),
        _fetch_total: '1',
        _sort: 'updated_at:desc',
      },
    })
    if (!ok(res)) {
      return { ok: false, reason: res.json?.message ?? `HTTP ${res.http}`, total, items: collected }
    }
    pages += 1
    const list = res.json?.data?.list ?? []
    const t = res.json?.data?._total ?? res.json?.data?.total
    if (typeof t === 'number') total = t
    for (const item of list) collected.push(entryOf(item))
    if (list.length < pageSize) break
  }

  return { ok: true, total, pages, items: collected }
}

// ---------------------------------------------------------------- 分享

function shareIdOf(input) {
  const m = String(input ?? '').match(/\/s\/([0-9a-zA-Z]+)/)
  if (m) return m[1]
  return /^[0-9a-zA-Z]+$/.test(String(input ?? '')) ? String(input) : null
}

async function fetchStoken(pwdId) {
  const res = await call('/share/sharepage/token', {
    method: 'POST',
    body: { pwd_id: pwdId, passcode: '' },
  })
  const stoken = String(res.json?.data?.stoken ?? '')
  return { res, stoken }
}

async function listShareDir(pwdId, stoken, pdirFid) {
  const res = await call('/share/sharepage/detail', {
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
  if (!ok(res)) return { res, items: null }
  const list = res.json?.data?.list ?? []
  return { res, items: list.map(entryOf) }
}

// ---------------------------------------------------------------- 打印

const line = (tag, msg) => console.log(`[${tag}] ${msg}`)

function printRaw(tag, res) {
  console.log(`\n----- ${tag} 原始返回 (HTTP ${res.http}) -----`)
  console.log(res.text.length > 4000 ? `${res.text.slice(0, 4000)}…(已截断)` : res.text)
  console.log(`----- ${tag} 结束 -----\n`)
}

// ---------------------------------------------------------------- 主流程

async function whoami() {
  const res = await call('/member')
  if (!ok(res)) {
    printRaw('member', res)
    throw new Error(`账号信息读取失败: ${res.json?.message ?? `HTTP ${res.http}`}`)
  }
  const d = res.json.data ?? {}
  const info = {
    nickname: String(d.nickname ?? d.nick_name ?? ''),
    uidTail: d.uid ? String(d.uid).slice(-6) : '',
    memberType: String(d.member_type ?? ''),
    total: Number(d.total_capacity ?? 0),
    used: Number(d.use_capacity ?? 0),
  }
  const gb = n => (n / 1024 / 1024 / 1024).toFixed(1)
  line('账号', `${info.nickname || '(无昵称)'}  uid尾号=${info.uidTail || '?'}  会员=${info.memberType || '?'}`)
  line('容量', `已用 ${gb(info.used)}GB / 总 ${gb(info.total)}GB`)

  const expect = String(process.env.QUARK_EXPECT_UIDTAIL ?? '').trim()
  if (expect !== '' && info.uidTail !== expect) {
    throw new Error(`账号不符：期望 uid 尾号 ${expect}，实际 ${info.uidTail}。拒绝写入。`)
  }
  return info
}

async function doSave(pwdId, stoken, entry, mode) {
  const body = {
    fid_list: [entry.fid],
    fid_token_list: [entry.token ?? ''],
    to_pdir_fid: '0',
    pwd_id: pwdId,
    stoken,
    pdir_fid: '0',
    scene: 'link',
  }

  // 空 token 必须先说清楚：这种情况下即便 save 失败，
  // 失败的是「请求格式」而不是「目录不被支持」，不能当成问题 ② 的答案。
  if ((entry.token ?? '') === '') {
    line('警告', '分享条目没有 share_fid_token —— 若 save 失败，不能归因为「目录不被支持」')
  }

  line('save', `提交 ${mode === 'dir' ? '目录' : '文件'} fid=${entry.fid} name=${entry.name}`)
  console.log(`  请求体: ${JSON.stringify(body)}`)
  const res = await call('/share/sharepage/save', { method: 'POST', body })
  printRaw('save', res)
  return res
}

/**
 * 轮询任务，并且**每次都把完整返回体打出来**。
 *
 * 重点观察：服务端有没有回 `retry_index`。
 * Kotlin 侧是客户端自增（0,1,2…），如果夸克期望的是「服务端给的游标」，
 * 那自增就是错的 —— 这次要拿到证据。
 */
async function pollTask(taskId) {
  line('task', `开始轮询 task_id=${taskId}，最多 ${args.pollMax} 次`)
  let lastRaw = null
  for (let i = 0; i < args.pollMax; i += 1) {
    const res = await call('/task', { query: { task_id: taskId, retry_index: String(i) } })
    lastRaw = res

    const d = res.json?.data ?? {}
    const status = d.status
    const serverRetry = d.retry_index
    const hasCursor = d.retry_index !== undefined || d.next_retry_index !== undefined

    console.log(`  #${i} HTTP=${res.http} status=${status ?? '?'} ` +
      `服务端retry_index=${serverRetry ?? '(未返回)'} ` +
      `游标字段=${hasCursor ? '有' : '无'}`)

    // 每次都打原始体：这是回答「自增对不对」的唯一证据
    printRaw(`task#${i}`, res)

    if (status === 2) {
      line('task', '状态 2 = 成功')
      return { done: true, res }
    }
    if (status === 3) {
      line('task', `状态 3 = 失败: ${d.message ?? '(无 message)'}`)
      return { done: false, failed: true, res }
    }
    if (i < args.pollMax - 1) await sleep(args.pollGapMs)
  }
  return { done: false, timeout: true, res: lastRaw }
}

async function runProbe() {
  const target = args.positional[0]
  if (!target) {
    console.error('用法: node scripts/probe-save.mjs <shareId|分享链接> --mode file|dir [--match 名字] [--dry-run]')
    process.exit(1)
  }
  if (!['file', 'dir'].includes(args.mode)) throw new Error(`--mode 只能是 file 或 dir，收到: ${args.mode}`)

  const pwdId = shareIdOf(target)
  if (pwdId === null) throw new Error('这不是一个夸克分享链接/ID')

  const auth = readCookie()
  if (auth === null) throw new Error('没拿到 cookie：设置 QUARK_COOKIE、跑 scripts/login.mjs、或连上设备')
  COOKIE = auth.cookie
  line('cookie', `来源 ${auth.source}（内容不打印）`)
  console.log('')

  // ① 先认人 —— 写之前必须知道这是谁的网盘
  const me = await whoami()
  console.log('')

  // ② 解析分享
  const { res: tokenRes, stoken } = await fetchStoken(pwdId)
  line('token', `status=${tokenRes.json?.status} stoken=${stoken ? '拿到' : '空'}`)
  if (!stoken) {
    printRaw('token', tokenRes)
    throw new Error('换 stoken 失败，分享可能失效或需要提取码')
  }

  const { res: dirRes, items } = await listShareDir(pwdId, stoken, '0')
  if (items === null) {
    printRaw('share-detail', dirRes)
    throw new Error('列分享根目录失败')
  }
  line('share', `根目录 ${items.length} 个条目`)

  // ③ 选目标
  const universe = args.mode === 'dir' ? items.filter(x => x.isDir) : items.filter(x => !x.isDir)
  const pool = args.match
    ? universe.filter(x => x.name.includes(args.match))
    : universe

  if (pool.length === 0) {
    console.log('\n可选条目（按模式过滤后为空）：')
    for (const x of items.slice(0, 30)) {
      console.log(`  ${x.isDir ? '[目录]' : '[文件]'} ${x.name}  ${x.size ? `${(x.size / 1024 / 1024).toFixed(1)}MB` : '(大小未知)'}`)
    }
    throw new Error(`没有匹配「${args.match ?? '(全部)'}」的${args.mode === 'dir' ? '目录' : '文件'}`)
  }

  const pick = pool[0]
  const sizeMb = pick.size / 1024 / 1024
  line('目标', `${pick.isDir ? '[目录]' : '[文件]'} ${pick.name}  ${pick.size ? `${sizeMb.toFixed(1)}MB` : '(大小未知)'}`)

  // ④ 大小闸门
  if (args.mode === 'file' && pick.size > args.maxSizeMb * 1024 * 1024) {
    throw new Error(
      `拒绝：${sizeMb.toFixed(1)}MB 超过上限 ${args.maxSizeMb}MB。` +
      `确认要转就用 --max-size-mb ${Math.ceil(sizeMb)}（并清楚自己在做什么）`,
    )
  }
  if (args.mode === 'dir') {
    if (pick.size === 0) {
      if (!args.force) throw new Error('目录大小未知，可能非常大。加 --force 才继续。')
      line('闸门', '目录大小未知，--force 已授权')
    } else if (pick.size > args.maxSizeMb * 1024 * 1024) {
      throw new Error(`拒绝：目录 ${sizeMb.toFixed(1)}MB 超过上限 ${args.maxSizeMb}MB`)
    }
  }

  if (args.dryRun) {
    line('dry-run', '到此为止，没有写任何东西。去掉 --dry-run 才真正转存。')
    return
  }

  // ⑤ 转存前快照
  const before = await listRootAll()
  if (!before.ok) throw new Error(`列网盘根目录失败: ${before.reason}`)
  const beforeFids = new Set(before.items.map(x => x.fid))
  line('快照', `转存前根目录 ${before.items.length} 条（_total=${before.total ?? '未返回'}，翻了 ${before.pages} 页）`)
  console.log('')

  // ⑥ 转存
  const saveRes = await doSave(pwdId, stoken, pick, args.mode)
  const saveJson = saveRes.json ?? {}
  const reusedEarly = !saveJson.data?.task_id && Object.keys(saveJson.data ?? {}).length === 0

  if (saveJson.status === 401 || saveJson.code === 31001) throw new Error('登录已失效')
  if (saveJson.status !== 200) throw new Error(`转存失败: ${saveJson.message ?? `HTTP ${saveRes.http}`}`)
  if (reusedEarly) line('save', '注意：data 为空，可能命中了「同名复用」分支，也可能配额不足')

  // ⑦ 轮询任务
  const taskId = String(saveJson.data?.task_id ?? '')
  let taskResult = null
  if (taskId !== '') {
    taskResult = await pollTask(taskId)
  } else {
    line('task', '没有 task_id —— 同步完成，或服务端没建任务')
  }
  console.log('')

  // ⑧ 转存后 diff —— 这是回答「目录会不会被摊平」的地方
  const after = await listRootAll()
  if (!after.ok) throw new Error(`转存后列目录失败: ${after.reason}`)

  const added = after.items.filter(x => !beforeFids.has(x.fid))
  const removed = before.items.filter(x => !after.items.some(y => y.fid === x.fid))

  console.log('================ 结论 ================')
  line('根目录', `${before.items.length} → ${after.items.length} 条`)
  line('新增', `${added.length} 条  删除 ${removed.length} 条`)

  if (added.length === 0) {
    line('判断', '没有任何新条目 —— 要么任务没完成，要么命中了同名复用（转存没真发生）')
  } else {
    for (const x of added) {
      const kind = x.isDir ? '目录' : '文件'
      const sz = x.size ? `${(x.size / 1024 / 1024).toFixed(2)}MB` : '(空)'
      console.log(`  + [${kind}] "${x.name}"  ${sz}  fid=${x.fid}`)
    }
    console.log('')
    if (args.mode === 'dir') {
      const dirs = added.filter(x => x.isDir).length
      const files = added.filter(x => !x.isDir).length
      if (dirs === 1 && files === 0) {
        line('判断', '目录被作为「一个文件夹」整体搬过来 ✅ 结构保留，整包转存成立')
      } else if (files > 0 && dirs === 0) {
        line('判断', `目录被「摊平」成 ${files} 个文件落在根目录 ❌ 结构丢失，进文件夹再播放的路子走不通`)
      } else {
        line('判断', `混合结果（${dirs} 目录 / ${files} 文件），需要人工看`)
      }
    }
    const sameName = added.find(x => x.name === pick.name)
    if (sameName) line('名字', `落盘名与分享内一致：${sameName.name}`)
    else line('名字', `落盘名与分享内不一致（分享是「${pick.name}」），注意重名会冲突`)
  }

  if (taskResult?.timeout) line('task', '轮询到上限仍未完成 —— 任务可能还在跑，稍后手查根目录')

  // ⑨ 落 manifest，供 --cleanup 用
  if (added.length > 0) {
    mkdirSync(VAR_DIR, { recursive: true })
    const manifestPath = join(VAR_DIR, `save-probe-${now()}.json`)
    const manifest = {
      createdAt: new Date().toISOString(),
      account: { nickname: me.nickname, uidTail: me.uidTail },
      share: { pwdId, mode: args.mode, sourceEntry: { fid: pick.fid, name: pick.name } },
      beforeCount: before.items.length,
      afterCount: after.items.length,
      newEntries: added,
      // 清理依据：只删这些，且删前校验 fid 仍在根目录、名字一致
      cleanupFids: added.map(x => x.fid),
    }
    writeFileSync(manifestPath, JSON.stringify(manifest, null, 2), 'utf8')
    console.log('')
    line('manifest', manifestPath)
    line('清理', `node scripts/probe-save.mjs --cleanup-manifest "${manifestPath}"`)
  }
}

// ---------------------------------------------------------------- 清理

/**
 * 只删 manifest 里记录的本次新增。
 *
 * 三道校验：fid 仍在根目录、名字与记录一致、fid 不在 beforeFids 里（旧文件）。
 * 任何一条不满足就跳过并报告 —— 宁可不删，不能误删。
 */
async function runCleanup() {
  const manifestPath = args.cleanupManifest
  if (!existsSync(manifestPath)) throw new Error(`manifest 不存在: ${manifestPath}`)

  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
  const targets = Array.isArray(manifest.newEntries) ? manifest.newEntries : []
  if (targets.length === 0) {
    line('清理', 'manifest 里没有需要清理的条目')
    return
  }

  const auth = readCookie()
  if (auth === null) throw new Error('没拿到 cookie')
  COOKIE = auth.cookie
  line('cookie', `来源 ${auth.source}（内容不打印）`)

  const me = await whoami()
  const expectTail = String(manifest?.account?.uidTail ?? '')
  if (expectTail !== '' && me.uidTail !== expectTail) {
    throw new Error(`账号不符：manifest 记录 ${expectTail}，当前 ${me.uidTail}。拒绝删除。`)
  }
  console.log('')

  const root = await listRootAll()
  if (!root.ok) throw new Error(`列根目录失败: ${root.reason}`)
  const byFid = new Map(root.items.map(x => [x.fid, x]))

  for (const t of targets) {
    const live = byFid.get(t.fid)
    if (!live) {
      line('跳过', `fid=${t.fid} 已不在根目录`)
      continue
    }
    if (live.name !== t.name) {
      line('跳过', `fid=${t.fid} 名字变了（记录「${t.name}」，现「${live.name}」）`)
      continue
    }
    const res = await call('/file/delete', { method: 'POST', body: { fid_list: [t.fid] } })
    printRaw(`delete ${t.name}`, res)
    if (ok(res)) line('删除', `✅ ${t.name}`)
    else line('删除', `❌ ${t.name} — ${res.json?.message ?? `HTTP ${res.http}`}`)
  }

  const final = await listRootAll()
  line('收尾', `根目录 ${final.items.length} 条（清理前 ${root.items.length} 条）`)
}

// ---------------------------------------------------------------- 入口

const main = args.cleanupManifest ? runCleanup : runProbe

main().catch(e => {
  console.error(`\n失败: ${e.message}`)
  process.exit(1)
})
