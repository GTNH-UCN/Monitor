import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, clearApiCache, request } from '../src/api'

describe('api request ETag cache and Cloudflare Access handling', () => {
  afterEach(() => {
    clearApiCache()
    vi.unstubAllGlobals()
  })

  it('sends If-None-Match and reuses cached JSON on 304 Not Modified', async () => {
    let calls = 0
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
      calls++
      const headers = new Headers(init?.headers)
      if (calls === 1) {
        expect(headers.get('If-None-Match')).toBeNull()
        return new Response(JSON.stringify({ discovered: 12 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json', ETag: 'W/"abc123"' },
        })
      }
      expect(headers.get('If-None-Match')).toBe('W/"abc123"')
      return new Response(null, { status: 304 })
    }))

    const first = await request<{ discovered: number }>('/overview')
    const second = await request<{ discovered: number }>('/overview')
    expect(first).toEqual({ discovered: 12 })
    expect(second).toEqual({ discovered: 12 })

    clearApiCache()
    calls = 0
    const third = await request<{ discovered: number }>('/overview')
    expect(third).toEqual({ discovered: 12 })
  })

  it('throws access_expired when Cloudflare Access returns HTML login page or redirects', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('<html><body>Cloudflare Access</body></html>', {
      status: 200,
      headers: { 'Content-Type': 'text/html; charset=utf-8' },
    })))

    await expect(request('/overview')).rejects.toSatisfy((err: unknown) =>
      err instanceof ApiError && err.status === 401 && err.code === 'access_expired',
    )
  })
})
