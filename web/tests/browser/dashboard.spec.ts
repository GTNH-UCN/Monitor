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

async function mockMonitor(page: Page, initiallySignedIn = true, role: 'viewer' | 'admin' = 'viewer', existingLayout = true) {
  // 旧版用户的分组网格偏好在升级和刷新后继续生效。
  if (existingLayout) await page.addInitScript(() => {
    if (!localStorage.getItem('gtmon:layout')) localStorage.setItem('gtmon:layout', 'grid')
  })
  let signedIn = initiallySignedIn
  let favorite = false
  let mixedRevocation = false
  let secondAccount = false
  let linked = initiallySignedIn
  let qqBound = initiallySignedIn
  let confirmed = false
  async function json(route: Route, value: unknown, status = 200) { await route.fulfill({ json: value, status }) }
  await page.route('**/api/v1/**', async route => {
    const url = new URL(route.request().url())
    const endpoint = url.pathname.substring('/api/v1'.length)
    switch (endpoint) {
      case '/auth/me':
        return signedIn
          ? json(route, secondAccount ? { accountId: 'ccb0a2f5-3e4d-4f86-9c31-f4f62a3960c6', username: 'Beth', role,
              csrfToken: 'second-token', playerId: 'ccb0a2f5-3e4d-4f86-9c31-f4f62a3960c7', playerName: 'BethMC', qqBound: true }
            : { accountId: 'feb9f13d-434a-487f-b81d-d3e231d88d02', username: 'Alisa', role, csrfToken: 'fixture-token',
              playerId: linked ? machine.machineId : null, playerName: linked ? 'AlisaMC' : null, qqBound })
          : json(route, { message: '请登录' }, 401)
      case '/auth/login':
        expect(route.request().method()).toBe('POST')
        expect(route.request().postDataJSON()).toEqual({ username: secondAccount ? 'Beth' : 'Alisa', password: 'test-password' })
        signedIn = true
        if (!secondAccount) { linked = true; qqBound = true }
        return route.fulfill({ status: 204 })
      case '/auth/register':
        expect(route.request().method()).toBe('POST')
        expect(route.request().postDataJSON()).toEqual({ username: secondAccount ? 'Beth' : 'Alisa', password: 'test-password' })
        signedIn = true
        linked = false
        qqBound = false
        return route.fulfill({ status: 204 })
      case '/auth/logout':
        signedIn = false
        return route.fulfill({ status: 204 })
      case '/auth/password/reset':
        expect(route.request().postDataJSON()).toEqual({ username: 'Alisa', code: 'RESETCODE', password: 'test-password' })
        return route.fulfill({ status: 204 })
      case '/me/minecraft/challenges':
        return json(route, { code: 'BINDCODE', expiresAt: Date.now() + 300000 }, 201)
      case '/me/minecraft/challenges/complete':
        if (confirmed) linked = true
        return json(route, { status: confirmed ? 'bound' : 'pending' })
      case '/fleet': return json(route, { message: '旧版服务未提供此接口' }, 404)
      case '/overview': return json(route, { discovered: 1, loaded: 1, running: 1, faulted: 1, updatedAt: machine.observedAt })
      case '/machines': return json(route, { items: [machine], total: 1 })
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
      case '/silences': return json(route, [])
      case '/hidden': return json(route, { globalModels: [], personal: [] })
      case '/alert-rules': return json(route, [])
      case '/me/qq': return json(route, {})
      case '/me/favorites':
        if (mixedRevocation || !signedIn) return json(route, { message: '请登录' }, 401)
        return secondAccount ? json(route, { message: '收藏暂不可用' }, 503) : json(route, favorite ? [machine.machineId] : [])
      case '/me/favorites/' + machine.machineId:
        expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
        favorite = route.request().method() === 'PUT'
        return route.fulfill({ status: 204 })
      default: return json(route, { message: '暂不可用' }, 503)
    }
  })
  return {
    confirmGameAccount() { confirmed = true },
    confirmQqAccount() { qqBound = true },
    unlinkQqAccount() { qqBound = false },
    revokeWhileProfileResponds() { mixedRevocation = true },
    nextLoginAsAnotherAccount() { mixedRevocation = false; signedIn = false; secondAccount = true },
  }
}

async function login(page: Page, name: 'Alisa' | 'Beth' = 'Alisa') {
  const dialog = page.getByRole('dialog')
  await dialog.getByLabel('用户名').fill(name)
  await dialog.getByLabel('密码', { exact: true }).fill('test-password')
  await dialog.getByRole('button', { name: '登录', exact: true }).click()
  await expect(dialog).toBeHidden()
  await expect(page.getByRole('button', { name, exact: true })).toBeVisible()
}

test('访客可搜索和查看实时配方，登录收藏后保留筛选与选择', async ({ page }) => {
  await mockMonitor(page, false)
  await page.goto('/')
  await page.getByRole('searchbox', { name: '搜索机器' }).fill('zhengqi')
  const machineButton = page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ })
  await expect(machineButton).toBeVisible()
  await machineButton.click()
  await expect(page.getByRole('heading', { name: '当前配方' })).toBeVisible()
  await expect(page.getByRole('heading', { name: '模板产物' })).toBeVisible()
  await expect(page.getByRole('region', { name: '本轮待输出' }).getByText('本轮富集铜矿粉')).toBeVisible()
  await expect(page.getByRole('img', { name: '运行率变化趋势' }).locator('canvas').first()).toBeVisible()
  await expect(page.getByText('9,007,199,254,740,993')).toBeVisible()
  const favorite = page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true })
  await favorite.click()
  await login(page)
  await favorite.click()
  await expect(page.getByRole('button', { name: '取消收藏 大型蒸汽研磨机' })).toBeVisible()
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(machineButton).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByRole('searchbox', { name: '搜索机器' })).toHaveValue('zhengqi')
})

test('中文名和图标材质包应用到看板，未滚动到的图标不预先下载', async ({ page }) => {
  await mockMonitor(page, false)
  const rows = Array.from({ length: 180 }, (_, index) => ({
    ...machine, machineId: `${machine.machineId}-${index}`, name: `English machine ${index}`, x: index,
    display: { name: `测试机器 ${String(index + 1).padStart(3, '0')}`, icons: {
      vanilla: `/api/v1/resources/vanilla-${index}`, modernity: `/api/v1/resources/modernity-${index}`,
    } },
  }))
  const downloaded = new Set<string>()
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: rows } }))
  await page.route('**/api/v1/resources/*', route => {
    downloaded.add(new URL(route.request().url()).pathname)
    return route.fulfill({ contentType: 'image/gif',
      body: Buffer.from('R0lGODlhAQABAAAAACwAAAAAAQABAAA=', 'base64') })
  })
  await page.goto('/')
  const first = page.getByRole('button', { name: /测试机器 001.*运行中/ })
  await expect(first).toBeVisible()
  await expect(first.locator('img')).toHaveAttribute('src', /vanilla-0$/)
  await expect.poll(() => downloaded.has('/api/v1/resources/vanilla-0')).toBe(true)
  expect(downloaded.has('/api/v1/resources/vanilla-179')).toBe(false)
  expect([...downloaded].some(path => path.includes('modernity'))).toBe(false)
  await page.getByRole('button', { name: '设置', exact: true }).click()
  await page.getByRole('button', { name: 'Modernity', exact: true }).click()
  await page.getByRole('button', { name: '机器', exact: true }).click()
  await expect(first.locator('img')).toHaveAttribute('src', /modernity-0$/)
  await expect.poll(() => downloaded.has('/api/v1/resources/modernity-0')).toBe(true)
  await page.reload()
  await expect(first.locator('img')).toHaveAttribute('src', /modernity-0$/)
  expect(downloaded.has('/api/v1/resources/modernity-179')).toBe(false)
})

test('旧机器详情自动定位当前身份，复制的传送指令使用当前 UUID', async ({ page, context }) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write'])
  await mockMonitor(page)
  const current = { ...machine, machineId: 'b1000000-0000-4000-8000-000000000000', alias: '恢复的研磨机' }
  await page.route('**/api/v1/machines/' + machine.machineId, route =>
    route.fulfill({ json: { ...current, previousMachineIds: [machine.machineId] } }))
  await page.route('**/api/v1/machines/' + current.machineId, route => route.fulfill({ json: current }))
  await page.goto('/')
  await page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ }).click()
  await expect(page.getByRole('heading', { name: '恢复的研磨机 (大型蒸汽研磨机)', exact: true })).toBeVisible()
  await page.getByRole('button', { name: '更多传送操作', exact: true }).click()
  await page.getByRole('button', { name: '复制传送指令', exact: true }).click()
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe('/gtmon tp ' + current.machineId)
})

test('复制坐标和安全传送指令，并用本人的会话完成网页传送', async ({ page, context }) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write'])
  await mockMonitor(page)
  let allow = false
  await page.route(`**/api/v1/machines/${machine.machineId}/teleport`, route => {
    expect(route.request().method()).toBe('POST')
    expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
    expect(route.request().postData()).toBeNull()
    return allow
      ? route.fulfill({ json: { dimension: -1, x: -946.5, y: 64, z: -1037.5 } })
      : route.fulfill({ status: 409, json: { message: '机器附近没有安全落脚点' } })
  })
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ }).click()
  await page.getByRole('button', { name: '复制坐标', exact: true }).click()
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe('-948, 64, -1038')
  const more = page.getByRole('button', { name: '更多传送操作', exact: true })
  await expect(page.getByRole('button', { name: '复制传送指令', exact: true })).toBeHidden()
  await more.click()
  await page.getByRole('button', { name: '复制传送指令', exact: true }).click()
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe('/gtmon tp ' + machine.machineId)
  await expect(more).toBeFocused()
  await expect(page.getByRole('group', { name: '传送操作', exact: true })).toBeHidden()
  await page.getByRole('button', { name: '传送', exact: true }).click()
  await expect(page.getByRole('alert')).toHaveText('机器附近没有安全落脚点')
  allow = true
  await page.getByRole('button', { name: '传送', exact: true }).click()
  await expect(page.getByRole('status')).toHaveText('已传送至下界 · -946.5, 64, -1037.5')
})

test('会话撤销后保留监控选择，换号后不复用上个账号收藏', async ({ page }) => {
  const account = await mockMonitor(page)
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  const machineButton = page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ })
  await machineButton.click()
  await page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true }).click()
  await expect(page.getByRole('button', { name: '取消收藏 大型蒸汽研磨机' })).toBeVisible()
  account.revokeWhileProfileResponds()
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeVisible()
  await expect(machineButton).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true })).toBeVisible()
  account.nextLoginAsAnotherAccount()
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await login(page, 'Beth')
  await expect(machineButton).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true })).toBeVisible()
})

test('会话失效后只应用迟到的全局隐藏配置', async ({ page }) => {
  const account = await mockMonitor(page)
  const globalMachine = { ...machine, machineId: '08e66f26-a862-45a0-b0e9-29509a0c2812', modelKey: 'meta:471', name: '全局隐藏演示设备' }
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: [machine, globalMachine] } }))
  await page.goto('/')
  const personalCard = page.locator('.machine-card', { hasText: machine.name })
  const globalCard = page.locator('.machine-card', { hasText: globalMachine.name })
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await expect(personalCard).toBeVisible()
  await expect(globalCard).toBeVisible()

  let releaseHidden!: () => void
  const pendingHidden = new Promise<void>(resolve => { releaseHidden = resolve })
  await page.route('**/api/v1/hidden', async route => {
    await pendingHidden
    await route.fulfill({ json: {
      globalModels: [{ modelKey: globalMachine.modelKey }],
      personal: [{ id: 1, scope: 'MACHINE', targetKey: machine.machineId }],
    } })
  })
  account.revokeWhileProfileResponds()
  const hiddenRequested = page.waitForRequest('**/api/v1/hidden')
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await hiddenRequested
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeVisible()
  releaseHidden()
  await expect(globalCard).toBeHidden()
  await expect(personalCard).toBeVisible()
})

test('能耗流向换号后立即按新账号的个人隐藏规则汇总', async ({ page }) => {
  await mockMonitor(page)
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await page.getByRole('button', { name: '能耗流向', exact: true }).click()
  await page.getByRole('button', { name: '蒸汽', exact: true }).click()
  await expect(page.locator('.consumer')).toHaveCount(1)

  await page.route('**/api/v1/auth/me', route => route.fulfill({ json: {
    accountId: 'second', username: 'Beth', role: 'viewer', csrfToken: 'second-token', playerId: 'player2', qqBound: true,
  } }))
  await page.route('**/api/v1/hidden', route => route.fulfill({ json: {
    globalModels: [], personal: [{ id: 1, scope: 'MACHINE', targetKey: machine.machineId }],
  } }))
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(page.getByRole('button', { name: 'Beth', exact: true })).toBeVisible()
  await expect(page.locator('.energy header')).toContainText('0 种 · 0 台')
  await expect(page.locator('.consumer')).toHaveCount(0)
})

test('会话读取失败后保留原个人隐藏规则，直到同一账号重新确认', async ({ page }) => {
  await mockMonitor(page)
  await page.goto('/')
  const card = page.locator('.machine-card', { hasText: machine.name })
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await expect(card).toBeVisible()

  await page.route('**/api/v1/auth/me', route => route.fulfill({ status: 503, json: { message: '会话暂不可用' } }))
  await page.route('**/api/v1/hidden', route => route.fulfill({ json: {
    globalModels: [],
    personal: [{ id: 1, scope: 'MACHINE', targetKey: machine.machineId }],
  } }))
  const refresh = page.getByRole('button', { name: '刷新', exact: true })
  await refresh.click()
  await expect(page.getByText('会话暂不可用')).toBeVisible()
  await expect(card).toBeVisible()

  await page.unroute('**/api/v1/auth/me')
  await refresh.click()
  await expect(card).toBeHidden()
})

test('访客浏览机器的请求不等待会话接口返回', async ({ page }) => {
  await mockMonitor(page, false)
  let release!: () => void
  const wait = new Promise<void>(resolve => { release = resolve })
  await page.route('**/api/v1/auth/me', async route => {
    await wait
    await route.fulfill({ status: 401 })
  })
  try {
    await page.goto('/')
    await expect(page.getByRole('button', { name: /大型蒸汽研磨机.*运行中/ })).toBeVisible({ timeout: 3000 })
  } finally { release() }
})

test('保存机器标签失败后保留编辑内容，重试成功再关闭表单', async ({ page }) => {
  await mockMonitor(page)
  let savedLabels: { alias: string; groupId: string | null; notes: string } | null = null
  let failed = false
  await page.route('**/api/v1/machines/' + machine.machineId, route => route.fulfill({ json: { ...machine, ...savedLabels } }))
  await page.route('**/api/v1/machines/' + machine.machineId + '/labels', route => {
    expect(route.request().method()).toBe('PATCH')
    if (!failed) {
      failed = true
      return route.fulfill({ status: 503, json: { message: '标签暂不可保存' } })
    }
    savedLabels = route.request().postDataJSON()
    return route.fulfill({ json: savedLabels })
  })
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await page.locator('.machine-card').click()
  const detail = page.getByRole('region', { name: '机器详情' })
  await detail.getByRole('button', { name: '编辑', exact: true }).click()
  const alias = detail.getByLabel('别名')
  const notes = detail.getByLabel('备注')
  await alias.fill('维护台一号')
  await notes.fill('优先接入蒸汽管线')
  const save = detail.getByRole('button', { name: '保存', exact: true })
  await save.click()
  await expect(page.getByRole('alert')).toContainText('标签暂不可保存')
  await expect(alias).toHaveValue('维护台一号')
  await expect(notes).toHaveValue('优先接入蒸汽管线')
  await save.click()
  await expect(alias).toBeHidden()
  await expect(detail.getByRole('heading', { name: '维护台一号' })).toBeVisible()
  await expect(detail.getByText('优先接入蒸汽管线')).toBeVisible()
  expect(savedLabels).toEqual({ alias: '维护台一号', groupId: null, notes: '优先接入蒸汽管线',
    expectedLabels: {alias:null, groupId:null, notes:null} })
})

test('批量修改后重开同一台使用最新备注，单机编辑冲突时保留草稿并核对变更', async ({ page }) => {
  await mockMonitor(page)
  const current = { ...machine, alias: '主线', groupId: '1', notes: '原备注' }
  const patches: unknown[] = []
  await page.route('**/api/v1/groups', route => route.fulfill({json:[{id:1, name:'旧组'}, {id:2, name:'新组'}]}))
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({json:{items:[current]}}))
  await page.route('**/api/v1/machines/' + machine.machineId, route =>
    current.groupId === '2' && !patches.length
      ? route.fulfill({status:503, json:{message:'详情暂不可用'}})
      : route.fulfill({json:current}))
  await page.route('**/api/v1/machines/batch', route => {
    current.groupId = '2'
    current.notes += '\n' + route.request().postDataJSON().notes
    return route.fulfill({json:{changed:1}})
  })
  await page.route('**/api/v1/machines/' + machine.machineId + '/labels', route => {
    const patch = route.request().postDataJSON()
    patches.push(patch)
    if (patches.length === 1) {
      current.notes += '\n并发追加'
      return route.fulfill({status:409, json:{message:'标签已变更'}})
    }
    current.alias = patch.alias
    return route.fulfill({json:current})
  })
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  const detail = page.getByRole('region', {name:'机器详情'})
  const card = page.locator('.machine-card')
  await card.click()
  await expect(detail.locator('.notes-box')).toHaveText('原备注')
  await card.click({modifiers:['Control']})
  await page.locator('.batch-edit').click()
  await page.getByLabel('目标分组').selectOption('2')
  await page.getByLabel('追加备注').fill('批量追加')
  await page.locator('.batch-apply').click()
  await expect(page.locator('.batch-bar')).toHaveCount(0)
  await card.click()
  await detail.getByRole('button', {name:'编辑', exact:true}).click()
  await expect(detail.getByLabel('备注')).toHaveValue('原备注\n批量追加')
  await detail.getByLabel('别名').fill('主线二号')
  const save = detail.getByRole('button', {name:'保存', exact:true})
  await save.click()
  await expect(detail.getByRole('alert')).toContainText('并发追加')
  await expect(save).toBeDisabled()
  await detail.getByRole('button', {name:/已核对/}).click()
  await expect(detail.getByLabel('别名')).toHaveValue('主线二号')
  await expect(detail.getByLabel('备注')).toHaveValue(current.notes)
  await save.click()
  await expect(detail.getByLabel('别名')).toBeHidden()
  expect(patches).toEqual(['原备注\n批量追加', current.notes].map(notes => ({
    alias:'主线二号', groupId:'2', notes, expectedLabels:{alias:'主线', groupId:'2', notes},
  })))
})

test('型号筛选列出在用的全部电压，整组选取排除已移除的机器', async ({ page }) => {
  await mockMonitor(page)
  const rows = [4,4,5,4,3,3].map((voltageTier,i) => ({
    ...machine, machineId:machine.machineId + i, name:'电力高炉', energyKind:'EU', metaId:101, voltageTier,
    availability:i < 3 ? 'LOADED' : 'REMOVED',
  }))
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({json:{items:rows}}))
  await page.goto('/')
  await expect(page.getByRole('button', {name:'Alisa', exact:true})).toBeVisible()
  await page.getByRole('combobox', {name:'机器类型'}).click()
  const search = page.getByRole('searchbox', {name:'搜索机器类型'})
  const option = page.getByRole('option', {name:/电力高炉/})
  for (const tier of ['EV','IV']) {
    await search.fill(tier)
    await expect(option).toContainText('IV / EV')
    await expect(option).not.toContainText('HV')
  }
  await option.click()
  await page.getByRole('button', {name:/显示所有机器/}).click()
  await page.getByRole('button', {name:'多选', exact:true}).click()
  const group = page.getByRole('button', {name:'整组选取 · 2'})
  await expect(page.getByRole('button', {name:'整组选取 · 0'})).toBeDisabled()
  await group.click()
  await expect(page.locator('.batch-bar')).toContainText('已选 2 台')
  await expect(group).toHaveAttribute('aria-pressed', 'true')
  await group.click()
  await expect(page.locator('.batch-bar')).toContainText('已选 0 台')
})

test('找回密码、注册和一次性游戏绑定在网页内完成', async ({ page }) => {
  const account = await mockMonitor(page, false)
  await page.goto('/')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: '忘记密码' }).click()
  await dialog.getByLabel('用户名').fill('Alisa')
  await dialog.getByLabel('重置码').fill('RESETCODE')
  await dialog.getByLabel('新密码').fill('test-password')
  await dialog.getByRole('button', { name: '重置密码' }).click()
  await expect(dialog.getByRole('status')).toHaveText('密码已重置，请用新密码登录。')
  await dialog.getByRole('button', { name: '注册' }).click()
  await dialog.getByLabel('密码', { exact: true }).fill('test-password')
  await dialog.getByRole('button', { name: '注册' }).click()
  await expect(dialog).toBeHidden()

  await page.getByRole('button', { name: 'Alisa', exact: true }).click()
  await expect(page.getByText('绑定游戏 ID 后可关联 QQ。')).toBeVisible()
  await expect(page.getByRole('heading', { name: '运行设置' })).toBeHidden()
  await expect(page.getByRole('heading', { name: '全服 QQ 告警' })).toBeHidden()
  await page.getByRole('button', { name: '绑定游戏 ID' }).click()
  await expect(page.getByText('/gtmon account bind BINDCODE')).toBeVisible()
  account.confirmGameAccount()
  await expect(page.getByText('游戏 ID：AlisaMC')).toBeVisible()
  await expect(page.getByRole('button', { name: '获取绑定码' })).toBeEnabled()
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
  await page.getByRole('combobox', { name: '故障分组' }).click()
  await page.getByRole('option', { name: '蒸汽车间' }).click()
  await expect(page.getByRole('button', { name: /车间机器/ })).toBeVisible()
  await expect(page.getByText('筛选仅匹配已载入记录。')).toBeHidden()
})

test('从机器打开故障详情时清除旧分组并保留所选故障', async ({ page }) => {
  await mockMonitor(page, false)
  const current = { ...fault, startedAt: Date.now() - 60_000, gtReason: 'test-machine-fault' }
  await page.route('**/api/v1/groups', route => route.fulfill({ json: [{ id: 9, name: '蒸汽车间' }] }))
  await page.route('**/api/v1/faults?*', route => route.fulfill({
    json: { items: new URL(route.request().url()).searchParams.has('groupId') ? [] : [current] },
  }))
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: current }))
  await page.goto('/')
  const navigation = page.getByRole('navigation')
  await navigation.getByRole('button', { name: /当前故障/ }).click()
  const group = page.getByRole('combobox', { name: '故障分组' })
  await group.click()
  await page.getByRole('option', { name: '蒸汽车间' }).click()
  await expect(group).toHaveText('蒸汽车间')

  await navigation.getByRole('button', { name: '机器', exact: true }).click()
  await page.locator('.machine-card').click()
  await page.getByRole('region', { name: '机器详情' }).getByRole('button', { name: '详情', exact: true }).click()
  await expect(group).toHaveText('所有分组')
  await expect(page.getByRole('region', { name: '故障详情' }).getByText(current.gtReason)).toBeVisible()
  await expect(page.getByRole('region', { name: '故障列表' }).locator('.fault-row')).toHaveAttribute('aria-pressed', 'true')
})

test('故障列表自动刷新时保留正在读取的追加页', async ({ page }) => {
  await mockMonitor(page, false)
  let requestedPages = 0
  let releasePage!: () => void
  const pendingPage = new Promise<void>(resolve => { releasePage = resolve })
  await page.route('**/api/v1/faults?*', async route => {
    if (new URL(route.request().url()).searchParams.has('cursor')) {
      requestedPages++
      await pendingPage
      return route.fulfill({ json: { items: [{ ...fault, id: 1, kind: 'MAINTENANCE_FAILURE' }] } })
    }
    return route.fulfill({ json: { items: [fault], nextCursor: 'next' } })
  })
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  await page.getByRole('button', { name: '加载更多', exact: true }).click()
  await expect.poll(() => requestedPages).toBe(1)
  await page.waitForResponse('**/api/v1/overview')
  await expect(page.getByRole('button', { name: '正在加载更多…' })).toBeDisabled()
  releasePage()
  await expect(page.getByRole('region', { name: '故障列表' }).getByText('维护故障')).toBeVisible()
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
  await mockMonitor(page, true, 'admin')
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
  await mockMonitor(page, true, 'admin')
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

test('当前故障与历史不混用选中详情，机器记录仍能跳转到对应故障', async ({ page }) => {
  await mockMonitor(page, false)
  const previous = { ...fault, id: 3, kind: 'MAINTENANCE_FAILURE', gtReason: 'past-fault-detail',
    startedAt: Date.now() - 60_000, endedAt: Date.now() - 30_000, endChange: 'RECOVERED' }
  await page.route('**/api/v1/faults?*', route => route.fulfill({ json: {
    items: new URL(route.request().url()).searchParams.get('state') === 'current' ? [fault] : [previous],
  } }))
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: fault }))
  await page.route('**/api/v1/faults/3', route => route.fulfill({ json: previous }))
  await page.goto('/')
  const nav = page.getByRole('navigation')
  const list = page.getByRole('region', { name: '故障列表' })
  const detail = page.getByRole('region', { name: '故障详情' })
  const currentTab = nav.getByRole('button', { name: /当前故障/ })
  const historyTab = nav.getByRole('button', { name: '历史与统计' })
  await currentTab.click()
  await list.getByRole('button', { name: /蒸汽不足/ }).click()
  await expect(detail.getByText('power_loss')).toBeVisible()
  await historyTab.click()
  await expect(detail.getByText('power_loss')).toBeHidden()
  await list.getByRole('button', { name: /维护故障/ }).click()
  await expect(detail.getByText(previous.gtReason)).toBeVisible()
  await currentTab.click()
  await expect(detail.getByText(previous.gtReason)).toBeHidden()

  await nav.getByRole('button', { name: '机器', exact: true }).click()
  await page.locator('.machine-card').click()
  await page.getByRole('region', { name: '机器详情' }).getByRole('button', { name: '详情', exact: true }).click()
  await expect(historyTab).toHaveAttribute('aria-current', 'page')
  await expect(list.getByRole('button', { name: /维护故障/ })).toHaveAttribute('aria-pressed', 'true')
  await expect(detail.getByText(previous.gtReason)).toBeVisible()
})

test('机器列表读取失败时仍能从故障和排行打开可用快照', async ({ page }) => {
  await mockMonitor(page, false)
  const time = Date.now() - 10_000
  const archivedId = '381ffcd6-df93-4dba-a065-2c15975ebfb9'
  const current = { ...fault, machineName: machine.name, machinePresent: true, startedAt: time, endedAt: time + 3000,
    availability: 'LOADED' }
  const archived = { ...current, id: 4, machineId: archivedId, machineName: '归档离心机', machinePresent: false,
    availability: 'UNKNOWN', endChange: 'REMOVED' }
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({
    status: 503, json: { message: '机器列表暂不可用' },
  }))
  await page.route('**/api/v1/faults?*', route => route.fulfill({ json: { items: [current, archived] } }))
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: current }))
  await page.route('**/api/v1/faults/4', route => route.fulfill({ json: archived }))
  await page.route('**/api/v1/statistics?*', route => route.fulfill({ json: {
    from: time - 24 * 3_600_000, to: time, days: [], machineRanks: [
      { machineId: machine.machineId, name: machine.name, machinePresent: true, faultCount: 1 },
      { machineId: archivedId, name: archived.machineName, machinePresent: false, faultCount: 1 },
    ],
  } }))
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '历史与统计' }).click()
  const ranking = page.locator('.rank-list')
  await expect(ranking.getByRole('button', { name: new RegExp(machine.name) })).toBeEnabled()
  await expect(ranking.getByRole('button', { name: /归档离心机/ })).toBeDisabled()
  const list = page.getByRole('region', { name: '故障列表' })
  const detail = page.getByRole('region', { name: '故障详情' })
  await list.getByRole('button', { name: /归档离心机/ }).click()
  await expect(detail.getByText('暂无可查看的机器快照')).toBeVisible()
  await list.getByRole('button', { name: new RegExp(machine.name) }).click()
  await detail.getByRole('button', { name: '查看机器' }).click()
  await expect(page.getByRole('region', { name: '机器详情' }).getByRole('heading', { name: machine.name })).toBeVisible()
})

test('故障跳转的迟到结果不会清空另一台机器的新筛选', async ({ page }) => {
  await mockMonitor(page, false)
  const other = { ...machine, machineId: 'd7bcc7d4-35c4-4aae-bfd8-799f8a6e239f', name: '车间备用高炉' }
  const current = { ...fault, machineName: machine.name, machinePresent: true }
  let holdList = false
  let released = false
  let releaseList!: () => void
  const pendingList = new Promise<void>(resolve => { releaseList = resolve })
  await page.route(url => url.pathname === '/api/v1/machines', async route => {
    if (holdList) {
      holdList = false
      await pendingList
    }
    return route.fulfill({ json: { items: [machine, other], total: 2 } })
  })
  await page.route('**/api/v1/machines/' + other.machineId, route =>
    route.fulfill({ json: { ...other, x: released ? 200 : other.x } }))
  await page.route('**/api/v1/machines/' + other.machineId + '/history*', route => route.fulfill({ json: { buckets: [] } }))
  await page.route('**/api/v1/faults?*', route => route.fulfill({ json: { items: [current] } }))
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: current }))

  await page.goto('/')
  await expect(page.locator('.machine-card')).toHaveCount(2)
  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  await page.getByRole('region', { name: '故障列表' }).getByRole('button', { name: /蒸汽不足/ }).click()
  const inspect = page.getByRole('button', { name: '查看机器', exact: true })
  await expect(inspect).toBeVisible()
  const listRequested = page.waitForRequest(request => new URL(request.url()).pathname === '/api/v1/machines')
  holdList = true
  await inspect.click()
  await listRequested

  const search = page.getByRole('searchbox', { name: '搜索机器' })
  await search.fill(other.name)
  await page.locator('.machine-card').getByText(other.name, { exact: true }).click()
  const detail = page.getByRole('region', { name: '机器详情' })
  await expect(detail.getByRole('heading', { name: other.name })).toBeVisible()
  released = true
  releaseList()

  await expect(detail.getByText(`200, ${other.y}, ${other.z}`, { exact: true })).toBeVisible()
  await expect(search).toHaveValue(other.name)
  await expect(page.locator('.machine-card')).toHaveCount(1)
})

for (const action of ['折叠', '筛选', '换仓'] as const) {
  test(`排行跳转等待刷新期间保留当前机台的${action}结果`, async ({ page }) => {
    await mockMonitor(page, false)
    const target = { ...machine, energyKind: 'EU', voltageTier: 3, metaId: 421, name: '目标离心机' }
    const neighbor = { ...target, machineId: 'a0000000-0000-4000-8000-000000000002', alias: '备用机', voltageTier: 2 }
    let holdList = false
    let releaseList!: () => void
    const pendingList = new Promise<void>(resolve => { releaseList = resolve })
    await page.route(url => url.pathname === '/api/v1/machines', async route => {
      if (holdList) {
        await pendingList
        if (action === '换仓') target.voltageTier = 2
        target.x = 200
      }
      return route.fulfill({ json: { items: [target, neighbor] } })
    })
    await page.route('**/api/v1/machines/' + target.machineId, route => route.fulfill({ json: target }))
    await page.goto('/')
    const grouping = page.getByRole('button', { name: '按电压和型号分组' })
    if (await grouping.getAttribute('aria-pressed') !== 'true') await grouping.click()
    const voltages = page.locator('.voltage-group-header')
    const mv = voltages.filter({ hasText: 'MV' })
    const hv = voltages.filter({ hasText: 'HV' })
    await mv.click()
    await page.getByRole('navigation').getByRole('button', { name: '历史与统计' }).click()
    const rank = page.locator('.rank-list').getByRole('button').first()
    await expect(rank).toBeVisible()
    const listRequested = page.waitForRequest(request => new URL(request.url()).pathname === '/api/v1/machines')
    holdList = true
    await rank.click()
    await listRequested
    const search = page.getByRole('searchbox', { name: '搜索机器' })
    if (action === '折叠') await hv.click()
    if (action === '筛选') await search.fill('备用机')
    releaseList()

    await expect(page.getByRole('region', { name: '机器详情' }).getByText(`200, ${target.y}, ${target.z}`, { exact: true })).toBeVisible()
    if (action === '折叠') {
      await expect(hv).toHaveAttribute('aria-expanded', 'false')
    } else if (action === '筛选') {
      await expect(search).toHaveValue('备用机')
      await expect(hv).toBeHidden()
    } else {
      await expect(hv).toBeHidden()
      await expect(mv).toHaveAttribute('aria-expanded', 'true')
      await expect(page.locator('.model-group-header')).toHaveAttribute('aria-expanded', 'true')
      await expect(page.locator(`[data-machine-id="${target.machineId}"] .machine-card`)).toHaveAttribute('aria-pressed', 'true')
    }
  })
}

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

test('普通用户可确认故障、维护分组和全服静音，日志保留共享与个人入口', async ({ page }) => {
  await mockMonitor(page)
  let acknowledgedAt: number | undefined
  let groupName = ''
  let silence: { id: number; kind: string; untilAt: number } | undefined
  await page.route('**/api/v1/faults/2', route => route.fulfill({ json: { ...fault, acknowledgedAt } }))
  await page.route('**/api/v1/faults/2/ack', route => {
    expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
    expect(route.request().method()).toBe('POST')
    acknowledgedAt = Date.now()
    return route.fulfill({ json: { changed: true } })
  })
  await page.route('**/api/v1/groups', route => {
    if (route.request().method() === 'POST') {
      expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
      groupName = route.request().postDataJSON().name
      return route.fulfill({ json: { id: 8, name: groupName }, status: 201 })
    }
    return route.fulfill({ json: groupName ? [{ id: 8, name: groupName }] : [] })
  })
  await page.route('**/api/v1/silences', route => {
    if (route.request().method() === 'POST') {
      expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
      const request = route.request().postDataJSON()
      expect(request.machineId).toBeNull()
      expect(request.kind).toBe('STEAM_SUPPLY_LOSS')
      silence = { id: 17, kind: request.kind, untilAt: request.until }
      return route.fulfill({ json: silence, status: 201 })
    }
    return route.fulfill({ json: silence ? [silence] : [] })
  })
  await page.route('**/api/v1/silences/17', route => {
    expect(route.request().method()).toBe('DELETE')
    expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
    silence = undefined
    return route.fulfill({ status: 204 })
  })
  await page.route('**/api/v1/audit?*', route => {
    const scope = new URL(route.request().url()).searchParams.get('scope')
    return route.fulfill({ json: { items: [scope === 'shared'
      ? { id: 1, actorName: 'Alisa', occurredAt: 1796716688000, action: 'acknowledge_fault', target: '故障 #2', result: 'done', scope }
      : { id: 2, actorName: 'Alisa', occurredAt: 1796716688000, action: 'login', target: '', result: 'done', scope },
    ] } })
  })

  await page.goto('/')
  const navigation = page.getByRole('navigation')
  await navigation.getByRole('button', { name: /当前故障/ }).click()
  await page.getByRole('button', { name: /蒸汽不足/ }).click()
  await page.getByRole('button', { name: '确认故障' }).click()
  await expect(page.getByRole('button', { name: '确认故障' })).toBeHidden()
  await expect(page.getByRole('heading', { name: 'QQ 投递记录' })).toBeHidden()

  await navigation.getByRole('button', { name: '设置' }).click()
  await page.getByLabel('分组名称').fill('蒸汽车间')
  await page.getByRole('button', { name: '创建分组' }).click()
  await expect(page.getByText('蒸汽车间')).toBeVisible()

  await navigation.getByRole('button', { name: '通知与静音' }).click()
  await page.getByRole('button', { name: /^静音规则/ }).click()
  await page.getByRole('combobox', { name: '静音故障类型' }).click()
  await page.getByRole('option', { name: '蒸汽不足' }).click()
  page.once('dialog', dialog => dialog.dismiss())
  await page.getByRole('button', { name: '添加静音' }).click()
  expect(silence).toBeUndefined()
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '添加静音' }).click()
  await expect(page.getByText('全服 · 蒸汽不足')).toBeVisible()
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '取消静音' }).click()
  await expect(page.getByText('全服 · 蒸汽不足')).toBeHidden()

  await navigation.getByRole('button', { name: '操作日志' }).click()
  await expect(page.getByText('故障 #2')).toBeVisible()
  await expect(page.getByRole('button', { name: '管理操作' })).toBeHidden()
  await page.getByRole('button', { name: '我的操作' }).click()
  await expect(page.getByRole('listitem').getByText('登录', { exact: true })).toBeVisible()
})

test('管理员日志可筛选个人操作，撤销角色后清除所见管理日志', async ({ page }) => {
  await mockMonitor(page, true, 'admin')
  let admin = true
  await page.route('**/api/v1/auth/me', route => route.fulfill({
    json: {
      accountId: 'a', username: 'Alisa', role: admin ? 'admin' : 'viewer', csrfToken: 'fixture-token',
      playerId: machine.machineId, playerName: 'AlisaMC', qqBound: true,
    },
  }))
  await page.route('**/api/v1/audit?*', route => route.fulfill({ json: { items: [] } }))
  await page.route('**/api/v1/admin/audit?*', route => {
    const scope = new URL(route.request().url()).searchParams.get('scope')
    return route.fulfill({ json: { items: [{
      id: 1, actorName: 'Beth', occurredAt: 1796716688000, action: scope === 'personal' ? 'change_password' : 'revoke_session',
      target: scope === 'personal' ? 'Beth的个人记录' : '账号权限', result: 'done', scope,
    }] } })
  })
  await page.goto('/')
  await page.getByRole('button', { name: '操作日志' }).click()
  await page.getByRole('button', { name: '管理操作' }).click()
  await expect(page.getByText('账号权限')).toBeVisible()
  await page.getByLabel('管理视图范围').selectOption('personal')
  await page.getByRole('button', { name: '查询' }).click()
  await expect(page.getByText('Beth的个人记录')).toBeVisible()
  admin = false
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(page.getByRole('button', { name: '管理操作' })).toBeHidden()
  await expect(page.getByText('Beth的个人记录')).toBeHidden()
  await expect(page.getByRole('heading', { name: '操作日志' })).toBeVisible()
})

test('尚未绑定 QQ 的管理员直接打开管理日志，绑定后恢复共享日志入口', async ({ page }) => {
  await mockMonitor(page, true, 'admin')
  let qqBound = false
  await page.route('**/api/v1/auth/me', route => route.fulfill({ json: {
    accountId: 'a', username: 'Alisa', role: 'admin', csrfToken: 'fixture-token', playerId: machine.machineId, qqBound,
  } }))
  await page.route('**/api/v1/audit?*', route => qqBound
    ? route.fulfill({ json: { items: [] } })
    : route.fulfill({ status: 403, json: { code: 'account_binding_required', message: '请先绑定 QQ' } }))
  await page.route('**/api/v1/admin/audit?*', route => route.fulfill({ json: { items: [{
    id: 1, actorName: 'Alisa', occurredAt: Date.now(), action: 'grant_admin', target: '权限审核', result: 'done', scope: 'admin',
  }] } }))
  await page.goto('/')
  await page.getByRole('button', { name: '操作日志' }).click()
  await expect(page.getByRole('button', { name: '管理操作', exact: true })).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByText('权限审核')).toBeVisible()
  const shared = page.getByRole('button', { name: '共享操作', exact: true })
  await expect(shared).toBeHidden()
  await expect(page.getByRole('button', { name: '我的操作', exact: true })).toBeHidden()

  qqBound = true
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await shared.click()
  await expect(page.getByText('此处没有符合条件的操作。')).toBeVisible()
})

test('保存全服告警设置时保留其他参数和请求期间输入的新草稿', async ({ page }) => {
  await mockMonitor(page, true, 'admin')
  let qq = { enabled: true, cooldownSeconds: 600, aggregateWindowSeconds: 10, sendRecovery: true, allowedFaultKinds: ['STEAM_SUPPLY_LOSS'] }
  let releaseSave!: () => void
  const pendingSave = new Promise<void>(resolve => { releaseSave = resolve })
  await page.route('**/api/v1/admin/config', async route => {
    if (route.request().method() === 'PATCH') {
      expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
      expect(route.request().postDataJSON()).toEqual({
        qq: { cooldownSeconds: 420, aggregateWindowSeconds: 10, sendRecovery: true, allowedFaultKinds: ['STEAM_SUPPLY_LOSS', 'ELECTRIC_POWER_LOSS'] },
      })
      await pendingSave
      qq = { ...qq, ...route.request().postDataJSON().qq }
    }
    return route.fulfill({ json: { web: { port: 18080, enabled: true }, qq } })
  })
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '设置' }).click()
  const cooldown = page.getByLabel('同机器同故障的冷却时间（秒）')
  await cooldown.fill('420')
  await page.getByRole('checkbox', { name: '电力不足' }).check()
  const saving = page.waitForRequest(req => req.method() === 'PATCH' && req.url().endsWith('/api/v1/admin/config'))
  await page.getByRole('button', { name: '保存告警设置' }).click()
  await saving
  await cooldown.fill('600')
  await page.getByRole('checkbox', { name: '电力不足' }).uncheck()
  await expect(page.getByText('有未保存更改')).toBeHidden()
  releaseSave()
  await expect(page.getByText('操作已提交')).toBeVisible()
  await expect(page.getByText('有未保存更改')).toBeVisible()
  await expect(cooldown).toHaveValue('600')
  await expect(page.getByRole('checkbox', { name: '电力不足' })).not.toBeChecked()
  expect(qq.cooldownSeconds).toBe(420)
  expect(qq.enabled).toBe(true)
})

test('设置页常规会话轮询不重复加载设置，手动刷新读取一次最新设置', async ({ page }) => {
  await mockMonitor(page, true, 'admin')
  let configReads = 0
  let currentPort = 18080
  await page.route('**/api/v1/admin/config', route => {
    configReads++
    return route.fulfill({ json: { web: { enabled: true, port: currentPort } } })
  })
  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '设置' }).click()
  const port = page.getByLabel('网页端口')
  await expect(port).toHaveValue('18080')
  currentPort = 18081
  await page.waitForResponse('**/api/v1/auth/me')
  await page.waitForResponse('**/api/v1/auth/me')
  expect(configReads).toBe(1)
  await expect(port).toHaveValue('18080')
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(port).toHaveValue('18081')
  expect(configReads).toBe(2)
})

test('设置读取失败时显示实际状态，保留已读数据并在刷新后恢复', async ({ page }) => {
  await mockMonitor(page, true, 'admin')
  let mode: 'unavailable' | 'healthy' | 'empty' | 'unauthorized' = 'unavailable'
  const reply = (route: Route, healthy: unknown, empty: unknown) => mode === 'unavailable'
    ? route.fulfill({ status: 503, json: { message: '服务暂不可用' } })
    : mode === 'unauthorized'
      ? route.fulfill({ status: 401, json: { message: '会话已失效' } })
      : route.fulfill({ json: mode === 'healthy' ? healthy : empty })
  await page.route('**/api/v1/me/qq', route => reply(route,
    { botEnabled: true, bound: true, enabled: true, available: true, maskedOpenId: 'QQ-示例甲' },
    { botEnabled: true, bound: false }))
  await page.route('**/api/v1/admin/qq/groups', route => reply(route,
    [{ id: 'g1', alias: '原有告警群', enabled: true, available: true }], []))
  await page.route('**/api/v1/admin/sessions', route => reply(route,
    [{ id: 'session1', username: '另一台设备', createdAt: Date.now(), expiresAt: Date.now() + 10_000 }], []))
  await page.route('**/api/v1/admin/qq/bindings', route => reply(route,
    [{ playerId: machine.machineId, maskedOpenId: 'QQ-示例乙' }], []))
  await page.route('**/api/v1/admin/config', route => route.fulfill({ json: { web: { enabled: true, port: 18080 } } }))
  await page.route('**/api/v1/admin/health', route => route.fulfill({ json: { status: 'ok', storageReady: true } }))

  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '设置' }).click()
  const groupError = page.getByText(/^告警群组读取失败/)
  const sessionError = page.getByText(/^会话列表读取失败/)
  const personalError = page.getByText(/^QQ 绑定状态读取失败/)
  const bindingsError = page.getByText(/^玩家 QQ 绑定列表读取失败/)
  for (const error of [groupError, sessionError, personalError, bindingsError]) await expect(error).toBeVisible()
  await expect(page.getByText('当前未绑定', { exact: true })).toBeHidden()
  await expect(page.getByText('尚未登记 QQ 告警群。')).toBeHidden()
  await expect(page.getByText('没有可显示的会话。')).toBeHidden()

  const refresh = page.getByRole('button', { name: '刷新', exact: true })
  mode = 'healthy'
  await refresh.click()
  const lastSnapshots = ['QQ-示例甲', '原有告警群', '另一台设备', 'QQ-示例乙']
  for (const value of lastSnapshots) await expect(page.getByText(value)).toBeVisible()

  mode = 'unavailable'
  await refresh.click()
  for (const error of [groupError, sessionError, personalError, bindingsError]) await expect(error).toContainText('显示上次读取结果')
  for (const value of lastSnapshots) await expect(page.getByText(value)).toBeVisible()

  mode = 'empty'
  await refresh.click()
  for (const error of [groupError, sessionError, personalError, bindingsError]) await expect(error).toBeHidden()
  await expect(page.getByText('当前未绑定', { exact: true })).toBeVisible()
  await expect(page.getByText('尚未登记 QQ 告警群。')).toBeVisible()
  await expect(page.getByText('没有可显示的会话。')).toBeVisible()

  mode = 'unauthorized'
  await refresh.click()
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeHidden()
  await expect(page.getByRole('heading', { name: '有效会话' })).toBeHidden()
})

test('大尺寸机器图标自动裁去透明边距，并支持按型号聚合折叠同类机器', async ({ page }) => {
  await mockMonitor(page, false)
  // 构造 64×64 带大片透明边距的 PNG（仅中心 24×24 为实色），模拟旧资源包图标
  const paddedPng = await page.evaluate(async () => {
    const canvas = document.createElement('canvas')
    canvas.width = 64
    canvas.height = 64
    const ctx = canvas.getContext('2d')!
    ctx.fillStyle = '#e5a93c'
    ctx.fillRect(20, 20, 24, 24)
    const blob = await new Promise<Blob>(resolve => canvas.toBlob(b => resolve(b!), 'image/png'))
    return [...new Uint8Array(await blob.arrayBuffer())]
  })
  const fleet = Array.from({ length: 4 }, (_, i) => ({
    ...machine,
    machineId: `11111111-1111-4111-8111-00000000000${i}`,
    metaId: 1140,
    x: -920 + i,
    name: '基础半流质发电机',
    display: { name: '基础半流质发电机', icons: { vanilla: '/api/v1/resources/padded-gen' } },
    activity: i === 3 ? 'BLOCKED' : 'RUNNING',
    faultKind: i === 2 ? 'MAINTENANCE_FAILURE' : undefined,
  }))
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: fleet } }))
  await page.route('**/api/v1/resources/padded-gen', route => route.fulfill({
    contentType: 'image/png',
    body: Buffer.from(paddedPng),
  }))

  await page.goto('/')
  const grouping = page.getByRole('button', { name: '按电压和型号分组' })
  await expect(grouping).toHaveAttribute('aria-pressed', 'true')
  const groupHeader = page.getByRole('button', { name: /基础半流质发电机.*4 台/ })
  await expect(groupHeader).toBeVisible()
  await expect(groupHeader).toContainText('3 运行')
  await expect(groupHeader).toContainText('1 故障')
  await expect(groupHeader).toContainText('1 阻塞')
  await expect(page.getByRole('button', { name: /基础半流质发电机.*运行中/ })).toHaveCount(0)
  await groupHeader.click()
  await expect(page.getByRole('button', { name: /基础半流质发电机.*运行中/ })).toHaveCount(3)
  const firstCard = page.getByRole('button', { name: /基础半流质发电机.*运行中/ }).first()
  const box = await firstCard.locator('.asset-icon').boundingBox()
  expect(box?.width).toBeGreaterThanOrEqual(52)
  await expect.poll(async () => firstCard.locator('img').evaluate(el => getComputedStyle(el).transform)).not.toBe('none')
  await grouping.click()
  await page.reload()
  await expect(grouping).toHaveAttribute('aria-pressed', 'false')
  await expect(firstCard).toBeVisible()
})

test('同电压再按型号分组，搜索、排行跳转和重新采样准确定位到对应机台', async ({ page }) => {
  await mockMonitor(page)
  const hv = { ...machine, name: '离心机', alias: '高压一号', energyKind: 'EU', metaId: 421, voltageTier: 3 }
  const hv2 = { ...hv, machineId: 'a0000000-0000-4000-8000-000000000002', alias: '高压二号' }
  const mv = { ...hv, machineId: 'a0000000-0000-4000-8000-000000000003', alias: '中压一号', voltageTier: 2 }
  const mv2 = { ...mv, machineId: 'a0000000-0000-4000-8000-000000000004', alias: '中压二号' }
  const lathe = { ...machine, machineId: 'a0000000-0000-4000-8000-000000000005', name: '车床', energyKind: 'EU', metaId: 422, voltageTier: 3 }
  const steam = { ...machine, machineId: 'a0000000-0000-4000-8000-000000000006' }
  const legacy = { ...machine, machineId: 'a0000000-0000-4000-8000-000000000007', name: '旧设备', energyKind: 'EU' }
  const fleet = [legacy, hv, steam, lathe, mv, hv2, mv2]
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: fleet } }))
  await page.route('**/api/v1/machines/' + hv.machineId, route => route.fulfill({ json: hv }))

  await page.goto('/')
  const groupHeaders = page.locator('.voltage-group-header')
  await expect(groupHeaders).toHaveText([/HV.*3 台/, /MV.*2 台/, /蒸汽.*1 台/, /未知电压.*1 台/])
  const voltageGroup = (tier: string) => page.locator('.voltage-group').filter({
    has: page.locator('.voltage-group-header', { hasText: tier }),
  })
  const hvGroup = voltageGroup('HV')
  const mvGroup = voltageGroup('MV')
  const hvModel = hvGroup.getByRole('button', { name: /离心机.*2 台/ })
  const mvModel = mvGroup.getByRole('button', { name: /离心机.*2 台/ })
  const hvHeader = hvGroup.locator('.voltage-group-header')
  await expect(hvGroup.locator('.card-name')).toHaveText(['车床'])
  await expect(voltageGroup('蒸汽').locator('.card-name')).toHaveText([steam.name])
  await expect(voltageGroup('未知电压').locator('.card-name')).toHaveText([legacy.name])
  await mvModel.click()
  await expect(mvGroup.locator('.machine-card')).toHaveCount(2)
  await expect(hvModel).toHaveAttribute('aria-expanded', 'false')

  await hvHeader.click()
  await expect(hvHeader).toHaveAttribute('aria-expanded', 'false')
  const search = page.getByRole('searchbox', { name: '搜索机器' })
  await search.fill('离心机')
  await expect(groupHeaders).toHaveText([/HV.*2 台/, /MV.*2 台/])
  await expect(hvHeader).toBeDisabled()
  await expect(hvModel).toBeDisabled()
  await expect(hvModel).toHaveAttribute('aria-expanded', 'true')
  await expect(hvGroup.locator('.machine-card')).toHaveCount(2)
  await search.fill('')
  await expect(hvHeader).toBeEnabled()
  await expect(hvHeader).toHaveAttribute('aria-expanded', 'false')
  await expect(mvModel).toBeEnabled()
  await expect(mvModel).toHaveAttribute('aria-expanded', 'true')
  await hvHeader.click()
  await expect(hvModel).toHaveAttribute('aria-expanded', 'false')
  await hvHeader.click()

  await page.getByRole('navigation').getByRole('button', { name: '历史与统计' }).click()
  await page.locator('.rank-list').getByRole('button', { name: /高压一号/ }).click()
  await expect(hvHeader).toHaveAttribute('aria-expanded', 'true')
  await expect(hvModel).toHaveAttribute('aria-expanded', 'true')
  await expect(hvGroup.getByRole('button', { name: /高压一号.*运行中/ })).toHaveAttribute('aria-pressed', 'true')

  // 同一台机器换用 IV 能源仓后，刷新应移走原卡片并重算两个电压组。
  hv.voltageTier = 5
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await expect(groupHeaders).toHaveText([/IV.*1 台/, /HV.*2 台/, /MV.*2 台/, /蒸汽.*1 台/, /未知电压.*1 台/])
  await expect(hvGroup.locator('.machine-card')).toHaveCount(2)
  await expect(voltageGroup('IV').locator('.card-name .primary')).toHaveText(['高压一号'])
  await expect(voltageGroup('IV').locator('.card-name .original')).toHaveText(['离心机'])
})

test('列表仅显示维度不显示坐标，隐藏与已移除机器默认隐藏，点击显示所有可查看', async ({ page }) => {
  await mockMonitor(page)
  const visible = { ...machine, machineId: '11111111-1111-4111-8111-000000000001', metaId: 1001, name: '可见切割机', x: -111, y: 64, z: -222 }
  const hiddenModel = { ...machine, machineId: '11111111-1111-4111-8111-000000000002', metaId: 1002, name: '全局隐藏箱子', x: -333, y: 64, z: -444 }
  const removed = { ...machine, machineId: '11111111-1111-4111-8111-000000000003', metaId: 1003, name: '已拆高炉', availability: 'REMOVED', removedAt: Date.now() - 3600000 }
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: [visible, hiddenModel, removed] } }))
  await page.route('**/api/v1/hidden', route => route.fulfill({
    json: { globalModels: [{ modelKey: 'meta:1002', displayName: '全局隐藏箱子' }], personal: [] },
  }))

  await page.goto('/')
  const listRegion = page.getByRole('region', { name: '机器列表' })
  await expect(listRegion.getByRole('button', { name: /可见切割机.*运行中/ })).toBeVisible()
  await expect(listRegion.getByText('-111, 64, -222')).toBeHidden()
  await expect(listRegion.getByText('主世界')).toBeVisible()
  await expect(listRegion.getByRole('button', { name: /全局隐藏箱子.*运行中/ })).toBeHidden()
  await expect(listRegion.getByRole('button', { name: /已拆高炉.*已移除/ })).toBeHidden()

  await page.getByRole('button', { name: /显示所有机器/ }).click()
  await expect(listRegion.getByRole('button', { name: /全局隐藏箱子.*运行中/ })).toBeVisible()
  await expect(listRegion.getByRole('button', { name: /已拆高炉.*已移除/ })).toBeVisible()

  // 详情页依然完整保留精确坐标
  await listRegion.getByRole('button', { name: /可见切割机.*运行中/ }).click()
  await expect(page.getByRole('region', { name: '机器详情' }).getByText('-111, 64, -222')).toBeVisible()
})

test('普通用户可管理自定义通知规则，且从当前和历史故障跳转机器始终精确命中', async ({ page }) => {
  await mockMonitor(page, true, 'viewer')
  const machineA = { ...machine, machineId: 'aaaaaaaa-aaaa-4aaa-8aaa-000000000001', metaId: 201, name: '一号电弧炉', x: 10, y: 64, z: 10 }
  const machineB = { ...machine, machineId: 'bbbbbbbb-bbbb-4bbb-8bbb-000000000002', metaId: 202, name: '大型蒸汽研磨机', x: 99, y: 64, z: 99 }
  const faultB = { ...fault, id: 88, machineId: machineB.machineId, machineName: '大型蒸汽研磨机' }
  let rules: Array<Record<string, unknown>> = []

  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: [machineA, machineB] } }))
  await page.route('**/api/v1/machines/' + machineA.machineId, route => route.fulfill({ json: machineA }))
  await page.route('**/api/v1/machines/' + machineB.machineId, route => route.fulfill({ json: machineB }))
  await page.route('**/api/v1/machines/*/history*', route => route.fulfill({ json: { buckets: [] } }))
  await page.route('**/api/v1/faults?*', route => route.fulfill({ json: { items: [faultB] } }))
  await page.route('**/api/v1/faults/88', route => route.fulfill({ json: faultB }))
  await page.route('**/api/v1/alert-rules', route => {
    if (route.request().method() === 'POST') {
      const created = { id: 1, creatorName: 'Alisa', canMakePersonal: true, ...route.request().postDataJSON() }
      rules = [created]
      return route.fulfill({ json: created, status: 201 })
    }
    return route.fulfill({ json: rules })
  })
  await page.route('**/api/v1/alert-rules/1', route => {
    if (route.request().method() === 'DELETE') {
      rules = []
      return route.fulfill({ status: 204 })
    }
    const patch = route.request().postDataJSON()
    expect(patch).toEqual({ enabled: false })
    rules = [{ ...rules[0], ...patch }]
    return route.fulfill({ json: rules[0] })
  })

  await page.goto('/')
  // 先选中机器 A，再搜索过滤掉机器 B
  await page.getByRole('button', { name: /一号电弧炉.*运行中/ }).click()
  await page.getByRole('searchbox', { name: '搜索机器' }).fill('电弧炉')

  // 切换到「历史与统计」点击机器 B 的故障并点击「查看机器」
  await page.getByRole('navigation').getByRole('button', { name: '历史与统计' }).click()
  await page.getByRole('button', { name: /蒸汽不足.*大型蒸汽研磨机/ }).click()
  await page.getByRole('button', { name: '查看机器' }).click()
  const detail = page.getByRole('region', { name: '机器详情' })
  await expect(detail.getByRole('heading', { name: '大型蒸汽研磨机' })).toBeVisible()
  await expect(detail.getByText('99, 64, 99')).toBeVisible()

  // 普通用户可在「通知规则」创建、停用并删除规则
  await page.getByRole('navigation').getByRole('button', { name: '通知与静音' }).click()
  await page.getByRole('combobox', { name: '目标机器' }).click()
  await page.getByRole('option', { name: /大型蒸汽研磨机/ }).click()
  await page.keyboard.press('Escape')
  await page.getByRole('button', { name: '添加通知规则' }).click()
  await expect(page.getByText('大型蒸汽研磨机 停止运行')).toBeVisible()
  await expect(page.getByText('创建者：Alisa')).toBeVisible()
  expect(rules[0]).toMatchObject({
    notifyQq: true, notifyGame: true, recipientScope: 'SELF', qqMode: 'PRIVATE_ONLY', category: 'NOTICE', oneShot: false,
  })
  rules = [{ ...rules[0], graceSeconds: 45, notifyQq: false }]
  const enableRule = page.getByRole('checkbox', { name: /启用规则 大型蒸汽研磨机/ })
  await expect(enableRule).toBeChecked()
  await enableRule.click()
  await expect(enableRule).not.toBeChecked()
  expect(rules[0]).toMatchObject({ graceSeconds: 45, notifyQq: false, enabled: false })
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '删除', exact: true }).click()
  await expect(page.getByText('大型蒸汽研磨机 停止运行')).toBeHidden()
})

async function checkDelayedRuleSave(page: Page, switchMachine: boolean) {
  await mockMonitor(page)
  const other = { ...machine, machineId: '11743a9a-f7ba-417d-9905-f5140b182f14', name: '二号测试机器' }
  await page.route(url => url.pathname === '/api/v1/machines', route =>
    route.fulfill({ json: { items: [machine, other], total: 2 } }))
  await page.route('**/api/v1/machines/' + other.machineId, route => route.fulfill({ json: other }))
  await page.route('**/api/v1/machines/' + other.machineId + '/history*', route => route.fulfill({ json: { buckets: [] } }))
  let completeSave!: () => void
  const pendingSave = new Promise<void>(resolve => { completeSave = resolve })
  const rules: Record<string, unknown>[] = []
  await page.route('**/api/v1/alert-rules', async route => {
    if (route.request().method() !== 'POST') return route.fulfill({ json: rules })
    await pendingSave
    const rule = { id: 1, creatorName: 'Alisa', canMakePersonal: true, ...route.request().postDataJSON() }
    rules.push(rule)
    return route.fulfill({ status: 201, json: rule })
  })

  const name = page.getByLabel(/规则名称/)
  const submit = page.getByRole('button', { name: '添加通知规则' })
  async function openDraft(machineId: string) {
    await page.locator(`[data-machine-id="${machineId}"] .machine-card`).click()
    await page.getByRole('button', { name: '选择提醒触发条件' }).click()
    await page.getByRole('group', { name: '触发条件' }).getByRole('button', { name: '自定义', exact: true }).click()
  }

  await page.goto('/')
  await openDraft(machine.machineId)
  await name.fill('第一台的规则')
  const posted = page.waitForRequest(request => request.method() === 'POST' && request.url().endsWith('/alert-rules'))
  await submit.click()
  await posted
  if (switchMachine) {
    await page.getByRole('navigation').getByRole('button', { name: '机器', exact: true }).click()
    await openDraft(other.machineId)
  }
  await name.fill('尚未提交的草稿')
  completeSave()

  await expect(page.getByText('第一台的规则', { exact: true })).toBeVisible()
  await expect(submit).toBeEnabled()
  await expect(name).toHaveValue('尚未提交的草稿')
}

test('上一条规则的迟到保存结果保留新打开的规则草稿', async ({ page }) => {
  await checkDelayedRuleSave(page, true)
})

test('提交后继续编辑同一表单时，保存结果保留新增改动', async ({ page }) => {
  await checkDelayedRuleSave(page, false)
})

test('从机器移除规则切换编辑时，保留另一条规则的零秒防抖', async ({ page }) => {
  await mockMonitor(page)
  const base = {
    scope: 'MACHINE', targetKey: machine.machineId, enabled: true, category: 'FAULT',
    graceSeconds: 0, notifyQq: true, notifyGame: true, recipientScope: 'ALL', qqMode: 'INHERIT',
    oneShot: false, creatorName: 'Alisa', canMakePersonal: true,
  }
  const rules = [
    { ...base, id: 1, name: '移除即通知', ruleType: 'MACHINE_REMOVED' },
    { ...base, id: 2, name: '停机即通知', ruleType: 'STOPPED_RUNNING' },
  ]
  await page.route('**/api/v1/alert-rules', route => route.fulfill({ json: rules }))
  let savedGrace: number | undefined
  await page.route('**/api/v1/alert-rules/2', route => {
    const patch = route.request().postDataJSON()
    savedGrace = patch.graceSeconds
    return route.fulfill({ json: { ...rules[1], ...patch } })
  })

  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '通知与静音' }).click()
  const editRemoved = page.getByRole('listitem').filter({ hasText: '移除即通知' }).getByRole('button', { name: '编辑' })
  const editStopped = page.getByRole('listitem').filter({ hasText: '停机即通知' }).getByRole('button', { name: '编辑' })
  const grace = page.getByRole('spinbutton', { name: /防抖持续时间/ })
  await editRemoved.click()
  await expect(grace).toBeHidden()
  await editStopped.click()
  await expect(grace).toHaveValue('0')
  await page.getByRole('button', { name: '保存修改' }).click()
  await expect.poll(() => savedGrace).toBe(0)

  await editRemoved.click()
  await page.getByLabel('触发条件').selectOption('STOPPED_RUNNING')
  await expect(grace).toHaveValue('15')
})

test('通知规则和快捷提醒都要求绑定游戏账号及 QQ', async ({ page }) => {
  const account = await mockMonitor(page, false)
  await page.goto('/')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button', { name: '注册' }).click()
  await dialog.getByLabel('用户名').fill('Alisa')
  await dialog.getByLabel('密码', { exact: true }).fill('test-password')
  await dialog.getByRole('button', { name: '注册' }).click()
  await expect(dialog).toBeHidden()

  // 未绑定游戏和 QQ 时：顶部显示绑定提示，导航无「通知规则」，点收藏引导去设置
  await expect(page.getByText(/请先绑定.*Minecraft 游戏账号 和 QQ 账号/)).toBeVisible()
  await page.getByRole('navigation').getByRole('button', { name: '通知与静音' }).click()
  await expect(page.getByRole('button', { name: /^通知规则/ })).toBeHidden()
  await page.getByRole('navigation').getByRole('button', { name: '机器', exact: true }).click()
  await page.getByRole('button', { name: '收藏 大型蒸汽研磨机', exact: true }).click()
  await expect(page.getByRole('heading', { name: '设置', exact: true })).toBeVisible()

  // 只有游戏绑定时，规则页仍未解锁，铃铛引导完成绑定。
  await page.getByRole('button', { name: '绑定游戏 ID' }).click()
  account.confirmGameAccount()
  await expect(page.getByText('游戏 ID：AlisaMC')).toBeVisible()
  await expect(page.getByText(/请先绑定.*QQ 账号/)).toBeVisible()
  const rulesPage = page.getByRole('navigation').getByRole('button', { name: '通知与静音' })
  await rulesPage.click()
  await expect(page.getByRole('button', { name: /^通知规则/ })).toBeHidden()
  let quickRequests = 0
  await page.route('**/api/v1/alert-rules/quick', route => {
    quickRequests++
    return route.abort()
  })
  await page.getByRole('navigation').getByRole('button', { name: '机器', exact: true }).click()
  await page.locator('.machine-card').click()
  await page.getByRole('button', { name: '创建停止运行提醒' }).click()
  await expect(page.getByRole('heading', { name: '设置', exact: true })).toBeVisible()
  expect(quickRequests).toBe(0)

  // 完成 QQ 绑定后可以独立开启 QQ 通知。
  account.confirmQqAccount()
  await page.getByRole('button', { name: '刷新', exact: true }).click()
  await rulesPage.click()
  await expect(page.getByRole('checkbox', { name: 'QQ 通知', exact: true })).toBeEnabled()
  await page.getByRole('checkbox', { name: 'QQ 通知', exact: true }).uncheck()
  await expect(page.getByRole('checkbox', { name: '游戏内通知', exact: true })).toBeChecked()
})

test('通知规则按接收范围筛选 QQ 方式，提示可用键盘打开且能回显独立开关', async ({ page }) => {
  await mockMonitor(page)
  const rules: Record<string, unknown>[] = []
  await page.route('**/api/v1/alert-rules', route => {
    if (route.request().method() === 'POST') {
      const created = { id: 1, creatorName: 'Alisa', canMakePersonal: true, ...route.request().postDataJSON() }
      rules.push(created)
      return route.fulfill({ json: created, status: 201 })
    }
    return route.fulfill({ json: rules })
  })
  await page.goto('/')
  await page.locator('.machine-card').click()
  await page.getByRole('button', { name: '选择提醒触发条件' }).click()
  await page.getByRole('group', { name: '触发条件' }).getByRole('button', { name: '自定义', exact: true }).click()

  const recipients = page.getByLabel('接收范围', { exact: true })
  const qqMode = page.getByLabel('QQ 发送方式', { exact: true })
  const groupOnly = qqMode.getByRole('option', { name: '仅群聊' })
  await expect(groupOnly).toHaveCount(0)
  await recipients.selectOption('ALL')
  await expect(groupOnly).toHaveCount(1)
  await qqMode.selectOption('GROUP_ONLY')
  await recipients.selectOption('SELF')
  await expect(qqMode).toHaveValue('PRIVATE_ONLY')
  await qqMode.selectOption('PREFER_PRIVATE')
  await expect(page.getByText('私聊发不出去时，群成员可能看到这条提醒。')).toBeVisible()

  const category = page.getByRole('group', { name: '规则类别' })
  await category.getByRole('button', { name: '故障' }).click()
  const [recipientBox, qqBox, onceBox, enabledBox] = await Promise.all([
    recipients.boundingBox(), qqMode.boundingBox(),
    page.getByRole('checkbox', { name: '一次性', exact: true }).boundingBox(),
    page.getByRole('checkbox', { name: '立即启用此规则' }).boundingBox(),
  ])
  if (!recipientBox || !qqBox || !onceBox || !enabledBox) throw new Error('通知选项未显示')
  expect(Math.abs(recipientBox.y - qqBox.y)).toBeLessThan(1)
  expect(Math.abs(recipientBox.height - qqBox.height)).toBeLessThan(1)
  expect(Math.abs(onceBox.y - enabledBox.y)).toBeLessThan(1)
  expect(enabledBox.x - onceBox.x).toBeGreaterThan(150)
  expect(await category.evaluate(element => {
    const lastButton = element.lastElementChild
    return lastButton ? element.getBoundingClientRect().right - lastButton.getBoundingClientRect().right : Infinity
  })).toBeLessThan(8)

  const recipientsHelp = page.getByRole('button', { name: '了解接收范围' })
  await recipientsHelp.focus()
  await page.keyboard.press('Enter')
  await expect(page.getByRole('tooltip')).toContainText('规则创建者没上线也能收到 QQ 私聊。')
  await page.keyboard.press('Escape')
  await expect(page.getByRole('tooltip')).toHaveCount(0)

  await page.getByRole('checkbox', { name: '游戏内通知', exact: true }).uncheck()
  await page.getByRole('checkbox', { name: '一次性', exact: true }).check()
  await page.getByRole('button', { name: '添加通知规则' }).click()
  await expect(page.getByText('仅通知本人 · QQ 优先私聊')).toBeVisible()
  expect(rules[0]).toMatchObject({ recipientScope: 'SELF', qqMode: 'PREFER_PRIVATE', oneShot: true, notifyGame: false, notifyQq: true })
  await page.getByRole('button', { name: '编辑', exact: true }).click()
  await expect(page.getByRole('checkbox', { name: '游戏内通知', exact: true })).not.toBeChecked()
  await expect(page.getByRole('checkbox', { name: '一次性', exact: true })).toBeChecked()
  await expect(qqMode).toHaveValue('PREFER_PRIVATE')
  await page.getByRole('checkbox', { name: 'QQ 通知', exact: true }).uncheck()
  await expect(page.getByText('请选择至少一个通知渠道。')).toBeVisible()
  await expect(page.getByRole('button', { name: '保存修改' })).toBeDisabled()

  await page.getByRole('checkbox', { name: 'QQ 通知', exact: true }).check()
  await page.setViewportSize({ width: 320, height: 760 })
  const [narrowRecipientBox, narrowQqBox] = await Promise.all([recipients.boundingBox(), qqMode.boundingBox()])
  if (!narrowRecipientBox || !narrowQqBox) throw new Error('窄屏通知选项未显示')
  expect(narrowQqBox.y).toBeGreaterThan(narrowRecipientBox.y + narrowRecipientBox.height)
  expect(narrowQqBox.x + narrowQqBox.width).toBeLessThanOrEqual(320)
})

test('机器详情下拉菜单锚定按钮，支持图标提示和耗能阈值输入', async ({ page }) => {
  await mockMonitor(page)
  const payloads: Record<string, unknown>[] = []
  await page.route('**/api/v1/alert-rules/quick', route => {
    expect(route.request().headers()['x-csrf-token']).toBe('fixture-token')
    const payload = route.request().postDataJSON()
    payloads.push(payload)
    return route.fulfill({ status: 201, json: { ...payload, id: payloads.length, notifyQq: true } })
  })
  await page.goto('/')
  await page.locator('.machine-card').click()
  const detail = page.getByRole('region', { name: '机器详情' })
  await detail.getByRole('button', { name: '创建停止运行提醒' }).click()
  await expect(detail.getByRole('status')).toHaveText('已设置「停止运行」一次性提醒。')
  expect(payloads).toEqual([{ machineId: machine.machineId, ruleType: 'STOPPED_RUNNING' }])

  const conditions = detail.getByRole('button', { name: '选择提醒触发条件' })
  await conditions.focus()
  await page.keyboard.press('ArrowDown')
  const options = detail.getByRole('group', { name: '触发条件', exact: true })
  await expect(options.getByRole('button')).toHaveCount(6)
  await expect(options.getByRole('button').last()).toHaveText('自定义')
  await expect(options.getByRole('button', { name: '停止运行' })).toBeFocused()
  const anchor = detail.getByRole('group', { name: '一次性提醒' })
  const [anchorBox, panelBox] = await Promise.all([anchor.boundingBox(), options.boundingBox()])
  if (!anchorBox || !panelBox) throw new Error('提醒按钮或菜单未显示')
  expect(Math.abs(panelBox.x - anchorBox.x)).toBeLessThan(2)
  expect(Math.abs(panelBox.y - anchorBox.y - anchorBox.height - 6)).toBeLessThan(2)
  await page.keyboard.press('Escape')
  await expect(conditions).toBeFocused()
  await expect(options).toBeHidden()

  await conditions.click()
  await options.getByRole('button', { name: '耗能过低' }).click()
  const threshold = detail.getByRole('spinbutton', { name: /耗能下限/ })
  await expect(threshold).toBeFocused()
  await threshold.fill('825')
  await detail.getByRole('button', { name: '创建提醒' }).click()
  await expect(detail.getByRole('status')).toContainText('已设置「耗能过低」一次性提醒')
  expect(payloads[1]).toEqual({ machineId: machine.machineId, ruleType: 'LOW_ENERGY_DRAW', threshold: 825 })

  const hide = detail.getByRole('button', { name: '隐藏此机器' })
  await expect(hide).toHaveText('')
  await hide.hover()
  expect(await hide.evaluate(el => getComputedStyle(el, '::after').content)).toContain('隐藏此机器')

  await page.setViewportSize({ width: 1280, height: 560 })
  await conditions.click()
  await expect(options).toBeVisible()
  await detail.evaluate(el => { el.scrollTop = el.scrollHeight })
  await expect.poll(() => detail.evaluate(el => {
    const actions = el.querySelector('.location-card .action-row')
    return actions != null && actions.getBoundingClientRect().bottom <= el.getBoundingClientRect().top
  })).toBe(true)
  await expect(options).toBeHidden()

  await page.setViewportSize({ width: 360, height: 740 })
  for (const [buttonName, panelName] of [['更多传送操作', '传送操作'], ['选择提醒触发条件', '触发条件']]) {
    await detail.getByRole('button', { name: buttonName }).click()
    const popup = detail.getByRole('group', { name: panelName, exact: true })
    const box = await popup.boundingBox()
    if (!box) throw new Error('窄屏菜单未显示')
    expect(box.x).toBeGreaterThanOrEqual(0)
    expect(box.x + box.width).toBeLessThanOrEqual(360)
    await page.keyboard.press('Escape')
  }
})

test('普通和分组机器网格在桌面同排展示三台并保留 56 像素图标，手机保持可操作', async ({ page }) => {
  await mockMonitor(page)
  await page.setViewportSize({ width: 1340, height: 920 })
  const fleet = Array.from({ length: 3 }, (_, i) => ({
    ...machine,
    machineId: `b07466aa-e565-4964-8fb7-7603de4a25b${i}`,
    metaId: 102,
    alias: `机器${i + 1}：带有较长别名的测试机台`,
    energyPerTick: '150000',
  }))
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: fleet } }))
  for (const entry of fleet) await page.route('**/api/v1/machines/' + entry.machineId, route => route.fulfill({ json: entry }))
  await page.route('**/api/v1/machines/*/history*', route => route.fulfill({ json: { buckets: [] } }))
  const cards = page.locator('.machine-card')
  const coords = () => cards.evaluateAll(items => items.map(card => {
    const icon = card.querySelector('.asset-icon')!.getBoundingClientRect()
    const cardRect = card.getBoundingClientRect()
    return { top: cardRect.top, left: icon.left - cardRect.left, iconWidth: icon.width }
  }))
  await page.goto('/')
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await expect(cards).toHaveCount(3)
  expect(new Set((await coords()).map(card => card.top)).size).toBe(1)
  for (const card of await coords()) {
    expect(card.iconWidth).toBe(56)
    expect(card.left).toBeLessThan(14)
  }

  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await page.locator('.model-group-header').click()
  await expect(cards).toHaveCount(3)
  expect(new Set((await coords()).map(card => card.top)).size).toBe(1)

  await page.setViewportSize({ width: 390, height: 850 })
  expect(new Set((await coords()).map(card => card.top)).size).toBe(3)
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
  await cards.first().click()
  await expect(page.getByRole('region', { name: '机器详情' })).toBeVisible()
  await expect(page.getByRole('button', { name: '创建停止运行提醒' })).toBeVisible()
})

test('KPI 区块未加载不含状态未知机器，自定义故障筛选准确', async ({ page }) => {
  await mockMonitor(page)
  const alertMachine = {
    ...machine, machineId: 'cccccccc-cccc-4ccc-8ccc-000000000001', metaId: 1140,
    name: '油泵一号', activity: 'IDLE', faultKind: 'STOPPED_RUNNING',
  }
  const unloadedMachine = {
    ...machine, machineId: 'cccccccc-cccc-4ccc-8ccc-000000000002', metaId: 1141,
    name: '远端采矿机', availability: 'UNLOADED', activity: 'RUNNING',
  }
  const unknownMachine = {
    ...machine, machineId: 'cccccccc-cccc-4ccc-8ccc-000000000003', metaId: 1142,
    name: '尚待观测的油泵', availability: 'UNKNOWN', activity: 'UNKNOWN',
  }
  await page.route('**/api/v1/overview', route => route.fulfill({
    json: { discovered: 3, loaded: 1, unloaded: 1, running: 0, faulted: 1, updatedAt: machine.observedAt },
  }))
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({
    json: { items: [alertMachine, unloadedMachine, unknownMachine] },
  }))

  await page.goto('/')
  const listRegion = page.getByRole('region', { name: '机器列表' })
  // 点击「区块未加载」筛选出未加载机器
  const unloadedKpi = page.getByRole('button', { name: /^区块未加载/ })
  await expect(unloadedKpi.locator('.kpi-value')).toHaveText('1')
  await unloadedKpi.click()
  await expect(listRegion.getByRole('button', { name: /远端采矿机.*区块未加载/ })).toBeVisible()
  await expect(listRegion.getByRole('button', { name: /油泵一号.*停止运行/ })).toBeHidden()
  await expect(listRegion.getByRole('button', { name: /尚待观测的油泵/ })).toBeHidden()

  // 点击「有故障」可筛选出仅带自定义 faultKind 的油泵
  await page.getByRole('button', { name: /有故障.*1/ }).click()
  await expect(listRegion.getByRole('button', { name: /油泵一号.*停止运行/ })).toBeVisible()
  await expect(listRegion.getByRole('button', { name: /远端采矿机.*区块未加载/ })).toBeHidden()
})

test('通知规则支持拼音筛选、键盘全选和清空，以及多型号编辑回显', async ({ page }) => {
  await mockMonitor(page, true, 'viewer')
  const pumps = [
    { ...machine, machineId: '11111111-1111-4111-8111-000000000101', metaId: 1140, name: 'LV 电动泵' },
    { ...machine, machineId: '11111111-1111-4111-8111-000000000102', metaId: 1141, name: 'MV 电动泵' },
    { ...machine, machineId: '11111111-1111-4111-8111-000000000103', metaId: 1142, name: 'HV 电动泵' },
    { ...machine, machineId: '11111111-1111-4111-8111-000000000104', metaId: 362, name: '进阶离心机' },
  ]
  let rules: Array<Record<string, unknown>> = []
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: pumps } }))
  await page.route('**/api/v1/alert-rules', route => {
    if (route.request().method() === 'POST') {
      const body = route.request().postDataJSON()
      expect(body.scope).toBe('MODEL')
      expect(body.targets).toHaveLength(3)
      const created = { id: 10, ...body }
      rules = [created]
      return route.fulfill({ json: created, status: 201 })
    }
    return route.fulfill({ json: rules })
  })

  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '通知与静音' }).click()
  await page.getByRole('button', { name: /同型号机器/ }).click()
  const targets = page.getByRole('combobox', { name: '目标机器型号' })
  await targets.click()
  const search = page.getByRole('searchbox', { name: '搜索目标机器型号' })
  await search.fill('ddb')
  await expect(page.getByRole('option', { name: /LV 电动泵/ })).toBeVisible()
  await expect(page.getByRole('option', { name: /进阶离心机/ })).toBeHidden()
  const selectAll = page.getByRole('button', { name: /全选结果 \(3\)/ })
  const selectedOptions = page.getByRole('listbox', { name: '目标机器型号' }).getByRole('option', { selected: true })
  await page.keyboard.press('Tab')
  await expect(selectAll).toBeFocused()
  await page.keyboard.press('Enter')
  await expect(selectedOptions).toHaveCount(3)
  await page.keyboard.press('Tab')
  await expect(page.getByRole('button', { name: '清空', exact: true })).toBeFocused()
  await page.keyboard.press('Enter')
  await expect(selectedOptions).toHaveCount(0)
  await expect(search).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(targets).toHaveAttribute('aria-expanded', 'false')
  await expect(targets).toBeFocused()

  await page.keyboard.press('Enter')
  await search.fill('ddb')
  await page.keyboard.press('Tab')
  await expect(selectAll).toBeFocused()
  await page.keyboard.press('Enter')
  await page.keyboard.press('Escape')
  await page.getByRole('button', { name: '添加通知规则' }).click()
  await expect(page.getByText('共匹配 3 台')).toBeVisible()
  for (const pump of pumps.slice(0, 3)) {
    await expect(page.locator('.rule-target-chip').and(page.getByText(pump.name, { exact: true }))).toBeVisible()
  }
  await page.getByRole('button', { name: '编辑', exact: true }).click()
  await expect(page.getByText('已选 3 种 · 当前 3 台')).toBeVisible()
})

test('设置页瀑布流隐藏下拉过滤已隐藏项，且 QQ 路由停用时提示警示并保护未保存草稿', async ({ page }) => {
  await mockMonitor(page, true, 'admin')
  const fleet = [
    { ...machine, machineId: '22222222-2222-4222-8222-000000000001', metaId: 51, name: '输入仓 (LV)' },
    { ...machine, machineId: '22222222-2222-4222-8222-000000000002', metaId: 52, name: '输出仓 (LV)' },
    { ...machine, machineId: '22222222-2222-4222-8222-000000000003', metaId: 362, name: '进阶离心机' },
  ]
  const hidden: { globalModels: Array<{ modelKey: string; displayName: string }>; personal: Array<Record<string, unknown>> } = {
    globalModels: [{ modelKey: 'meta:51', displayName: '输入仓 (LV)' }],
    personal: [],
  }
  let qqConfig = {
    enabled: true, route: 'disabled', cooldownSeconds: 600, aggregateWindowSeconds: 10,
    sendRecovery: true, allowedFaultKinds: ['ELECTRIC_POWER_LOSS'],
  }

  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: fleet } }))
  await page.route('**/api/v1/hidden', route => route.fulfill({ json: hidden }))
  await page.route('**/api/v1/admin/hidden/models*', route => {
    if (route.request().method() === 'POST') {
      const body = route.request().postDataJSON()
      hidden.globalModels.push({ modelKey: body.modelKey, displayName: body.displayName })
      return route.fulfill({ json: body, status: 201 })
    }
    return route.fulfill({ status: 204 })
  })
  await page.route('**/api/v1/admin/config', route => {
    if (route.request().method() === 'PATCH') {
      qqConfig = { ...qqConfig, ...route.request().postDataJSON().qq }
    }
    return route.fulfill({ json: { web: { enabled: true, port: 18080 }, qq: qqConfig } })
  })
  await page.route('**/api/v1/admin/health', route => route.fulfill({
    json: { status: 'ok', storageReady: true,
      recipes: {dataBytes: 1048576, budgetBytes: 1073741824, retentionDays: 30, runs: 900, templates: 5, blocks: 9,
        firstAt: 1000, lastAt: 31000, perSecond: 30, evicted: 100, expired: 0, pendingMigration: 3, migrationFailed: true, corrupt: 0},
      qq: { enabled: true, gatewayReady: true, route: qqConfig.route, notificationsEnabled: qqConfig.route !== 'disabled' } },
  }))
  await page.route('**/api/v1/admin/qq/groups', route => route.fulfill({
    json: [
      { id: 'g1', alias: 'GTNH', enabled: true, available: true },
      { id: 'g2', alias: '暂停群', enabled: false, available: true },
      { id: 'g3', alias: '失联群', enabled: true, available: false },
    ],
  }))
  await page.route('**/api/v1/admin/qq/test', route => {
    expect(route.request().postDataJSON()).toEqual({ groupId: 'g1' })
    return route.fulfill({ json: { state: 'SENT', platformCode: null, traceId: 't1' } })
  })
  await page.route('**/api/v1/admin/sessions', route => route.fulfill({ json: [] }))
  await page.route('**/api/v1/admin/qq/bindings', route => route.fulfill({ json: [] }))

  await page.goto('/')
  await page.getByRole('navigation').getByRole('button', { name: '设置' }).click()

  await expect(page.getByText('1 MiB / 1,024 MiB')).toBeVisible()
  await expect(page.getByText('旧版明细迁移中，剩余 3 条')).toBeVisible()
  await expect(page.getByText(/旧版明细迁移失败/)).toBeVisible()
  // 全局隐藏下拉框中不应再出现已隐藏的「输入仓 (LV)」
  await page.getByRole('combobox', { name: '全局隐藏机器类型' }).click()
  await expect(page.getByRole('option', { name: /输入仓 \(LV\)/ })).toHaveCount(0)
  await expect(page.getByRole('option', { name: /输出仓 \(LV\)/ })).toBeVisible()
  await page.getByRole('option', { name: /输出仓 \(LV\)/ }).click()
  await page.keyboard.press('Escape')
  await page.getByRole('button', { name: '全局隐藏', exact: true }).click()
  await expect(page.getByText('已添加全局隐藏类型')).toBeVisible()

  // 路由停用时告警群组展示明确警示；修改下拉草稿后点测试不会覆盖草稿且提示真实回执
  await expect(page.getByText('当前全服推送路由已设为「停用推送」')).toBeVisible()
  await page.getByLabel('默认 QQ 发送方式').selectOption('group_only')
  await expect(page.getByText('有未保存更改')).toBeVisible()
  const groupRow = (name: string) => page.getByRole('listitem').filter({ hasText: name })
  await expect(groupRow('暂停群')).toContainText('已停用')
  await expect(groupRow('暂停群').getByRole('button', { name: '测试', exact: true })).toBeDisabled()
  await expect(groupRow('失联群')).toContainText('群不可用，请重新登记')
  await expect(groupRow('失联群').getByRole('button', { name: '测试', exact: true })).toBeDisabled()
  await groupRow('GTNH').getByRole('button', { name: '测试', exact: true }).click()
  await expect(page.getByText(/测试消息已送达「GTNH」.*停用/)).toBeVisible()
  await expect(page.getByLabel('默认 QQ 发送方式')).toHaveValue('group_only')

  // 点击一键启用推荐推送路由立即生效并消除警示
  const aggregateWindow = page.getByLabel('消息聚合窗口（秒）')
  await aggregateWindow.fill('20')
  await page.getByRole('button', { name: '一键启用推荐推送路由' }).click()
  await expect(page.getByText('当前全服推送路由已设为「停用推送」')).toBeHidden()
  expect(qqConfig.route).toBe('online_private_fallback_group')
  expect(qqConfig.aggregateWindowSeconds).toBe(10)
  await expect(page.getByLabel('默认 QQ 发送方式')).toHaveValue('online_private_fallback_group')
  await expect(aggregateWindow).toHaveValue('20')
})

test('机器详情页支持勾选查看故障记录并打开完整历史模态框分页加载', async ({ page }) => {
  await mockMonitor(page, false)
  const centrifuge = {
    ...machine, machineId: '33333333-3333-4333-8333-000000000001', metaId: 362,
    name: '进阶离心机', availability: 'LOADED', activity: 'RUNNING',
  }
  const now = Date.now()
  const stateEvents = Array.from({ length: 18 }, (_, i) => ({
    id: 100 - i, observedAt: now - i * 60_000, availability: 'LOADED', activity: i % 2 === 0 ? 'RUNNING' : 'IDLE',
  }))
  const faultPage1 = Array.from({ length: 3 }, (_, i) => ({
    id: 50 - i, machineId: centrifuge.machineId, kind: 'ELECTRIC_POWER_LOSS', gtReason: 'drainEnergyForProcess',
    startedAt: now - (i + 1) * 300_000, endedAt: now - (i + 1) * 300_000 + 8_000,
    endChange: i === 0 ? 'REMOVED' : 'RECOVERED',
  }))
  const faultPage2 = [{
    id: 40, machineId: centrifuge.machineId, kind: 'MAINTENANCE_FAILURE', gtReason: 'maintenance_required',
    startedAt: now - 7_200_000, endedAt: now - 7_190_000,
  }]

  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: [centrifuge] } }))
  await page.route('**/api/v1/machines/' + centrifuge.machineId, route => route.fulfill({ json: centrifuge }))
  await page.route('**/api/v1/machines/' + centrifuge.machineId + '/history*', route => route.fulfill({
    json: { buckets: [{ startedAt: now - 60_000, observedMs: 60_000, runningMs: 30_000 }], events: stateEvents, nextCursor: null },
  }))
  await page.route('**/api/v1/faults?*', route => {
    const params = new URL(route.request().url()).searchParams
    if (params.get('state') === 'all' && params.get('machineId') === centrifuge.machineId) {
      if (params.get('cursor') === 'more-faults') return route.fulfill({ json: { items: faultPage2, nextCursor: null } })
      return route.fulfill({ json: { items: faultPage1, nextCursor: 'more-faults' } })
    }
    return route.fulfill({ json: { items: faultPage1 } })
  })

  await page.goto('/')
  await page.getByRole('button', { name: /进阶离心机.*运行中/ }).click()
  const detail = page.getByRole('region', { name: '机器详情' })
  await expect(detail.getByText('drainEnergyForProcess').first()).toBeVisible()

  // 点击「仅看故障」只展示故障记录，隐藏状态变更
  await detail.getByRole('button', { name: '仅看故障' }).click()
  await expect(detail.locator('.timeline-row.is-state')).toHaveCount(0)
  await expect(detail.locator('.timeline-row.is-fault-resolved')).toHaveCount(3)
  await expect(detail.getByText('机器已移除', { exact: true })).toBeVisible()

  // 打开完整记录模态框，加载下一页更早故障，并验证弹窗内的 SearchableSelect 可正常打开和筛选
  await detail.getByRole('button', { name: '查看完整记录' }).click()
  const modal = page.getByRole('dialog')
  await expect(modal.getByRole('heading', { name: /进阶离心机.*完整运行与故障记录/ })).toBeVisible()
  await expect(modal.getByText('drainEnergyForProcess').first()).toBeVisible()
  await expect(modal.getByText('机器已移除', { exact: true })).toBeVisible()
  await modal.getByRole('button', { name: '加载更多更早记录' }).click()
  await expect(modal.getByText('maintenance_required')).toBeVisible()
  await modal.getByRole('combobox', { name: '筛选故障类型' }).click()
  await modal.getByRole('searchbox', { name: '搜索筛选故障类型' }).fill('wh')
  await modal.getByRole('option', { name: '维护故障' }).click()
  await expect(modal.getByText('maintenance_required')).toBeVisible()
  await expect(modal.getByText('drainEnergyForProcess')).toHaveCount(0)
  await modal.getByRole('button', { name: '关闭', exact: true }).click()
  await expect(modal).toBeHidden()
})

test('机器历史切换范围后单独提示故障读取失败，仍显示新状态记录', async ({ page }) => {
  await mockMonitor(page, false)
  const now = Date.now()
  const isDay = (route: Route) => {
    const params = new URL(route.request().url()).searchParams
    return Number(params.get('to')) - Number(params.get('from')) > 3_600_000
  }
  await page.route('**/api/v1/machines/' + machine.machineId + '/history?*', route => route.fulfill({ json: {
    events: [{ id: 1, observedAt: now - 3000, availability: 'LOADED', activity: 'IDLE', enabled: !isDay(route) }],
  } }))
  await page.route('**/api/v1/faults?*', route => isDay(route)
    ? route.fulfill({ status: 503, json: { message: '故障接口暂不可用' } })
    : route.fulfill({ json: { items: [{ ...fault, startedAt: now - 5000, gtReason: 'old-range-fault' }] } }))
  await page.goto('/')
  await page.locator('.machine-card').click()
  const detail = page.getByRole('region', { name: '机器详情' })
  await expect(detail.getByText('old-range-fault')).toBeVisible()
  await detail.getByRole('button', { name: '近 24 小时', exact: true }).click()
  await expect(detail.getByRole('alert')).toHaveText('读取故障记录失败：故障接口暂不可用')
  await expect(detail.getByText('禁止工作', { exact: true })).toBeVisible()
  await expect(detail.getByText('old-range-fault')).toBeHidden()
})

test('跳转到主列表窗口外的故障时仍可重试读取详情', async ({ page }) => {
  await mockMonitor(page, false)
  const old = { ...fault, id: 43, startedAt: Date.now() - 2 * 86_400_000, endedAt: Date.now() - 86_400_000,
    gtReason: 'older-fault-summary' }
  let detailAvailable = false
  await page.route('**/api/v1/faults?*', route => {
    const params = new URL(route.request().url()).searchParams
    const from = Number(params.get('from'))
    return route.fulfill({ json: { items: from <= old.startedAt && params.get('state') === 'all' ? [old] : [] } })
  })
  await page.route('**/api/v1/faults/43', route => detailAvailable
    ? route.fulfill({ json: { ...old, gtReason: 'older-fault-detail' } })
    : route.fulfill({ status: 503, json: { message: '故障详情暂不可用' } }))
  await page.goto('/')
  await page.locator('.machine-card').click()
  await page.getByRole('button', { name: '查看完整记录' }).click()
  const modal = page.getByRole('dialog')
  await modal.getByRole('button', { name: '7 天', exact: true }).click()
  await modal.getByRole('button', { name: '故障详情', exact: true }).click()
  const list = page.getByRole('region', { name: '故障列表' })
  const detail = page.getByRole('region', { name: '故障详情' })
  await expect(list.getByText('此处没有符合条件的故障记录。')).toBeVisible()
  await expect(detail.getByText(old.gtReason)).toBeVisible()
  await expect(detail.getByRole('alert')).toContainText('故障详情暂不可用')

  detailAvailable = true
  await detail.getByRole('button', { name: '重试故障详情' }).click()
  await expect(detail.getByText('older-fault-detail')).toBeVisible()
  const nav = page.getByRole('navigation')
  await nav.getByRole('button', { name: /当前故障/ }).click()
  await nav.getByRole('button', { name: '历史与统计' }).click()
  await expect(detail.getByText('选择一条记录查看故障详情。')).toBeVisible()
})

test('完整记录重试只加载失败的分页，切换到失败的时间范围时清除旧记录', async ({ page }) => {
  await mockMonitor(page, false)
  const now = Date.now()
  const initialFault = { ...fault, startedAt: now - 1000, gtReason: 'initial-range-fault' }
  let stateRequests = 0
  let faultRequests = 0
  let releaseState!: () => void
  const pendingState = new Promise<void>(resolve => { releaseState = resolve })
  const isLargeRange = (params: URLSearchParams) => Number(params.get('to')) - Number(params.get('from')) > 86_400_000
  await page.route('**/api/v1/machines/' + machine.machineId + '/history?*', async route => {
    const params = new URL(route.request().url()).searchParams
    if (params.has('cursor')) {
      stateRequests++
      await pendingState
      return route.fulfill({ json: { events: [{ id: 1, observedAt: now - 3000, activity: 'RUNNING' }] } })
    }
    return route.fulfill({ json: { events: [{ id: 2, observedAt: now - 2000, activity: 'IDLE' }], nextCursor: 'state-page' } })
  })
  await page.route('**/api/v1/faults?*', route => {
    const params = new URL(route.request().url()).searchParams
    if (isLargeRange(params)) return route.fulfill({ status: 503, json: { message: '新窗口暂不可用' } })
    if (!params.has('cursor')) return route.fulfill({ json: { items: [initialFault], nextCursor: 'fault-page' } })
    if (++faultRequests === 1) return route.fulfill({ status: 503, json: { message: '故障下一页暂不可用' } })
    return route.fulfill({ json: { items: [{ ...initialFault, id: 1, gtReason: 'reloaded-fault-page' }] } })
  })
  await page.goto('/')
  await page.locator('.machine-card').click()
  await page.getByRole('button', { name: '查看完整记录' }).click()
  const modal = page.getByRole('dialog')
  await expect(modal.getByText(initialFault.gtReason)).toBeVisible()

  const failed = page.waitForResponse(url => url.status() === 503 && url.url().includes('cursor=fault-page'))
  await modal.getByRole('button', { name: '加载更多更早记录' }).click()
  await failed
  await expect(modal.getByRole('button', { name: '正在加载更多…' })).toBeDisabled()
  releaseState()
  await expect(modal.getByRole('alert')).toHaveText('故障下一页暂不可用')
  await modal.getByRole('button', { name: '加载更多更早记录' }).click()
  await expect(modal.getByText('reloaded-fault-page')).toBeVisible()
  expect(stateRequests).toBe(1)
  expect(faultRequests).toBe(2)

  await modal.getByRole('button', { name: '7 天', exact: true }).click()
  await expect(modal.getByRole('alert')).toHaveText('新窗口暂不可用')
  await expect(modal.locator('.timeline-row')).toHaveCount(0)
  await expect(modal.getByText('已加载该时间窗口内全部匹配记录')).toBeHidden()
})

test('一键定位附近机器支持 4/8/16/32 格筛选、距离排序、离线提示与关闭恢复', async ({ page }) => {
  await mockMonitor(page, true)
  const near3 = {
    ...machine, machineId: '44444444-4444-4444-8444-000000000001',
    name: '近处蒸馏塔', dimension: 0, x: 102, y: 64, z: 200, availability: 'LOADED', activity: 'RUNNING',
  }
  const mid10 = {
    ...machine, machineId: '44444444-4444-4444-8444-000000000002',
    name: '中距离心机', dimension: 0, x: 110, y: 64, z: 200, availability: 'LOADED', activity: 'RUNNING',
  }
  const far25 = {
    ...machine, machineId: '44444444-4444-4444-8444-000000000003',
    metaId: 302, name: '远处高炉', dimension: 0, x: 125, y: 64, z: 200, availability: 'LOADED', activity: 'RUNNING',
  }
  const far30 = {
    ...far25, machineId: '44444444-4444-4444-8444-000000000005', name: '更远高炉', x: 130,
  }
  const otherDim = {
    ...machine, machineId: '44444444-4444-4444-8444-000000000004',
    name: '下界抽油机', dimension: -1, x: 100, y: 64, z: 200, availability: 'LOADED', activity: 'RUNNING',
  }

  let online = false
  let playerX = 100
  await page.route(url => url.pathname === '/api/v1/machines', route =>
    route.fulfill({ json: { items: [far25, mid10, near3, otherDim, far30] } }))
  await page.route('**/api/v1/me/location', route => {
    if (!online) {
      return route.fulfill({ status: 409, json: { code: 'player_offline', message: '当前绑定游戏角色不在线，无法获取位置' } })
    }
    return route.fulfill({ json: { dimension: 0, x: playerX, y: 64, z: 200, observedAt: Date.now() } })
  })

  await page.goto('/')
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  const card = (name: string) => page.locator('.machine-card', { hasText: name })
  await expect(card('下界抽油机')).toBeVisible()

  // 角色不在线时点击「附近机器」给出明确提示
  await page.getByRole('button', { name: '附近机器' }).click()
  await expect(page.getByRole('alert')).toContainText('当前绑定游戏角色不在线')

  // 上线后点击「附近机器」，默认 16 格，按距离升序展示 2 台同维度机器并附带距离芯片
  online = true
  await page.getByRole('button', { name: '附近机器' }).click()
  const bar = page.getByRole('region', { name: '附近机器定位筛选' })
  await expect(bar).toContainText('主世界')
  await expect(bar).toContainText('(100, 64, 200)')
  await expect(card('近处蒸馏塔')).toBeVisible()
  await expect(card('中距离心机')).toBeVisible()
  await expect(card('远处高炉')).toBeHidden()
  await expect(card('下界抽油机')).toBeHidden()
  await expect(page.locator('.machine-card .card-name')).toHaveText(['近处蒸馏塔', '中距离心机'])
  await expect(page.locator('.distance-chip').first()).toContainText('2.6 格')

  // 切换半径 4 格 -> 仅近处蒸馏塔
  await bar.getByRole('button', { name: '4 格', exact: true }).click()
  await expect(card('近处蒸馏塔')).toBeVisible()
  await expect(card('中距离心机')).toBeHidden()

  // 切换半径 32 格 -> 远处高炉也出现
  await bar.getByRole('button', { name: '32 格', exact: true }).click()
  await expect(card('远处高炉')).toBeVisible()

  // 重新定位到 x = 124 并切 4 格 -> 仅远处高炉命中
  playerX = 124
  await bar.getByRole('button', { name: '重新定位' }).click()
  await expect(bar).toContainText('(124, 64, 200)')
  await bar.getByRole('button', { name: '4 格', exact: true }).click()
  await expect(card('远处高炉')).toBeVisible()
  await expect(card('近处蒸馏塔')).toBeHidden()

  // 关闭附近筛选恢复完整列表
  await bar.getByRole('button', { name: '关闭附近筛选' }).click()
  await expect(bar).toBeHidden()
  await expect(card('下界抽油机')).toBeVisible()

  // 先选下界维度再点击附近机器（主世界），自动清除冲突维度，且按型号聚合模式下仍保持距离升序
  await page.getByRole('combobox', { name: '维度' }).click()
  await page.getByRole('option', { name: /下界/ }).click()
  await expect(card('下界抽油机')).toBeVisible()
  await expect(card('近处蒸馏塔')).toBeHidden()

  playerX = 100
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await page.getByRole('button', { name: '附近机器' }).click()
  await expect(bar).toContainText('主世界')
  await bar.getByRole('button', { name: '32 格', exact: true }).click()
  await expect(page.locator('.model-groups > :first-child .card-name')).toHaveText(['近处蒸馏塔', '中距离心机'])
  await page.getByRole('button', { name: /远处高炉.*2 台/ }).click()
  await expect(page.locator('.machine-card .card-name')).toHaveText(['近处蒸馏塔', '中距离心机', '远处高炉', '更远高炉'])
})

test('清除筛选后忽略在途定位，并可以重新查找附近机器', async ({ page }) => {
  await mockMonitor(page, true)
  let locateCalls = 0
  let releaseLocation!: () => void
  const waiting = new Promise<void>(resolve => { releaseLocation = resolve })
  await page.route('**/api/v1/me/location', async route => {
    if (++locateCalls === 1) await waiting
    await route.fulfill({ json: { dimension: 0, x: machine.x, y: machine.y, z: machine.z, observedAt: Date.now() } })
  })
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await page.getByRole('searchbox', { name: '搜索机器' }).fill(machine.name)
  await page.getByRole('button', { name: '附近机器' }).click()
  await expect.poll(() => locateCalls).toBe(1)
  await page.getByRole('button', { name: /清除筛选/ }).click()
  const response = page.waitForResponse('**/api/v1/me/location')
  releaseLocation()
  await response
  const bar = page.getByRole('region', { name: '附近机器定位筛选' })
  await expect(bar).toBeHidden()
  await page.getByRole('button', { name: '附近机器' }).click()
  await expect(bar).toBeVisible()
})

test('Cloudflare 返回 HTML 网关错误后会自动重试，且不提示重新验证', async ({ page }) => {
  await mockMonitor(page, false)
  let overviewCalls = 0
  await page.route('**/api/v1/overview', route => ++overviewCalls === 1
    ? route.fulfill({ status: 502, contentType: 'text/html; charset=utf-8', body: '<html>Bad Gateway</html>' })
    : route.fulfill({ json: { discovered: 1, loaded: 1, unloaded: 0, running: 1, faulted: 0, updatedAt: Date.now() } }))
  await page.goto('/')
  await expect(page.getByRole('alert')).toHaveText('暂时无法连接监控服务')
  await expect(page.getByRole('button', { name: '刷新重新验证' })).toBeHidden()
  await expect(page.getByRole('button', { name: '刷新', exact: true })).toBeEnabled()
  await expect(page.getByRole('alert')).toBeHidden()
  expect(overviewCalls).toBeGreaterThanOrEqual(2)
})

test('外层 Cloudflare Access 授权过期时保留提示，已发出的旧轮询不会恢复轮询或登出', async ({ page }) => {
  await mockMonitor(page, true)
  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()

  // 模拟外层 CF Access 突然过期：在机器详情点传送时收到 HTML 登录页，绝不弹出应用登录框或登出
  await page.route('**/api/v1/machines/*/teleport', route =>
    route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: '<html>Access Login</html>' }))
  await page.locator('.machine-card').first().click()
  let releaseOverview!: () => void
  const pendingOverview = new Promise<void>(resolve => { releaseOverview = resolve })
  await page.route('**/api/v1/overview', async route => {
    await pendingOverview
    await route.fulfill({ json: { discovered: 1, loaded: 1, running: 1, faulted: 0, updatedAt: Date.now() } })
  })
  const refreshRequested = page.waitForRequest('**/api/v1/overview')
  const refresh = page.getByRole('button', { name: '刷新', exact: true })
  await refresh.click()
  await refreshRequested
  await page.getByRole('button', { name: '传送', exact: true }).click()

  const alert = page.locator('.warning.binding-banner[role="alert"]')
  await expect(alert).toContainText('外层访问授权已过期')
  await expect(alert.getByRole('button', { name: '刷新重新验证' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  await expect(page.getByRole('dialog')).toBeHidden()

  const oldResponse = page.waitForResponse('**/api/v1/overview')
  releaseOverview()
  await oldResponse
  const restarted = page.waitForRequest('**/api/v1/overview', { timeout: 500 }).then(() => true, () => false)
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
  expect(await restarted).toBe(false)
  await expect(refresh).toBeDisabled()
  await expect(alert.getByRole('button', { name: '刷新重新验证' })).toBeVisible()
})

test('命名机器在看板、详情、故障和历史弹窗中均附带原名，且编辑框保留纯别名', async ({ page }) => {
  await mockMonitor(page)
  const aliased = {
    ...machine,
    machineId: '55555555-5555-4555-8555-000000000001',
    metaId: 1126,
    name: 'Advanced Distillery',
    display: { name: '进阶蒸馏室' },
    alias: '石油蒸馏',
  }
  const aliasedFault = {
    ...fault,
    id: 91,
    machineId: aliased.machineId,
    machineName: '石油蒸馏 (进阶蒸馏室)',
    gtReason: 'distillery_stalled',
  }
  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: [aliased] } }))
  await page.route('**/api/v1/machines/' + aliased.machineId, route => route.fulfill({ json: aliased }))
  await page.route('**/api/v1/machines/' + aliased.machineId + '/history*', route => route.fulfill({ json: { buckets: [] } }))
  await page.route('**/api/v1/faults?*', route => route.fulfill({ json: { items: [aliasedFault] } }))
  await page.route('**/api/v1/faults/91', route => route.fulfill({ json: aliasedFault }))

  await page.goto('/')
  const card = page.locator('.machine-card')
  await expect(card.locator('.card-name .primary')).toHaveText('石油蒸馏')
  await expect(card.locator('.card-name .original')).toHaveText('进阶蒸馏室')
  await card.click()

  const detail = page.getByRole('region', { name: '机器详情' })
  await expect(detail.getByRole('heading', { name: '石油蒸馏 (进阶蒸馏室)' })).toBeVisible()
  // 副标题不重复显示原名
  await expect(detail.locator('.detail-subtitle')).not.toContainText('进阶蒸馏室')

  await detail.getByRole('button', { name: '编辑', exact: true }).click()
  await expect(detail.getByLabel('别名')).toHaveValue('石油蒸馏')
  await detail.getByRole('button', { name: '取消', exact: true }).click()

  await detail.getByRole('button', { name: '查看完整记录' }).click()
  const modal = page.getByRole('dialog')
  await expect(modal.getByRole('heading', { name: /石油蒸馏 \(进阶蒸馏室\).*完整运行与故障记录/ })).toBeVisible()
  await modal.getByRole('button', { name: '关闭', exact: true }).click()

  await page.getByRole('navigation').getByRole('button', { name: /当前故障/ }).click()
  await expect(page.getByRole('region', { name: '故障列表' }).getByText(/石油蒸馏 \(进阶蒸馏室\)/)).toBeVisible()
})

test('收藏机器在常规、按型号聚合模式下靠前排列，附近模式保持物理距离顺序', async ({ page }) => {
  await mockMonitor(page, true)
  const boiler = {
    ...machine, machineId: '66666666-6666-4666-8666-000000000001',
    metaId: 201, name: '大型青铜锅炉', display: { name: '大型青铜锅炉' }, x: 100, y: 64, z: 100,
  }
  const distA = {
    ...machine, machineId: '66666666-6666-4666-8666-000000000002',
    metaId: 301, name: '进阶蒸馏室', display: { name: '进阶蒸馏室' }, alias: 'A 蒸馏', x: 104, y: 64, z: 100,
  }
  const distB = {
    ...machine, machineId: '66666666-6666-4666-8666-000000000003',
    metaId: 301, name: '进阶蒸馏室', display: { name: '进阶蒸馏室' }, alias: 'Z 石油蒸馏', x: 120, y: 64, z: 100,
  }
  const centA = {
    ...machine, machineId: '66666666-6666-4666-8666-000000000004',
    metaId: 362, name: '进阶离心机', display: { name: '进阶离心机' }, alias: '甲离心机', x: 108, y: 64, z: 100,
  }
  const centB = {
    ...machine, machineId: '66666666-6666-4666-8666-000000000005',
    metaId: 362, name: '进阶离心机', display: { name: '进阶离心机' }, alias: '乙离心机', x: 112, y: 64, z: 100,
  }
  const fleet = [boiler, distA, distB, centA, centB]
  const favSet = new Set<string>([distB.machineId])

  await page.route(url => url.pathname === '/api/v1/machines', route => route.fulfill({ json: { items: fleet } }))
  await page.route('**/api/v1/me/favorites', route => route.fulfill({ json: [...favSet] }))
  await page.route('**/api/v1/me/favorites/*', route => {
    const id = route.request().url().split('/').pop()!
    if (route.request().method() === 'PUT') favSet.add(id)
    else favSet.delete(id)
    return route.fulfill({ status: 204 })
  })
  await page.route('**/api/v1/me/location', route => route.fulfill({
    json: { dimension: 0, x: 100, y: 64, z: 100, observedAt: Date.now() },
  }))

  await page.goto('/')
  // 常规视图：已收藏的 Z 石油蒸馏排在最前面
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await expect(page.locator('.machine-card .card-name').first()).toHaveText('Z 石油蒸馏进阶蒸馏室')

  // 按型号聚合模式：含收藏的「进阶蒸馏室」组靠前排，且组内收藏的 Z 石油蒸馏排在 A 蒸馏前面
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  const headers = page.locator('.model-group-header')
  await expect(headers).toHaveCount(2)
  await expect(headers.nth(0)).toContainText('进阶蒸馏室')
  await expect(headers.nth(0)).toContainText('1 收藏')
  await expect(headers.nth(1)).toContainText('进阶离心机')
  await headers.nth(0).click()
  await expect(page.locator('.model-group-card').first().locator('.card-name')).toHaveText([
    'Z 石油蒸馏进阶蒸馏室',
    'A 蒸馏进阶蒸馏室',
  ])

  // 取消蒸馏室收藏并收藏单台「大型青铜锅炉」：青铜锅炉排在未收藏多台组之前
  await page.getByRole('button', { name: '取消收藏 Z 石油蒸馏 (进阶蒸馏室)' }).click()
  await page.getByRole('button', { name: '收藏 大型青铜锅炉' }).click()
  const children = page.locator('.model-groups > *')
  await expect(children.first()).toContainText('大型青铜锅炉')

  // 切回普通视图并开启「附近机器」：即使大型青铜锅炉与远处设备收藏，仍保持严格物理距离排序
  await page.getByRole('button', { name: '按电压和型号分组' }).click()
  await expect(page.getByRole('button', { name: '取消收藏 大型青铜锅炉', exact: true })).toBeVisible()
  // 同时收藏最远的 Z 石油蒸馏 (x=120)
  await page.getByRole('button', { name: '收藏 Z 石油蒸馏 (进阶蒸馏室)', exact: true }).click()
  await expect(page.getByRole('button', { name: '取消收藏 Z 石油蒸馏 (进阶蒸馏室)', exact: true })).toBeVisible()
  await page.getByRole('button', { name: '附近机器' }).click()
  await page.getByRole('region', { name: '附近机器定位筛选' }).getByRole('button', { name: '32 格', exact: true }).click()
  await expect(page.locator('.machine-card .card-name')).toHaveText([
    '大型青铜锅炉',
    'A 蒸馏进阶蒸馏室',
    '甲离心机进阶离心机',
    '乙离心机进阶离心机',
    'Z 石油蒸馏进阶蒸馏室',
  ])
})

test('支持 PWA manifest、Service Worker、动态 theme-color 与移动端无溢出', async ({ page }) => {
  await mockMonitor(page, false)
  await page.setViewportSize({ width: 390, height: 870 })
  await page.goto('/')

  const manifestLink = page.locator('link[rel="manifest"]')
  await expect(manifestLink).toHaveAttribute('href', '/manifest.webmanifest')
  await expect(manifestLink).toHaveAttribute('crossorigin', 'use-credentials')
  await expect(page.locator('meta[name="theme-color"]')).toHaveAttribute('content', '#0d0f12')

  await page.getByRole('button', { name: '浅色' }).click()
  await expect(page.locator('meta[name="theme-color"]')).toHaveAttribute('content', '#f3f5f8')

  const manifestResp = await page.request.get('/manifest.webmanifest')
  expect(manifestResp.status()).toBe(200)
  const manifest = await manifestResp.json()
  expect(manifest.display).toBe('standalone')
  expect(manifest.name).toBe('GTNH 机器监测')
  expect(manifest.icons.some((i: { purpose?: string }) => i.purpose === 'maskable')).toBe(true)

  const swResp = await page.request.get('/sw.js')
  expect(swResp.status()).toBe(200)
  expect(await swResp.text()).toContain('gtnh-monitor-static-v1')

  await page.getByRole('navigation').getByRole('button', { name: '设置' }).click()
  await expect(page.getByText('桌面应用 (PWA)')).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
})

test('首次巡检可切换四种布局、辨认长别名与编号，键盘定位故障并保留布局', async ({ page }) => {
  await mockMonitor(page, true, 'viewer', false)
  await page.setViewportSize({ width: 1440, height: 900 })
  const fleet = Array.from({ length: 84 }, (_, i) => ({
    ...machine, machineId: machine.machineId.slice(0, -3) + String(i + 1).padStart(3, '0'),
    alias: i === 8 ? 'B08' : '西区氟化工车间 · 聚四氟乙烯合成 R-' + String(i + 1).padStart(2, '0'),
    name: '大型多方块化学反应釜（耐腐蚀强化型）',
    faultKind: i === 1 ? 'ELECTRIC_POWER_LOSS' : undefined, energyKind: 'EU', voltageTier: 3,
    energyPerTick: '480', consumptionPerTick: '480',
  }))
  await page.route(url => url.pathname === '/api/v1/machines', r => r.fulfill({ json: { items: fleet } }))
  await page.route('**/api/v1/machines/*/history*', r => r.fulfill({ json: { buckets: [] } }))
  await page.route('**/api/v1/machines/*', r => r.fulfill({ json: fleet.find(m => r.request().url().endsWith(m.machineId)) }))
  await page.goto('/')
  await expect(page.locator('.fleet-entry')).toHaveCount(84)
  const toggle = page.locator('.compact-toggle')
  const entries = page.locator('.fleet-entry')
  const count = () => entries.evaluateAll(rows => rows.filter(row => {
    const rect = row.getBoundingClientRect()
    return rect.height && rect.top >= 0 && rect.bottom <= Math.min(innerHeight, row.closest('.list-pane')!.getBoundingClientRect().bottom)
  }).length)
  await entries.nth(30).locator('.dense').click()
  for (let i = 0; i < 14; i++) await page.keyboard.press('k')
  await expect.poll(() => page.locator('.dense[aria-pressed=true]').evaluate(el =>
    el.getBoundingClientRect().top >= document.querySelector('.dense.caption')!.getBoundingClientRect().bottom
  )).toBe(true)
  await page.keyboard.press('Escape')
  await page.locator('.list-pane').evaluate(el => el.scrollTop = 0)
  const short = entries.filter({ hasText: 'B08' })
  for (const [index, minimum] of [16, 10, 24, 70].entries()) {
    if (index === 2) await page.getByRole('button', { name: '网格', exact: true }).click()
    else if (index) await toggle.click()
    expect(await count()).toBeGreaterThanOrEqual(minimum)
    const diff = await short.locator('.fleet-name').evaluate(label => {
      const [a, b] = Array.from(label.children, n => n.getBoundingClientRect())
      return Math.abs(a.y + a.height / 2 - b.y - b.height / 2)
    })
    expect(diff).toBeLessThan(1)
  }
  const label = entries.filter({ hasText: 'R-01' }).locator('.fleet-name')
  await label.hover()
  await expect(page.getByRole('tooltip')).toContainText(fleet[0].name)
  await expect(label.locator('.primary span').last()).toHaveText('R-01')
  await page.locator('.name-toggle').click()
  await expect(label.locator('.original')).toBeVisible()
  await page.reload()
  await expect(page.locator('.name-toggle')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.locator('.machine-collection.compact')).toHaveAttribute('data-layout', 'grid')
  await page.locator('.jump-fault').click()
  await expect(page.locator('.detail-hero h2')).toContainText('R-02')
  await page.keyboard.press('j')
  await expect(page.locator('.detail-hero h2')).toContainText('R-03')
  await page.keyboard.press('k')
  await expect(page.locator('.detail-hero h2')).toContainText('R-02')
  await page.keyboard.press('Escape')
  await expect(page.locator('.machine-split')).toHaveClass(/full-width/)
})

test('跨电压流向联动单机配方历史，提交与观测分页、搜索、缺口及手机布局', async ({ page }) => {
  await mockMonitor(page, false, 'viewer', false)
  const fleet = ['电路组装机', '精密电路组装机 I', '精密电路组装机 II'].map((name, i) => ({
    ...machine, name, machineId: machine.machineId.slice(0, -1) + (i + 1),
    machineTypeKey: 'basicmachine.circuitassembler', machineTypeName: '电路组装机',
    metaId: 1180 + i, energyKind: 'EU', voltageTier: i + 1, observedAt: Date.now(),
    consumptionPerTick: String(30 * 4 ** i),
  }))
  await page.route(url => url.pathname === '/api/v1/machines', r => r.fulfill({ json: { items: fleet } }))
  await page.route('**/api/v1/machines/*/history*', r => r.fulfill({ json: { buckets: [] } }))
  await page.route('**/api/v1/machines/*', r => r.fulfill({ json: fleet.find(m => r.request().url().endsWith(m.machineId)) }))
  const at = Date.now() - 5000
  let upper = ''
  await page.route('**/api/v1/recipes?*', route => {
    const params = new URL(route.request().url()).searchParams
    expect(params.get('machineId')).toBe(fleet[2].machineId)
    const more = Boolean(params.get('cursor'))
    if (more) expect(params.get('to')).toBe(upper)
    else upper = params.get('to')!
    const recipe = { ...machine.recipe, parallel: more ? undefined : 4, durationTicks: 200, energyPerTick: 120 }
    const item = { id: more ? '-2' : '1', startedAt: at, machineId: fleet[2].machineId, recipe, unit: 'EU/t',
      source: more ? 'observation' : 'commit', running: !more }
    return route.fulfill({ json: { items: params.get('q') === '无匹配' ? [] : [item],
      detailFrom: at, hasGaps: true, nextCursor: more ? undefined : at + ':1' } })
  })
  await page.goto('/')
  await page.getByRole('button', { name: '能耗流向', exact: true }).click()
  const node = page.locator('.nodes.right .node')
  await expect(node).toHaveCount(1)
  await expect(node).toContainText('电路组装机')
  await expect(node).toContainText('630')
  await expect(page.locator('.nodes:not(.right) .node')).toHaveCount(3)
  await node.click()
  await expect(page.locator('.consumer')).toHaveCount(3)
  await page.locator('.consumer').first().click()
  await expect(page.locator('.detail-hero h2')).toContainText(fleet[2].name)
  await page.getByRole('button', { name: '本机配方历史' }).click()
  await expect(page.locator('.recipe-history')).toContainText('采集缺口')
  await expect(page.locator('.run')).toContainText('×4')
  await page.locator('.load-more').click()
  await expect(page.locator('.run')).toHaveCount(2)
  await page.locator('.run').last().click()
  await expect(page.locator('.snapshot')).toContainText('历史观测')
  await expect(page.locator('.snapshot')).toContainText('未知')
  await expect(page.locator('.snapshot')).toContainText('9,007,199,254,740,993')
  await page.setViewportSize({ width: 390, height: 870 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
  await page.getByLabel('搜索原料或产物').fill('无匹配')
  await expect(page.locator('.recipe-history .empty')).toContainText('没有匹配')
  await page.getByLabel('搜索原料或产物').fill('铜矿')
  await page.locator('.run').first().click()
  await page.getByRole('button', { name: '查看机器', exact: true }).click()
  await expect(page.locator('.detail-hero h2')).toContainText(fleet[2].name)
})
