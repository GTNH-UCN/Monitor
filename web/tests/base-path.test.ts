import { afterEach, expect, test, vi } from 'vitest'
import { request } from '../src/api'
import { resourceIcon } from '../src/display'

afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

test.each(['/', '/monitor/'])('监控 API 和后端图标跟随站点路径 %s', async base => {
  vi.stubEnv('BASE_URL', base)
  const fetch = vi.fn(async () => Response.json({}))
  vi.stubGlobal('fetch', fetch)

  await request('/overview')
  expect(fetch).toHaveBeenCalledWith(base + 'api/v1/overview', expect.anything())
  expect(resourceIcon({ iconUrl: '/api/v1/resources/machine' })).toBe(base + 'api/v1/resources/machine')
  expect(resourceIcon({ iconUrl: '//example.invalid/icon' })).toBeUndefined()
})
