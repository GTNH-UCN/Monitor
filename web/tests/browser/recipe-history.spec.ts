import { expect, test, type Page, type Route } from '@playwright/test'

const machines = ['钛线 · 精密电路组装机 II', '西区 · 电路组装机'].map((name, i) => ({
  machineId: 'd56464f7-4862-41f4-a4de-d3e231d88d0' + i, name,
  dimension: 0, x: 15, y: 90, z: i, energyKind: 'EU', activity: 'RUNNING',
  availability: 'LOADED', observedAt: Date.now(),
}))
const recipeId = 'a'.repeat(64)
const start = Math.floor(Date.now() / 1000) * 1000 - 12000 + 123
const segment = {
  id: 'segment:17', segmentId: '17', machineId: machines[0].machineId, source: 'commit',
  startedAt: start, lastAt: start + 4000, count: 3, running: true, observedAt: Date.now(),
  unit: 'EU/t', recipeId,
  recipe: { inputs: [{ name: '钛板', amount: '4' }], outputs: [{ name: '电路板', amount: '1', chance: 8200 }],
    parallel: 4, durationTicks: 40, energyPerTick: 30 },
}

async function showHistory(page:Page, recipes:(route:Route, params:URLSearchParams) => Promise<void>) {
  await page.route('**/api/v1/**', route => {
    const url = new URL(route.request().url())
    switch (url.pathname.slice('/api/v1'.length)) {
      case '/fleet': return route.fulfill({json:{
        catalogVersion:'v1', snapshotVersion:'s1', offset:0, total:machines.length,
        overview:{discovered:2, loaded:2, running:2, faulted:0, updatedAt:Date.now()},
        catalog:machines.map(({activity,availability,observedAt,...m}) => m),
        states:machines.map(({activity,availability,observedAt}) => ({activity,availability,observedAt})),
      }})
      case '/recipes': return recipes(route, url.searchParams)
      case '/auth/me': return route.fulfill({ status: 401, json: { message: '访客' } })
      case '/overview': return route.fulfill({ json: { discovered: 2, loaded: 2, running: 2, faulted: 0 } })
      case '/hidden': return route.fulfill({ json: { globalModels: [], personal: [] } })
      case '/machines': return route.fulfill({ json: { items: machines } })
      case '/statistics': return route.fulfill({ json: { days: [], machineRanks: [] } })
      default: return route.fulfill({ json: [] })
    }
  })
  await page.goto('/')
  await page.getByRole('button', { name: '历史与统计', exact: true }).click()
  await page.getByRole('button', { name: '配方历史', exact: true }).click()
}

test('合并配方可逐次翻页、筛选相同配方、切换显示方式，保留毫秒精度', async ({ page }) => {
  let range: string[] = []
  await showHistory(page, (route, params) => {
    const bounds = [params.get('from')!, params.get('to')!]
    if (params.get('segmentId')) {
      expect(bounds).toEqual(range)
      expect(params.get('view')).toBe('runs')
      expect(params.get('machineId')).toBe(segment.machineId)
      expect(params.get('segmentId')).toBe(segment.segmentId)
      const more = !!params.get('cursor')
      if (more) expect(params.get('cursor')).toBe('c1')
      return route.fulfill({ json: { nextCursor: more ? undefined : 'c1',
        items: more ? [{ id: '1', startedAt: start }] : [{ id: '3', startedAt: start + 4000 }, { id: '2', startedAt: start + 2000 }] } })
    }
    if (params.get('view') === 'runs') {
      expect(params.get('recipeId')).toBe(recipeId)
      return route.fulfill({ json: { items: [{ ...segment, count: undefined, lastAt: undefined, stale: true, running: false }] } })
    }
    expect(params.get('view')).toBe('segments')
    if (params.get('recipeId')) {
      expect(params.get('recipeId')).toBe(recipeId)
      expect(params.get('machineId')).toBe('')
      return route.fulfill({ json: { items: [segment, { ...segment, machineId: machines[1].machineId, id: 'segment:19' }] } })
    }
    range = bounds
    return route.fulfill({ json: { items: [segment] } })
  })
  const history = page.locator('.recipe-history')
  await expect(history.getByRole('button', { name: '合并显示' })).toHaveAttribute('aria-pressed', 'true')
  const row = history.locator('.run').first()
  await expect(row).toContainText('3 次')
  await row.click()
  const details = history.locator('.snapshot')
  await expect(details).toContainText('平均提交间隔 2 秒')
  await expect(details).toContainText('理论加工量 12 份')
  await expect(details).toContainText('82%')
  await details.getByRole('button', { name: '查看逐次提交时间' }).click()
  const times = history.locator('.times time')
  await expect(times).toHaveCount(2)
  await expect(times.first()).toContainText('.123')
  await details.getByRole('button', { name: '下一页提交时间' }).click()
  await expect(times).toHaveCount(1)
  await expect(details.getByRole('button', { name: '下一页提交时间' })).toBeDisabled()
  await details.getByRole('button', { name: '上一页提交时间' }).click()
  await expect(times).toHaveCount(2)
  await page.setViewportSize({ width: 390, height: 870 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
  await details.getByRole('button', { name: '查看同配方机器' }).click()
  await expect(history.locator('.run')).toHaveCount(2)
  await expect(history).toContainText(machines[1].name)
  await history.getByRole('button', { name: '逐次显示' }).click()
  await expect(row).toContainText('状态未知')
  await expect(row).not.toContainText('运行中')
  await expect(row).toContainText('.123')
  await expect(history.getByRole('button', { name: '清除同配方筛选' })).toBeVisible()
})

test('分页失效提示刷新，容量淘汰、正常过期和损坏与采集缺口分开显示', async ({ page }) => {
  let first = true
  await showHistory(page, (route, params) => {
    if (params.get('cursor')) {
      first = false
      return route.fulfill({ status: 400, json: { message: '配方分页范围已变化，请刷新后重试' } })
    }
    return route.fulfill({ json: { items: [{ ...segment, observedAt: Date.now() - 61000 }], nextCursor: first ? 's1' : undefined,
      hasExpired: true, hasEvictions: true, hasCorruption: true, hasCaptureGaps: false, hasGaps: true } })
  })
  const history = page.locator('.recipe-history')
  await expect(history).toContainText('状态未知')
  await expect(history).toContainText('容量限制')
  await expect(history).toContainText('保留期限')
  await expect(history).toContainText('数据损坏')
  await expect(history).not.toContainText('采集缺口')
  await history.getByRole('button', { name: '加载更多' }).click()
  await expect(history).toContainText('配方分页范围已变化')
  await expect(history.locator('.run')).toHaveCount(1)
  await expect(history.getByRole('button', { name: '加载更多' })).toHaveCount(0)
  await history.getByRole('button', { name: '刷新历史', exact: true }).click()
  await expect(history).not.toContainText('配方分页范围已变化')
})
