import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  ApiError, clearApiCache, isAccessExpired, isUnauthorized, request, setAccessExpiredHandler,
} from '../src/api'

describe('api request ETag cache and Cloudflare Access handling', () => {
  afterEach(() => {
    setAccessExpiredHandler(null)
    clearApiCache()
    vi.unstubAllGlobals()
  })

  it('sends If-None-Match, reuses cached JSON on 304, and evicts stale ETag on non-ETag 200', async () => {
    let calls = 0
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
      calls++
      expect(init?.redirect).toBe('manual')
      const headers = new Headers(init?.headers)
      if (calls === 1) {
        expect(headers.get('If-None-Match')).toBeNull()
        return new Response(JSON.stringify({ discovered: 12 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json', ETag: 'W/"abc123"' },
        })
      }
      if (calls === 2) {
        expect(headers.get('If-None-Match')).toBe('W/"abc123"')
        return new Response(null, { status: 304 })
      }
      if (calls === 3) {
        expect(headers.get('If-None-Match')).toBe('W/"abc123"')
        return new Response(JSON.stringify({ discovered: 15 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        })
      }
      expect(headers.get('If-None-Match')).toBeNull()
      return new Response(JSON.stringify({ discovered: 16 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    }))

    expect(await request<{ discovered: number }>('/overview')).toEqual({ discovered: 12 })
    expect(await request<{ discovered: number }>('/overview')).toEqual({ discovered: 12 })
    expect(await request<{ discovered: number }>('/overview')).toEqual({ discovered: 15 })
    expect(await request<{ discovered: number }>('/overview')).toEqual({ discovered: 16 })
  })

  it('prevents in-flight GET from repopulating cache after clearApiCache()', async () => {
    let resolveFirst!: (res: Response) => void
    let call = 0
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
      call++
      if (call === 1) {
        return await new Promise<Response>(resolve => { resolveFirst = resolve })
      }
      const headers = new Headers(init?.headers)
      expect(headers.get('If-None-Match')).toBeNull()
      return new Response(JSON.stringify({ ok: 2 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    }))

    const pending = request<{ ok: number }>('/groups')
    clearApiCache()
    resolveFirst(new Response(JSON.stringify({ ok: 1 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json', ETag: 'W/"stale"' },
    }))
    await pending
    expect(await request<{ ok: number }>('/groups')).toEqual({ ok: 2 })
  })

  it('does not cache an ETag from an unreadable success body', async () => {
    const fetch = vi.fn(async (_url: string, init?: RequestInit) => {
      expect(new Headers(init?.headers).get('If-None-Match')).toBeNull()
      return new Response(JSON.stringify({ discovered: 3 }), {
        headers: { 'Content-Type': 'application/json', ETag: 'W/"same"' },
      })
    }).mockResolvedValueOnce(new Response('{"discovered":', {
      headers: { 'Content-Type': 'application/json', ETag: 'W/"same"' },
    }))
    vi.stubGlobal('fetch', fetch)
    await expect(request('/overview')).rejects.toMatchObject({ code: 'invalid_response' })
    await expect(request('/overview')).resolves.toEqual({ discovered: 3 })
  })

  it('throws access_expired on 302/opaqueredirect or HTML login page without triggering app unauthorized', async () => {
    const onExpired = vi.fn()
    setAccessExpiredHandler(onExpired)

    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, {
      status: 302,
      headers: { Location: 'https://team.cloudflareaccess.com/cdn-cgi/access/login' },
    })))
    await expect(request('/overview')).rejects.toSatisfy((err: unknown) =>
      isAccessExpired(err) && !isUnauthorized(err),
    )
    expect(onExpired).toHaveBeenCalledTimes(1)

    vi.stubGlobal('fetch', vi.fn(async () => new Response('<html><body>Cloudflare Access</body></html>', {
      status: 200,
      headers: { 'Content-Type': 'Text/HTML; charset=utf-8' },
    })))
    await expect(request('/overview')).rejects.toSatisfy((err: unknown) =>
      err instanceof ApiError && err.status === 401 && isAccessExpired(err) && !isUnauthorized(err),
    )
    expect(onExpired).toHaveBeenCalledTimes(2)
    expect(isUnauthorized(new ApiError(401, '请先登录', 'login_required'))).toBe(true)
  })

  it('recovers after an HTML gateway error without marking Access as expired', async () => {
    const onExpired = vi.fn()
    setAccessExpiredHandler(onExpired)
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response('<html><body>Bad Gateway</body></html>', {
        status: 502, headers: { 'Content-Type': 'text/html; charset=utf-8' },
      }))
      .mockResolvedValueOnce(Response.json({ discovered: 2 })))

    await expect(request('/overview')).rejects.toMatchObject({ status: 502, code: '' })
    await expect(request('/overview')).resolves.toEqual({ discovered: 2 })
    expect(onExpired).not.toHaveBeenCalled()
  })
})
