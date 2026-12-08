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
    const url = new URL(route.request().url())
    const endpoint = url.pathname.substring('/api/v1'.length)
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
      case '/statistics': {
        const day = 86400000
        const from = Math.floor(Number(url.searchParams.get('from')) / day) * day
        const to = Math.ceil(Number(url.searchParams.get('to')) / day) * day
        return json(route, { from, to, days: [{ startedAt: from, faultCount: 3 }],
          machineRanks: [{ machineId: machine.machineId, name: machine.name, faultCount: 3 }] })
      }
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

test.describe('历史范围', () => {
  test.use({ timezoneId: 'Asia/Shanghai' })

  test('自定义范围应用前保留已选区间，统计标明实际 UTC 汇总日期', async ({ page }) => {
    const now = Date.parse('2026-12-08T10:00:00Z')
    await page.clock.setFixedTime(now)
    await page.setViewportSize({ width: 390, height: 870 })
    await mockMonitor(page)
    await page.goto('/')

    function requestBounds(path: string) {
      return page.waitForRequest(request => {
        const url = new URL(request.url())
        return url.pathname === '/api/v1' + path && (path !== '/faults' || url.searchParams.get('state') === 'history')
      }).then(request => {
        const params = new URL(request.url()).searchParams
        return [params.get('from'), params.get('to')]
      })
    }

    function historyRequests() {
      return Promise.all([requestBounds('/faults'), requestBounds('/statistics')])
    }

    const presetBounds = [String(now - 3600000), String(now)]
    const initial = historyRequests()
    await page.getByRole('button', { name: '历史与统计' }).click()
    expect(await initial).toEqual([presetBounds, presetBounds])
    await expect(page.getByText('按 UTC 日汇总 · 2026-12-08')).toBeVisible()

    await page.getByRole('button', { name: '自定义', exact: true }).click()
    const picker = page.getByRole('button', { name: '应用', exact: true })
    const start = page.getByLabel('开始时间')
    const end = page.getByLabel('结束时间')
    await expect(picker).toBeDisabled()
    const pending = historyRequests()
    await start.fill('2026-12-05T01:30')
    await end.fill('2026-12-04T09:00')
    await expect(picker).toBeDisabled()
    expect(await pending).toEqual([presetBounds, presetBounds])

    await end.fill('2026-12-06T09:00')
    await expect(picker).toBeEnabled()
    expect(await historyRequests()).toEqual([presetBounds, presetBounds])
    await expect(page.getByRole('button', { name: '近 1 小时' })).toHaveAttribute('aria-pressed', 'true')

    const customBounds = ['2026-12-04T17:30:00Z', '2026-12-06T01:00:00Z'].map(date => String(Date.parse(date)))
    const applied = historyRequests()
    await picker.click()
    expect(await applied).toEqual([customBounds, customBounds])
    await expect(page.getByText('按 UTC 日汇总 · 2026-12-04 至 2026-12-06')).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)

    await page.getByRole('navigation').getByRole('button', { name: '机器', exact: true }).click()
    const machineHistory = requestBounds('/machines/' + machine.machineId + '/history')
    await page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ }).click()
    expect(await machineHistory).toEqual(customBounds)
  })
})

test('故障分组从服务端首页筛选，并提示其他筛选只匹配已载入记录', async ({ page }) => {
  await mockMonitor(page)
  await page.route('**/api/v1/groups', route => route.fulfill({ json: [{ id: 9, name: '蒸汽车间' }] }))
  await page.route('**/api/v1/faults?*', route => {
    const params = new URL(route.request().url()).searchParams
    if (params.get('groupId') === '9') {
      expect(params.has('cursor')).toBe(false)
      return route.fulfill({ json: { items: [{ ...fault, id: 1, groupId: 9, machineName: '车间机器' }] } })
    }
    const nextPage = params.has('cursor')
    return route.fulfill({ json: { items: [{ ...fault, id: nextPage ? 3 : 2 }], nextCursor: nextPage ? null : 'next' } })
  })
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  await page.getByRole('searchbox', { name: '搜索故障' }).fill('车间机器')
  await expect(page.getByText('筛选仅匹配已载入记录。')).toBeVisible()
  await page.getByRole('button', { name: '加载更多' }).click()
  await expect(page.getByText('筛选仅匹配已载入记录。')).toBeHidden()
  await page.getByLabel('故障分组').selectOption('9')
  await expect(page.getByRole('button', { name: /车间机器/ })).toBeVisible()
  await expect(page.getByText('筛选仅匹配已载入记录。')).toBeHidden()
})

test('既有故障区分首次观测与未知的发生时间', async ({ page }) => {
  await mockMonitor(page)
  const baseline = { ...fault, baseline: true, availability: 'LOADED' }
  await page.route('**/api/v1/faults?*', route => route.fulfill({ json: { items: [baseline] } }))
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: baseline }))
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  const row = page.getByRole('button', { name: /蒸汽不足/ })
  await expect(row.getByText(/首次观测/)).toBeVisible()
  await row.click()
  const detail = page.getByRole('region', { name: '故障详情' })
  await expect(detail.getByText('首次观测前已发生，具体时间未知')).toBeVisible()
  await expect(detail.getByText('首次观测', { exact: true })).toBeVisible()
  await expect(detail.getByText('自首次观测经过')).toBeVisible()
  await expect(detail.getByText('持续', { exact: true })).toBeHidden()
})

test('故障详情失败保留列表，隐藏旧投递结果，并可重试恢复', async ({ page }) => {
  await mockMonitor(page)
  let outcome: 'failed' | 'empty' | 'sent' | 'pending' = 'failed'
  await page.route('**/api/v1/faults/2', route => {
    if (outcome === 'failed') return route.fulfill({ json: { message: '通知记录暂不可读取' }, status: 503 })
    return route.fulfill({ json: { ...fault, deliveries: outcome === 'empty' ? [] : [
      { id: 7, target: '测试群', kind: 'FAULT', status: outcome },
    ] } })
  })
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  const row = page.getByRole('button', { name: /蒸汽不足/ })
  await row.click()
  const detail = page.getByRole('region', { name: '故障详情' })
  const failure = detail.getByRole('alert')
  await expect(failure).toContainText('QQ 投递结果暂不可用')
  await expect(row).toBeVisible()
  await expect(detail.getByText('power_loss', { exact: true })).toBeVisible()
  await expect(detail.getByText('暂无投递记录')).toBeHidden()

  outcome = 'empty'
  await detail.getByRole('button', { name: '重试故障详情' }).click()
  await expect(failure).toBeHidden()
  await expect(detail.getByText('暂无投递记录')).toBeVisible()

  outcome = 'sent'
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(detail.getByText('已送达', { exact: true })).toBeVisible()
  await expect(detail.getByText('暂无投递记录')).toBeHidden()

  outcome = 'failed'
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(failure).toContainText('通知记录暂不可读取')
  await expect(detail.getByText('已送达', { exact: true })).toBeHidden()
  await expect(detail.getByRole('heading', { name: 'QQ 投递记录' })).toBeHidden()

  outcome = 'pending'
  await detail.getByRole('button', { name: '重试故障详情' }).click()
  await expect(failure).toBeHidden()
  await expect(detail.getByText('排队中', { exact: true })).toBeVisible()
})

test('故障详情成功时使用最新恢复状态，即使列表刷新失败', async ({ page }) => {
  await mockMonitor(page)
  let recovered = false
  await page.route('**/api/v1/faults?*', route => recovered
    ? route.fulfill({ json: { message: '列表暂不可用' }, status: 503 })
    : route.fulfill({ json: { items: [fault] } }))
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: recovered
    ? { ...fault, endedAt: fault.startedAt + 3000, endChange: 'RECOVERED', deliveries: [
      { id: 8, target: '测试群', kind: 'RECOVERY', status: 'SENT' },
    ] } : fault }))
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  await page.getByRole('button', { name: /蒸汽不足/ }).click()
  const detail = page.getByRole('region', { name: '故障详情' })
  await expect(detail.getByText('未恢复', { exact: true })).toBeVisible()
  recovered = true
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(detail.getByText('已恢复', { exact: true })).toBeVisible()
  await expect(detail.getByText('已送达', { exact: true })).toBeVisible()
  await expect(detail.getByText('未恢复', { exact: true })).toBeHidden()
})

test('私聊告警只允许绑定玩家修改，并以服务端确认的设置为准', async ({ page }) => {
  await mockMonitor(page)
  let binding = { bound: false, enabled: false }
  let writes = 0
  let releaseFailure!: () => void
  const blockedResponse = new Promise<void>(resolve => { releaseFailure = resolve })
  await page.route('**/api/v1/me/qq', route => route.fulfill({ json: binding }))
  await page.route('**/api/v1/me/qq/challenges', route => route.fulfill({ json: { code: 'BINDME' }, status: 201 }))
  await page.route('**/api/v1/me/qq/preferences', async route => {
    expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
    const { enabled } = route.request().postDataJSON()
    writes++
    if (writes === 1) {
      expect(enabled).toBe(false)
      await blockedResponse
      binding.enabled = false
      return route.fulfill({ json: { message: '未收到保存结果' }, status: 503 })
    }
    if (writes === 2) binding.enabled = enabled
    else binding = { bound: false, enabled: false }
    return route.fulfill({ json: binding })
  })
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '设置' }).click()
  const preference = page.getByRole('checkbox', { name: '接收私聊告警' })
  await expect(preference).toBeDisabled()
  await expect(preference).not.toBeChecked()
  expect(writes).toBe(0)
  await page.getByRole('button', { name: '获取绑定码' }).click()
  await expect(page.getByText('/绑定 BINDME')).toBeVisible()
  binding = { bound: true, enabled: true }
  await page.getByRole('button', { name: '刷新绑定状态' }).click()
  await expect(preference).toBeEnabled()
  await expect(preference).toBeChecked()

  try {
    await preference.click()
    await expect(preference).toBeDisabled()
    await expect(preference).toBeChecked()
  } finally {
    releaseFailure()
  }
  await expect(page.getByRole('alert')).toHaveText('未收到保存结果')
  await expect(preference).toBeEnabled()
  await expect(preference).not.toBeChecked()
  await expect(page.getByText('通知偏好已保存')).toBeHidden()

  await preference.click()
  await expect(preference).toBeChecked()
  await expect(page.getByText('通知偏好已保存')).toBeVisible()
  await preference.click()
  await expect(preference).toBeDisabled()
  await expect(preference).not.toBeChecked()
  await expect(page.getByRole('alert')).toHaveText('通知偏好未保存，请检查当前绑定状态。')
  await expect(page.getByText('通知偏好已保存')).toBeHidden()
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
