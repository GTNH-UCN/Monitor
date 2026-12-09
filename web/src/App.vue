<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, items, message, request, type Fault, type Group, type History, type IconPack, type Machine,
  type Overview, type Page, type User } from './api'
import { coordinates, deliveryName, dimensionName, duration, faultId, faultName, lightSurface, lower, machineName, machineState,
  matchesMachine, progressPercent, resourceIcon, shortTime, stateName, validTheme, type ThemeColors } from './display'
import AuthDialog from './AuthDialog.vue'
import AuditPage from './AuditPage.vue'
import MachineDetail from './MachineDetail.vue'
import SilencePage, { type Silence } from './SilencePage.vue'
import SettingsPage from './SettingsPage.vue'

const TrendChart = defineAsyncComponent(() => import('./TrendChart.vue'))
type Tab = 'machines' | 'faults' | 'history' | 'silences' | 'settings' | 'audit'
type Theme = 'dark' | 'light' | 'custom'
type TimeRange = [from: number, to: number]
type Rank = { machineId: string; name?: string; observedMs?: number; runningMs?: number; faultCount?: number }
type Statistics = { from: number; to: number; days?: { startedAt: number; faultCount?: number }[]; machineRanks?: Rank[] }
const historyPresets = [
  { label: '近 1 小时', hours: 1 }, { label: '近 24 小时', hours: 24 },
  { label: '7 天', hours: 168 }, { label: '30 天', hours: 720 },
]
const utcDayMs = 86400000
const titles: Record<Tab, string> = {
  machines: '机器', faults: '当前故障', history: '历史与统计', silences: '静音规则', settings: '设置', audit: '操作日志',
}
const tabs = computed<Tab[]>(() => user.value
  ? ['machines', 'faults', 'history', 'silences', 'audit', 'settings']
  : ['machines', 'faults', 'history', 'silences', 'settings'])
const stateOptions = ['running', 'idle', 'faulted', 'blocked', 'unloaded', 'removed', 'unknown']
const defaultPalette: ThemeColors = { background: '#18212b', panel: '#202c38', text: '#e6edf3', accent: '#d8aa62' }
function saved(key: string) {
  try { return localStorage.getItem('gtmon:' + key) } catch { return null }
}
function save(key: string, value: string) {
  try { localStorage.setItem('gtmon:' + key, value) } catch { /* 浏览器限制持久化时仍可使用本页 */ }
}
function savedPalette() {
  try {
    const value = JSON.parse(saved('palette') ?? '{}') as ThemeColors
    return validTheme(value) ? value : defaultPalette
  } catch { return defaultPalette }
}
const storedTheme = saved('theme')
const theme = ref<Theme>(storedTheme === 'light' || storedTheme === 'custom' ? storedTheme : 'dark')
const palette = ref<ThemeColors>(savedPalette())
const themeStyle = computed(() => theme.value === 'custom' ? {
  '--bg': palette.value.background, '--panel': palette.value.panel, '--text': palette.value.text, '--accent': palette.value.accent,
  '--good': lightSurface(palette.value.panel) ? '#214a2c' : '#a6bc8a',
  '--fault': lightSurface(palette.value.panel) ? '#842f23' : '#db9885',
  'color-scheme': lightSurface(palette.value.panel) ? 'light' : 'dark',
} : {})
const density = ref<'grid' | 'list'>(saved('layout') === 'list' ? 'list' : 'grid')
const iconPack = ref<IconPack>(saved('iconPack') === 'modernity' ? 'modernity' : 'vanilla')
const split = ref(Math.max(40, Math.min(70, Number(saved('split') ?? 55) || 55)))
watch(density, value => save('layout', value))
watch(iconPack, value => save('iconPack', value))
watch(split, value => save('split', String(value)))
function applyTheme(value: Theme, custom?: ThemeColors) {
  if (custom) {
    if (!validTheme(custom)) return
    palette.value = custom
    save('palette', JSON.stringify(custom))
  }
  theme.value = value
  save('theme', value)
}

const user = ref<User | null>(null)
const loginOpen = ref(false)
const silences = ref<Silence[]>([])
const silencePending = ref(false)
const audit = ref<InstanceType<typeof AuditPage>>()
let sessionChecked = false
let lastMonitorTab: Tab = 'machines'
const error = ref('')
const detailError = ref('')
const hint = ref('')
const tab = ref<Tab>('machines')
const overview = ref<Overview | null>(null)
const machines = ref<Machine[]>([])
const groups = ref<Group[]>([])
const favorites = ref(new Set<string>())
const currentFaults = ref<Fault[]>([])
const pastFaults = ref<Fault[]>([])
const faultCursor = ref('')
const pastFaultCursor = ref('')
const faultPages = [1, 1]
const faultRequests = [0, 0]
const statistics = ref<Statistics | null>(null)
const selectedId = ref('')
const selectedFaultId = ref('')
const faultDetail = ref<Fault | null>(null)
const faultDetailError = ref('')
const faultDetailLoading = ref(false)
const detail = ref<Machine | null>(null)
const history = ref<History | null>(null)
const mobileDetail = ref(false)
const search = ref('')
const status = ref('')
const dimension = ref('')
const group = ref('')
const machineType = ref('')
const energy = ref('')
const favoritesOnly = ref(false)
const order = ref('name')
const appliedRange = ref<number | TimeRange>(1)
const editingRange = ref(false)
const customFrom = ref('')
const customTo = ref('')
const faultText = ref('')
const acknowledged = ref('')
const faultDimension = ref('')
const faultGroup = ref('')
const faultKind = ref('')
const faultSilence = ref('')
watch(faultGroup, () => {
  resetFaultList(false)
  resetFaultList(true)
  selectedFaultId.value = ''
  faultDetail.value = null
  faultDetailError.value = ''
  faultDetailLoading.value = false
  mobileDetail.value = false
  void refresh()
})
const now = ref(Date.now())
let pollTimer: ReturnType<typeof setTimeout> | undefined
let clockTimer: ReturnType<typeof setInterval> | undefined
let refreshEpoch = 0
let detailEpoch = 0
let faultEpoch = 0

const browserDimensions = computed(() => [...new Set(machines.value.map(machine => machine.dimension))].sort((a, b) => a - b))
const browserTypes = computed(() => [...new Set(machines.value.map(machine => machine.machineClass).filter(Boolean) as string[])].sort())
const machineMap = computed(() => new Map(machines.value.map(machine => [machine.machineId, machine])))
const selected = computed(() => detail.value?.machineId === selectedId.value ? detail.value : machineMap.value.get(selectedId.value))
function knownMachineName(id: string, storedName?: string) {
  const machine = machineMap.value.get(id)
  if (storedName && storedName !== machine?.name) return storedName
  return machine ? machineName(machine) : '机器 ' + id.slice(0, 8)
}
const faultList = computed(() => tab.value === 'history' ? pastFaults.value : currentFaults.value)
const activeFaultCursor = computed(() => tab.value === 'history' ? pastFaultCursor.value : faultCursor.value)
const hasLocalFaultFilter = computed(() => Boolean(faultText.value.trim() || acknowledged.value || faultKind.value
  || faultDimension.value || faultSilence.value))
const selectedFault = computed(() => {
  const active = faultList.value.find(fault => faultId(fault) === selectedFaultId.value)
  if (!active) return undefined
  return faultDetail.value && faultId(faultDetail.value) === selectedFaultId.value
    ? faultDetail.value
    : active
})
const faultKinds = computed(() => [...new Set([faultKind.value,
  ...faultList.value.map(row => row.faultKind ?? row.kind)].filter((kind): kind is string => !!kind))])
const visibleFaults = computed(() => faultList.value.filter(fault => {
  const machine = machineMap.value.get(fault.machineId)
  const text = [fault.machineName ?? fault.name, faultName(fault), machine ? machineName(machine) : null, fault.gtReason].join(' ')
  return (!faultText.value || text.toLocaleLowerCase().includes(faultText.value.toLocaleLowerCase().trim()))
    && (!acknowledged.value || (!!fault.acknowledgedAt === (acknowledged.value === 'yes')))
    && (!faultKind.value || (fault.faultKind ?? fault.kind) === faultKind.value)
    && (!faultDimension.value || String(fault.dimension ?? machine?.dimension) === faultDimension.value)
    && (!faultSilence.value || !!fault.silenced === (faultSilence.value === 'yes'))
}))
const visibleMachines = computed(() => {
  const rows = machines.value.filter(machine => matchesMachine(machine, search.value)
    && (!status.value || machineState(machine) === status.value)
    && (!dimension.value || String(machine.dimension) === dimension.value)
    && (!group.value || String(machine.groupId) === group.value)
    && (!machineType.value || machine.machineClass === machineType.value)
    && (!energy.value || lower(machine.energyKind) === energy.value)
    && (!favoritesOnly.value || favorites.value.has(machine.machineId)))
  return rows.sort((left, right) => {
    if (order.value === 'recent') return right.observedAt - left.observedAt
    if (order.value === 'status') {
      const comparison = machineState(left).localeCompare(machineState(right))
      if (comparison) return comparison
    }
    return machineName(left).localeCompare(machineName(right), 'zh-CN')
  })
})
const dayPoints = computed<[number, number | null][]>(() => {
  const days = [...(statistics.value?.days ?? [])].sort((left, right) => left.startedAt - right.startedAt)
  const points: [number, number | null][] = []
  for (const day of days) {
    const previous = points.at(-1)?.[0]
    if (previous != null && day.startedAt - previous > utcDayMs) points.push([previous + utcDayMs, null])
    points.push([day.startedAt, day.faultCount ?? null])
  }
  return points
})
const ranking = computed(() => (statistics.value?.machineRanks ?? []).slice(0, 8))
const statisticsDates = computed(() => {
  if (!statistics.value) return ''
  const first = new Date(statistics.value.from).toISOString().slice(0, 10)
  const last = new Date(statistics.value.to - 1).toISOString().slice(0, 10)
  return first === last ? first : first + ' 至 ' + last
})
const draftRange = computed<TimeRange | null>(() => {
  const from = Date.parse(customFrom.value)
  const to = Date.parse(customTo.value)
  return from >= 0 && to > from && to <= now.value + utcDayMs ? [from, to] : null
})

function buildRange(): TimeRange {
  if (typeof appliedRange.value !== 'number') return appliedRange.value
  const to = Date.now()
  return [to - appliedRange.value * 3600000, to]
}

function applyRange(next: number | TimeRange | null) {
  if (next === null) return
  appliedRange.value = next
  if (typeof next === 'number') editingRange.value = false
  resetFaultList(true)
  detailEpoch++
  history.value = null
  statistics.value = null
  void refresh()
}

async function listMachines() {
  const result: Machine[] = []
  let after = ''
  // 服务端每页最多 200 条。防止游标异常导致无界循环。
  for (let pageIndex = 0; pageIndex < 100; pageIndex++) {
    const page = await request<Page<Machine>>('/machines?limit=200&sort=id' + (after ? '&after=' + encodeURIComponent(after) : ''))
    result.push(...items(page))
    if (!page.nextCursor || page.nextCursor === after) return result
    after = page.nextCursor
  }
  throw new Error('机器列表超过浏览器分页范围')
}

async function listFaults(past: boolean, append = false, epoch?: number, time = buildRange()) {
  const index = past ? 1 : 0
  const requestId = ++faultRequests[index]
  const query = new URLSearchParams({ limit: '100', state: past ? 'history' : 'current' })
  if (past) { query.set('from', String(time[0])); query.set('to', String(time[1])) }
  if (faultGroup.value) query.set('groupId', faultGroup.value)
  const cursor = past ? pastFaultCursor : faultCursor
  const target = past ? pastFaults : currentFaults
  if (append && !cursor.value) return
  try {
    const result = new Map((append ? target.value : []).map(row => [faultId(row), row]))
    let next = append ? cursor.value : ''
    let fetched = 0
    do {
      if (next) query.set('cursor', next)
      const response = await request<Page<Fault> | Fault[]>('/faults?' + query)
      if (requestId !== faultRequests[index] || epoch !== undefined && epoch !== refreshEpoch) return
      for (const row of items(response)) result.set(faultId(row), row)
      next = Array.isArray(response) ? '' : response.nextCursor ?? ''
      fetched++
    } while (!append && next && fetched < faultPages[index])
    target.value = [...result.values()]
    cursor.value = next
    faultPages[index] = append ? Math.min(25, faultPages[index] + 1) : fetched
  } catch (ex) {
    if (requestId === faultRequests[index] && (epoch === undefined || epoch === refreshEpoch)) noteFailure(ex)
  }
}

function noteFailure(ex: unknown) {
  error.value = message(ex)
}

function unauthorized(error: unknown) {
  return error instanceof ApiError && error.status === 401
}

function updateUser(next: User | null) {
  const previous = user.value
  const changedAccount = previous?.csrfToken !== next?.csrfToken || previous?.accountId !== next?.accountId
  if (changedAccount) {
    favorites.value = new Set()
    favoritesOnly.value = false
    hint.value = ''
    if (!next && tab.value === 'audit') tab.value = lastMonitorTab
  }
  if (changedAccount || previous?.role !== next?.role) {
    faultEpoch++
    faultDetailLoading.value = false
    if (faultDetail.value) faultDetail.value = { ...faultDetail.value, deliveries: undefined, notification: undefined }
  }
  user.value = next
  return changedAccount
}

function signedIn(next: User) {
  loginOpen.value = false
  sessionChecked = true
  updateUser(next)
  void refresh()
}

function signedOut() {
  sessionChecked = true
  updateUser(null)
  void refresh()
}

function loginAfterExpiry() {
  signedOut()
  loginOpen.value = true
}

async function refresh() {
  const epoch = ++refreshEpoch
  clearTimeout(pollTimer)
  error.value = ''
  const page = tab.value
  const startingUser = user.value
  const time = buildRange()
  const monitorPage = page !== 'settings' && page !== 'audit'
  const needsMachines = page === 'machines' || (monitorPage && !machines.value.length)
  const monitoring = Promise.allSettled([
    monitorPage ? request<Overview>('/overview') : Promise.resolve(null),
    needsMachines ? listMachines() : Promise.resolve(null), request<Group[] | Page<Group>>('/groups'),
    page === 'faults' ? listFaults(false, false, epoch) : Promise.resolve(),
    page === 'history' ? listFaults(true, false, epoch, time) : Promise.resolve(),
    page === 'history' ? request<Statistics>('/statistics' + rangeQuery(time)) : Promise.resolve(null),
    page === 'silences' ? request<Silence[] | Page<Silence>>('/silences') : Promise.resolve(null),
  ] as const).then(([summary, list, groupResult, , , stats, rules]) => {
    if (epoch !== refreshEpoch) return
    if (summary.status === 'fulfilled') { if (summary.value) overview.value = summary.value }
    else noteFailure(summary.reason)
    if (list.status === 'fulfilled') { if (list.value) machines.value = list.value }
    else noteFailure(list.reason)
    if (groupResult.status === 'fulfilled') groups.value = items(groupResult.value)
    else noteFailure(groupResult.reason)
    if (stats.status === 'fulfilled') { if (page === 'history') statistics.value = stats.value }
    else if (page === 'history') noteFailure(stats.reason)
    if (rules.status === 'fulfilled') { if (rules.value) silences.value = items(rules.value) }
    else noteFailure(rules.reason)
  })
  const identityCheck = Promise.allSettled([
    startingUser || !sessionChecked ? request<User>('/auth/me') : Promise.resolve(null),
    page === 'machines' && startingUser ? request<string[] | Page<string>>('/me/favorites') : Promise.resolve(null),
  ] as const).then(([identity, favoriteResult]) => {
    if (epoch !== refreshEpoch) return false
    let nextUser = startingUser
    if (identity.status === 'fulfilled') {
      if (identity.value) nextUser = identity.value
      sessionChecked = true
    } else if (unauthorized(identity.reason)) {
      nextUser = null
      sessionChecked = true
    } else if (startingUser) noteFailure(identity.reason)
    // 同一轮请求跨过会话撤销时，旧的身份响应不能恢复已经失效的会话。
    if (favoriteResult.status === 'rejected' && unauthorized(favoriteResult.reason)
      && nextUser?.csrfToken === startingUser?.csrfToken) nextUser = null
    const changedAccount = updateUser(nextUser)
    if (!changedAccount) {
      if (favoriteResult.status === 'fulfilled' && favoriteResult.value) favorites.value = new Set(items(favoriteResult.value))
      if (favoriteResult.status === 'rejected' && !unauthorized(favoriteResult.reason)) noteFailure(favoriteResult.reason)
    }
    return changedAccount
  })
  const [, changedAccount] = await Promise.all([monitoring, identityCheck])
  if (epoch !== refreshEpoch) return
  if (tab.value !== page || changedAccount && user.value && page === 'machines') {
    void refresh()
    return
  }
  if (page === 'machines' && selectedId.value) await loadDetail(time)
  if ((page === 'faults' || page === 'history') && selectedFaultId.value) await loadFault(selectedFaultId.value)
  if (epoch === refreshEpoch) {
    pollTimer = setTimeout(refresh, document.visibilityState === 'hidden' ? 10000 : 2000)
  }
}

async function manualRefresh() {
  await refresh()
  audit.value?.reload()
}

function rangeQuery([from, to]: TimeRange) {
  return '?from=' + from + '&to=' + to + '&limit=100'
}

async function loadDetail(time = buildRange()) {
  const id = selectedId.value
  if (!id) return
  const epoch = ++detailEpoch
  const results = await Promise.allSettled([
    request<Machine>('/machines/' + id),
    request<History>('/machines/' + id + '/history' + rangeQuery(time)),
  ] as const)
  if (epoch !== detailEpoch || id !== selectedId.value) return
  const [detailResult, historyResult] = results
  if (detailResult.status === 'fulfilled') detail.value = detailResult.value
  else noteFailure(detailResult.reason)
  detailError.value = historyResult.status === 'rejected' ? message(historyResult.reason) : ''
  if (historyResult.status === 'fulfilled') history.value = historyResult.value
}

function choose(id: string) {
  if (selectedId.value !== id) { history.value = null; detailError.value = '' }
  selectedId.value = id
  mobileDetail.value = true
  void loadDetail()
}

async function loadFault(id: string) {
  const epoch = ++faultEpoch
  faultDetailLoading.value = true
  try {
    const view = await request<Fault>('/faults/' + id)
    if (epoch !== faultEpoch || selectedFaultId.value !== id) return
    faultDetail.value = view
    faultDetailError.value = ''
  } catch (ex) {
    if (epoch !== faultEpoch || selectedFaultId.value !== id) return
    faultDetail.value = null
    faultDetailError.value = message(ex)
  } finally {
    if (epoch === faultEpoch && selectedFaultId.value === id) faultDetailLoading.value = false
  }
}

function chooseFault(id: string) {
  selectedFaultId.value = id
  mobileDetail.value = true
  faultDetail.value = null
  faultDetailError.value = ''
  void loadFault(id)
}

function go(next: Tab) {
  if (next === 'machines' || next === 'faults' || next === 'history' || next === 'silences') lastMonitorTab = next
  tab.value = next
  mobileDetail.value = false
  if (next !== 'machines') ++detailEpoch
  if (next !== 'faults' && next !== 'history') ++faultEpoch
  void refresh()
}

async function mutation(path: string, method: string, data?: unknown) {
  const token = user.value?.csrfToken
  if (!token) { loginOpen.value = true; return }
  hint.value = ''
  try {
    await request(path, method, token, data)
    if (user.value?.csrfToken !== token) return
    hint.value = '已保存'
    await refresh()
  } catch (ex) {
    if (user.value?.csrfToken === token) {
      if (unauthorized(ex)) signedOut()
      else noteFailure(ex)
    }
  }
}

async function changeSilence(path: string, method: string, data?: unknown) {
  if (silencePending.value) return
  silencePending.value = true
  try {
    await mutation(path, method, data)
  } finally { silencePending.value = false }
}

async function favorite(id: string) {
  await mutation('/me/favorites/' + id, favorites.value.has(id) ? 'DELETE' : 'PUT')
}

async function logout() {
  const token = user.value?.csrfToken
  if (!token) return
  try {
    await request('/auth/logout', 'POST', token)
    if (user.value?.csrfToken === token) signedOut()
  } catch (ex) {
    if (user.value?.csrfToken !== token) return
    if (unauthorized(ex)) signedOut()
    else noteFailure(ex)
  }
}

function resetFaultList(past: boolean) {
  const index = past ? 1 : 0
  const cursor = past ? pastFaultCursor : faultCursor
  const target = past ? pastFaults : currentFaults
  target.value = []
  cursor.value = ''
  faultRequests[index]++
  faultPages[index] = 1
}

onMounted(() => {
  clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
  void refresh()
})
onBeforeUnmount(() => {
  clearTimeout(pollTimer)
  clearInterval(clockTimer)
  refreshEpoch++
  detailEpoch++
  faultEpoch++
})
</script>

<template>
  <div class="app" :data-theme="theme" :style="themeStyle">
    <header class="masthead">
      <div class="brand"><span class="brand-mark" aria-hidden="true">▦</span><strong>GTNH 机器监测</strong></div>
      <nav aria-label="主导航">
        <button v-for="name in tabs" :key="name" :aria-current="tab === name ? 'page' : undefined" @click="go(name)">
          {{ titles[name] }}<span v-if="name === 'faults' && overview?.faulted" class="fault-count">{{ overview.faulted }}</span>
        </button>
      </nav>
      <div class="mast-actions">
        <button class="small quiet" @click="applyTheme(theme === 'light' ? 'dark' : 'light')">{{ theme === 'light' ? '深色' : '浅色' }}</button>
        <button class="small quiet" @click="manualRefresh">刷新</button>
        <button v-if="user" class="small user-name" :title="'我的账号 · ' + user.username" @click="go('settings')">{{ user.username }}</button>
        <button v-else class="small primary" @click="loginOpen = true">登录</button>
      </div>
    </header>

    <AuthDialog v-if="loginOpen" @close="loginOpen = false" @signed-in="signedIn" />

    <main class="main-view">
      <section v-if="tab === 'machines' || tab === 'faults' || tab === 'history'" class="status-summary" aria-label="机器总览">
        <dl>
          <div><dt>已发现</dt><dd>{{ overview?.discovered ?? '—' }}</dd></div>
          <div><dt>已加载</dt><dd>{{ overview?.loaded ?? '—' }}</dd></div>
          <div><dt>正在运行</dt><dd class="good-text">{{ overview?.running ?? '—' }}</dd></div>
          <div><dt>有故障</dt><dd class="fault-text">{{ overview?.faulted ?? '—' }}</dd></div>
        </dl>
        <span class="updated">采样于 {{ shortTime(overview?.updatedAt) }}</span>
      </section>
      <p v-if="error" class="warning" role="alert">{{ error }}</p>
      <p v-if="hint" class="save-hint" role="status">{{ hint }}</p>

      <div v-if="tab === 'machines'" class="filter-bar">
        <input v-model="search" type="search" aria-label="搜索机器" placeholder="机器名、拼音、别名或坐标">
        <select v-model="dimension" aria-label="维度">
          <option value="">所有维度</option><option v-for="dim in browserDimensions" :key="dim" :value="String(dim)">{{ dimensionName(dim) }}</option>
        </select>
        <select v-model="status" aria-label="状态">
          <option value="">所有状态</option><option v-for="value in stateOptions" :key="value" :value="value">{{ stateName(value) }}</option>
        </select>
        <select v-model="group" aria-label="分组"><option value="">所有分组</option><option v-for="item in groups" :key="item.id" :value="String(item.id)">{{ item.name }}</option></select>
        <select v-model="machineType" aria-label="机器类型"><option value="">机器类型</option><option v-for="type in browserTypes" :key="type" :value="type">{{ type.split('.').at(-1) }}</option></select>
        <select v-model="energy" aria-label="供能类型"><option value="">供能类型</option><option value="eu">电力</option><option value="steam">蒸汽</option></select>
        <select v-model="order" aria-label="排序"><option value="name">按名称</option><option value="recent">最近观测</option><option value="status">按状态</option></select>
        <button :aria-pressed="favoritesOnly" @click="user ? favoritesOnly = !favoritesOnly : loginOpen = true">{{ favoritesOnly ? '★' : '☆' }} 收藏</button>
        <div class="segmented" aria-label="列表布局">
          <button :aria-pressed="density === 'grid'" @click="density = 'grid'">网格</button>
          <button :aria-pressed="density === 'list'" @click="density = 'list'">列表</button>
        </div>
      </div>

      <div v-if="tab === 'machines' || tab === 'history'" class="range-bar">
        <span class="label">历史范围</span>
        <div class="segmented">
          <button v-for="preset in historyPresets" :key="preset.hours" :aria-pressed="appliedRange === preset.hours"
            @click="applyRange(preset.hours)">{{ preset.label }}</button>
          <button :aria-pressed="typeof appliedRange !== 'number'" :aria-expanded="editingRange"
            @click="editingRange = !editingRange">自定义</button>
        </div>
        <template v-if="editingRange">
          <input v-model="customFrom" type="datetime-local" aria-label="开始时间"><input v-model="customTo" type="datetime-local" aria-label="结束时间">
          <button :disabled="!draftRange" @click="applyRange(draftRange)">应用</button>
        </template>
      </div>

      <section v-if="tab === 'machines'" class="pane-split" :class="{ 'show-mobile-detail': mobileDetail }" :style="{ '--list-size': split + '%' }">
        <section class="list-pane panel" aria-label="机器列表">
          <div class="pane-heading"><h1>机器</h1><span>{{ visibleMachines.length }} 台</span></div>
          <p v-if="!visibleMachines.length" class="empty">当前没有符合条件的机器。</p>
          <div v-else class="machine-collection" :data-layout="density">
            <article v-for="machine in visibleMachines" :key="machine.machineId" class="machine-row"
              :class="{ selected: selectedId === machine.machineId }">
              <button class="machine-open" :aria-pressed="selectedId === machine.machineId" @click="choose(machine.machineId)">
                <span class="machine-icon" aria-hidden="true">
                  <img v-if="resourceIcon(machine, iconPack)" :src="resourceIcon(machine, iconPack)" alt="" loading="lazy" decoding="async"><span v-else>▦</span>
                </span>
                <span class="row-info"><strong>{{ machineName(machine) }}</strong>
                  <span class="machine-position">{{ dimensionName(machine.dimension) }} · <span class="number">{{ coordinates(machine) }}</span></span>
                  <span v-if="machine.recipeSummary || machine.hasRecipe" class="recipe-summary">{{ machine.recipeSummary ?? '已捕获配方' }}</span>
                </span>
                <span class="row-status">
                  <span class="state-pill" :data-state="machineState(machine)">{{ stateName(machineState(machine)) }}</span>
                  <span v-if="lower(machine.availability) === 'loaded' && progressPercent(machine) != null" class="row-progress">
                    <progress :value="progressPercent(machine) ?? 0" max="100" :aria-label="machineName(machine) + '加工进度'" />
                    <span class="number">{{ progressPercent(machine) }}%</span>
                  </span>
                </span>
              </button>
              <button class="favorite quiet" :aria-label="(favorites.has(machine.machineId) ? '取消收藏 ' : '收藏 ') + machineName(machine)"
                :aria-pressed="favorites.has(machine.machineId)" @click="favorite(machine.machineId)">{{ favorites.has(machine.machineId) ? '★' : '☆' }}</button>
            </article>
          </div>
        </section>
        <section class="detail-pane panel" aria-label="机器详情">
          <button class="mobile-back quiet" @click="mobileDetail = false">‹ 返回机器列表</button>
          <MachineDetail v-if="selected" :machine="selected" :history="history" :history-error="detailError" :user="user"
            :groups="groups" :icon-pack="iconPack" :key="selected.machineId + ':' + (user?.accountId ?? '')"
            @login="loginOpen = true" @expired="loginAfterExpiry" @account="go('settings')"
            @save="labels => mutation('/machines/' + selectedId + '/labels', 'PATCH', labels)" />
          <p v-else class="empty">选择一台机器查看状态和配方。</p>
        </section>
      </section>

      <section v-else-if="tab === 'faults' || tab === 'history'" class="history-view">
        <section v-if="tab === 'history' && (dayPoints.length || ranking.length)" class="analytics panel">
          <div class="pane-heading"><h2>运行概况</h2><span>按 UTC 日汇总 · {{ statisticsDates }}</span></div>
          <div class="analytics-content">
            <TrendChart v-if="dayPoints.length" :points="dayPoints" label="每日故障" daily />
            <div v-if="ranking.length" class="rank-list">
              <div v-for="row in ranking" :key="row.machineId">
                <strong>{{ knownMachineName(row.machineId, row.name) }}</strong>
                <span>{{ row.observedMs ? Math.round((row.runningMs ?? 0) * 100 / row.observedMs) + '%' : '—' }} 运行</span>
                <span>{{ row.faultCount ?? 0 }} 次故障</span>
              </div>
            </div>
          </div>
        </section>
        <div class="filter-bar">
          <input v-model="faultText" type="search" aria-label="搜索故障" placeholder="机器名或故障原因">
          <select v-model="faultDimension" aria-label="故障维度"><option value="">所有维度</option><option v-for="dim in browserDimensions" :key="dim" :value="String(dim)">{{ dimensionName(dim) }}</option></select>
          <select v-model="faultGroup" aria-label="故障分组"><option value="">所有分组</option><option v-for="item in groups" :key="item.id" :value="String(item.id)">{{ item.name }}</option></select>
          <select v-model="faultKind" aria-label="故障类型"><option value="">所有故障类型</option><option v-for="kind in faultKinds" :key="kind" :value="kind">{{ faultName({ machineId: '', kind, startedAt: 0 }) }}</option></select>
          <select v-model="acknowledged" aria-label="确认状态"><option value="">全部确认状态</option><option value="no">未确认</option><option value="yes">已确认</option></select>
          <select v-model="faultSilence" aria-label="静音状态"><option value="">全部静音状态</option><option value="no">未静音</option><option value="yes">已静音</option></select>
        </div>
        <div class="pane-split" :class="{ 'show-mobile-detail': mobileDetail }" :style="{ '--list-size': split + '%' }">
          <section class="list-pane panel" aria-label="故障列表">
            <div class="pane-heading"><h1>{{ tab === 'history' ? '故障历史' : '当前故障' }}</h1><span>{{ visibleFaults.length }} 条</span></div>
            <p v-if="!visibleFaults.length" class="empty">此处没有符合条件的故障记录。</p>
            <button v-for="fault in visibleFaults" :key="faultId(fault)" class="fault-row" :aria-pressed="selectedFaultId === faultId(fault)"
              @click="chooseFault(faultId(fault))">
              <span class="fault-symbol" aria-hidden="true">!</span>
              <span><strong>{{ faultName(fault) }}</strong><small>{{ knownMachineName(fault.machineId, fault.machineName ?? fault.name) }}</small></span>
              <time>{{ fault.baseline ? '首次观测 ' : '' }}{{ shortTime(fault.startedAt) }}</time>
            </button>
            <p v-if="hasLocalFaultFilter && activeFaultCursor" class="empty">筛选仅匹配已载入记录。</p>
            <button v-if="activeFaultCursor && faultList.length < 2500" class="load-more" @click="listFaults(tab === 'history', true)">加载更多</button>
            <p v-else-if="activeFaultCursor" class="empty">已显示最近 2500 条，{{ tab === 'history' ? '请缩小查询时间范围。' : '可按分组缩小查询范围。' }}</p>
          </section>
          <section class="detail-pane panel" aria-label="故障详情">
            <button class="mobile-back quiet" @click="mobileDetail = false">‹ 返回故障列表</button>
            <article v-if="selectedFault" class="detail-content">
              <div class="detail-heading"><span class="fault-symbol" aria-hidden="true">!</span><h2>{{ faultName(selectedFault) }}</h2></div>
              <dl class="fault-attributes">
                <div><dt>机器</dt><dd>{{ knownMachineName(selectedFault.machineId, selectedFault.machineName ?? selectedFault.name) }}</dd></div>
                <div v-if="selectedFault.dimension != null"><dt>坐标</dt><dd>{{ dimensionName(selectedFault.dimension) }} · {{ selectedFault.x }}, {{ selectedFault.y }}, {{ selectedFault.z }}</dd></div>
                <div><dt>发生时间</dt><dd>{{ selectedFault.baseline ? '首次观测前已发生，具体时间未知' : shortTime(selectedFault.startedAt) }}</dd></div>
                <div v-if="selectedFault.baseline"><dt>首次观测</dt><dd>{{ shortTime(selectedFault.startedAt) }}</dd></div>
                <div><dt>{{ selectedFault.baseline || !selectedFault.endedAt && lower(selectedFault.availability) !== 'loaded' ? '自首次观测经过' : '持续' }}</dt><dd>{{ duration((selectedFault.endedAt ?? now) - selectedFault.startedAt) }}</dd></div>
                <div><dt>状态</dt><dd>{{ selectedFault.endedAt ? (lower(selectedFault.endChange) === 'removed' ? '机器已移除' : '已恢复') : lower(selectedFault.availability) === 'unloaded' ? '等待重新观测' : '未恢复' }}</dd></div>
                <div><dt>原始原因</dt><dd><code>{{ selectedFault.gtReason ?? '—' }}</code></dd></div>
                <div><dt>确认</dt><dd>{{ shortTime(selectedFault.acknowledgedAt) }}</dd></div>
                <div v-if="user?.role === 'admin' && faultDetail && !selectedFault.deliveries?.length"><dt>通知</dt><dd>{{ selectedFault.notification ?? '暂无投递记录' }}</dd></div>
              </dl>
              <div v-if="faultDetailError" class="warning" role="alert">
                <p>故障详情读取失败：{{ faultDetailError }}。<template v-if="user?.role === 'admin'">QQ 投递结果暂不可用。</template></p>
                <button class="small quiet" :disabled="faultDetailLoading" @click="loadFault(selectedFaultId)">重试故障详情</button>
              </div>
              <p v-else-if="faultDetailLoading && !faultDetail" class="muted" role="status">正在读取故障详情…</p>
              <section v-if="user?.role === 'admin' && faultDetail && selectedFault.deliveries?.length" class="detail-section">
                <h3>QQ 投递记录</h3>
                <ul class="history-list">
                  <li v-for="delivery in selectedFault.deliveries" :key="delivery.id">
                    <span>{{ delivery.target }} · {{ lower(delivery.kind) === 'recovery' ? '恢复' : '故障' }}</span>
                    <span :title="delivery.platformCode ?? ''">{{ deliveryName(delivery.status) }}</span>
                    <time v-if="delivery.attemptedAt != null">{{ shortTime(delivery.attemptedAt) }}</time>
                  </li>
                </ul>
              </section>
              <div class="action-row">
                <button v-if="machineMap.has(selectedFault.machineId)" @click="go('machines'); choose(selectedFault.machineId)">查看机器</button>
                <button v-if="!selectedFault.acknowledgedAt" class="primary"
                  @click="mutation('/faults/' + faultId(selectedFault) + '/ack', 'POST')">确认故障</button>
                <button v-if="!selectedFault.endedAt && !selectedFault.silenced"
                  @click="mutation('/silences', 'POST', { machineId: selectedFault.machineId, kind: selectedFault.faultKind ?? selectedFault.kind, until: Date.now() + 1800000 })">静音 30 分钟</button>
              </div>
            </article>
            <p v-else class="empty">选择一条记录查看故障详情。</p>
          </section>
        </div>
      </section>

      <SilencePage v-else-if="tab === 'silences'" :silences="silences" :machines="machines" :signed-in="!!user" :now="now" :pending="silencePending"
        @create="data => changeSilence('/silences', 'POST', data)" @remove="id => changeSilence('/silences/' + id, 'DELETE')"
        @login="loginOpen = true" />
      <AuditPage ref="audit" v-else-if="tab === 'audit' && user" :key="user.csrfToken + ':' + user.role" :admin="user.role === 'admin'"
        @expired="signedOut" />
      <SettingsPage v-else :key="(user?.csrfToken ?? 'guest') + ':' + (user?.role ?? '')"
        :user="user" :theme="theme" :palette="palette" :split="split" :groups="groups" :icon-pack="iconPack"
        @theme="applyTheme" @split="split = $event" @icon-pack="iconPack = $event"
        @login="loginOpen = true" @logout="logout" @expired="signedOut" @refresh="refresh" />
    </main>
  </div>
</template>
