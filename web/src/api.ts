export class ApiError extends Error {
  constructor(readonly status: number, message: string, readonly code = '') {
    super(message)
  }
}

export interface User {
  accountId: string
  username: string
  playerId?: string | null
  playerName?: string | null
  qqBound?: boolean
  qqBotEnabled?: boolean
  role: 'viewer' | 'admin'
  csrfToken: string
}

export interface Page<T> {
  items: T[]
  nextCursor?: string
  total?: number
}

export type IconPack = 'vanilla' | 'modernity'

interface DisplayIcon {
  icon?: string
  iconUrl?: string
  icons?: Partial<Record<IconPack, string>>
}

export interface Resource extends DisplayIcon {
  displayName?: string
  name?: string
  registryId?: string
  identifier?: string
  quantity?: string | number
  amount?: string | number
  chance?: number
  type?: string
  kind?: string
  unit?: string
}

export interface Recipe {
  name?: string
  inputs?: Resource[]
  outputs?: Resource[]
  itemInputs?: Resource[]
  itemOutputs?: Resource[]
  fluidInputs?: Resource[]
  fluidOutputs?: Resource[]
  duration?: number
  durationTicks?: number
  energyPerTick?: string | number
  eut?: string | number
  parallel?: number
  source?: string
}

export interface Machine extends DisplayIcon {
  machineId: string
  worldId?: string
  dimension: number
  x: number
  y: number
  z: number
  metaId?: number
  modelKey?: string
  machineTypeKey?: string
  machineTypeName?: string
  consumptionPerTick?: string | null
  name: string
  machineClass?: string
  alias?: string
  groupId?: string | null
  notes?: string
  remark?: string
  availability: string
  activity: string
  enabled?: boolean | null
  formed?: boolean | null
  energyKind: string
  voltageTier?: number | null
  energyPerTick?: number | string | null
  progress?: number
  maxProgress?: number
  observedAt: number
  runSequence?: number
  removedAt?: number | null
  recipe?: Recipe | null
  pendingOutputs?: Resource[]
  recipeSummary?: string
  hasRecipe?: boolean
  dataQuality?: string
  display?: DisplayIcon & { name?: string }
  faultKind?: string
}

export interface TeleportDestination { dimension: number; x: number; y: number; z: number }

export interface PlayerLocation {
  dimension: number
  x: number
  y: number
  z: number
  observedAt: number
}

export interface Fault {
  id?: string | number
  incidentId?: string | number
  machineId: string
  machineName?: string
  name?: string
  dimension?: number
  x?: number
  y?: number
  z?: number
  groupId?: string | number
  groupName?: string
  faultKind?: string
  kind?: string
  gtReason?: string
  startedAt: number
  baseline?: boolean
  endedAt?: number | null
  endChange?: string
  acknowledgedAt?: number | null
  acknowledgedBy?: string | null
  silenced?: boolean
  availability?: string
  machinePresent?: boolean
  notification?: string
  deliveries?: Delivery[]
}

export interface Delivery {
  id: number
  target: string
  kind: string
  status: string
  platformCode?: string
  traceId?: string
  attemptedAt?: number
}

export interface Group { id: string | number; name: string }

export interface GlobalHiddenModel {
  modelKey: string
  displayName?: string | null
  createdAt?: number
}

export interface UserHiddenMachine {
  id: number
  scope: 'MACHINE' | 'MODEL'
  targetKey: string
  label?: string | null
  createdAt?: number
}

export interface HiddenConfig {
  globalModels: GlobalHiddenModel[]
  personal: UserHiddenMachine[]
}

export type AlertRuleType = 'STOPPED_RUNNING' | 'CHUNK_UNLOADED' | 'PROLONGED_IDLE' | 'LOW_ENERGY_DRAW' | 'MACHINE_REMOVED'
export type AlertRecipientScope = 'SELF' | 'ALL'
export type AlertQqMode = 'PREFER_PRIVATE' | 'PRIVATE_ONLY' | 'GROUP_ONLY' | 'INHERIT'
export type AlertCategory = 'NOTICE' | 'FAULT'

export interface AlertRuleTarget {
  targetKey: string
  targetLabel?: string | null
}

export interface AlertRule {
  id: number
  name: string
  scope: 'MACHINE' | 'MODEL'
  targetKey: string
  targetLabel?: string | null
  targets?: AlertRuleTarget[]
  ruleType: AlertRuleType
  graceSeconds: number
  threshold?: number | null
  enabled: boolean
  notifyQq: boolean
  notifyGame: boolean
  recipientScope: AlertRecipientScope
  qqMode: AlertQqMode
  category: AlertCategory
  oneShot: boolean
  creatorName: string
  canMakePersonal: boolean
  updatedAt?: number
}

export interface QuickAlertRequest {
  machineId: string
  ruleType: AlertRuleType
  threshold?: number
}
export interface ChartPoint {
  id?: number
  observedAt?: number
  startedAt?: number
  at?: number
  activity?: string
  availability?: string
  enabled?: boolean | null
  formed?: boolean | null
  energyKind?: string
  recipeId?: string | null
  groupId?: number | null
  groupName?: string | null
  runningMs?: number
  observedMs?: number
  energyPerTick?: number | string
  avgProgress?: number
  faults?: number
  faultCount?: number
  day?: string
}

export interface History {
  events?: ChartPoint[]
  buckets?: ChartPoint[]
  gaps?: { from?: number; to?: number; fromAt?: number; toAt?: number; reason?: string }[]
  coverage?: { from?: number; to?: number; actualFrom?: number; actualTo?: number; gapsTruncated?: boolean;
    bucketsTruncated?: boolean; targetDays?: number; bucketMinutes?: number; degraded?: boolean }
  nextCursor?: string
}

export interface Overview {
  discovered: number
  loaded: number
  unloaded?: number
  running: number
  faulted: number
  updatedAt: number
}

const ETAG_CACHE_MAX = 64
const CACHE_BYTES = 8 * 1024 * 1024
const etagCache = new Map<string, { etag: string; data: unknown; bytes: number }>()
let retainedBytes = 0
function forget(path: string) {
  const previous = etagCache.get(path)
  if (previous) {
    retainedBytes -= previous.bytes
    etagCache.delete(path)
  }
}
let cacheEpoch = 0
let accessExpiredListener: (() => void) | null = null

export function clearApiCache() {
  cacheEpoch++
  etagCache.clear()
  retainedBytes = 0
  fleet = undefined
  legacy = false
}

export function isUnauthorized(ex: unknown): boolean {
  return ex instanceof ApiError && ex.status === 401 && ex.code !== 'access_expired'
}

export function isAccessExpired(ex: unknown): boolean {
  return ex instanceof ApiError && ex.code === 'access_expired'
}

export function setAccessExpiredHandler(handler: (() => void) | null) {
  accessExpiredListener = handler
}

export async function request<T>(path: string, method = 'GET', csrf?: string, body?: unknown, signal?: AbortSignal): Promise<T> {
  const isGet = method === 'GET'
  const epoch = cacheEpoch
  const headers = new Headers({ Accept: 'application/json' })
  const cached = isGet ? etagCache.get(path) : undefined
  if (cached) headers.set('If-None-Match', cached.etag)
  if (csrf) headers.set('X-CSRF-Token', csrf)
  if (body !== undefined) headers.set('Content-Type', 'application/json')
  const response = await fetch(import.meta.env.BASE_URL + 'api/v1' + path, {
    method, headers, credentials: 'same-origin', cache: 'no-store', redirect: 'manual',
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(10000)]) : AbortSignal.timeout(10000),
  })
  const contentType = (response.headers.get('content-type') ?? '').toLowerCase()
  const isRedirect = response.type === 'opaqueredirect'
    || response.redirected
    || (response.status >= 300 && response.status < 400 && response.status !== 304)
  const isLoginHtml = contentType.includes('text/html') && (response.ok || response.status === 401 || response.status === 403)
  if (isRedirect || isLoginHtml) {
    accessExpiredListener?.()
    throw new ApiError(401, '外层访问授权已过期，请刷新页面重新完成验证。', 'access_expired')
  }
  if (response.status === 304) {
    if (cached !== undefined) {
      if (epoch === cacheEpoch && etagCache.get(path) === cached) {
        etagCache.delete(path)
        etagCache.set(path, cached)
      }
      return cached.data as T
    }
    throw new ApiError(304, '缓存状态异常，请刷新重试', 'cache_miss')
  }
  if (response.status === 204) return undefined as T
  const text = await response.text()
  signal?.throwIfAborted()
  let value
  try {
    value = JSON.parse(text)
  } catch (error) {
    if (response.ok) throw new ApiError(502, '暂时无法连接监控服务', 'invalid_response')
    if (!(error instanceof SyntaxError)) throw error
  }
  if (!response.ok) {
    if (isGet && epoch === cacheEpoch && [401,403,404].includes(response.status)) forget(path)
    throw new ApiError(response.status, value?.message ?? '暂时无法连接监控服务', value?.code)
  }
  if (isGet && epoch === cacheEpoch) {
    const etag = response.headers.get('etag')
    forget(path)
    // 以未压缩文本的 UTF-16 上限估算，游标页不会再次使用，避免占用缓存。
    const bytes = text.length * 2
    if (etag && bytes <= CACHE_BYTES && !path.includes('cursor=')) {
      retainedBytes += bytes
      etagCache.set(path, { etag, data: value, bytes })
      while (etagCache.size > ETAG_CACHE_MAX || retainedBytes > CACHE_BYTES) {
        forget(etagCache.keys().next().value!)
      }
    }
  }
  return value as T
}

export function items<T>(value: Page<T> | T[] | null | undefined): T[] {
  if (Array.isArray(value)) return value
  return Array.isArray(value?.items) ? value.items : []
}

export function message(error: unknown): string {
  return error instanceof ApiError ? error.message : '暂时无法连接监控服务'
}

interface FleetPage {
  catalogVersion: string
  snapshotVersion: string
  offset: number
  total: number
  overview: Overview
  catalog?: Machine[]
  states: Partial<Machine>[]
  nextCursor?: string
}

let fleet: { version: string; catalog: Machine[]; machines: Machine[]; snapshot: string } | undefined
let legacy = false

/** 全部页来自同一快照后才切换目录，防止重排把实时状态配给另一台机器。 */
export async function fetchFleet(signal?: AbortSignal) {
  if (legacy) return null
  const epoch = cacheEpoch
  const previous = fleet
  for (let attempt = 0; ; attempt++) {
    const query = new URLSearchParams()
    if (previous && !attempt) query.set('catalog', previous.version)
    const machines: Machine[] = []
    const catalog: Machine[] = []
    let first: FleetPage | undefined
    try {
      while (true) {
        const page: FleetPage = await request('/fleet' + (query.size ? '?' + query : ''), 'GET', undefined, undefined, signal)
        first ??= page
        const reuse = previous && page?.catalogVersion === previous.version
        if (!page || !page.catalogVersion || !page.snapshotVersion || page.offset !== machines.length ||
          page.snapshotVersion !== first.snapshotVersion || page.catalogVersion !== first.catalogVersion ||
          page.total !== first.total || !Number.isInteger(page.total) || page.total < 0 || page.total > 32768 ||
          !Array.isArray(page.states) || page.states.length > 1000 || !page.overview ||
          (reuse ? previous.catalog.length !== page.total : !Array.isArray(page.catalog) || page.catalog.length !== page.states.length)) {
          throw new ApiError(502, '机器快照格式异常', 'invalid_response')
        }
        if (previous && page.snapshotVersion === previous.snapshot && reuse) {
          return { machines: previous.machines, overview: page.overview }
        }
        for (let i = 0; i < page.states.length; i++) {
          const entry = reuse ? previous.catalog[machines.length] : page.catalog![i]
          const state = page.states[i]
          if (!entry?.machineId || !state?.availability || !state.activity || !Number.isFinite(state.observedAt)) {
            throw new ApiError(502, '机器状态或目录不完整', 'invalid_response')
          }
          catalog.push(entry)
          machines.push({ ...entry, ...state })
        }
        if (!page.nextCursor) break
        if (!page.states.length || machines.length >= page.total) throw new ApiError(502, '机器分页范围异常')
        query.set('cursor', page.nextCursor)
      }
      if (machines.length !== first.total) throw new ApiError(502, '机器快照缺少分页')
      if (epoch === cacheEpoch && !signal?.aborted) {
        fleet = { version: first.catalogVersion, snapshot: first.snapshotVersion, catalog, machines }
      }
      return { machines, overview: first.overview }
    } catch (error) {
      if (error instanceof ApiError) {
        if (!first && !previous && error.status === 404) {
          if (epoch === cacheEpoch) legacy = true
          return null
        }
        if (!attempt && error.code === 'snapshot_expired') continue
      }
      throw error
    }
  }
}
