import { expect, test, type Page } from '@playwright/test'

const id = (index: number) => '11111111-2222-4333-8444-' + String(index).padStart(12, '0')
const row = (page: Page, index: number) => page.locator('[data-id="' + id(index) + '"]')

async function install(page: Page, mobile = false) {
  await page.setViewportSize({ width: mobile ? 390 : 1440, height: 900 })
  const catalog = Array.from({ length: 1000 }, (_, i) => ({
    machineId: id(i), name: '高级电路组装机 ' + Math.floor(i / 250),
    alias: 'R-' + String(i).padStart(4, '0') + (i % 3 ? '' : ' 长名称'.repeat(8)),
    dimension: 0, metaId: 1180 + Math.floor(i / 250), x: i, y: 60, z: 80,
    energyKind: 'EU', voltageTier: i < 500 ? 3 : 2,
  }))
  const reads = { fleet: 0, history: 0, progress: 21 }
  await page.route('**/api/v1/**', async route => {
    const url = new URL(route.request().url())
    const path = url.pathname.slice('/api/v1'.length)
    switch (path) {
      case '/auth/me': return route.fulfill({ json: {
        accountId: '1', playerId: '2', qqBound: true, username: 'Alisa', csrfToken: 'fixture', role: 'viewer',
      } })
      case '/hidden': return route.fulfill({ json: { globalModels: [], personal: [] } })
      case '/me/favorites': case '/groups': return route.fulfill({ json: [] })
      case '/fleet':
        reads.fleet++
        return route.fulfill({ json: {
          total: catalog.length, offset: 0, catalogVersion: 'a', snapshotVersion: String(reads.fleet),
          overview: { discovered: catalog.length, loaded: catalog.length, running: 999, faulted: 1, updatedAt: Date.now() },
          catalog: url.searchParams.has('catalog') ? undefined : catalog,
          states: catalog.map((_, i) => ({
            availability: 'LOADED', activity: i === 997 ? 'FAULTED' : 'RUNNING',
            observedAt: Date.now(), progress: reads.progress, maxProgress: 100,
          })),
        } })
      case '/faults': return route.fulfill({ json: { items: [] } })
      default: {
        if (path.endsWith('/history')) {
          reads.history++
          return route.fulfill({ json: { buckets: [] } })
        }
        const machine = catalog.find(m => path === '/machines/' + m.machineId)
        if (machine) return route.fulfill({ json: { ...machine, availability: 'LOADED', activity: 'RUNNING' } })
        return route.fulfill({ status: 404, json: { message: '无此接口' } })
      }
    }
  })
  await page.goto('/')
  await expect(row(page, 0)).toBeVisible()
  await expect(page.locator('.list-pane .pane-heading-title')).toContainText('1000 台')
  return reads
}

test('千台机器仅挂载可见行，跨窗口连选和切换网格时保留勾选与完整数量', async ({ page }) => {
  const reads = await install(page)
  const pane = page.locator('.machine-split .list-pane')
  expect(await page.locator('*').count()).toBeLessThanOrEqual(4000)
  expect(await page.locator('.fleet-entry').count()).toBeLessThan(100)
  await row(page, 0).locator('.dense').click({ modifiers: ['Control'] })
  await expect(page.locator('.batch-bar')).toContainText('已选 1 台')
  await pane.evaluate(el => el.scrollTop = el.scrollHeight)
  await row(page, 999).getByRole('checkbox').click({ modifiers: ['Shift'] })
  await expect(page.locator('.batch-bar')).toContainText('已选 1000 台')
  await page.getByRole('button', { name: '网格', exact: true }).click()
  await expect(row(page, 999).getByRole('checkbox')).toBeChecked()
  await pane.evaluate(el => el.scrollTop = 0)
  await expect(row(page, 0).getByRole('checkbox')).toBeChecked()
  await page.locator('.compact-toggle').click()
  await expect(row(page, 0).locator('.machine-card')).toBeVisible()
  await page.getByRole('button', { name: '列表', exact: true }).click()
  await expect(row(page, 0).getByRole('checkbox')).toBeChecked()
  reads.progress = 72
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(row(page, 0)).toContainText('72%')
  await expect(page.locator('.batch-bar')).toContainText('已选 1000 台')
})

test('跨折叠电压和型号跳转故障，连续 J/K 只读最终目标详情且不重拉整表', async ({ page }) => {
  const reads = await install(page)
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await page.locator('.voltage-group-header').filter({ hasText: 'MV' }).click()
  const requests = reads.fleet
  await page.locator('.jump-fault').click()
  await expect(row(page, 997).locator('.dense')).toHaveAttribute('aria-pressed', 'true')
  await expect(row(page, 997)).toBeInViewport()
  await expect(page.locator('.detail-hero h2')).toContainText('R-0997')
  await expect.poll(() => reads.history).toBe(1)
  await page.evaluate(async () => {
    for (const key of ['j', 'j', 'j', 'k', 'k']) {
      window.dispatchEvent(new KeyboardEvent('keydown', { key }))
      await Promise.resolve()
    }
  })
  await expect(row(page, 998).locator('.dense')).toHaveAttribute('aria-pressed', 'true')
  await expect(row(page, 998)).toBeInViewport()
  await expect.poll(() => reads.history).toBe(2)
  expect(reads.fleet).toBe(requests)
})

test('Shift 仅覆盖展开组，全选匹配项包含折叠组', async ({ page }) => {
  await install(page)
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await page.locator('.model-group-header').last().click()
  await page.locator('.model-group-header').first().click()
  await page.locator('.start-multi').click()
  await row(page, 0).getByRole('checkbox').click()
  await page.locator('.machine-split .list-pane').evaluate(el => el.scrollTop = el.scrollHeight)
  await row(page, 999).getByRole('checkbox').click({ modifiers: ['Shift'] })
  await expect(page.locator('.batch-bar')).toContainText('已选 500 台')
  await page.locator('.batch-select-all').click()
  await expect(page.locator('.batch-bar')).toContainText('已选 1000 台')
})

test('移动端页面滚动支持不等高长名与网格，返回后可继续巡检', async ({ page }) => {
  await install(page, true)
  await page.locator('.name-toggle').click()
  await page.getByRole('button', { name: '网格', exact: true }).click()
  await expect(row(page, 0).locator('.original')).toBeVisible()
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight))
  await expect(row(page, 999)).toBeAttached()
  await row(page, 999).locator('.dense').click()
  await expect(page.locator('.detail-hero h2')).toContainText('R-0999')
  await page.getByRole('button', { name: '返回机器列表' }).click()
  await expect(row(page, 999)).toBeInViewport()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})

test('滚动中切换密度和全名后保留可见机台，自动刷新不会回到第一行', async ({ page }) => {
  const reads = await install(page)
  const pane = page.locator('.machine-split .list-pane')
  await pane.evaluate(el => el.scrollTop = 14000)
  await expect(row(page, 407)).toBeInViewport()
  await page.locator('.name-toggle').click()
  await expect(row(page, 407)).toBeInViewport()
  await page.getByRole('button', { name: '网格', exact: true }).click()
  await expect(row(page, 407)).toBeInViewport()
  await page.locator('.compact-toggle').click()
  await expect(row(page, 407)).toBeInViewport()
  reads.progress = 77
  await expect(row(page, 407)).toContainText('77%', { timeout: 6000 })
  await expect(row(page, 407)).toBeInViewport()
})

test('切换目标或标签时取消旧详情和监控请求，延迟的上一台机器不会覆盖当前机台', async ({ page }) => {
  await install(page)
  await page.evaluate(id => {
    const fetch = window.fetch
    window.fetch = (input, init) => {
      const url = String(input)
      const key = url.endsWith('/machines/' + id) ? 'detail' : url.startsWith('/api/v1/fleet') ? 'fleet' : ''
      if (!key || sessionStorage.getItem(key)) return fetch(input, init)
      sessionStorage.setItem(key, 'started')
      return new Promise<Response>((_, reject) => {
        init!.signal!.addEventListener('abort', () => {
          sessionStorage.setItem(key, 'aborted')
          reject(init!.signal!.reason)
        })
      })
    }
  }, id(4))
  const state = (key: string) => page.evaluate(k => sessionStorage.getItem(k), key)
  await row(page, 4).locator('.dense').click()
  await expect.poll(() => state('detail')).toBe('started')
  await page.keyboard.press('j')
  await expect.poll(() => state('detail')).toBe('aborted')
  await expect(page.locator('.detail-hero h2')).toContainText('R-0005')
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect.poll(() => state('fleet')).toBe('started')
  await page.getByRole('button', { name: '能耗流向', exact: true }).click()
  await expect.poll(() => state('fleet')).toBe('aborted')
  await expect(page.locator('.energy .consumer').first()).toBeVisible()
  await expect(page.getByRole('alert')).toHaveCount(0)
})

test('历史请求仍在等待时优先展示已返回的实时机器详情', async ({ page }) => {
  await install(page)
  let release!: () => void
  const pending = new Promise<void>(resolve => { release = resolve })
  const detail = '/api/v1/machines/' + id(2)
  await page.route(url => url.pathname === detail, route => route.fulfill({ json: {
    machineId: id(2), alias: '最新名称', name: '高级电路组装机 0', activity: 'RUNNING', availability: 'LOADED',
    x: 2, y: 60, z: 80, dimension: 0, observedAt: Date.now(), energyKind: 'EU',
  } }))
  await page.route(url => url.pathname === detail + '/history', async route => {
    await pending
    await route.fulfill({ json: { buckets: [], events: [] } })
  })
  const requested = page.waitForRequest(request => new URL(request.url()).pathname === detail + '/history')
  await row(page, 2).locator('.dense').click()
  await requested
  try {
    await expect(page.locator('.detail-hero h2')).toContainText('最新名称')
  } finally {
    release()
  }
})

test('千台批量预览和能耗排行可独立滚到末尾，改变行高后仍能返回首行', async ({ page }) => {
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  await install(page)
  await page.locator('.start-multi').click()
  await page.locator('.batch-select-all').click()
  await page.locator('.batch-edit').click()
  const preview = page.locator('.batch-dialog .preview')
  await page.getByRole('textbox', { name: '追加备注' }).fill('周一检修')
  await expect(page.locator('.batch-dialog')).toContainText('1000 台有改动')
  await preview.evaluate(el => el.scrollTop = el.scrollHeight)
  await expect(preview.locator('[data-row="' + id(999) + '"]')).toBeAttached()
  expect(await preview.locator('[data-row]').count()).toBeLessThan(80)
  await preview.evaluate(el => el.scrollTop = 0)
  await expect(preview.locator('[data-row="' + id(0) + '"]')).toBeInViewport()
  await page.keyboard.press('Escape')
  await page.getByRole('button', { name: '退出多选' }).click()
  await page.getByRole('button', { name: '能耗流向', exact: true }).click()
  const rank = page.locator('.energy .rank')
  await expect(rank.locator('.consumer').first()).toBeVisible()
  await rank.evaluate(el => el.scrollTop = el.scrollHeight)
  await expect(rank.locator('[data-row="' + id(999) + '"]')).toBeAttached()
  expect(await rank.locator('.consumer').count()).toBeLessThan(80)
  await rank.evaluate(el => el.scrollTop = 0)
  await expect(rank.locator('[data-row="' + id(0) + '"]')).toBeInViewport()
  expect(errors).toEqual([])
})

test('故障深翻页只在版本改变时重读后页，虚拟列表能看到更新的尾项', async ({ page }) => {
  await install(page)
  let revision = 1
  let extra = 0
  const rows = Array.from({ length: 200 }, (_, i) => ({
    id: i + 1, machineId: id(i), kind: 'ELECTRIC_POWER_LOSS', startedAt: Date.now() - i * 1000,
  }))
  await page.route('**/api/v1/faults?*', route => {
    const cursor = new URL(route.request().url()).searchParams.get('cursor')
    if (cursor) extra++
    return route.fulfill({ json: {
      items: cursor ? rows.slice(100).map(r => ({ ...r, silenced: revision === 2 })) : rows.slice(0, 100),
      nextCursor: cursor ? undefined : 'more', revision: String(revision),
    } })
  })
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  const pane = page.getByRole('region', { name: '故障列表' })
  await pane.getByRole('button', { name: '加载更多' }).click()
  await expect(pane).toContainText('200 条')
  await pane.evaluate(el => el.scrollTop = el.scrollHeight)
  const last = pane.locator('[data-row="200"]')
  await expect(last).toBeAttached()
  expect(await pane.locator('.fault-row').count()).toBeLessThan(80)
  const refresh = page.getByRole('button', { name: '刷新', exact: true })
  await Promise.all([page.waitForResponse('**/api/v1/faults?*'), refresh.click()])
  await expect(refresh).toBeEnabled()
  expect(extra).toBe(1)
  revision = 2
  await refresh.click()
  await expect(last).toContainText('已静音')
  expect(extra).toBe(2)
})
