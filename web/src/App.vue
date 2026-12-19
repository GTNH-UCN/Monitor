<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import {
  ApiError, clearApiCache, fetchFleet, isAccessExpired, isUnauthorized, items, message, request, setAccessExpiredHandler,
  type AlertRule, type Fault, type Group, type HiddenConfig, type History, type IconPack, type Machine,
  type Overview, type Page, type PlayerLocation, type QuickAlertRequest, type User,
} from './api'
import {
  coordinates, dimensionName, faultId, faultName, isAccountBound, lightSurface, lower,
  machineHasFault, machineModelKey, machineModelOptions, machineName, machineOptionLabel, machineState,
  machineMatcher, matchesMachine, matchesSearchText, warmMachineSearch, missingBindingsText, shortTime, stateName, validTheme,
  type ThemeColors,
} from './display'
import FleetWindow, { type ModelBucket } from './components/FleetWindow.vue'
import FleetNavigation from './components/FleetNavigation.vue'
import type { BatchPatch } from './BatchBar.vue'
import SearchableSelect, { type SelectOption } from './components/SearchableSelect.vue'
import TimeRangeBar, { type TimeRange } from './components/TimeRangeBar.vue'
import UiIcon, { type IconName } from './components/UiIcon.vue'
import type { AlertDraftSeed } from './AlertsPage.vue'
import type { Silence } from './SilencePage.vue'

const AlertsPage = defineAsyncComponent(() => import('./AlertsPage.vue'))
const AuditPage = defineAsyncComponent(() => import('./AuditPage.vue'))
const AuthDialog = defineAsyncComponent(() => import('./AuthDialog.vue'))
const BatchBar = defineAsyncComponent(() => import('./BatchBar.vue'))
const Energy = defineAsyncComponent(() => import('./Energy.vue'))
const EnergyHistory = defineAsyncComponent(() => import('./EnergyHistory.vue'))
const FaultWorkspace = defineAsyncComponent(() => import('./components/FaultWorkspace.vue'))
const MachineDetail = defineAsyncComponent(() => import('./MachineDetail.vue'))
const RecipeHistory = defineAsyncComponent(() => import('./RecipeHistory.vue'))
const SettingsPage = defineAsyncComponent(() => import('./SettingsPage.vue'))
const SilencePage = defineAsyncComponent(() => import('./SilencePage.vue'))
const TrendChart = defineAsyncComponent(() => import('./TrendChart.vue'))

type Tab = 'machines' | 'faults' | 'rules' | 'history' | 'flow' | 'settings' | 'audit'
type HistoryView = 'stats' | 'recipes' | 'energy'
type Theme = 'dark' | 'light' | 'custom'
type Rank = { machineId: string; machinePresent?: boolean; name?: string; observedMs?: number; runningMs?: number; faultCount?: number }
type Statistics = { from: number; to: number; days?: { startedAt: number; faultCount?: number }[]; machineRanks?: Rank[] }

const utcDayMs = 86400000
const titles: Record<Tab, string> = {
  machines: '机器', faults: '当前故障', rules: '通知与静音', history: '历史与统计', flow: '能耗流向', settings: '设置', audit: '操作日志',
}
const tabIcons: Record<Tab, IconName> = {
  machines: 'cpu', faults: 'alert', rules: 'bell', history: 'chart', flow: 'bolt', audit: 'audit', settings: 'settings',
}
const accountBound = computed(() => isAccountBound(user.value))
const tabs = computed<Tab[]>(() => {
  const list: Tab[] = ['machines', 'faults', 'flow', 'history', 'rules']
  if (accountBound.value || user.value?.role === 'admin') list.push('audit')
  list.push('settings')
  return list
})
const stateOptions = ['running', 'idle', 'faulted', 'blocked', 'unloaded', 'removed', 'unknown']
const defaultPalette: ThemeColors = { background: '#0d0f12', panel: '#13161b', text: '#eef1f5', accent: '#e5a93c' }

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
  '--good': lightSurface(palette.value.panel) ? '#15803d' : '#34d399',
  '--fault': lightSurface(palette.value.panel) ? '#dc2626' : '#f26457',
  'color-scheme': lightSurface(palette.value.panel) ? 'light' : 'dark',
} : {})

// 保留已有布局偏好，新用户默认打开紧凑列表。
const fullNames = ref(saved('fullNames') === '1')
watch(fullNames, value => save('fullNames', value ? '1' : '0'))
const previousLayout = saved('layout')
const previousGrouping = saved('groupByModel')
const newLayout = previousLayout === null && previousGrouping === null && saved('compact') === null
const compact = ref((saved('compact') ?? (newLayout ? '1' : '0')) === '1')
const multi = ref(false)
const checked = ref(new Set<string>())
const applying = ref(false)
let anchorId = ''
const ruleView = ref<'alerts' | 'silences'>('alerts')
const historyView = ref<HistoryView>('stats')
const energyHistory = ref<InstanceType<typeof EnergyHistory>>()
const recipeHistory = ref<InstanceType<typeof RecipeHistory>>()
const recipeMachine = ref('')
const density = ref<'grid' | 'list'>(newLayout || previousLayout === 'list' ? 'list' : 'grid')
const groupByModel = ref(!newLayout && previousGrouping !== '0')
watch([compact, density, groupByModel], () => {
  save('compact', compact.value ? '1' : '0')
  save('layout', density.value)
  save('groupByModel', groupByModel.value ? '1' : '0')
})
const collapsedVoltages = ref(new Set<string>())
const expandedModels = ref(new Set<string>())
const iconPack = ref<IconPack>(saved('iconPack') === 'modernity' ? 'modernity' : 'vanilla')
const split = ref(Math.max(40, Math.min(70, Number(saved('split') ?? 58) || 58)))
const draggingSplit = ref(false)
const nearbyRadii = [4, 8, 16, 32] as const
type NearbyRadius = (typeof nearbyRadii)[number]
const storedNearbyRadius = Number(saved('nearbyRadius'))
const nearbyRadius = ref<NearbyRadius>(
  nearbyRadii.includes(storedNearbyRadius as NearbyRadius) ? (storedNearbyRadius as NearbyRadius) : 16,
)
const nearbyAnchor = ref<PlayerLocation | null>(null)
const nearbyLoading = ref(false)
const previousOrderBeforeNearby = ref<string | null>(null)

watch(iconPack, value => save('iconPack', value))
watch([split, draggingSplit], ([value, dragging]) => {
  if (!dragging) save('split', String(value))
})
watch(nearbyRadius, value => save('nearbyRadius', String(value)))

function syncBodyBackground() {
  if (typeof document === 'undefined') return
  const color = theme.value === 'light'
    ? '#f3f5f8'
    : theme.value === 'custom'
      ? palette.value.background
      : '#0d0f12'
  document.body.style.background = color
  const themeColorMeta = document.querySelector('meta[name="theme-color"]')
  if (themeColorMeta) themeColorMeta.setAttribute('content', color)
}
watch([theme, palette], syncBodyBackground, { immediate: true, deep: true })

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
const loginNotice = ref('')
const silences = ref<Silence[]>([])
const silencePending = ref(false)
const silenceResetToken = ref(0)
const hiddenConfig = shallowRef<HiddenConfig>({ globalModels: [], personal: [] })
const showHidden = ref(false)
const alertRules = ref<AlertRule[]>([])
const alertRulePending = ref(false)
const alertDraftSeed = ref<AlertDraftSeed | null>(null)
const refreshing = ref(false)
const mastheadEl = ref<HTMLElement>()
const audit = ref<InstanceType<typeof AuditPage>>()
const settings = ref<InstanceType<typeof SettingsPage>>()
const machineSearchInput = ref<HTMLInputElement>()
const faultSearchInput = ref<HTMLInputElement>()
let sessionChecked = false
let lastMonitorTab: Tab = 'machines'
const pollError = ref('')
const actionError = ref('')
const accessExpired = ref(false)
const error = computed(() => pollError.value || actionError.value)
const detailError = ref('')
const hint = ref('')
const tab = ref<Tab>('machines')
const overview = ref<Overview | null>(null)
const fleet = ref<InstanceType<typeof FleetWindow>>()
// 接口快照只读。进度更新不应使名称索引、筛选和分组失效，卡片始终按 ID 取最新遥测。
const machines = shallowRef<Machine[]>([])
const catalog = shallowRef<Machine[]>([])
const operating = shallowRef<Machine[]>([])
const collator = new Intl.Collator('zh-CN')

function publishMachines(next: Machine[]) {
  const prev = machines.value
  if (next === prev) return
  let catalogChanged = prev.length !== next.length
  let stateChanged = false
  for (let i = 0; !catalogChanged && i < next.length; i++) {
    const a = prev[i], b = next[i]
    if (a === b) continue
    catalogChanged = a.machineId !== b.machineId || a.alias !== b.alias || a.name !== b.name
      || a.display?.name !== b.display?.name || a.machineClass !== b.machineClass || a.modelKey !== b.modelKey
      || a.metaId !== b.metaId || a.dimension !== b.dimension || a.x !== b.x || a.y !== b.y || a.z !== b.z
      || a.energyKind !== b.energyKind || a.voltageTier !== b.voltageTier || a.groupId !== b.groupId
      || (lower(a.availability) === 'removed') !== (lower(b.availability) === 'removed')
    if (a.availability !== b.availability || a.activity !== b.activity || a.faultKind !== b.faultKind) stateChanged = true
  }
  if (catalogChanged) {
    catalog.value = next
    warmMachineSearch(next)
  }
  if (catalogChanged || stateChanged) operating.value = next
  machines.value = next
}
const groups = shallowRef<Group[]>([])
const favorites = shallowRef(new Set<string>())
const currentFaults = shallowRef<Fault[]>([])
const pastFaults = shallowRef<Fault[]>([])
const faultCursor = ref('')
const pastFaultCursor = ref('')
const faultPages = [1, 1]
const faultRevisions = ['', '']
const faultRequests = [0, 0]
const faultAppending = ref([false, false])
const statistics = ref<Statistics | null>(null)
const selectedId = ref('')
const selectedFaultId = ref('')
let selectedFaultTab: 'faults' | 'history' | null = null
const selectedFaultSummary = ref<Fault>()
const faultDetail = ref<Fault | null>(null)
const faultDetailError = ref('')
const faultDetailLoading = ref(false)
const detail = ref<Machine | null>(null)
const history = ref<History | null>(null)
const historyLoading = ref(false)
const machineFaults = ref<Fault[]>([])
const machineFaultsCursor = ref('')
const machineFaultsError = ref('')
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

function setFaultGroup(value: string | string[]) {
  if (typeof value !== 'string' || value === faultGroup.value) return false
  faultGroup.value = value
  resetFaultList(false)
  resetFaultList(true)
  clearFaultSelection()
  return true
}

function clearFaultSelection() {
  faultRead?.abort()
  faultEpoch++
  selectedFaultTab = null
  selectedFaultId.value = ''
  selectedFaultSummary.value = undefined
  faultDetail.value = null
  faultDetailError.value = ''
  faultDetailLoading.value = false
  mobileDetail.value = false
}

function changeFaultGroup(value: string | string[]) {
  if (setFaultGroup(value)) void refresh()
}

const now = ref(Date.now())
let pollTimer: ReturnType<typeof setTimeout> | undefined
let clockTimer: ReturnType<typeof setInterval> | undefined
let hintTimer: ReturnType<typeof setTimeout> | undefined
let mastheadObserver: ResizeObserver | null = null
let refreshRead: AbortController | undefined
let detailRead: AbortController | undefined
let faultRead: AbortController | undefined
let inspectTimer: number | undefined
let refreshEpoch = 0
let detailEpoch = 0
let faultEpoch = 0
let nearbyEpoch = 0
let lastMetaRefreshAt = 0
let lastDetailHistoryAt = 0
let lastDetailHistoryId = ''
const FOREGROUND_POLL_MS = 3000
const HIDDEN_POLL_MS = 15000
const META_POLL_MS = 30000
const DETAIL_HISTORY_POLL_MS = 10000

function flashHint(text: string) {
  hint.value = text
  clearTimeout(hintTimer)
  if (text) {
    hintTimer = setTimeout(() => {
      if (hint.value === text) hint.value = ''
    }, 2800)
  }
}

const groupMap = computed(() => new Map(groups.value.map(g => [String(g.id), g.name])))
const globalHiddenSet = computed(() => new Set(hiddenConfig.value.globalModels.map(m => m.modelKey)))
const personalHiddenMachineMap = computed(() => {
  const map = new Map<string, number>()
  for (const item of hiddenConfig.value.personal) {
    if (item.scope === 'MACHINE') map.set(item.targetKey, item.id)
  }
  return map
})
const personalHiddenModelSet = computed(() => {
  const set = new Set<string>()
  for (const item of hiddenConfig.value.personal) {
    if (item.scope === 'MODEL') set.add(item.targetKey)
  }
  return set
})

function hiddenReason(machine: Machine) {
  if (lower(machine.availability) === 'removed') return '已移除'
  const modelKey = machineModelKey(machine)
  if (modelKey && globalHiddenSet.value.has(modelKey)) return '全局隐藏'
  if (personalHiddenMachineMap.value.has(machine.machineId) || (modelKey && personalHiddenModelSet.value.has(modelKey))) {
    return '个人隐藏'
  }
  return ''
}

const hiddenCounts = computed(() => {
  let removed = 0, hidden = 0
  for (const m of catalog.value) {
    if (lower(m.availability) === 'removed') removed++
    else if (hiddenReason(m)) hidden++
  }
  return { total: removed + hidden, hidden }
})
const unloadedCount = computed(() => {
  if (overview.value?.unloaded != null) return overview.value.unloaded
  if (!catalog.value.length && overview.value?.discovered !== 0) return null
  return operating.value.filter(machine => lower(machine.availability) === 'unloaded').length
})
const browserDimensions = computed(() => [...new Set(catalog.value.map(machine => machine.dimension))].sort((a, b) => a - b))
const browserModels = computed(() => {
  // 同一多方块型号可能接入不同等级的能源仓，型号筛选会同时选中这些等级。
  const tiers = new Map<string, Set<string>>()
  for (const machine of catalog.value) {
    const key = machineModelKey(machine)
    if (!key || lower(machine.availability) === 'removed') continue
    const levels = tiers.get(key)
    const level = voltageGroupName(machine)
    if (levels) levels.add(level)
    else tiers.set(key, new Set([level]))
  }
  return machineModelOptions(catalog.value).map(model => {
    const levels = tiers.get(model.key)!
    return { ...model, label: model.label + ' · ' + voltageGroupOrder.filter(tier => levels.has(tier)).join(' / ') }
  })
})
const dimensionSelectOptions = computed<SelectOption[]>(() => [
  { value: '', label: '所有维度' },
  ...browserDimensions.value.map(dim => ({ value: String(dim), label: dimensionName(dim), sublabel: `DIM ${dim}` })),
])
const groupSelectOptions = computed<SelectOption[]>(() => [
  { value: '', label: '所有分组' },
  ...groups.value.map(item => ({ value: String(item.id), label: item.name })),
])
const modelFilterSelectOptions = computed<SelectOption[]>(() => [
  { value: '', label: '所有机器型号' },
  ...browserModels.value.map(item => ({
    value: item.key,
    label: item.label,
    sublabel: item.key,
    badge: `${item.count} 台`,
    searchText: `${item.label} ${item.key}`,
  })),
])
function byMachineId(rows: Machine[]) {
  const map = new Map<string, Machine>()
  for (const m of rows) map.set(m.machineId, m)
  return map
}
const machineMap = computed(() => byMachineId(machines.value))
const catalogMap = computed(() => byMachineId(catalog.value))
const selected = computed(() => detail.value?.machineId === selectedId.value ? detail.value : machineMap.value.get(selectedId.value))
function machineDistance(machine: Machine): number | null {
  const anchor = nearbyAnchor.value
  if (!anchor || machine.dimension !== anchor.dimension) return null
  return Math.hypot((machine.x + 0.5) - anchor.x, (machine.y + 0.5) - anchor.y, (machine.z + 0.5) - anchor.z)
}

function clearNearby() {
  nearbyEpoch++
  nearbyLoading.value = false
  nearbyAnchor.value = null
  if (order.value === 'distance') {
    order.value = previousOrderBeforeNearby.value && previousOrderBeforeNearby.value !== 'distance'
      ? previousOrderBeforeNearby.value
      : 'name'
  }
  previousOrderBeforeNearby.value = null
}

watch(dimension, value => {
  if (value && nearbyAnchor.value && value !== String(nearbyAnchor.value.dimension)) {
    clearNearby()
  }
})

async function locateNearby(recenter = false) {
  if (!recenter && nearbyAnchor.value) {
    clearNearby()
    return
  }
  if (!ensureBoundAccount()) return
  const token = user.value?.csrfToken
  const epoch = ++nearbyEpoch
  nearbyLoading.value = true
  actionError.value = ''
  try {
    const loc = await request<PlayerLocation>('/me/location')
    if (epoch !== nearbyEpoch || user.value?.csrfToken !== token) return
    if (dimension.value && dimension.value !== String(loc.dimension)) {
      dimension.value = ''
    }
    const wasActive = !!nearbyAnchor.value
    nearbyAnchor.value = loc
    if (!wasActive) {
      previousOrderBeforeNearby.value = order.value
      order.value = 'distance'
    }
    flashHint(`已定位：${dimensionName(loc.dimension)} (${Math.round(loc.x)}, ${Math.round(loc.y)}, ${Math.round(loc.z)})`)
  } catch (ex) {
    if (epoch !== nearbyEpoch || user.value?.csrfToken !== token) return
    if (unauthorized(ex)) signedOut()
    else noteActionFailure(ex)
  } finally {
    if (epoch === nearbyEpoch) nearbyLoading.value = false
  }
}

const nearbyInRangeCount = computed(() => {
  const anchor = nearbyAnchor.value
  if (!anchor) return 0
  const radius = nearbyRadius.value
  let count = 0
  for (const machine of catalog.value) {
    if (!(showHidden.value || status.value === 'removed' || !hiddenReason(machine))) continue
    const dist = machineDistance(machine)
    if (dist !== null && dist <= radius) count++
  }
  return count
})

const activeMachineFilters = computed(() =>
  [search.value.trim(), status.value, dimension.value, group.value, machineType.value, energy.value,
    favoritesOnly.value ? '1' : '', nearbyAnchor.value ? 'nearby' : '']
    .filter(Boolean).length,
)

function resetMachineFilters() {
  search.value = ''
  status.value = ''
  dimension.value = ''
  group.value = ''
  machineType.value = ''
  energy.value = ''
  favoritesOnly.value = false
  clearNearby()
}

function knownMachineName(id: string, storedName?: string) {
  const machine = catalogMap.value.get(id)
  if (!machine) return storedName || '机器 ' + id.slice(0, 8)
  if (machine.alias?.trim() || machine.display?.name?.trim()) return machineName(machine)
  return storedName || machineName(machine)
}

function hasMachineSnapshot(row: { machineId: string; machinePresent?: boolean; availability?: string }) {
  return row.machinePresent ?? (catalogMap.value.has(row.machineId)
    || ['loaded', 'unloaded', 'removed'].includes(lower(row.availability)))
}

const faultList = computed(() => tab.value === 'history' ? pastFaults.value : currentFaults.value)
const activeFaultCursor = computed(() => tab.value === 'history' ? pastFaultCursor.value : faultCursor.value)
const activeFaultAppending = computed(() => faultAppending.value[tab.value === 'history' ? 1 : 0])
const hasLocalFaultFilter = computed(() => Boolean(faultText.value.trim() || acknowledged.value || faultKind.value
  || faultDimension.value || faultSilence.value))
const selectedFault = computed(() => {
  if (faultDetail.value && faultId(faultDetail.value) === selectedFaultId.value) return faultDetail.value
  return faultList.value.find(fault => faultId(fault) === selectedFaultId.value) ?? selectedFaultSummary.value
})
const faultKinds = computed(() => [...new Set([faultKind.value,
  ...faultList.value.map(row => row.faultKind ?? row.kind)].filter((kind): kind is string => !!kind))])
const faultKindSelectOptions = computed<SelectOption[]>(() => [
  { value: '', label: '所有故障类型' },
  ...faultKinds.value.map(kind => {
    const label = faultName({ machineId: '', kind, startedAt: 0 })
    return { value: kind, label, searchText: `${label} ${kind}` }
  }),
])
const activeFaultFilters = computed(() =>
  [faultText.value.trim(), faultDimension.value, faultGroup.value, faultKind.value, acknowledged.value, faultSilence.value]
    .filter(Boolean).length,
)
function resetFaultFilters(refreshList = true) {
  faultText.value = ''
  faultDimension.value = ''
  faultKind.value = ''
  acknowledged.value = ''
  faultSilence.value = ''
  if (setFaultGroup('') && refreshList) void refresh()
}
const visibleFaults = computed(() => faultList.value.filter(fault => {
  const machine = catalogMap.value.get(fault.machineId)
  const text = [fault.machineName, fault.name, faultName(fault), machine?.alias, machine?.display?.name,
    machine?.name, fault.gtReason].filter(Boolean).join(' ')
  return (!faultText.value || matchesSearchText(text, faultText.value))
    && (!acknowledged.value || (!!fault.acknowledgedAt === (acknowledged.value === 'yes')))
    && (!faultKind.value || (fault.faultKind ?? fault.kind) === faultKind.value)
    && (!faultDimension.value || String(fault.dimension ?? machine?.dimension) === faultDimension.value)
    && (!faultSilence.value || !!fault.silenced === (faultSilence.value === 'yes'))
}))

// 中文排序开销较高，复用按名称排列的下标。后续的稳定排序保留同名机器的接口顺序。
const nameOrder = computed(() => {
  const labels = catalog.value.map(machineName)
  return labels.map((_, i) => i).sort((i, j) => collator.compare(labels[i], labels[j]))
})
const orderedMachines = computed(() => {
  const orders = order.value
  const current = operating.value
  const rows = orders === 'recent' ? [...machines.value] : nameOrder.value.map(i => current[i])
  if (orders === 'distance' && nearbyAnchor.value) {
    const distances = new Map<string, number>()
    for (const m of rows) distances.set(m.machineId, machineDistance(m) ?? Number.POSITIVE_INFINITY)
    return rows.sort((a, b) => {
      const diff = distances.get(a.machineId)! - distances.get(b.machineId)!
      return Math.abs(diff) > 1e-4 ? diff : 0
    })
  }
  if (orders === 'recent') rows.sort((a, b) => b.observedAt - a.observedAt)
  if (orders === 'status') rows.sort((a, b) => machineState(a).localeCompare(machineState(b)))
  if (!favorites.value.size) return rows
  const first: Machine[] = [], rest: Machine[] = []
  for (const m of rows) (favorites.value.has(m.machineId) ? first : rest).push(m)
  return first.concat(rest)
})
const visibleMachines = computed(() => {
  const anchor = nearbyAnchor.value
  const radius = nearbyRadius.value
  const match = search.value.trim() ? machineMatcher(search.value) : null
  const indexed = catalogMap.value
  const state = status.value, dim = dimension.value, model = machineType.value, groupId = group.value
  const fuel = energy.value, onlyFavorites = favoritesOnly.value, all = showHidden.value || state === 'removed'
  return orderedMachines.value.filter(machine => {
    if (anchor) {
      const dist = machineDistance(machine)
      if (dist === null || dist > radius) return false
    }
    return (all || !hiddenReason(machine))
      && (!state || (state === 'faulted' ? machineHasFault(machine) : machineState(machine) === state))
      && (!dim || String(machine.dimension) === dim)
      && (!groupId || String(machine.groupId) === groupId)
      && (!model || machineModelKey(machine) === model)
      && (!fuel || lower(machine.energyKind) === fuel)
      && (!onlyFavorites || favorites.value.has(machine.machineId))
      && (!match || match(indexed.get(machine.machineId)!))
  })
})

function modelBucketKey(machine: Machine) {
  const label = machine.display?.name || machine.name || '未知机器'
  return machineModelKey(machine) || `name:${label}`
}

const isDistanceOrder = computed(() => order.value === 'distance' && Boolean(nearbyAnchor.value))

// 等级顺序与 GregTech 的 GTValues.VN 一致。
const voltageTiers = ['ULV', 'LV', 'MV', 'HV', 'EV', 'IV', 'LuV', 'ZPM', 'UV', 'UHV', 'UEV', 'UIV', 'UMV', 'UXV', 'MAX', 'MAX+']
const voltageGroupOrder = [...voltageTiers.slice().reverse(), '蒸汽', '未知电压']

function voltageGroupName(machine: Machine) {
  if (lower(machine.energyKind) === 'steam') return '蒸汽'
  const tier = machine.voltageTier
  return typeof tier === 'number' && Number.isInteger(tier) ? voltageTiers[tier] ?? '未知电压' : '未知电压'
}

const visibleModelCount = computed(() => new Set(visibleMachines.value.map(modelBucketKey)).size)

const voltageGroups = computed(() => {
  if (!groupByModel.value) return []
  const byVoltage = new Map<string, Machine[]>()
  for (const machine of visibleMachines.value) {
    const voltage = voltageGroupName(machine)
    const rows = byVoltage.get(voltage)
    if (rows) rows.push(machine)
    else byVoltage.set(voltage, [machine])
  }
  return voltageGroupOrder.flatMap(voltage => {
    const rows = byVoltage.get(voltage)
    return rows ? [{ voltage, count: rows.length, sections: modelSections(modelBuckets(rows, voltage)) }] : []
  })
})

// 巡检顺序与屏幕上的电压、型号分区一致，定位折叠区域中的机器时自动展开。
const navigationRows = computed(() => groupByModel.value
  ? voltageGroups.value.flatMap(tier => tier.sections.flatMap(section =>
    [...section.groups, ...section.singles].flatMap(bucket => bucket.items)))
  : visibleMachines.value)

function modelBuckets(machines: Machine[], voltage: string): ModelBucket[] {
  const map = new Map<string, ModelBucket>()
  for (const machine of machines) {
    const label = machine.display?.name || machine.name || '未知机器'
    const key = `${voltage}:${modelBucketKey(machine)}`
    let bucket = map.get(key)
    if (!bucket) {
      bucket = { key, label, items: [], favorites: 0, running: 0, faulted: 0, blocked: 0, idle: 0, unloaded: 0, hidden: 0 }
      map.set(key, bucket)
    }
    bucket.items.push(machine)
    if (favorites.value.has(machine.machineId)) bucket.favorites++
    const st = machineState(machine)
    if (hiddenReason(machine)) bucket.hidden++
    if (machineHasFault(machine)) bucket.faulted++
    if (st === 'running') bucket.running++
    else if (st === 'blocked') bucket.blocked++
    else if (st === 'idle') bucket.idle++
    else if (st === 'unloaded') bucket.unloaded++
  }
  if (isDistanceOrder.value) {
    return [...map.values()].sort((a, b) => {
      const da = machineDistance(a.items[0]) ?? Number.POSITIVE_INFINITY
      const db = machineDistance(b.items[0]) ?? Number.POSITIVE_INFINITY
      if (Math.abs(da - db) > 1e-4) return da - db
      return collator.compare(a.label, b.label)
    })
  }
  return [...map.values()].sort((a, b) =>
    (Number(b.favorites > 0) - Number(a.favorites > 0))
    || (b.items.length - a.items.length)
    || collator.compare(a.label, b.label),
  )
}

function modelSections(all: ModelBucket[]) {
  if (isDistanceOrder.value) {
    const sections: { key: string; groups: ModelBucket[]; singles: ModelBucket[] }[] = []
    for (const bucket of all) {
      if (bucket.items.length > 1) {
        sections.push({ key: `group:${bucket.key}`, groups: [bucket], singles: [] })
      } else {
        const last = sections.at(-1)
        if (last && !last.groups.length) last.singles.push(bucket)
        else sections.push({ key: `singles:${bucket.key}`, groups: [], singles: [bucket] })
      }
    }
    return sections
  }
  return [
    {
      key: 'fav',
      groups: all.filter(b => b.items.length > 1 && b.favorites > 0),
      singles: all.filter(b => b.items.length === 1 && b.favorites > 0),
    },
    {
      key: 'rest',
      groups: all.filter(b => b.items.length > 1 && b.favorites === 0),
      singles: all.filter(b => b.items.length === 1 && b.favorites === 0),
    },
  ].filter(sec => sec.groups.length || sec.singles.length)
}

const searchExpandsGroups = computed(() => Boolean(search.value.trim()))

function isVoltageGroupExpanded(voltage: string) {
  return searchExpandsGroups.value || !collapsedVoltages.value.has(voltage)
}

function toggleVoltageGroup(voltage: string) {
  if (collapsedVoltages.value.has(voltage)) collapsedVoltages.value.delete(voltage)
  else collapsedVoltages.value.add(voltage)
}

function isModelGroupExpanded(key: string) {
  return searchExpandsGroups.value || expandedModels.value.has(key)
}

// Shift 选中两个端点之间已展开的机器。巡检可自动展开，批量全选则包含所有匹配项。
const expandedRows = computed(() => groupByModel.value
  ? voltageGroups.value.flatMap(tier => !isVoltageGroupExpanded(tier.voltage) ? [] : tier.sections.flatMap(section => [
      ...section.groups.flatMap(bucket => isModelGroupExpanded(bucket.key) ? bucket.items : []),
      ...section.singles.map(bucket => bucket.items[0]),
    ]))
  : visibleMachines.value)

function toggleModelGroup(key: string) {
  const next = new Set(expandedModels.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  expandedModels.value = next
}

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
  cancelDetail()
  lastDetailHistoryAt = 0
  clearMachineHistory()
  historyLoading.value = tab.value === 'machines' && Boolean(selectedId.value)
  statistics.value = null
  void refresh(true)
}

function clickKpi(kind: 'all' | 'unloaded' | 'running' | 'faulted') {
  if (tab.value !== 'machines') {
    if (kind === 'faulted') {
      go('faults')
      return
    }
    status.value = kind === 'all' ? '' : kind
    go('machines')
    return
  }
  if (kind === 'all') status.value = ''
  else if (kind === 'running') status.value = status.value === 'running' ? '' : 'running'
  else if (kind === 'faulted') status.value = status.value === 'faulted' ? '' : 'faulted'
  else if (kind === 'unloaded') status.value = status.value === 'unloaded' ? '' : 'unloaded'
}

let finishResize: (() => void) | undefined
function startSplitResize(event: PointerEvent) {
  const container = (event.currentTarget as HTMLElement | null)?.parentElement
  if (!container) return
  finishResize?.()
  draggingSplit.value = true
  const rect = container.getBoundingClientRect()
  let frame = 0, latest = split.value
  const commit = () => {
    frame = 0
    split.value = latest
  }
  const onMove = (move: PointerEvent) => {
    const pct = Math.round(((move.clientX - rect.left) / rect.width) * 100)
    latest = Math.max(40, Math.min(70, pct))
    if (!frame) frame = requestAnimationFrame(commit)
  }
  const onUp = () => {
    cancelAnimationFrame(frame)
    commit()
    draggingSplit.value = false
    window.removeEventListener('pointermove', onMove)
    window.removeEventListener('pointerup', onUp)
    window.removeEventListener('pointercancel', onUp)
    finishResize = undefined
  }
  finishResize = onUp
  window.addEventListener('pointermove', onMove)
  window.addEventListener('pointerup', onUp)
  window.addEventListener('pointercancel', onUp)
}

async function listMachines(signal: AbortSignal) {
  const result: Machine[] = []
  let after = ''
  for (let pageIndex = 0; pageIndex < 100; pageIndex++) {
    signal.throwIfAborted()
    const path = '/machines?limit=500&sort=id' + (after ? '&after=' + encodeURIComponent(after) : '')
    const page = await request<Page<Machine>>(path, 'GET', undefined, undefined, signal)
    result.push(...items(page))
    if (!page.nextCursor || page.nextCursor === after) return result
    after = page.nextCursor
  }
  throw new Error('机器列表超过浏览器分页范围')
}

async function listFaults(
  past: boolean, append = false, epoch?: number, time = buildRange(), onFailure: (ex: unknown) => void = noteFailure,
) {
  const index = past ? 1 : 0
  // 追加页独立于自动刷新，避免新轮询中断用户的“加载更多”。
  const signal = append ? undefined : refreshRead?.signal
  const cursor = past ? pastFaultCursor : faultCursor
  if (faultAppending.value[index] || (append && !cursor.value)) return
  const requestId = ++faultRequests[index]
  const query = new URLSearchParams({ limit: '100', state: past ? 'history' : 'current' })
  if (past) { query.set('from', String(time[0])); query.set('to', String(time[1])) }
  if (faultGroup.value) query.set('groupId', faultGroup.value)
  const target = past ? pastFaults : currentFaults
  if (append) faultAppending.value[index] = true
  try {
    const result = new Map((append ? target.value : []).map(row => [faultId(row), row]))
    let next = append ? cursor.value : ''
    let revision = append ? faultRevisions[index] : ''
    let fetched = 0
    do {
      if (next) query.set('cursor', next)
      const response = await request<(Page<Fault> & {revision?: string}) | Fault[]>('/faults?' + query, 'GET', undefined, undefined, signal)
      if (requestId !== faultRequests[index] || epoch !== undefined && epoch !== refreshEpoch) return
      const version = Array.isArray(response) ? '' : response.revision ?? ''
      if (!append && fetched === 0) {
        revision = version
        // 深翻页时保留已读范围。历史窗口向前滚动越过尾项、静音到期或后页变化均重新分页。
        if (version && version === faultRevisions[index] && faultPages[index] > 1
          && !Array.isArray(response) && response.nextCursor && items(response).length === 100
          && (!past || (target.value.at(-1)?.startedAt ?? 0) >= time[0])
          && items(response).every((row, i) => target.value[i] && faultId(row) === faultId(target.value[i]))) return
      } else if (version !== revision) revision = ''
      for (const row of items(response)) result.set(faultId(row), row)
      next = Array.isArray(response) ? '' : response.nextCursor ?? ''
      fetched++
    } while (!append && next && fetched < faultPages[index])
    target.value = [...result.values()]
    cursor.value = next
    faultRevisions[index] = revision
    faultPages[index] = append ? Math.min(25, faultPages[index] + 1) : fetched
  } catch (ex) {
    if (requestId === faultRequests[index] && (epoch === undefined || epoch === refreshEpoch)) onFailure(ex)
  } finally {
    if (append && requestId === faultRequests[index]) faultAppending.value[index] = false
  }
}

function markAccessExpired() {
  if (accessExpired.value) return
  accessExpired.value = true
  pollError.value = '外层访问授权已过期，请刷新页面重新完成验证。'
  refreshEpoch++
  cancelDetail()
  faultRead?.abort()
  clearTimeout(pollTimer)
}

function noteFailure(ex: unknown) {
  if (isAccessExpired(ex)) markAccessExpired()
  else if (!accessExpired.value) pollError.value = message(ex)
}

function noteActionFailure(ex: unknown) {
  if (isAccessExpired(ex)) {
    noteFailure(ex)
    return
  }
  actionError.value = message(ex)
}

function reloadPage() {
  window.location.reload()
}

function unauthorized(ex: unknown) {
  return isUnauthorized(ex)
}

function updateUser(next: User | null) {
  const previous = user.value
  const changedAccount = previous?.csrfToken !== next?.csrfToken || previous?.accountId !== next?.accountId
  const changedBinding = isAccountBound(previous) !== isAccountBound(next) || previous?.playerId !== next?.playerId
  if (changedAccount || changedBinding) endBatch()
  if (changedAccount) {
    clearApiCache()
    lastMetaRefreshAt = 0
    clearNearby()
    favorites.value = new Set()
    favoritesOnly.value = false
    alertRules.value = []
    alertDraftSeed.value = null
    flashHint('')
  }
  if ((changedAccount || !isAccountBound(next)) && hiddenConfig.value.personal.length) {
    hiddenConfig.value = { globalModels: hiddenConfig.value.globalModels, personal: [] }
  }
  if (!isAccountBound(next)) {
    alertRules.value = []
    alertDraftSeed.value = null
    ruleView.value = 'silences'
  }
  if (!isAccountBound(next) && tab.value === 'audit' && next?.role !== 'admin') tab.value = lastMonitorTab
  if (changedAccount || previous?.role !== next?.role) {
    faultRead?.abort()
    faultEpoch++
    faultDetailLoading.value = false
    if (faultDetail.value) faultDetail.value = { ...faultDetail.value, deliveries: undefined, notification: undefined }
  }
  user.value = next
  return changedAccount || changedBinding
}

function signedIn(next: User) {
  loginOpen.value = false
  loginNotice.value = ''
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
  loginNotice.value = ''
  loginOpen.value = true
}

function onPasswordChanged() {
  signedOut()
  loginNotice.value = '密码已修改，请使用新密码重新登录。'
  loginOpen.value = true
}

async function refresh(forceMeta = true) {
  if (accessExpired.value) return
  const epoch = ++refreshEpoch
  refreshRead?.abort()
  refreshRead = new AbortController()
  const { signal } = refreshRead
  const read = <T,>(path: string) => request<T>(path, 'GET', undefined, undefined, signal)
  clearTimeout(pollTimer)
  let cycleError = ''
  const recordCycleFailure = (ex: unknown) => {
    if (isAccessExpired(ex)) markAccessExpired()
    else cycleError = message(ex)
  }
  const page = tab.value
  const startingUser = user.value
  const time = buildRange()
  const statsPage = page === 'history' && historyView.value === 'stats'
  const energyPage = page === 'history' && historyView.value === 'energy'
  const monitorPage = page !== 'settings' && page !== 'audit' && page !== 'rules' && !energyPage
  const startingBound = isAccountBound(startingUser)
  const nowMs = Date.now()
  const fetchMeta = forceMeta || !lastMetaRefreshAt || (nowMs - lastMetaRefreshAt >= META_POLL_MS)
  const fetchAlertRules = page === 'rules' && startingBound
  const fetchIdentity = fetchMeta || !sessionChecked || page === 'settings' || (Boolean(startingUser) && !startingBound)
  let metaOk = true
  let identityConfirmed = false
  // 非监控页只用机器目录。旧服务端分别读列表与概览，单项失败时仍可使用另一项。
  const needsMachines = monitorPage || page !== 'audit' && !energyPage && (fetchMeta || !machines.value.length)
  const snapshot = needsMachines ? fetchFleet(signal) : Promise.resolve(null)
  const monitoring = Promise.allSettled([
    monitorPage || energyPage && fetchMeta ? snapshot.then(result => result?.overview ?? read<Overview>('/overview')) : Promise.resolve(null),
    needsMachines ? snapshot.then(result => result?.machines ?? listMachines(signal)) : Promise.resolve(null),
    fetchMeta ? read<Group[] | Page<Group>>('/groups') : Promise.resolve(null),
    page === 'faults' ? listFaults(false, false, epoch, time, recordCycleFailure) : Promise.resolve(),
    statsPage ? listFaults(true, false, epoch, time, recordCycleFailure) : Promise.resolve(),
    statsPage ? read<Statistics>('/statistics' + rangeQuery(time)) : Promise.resolve(null),
    page === 'rules' ? read<Silence[] | Page<Silence>>('/silences') : Promise.resolve(null),
    fetchMeta ? read<HiddenConfig>('/hidden') : Promise.resolve(null),
  ] as const).then(([summary, list, groupResult, , , stats, rules, hiddenResult]) => {
    if (epoch !== refreshEpoch) return
    if (summary.status === 'fulfilled') { if (summary.value) overview.value = summary.value }
    else recordCycleFailure(summary.reason)
    if (list.status === 'fulfilled') { if (list.value) publishMachines(list.value) }
    else recordCycleFailure(list.reason)
    if (groupResult.status === 'fulfilled') {
      if (groupResult.value) groups.value = items(groupResult.value)
    }
    else { metaOk = false; recordCycleFailure(groupResult.reason) }
    if (stats.status === 'fulfilled') { if (statsPage) statistics.value = stats.value }
    else if (page === 'history') recordCycleFailure(stats.reason)
    if (rules.status === 'fulfilled') { if (rules.value) silences.value = items(rules.value) }
    else recordCycleFailure(rules.reason)
    if (hiddenResult.status === 'fulfilled' && hiddenResult.value) {
      hiddenConfig.value = {
        globalModels: Array.isArray(hiddenResult.value.globalModels) ? hiddenResult.value.globalModels : [],
        personal: hiddenConfig.value.personal,
      }
      return Array.isArray(hiddenResult.value.personal) ? hiddenResult.value.personal : []
    } else if (hiddenResult.status === 'rejected') {
      metaOk = false
    }
  })
  const identityCheck = (fetchIdentity || fetchMeta || fetchAlertRules)
    ? Promise.allSettled([
        fetchIdentity && (startingUser || !sessionChecked) ? read<User>('/auth/me') : Promise.resolve(null),
        fetchMeta && page === 'machines' && startingBound ? read<string[] | Page<string>>('/me/favorites') : Promise.resolve(null),
        fetchAlertRules ? read<AlertRule[] | Page<AlertRule>>('/alert-rules') : Promise.resolve(null),
      ] as const).then(([identity, favoriteResult, alertRuleResult]) => {
        if (epoch !== refreshEpoch) return false
        let nextUser = startingUser
        if (identity.status === 'fulfilled') {
          if (identity.value) {
            nextUser = identity.value
            identityConfirmed = true
          }
          sessionChecked = true
        } else if (unauthorized(identity.reason)) {
          nextUser = null
          sessionChecked = true
        } else {
          metaOk = false
          if (startingUser || isAccessExpired(identity.reason)) recordCycleFailure(identity.reason)
        }
        if (favoriteResult.status === 'rejected' && unauthorized(favoriteResult.reason)
          && nextUser?.csrfToken === startingUser?.csrfToken) nextUser = null
        if (alertRuleResult.status === 'rejected' && unauthorized(alertRuleResult.reason)
          && nextUser?.csrfToken === startingUser?.csrfToken) nextUser = null
        const changedAccount = updateUser(nextUser)
        if (!changedAccount) {
          if (favoriteResult.status === 'fulfilled' && favoriteResult.value) {
            const ids = items(favoriteResult.value)
            if (ids.length !== favorites.value.size || ids.some(id => !favorites.value.has(id))) favorites.value = new Set(ids)
          }
          if (favoriteResult.status === 'rejected' && !unauthorized(favoriteResult.reason)
            && !(favoriteResult.reason instanceof ApiError && favoriteResult.reason.code === 'account_binding_required')) {
            metaOk = false
            recordCycleFailure(favoriteResult.reason)
          }
          if (alertRuleResult.status === 'fulfilled' && alertRuleResult.value && isAccountBound(nextUser)) {
            alertRules.value = items(alertRuleResult.value)
          }
          if (alertRuleResult.status === 'rejected' && !unauthorized(alertRuleResult.reason)
            && !(alertRuleResult.reason instanceof ApiError && alertRuleResult.reason.code === 'account_binding_required')) {
            metaOk = false
            recordCycleFailure(alertRuleResult.reason)
          }
        }
        return changedAccount
      })
    : Promise.resolve(false)
  const [personalHidden, changedAccount] = await Promise.all([monitoring, identityCheck])
  if (epoch !== refreshEpoch) return
  // 公共隐藏规则可先显示，个人规则等同一轮会话校验通过后再用。
  if (personalHidden && identityConfirmed && !changedAccount && isAccountBound(user.value)) {
    hiddenConfig.value = { globalModels: hiddenConfig.value.globalModels, personal: personalHidden }
  }
  pollError.value = cycleError
  if (fetchMeta && metaOk) lastMetaRefreshAt = nowMs
  if (tab.value !== page || changedAccount && user.value
    && (page === 'machines' || page === 'flow' || page === 'rules' || page === 'settings')) {
    void refresh(true)
    return
  }
  if (page === 'machines' && mobileDetail.value && selectedId.value && !inspectTimer) await loadDetail(time, true, forceMeta)
  if ((page === 'faults' || statsPage) && selectedFaultId.value) await loadFault(selectedFaultId.value)
  if (page === 'settings' && fetchMeta && !forceMeta) void settings.value?.reload()
  if (epoch === refreshEpoch && !accessExpired.value) {
    pollTimer = setTimeout(() => void refresh(false), document.visibilityState === 'hidden' ? HIDDEN_POLL_MS : FOREGROUND_POLL_MS)
  }
}

async function manualRefresh() {
  if (accessExpired.value) return
  refreshing.value = true
  actionError.value = ''
  lastDetailHistoryAt = 0
  try {
    await refresh(true)
    if (!accessExpired.value) {
      await recipeHistory.value?.reload()
      await energyHistory.value?.reload()
      audit.value?.reload()
      await settings.value?.reload()
    }
  } finally {
    refreshing.value = false
  }
}

function rangeQuery([from, to]: TimeRange) {
  return '?from=' + from + '&to=' + to + '&limit=100'
}

function clearMachineHistory() {
  history.value = null
  machineFaults.value = []
  machineFaultsCursor.value = ''
  detailError.value = ''
  machineFaultsError.value = ''
}

function cancelDetail() {
  detailEpoch++
  clearTimeout(inspectTimer)
  inspectTimer = undefined
  detailRead?.abort()
  detailRead = undefined
  historyLoading.value = false
}
watch(mobileDetail, open => {
  if (open) return
  cancelDetail()
  // 收起时停止轮询详情。重开同一台机器也应先显示目录中的最新分组与备注。
  detail.value = null
  if (window.innerWidth <= 820 && tab.value === 'machines' && selectedId.value && !multi.value) {
    void fleet.value?.locate(selectedId.value)
  }
}, { flush: 'post' })

async function loadDetail(time = buildRange(), silent = false, forceHistory = !silent) {
  let id = selectedId.value
  if (!id) return
  const epoch = ++detailEpoch
  detailRead?.abort()
  detailRead = new AbortController()
  const { signal } = detailRead
  const read = <T,>(path: string) => request<T>(path, 'GET', undefined, undefined, signal)
  const nowMs = Date.now()
  const fetchHistory = forceHistory || lastDetailHistoryId !== id || !history.value
    || (nowMs - lastDetailHistoryAt >= DETAIL_HISTORY_POLL_MS)
  if (fetchHistory && (!silent || !history.value)) historyLoading.value = true
  const faultUrl = `/faults?state=all&machineId=${encodeURIComponent(id)}&from=${time[0]}&to=${time[1]}&limit=100`
  // 实时详情先到即可展示，长区间历史查询不会阻塞本机配方。
  const snapshot = read<Machine>('/machines/' + id)
  const historyRead = fetchHistory ? Promise.allSettled([
    read<History>('/machines/' + id + '/history' + rangeQuery(time)),
    read<Page<Fault> | Fault[]>(faultUrl),
  ] as const) : null
  try {
    const machine = await snapshot
    if (epoch !== detailEpoch || id !== selectedId.value) return
    if (machine.machineId !== id) {
      // 历史和故障接口同样接受旧 ID，沿用在途请求，后续编辑切换到当前身份。
      id = machine.machineId
      selectedId.value = id
      const target = machineMap.value.get(id)
      if (target) {
        revealMachine(target)
        void nextTick(() => {
          if (epoch === detailEpoch && selectedId.value === id) void fleet.value?.locate(id)
        })
      }
    }
    detail.value = machine
  } catch (error) {
    if (epoch !== detailEpoch || id !== selectedId.value) return
    if (error instanceof ApiError && error.status === 404) {
      cancelDetail()
      selectedId.value = ''
      detail.value = null
      clearMachineHistory()
      mobileDetail.value = false
      actionError.value = '暂无可查看的机器快照。'
      return
    }
    noteFailure(error)
  }
  if (!historyRead) return
  const [historyResult, faultsResult] = await historyRead
  if (epoch !== detailEpoch || id !== selectedId.value) return
  historyLoading.value = false
  if (historyResult.status === 'fulfilled' && faultsResult.status === 'fulfilled') {
    lastDetailHistoryAt = nowMs
    lastDetailHistoryId = id
  }
  detailError.value = historyResult.status === 'rejected' ? message(historyResult.reason) : ''
  machineFaultsError.value = faultsResult.status === 'rejected' ? message(faultsResult.reason) : ''
  if (historyResult.status === 'fulfilled') history.value = historyResult.value
  if (faultsResult.status === 'fulfilled') {
    const val = faultsResult.value
    machineFaults.value = items(val)
    machineFaultsCursor.value = Array.isArray(val) ? '' : (val.nextCursor ?? '')
  }
}

const flowBoard = computed(() => ({
  machines: machines.value.filter(m => !hiddenReason(m)), voltage: voltageGroupName, iconPack: iconPack.value, choose: openMachine,
}))

const board = computed(() => ({
  fullNames: fullNames.value, density: density.value, grouped: groupByModel.value, compact: compact.value, selected: selectedId.value,
  multi: multi.value, checked: checked.value, groups: groupMap.value,
  favorites: favorites.value, iconPack: iconPack.value, hidden: hiddenReason,
  distance: nearbyAnchor.value ? machineDistance : undefined,
  voltage: voltageGroupName, choose, favorite, check, canSelect,
}))

function beginBatch() {
  if (!ensureBoundAccount()) return false
  actionError.value = ''
  multi.value = true
  mobileDetail.value = false
  return true
}
function endBatch() {
  checked.value = new Set()
  anchorId = ''
  multi.value = false
}
function canSelect(id: string) {
  return machineMap.value.get(id)?.availability !== 'REMOVED' || checked.value.has(id)
}

function toggleSet(ids: string[]) {
  const remove = ids.every(id => checked.value.has(id))
  for (const id of ids) {
    if (remove) checked.value.delete(id)
    else checked.value.add(id)
  }
}
function check(id: string, range: boolean) {
  if (applying.value || !canSelect(id) || !multi.value && !beginBatch()) return
  if (range && anchorId) {
    const ids = expandedRows.value.map(m => m.machineId).filter(canSelect)
    const a = ids.indexOf(anchorId), b = ids.indexOf(id)
    if (a >= 0 && b >= 0) {
      for (const item of ids.slice(Math.min(a,b), Math.max(a,b)+1)) checked.value.add(item)
      return
    }
  }
  anchorId = id
  toggleSet([id])
}
async function applyBatch(patch: BatchPatch) {
  if (applying.value) return
  applying.value = true
  try {
    if (await mutation('/machines/batch','POST',patch)) {
      endBatch()
      flashHint('批量编辑已应用，共选择 ' + patch.ids.length + ' 台机器')
    } else if (accountBound.value && multi.value) await refresh()
  } finally { applying.value = false }
}
function showRecipes(id = '') {
  recipeMachine.value = id
  if (tab.value !== 'history' || historyView.value !== 'recipes') go('history', 'recipes')
}
function choose(id: string, navigating = false) {
  cancelDetail()
  if (selectedId.value !== id) {
    detail.value = null
    clearMachineHistory()
  }
  lastDetailHistoryAt = 0
  selectedId.value = id
  mobileDetail.value = true
  if (navigating) {
    // 连按时立即展示本地摘要，停在目标机台后再读取配方和历史。
    historyLoading.value = true
    inspectTimer = window.setTimeout(() => {
      inspectTimer = undefined
      void loadDetail()
    }, 90)
  } else void loadDetail()
}

async function inspect(id: string) {
  const machine = machineMap.value.get(id)
  if (!machine) return
  revealMachine(machine)
  choose(id, true)
  await nextTick()
  if (id === selectedId.value) await fleet.value?.locate(id)
}

function openFaultFromMachine(fault: Fault) {
  const id = faultId(fault)
  if (!id) return
  const targetTab: Tab = fault.endedAt ? 'history' : 'faults'
  resetFaultFilters(false)
  const listRef = fault.endedAt ? pastFaults : currentFaults
  if (!listRef.value.some(row => faultId(row) === id)) {
    listRef.value = [fault, ...listRef.value]
  }
  selectedFaultId.value = id
  selectedFaultTab = targetTab
  selectedFaultSummary.value = fault
  faultDetail.value = null
  faultDetailError.value = ''
  lastMonitorTab = targetTab
  historyView.value = 'stats'
  tab.value = targetTab
  mobileDetail.value = true
  cancelDetail()
  void loadFault(id)
  void refresh()
}

function revealMachine(target: Machine) {
  if (hiddenReason(target)) showHidden.value = true
  if (search.value && !matchesMachine(target, search.value)) search.value = ''
  if (status.value) {
    const matchesStatus = status.value === 'faulted' ? machineHasFault(target) : machineState(target) === status.value
    if (!matchesStatus) status.value = ''
  }
  if (dimension.value && String(target.dimension) !== dimension.value) dimension.value = ''
  if (group.value && String(target.groupId) !== group.value) group.value = ''
  if (machineType.value && machineModelKey(target) !== machineType.value) machineType.value = ''
  if (energy.value && lower(target.energyKind) !== energy.value) energy.value = ''
  if (favoritesOnly.value && !favorites.value.has(target.machineId)) favoritesOnly.value = false
  if (nearbyAnchor.value) {
    const dist = machineDistance(target)
    if (dist === null || dist > nearbyRadius.value) clearNearby()
  }
  if (groupByModel.value) {
    const voltage = voltageGroupName(target)
    collapsedVoltages.value.delete(voltage)
    expandedModels.value.add(`${voltage}:${modelBucketKey(target)}`)
  }
}

/** 从故障或统计列表原子跳转到目标机器，自动解除冲突筛选与隐藏并滚动定位。 */
async function openMachine(machineId: string) {
  const target = machineMap.value.get(machineId)
  if (target) revealMachine(target)
  if (selectedId.value !== machineId) {
    detail.value = null
    clearMachineHistory()
  }
  selectedId.value = machineId
  clearFaultSelection()
  lastMonitorTab = 'machines'
  tab.value = 'machines'
  mobileDetail.value = true
  await nextTick()
  const initialCard = await fleet.value?.locate(machineId)

  // 等待新的机器数据时，用户仍能操作列表。后续操作优先于这次定位。
  let viewChanged = false
  const stopWatching = watch(
    [tab, selectedId, mobileDetail, search, status, dimension, group, machineType, energy, favoritesOnly,
      showHidden, nearbyAnchor, nearbyRadius, groupByModel, order, density,
      () => collapsedVoltages.value.size, () => expandedModels.value.size],
    () => { viewChanged = true },
    { flush: 'sync', once: true },
  )
  try {
    await refresh()
  } finally {
    stopWatching()
  }
  if (viewChanged || tab.value !== 'machines' || selectedId.value !== machineId) return
  const resolved = machineMap.value.get(machineId)
  if (!resolved || (initialCard && initialCard.isConnected)) return
  // 首次拿到目标，或刷新后卡片换组、被筛选掉时，再按最新快照定位。
  revealMachine(resolved)
  await nextTick()
  await fleet.value?.locate(machineId)
}

function ensureBoundAccount() {
  if (!user.value) {
    loginOpen.value = true
    return false
  }
  if (!accountBound.value) {
    actionError.value = `请先在设置中绑定 ${missingBindingsText(user.value)} 后再使用此功能。`
    go('settings')
    return false
  }
  return true
}

async function togglePersonalHide(machine: Machine) {
  if (!ensureBoundAccount()) return
  const existingId = personalHiddenMachineMap.value.get(machine.machineId)
  if (existingId != null) {
    await mutation('/me/hidden/' + existingId, 'DELETE')
  } else {
    await mutation('/me/hidden', 'POST', {
      scope: 'MACHINE',
      targetKey: machine.machineId,
      label: machineOptionLabel(machine),
    })
  }
}

function createAlertForMachine(machine: Machine) {
  if (!ensureBoundAccount()) return
  alertDraftSeed.value = {
    scope: 'MACHINE',
    targetKey: machine.machineId,
    targetLabel: machineName(machine),
  }
  ruleView.value = 'alerts'
  go('rules')
}

async function changeAlertRule(path: string, method: string, data?: unknown, onSaved?: () => void) {
  if (alertRulePending.value) return
  alertRulePending.value = true
  try {
    const ok = await mutation(path, method, data)
    if (ok) onSaved?.()
  } finally { alertRulePending.value = false }
}

async function createQuickAlert(data: QuickAlertRequest): Promise<AlertRule | null> {
  if (!ensureBoundAccount()) return null
  const token = user.value?.csrfToken
  if (!token) return null
  try {
    const rule = await request<AlertRule>('/alert-rules/quick', 'POST', token, data)
    return user.value?.csrfToken === token ? rule : null
  } catch (ex) {
    if (user.value?.csrfToken !== token) return null
    if (unauthorized(ex)) {
      signedOut()
      return null
    }
    if (isAccessExpired(ex)) return null
    throw ex
  }
}

async function loadFault(id: string) {
  const epoch = ++faultEpoch
  faultRead?.abort()
  faultRead = new AbortController()
  faultDetailLoading.value = true
  try {
    const view = await request<Fault>('/faults/' + id, 'GET', undefined, undefined, faultRead.signal)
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
  selectedFaultSummary.value = faultList.value.find(row => faultId(row) === id)
  selectedFaultId.value = id
  selectedFaultTab = tab.value === 'history' ? 'history' : 'faults'
  mobileDetail.value = true
  faultDetail.value = null
  faultDetailError.value = ''
  void loadFault(id)
}

function go(next: Tab, view: HistoryView = 'stats') {
  if (tab.value !== next) flashHint('')
  if (next === 'history') historyView.value = view
  if (next === 'rules' && tab.value !== 'rules') ruleView.value = accountBound.value ? 'alerts' : 'silences'
  if (next === 'machines' || next === 'faults' || next === 'history' || next === 'flow') lastMonitorTab = next
  tab.value = next
  mobileDetail.value = false
  if (next !== 'machines') {
    if (multi.value) endBatch()
    cancelDetail()
  }
  if (selectedFaultTab && selectedFaultTab !== next) clearFaultSelection()
  void refresh()
}

async function mutation(path: string, method: string, data?: unknown, onConflict?: () => void) {
  if (!ensureBoundAccount()) return false
  const token = user.value?.csrfToken
  if (!token) { loginOpen.value = true; return false }
  flashHint('')
  actionError.value = ''
  try {
    await request(path, method, token, data)
    if (user.value?.csrfToken !== token) return false
    flashHint('已保存')
    await refresh()
    return true
  } catch (ex) {
    if (user.value?.csrfToken === token) {
      if (unauthorized(ex)) signedOut()
      else if (onConflict && ex instanceof ApiError && ex.status === 409) {
        onConflict()
        await refresh()
      }
      else noteActionFailure(ex)
    }
    return false
  }
}

async function changeSilence(path: string, method: string, data?: unknown, resetOnSuccess = false) {
  if (silencePending.value) return
  silencePending.value = true
  try {
    const ok = await mutation(path, method, data)
    if (ok && resetOnSuccess) silenceResetToken.value++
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
    else noteActionFailure(ex)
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
  faultRevisions[index] = ''
  faultAppending.value[index] = false
}

function onKeydown(event: KeyboardEvent) {
  if (document.querySelector('dialog[open]')) return
  if (event.key === 'Escape' && !event.defaultPrevented && tab.value === 'machines' && multi.value && !mobileDetail.value && !applying.value) {
    endBatch()
    return
  }
  if (event.key === '/' && !event.ctrlKey && !event.metaKey && !event.altKey) {
    const tag = (event.target as HTMLElement | null)?.tagName
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return
    if (tab.value === 'machines' && machineSearchInput.value) {
      event.preventDefault()
      machineSearchInput.value.focus()
    } else if (tab.value === 'history' && historyView.value === 'energy') {
      event.preventDefault()
      energyHistory.value?.focusSearch()
    } else if (tab.value === 'flow' || tab.value === 'history' && historyView.value === 'recipes') {
      event.preventDefault()
      document.querySelector<HTMLInputElement>('.energy input, .recipe-history .query input[type=search]')?.focus()
    } else if ((tab.value === 'faults' || tab.value === 'history') && faultSearchInput.value) {
      event.preventDefault()
      faultSearchInput.value.focus()
    }
  } else if (event.key === 'Escape' && !event.defaultPrevented && mobileDetail.value && !document.querySelector('dialog[open]')) {
    mobileDetail.value = false
  }
}

function syncClock() {
  clearInterval(clockTimer)
  if (!document.hidden) {
    now.value = Date.now()
    clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
  }
}

function onVisibilityChange() {
  syncClock()
  if (document.visibilityState === 'visible') void refresh()
}

function updateHeaderHeight() {
  if (!mastheadEl.value || typeof document === 'undefined') return
  const h = Math.round(mastheadEl.value.getBoundingClientRect().height)
  if (h > 0) document.documentElement.style.setProperty('--header-h', h + 'px')
}

onMounted(() => {
  setAccessExpiredHandler(markAccessExpired)
  syncClock()
  window.addEventListener('keydown', onKeydown)
  document.addEventListener('visibilitychange', onVisibilityChange)
  if (mastheadEl.value && typeof ResizeObserver !== 'undefined') {
    mastheadObserver = new ResizeObserver(updateHeaderHeight)
    mastheadObserver.observe(mastheadEl.value)
    updateHeaderHeight()
  }
  void refresh()
})
onBeforeUnmount(() => {
  setAccessExpiredHandler(null)
  clearTimeout(pollTimer)
  clearTimeout(hintTimer)
  clearInterval(clockTimer)
  mastheadObserver?.disconnect()
  window.removeEventListener('keydown', onKeydown)
  document.removeEventListener('visibilitychange', onVisibilityChange)
  refreshEpoch++
  refreshRead?.abort()
  cancelDetail()
  faultRead?.abort()
  finishResize?.()
  faultEpoch++
})
</script>

<template>
  <div class="app" :data-theme="theme" :style="themeStyle">
    <header ref="mastheadEl" class="masthead">
      <div class="masthead-inner">
        <div class="brand">
          <span class="brand-mark" aria-hidden="true">
            <UiIcon name="brand" :size="18" />
          </span>
          <div class="brand-text">
            <strong>GTNH 机器监测</strong>
            <span class="brand-live">
              <span class="live-dot" :class="{ stale: !!error }" />
              <span v-if="overview?.updatedAt" class="mono">{{ shortTime(overview.updatedAt) }}</span>
              <span v-else>等待采样</span>
            </span>
          </div>
        </div>

        <nav aria-label="主导航">
          <button
            v-for="name in tabs"
            :key="name"
            type="button"
            :aria-current="tab === name ? 'page' : undefined"
            @click="go(name)"
          >
            <UiIcon :name="tabIcons[name]" :size="14" />
            <span>{{ titles[name] }}</span>
            <span v-if="name === 'faults' && overview?.faulted" class="fault-count">{{ overview.faulted }}</span>
          </button>
        </nav>

        <div class="mast-actions">
          <button
            type="button"
            class="small quiet"
            :title="theme === 'light' ? '切换深色主题' : '切换浅色主题'"
            @click="applyTheme(theme === 'light' ? 'dark' : 'light')"
          >
            <UiIcon :name="theme === 'light' ? 'moon' : 'sun'" :size="14" />
            <span>{{ theme === 'light' ? '深色' : '浅色' }}</span>
          </button>
          <button type="button" class="small quiet" :disabled="accessExpired" @click="manualRefresh">
            <UiIcon name="refresh" :size="14" :spin="refreshing" />
            <span>刷新</span>
          </button>
          <button
            v-if="user"
            type="button"
            class="small user-pill"
            :title="'我的账号 · ' + user.username"
            @click="go('settings')"
          >
            <span class="user-avatar" aria-hidden="true">{{ user.username.slice(0, 1).toUpperCase() }}</span>
            <span class="user-pill-name">{{ user.username }}</span>
          </button>
          <button v-else type="button" class="small primary" @click="loginOpen = true">登录</button>
        </div>
      </div>
    </header>

    <AuthDialog
      v-if="loginOpen"
      :notice="loginNotice"
      @close="loginOpen = false; loginNotice = ''"
      @signed-in="signedIn"
    />

    <main class="main-view">
      <section v-if="tab === 'machines' || tab === 'faults' || tab === 'history' && historyView !== 'energy'" class="kpi-strip" aria-label="机器总览">
        <button
          type="button"
          class="kpi-tile clickable"
          :class="{ 'active-filter': tab === 'machines' && !status }"
          @click="clickKpi('all')"
        >
          <div>
            <div class="kpi-label">已发现机器</div>
            <div class="kpi-value">{{ overview?.discovered ?? '—' }}</div>
            <div class="kpi-meta">
              {{ hiddenCounts.hidden > 0 ? `含 ${hiddenCounts.hidden} 台已隐藏` : '全部存活台数' }}
            </div>
          </div>
          <span class="kpi-icon"><UiIcon name="cpu" :size="18" /></span>
        </button>

        <button
          type="button"
          class="kpi-tile clickable"
          :class="{ 'active-filter': tab === 'machines' && status === 'unloaded' }"
          @click="clickKpi('unloaded')"
        >
          <div>
            <div class="kpi-label">区块未加载</div>
            <div class="kpi-value">{{ unloadedCount ?? '—' }}</div>
            <div class="kpi-meta">
              {{ overview?.discovered ? `已加载 ${overview.loaded} / ${overview.discovered} 台` : '等待同步' }}
            </div>
          </div>
          <span class="kpi-icon"><UiIcon name="layers" :size="18" /></span>
        </button>

        <button
          type="button"
          class="kpi-tile good clickable"
          :class="{ 'active-filter': tab === 'machines' && status === 'running' }"
          @click="clickKpi('running')"
        >
          <div>
            <div class="kpi-label">正在运行</div>
            <div class="kpi-value good-text">{{ overview?.running ?? '—' }}</div>
            <div class="kpi-meta">
              {{ overview?.loaded ? Math.round((overview.running / overview.loaded) * 100) + '% 加载利用率' : '等待同步' }}
            </div>
          </div>
          <span class="kpi-icon"><UiIcon name="activity" :size="18" /></span>
        </button>

        <button
          type="button"
          class="kpi-tile fault clickable"
          :class="{ 'has-faults': !!overview?.faulted, 'active-filter': tab === 'machines' && status === 'faulted' }"
          @click="clickKpi('faulted')"
        >
          <div>
            <div class="kpi-label">有故障</div>
            <div class="kpi-value" :class="{ 'fault-text': !!overview?.faulted }">{{ overview?.faulted ?? '—' }}</div>
            <div class="kpi-meta">{{ overview?.faulted ? '点击立即排查' : '产线运行平稳' }}</div>
          </div>
          <span class="kpi-icon"><UiIcon name="alert" :size="18" /></span>
        </button>
      </section>

      <div v-if="user && !accountBound" class="warning binding-banner" role="status">
        <span>
          已登录账号「{{ user.username }}」，请先绑定 <strong>{{ missingBindingsText(user) }}</strong> 后再使用收藏、隐藏、通知规则、静音、故障确认与传送等登录功能。
        </span>
        <button v-if="tab !== 'settings'" type="button" class="small primary" @click="go('settings')">前往完成绑定</button>
      </div>
      <div v-if="error" class="warning binding-banner" role="alert">
        <span>{{ error }}</span>
        <button v-if="accessExpired" type="button" class="small primary" @click="reloadPage">刷新重新验证</button>
        <button
          v-else-if="!pollError && actionError"
          type="button"
          class="small quiet"
          aria-label="关闭提示"
          @click="actionError = ''"
        >
          <UiIcon name="close" :size="12" />
        </button>
      </div>
      <p v-if="hint" class="save-hint" role="status">{{ hint }}</p>

      <!-- 机器看板 -->
      <template v-if="tab === 'machines'">
        <section class="toolbar-panel" aria-label="机器筛选">
          <div class="toolbar-primary">
            <div class="search-field">
              <UiIcon name="search" :size="15" class="search-icon" />
              <input
                ref="machineSearchInput"
                v-model="search"
                type="search"
                aria-label="搜索机器"
                placeholder="搜索机器名、拼音、别名或坐标"
              >
              <button
                v-if="search"
                type="button"
                class="search-clear"
                aria-label="清空搜索"
                @click="search = ''"
              >
                <UiIcon name="close" :size="13" />
              </button>
              <span v-else class="search-kbd" aria-hidden="true">/</span>
            </div>

            <div class="toolbar-spacer">
              <button
                type="button"
                class="small nearby-trigger"
                :class="{ 'is-active': !!nearbyAnchor }"
                :aria-pressed="!!nearbyAnchor"
                :disabled="nearbyLoading"
                title="获取当前游戏内角色位置，筛选附近的机器"
                @click="locateNearby(false)"
              >
                <UiIcon name="teleport" :size="13" :spin="nearbyLoading" />
                <span>{{ nearbyLoading ? '定位中…' : nearbyAnchor ? `附近 ${nearbyRadius} 格` : '附近机器' }}</span>
              </button>

              <button
                type="button"
                class="small"
                :aria-pressed="favoritesOnly"
                @click="ensureBoundAccount() && (favoritesOnly = !favoritesOnly)"
              >
                <UiIcon :name="favoritesOnly ? 'star-fill' : 'star'" :size="13" />
                收藏
              </button>

              <button
                type="button"
                class="small"
                :aria-pressed="showHidden"
                title="显示所有机器（包含全局隐藏、个人隐藏与 24 小时内已移除的机器）"
                @click="showHidden = !showHidden"
              >
                <UiIcon :name="showHidden ? 'eye' : 'eye-off'" :size="13" />
                显示所有机器<span v-if="hiddenCounts.total" class="count-chip">{{ hiddenCounts.total }}</span>
              </button>

              <button
                type="button"
                class="small"
                :aria-pressed="groupByModel"
                title="先按电压归类，再将同型号机器聚合折叠"
                @click="groupByModel = !groupByModel"
              >
                <UiIcon name="layers" :size="13" />
                按电压和型号分组
              </button>

              <button type="button" class="small compact-toggle" :aria-pressed="compact" @click="compact = !compact" title="在当前网格或列表中切换信息密度">
                <UiIcon name="layers" :size="13"/>紧凑
              </button>
              <div class="segmented" aria-label="列表布局">
                <button type="button" :aria-pressed="density === 'grid'" @click="density = 'grid'">
                  <UiIcon name="grid" :size="13" />
                  网格
                </button>
                <button type="button" :aria-pressed="density === 'list'" @click="density = 'list'">
                  <UiIcon name="list" :size="13" />
                  列表
                </button>
              </div>
            </div>
          </div>

          <div class="toolbar-facets">
            <SearchableSelect
              v-model="dimension"
              compact
              clearable
              :options="dimensionSelectOptions"
              aria-label="维度"
              placeholder="所有维度"
              search-placeholder="搜索维度…"
            />
            <select v-model="status" aria-label="状态">
              <option value="">所有状态</option>
              <option v-for="value in stateOptions" :key="value" :value="value">{{ stateName(value) }}</option>
            </select>
            <SearchableSelect
              v-model="group"
              compact
              clearable
              :options="groupSelectOptions"
              aria-label="分组"
              placeholder="所有分组"
              search-placeholder="搜索分组…"
            />
            <SearchableSelect
              v-model="machineType"
              compact
              clearable
              :options="modelFilterSelectOptions"
              aria-label="机器类型"
              placeholder="机器型号"
              search-placeholder="搜索机器型号、拼音或首字母…"
            />
            <select v-model="energy" aria-label="供能类型">
              <option value="">供能类型</option>
              <option value="eu">电力</option>
              <option value="steam">蒸汽</option>
            </select>
            <select v-model="order" aria-label="排序">
              <option v-if="nearbyAnchor" value="distance">按距离</option>
              <option value="name">按名称</option>
              <option value="recent">最近观测</option>
              <option value="status">按状态</option>
            </select>
            <button v-if="activeMachineFilters" type="button" class="small quiet" @click="resetMachineFilters">
              <UiIcon name="close" :size="12" />
              清除筛选 ({{ activeMachineFilters }})
            </button>
          </div>

          <div v-if="nearbyAnchor" class="nearby-bar" role="region" aria-label="附近机器定位筛选">
            <div class="nearby-anchor-info">
              <span class="nearby-pulse" aria-hidden="true" />
              <span class="nearby-label">已定位</span>
              <strong class="nearby-dim">{{ dimensionName(nearbyAnchor.dimension) }}</strong>
              <span class="nearby-coords mono">
                ({{ Math.round(nearbyAnchor.x) }}, {{ Math.round(nearbyAnchor.y) }}, {{ Math.round(nearbyAnchor.z) }})
              </span>
              <span class="count-chip">
                {{ nearbyRadius }} 格内 {{ nearbyInRangeCount }} 台<template v-if="visibleMachines.length !== nearbyInRangeCount"> · 筛选后 {{ visibleMachines.length }} 台</template>
              </span>
            </div>
            <div class="nearby-controls">
              <div class="segmented nearby-radius-group" role="group" aria-label="附近筛选半径">
                <button
                  v-for="r in nearbyRadii"
                  :key="r"
                  type="button"
                  :aria-pressed="nearbyRadius === r"
                  @click="nearbyRadius = r"
                >
                  {{ r }} 格
                </button>
              </div>
              <button type="button" class="small quiet" :disabled="nearbyLoading" @click="locateNearby(true)">
                <UiIcon name="refresh" :size="12" :spin="nearbyLoading" />
                重新定位
              </button>
              <button type="button" class="small quiet" aria-label="关闭附近筛选" @click="clearNearby">
                <UiIcon name="close" :size="12" />
                关闭
              </button>
            </div>
          </div>
        </section>

        <section class="pane-split machine-split" :class="{ 'show-mobile-detail': mobileDetail, 'full-width': !mobileDetail }" :style="{ '--list-size': split + '%' }">
          <section class="list-pane panel" aria-label="机器列表">
            <div class="pane-heading">
              <div class="pane-heading-title">
                <h1>机器</h1>
                <span class="count-chip">{{ visibleMachines.length }} 台</span>
              </div>
              <span v-if="groupByModel && visibleModelCount" class="subtle" style="font-size: 12px">
                {{ visibleModelCount }} 种型号
              </span>
              <button class="small name-toggle" :aria-pressed="fullNames" title="展开别名与原名，允许换行" @click="fullNames = !fullNames">显示全名</button>
              <button v-if="!multi" class="small start-multi" title="也可按 Ctrl 或 Shift 点击机器" @click="beginBatch">
                <UiIcon name="check" :size="13"/>多选
              </button>
              <FleetNavigation v-if="!multi" :machines="navigationRows" :selected-id="selectedId" :open="inspect"/>
              <span v-else class="muted range-help">按 Shift 连选，切换布局和筛选保留已选</span>
            </div>
            <BatchBar v-if="multi" :machines="machines" :visible="visibleMachines" :selected="checked"
              :groups="groups" :favorites="favorites" :pending="applying" :error="actionError"
              @select="checked = $event; anchorId = ''" @cancel="endBatch" @apply="applyBatch"/>

            <div v-if="!visibleMachines.length" class="empty">
              <UiIcon name="cpu" :size="26" />
              <p>当前没有符合条件的机器。</p>
              <div class="action-row" style="justify-content: center">
                <button v-if="activeMachineFilters" type="button" class="small subtle-btn" @click="resetMachineFilters">重置筛选条件</button>
                <button v-if="!showHidden && hiddenCounts.total > 0" type="button" class="small subtle-btn" @click="showHidden = true">
                  显示已隐藏的 {{ hiddenCounts.total }} 台机器
                </button>
              </div>
            </div>

            <FleetWindow v-else ref="fleet" :rows="visibleMachines" :live="machineMap"
              :tiers="voltageGroups" :board="board" :search-expands="searchExpandsGroups"
              :expanded-models="expandedModels" :collapsed-voltages="collapsedVoltages"
              @toggle-voltage="toggleVoltageGroup" @toggle-model="toggleModelGroup" @toggle-set="toggleSet"/>

          </section>

          <div
            class="split-handle"
            :class="{ dragging: draggingSplit }"
            role="separator"
            aria-orientation="vertical"
            aria-label="调整列表与详情宽度"
            @pointerdown="startSplitResize"
          />

          <section class="detail-pane panel" aria-label="机器详情">
            <div class="detail-tools">
              <button type="button" class="quiet small" @click="mobileDetail = false">‹ 返回机器列表</button>
              <button v-if="selected" class="small" @click="showRecipes(selectedId)"><UiIcon name="clock"/>本机配方历史</button>
            </div>
            <MachineDetail
              v-if="mobileDetail && selected"
              :key="selected.machineId + ':' + (user?.accountId ?? '')"
              :machine="selected"
              :history="history"
              :history-error="detailError"
              :history-loading="historyLoading"
              :machine-faults="machineFaults"
              :machine-faults-cursor="machineFaultsCursor"
              :machine-faults-error="machineFaultsError"
              :user="user"
              :groups="groups"
              :icon-pack="iconPack"
              :applied-range="appliedRange"
              :editing-range="editingRange"
              :custom-from="customFrom"
              :custom-to="customTo"
              :draft-range="draftRange"
              :personal-hidden-id="personalHiddenMachineMap.get(selected.machineId) ?? null"
              :hidden-reason="hiddenReason(selected)"
              :now="now"
              @login="loginOpen = true"
              @expired="loginAfterExpiry"
              @account="go('settings')"
              :save-labels="(labels, onConflict) => mutation('/machines/' + selectedId + '/labels', 'PATCH', labels, onConflict)"
              :create-quick-alert="createQuickAlert"
              @apply-range="applyRange"
              @update:editing-range="editingRange = $event"
              @update:custom-from="customFrom = $event"
              @update:custom-to="customTo = $event"
              @toggle-hide="togglePersonalHide"
              @create-alert="createAlertForMachine"
              @open-fault="openFaultFromMachine"
            />
            <div v-else class="empty">
              <UiIcon name="cpu" :size="30" />
              <p>选择一台机器查看状态和配方。</p>
              <span class="empty-sub">点击左侧任意机器卡片即可查看实时耗能、输入输出配方、运行率曲线以及一键传送。</span>
            </div>
          </section>
        </section>
      </template>

      <Energy v-else-if="tab === 'flow'" :board="flowBoard" :now="now" @history="go('history', 'energy')"/>

      <!-- 故障 & 历史与统计 -->
      <section v-else-if="tab === 'faults' || tab === 'history'" class="history-view">
        <div v-if="tab === 'history'" class="section-tabs segmented">
          <button :aria-pressed="historyView === 'stats'" @click="go('history')">运行统计与故障</button>
          <button :aria-pressed="historyView === 'recipes'" @click="showRecipes()">配方历史</button>
          <button :aria-pressed="historyView === 'energy'" @click="go('history', 'energy')">用电统计</button>
        </div>
        <EnergyHistory ref="energyHistory" v-if="tab === 'history' && historyView === 'energy'" :icon-pack="iconPack"
          :light="theme === 'light' || theme === 'custom' && lightSurface(palette.panel)" :access-expired="accessExpired" />
        <RecipeHistory ref="recipeHistory" v-else-if="tab === 'history' && historyView === 'recipes'" :machines="machines" :machine-id="recipeMachine" :icon-pack="iconPack" @open="openMachine"/>
        <template v-else>
          <div v-if="tab === 'history'" class="toolbar-panel">
            <TimeRangeBar
              :applied-range="appliedRange"
              :editing-range="editingRange"
              :custom-from="customFrom"
              :custom-to="customTo"
              :draft-range="draftRange"
              @apply="applyRange"
              @update:editing-range="editingRange = $event"
              @update:custom-from="customFrom = $event"
              @update:custom-to="customTo = $event"
            />
          </div>

          <section v-if="tab === 'history' && (dayPoints.length || ranking.length)" class="panel">
            <div class="pane-heading">
              <div class="pane-heading-title">
                <h2>运行概况</h2>
              </div>
              <span class="count-chip">按 UTC 日汇总 · {{ statisticsDates }}</span>
            </div>
            <div class="analytics-grid">
              <TrendChart v-if="dayPoints.length" :points="dayPoints" label="每日故障" daily />
              <div v-if="ranking.length" class="rank-list">
                <button
                  v-for="row in ranking"
                  :key="row.machineId"
                  type="button"
                  class="rank-item"
                  :disabled="!hasMachineSnapshot(row)"
                  @click="openMachine(row.machineId)"
                >
                  <span class="rank-item-top">
                    <span style="min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                      <strong>{{ knownMachineName(row.machineId, row.name) }}</strong>
                      <small v-if="machineMap.has(row.machineId)" class="subtle" style="margin-left: 6px; font-weight: 400">
                        {{ dimensionName(machineMap.get(row.machineId)!.dimension) }} ({{ coordinates(machineMap.get(row.machineId)!) }})
                      </small>
                      <small v-else-if="!hasMachineSnapshot(row)" class="subtle" style="margin-left: 6px; font-weight: 400">暂无可查看的机器快照</small>
                    </span>
                    <span class="rank-item-meta">
                      <span class="number">{{ row.observedMs ? Math.round((row.runningMs ?? 0) * 100 / row.observedMs) + '%' : '—' }} 运行</span>
                      <span class="tag-chip" :class="(row.faultCount ?? 0) > 0 ? 'fault' : ''">{{ row.faultCount ?? 0 }} 次故障</span>
                    </span>
                  </span>
                  <span v-if="row.observedMs" class="progress-track" data-state="running">
                    <span class="progress-fill" :style="{ width: Math.min(100, Math.round((row.runningMs ?? 0) * 100 / row.observedMs)) + '%' }" />
                  </span>
                </button>
              </div>
            </div>
          </section>

          <section class="toolbar-panel" aria-label="故障筛选">
            <div class="toolbar-primary">
              <div class="search-field">
                <UiIcon name="search" :size="15" class="search-icon" />
                <input
                  ref="faultSearchInput"
                  v-model="faultText"
                  type="search"
                  aria-label="搜索故障"
                  placeholder="机器名或故障原因"
                >
                <button v-if="faultText" type="button" class="search-clear" aria-label="清空故障搜索" @click="faultText = ''">
                  <UiIcon name="close" :size="13" />
                </button>
                <span v-else class="search-kbd" aria-hidden="true">/</span>
              </div>
              <div class="toolbar-facets" style="border-top: 0; padding-top: 0">
                <SearchableSelect
                  v-model="faultDimension"
                  compact
                  clearable
                  :options="dimensionSelectOptions"
                  aria-label="故障维度"
                  placeholder="所有维度"
                  search-placeholder="搜索维度…"
                />
                <SearchableSelect
                  :model-value="faultGroup"
                  compact
                  clearable
                  :options="groupSelectOptions"
                  aria-label="故障分组"
                  placeholder="所有分组"
                  search-placeholder="搜索分组…"
                  @update:model-value="changeFaultGroup"
                />
                <SearchableSelect
                  v-model="faultKind"
                  compact
                  clearable
                  :options="faultKindSelectOptions"
                  aria-label="故障类型"
                  placeholder="所有故障类型"
                  search-placeholder="搜索故障类型或拼音…"
                />
                <select v-model="acknowledged" aria-label="确认状态">
                  <option value="">全部确认状态</option>
                  <option value="no">未确认</option>
                  <option value="yes">已确认</option>
                </select>
                <select v-model="faultSilence" aria-label="静音状态">
                  <option value="">全部静音状态</option>
                  <option value="no">未静音</option>
                  <option value="yes">已静音</option>
                </select>
                <button v-if="activeFaultFilters" type="button" class="small quiet" @click="resetFaultFilters()">
                  <UiIcon name="close" :size="12" />
                  清除筛选 ({{ activeFaultFilters }})
                </button>
              </div>
            </div>
          </section>

          <FaultWorkspace
            :title="tab === 'history' ? '故障历史' : '当前故障'"
            :faults="visibleFaults"
            :selected-fault-id="selectedFaultId"
            :selected-fault="selectedFault"
            :fault-detail="faultDetail"
            :fault-detail-error="faultDetailError"
            :fault-detail-loading="faultDetailLoading"
            :has-local-filter="hasLocalFaultFilter"
            :active-cursor="activeFaultCursor"
            :appending="activeFaultAppending"
            :total-loaded="faultList.length"
            :is-history="tab === 'history'"
            :mobile-detail="mobileDetail"
            :split="split"
            :dragging="draggingSplit"
            :now="now"
            :user="user"
            :has-machine="hasMachineSnapshot"
            :machine-label="knownMachineName"
            @choose="chooseFault"
            @load-more="listFaults(tab === 'history', true)"
            @close-mobile="mobileDetail = false"
            @retry-detail="loadFault"
            @open-machine="openMachine"
            @open-settings="go('settings')"
            @ack="id => mutation('/faults/' + id + '/ack', 'POST')"
            @silence="fault => mutation('/silences', 'POST', { machineId: fault.machineId, kind: fault.faultKind ?? fault.kind, until: Date.now() + 1800000 })"
            @start-resize="startSplitResize"
          />
        </template>
      </section>

      <section v-else-if="tab === 'rules'" class="rule-hub">
        <div class="section-tabs segmented">
          <button v-if="accountBound" :aria-pressed="ruleView === 'alerts'" @click="ruleView = 'alerts'">通知规则 · {{alertRules.length}}</button>
          <button :aria-pressed="ruleView === 'silences'" @click="ruleView = 'silences'">静音规则 · {{silences.length}}</button>
        </div>
        <AlertsPage
          v-if="accountBound" v-show="ruleView === 'alerts'"
          :key="user?.csrfToken"
          :rules="alertRules"
          :machines="catalog"
          :pending="alertRulePending"
          :seed="alertDraftSeed"
          @create="(data, onSaved) => changeAlertRule('/alert-rules', 'POST', data, onSaved)"
          @update="(id, data, onSaved) => changeAlertRule('/alert-rules/' + id, 'PATCH', data, onSaved)"
          @remove="id => changeAlertRule('/alert-rules/' + id, 'DELETE')"
          @consume-seed="alertDraftSeed = null"
        />
        <SilencePage
          v-show="!accountBound || ruleView === 'silences'"
          :silences="silences"
          :machines="catalog"
          :signed-in="!!user"
          :can-write="accountBound"
          :now="now"
          :pending="silencePending"
          :reset-token="silenceResetToken"
          @create="data => changeSilence('/silences', 'POST', data, true)"
          @remove="id => changeSilence('/silences/' + id, 'DELETE')"
          @login="loginOpen = true"
          @bind="go('settings')"
        />
      </section>
      <AuditPage
        v-else-if="tab === 'audit' && user && (accountBound || user.role === 'admin')"
        ref="audit"
        :key="user.csrfToken + ':' + user.role"
        :admin="user.role === 'admin'"
        :can-read-shared="accountBound"
        @expired="signedOut"
      />
      <SettingsPage
        v-else
        ref="settings"
        :key="(user?.csrfToken ?? 'guest') + ':' + (user?.role ?? '')"
        :user="user"
        :theme="theme"
        :palette="palette"
        :split="split"
        :groups="groups"
        :icon-pack="iconPack"
        :machines="catalog"
        :hidden="hiddenConfig"
        @theme="applyTheme"
        @split="split = $event"
        @icon-pack="iconPack = $event"
        @login="loginOpen = true"
        @logout="logout"
        @expired="signedOut"
        @password-changed="onPasswordChanged"
        @refresh="refresh"
      />
    </main>
  </div>
</template>
