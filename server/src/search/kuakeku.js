/**
 * kuakeku — 上游影视资源检索（公开分享链接聚合）。
 *
 * ## 它给的是什么
 *
 * `GET /api/search_stream?keyword=…` 返回 SSE，每行 `data: {…}`：
 *   · `{ type:'initial'|'update', results: [[tag, title, link, netdisk, id], …] }`
 *   · `{ type:'end' }` 收尾
 *
 * 结果是**公开分享链接**（`pan.quark.cn/s/xxx`），不是直链，也不是文件。
 * 要播必须先在服务端转存到自己账号，再换播放会话 —— 见 drive/。
 *
 * ## 超时为什么放这么宽
 *
 * 实测这个上游忙时能慢到 40 秒才把整条流传完，中间还有较长空档。
 * 12s 空闲 / 45s 上限在慢网下必然误杀，表现为「看着像上游死了，其实只是慢」。
 * 25s 空闲 / 90s 上限是实测标定值，不要收紧。
 *
 * @module src/search/kuakeku
 */

const UPSTREAM = 'https://www.kuakeku.com'

const IDLE_MS = 25 * 1000
const MAX_MS = 90 * 1000

/** 缓存与去重：同一关键词在 TTL 内复用，并发的相同请求合并成一次上游调用。 */
const CACHE_TTL_MS = 10 * 60 * 1000
const MAX_CACHE_ENTRIES = 60

const cache = new Map()
const inflight = new Map()

/**
 * 从上游五元数组归一化成行对象。
 *
 * `netdisk` 字段来自上游标签，但实测混进过别家域名 —— 所以这里
 * 不按标签判断渠道，直接校验 URL 的 host，错了就是打不开，不如早拒。
 */
function normalize(item) {
  if (!Array.isArray(item) || item.length < 4) return null

  const [tag, rawTitle, rawUrl, netdisk] = item
  const url = String(rawUrl ?? '').trim()
  const title = String(rawTitle ?? '').trim()

  if (!/^https?:\/\//i.test(url)) return null

  let parsed
  try {
    parsed = new URL(url)
  } catch {
    return null
  }

  const isQuark = /(^|\.)pan\.quark\.cn$/i.test(parsed.hostname) && /^\/s\//.test(parsed.pathname)
  if (!isQuark) return null

  return {
    title: title === '' ? url : title,
    url,
    shareId: parsed.pathname.split('/').filter(Boolean)[1] ?? '',
    curated: tag === 'hot',
    netdisk: String(netdisk ?? ''),
  }
}

function dedupeKey(url) {
  return url.trim().toLowerCase()
}

function mergeInto(target, row) {
  const key = dedupeKey(row.url)
  const existing = target.get(key)
  if (existing === undefined) {
    target.set(key, row)
    return
  }
  // 同一链接可能被上游以不同标题推送多次：留信息量大的那个。
  existing.curated = existing.curated || row.curated
  if (row.title.length > existing.title.length) existing.title = row.title
}

/**
 * 拉一条完整的上游流，解析出所有可播的夸克分享。
 *
 * 中途有结果但最后失败时返回已收到的部分 —— 半份结果比报错有用。
 */
async function fetchUpstream(keyword, signal) {
  const url = `${UPSTREAM}/api/search_stream?keyword=${encodeURIComponent(keyword)}`
  const deadline = new AbortController()

  let idleTimer = setTimeout(() => deadline.abort(new Error('上游响应超时')), IDLE_MS)
  const hardTimer = setTimeout(() => deadline.abort(new Error('上游超过最大等待时间')), MAX_MS)
  const composed = AbortSignal.any([signal, deadline.signal].filter(s => s !== undefined))

  const rows = new Map()

  try {
    const response = await fetch(url, {
      signal: composed,
      headers: {
        accept: 'text/event-stream',
        'user-agent': 'Mozilla/5.0 (compatible; quarkcinema/0.1)',
      },
    })

    if (!response.ok || response.body === null) {
      throw new Error(`上游返回 HTTP ${response.status}`)
    }

    const decoder = new TextDecoder()
    let buffer = ''

    for await (const chunk of response.body) {
      clearTimeout(idleTimer)
      idleTimer = setTimeout(() => deadline.abort(new Error('上游响应超时')), IDLE_MS)
      buffer += decoder.decode(chunk, { stream: true })

      let index = buffer.indexOf('\n')
      while (index !== -1) {
        const line = buffer.slice(0, index).trim()
        buffer = buffer.slice(index + 1)
        index = buffer.indexOf('\n')

        if (!line.startsWith('data:')) continue
        const payload = line.slice(5).trim()
        if (payload === '' || payload === '[DONE]') continue

        let frame
        try {
          frame = JSON.parse(payload)
        } catch {
          continue
        }

        if (frame?.type === 'end') return rows

        const list = Array.isArray(frame?.results) ? frame.results : []
        for (const item of list) {
          const row = normalize(item)
          if (row !== null) mergeInto(rows, row)
        }
      }
    }

    return rows
  } catch (error) {
    if (rows.size > 0) return rows
    throw error
  } finally {
    clearTimeout(idleTimer)
    clearTimeout(hardTimer)
  }
}

function pruneCache() {
  if (cache.size <= MAX_CACHE_ENTRIES) return
  const entries = [...cache.entries()].sort((a, b) => a[1].at - b[1].at)
  for (const [keyword] of entries.slice(0, cache.size - MAX_CACHE_ENTRIES)) {
    cache.delete(keyword)
  }
}

/**
 * 按关键词检索可播的夸克分享。
 *
 * @param {string} keyword 用户输入关键词
 * @param {{force?: boolean, signal?: AbortSignal}} [options]
 * @returns {Promise<{results: object[], cached: boolean, at: number}>}
 */
export function searchShares(keyword, { force = false, signal } = {}) {
  const key = String(keyword ?? '').trim()
  if (key === '') return Promise.resolve({ results: [], cached: false, at: Date.now() })

  if (!force) {
    const hit = cache.get(key)
    if (hit !== undefined && Date.now() - hit.at < CACHE_TTL_MS) {
      return Promise.resolve({ results: hit.results, cached: true, at: hit.at })
    }
  }

  // 同一关键词的并发请求合并：面板两次点击不该打两次上游。
  const pending = inflight.get(key)
  if (pending !== undefined) {
    return pending.then(entry => ({ ...entry, cached: true }))
  }

  const task = (async () => {
    const rows = await fetchUpstream(key, signal)
    const results = [...rows.values()].sort((a, b) => {
      // 热词优先，其余保持上游顺序。
      if (a.curated !== b.curated) return a.curated ? -1 : 1
      return 0
    })

    const entry = { at: Date.now(), results }
    cache.set(key, entry)
    pruneCache()
    return entry
  })()

  inflight.set(key, task)
  const settle = () => inflight.delete(key)
  task.then(settle, settle)

  return task.then(entry => ({ ...entry, cached: false }))
}

/** 测试出口：清缓存，避免用例互相污染。 */
export const __test = {
  clearCache() {
    cache.clear()
    inflight.clear()
  },
  UPSTREAM,
}
