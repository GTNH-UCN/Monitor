import { expect, test, type Page, type Route } from '@playwright/test'

const machine = {
  machineId: 'd56464f7-4862-41f4-a4de-d3e231d88d01', dimension: 0, x: -948, y: 64, z: -1038,
  name: '大型蒸汽研磨机', availability: 'LOADED', activity: 'RUNNING', energyKind: 'STEAM',
  observedAt: 1796716688000, progress: 70, maxProgress: 120, recipeSummary: '铜矿粉',
  recipe: { inputs: [{ displayName: '铜矿石', quantity: '9007199254740993' }], outputs: [{ displayName: '铜矿粉', quantity: 2 }] },
  pendingOutputs: [{ displayName: '本轮富集铜矿粉', amount: '16', kind: 'item' }],
}
const fault = {
  id: 2, machineId: machine.machineId, kind: 'STEAM_SUPPLY_LOSS', gtReason: 'power_loss',
  startedAt: 1796716688000,
}

async function mockMonitor(page: Page, initiallySignedIn = true) {
  let signedIn = initiallySignedIn
  let favorite = false
  let mixedRevocation = false
  let secondAccount = false
  async function json(route: Route, value: unknown, status = 200) { await route.fulfill({ json: value, status }) }
  await page.route('**/api/v1/**', async route => {
    const endpoint = new URL(route.request().url()).pathname.substring('/api/v1'.length)
    switch (endpoint) {
      case '/auth/me':
        return signedIn
          ? json(route, secondAccount ? { uuid: 'ccb0a2f5-3e4d-4f86-9c31-f4f62a3960c6', name: 'Beth', role: 'viewer', csrfToken: 'second-token' }
            : { uuid: machine.machineId, name: 'Alisa', role: 'viewer', csrfToken: 'fixture-token' })
          : json(route, { message: '请登录' }, 401)
      case '/auth/challenges': return json(route, { code: 'TESTCODE', expiresAt: Date.now() + 300000 }, 201)
      case '/auth/challenges/complete': {
        signedIn = true
        return json(route, { status: 'signed_in' })
      }
      case '/overview': return json(route, { discovered: 1, loaded: 1, running: 1, faulted: 1, updatedAt: machine.observedAt })
      case '/machines': return mixedRevocation ? json(route, { message: '请登录' }, 401) : json(route, { items: [machine], total: 1 })
      case '/machines/' + machine.machineId: return json(route, machine)
      case '/machines/' + machine.machineId + '/history':
        return json(route, { buckets: [{ startedAt: machine.observedAt, observedMs: 1000, runningMs: 250 }] })
      case '/faults': return json(route, { items: [fault] })
      case '/groups': return json(route, [])
      case '/me/favorites': return secondAccount ? json(route, { message: '收藏暂不可用' }, 503) : json(route, favorite ? [machine.machineId] : [])
      case '/me/favorites/' + machine.machineId:
        expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
        favorite = route.request().method() === 'PUT'
        return route.fulfill({ status: 204 })
      default: return json(route, { message: '暂不可用' }, 503)
    }
  })
  return {
    revokeWhileProfileResponds() { mixedRevocation = true },
    nextLoginAsAnotherAccount() { mixedRevocation = false; signedIn = false; secondAccount = true },
  }
}

test('登录后可搜索、查看详情、收藏，并在刷新后保留选择', async ({ page }) => {
  await mockMonitor(page, false)
  await page.goto('/')
  await expect(page.getByRole('heading', { name: '游戏身份登录' })).toBeVisible()
  await page.getByRole('button', { name: '生成登录码' }).click()
  await expect(page.getByText('/gtmon login TESTCODE')).toBeVisible()
  await page.getByRole('searchbox', { name: '搜索机器' }).fill('zhengqi')
  const machineButton = page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ })
  await expect(machineButton).toBeVisible()
  await machineButton.click()
  await expect(page.getByRole('heading', { name: '当前配方' })).toBeVisible()
  await expect(page.getByRole('heading', { name: '模板产物' })).toBeVisible()
  await expect(page.getByRole('region', { name: '本轮待输出' }).getByText('本轮富集铜矿粉')).toBeVisible()
  await expect(page.getByRole('img', { name: '运行率变化趋势' }).locator('canvas').first()).toBeVisible()
  await expect(page.getByText('9,007,199,254,740,993')).toBeVisible()
  await page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true }).click()
  await expect(page.getByRole('button', { name: '取消收藏 大型蒸汽研磨机' })).toBeVisible()
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(machineButton).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByRole('searchbox', { name: '搜索机器' })).toHaveValue('zhengqi')
})

test('会话撤销后忽略并发旧响应，换号后不复用上个账号收藏', async ({ page }) => {
  const account = await mockMonitor(page)
  await page.goto('/')
  await page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true }).click()
  await expect(page.getByRole('button', { name: '取消收藏 大型蒸汽研磨机' })).toBeVisible()
  account.revokeWhileProfileResponds()
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(page.getByRole('heading', { name: '游戏身份登录' })).toBeVisible()
  account.nextLoginAsAnotherAccount()
  await page.getByRole('button', { name: '生成登录码' }).click()
  await expect(page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true })).toBeVisible()
})

for (const width of [390, 1024, 1440]) {
  test(`${width}px 深浅界面无横向溢出，故障可打开`, async ({ page }) => {
    await mockMonitor(page)
    await page.setViewportSize({ width, height: 870 })
    await page.goto('/')
    await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
    await page.getByRole('button', { name: /蒸汽不足/ }).click()
    await expect(page.getByRole('heading', { name: '蒸汽不足' })).toBeVisible()
    await expect(page.getByText('power_loss', { exact: true })).toBeVisible()
    await page.getByRole('button', { name: '浅色' }).click()
    await expect(page.locator('.app')).toHaveAttribute('data-theme', 'light')
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
    await page.getByRole('button', { name: '深色' }).click()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
    if (width === 390) {
      await page.getByRole('button', { name: '‹ 返回故障列表' }).click()
      await expect(page.getByRole('region', { name: '故障列表' })).toBeVisible()
    }
  })
}
