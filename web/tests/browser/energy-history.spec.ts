import { expect, test, type Page, type Route } from '@playwright/test'

function data(query: URLSearchParams) {
  const from = Number(query.get('from')), to = Number(query.get('to'))
  const bucketMs = to - from > 3600_000 ? 60_000 : 10_000
  const count = Math.ceil((to - from) / bucketMs)
  const types = query.get('groupBy') === 'type'
  const names = types
    ? ['电力高炉','工业研磨机','化学反应釜','大型化学反应釜','组装机','电路组装机','电解机','离心机','压缩机','板材切割机']
    : ['IV','EV','LuV','HV','MV','LV']
  const series = names.map((name, i) => ({
    name, key:types ? 'meta:' + i : String([5,4,6,3,2,1][i]),
    eu:Array.from({length:count}, (_, j) => j === 4 ? null :
      String(Math.floor(7.5e6 * (1 + .3 * Math.sin(j / 12 + i) + .1 * Math.cos(j / 3 + i)) / (i + 1)))),
  }))
  const buckets = series[0].eu.map((_,i) => ({
    startedAt:from + i * bucketMs, ticks:i === 4 ? 0 : 200, partial:i === 6,
    eu:i === 4 ? undefined : String(series.reduce((sum,row) => sum + Number(row.eu[i]), 0)),
  }))
  const ranking = series.map(row => ({key:row.key,name:row.name,totalEu:String(row.eu.reduce((sum,eu) => sum+Number(eu),0))}))
  const totalEu = ranking.reduce((sum,row) => sum+Number(row.totalEu),0)
  if (series.length > 8) {
    const others = series.splice(8)
    series.push({key:'__other__',name:'其他',eu:buckets.map((b,i) => b.ticks ? String(others.reduce((s,row) => s+Number(row.eu[i]),0)) : null)})
  }
  return { from, to, availableFrom:from, availableTo:to, bucketMs, buckets, series, ranking,
    totalEu:String(totalEu), averageEut:totalEu/((count-1)*200), peakEut:130000, peakAt:from }
}

async function open(page:Page, respond:(route:Route,query:URLSearchParams)=>Promise<void>, flow=false) {
  await page.route('**/api/v1/**', route => {
    const url = new URL(route.request().url())
    switch (url.pathname.slice('/api/v1'.length)) {
      case '/fleet': return route.fulfill({status:404, json:{}})
      case '/auth/me': return route.fulfill({status:401, json:{}})
      case '/machines': return route.fulfill({json:{items:[]}})
      case '/overview': return route.fulfill({json:{discovered:0,loaded:0,running:0,faulted:0,updatedAt:Date.now()}})
      case '/hidden': return route.fulfill({json:{globalModels:[],personal:[]}})
      case '/statistics': return route.fulfill({json:{days:[],machineRanks:[]}})
      case '/statistics/energy': return respond(route, url.searchParams)
      default: return route.fulfill({json:[]})
    }
  })
  await page.goto('/')
  await page.getByRole('button', {name:flow ? '能耗流向' : '历史与统计',exact:true}).click()
  await page.getByRole('button', {name:'用电统计',exact:true}).click()
  return page.locator('.energy-history')
}

test('指标切换复用同一份数据，电压与机器类型可交叉筛选、搜索及返回', async ({page}) => {
  const queries: URLSearchParams[] = []
  const view = await open(page, async (route, query) => {
    queries.push(query)
    await route.fulfill({json:data(query)})
  },true)
  await expect(view.locator('canvas').first()).toBeVisible()
  await expect(view).toContainText('每 10 秒一格')
  await expect(view).toContainText('1 格采集缺口')
  await expect(view).toContainText('1 格数据不完整')
  const press = (name:string) => view.getByRole('button',{name,exact:true}).click()
  await press('用电量')
  await expect(view.getByRole('img',{name:'用电量趋势'})).toBeVisible()
  await page.screenshot({path:test.info().outputPath('bars.png'),fullPage:true})
  await press('占比')
  await expect(view.getByRole('img',{name:'用电量占比趋势'})).toBeVisible()
  expect(queries).toHaveLength(1)
  await view.locator('[data-row="5"]').click()
  await expect(view.locator('.energy-rank')).toContainText('其他')
  expect(queries.at(-1)?.get('groupBy')).toBe('type')
  expect(queries.at(-1)?.get('voltageTier')).toBe('5')
  await page.screenshot({path:test.info().outputPath('types.png'),fullPage:true})
  await press('全部分类')
  await view.getByRole('searchbox').fill('bcqgj')
  const machine = view.locator('[data-row="meta:9"]')
  await expect(machine).toContainText('板材切割机')
  await machine.click()
  await expect(view.locator('.trail')).toContainText('板材切割机')
  await expect.poll(() => queries.at(-1)?.get('machineTypeKey')).toBe('meta:9')
  await press('全部')
  await expect(view.locator('[data-row="5"]')).toBeVisible()
  expect(queries.at(-1)?.has('machineTypeKey')).toBeFalsy()
  await press('按机器类型')
  await expect(view.locator('[data-row="meta:1"]')).toBeVisible()
  await view.locator('[data-row="meta:1"]').click()
  await expect(view.locator('[data-row="5"]')).toBeVisible()
  expect(queries.at(-1)?.get('machineTypeKey')).toBe('meta:1')
})

test('悬停、拖动缩放、恢复、自定义区间及移动端主题', async ({page}) => {
  const queries: URLSearchParams[] = []
  const view = await open(page, async (route, query) => {
    queries.push(query)
    await route.fulfill({json:data(query)})
  })
  const plot = view.locator('.plot')
  await expect(plot).toBeVisible()
  await page.screenshot({path:test.info().outputPath('power.png'),fullPage:true})
  await plot.hover({position:{x:90,y:140}})
  await expect(view.getByRole('tooltip')).toContainText('合计')
  await page.screenshot({path:test.info().outputPath('tooltip.png'),fullPage:true})
  await page.mouse.down()
  const box = (await plot.boundingBox())!
  await page.mouse.move(box.x+260,box.y+150)
  await page.mouse.up()
  await expect(view.getByRole('button',{name:'恢复范围'})).toBeVisible()
  await expect.poll(() => queries.length).toBe(2)
  expect(Number(queries[1].get('to')) - Number(queries[1].get('from'))).toBeLessThan(3600_000)
  await view.getByRole('button',{name:'恢复范围'}).click()
  await expect.poll(() => queries.length).toBe(3)
  await view.getByRole('button',{name:'自定义'}).click()
  await view.getByLabel('开始时间').fill('2025-01-01T00:00')
  await view.getByLabel('结束时间').fill('2025-02-01T00:00')
  await expect(view.getByRole('button',{name:'应用'})).toBeDisabled()
  await view.getByLabel('结束时间').fill('2025-01-02T00:00')
  await view.getByRole('button',{name:'应用'}).click()
  await expect(view).toContainText('每 1 分钟一格')
  await page.getByTitle('切换浅色主题').click()
  for (const width of [1440,1280,768,390]) {
    await page.setViewportSize({width,height:900})
    await expect.poll(() => page.evaluate(()=>document.documentElement.scrollWidth)).toBe(width)
    await expect(view.locator('.energy-rank')).toBeVisible()
  }
  await view.getByRole('button',{name:'用电量',exact:true}).click()
  await expect(view.getByRole('img',{name:'用电量趋势'})).toBeVisible()
  await page.screenshot({path:test.info().outputPath('mobile.png'),fullPage:true})
})

test('请求失败可以重试，升级前的空数据有说明', async ({page}) => {
  let first = true
  const view = await open(page, async (route) => {
    if (first) {
      first = false
      return route.fulfill({status:503,json:{message:'历史查询繁忙'}})
    }
    return route.fulfill({json:{from:1,to:10001,bucketMs:10000,buckets:[],series:[],ranking:[],totalEu:'0'}})
  })
  await expect(view.getByRole('alert')).toContainText('历史查询繁忙')
  await view.getByRole('button',{name:'重试'}).click()
  await expect(view).toContainText('尚未采集到用电数据')
})

test('时间滑块请求所选区间，快速切换时旧响应不会覆盖当前图表', async ({page}) => {
  await page.setViewportSize({width:1280,height:900})
  const queries:URLSearchParams[] = []
  const view = await open(page, async (route,query) => {
    queries.push(query)
    if (query.get('groupBy') === 'type') await new Promise(resolve => setTimeout(resolve, 250))
    await route.fulfill({json:data(query)})
  })
  const canvas = view.locator('.canvas')
  await expect(canvas.locator('canvas').first()).toBeVisible()
  const box = (await canvas.boundingBox())!
  await page.mouse.move(box.x+61, box.y+box.height-16)
  await page.mouse.down()
  await page.mouse.move(box.x+400, box.y+box.height-16,{steps:6})
  // 同一轮事件中切换指标，防止慢机器上等待按钮可操作超过原来的缩放延时。
  await view.getByRole('button',{name:'用电量',exact:true}).evaluate((button: HTMLButtonElement) => {
    window.addEventListener('mouseup', () => button.click(), {once:true})
  })
  await page.mouse.up()
  await expect(view.getByRole('img',{name:'用电量趋势'})).toBeVisible()
  await expect(view.getByRole('button',{name:'恢复范围'})).toBeVisible()
  await expect.poll(()=>queries.length).toBe(2)
  expect(Number(queries[1].get('from'))).toBeGreaterThan(Number(queries[0].get('from')))
  await view.getByRole('button',{name:'按机器类型'}).click()
  await expect.poll(()=>queries.length).toBe(3)
  await view.getByRole('button',{name:'按电压等级'}).click()
  await expect.poll(()=>queries.length).toBe(4)
  await expect(view.locator('[data-row="5"]')).toBeVisible()
  await expect(view.locator('[data-row="meta:1"]')).toHaveCount(0)
})

test('切分请求未完成时连按回车不会复用旧分类，分类无读数与采集缺口分开显示', async ({page}) => {
  const queries: URLSearchParams[] = []
  let release!: () => void
  const wait = new Promise<void>(resolve => { release = resolve })
  const view = await open(page, async (route, query) => {
    queries.push(query)
    const report = data(query)
    if (query.has('machineTypeKey')) {
      await wait
      Object.assign(report.buckets.at(-1)!, {ticks:0,eu:null,noMatch:true})
      for (const row of report.series) row.eu[row.eu.length-1] = null
    }
    await route.fulfill({json:report})
  })
  await expect(view.locator('[data-row="5"]')).toBeVisible()
  await view.getByRole('button',{name:'按机器类型'}).click()
  try {
    await view.locator('[data-row="meta:1"]').press('Enter')
    await expect.poll(() => queries.length).toBe(3)
    await page.keyboard.press('Enter')
  } finally { release() }
  await expect(view.locator('[data-row="5"]')).toBeVisible()
  expect(queries).toHaveLength(3)
  expect(queries[2].get('machineTypeKey')).toBe('meta:1')
  expect(queries[2].has('voltageTier')).toBeFalsy()
  await expect(view).toContainText('1 格采集缺口')
  await expect(view).toContainText('所选分类有 1 格无读数')
  await view.locator('.plot').press('ArrowRight')
  await expect(view.getByRole('tooltip')).toContainText('所选分类无读数')
})

test.describe('触屏', () => {
  test.use({hasTouch:true,viewport:{width:390,height:850}})
  test('轻点显示读数、不误触分类', async ({page}) => {
    const view = await open(page, (route,query)=>route.fulfill({json:data(query)}))
    await view.locator('.plot').tap({position:{x:100,y:200}})
    await expect(view.getByRole('tooltip')).toContainText('合计')
    await expect(view.locator('.trail')).toHaveCount(0)
  })
})
