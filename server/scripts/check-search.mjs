/**
 * 闸门：检索层能不能真的拿到可播的夸克分享。
 *
 * 打的是真实上游，所以要守最小量原则 —— 一个关键词，一次请求，成立即停。
 * 断言的是「结构可播」，不是「结果数量」，避免上游内容变动就误报红。
 *
 * 用法：node scripts/check-search.mjs [关键词]
 */

import { searchShares, __test } from '../src/search/kuakeku.js'

const keyword = process.argv[2] ?? '繁花'

const started = Date.now()

const { results, cached } = await searchShares(keyword, { force: true })

const elapsed = ((Date.now() - started) / 1000).toFixed(1)

console.log(`关键词「${keyword}」 耗时 ${elapsed}s  cached=${cached}  结果 ${results.length} 条`)

if (results.length > 0) {
  for (const row of results.slice(0, 8)) {
    const mark = row.curated ? '★' : ' '
    console.log(`  ${mark} ${row.title}`)
    console.log(`      ${row.url}  shareId=${row.shareId}`)
  }
}

const checks = [
  ['拿到结果', results.length > 0],
  ['每条都是 pan.quark.cn/s/ 分享链接', results.every(r => /pan\.quark\.cn\/s\//.test(r.url))],
  ['每条都有非空 shareId', results.every(r => r.shareId.length > 0)],
  ['每条都有标题', results.every(r => r.title.length > 0)],
  ['链接无重复', new Set(results.map(r => r.url)).size === results.length],
]

console.log('')
let failed = 0
for (const [name, ok] of checks) {
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}`)
  if (!ok) failed += 1
}

__test.clearCache()

console.log('')
console.log(failed === 0 ? `全部 ${checks.length} 项通过` : `${failed} 项失败`)
process.exit(failed === 0 ? 0 : 1)
