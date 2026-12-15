import { afterEach, describe, expect, it, vi } from 'vitest'
import { clearApiCache, fetchFleet } from '../src/api'

const path = '/api/v1/fleet'
const catalog = [{ machineId: 'a', name: '组装机' }, { machineId: 'b', name: '离心机' }]
const running = { availability: 'LOADED', activity: 'RUNNING', observedAt: 10, progress: 40, recipeSummary: '铁粉' }
const idle = { availability: 'LOADED', activity: 'IDLE', observedAt: 20 }
const page = {
  catalogVersion: 'v1', snapshotVersion: 's1', offset: 0, total: 2,
  overview: { discovered: 2, loaded: 2, running: 1, faulted: 0, updatedAt: 20 },
  catalog, states: [running, idle],
}
const first = { ...page, catalog: [catalog[0]], states: [running], nextCursor: 's1.1' }
const last = { ...page, catalog: [catalog[1]], states: [idle], offset: 1 }

function responses(...queue: (Response | object | null)[]) {
  const fetch = vi.fn(async (_url: string, _options: RequestInit) => {
    const next = queue.shift()
    if (next === undefined) throw new Error('意外的额外请求')
    return next instanceof Response ? next : Response.json(next)
  })
  vi.stubGlobal('fetch', fetch)
  return fetch
}

describe('机器目录和实时快照', () => {
  afterEach(() => {
    clearApiCache()
    vi.unstubAllGlobals()
  })

  it('逐页拼接目录和实时状态，同版本复用目录但移除已消失的实时字段，换版按新顺序对齐', async () => {
    const fetch = responses(first, last,
      { ...first, catalog: undefined, snapshotVersion: 's2', states: [idle], nextCursor: 's2.1' },
      { ...last, catalog: undefined, snapshotVersion: 's2', states: [running] },
      { ...page, catalogVersion: 'v2', snapshotVersion: 's3', catalog: [catalog[1], catalog[0]] },
      { ...page, catalogVersion: 'v2', snapshotVersion: 's4', catalog: undefined, states: [idle, running] })
    const original = await fetchFleet()
    expect((await fetchFleet())?.machines).toEqual([{ ...catalog[0], ...idle }, { ...catalog[1], ...running }])
    expect(original).toEqual({
      machines: [{ ...catalog[0], ...running }, { ...catalog[1], ...idle }], overview: page.overview,
    })
    expect((await fetchFleet())?.machines).toEqual([{ ...catalog[1], ...running }, { ...catalog[0], ...idle }])
    expect((await fetchFleet())?.machines).toEqual([{ ...catalog[1], ...idle }, { ...catalog[0], ...running }])
    expect(fetch.mock.calls.map(([url]) => url)).toEqual([
      path, path + '?cursor=s1.1', path + '?catalog=v1', path + '?catalog=v1&cursor=s2.1',
      path + '?catalog=v1', path + '?catalog=v2',
    ])
  })

  it('首页 304 时复用已完成的整批对象，不请求其他页', async () => {
    const fetch = responses(page,
      Response.json({ ...first, catalog: undefined, snapshotVersion: 's2', nextCursor: 's2.1' },
        { headers: { ETag: '"s2"' } }),
      { ...last, catalog: undefined, snapshotVersion: 's2' },
      new Response(null, { status: 304 }))
    await fetchFleet()
    const previous = await fetchFleet()
    const unchanged = await fetchFleet()
    expect(unchanged?.machines).toBe(previous?.machines)
    expect(unchanged?.machines).toHaveLength(2)
    expect(fetch).toHaveBeenCalledTimes(4)
    expect(new Headers(fetch.mock.calls[3][1].headers).get('If-None-Match')).toBe('"s2"')
  })

  it('翻页过期时只从头重试一次，不混入旧页或复用旧游标', async () => {
    const expired = () => Response.json({ code: 'snapshot_expired' }, { status: 409 })
    const fetch = responses(page,
      { ...first, catalog: undefined, snapshotVersion: 's2', nextCursor: 's2.1' }, expired(),
      { ...page, catalogVersion: 'v3', snapshotVersion: 's3', states: [idle, running] },
      expired(), expired())
    await fetchFleet()
    expect((await fetchFleet())?.machines).toEqual([{ ...catalog[0], ...idle }, { ...catalog[1], ...running }])
    await expect(fetchFleet()).rejects.toMatchObject({ status: 409, code: 'snapshot_expired' })
    expect(fetch.mock.calls.map(([url]) => url)).toEqual([
      path, path + '?catalog=v1', path + '?catalog=v1&cursor=s2.1', path, path + '?catalog=v3', path,
    ])
  })

  it.each([
    ['空响应', null],
    ['目录非数组', { ...page, catalog: { ...catalog, length: 2 } }],
    ['目录缺项', { ...page, catalog: [catalog[0]] }],
    ['状态不完整', { ...page, states: [idle, { ...running, observedAt: null }] }],
    ['总数超限', { ...page, total: 32769 }],
    ['缺少尾页', { ...first, nextCursor: undefined }],
    ['空页仍有游标', { ...first, states: [], catalog: [] }],
  ])('拒绝无效快照（%s）', async (_, invalid) => {
    responses(invalid)
    await expect(fetchFleet()).rejects.toMatchObject({ status: 502 })
  })

  it.each([
    ['偏移量错误', { offset: 0 }],
    ['快照变化', { snapshotVersion: 's3' }],
    ['目录变化', { catalogVersion: 'v3' }],
    ['总数变化', { total: 3 }],
  ])('拒绝不匹配的尾页（%s），保留上次完整目录', async (_, changes) => {
    responses(page,
      { ...first, catalogVersion: 'v2', snapshotVersion: 's2', catalog: [catalog[1]], nextCursor: 's2.1' },
      { ...last, catalogVersion: 'v2', snapshotVersion: 's2', ...changes },
      { ...page, catalog: undefined, snapshotVersion: 's4' })
    await fetchFleet()
    await expect(fetchFleet()).rejects.toMatchObject({ status: 502 })
    expect((await fetchFleet())?.machines).toEqual([{ ...catalog[0], ...running }, { ...catalog[1], ...idle }])
  })

  it('相同目录版本不可缩短目录', async () => {
    responses(page, { ...page, catalog: undefined, snapshotVersion: 's2', total: 1, states: [idle] })
    await fetchFleet()
    await expect(fetchFleet()).rejects.toMatchObject({ status: 502 })
  })

  it('只有首次访问的 404 切换到旧接口，清空缓存后重新探测', async () => {
    const fetch = responses(new Response(null, { status: 503 }), new Response(null, { status: 404 }), page,
      new Response(null, { status: 404 }))
    await expect(fetchFleet()).rejects.toMatchObject({ status: 503 })
    expect(await fetchFleet()).toBeNull()
    expect(await fetchFleet()).toBeNull()
    expect(fetch).toHaveBeenCalledTimes(2)
    clearApiCache()
    expect((await fetchFleet())?.machines).toHaveLength(2)
    await expect(fetchFleet()).rejects.toMatchObject({ status: 404 })
  })

  it('清空缓存前的迟到 404 不会将新会话切到旧接口', async () => {
    responses(new Response(null, { status: 404 }), page)
    const pending = fetchFleet()
    clearApiCache()
    await pending
    expect((await fetchFleet())?.machines).toHaveLength(2)
  })

  it('取消翻页会中止请求，不会用半份数据替换已完成的目录', async () => {
    const controller = new AbortController()
    const fetch = responses({ ...page, catalog: undefined, snapshotVersion: 's3' })
      .mockResolvedValueOnce(Response.json(page))
      .mockResolvedValueOnce(Response.json({ ...first, catalogVersion: 'v2', snapshotVersion: 's2', nextCursor: 's2.1' }))
      .mockImplementationOnce(async (_, options) => {
        controller.abort()
        options.signal!.throwIfAborted()
        throw new Error('请求没有被取消')
      })
    await fetchFleet()
    await expect(fetchFleet(controller.signal)).rejects.toMatchObject({ name: 'AbortError' })
    expect((await fetchFleet())?.machines).toHaveLength(2)
    expect(fetch.mock.calls[3][0]).toBe(path + '?catalog=v1')
  })
})
