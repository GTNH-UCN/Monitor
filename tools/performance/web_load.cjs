#!/usr/bin/env node
'use strict'

// 在隔离的 Chromium 上直接加载生产构建。所有请求在 Playwright 内完成，无 HTTP 服务和外部网络。
const { existsSync, writeFileSync } = require('node:fs')
const { createRequire } = require('node:module')
const path = require('node:path')
const { parseArgs } = require('node:util')
const root = path.resolve(__dirname, '../..')
const { chromium } = createRequire(path.join(root, 'web/package.json'))('@playwright/test')
const { values } = parseArgs({ options: {
  dist: { type: 'string', default: path.join(root, 'web/dist') },
  machines: { type: 'string', default: '1000,5000' },
  runs: { type: 'string', default: '3' },
  legacy: { type: 'boolean', default: false },
  output: { type: 'string' },
} })
const dist = path.resolve(values.dist)
const sizes = values.machines.split(',').map(Number)
const runs = Number(values.runs)
if (!existsSync(path.join(dist, 'index.html'))) throw Error('未找到生产构建 ' + dist)
if (sizes.some(n => !Number.isInteger(n) || n < 200 || n > 32768 || n % 8 !== 0)) {
  throw Error('--machines 需要 200 至 32768 之间的 8 的倍数，可用逗号分隔')
}
if (!Number.isInteger(runs) || runs < 1 || runs > 20) throw Error('--runs 必须为 1 至 20')

const names = ['精密电路组装机 II', '工业研磨机', '大型化学反应釜', '多方块压缩机']
const uuid = i => '9937b050-8ed2-404e-8081-' + String(i).padStart(12, '0')
function fixture(total) {
  const catalog = Array.from({ length: total }, (_, i) => ({
    machineId: uuid(i + 1), worldId: uuid(0), dimension: 0, x: i % 100, y: 64, z: Math.floor(i / 100),
    metaId: 400 + i % 4, modelKey: 'meta:' + (400 + i % 4), machineTypeKey: 'model.' + i % 4,
    name: names[i % 4], machineTypeName: names[i % 4], machineClass: 'gregtech.machine.Model' + i % 4,
    alias: '电路生产线 ' + String(i + 1).padStart(4, '0'), energyKind: 'EU', voltageTier: 3,
  }))
  let frame = 0
  let states, overview
  function advance() {
    frame++
    const observedAt = Date.now()
    overview = { discovered: total, loaded: total, unloaded: 0, running: total * 7 / 8, faulted: 0, updatedAt: observedAt }
    states = catalog.map((_, i) => {
      const active = (i + 1) % 8 !== 0
      return {
        availability: 'LOADED', activity: active ? 'RUNNING' : 'IDLE', enabled: true, formed: true, observedAt,
        progress: active ? (i + frame * 13) % 100 : 0, maxProgress: active ? 100 : 0, parallel: 1, runSequence: i + 1,
        energyPerTick: active ? '128' : undefined, consumptionPerTick: active ? '128' : undefined,
        recipeSummary: active ? '集成电路' : undefined, hasRecipe: active, dataQuality: active ? 'complete' : 'partial',
      }
    })
  }
  advance()
  function machine(i) { return { ...catalog[i], ...states[i] } }
  function answer(endpoint, query) {
    if (endpoint === '/fleet') {
      const offset = Number(query.get('cursor')?.split('.')[1] ?? 0)
      const end = Math.min(total, offset + 1000)
      return { catalogVersion: 'v1', snapshotVersion: 's' + frame, total, offset, overview,
        catalog: query.get('catalog') === 'v1' ? undefined : catalog.slice(offset, end),
        states: states.slice(offset, end), nextCursor: end < total ? 's' + frame + '.' + end : undefined }
    }
    if (endpoint === '/machines') {
      const offset = Number(query.get('after') || 0)
      const end = Math.min(total, offset + 500)
      return { items: Array.from({ length: end - offset }, (_, i) => machine(offset + i)),
        total, nextCursor: end < total ? String(end) : undefined }
    }
    if (endpoint === '/auth/me') return { accountId: uuid(0), playerId: uuid(0), username: 'Test',
      role: 'viewer', qqBound: true, csrfToken: 'fixture' }
    if (endpoint === '/overview') return overview
    if (endpoint === '/faults') return { items: [], total: 0 }
    if (endpoint === '/hidden') return { globalModels: [], personal: [] }
    if (endpoint === '/groups' || endpoint === '/me/favorites') return []
    if (endpoint.endsWith('/history')) return { buckets: [] }
    if (endpoint.startsWith('/machines/')) {
      const i = Number(endpoint.slice(-12)) - 1
      if (catalog[i]?.machineId === endpoint.slice('/machines/'.length)) return machine(i)
    }
    throw Error('未覆盖的模拟接口 ' + endpoint)
  }
  return { answer, advance }
}

function instrument(total) {
  const tasks = []
  const observer = new PerformanceObserver(batch => tasks.push(...batch.getEntries()))
  observer.observe({ type: 'longtask', buffered: true })
  // 仅接管前台轮询的等待时间，由夹具逐次触发原回调，避免搜索和滚动夹杂不确定的网络更新。
  const timer = window.setTimeout
  let poll
  window.setTimeout = (fn, delay, ...args) => {
    if (delay !== 3000 || typeof fn !== 'function') return timer(fn, delay, ...args)
    poll = () => fn(...args)
    return 0
  }
  const frame = () => new Promise(resolve => requestAnimationFrame(resolve))
  const count = () => parseInt(document.querySelector('.list-pane .pane-heading-title .count-chip')?.textContent)
  const progress = () => document.querySelector('.fleet-entry .pct')?.textContent
  const selected = () => document.querySelector('.shortcuts .mono')?.textContent
  const elapsed = {}, longTasks = {}
  async function measure(key, act, ready) {
    const start = key === 'initial' ? 0 : performance.now()
    act()
    do {
      await frame()
      if (performance.now() - start > 30000) throw Error(key + ' 等待渲染超时，机器数 ' + count() + '，进度 ' + progress())
    } while (!ready())
    // DOM 生效后的下一帧，包含第一次绘制机会。
    await frame()
    const end = performance.now()
    ;(elapsed[key] ??= []).push(end - start)
    tasks.push(...observer.takeRecords())
    ;(longTasks[key] ??= []).push(...tasks.filter(t => t.startTime < end && t.startTime + t.duration > start)
      .map(t => t.duration))
  }
  window.bench = {
    elapsed, longTasks,
    initial: () => measure('initial', () => {}, () => poll && count() === total && progress()),
    refresh: () => {
      const old = progress()
      const next = poll
      poll = null
      return measure('refresh', next, () => poll && count() === total && progress() && progress() !== old)
    },
    search: async () => {
      const input = document.querySelector('input[aria-label="搜索机器"]')
      for (let i = 0; i < 4; i++) {
        await measure('search', () => {
          input.focus()
          input.value = '工业'
          input.dispatchEvent(new InputEvent('input', { bubbles: true, data: '工业' }))
        }, () => count() === total / 4)
        await measure('clear', () => document.querySelector('button[aria-label="清空搜索"]').click(),
          () => count() === total)
      }
      input.blur()
    },
    scroll: async () => {
      const pane = document.querySelector('.list-pane')
      const times = []
      let last = await frame()
      for (let i = 0; i < 60; i++) {
        pane.scrollTop += 80
        const current = await frame()
        times.push(current - last)
        last = current
      }
      if (pane.scrollTop < 4000) throw Error('滚动未生效')
      elapsed.scrollFrame = times
      pane.scrollTop = 0
      await frame()
      await frame()
    },
    inspect: async () => {
      for (const key of 'jjjjjjjjjjjkkkkkkkkkk') {
        const old = selected()
        await measure(elapsed.open ? 'inspect' : 'open', () => {
          window.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
        }, () => selected() !== old && document.querySelector('button.dense[aria-pressed=true]'))
      }
    },
  }
}

async function run(browser, total) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, locale: 'zh-CN', serviceWorkers: 'block' })
  const page = await context.newPage()
  const cdp = await context.newCDPSession(page)
  const mock = fixture(total)
  const errors = []
  let phase = 'initial'
  const network = {}
  page.on('pageerror', e => errors.push(e.message))
  await page.addInitScript(instrument, total)
  await page.route('**/*', async route => {
    const url = new URL(route.request().url())
    try {
      if (url.origin !== 'http://127.0.0.1') throw Error('不允许外部地址 ' + url.origin)
      if (!url.pathname.startsWith('/api/v1/')) {
        const file = path.join(dist, url.pathname === '/' ? 'index.html' : url.pathname)
        if (!file.startsWith(dist + path.sep)) throw Error('资源不在 dist 目录中')
        return await route.fulfill({ path: file })
      }
      const endpoint = url.pathname.slice(7)
      const fallback = endpoint === '/fleet' && values.legacy
      const body = JSON.stringify(fallback ? { code: 'not_found' } : mock.answer(endpoint, url.searchParams))
      const requests = network[phase] ??= { count: 0, bytes: 0, endpoints: {} }
      requests.count++
      requests.bytes += Buffer.byteLength(body)
      const label = endpoint.replace(/\/machines\/[^/]+/, '/machines/:id')
      requests.endpoints[label] = (requests.endpoints[label] || 0) + 1
      await route.fulfill({ status: fallback ? 404 : 200, contentType: 'application/json', body })
    } catch (error) {
      errors.push(error.message)
      await route.abort()
    }
  })
  try {
    await page.goto('http://127.0.0.1/', { waitUntil: 'domcontentloaded' })
    await page.evaluate(() => bench.initial())
    phase = 'refresh'
    for (let i = 0; i < 5; i++) {
      mock.advance()
      await page.evaluate(() => bench.refresh())
    }
    const dom = await page.evaluate(() => ({
      elements: document.getElementsByTagName('*').length, mountedRows: document.querySelectorAll('.fleet-entry').length,
    }))
    await cdp.send('HeapProfiler.collectGarbage')
    const heapMiB = (await cdp.send('Runtime.getHeapUsage')).usedSize / 1048576
    for (phase of ['search', 'scroll', 'inspect']) await page.evaluate(key => bench[key](), phase)
    await page.waitForTimeout(250)
    if (errors.length) throw Error(errors.join('\n'))
    const measured = await page.evaluate(() => ({ elapsed: bench.elapsed, longTasks: bench.longTasks }))
    return { ...measured, network, dom, heapMiB }
  } finally {
    await context.close()
  }
}

function summary(values) {
  const data = values.toSorted((a, b) => a - b)
  const at = p => Number((data[Math.ceil(p * data.length) - 1] || 0).toFixed(2))
  return { n: data.length, median: at(.5), p95: at(.95), max: at(1) }
}
function aggregate(samples, key) {
  return Object.fromEntries(Object.keys(samples[0][key]).map(k => [k, summary(samples.flatMap(s => s[key][k]))]))
}

async function main() {
  const browser = await chromium.launch()
  try {
    const report = { chromium: browser.version(), node: process.version, dist, legacy: values.legacy, runs, results: [] }
    for (const total of sizes) {
      const samples = []
      for (let i = 1; i <= runs; i++) {
        console.error('Chromium ' + total + ' 台，第 ' + i + '/' + runs + ' 轮')
        samples.push(await run(browser, total))
      }
      const record = { total, elapsedMs: aggregate(samples, 'elapsed'), longTasksMs: aggregate(samples, 'longTasks'),
        dom: samples.map(s => s.dom), heapMiB: summary(samples.map(s => s.heapMiB)),
        refreshRequests: samples.map(s => s.network.refresh.count / 5),
        refreshBytes: samples.map(s => s.network.refresh.bytes / 5) }
      console.log(JSON.stringify(record, null, 2))
      report.results.push({ ...record, samples })
    }
    if (values.output) writeFileSync(values.output, JSON.stringify(report, null, 2) + '\n', { encoding: 'utf8', flag: 'wx' })
  } finally {
    await browser.close()
  }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
