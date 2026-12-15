<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ApiError, isAccessExpired, isUnauthorized, items, message, request, type Group, type HiddenConfig,
  type IconPack, type Machine, type Page, type User,
} from './api'
import {
  builtinFaultKindOptions, coordinates, deliveryName, deliveryReason, dimensionName, duration, quantity,
  isAccountBound, lower, machineModelKey, machineModelOptions, machineName,
  machineOptionLabel, missingBindingsText, qqRouteOptions, shortTime, validTheme,
  type ThemeColors,
} from './display'
import SearchableSelect, { type SelectOption } from './components/SearchableSelect.vue'
import UiIcon from './components/UiIcon.vue'
import { canInstall, installing, installPwa, isStandalone } from './pwa'

type Theme = 'dark' | 'light' | 'custom'
type Session = { id: string; username: string; createdAt: number; expiresAt: number }
type QQBinding = { botEnabled?: boolean; available?: boolean; enabled?: boolean; bound?: boolean; maskedOpenId?: string; nickname?: string; playerId?: string }
type QQGroup = { id: string; name?: string; alias?: string; enabled?: boolean; available?: boolean; maskedOpenId?: string }
type Challenge = { code: string; expiresAt?: number }
type AlertConfig = { enabled?: boolean; route?: string; cooldownSeconds: number; aggregateWindowSeconds: number; sendRecovery: boolean; allowedFaultKinds: string[] }
type RuntimeConfig = { web?: { enabled?: boolean; port?: number }; webEnabled?: boolean; webPort?: number; qq?: AlertConfig }
type TestResult = { state?: string; platformCode?: string | null; traceId?: string | null }
type SettingsRead = 'qq' | 'groups' | 'sessions' | 'config' | 'health' | 'bindings'
type HealthSummary = {
  status?: string
  storageReady?: boolean
  droppedMachines?: number
  droppedFaults?: number
  droppedRecipes?: number
  lowRecipeSpace?: boolean
  backupBytes?: number
  backupRunning?: boolean
  pendingMachines?: number
  pendingRecipes?: number
  sampling?: { machines: number; awaitingDiscovery: number; p95Nanos: number; p99Nanos: number;
    maxNanos: number; overBudgetTicks: number; sampleLagTicks: number; hookP95Nanos: number;
    discoveryP95Nanos: number; sampleP95Nanos: number }
  storage?: { totalDataBytes: number; fileBytes: number; walBytes: number }
  recipes?: {
    dataBytes: number; budgetBytes: number; retentionDays: number; runs: number; templates: number
    blocks: number; firstAt: number; lastAt: number; evicted: number; expired: number
    pendingMigration: number; migrationFailed?: boolean; perSecond: number; corrupt: number
  }
  qqConfigState?: string
  displayAssets?: { gtnh?: string; icons?: number; resources?: number }
  qq?: { enabled?: boolean; gatewayReady?: boolean; route?: string; notificationsEnabled?: boolean; state?: string }
}

const props = defineProps<{
  user: User | null
  theme: Theme
  palette: ThemeColors
  split: number
  groups: Group[]
  iconPack: IconPack
  machines: Machine[]
  hidden: HiddenConfig
}>()
const emit = defineEmits<{
  theme: [theme: Theme, colors?: ThemeColors]
  split: [value: number]
  iconPack: [value: IconPack]
  login: []
  logout: []
  expired: []
  passwordChanged: []
  refresh: []
}>()

const gridEl = ref<HTMLElement | null>(null)
const colors = ref<ThemeColors>({ ...props.palette })
const feedback = ref('')
const failure = ref('')
const readErrors = ref<Partial<Record<SettingsRead, string>>>({})
const copiedKey = ref('')
const qq = ref<QQBinding | null>(null)
const qqPreferencePending = ref(false)
let qqPreferenceRevision = 0
const qqGroups = ref<QQGroup[] | null>(null)
const sessions = ref<Session[] | null>(null)
const gameCode = ref<Challenge | null>(null)
const qqCode = ref<Challenge | null>(null)
const currentPassword = ref('')
const newPassword = ref('')
const passwordPending = ref(false)
const gamePending = ref(false)
const hidePending = ref(false)
const testingGroupId = ref('')
const routeQuickPending = ref(false)
let gameTimer: ReturnType<typeof setTimeout> | undefined
let copyTimer: ReturnType<typeof setTimeout> | undefined
let active = true
let loadSequence = 0
const groupCode = ref<Challenge | null>(null)
const config = ref<RuntimeConfig | null>(null)
const health = ref<unknown>(null)
const bindings = ref<QQBinding[] | null>(null)
const groupName = ref('')
const editGroup = ref<Group | null>(null)
const qqGroupName = ref('')
const port = ref<number | null>(null)
const webEnabled = ref(true)
const alerts = ref<AlertConfig | null>(null)
const globalHideModels = ref<string[]>([])
const personalHideScope = ref<'MACHINE' | 'MODEL'>('MACHINE')
const personalHideTargets = ref<string[]>([])

const accountBound = computed(() => isAccountBound(props.user))

const knownModels = computed(() => machineModelOptions(props.machines))

const knownMachines = computed(() =>
  props.machines
    .filter(m => lower(m.availability) !== 'removed')
    .sort((a, b) => machineName(a).localeCompare(machineName(b), 'zh-CN')),
)

const globalHiddenModelSet = computed(() => new Set(props.hidden.globalModels.map(m => m.modelKey)))
const personalHiddenMachineSet = computed(() =>
  new Set(props.hidden.personal.filter(i => i.scope === 'MACHINE').map(i => i.targetKey)),
)
const personalHiddenModelSet = computed(() =>
  new Set(props.hidden.personal.filter(i => i.scope === 'MODEL').map(i => i.targetKey)),
)

const availablePersonalMachineOptions = computed<SelectOption[]>(() =>
  knownMachines.value
    .filter(m => {
      const modelKey = machineModelKey(m)
      return !personalHiddenMachineSet.value.has(m.machineId)
        && (!modelKey || (!personalHiddenModelSet.value.has(modelKey) && !globalHiddenModelSet.value.has(modelKey)))
    })
    .map(m => ({
      value: m.machineId,
      label: machineName(m),
      sublabel: `${dimensionName(m.dimension)} · ${coordinates(m)}`,
      badge: m.metaId != null ? `GT #${m.metaId}` : undefined,
      searchText: `${machineName(m)} ${m.alias ?? ''} ${m.display?.name ?? ''} ${m.name} ${dimensionName(m.dimension)} ${coordinates(m)} ${machineModelKey(m)}`,
    })),
)

const availablePersonalModelOptions = computed<SelectOption[]>(() =>
  knownModels.value
    .filter(m => !personalHiddenModelSet.value.has(m.key) && !globalHiddenModelSet.value.has(m.key))
    .map(m => ({
      value: m.key,
      label: m.label,
      sublabel: m.key,
      badge: `${m.count} 台`,
      searchText: `${m.label} ${m.key}`,
    })),
)

const availableGlobalModelOptions = computed<SelectOption[]>(() =>
  knownModels.value
    .filter(m => !globalHiddenModelSet.value.has(m.key))
    .map(m => ({
      value: m.key,
      label: m.label,
      sublabel: m.key,
      badge: `${m.count} 台`,
      searchText: `${m.label} ${m.key}`,
    })),
)

watch([availablePersonalMachineOptions, availablePersonalModelOptions, personalHideScope], () => {
  const allowed = new Set(
    (personalHideScope.value === 'MACHINE' ? availablePersonalMachineOptions.value : availablePersonalModelOptions.value)
      .map(opt => opt.value),
  )
  const next = personalHideTargets.value.filter(v => allowed.has(v))
  if (next.length !== personalHideTargets.value.length) personalHideTargets.value = next
})

watch(availableGlobalModelOptions, options => {
  const allowed = new Set(options.map(opt => opt.value))
  const next = globalHideModels.value.filter(v => allowed.has(v))
  if (next.length !== globalHideModels.value.length) globalHideModels.value = next
})

function personalHiddenLabel(item: HiddenConfig['personal'][number]) {
  if (item.scope === 'MACHINE') {
    const found = props.machines.find(m => m.machineId === item.targetKey)
    return found ? machineOptionLabel(found) : (item.label ?? item.targetKey)
  }
  const found = knownModels.value.find(m => m.key === item.targetKey)
  return found ? found.label : (item.label ?? item.targetKey)
}

const validPort = computed(() =>
  port.value != null && Number.isInteger(port.value) && port.value >= 1024 && port.value <= 65535,
)

const validAlerts = computed(() => {
  const value = alerts.value
  return Boolean(
    value
    && Number.isInteger(value.cooldownSeconds) && value.cooldownSeconds >= 1 && value.cooldownSeconds <= 86400
    && Number.isInteger(value.aggregateWindowSeconds) && value.aggregateWindowSeconds >= 0 && value.aggregateWindowSeconds <= 120,
  )
})

const parsedHealth = computed<HealthSummary | null>(() =>
  health.value && typeof health.value === 'object' ? (health.value as HealthSummary) : null,
)

const ms = (nanos: number) => (nanos / 1e6).toFixed(3)
const sampling = computed(() => parsedHealth.value?.sampling)
const recipeStats = computed(() => parsedHealth.value?.recipes)
const diskSize = (n?: number) => n == null ? '—' : (n / 1048576).toLocaleString('zh-CN', {maximumFractionDigits: 2}) + ' MiB'

function sameAlertDraft(left: AlertConfig | null, right: AlertConfig | null) {
  if (!left || !right) return left === right
  return left.route === right.route && left.cooldownSeconds === right.cooldownSeconds
    && left.aggregateWindowSeconds === right.aggregateWindowSeconds && left.sendRecovery === right.sendRecovery
    && left.allowedFaultKinds.length === right.allowedFaultKinds.length
    && left.allowedFaultKinds.every(kind => right.allowedFaultKinds.includes(kind))
}

const alertsDirty = computed(() => Boolean(config.value?.qq && alerts.value && !sameAlertDraft(config.value.qq, alerts.value)))

const runtimeDirty = computed(() => {
  if (!config.value) return false
  const savedPort = config.value.web?.port ?? config.value.webPort ?? null
  const savedEnabled = config.value.web?.enabled ?? config.value.webEnabled ?? true
  return savedPort !== port.value || savedEnabled !== webEnabled.value
})

const effectiveQqEnabled = computed<boolean | null>(() => {
  if (typeof config.value?.qq?.enabled === 'boolean') return config.value.qq.enabled
  if (typeof parsedHealth.value?.qq?.enabled === 'boolean') return parsedHealth.value.qq.enabled
  return null
})

const effectiveQqRoute = computed<string>(() =>
  lower(config.value?.qq?.route ?? parsedHealth.value?.qq?.route ?? ''),
)

const qqBotDisabled = computed(() => effectiveQqEnabled.value === false)
const qqRouteDisabled = computed(() => !qqBotDisabled.value && effectiveQqRoute.value === 'disabled')

const qqHealthTile = computed(() => {
  const q = parsedHealth.value?.qq
  if (q) {
    if (q.enabled === false) return { text: '未启用', cls: 'muted' }
    if (lower(q.route) === 'disabled' || effectiveQqRoute.value === 'disabled') {
      return { text: q.gatewayReady ? '已连接 · 推送停用' : '推送已停用', cls: 'accent-text' }
    }
    if (q.gatewayReady) return { text: '网关就绪', cls: 'good-text' }
    return { text: q.state || '连接中', cls: 'accent-text' }
  }
  if (qqRouteDisabled.value) return { text: '推送已停用', cls: 'accent-text' }
  return { text: parsedHealth.value?.qqConfigState || '未知', cls: '' }
})

watch(() => props.palette, value => { colors.value = { ...value } })

// 真瀑布流布局：用 CSS Grid 细粒度行高 + ResizeObserver 动态跨行，消除双列卡片高低差空白
const MASONRY_ROW = 2
const MASONRY_GAP = 14
let masonryResizeObserver: ResizeObserver | null = null
let masonryMutationObserver: MutationObserver | null = null
let masonryRaf = 0

function layoutMasonry() {
  const container = gridEl.value
  if (!container) return
  const cards = Array.from(container.children).filter((el): el is HTMLElement => el.classList.contains('settings-card'))
  const stacked = window.innerWidth <= 1024 || cards.length <= 1
  for (const card of cards) {
    const next = stacked
      ? ''
      : `span ${Math.max(1, Math.ceil((card.getBoundingClientRect().height + MASONRY_GAP) / MASONRY_ROW))}`
    if (card.style.gridRowEnd !== next) card.style.gridRowEnd = next
  }
}

function scheduleMasonry() {
  if (masonryRaf) cancelAnimationFrame(masonryRaf)
  masonryRaf = requestAnimationFrame(() => {
    masonryRaf = 0
    layoutMasonry()
  })
}

function observeMasonryCards() {
  const container = gridEl.value
  if (!container || !masonryResizeObserver) return
  masonryResizeObserver.disconnect()
  for (const child of Array.from(container.children)) {
    if (child.classList.contains('settings-card')) {
      masonryResizeObserver.observe(child)
    }
  }
  scheduleMasonry()
}

onMounted(() => {
  if (typeof ResizeObserver !== 'undefined') {
    masonryResizeObserver = new ResizeObserver(scheduleMasonry)
  }
  if (gridEl.value && typeof MutationObserver !== 'undefined') {
    masonryMutationObserver = new MutationObserver(observeMasonryCards)
    masonryMutationObserver.observe(gridEl.value, { childList: true })
  }
  observeMasonryCards()
  window.addEventListener('resize', scheduleMasonry)
})

async function copyCode(key: string, text: string) {
  try {
    await navigator.clipboard.writeText(text)
    copiedKey.value = key
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copiedKey.value = '' }, 1800)
  } catch {
    feedback.value = ''
    failure.value = '无法访问剪贴板，请手动复制指令。'
  }
}

type FormRefreshMode = 'none' | 'runtime' | 'alerts' | 'route' | 'all'

function captureDrafts() {
  return {
    port: port.value,
    webEnabled: webEnabled.value,
    alerts: alerts.value ? { ...alerts.value, allowedFaultKinds: [...alerts.value.allowedFaultKinds] } : null,
  }
}

function readSucceeded<T>(section: SettingsRead, result: PromiseSettledResult<T>): result is PromiseFulfilledResult<T> {
  if (result.status === 'rejected') {
    readErrors.value[section] = message(result.reason)
    return false
  }
  delete readErrors.value[section]
  return true
}

function readFailure(label: string, reason: string, hasSnapshot: boolean) {
  return `${label}读取失败：${reason}${hasSnapshot ? '（显示上次读取结果）' : ''}`
}

async function load(refreshMode: FormRefreshMode = 'none', submitted?: ReturnType<typeof captureDrafts>) {
  const user = props.user
  if (!user) return
  const epoch = ++loadSequence
  const qqRevision = qqPreferencePending.value ? null : qqPreferenceRevision
  const data = await Promise.allSettled([
    qqRevision === null || !user.playerId ? Promise.resolve(null) : request<QQBinding>('/me/qq'),
    user.role === 'admin' ? request<QQGroup[] | Page<QQGroup>>('/admin/qq/groups') : Promise.resolve([]),
    user.role === 'admin' ? request<Session[]>('/admin/sessions') : Promise.resolve([]),
    user.role === 'admin' ? request<RuntimeConfig>('/admin/config') : Promise.resolve(null),
    user.role === 'admin' ? request<unknown>('/admin/health') : Promise.resolve(null),
    user.role === 'admin' ? request<QQBinding[] | Page<QQBinding>>('/admin/qq/bindings') : Promise.resolve([]),
  ] as const)
  if (!active || loadSequence !== epoch) return
  if (data.some(result => result.status === 'rejected' && isUnauthorized(result.reason))) {
    emit('expired')
    return
  }
  const [personal, groupList, sessionResult, settings, status, known] = data
  if (qqRevision === qqPreferenceRevision && readSucceeded('qq', personal)) {
    qq.value = personal.value
    if (qq.value?.bound) qqCode.value = null
  }
  if (readSucceeded('groups', groupList)) qqGroups.value = items(groupList.value)
  if (readSucceeded('sessions', sessionResult)) sessions.value = sessionResult.value
  if (readSucceeded('config', settings)) {
    // 读取结果只能替换已提交的草稿。保存期间新输入的值留待下次提交。
    const preserveRuntime = submitted && (refreshMode === 'runtime' || refreshMode === 'all')
      ? submitted.port !== port.value || submitted.webEnabled !== webEnabled.value
      : runtimeDirty.value
    const alertsChanged = submitted ? !sameAlertDraft(submitted.alerts, alerts.value) : false
    const preserveAlerts = submitted && (refreshMode === 'alerts' || refreshMode === 'all')
      ? alertsChanged
      : alertsDirty.value || (refreshMode === 'route' && alertsChanged)
    config.value = settings.value
    if (!preserveRuntime) {
      port.value = config.value?.web?.port ?? config.value?.webPort ?? null
      webEnabled.value = config.value?.web?.enabled ?? config.value?.webEnabled ?? true
    }
    const savedAlerts = config.value?.qq
    if (!preserveAlerts) {
      alerts.value = savedAlerts ? { ...savedAlerts, allowedFaultKinds: [...savedAlerts.allowedFaultKinds] } : null
    } else if (refreshMode === 'route' && savedAlerts && alerts.value && alerts.value.route === submitted?.alerts?.route) {
      alerts.value.route = savedAlerts.route
    }
  }
  if (readSucceeded('health', status)) health.value = status.value
  if (readSucceeded('bindings', known)) bindings.value = items(known.value)
  nextTick(observeMasonryCards)
}

function showFailure(ex: unknown) {
  if (!active) return
  if (isUnauthorized(ex)) emit('expired')
  else failure.value = message(ex)
}

async function act<T>(path: string, method: string, data?: unknown, readBack = true, refreshMode: FormRefreshMode = 'none') {
  const token = props.user?.csrfToken
  if (!token) return null
  feedback.value = ''
  failure.value = ''
  const submitted = refreshMode === 'none' ? undefined : captureDrafts()
  try {
    const result = await request<T>(path, method, token, data)
    if (!active) return null
    feedback.value = '操作已提交'
    if (readBack) {
      await load(refreshMode, submitted)
      if (active) emit('refresh')
    }
    return result
  } catch (ex) {
    showFailure(ex)
    return null
  }
}

async function requestGameCode() {
  if (gamePending.value) return
  clearTimeout(gameTimer)
  gamePending.value = true
  try {
    gameCode.value = await act<Challenge>('/me/minecraft/challenges', 'POST', undefined, false)
    if (active && gameCode.value) gameTimer = setTimeout(completeGameBinding, 1000)
  } finally { gamePending.value = false }
}

async function completeGameBinding() {
  const token = props.user?.csrfToken
  if (!active || !token || !gameCode.value) return
  if ((gameCode.value.expiresAt ?? 0) <= Date.now()) {
    gameCode.value = null
    failure.value = '绑定码已过期，请生成新码。'
    return
  }
  try {
    const response = await request<{ status: 'pending' | 'bound' }>('/me/minecraft/challenges/complete', 'POST', token)
    if (!active) return
    failure.value = ''
    if (response.status === 'bound') {
      gameCode.value = null
      feedback.value = '游戏 ID 已绑定'
      emit('refresh')
      return
    }
    gameTimer = setTimeout(completeGameBinding, 1500)
  } catch (ex) {
    if (!active) return
    showFailure(ex)
    if (!(ex instanceof ApiError) || ex.status >= 500 || ex.status === 429) {
      gameTimer = setTimeout(completeGameBinding, 3500)
    } else gameCode.value = null
  }
}

async function changePassword() {
  const token = props.user?.csrfToken
  if (!token || passwordPending.value) return
  failure.value = ''
  passwordPending.value = true
  try {
    await request('/me/password', 'PATCH', token, { currentPassword: currentPassword.value, password: newPassword.value })
    currentPassword.value = ''
    newPassword.value = ''
    if (active) emit('passwordChanged')
  } catch (ex) { showFailure(ex) }
  finally { passwordPending.value = false }
}

async function getQqCode() {
  qqCode.value = await act<Challenge>('/me/qq/challenges', 'POST', undefined, false)
}

async function saveQqPreference(enabled: boolean) {
  const csrf = props.user?.csrfToken
  if (!csrf || !qq.value?.bound || qqPreferencePending.value) return
  qqPreferencePending.value = true
  qqPreferenceRevision++
  feedback.value = ''
  failure.value = ''
  try {
    const binding = await request<QQBinding>('/me/qq/preferences', 'PATCH', csrf, { enabled })
    if (!active) return
    qq.value = binding
    delete readErrors.value.qq
    if (binding.bound && binding.enabled === enabled) feedback.value = '通知偏好已保存'
    else failure.value = '通知偏好未保存，请检查当前绑定状态。'
  } catch (ex) {
    showFailure(ex)
    if (!isUnauthorized(ex) && !isAccessExpired(ex) && active) {
      try {
        qq.value = await request<QQBinding>('/me/qq')
        delete readErrors.value.qq
      } catch (readError) {
        if (isUnauthorized(readError)) showFailure(readError)
        else failure.value += ' 未能重新读取绑定状态。'
      }
    }
  } finally {
    qqPreferencePending.value = false
  }
}

async function getGroupCode() {
  groupCode.value = await act<Challenge>('/admin/qq/group-challenges', 'POST', { alias: qqGroupName.value }, false)
}

async function refreshQqBinding() {
  await load()
  if (active) emit('refresh')
}

async function unbindQq() {
  if (!window.confirm('确定解除当前 QQ 绑定？解除后需重新绑定才可使用登录功能。')) return
  await act('/me/qq', 'DELETE')
}

async function deleteGroup(group: Group) {
  if (!window.confirm(`确定删除机器分组「${group.name}」？`)) return
  if (editGroup.value?.id === group.id) {
    editGroup.value = null
    groupName.value = ''
  }
  await act('/groups/' + group.id, 'DELETE')
}

async function removeQqGroup(row: QQGroup) {
  if (!window.confirm(`确定移除告警群组「${row.alias ?? row.name ?? 'QQ群'}」？`)) return
  await act('/admin/qq/groups/' + row.id, 'DELETE')
}

function canTestQqGroup(row: QQGroup) {
  return !qqBotDisabled.value && row.enabled !== false && row.available !== false
}

async function testQqGroup(row: QQGroup) {
  const token = props.user?.csrfToken
  if (!token || testingGroupId.value || !canTestQqGroup(row)) return
  testingGroupId.value = row.id
  feedback.value = ''
  failure.value = ''
  try {
    const res = await request<TestResult>('/admin/qq/test', 'POST', token, { groupId: row.id })
    if (!active) return
    const state = lower(res?.state)
    const groupLabel = row.alias ?? row.name ?? 'QQ群'
    if (state === 'sent') {
      feedback.value = qqRouteDisabled.value
        ? `测试消息已送达「${groupLabel}」（注意：当前推送路由仍设为停用，实际故障不会推送）`
        : `测试消息已送达「${groupLabel}」`
    } else {
      const reason = deliveryReason(res?.platformCode)
      failure.value = `测试发送至「${groupLabel}」未成功：${deliveryName(res?.state ?? 'unknown')}${reason ? `（${reason}）` : ''}`
    }
  } catch (ex) {
    showFailure(ex)
  } finally {
    testingGroupId.value = ''
  }
}

async function enableRecommendedRoute() {
  if (routeQuickPending.value) return
  routeQuickPending.value = true
  try {
    await act('/admin/config', 'PATCH', { qq: { route: 'online_private_fallback_group' } }, true, 'route')
    if (active && !failure.value) {
      feedback.value = '已启用默认推送路由（在线私聊优先，无人收到时回退群聊）'
    }
  } finally {
    routeQuickPending.value = false
  }
}

async function revokeSession(session: Session) {
  const selfHint = session.username === props.user?.username ? '（如果撤销当前正在使用的会话，你需要重新登录）' : ''
  if (!window.confirm(`确定撤销「${session.username}」的登录会话？${selfHint}`)) return
  await act('/admin/sessions/' + session.id, 'DELETE')
}

async function adminUnbindQq(binding: QQBinding) {
  if (!binding.playerId) return
  if (!window.confirm(`确定解除玩家 ${binding.playerId} 的 QQ 绑定？`)) return
  await act('/admin/qq/bindings/' + binding.playerId, 'DELETE')
}

async function saveGroup() {
  if (!groupName.value) return
  const path = editGroup.value ? '/groups/' + editGroup.value.id : '/groups'
  await act(path, editGroup.value ? 'PATCH' : 'POST', { name: groupName.value })
  if (!failure.value) { groupName.value = ''; editGroup.value = null }
}

async function saveRuntimeConfig() {
  if (!validPort.value) return
  await act('/admin/config', 'PATCH', { web: { enabled: webEnabled.value, port: port.value } }, true, 'runtime')
}

async function reloadConfig() {
  await act('/admin/config/reload', 'POST', undefined, true, 'all')
}

async function saveAlerts() {
  if (!alerts.value || !validAlerts.value) return
  const { route, cooldownSeconds, aggregateWindowSeconds, sendRecovery, allowedFaultKinds } = alerts.value
  const payload: Record<string, unknown> = { cooldownSeconds, aggregateWindowSeconds, sendRecovery, allowedFaultKinds }
  if (route) payload.route = route
  await act('/admin/config', 'PATCH', { qq: payload }, true, 'alerts')
}

async function addGlobalHidden() {
  const token = props.user?.csrfToken
  if (!token || !globalHideModels.value.length || hidePending.value) return
  hidePending.value = true
  feedback.value = ''
  failure.value = ''
  const selected = [...globalHideModels.value]
  let ok = 0
  const failedKeys: string[] = []
  const failedReasons: string[] = []
  try {
    for (const key of selected) {
      const model = knownModels.value.find(m => m.key === key)
      try {
        await request('/admin/hidden/models', 'POST', token, { modelKey: key, displayName: model?.label ?? key })
        ok++
      } catch (ex) {
        if (isUnauthorized(ex)) { emit('expired'); return }
        if (isAccessExpired(ex)) { failure.value = message(ex); return }
        failedKeys.push(key)
        failedReasons.push(`${model?.label ?? key}：${message(ex)}`)
      }
    }
    if (!active) return
    globalHideModels.value = failedKeys
    if (ok > 0) {
      feedback.value = ok === 1 ? '已添加全局隐藏类型' : `已全局隐藏 ${ok} 种机器类型`
      emit('refresh')
    }
    if (failedReasons.length) {
      failure.value = failedReasons.length === 1
        ? failedReasons[0]
        : `${failedReasons[0]}（共 ${failedReasons.length} 项失败）`
    }
  } finally {
    hidePending.value = false
  }
}

async function removeGlobalHidden(modelKey: string) {
  await act('/admin/hidden/models?modelKey=' + encodeURIComponent(modelKey), 'DELETE')
}

async function addPersonalHidden() {
  const token = props.user?.csrfToken
  if (!token || !personalHideTargets.value.length || hidePending.value) return
  hidePending.value = true
  feedback.value = ''
  failure.value = ''
  const scope = personalHideScope.value
  const selected = [...personalHideTargets.value]
  let ok = 0
  const failedKeys: string[] = []
  const failedReasons: string[] = []
  try {
    for (const key of selected) {
      const label = scope === 'MACHINE'
        ? (() => {
            const found = knownMachines.value.find(m => m.machineId === key)
            return found ? machineOptionLabel(found) : key
          })()
        : knownModels.value.find(m => m.key === key)?.label ?? key
      try {
        await request('/me/hidden', 'POST', token, { scope, targetKey: key, label })
        ok++
      } catch (ex) {
        if (isUnauthorized(ex)) { emit('expired'); return }
        if (isAccessExpired(ex)) { failure.value = message(ex); return }
        failedKeys.push(key)
        failedReasons.push(`${label}：${message(ex)}`)
      }
    }
    if (!active) return
    personalHideTargets.value = failedKeys
    if (ok > 0) {
      feedback.value = ok === 1 ? '已添加到个人隐藏' : `已添加 ${ok} 项到个人隐藏`
      emit('refresh')
    }
    if (failedReasons.length) {
      failure.value = failedReasons.length === 1
        ? failedReasons[0]
        : `${failedReasons[0]}（共 ${failedReasons.length} 项失败）`
    }
  } finally {
    hidePending.value = false
  }
}

async function removePersonalHidden(id: number) {
  await act('/me/hidden/' + id, 'DELETE')
}

watch([() => props.user?.playerId, () => props.user?.qqBound, () => props.user?.role], () => load(), { immediate: true })
defineExpose({ reload: () => load() })
onBeforeUnmount(() => {
  active = false
  clearTimeout(gameTimer)
  clearTimeout(copyTimer)
  if (masonryRaf) cancelAnimationFrame(masonryRaf)
  masonryResizeObserver?.disconnect()
  masonryMutationObserver?.disconnect()
  window.removeEventListener('resize', scheduleMasonry)
})
</script>

<template>
  <section class="settings-page">
    <div class="page-header">
      <div>
        <h1>设置</h1>
        <p class="page-header-sub">外观、图标材质、账号绑定、QQ 告警以及服务运行参数。</p>
      </div>
      <button v-if="user" type="button" class="subtle-btn" @click="$emit('logout')">退出登录</button>
      <button v-else type="button" class="primary" @click="$emit('login')">登录</button>
    </div>

    <p v-if="failure" class="warning" role="alert">{{ failure }}</p>
    <p v-if="feedback" class="save-hint" role="status">{{ feedback }}</p>

    <div ref="gridEl" class="settings-grid" :class="{ 'single-card': !user }">
      <article class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon name="sliders" :size="15" />
            <h2>外观</h2>
          </div>
          <span class="tag-chip">本地偏好</span>
        </div>

        <div class="form-stack">
          <div class="action-row" style="justify-content: space-between">
            <span class="muted" style="font-size: 12.5px">界面主题</span>
            <div class="segmented">
              <button type="button" :aria-pressed="theme === 'dark'" @click="$emit('theme', 'dark')">深色</button>
              <button type="button" :aria-pressed="theme === 'light'" @click="$emit('theme', 'light')">浅色</button>
              <button type="button" :aria-pressed="theme === 'custom'" :disabled="!validTheme(colors)" @click="$emit('theme', 'custom', colors)">自定义</button>
            </div>
          </div>

          <div class="color-inputs">
            <label>背景<input v-model="colors.background" type="color"></label>
            <label>面板<input v-model="colors.panel" type="color"></label>
            <label>正文<input v-model="colors.text" type="color"></label>
            <label>强调色<input v-model="colors.accent" type="color"></label>
          </div>
          <p v-if="!validTheme(colors)" class="inline-warning" style="font-size: 12px">颜色对比度过低，请提高文字或强调色与背景的对比。</p>
          <div v-else class="action-row">
            <button type="button" class="small subtle-btn" @click="$emit('theme', 'custom', colors)">应用自定义配色</button>
          </div>
        </div>

        <div class="action-row" style="justify-content: space-between; padding-top: 8px; border-top: 1px solid var(--line)">
          <span id="icon-pack-label" class="muted" style="font-size: 12.5px">图标材质包</span>
          <div class="segmented" role="group" aria-labelledby="icon-pack-label">
            <button type="button" :aria-pressed="iconPack === 'vanilla'" @click="$emit('iconPack', 'vanilla')">原版</button>
            <button type="button" :aria-pressed="iconPack === 'modernity'" @click="$emit('iconPack', 'modernity')">Modernity</button>
          </div>
        </div>

        <label class="split-input" style="padding-top: 8px; border-top: 1px solid var(--line)">
          <span class="split-input-head">
            <span>列表宽度</span>
            <strong class="mono" style="color: var(--text)">{{ split }}%</strong>
          </span>
          <input
            type="range"
            min="40"
            max="70"
            step="1"
            :value="split"
            @input="$emit('split', Number(($event.target as HTMLInputElement).value))"
          >
        </label>

        <div class="action-row" style="justify-content: space-between; padding-top: 8px; border-top: 1px solid var(--line)">
          <span class="muted" style="font-size: 12.5px">桌面应用 (PWA)</span>
          <span v-if="isStandalone" class="tag-chip good">已以独立应用运行</span>
          <button
            v-else-if="canInstall"
            type="button"
            class="small subtle-btn"
            :disabled="installing"
            @click="installPwa"
          >
            {{ installing ? '正在拉起安装…' : '安装应用' }}
          </button>
          <span v-else class="subtle" style="font-size: 12px; text-align: right">
            在浏览器菜单中选择「安装应用」或「添加到主屏幕」即可独立窗口打开
          </span>
        </div>
      </article>

      <article v-if="user" class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon name="user" :size="15" />
            <h2>我的账号</h2>
          </div>
          <span class="tag-chip" :class="user.role === 'admin' ? 'accent' : ''">
            {{ user.role === 'admin' ? '监控管理员' : '普通成员' }}
          </span>
        </div>

        <div class="form-stack" style="gap: 8px">
          <p>用户名：<strong>{{ user.username }}</strong></p>
          <p v-if="user.playerId" class="good-text">游戏 ID：{{ user.playerName ?? user.playerId }}</p>
          <div v-else class="binding-code">
            <template v-if="gameCode">
              <p style="font-size: 12.5px">在游戏内输入指令，证明游戏账号归属。</p>
              <div class="code-box">
                <code>/gtmon account bind {{ gameCode.code }}</code>
                <button type="button" class="small quiet" @click="copyCode('mc', '/gtmon account bind ' + gameCode.code)">
                  <UiIcon :name="copiedKey === 'mc' ? 'check' : 'copy'" :size="13" />
                </button>
              </div>
              <p class="muted" style="font-size: 12px" role="status">等待确认 · 有效至 {{ shortTime(gameCode.expiresAt) }}</p>
            </template>
            <div class="action-row">
              <button type="button" class="subtle-btn" :disabled="gamePending || !!gameCode" @click="requestGameCode">绑定游戏 ID</button>
            </div>
          </div>
        </div>

        <details class="settings-details" @toggle="scheduleMasonry">
          <summary>修改密码</summary>
          <form class="form-stack password-form" @submit.prevent="changePassword">
            <label>当前密码<input v-model="currentPassword" type="password" autocomplete="current-password" maxlength="128" required></label>
            <label>新密码<input v-model="newPassword" type="password" autocomplete="new-password" minlength="8" maxlength="128" required></label>
            <p class="muted" style="font-size: 12px">保存后需要重新登录。</p>
            <div class="action-row">
              <button class="primary small" :disabled="passwordPending" type="submit">保存密码</button>
            </div>
          </form>
        </details>
      </article>

      <article v-if="user" class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon name="bell" :size="15" />
            <h2>QQ 通知</h2>
          </div>
          <span v-if="qq?.bound" class="tag-chip good">已绑定</span>
          <span v-else-if="qq" class="tag-chip">未绑定</span>
        </div>

        <p v-if="!user.playerId" class="muted">绑定游戏 ID 后可关联 QQ。</p>
        <template v-else>
          <p v-if="readErrors.qq" class="inline-warning" role="status">{{ readFailure('QQ 绑定状态', readErrors.qq, qq !== null) }}</p>
          <p v-else-if="!qq" class="muted" role="status">正在读取 QQ 绑定状态…</p>
          <p v-if="qq?.botEnabled === false" class="muted">QQ 机器人已关闭。</p>
          <p v-else-if="qq?.bound && qq.available === false" class="inline-warning">这个 QQ 暂时无法接收通知。</p>
          <p v-if="qq">{{ qq.bound || qq.maskedOpenId || qq.nickname ? '已绑定 ' + (qq.nickname ?? qq.maskedOpenId ?? '') : '当前未绑定' }}</p>

          <div class="action-row">
            <button type="button" class="subtle-btn" :disabled="!qq || qq.botEnabled === false" @click="getQqCode">获取绑定码</button>
            <button
              v-if="qq?.bound || qq?.maskedOpenId"
              type="button"
              class="danger-quiet"
              :disabled="qqPreferencePending"
              @click="unbindQq"
            >
              解除绑定
            </button>
          </div>

          <div v-if="qqCode" class="binding-code">
            <p style="font-size: 12.5px">在 QQ 私聊机器人发送下列指令。</p>
            <div class="code-box">
              <code>/绑定 {{ qqCode.code }}</code>
              <button type="button" class="small quiet" @click="copyCode('qq', '/绑定 ' + qqCode.code)">
                <UiIcon :name="copiedKey === 'qq' ? 'check' : 'copy'" :size="13" />
              </button>
            </div>
            <p class="muted" style="font-size: 12px">
              {{ qqCode.expiresAt ? '有效至 ' + shortTime(qqCode.expiresAt) : '绑定码十分钟内有效' }}
            </p>
            <div class="action-row">
              <button type="button" class="small subtle-btn" @click="refreshQqBinding">刷新绑定状态</button>
            </div>
          </div>

          <label v-if="qq" class="switch-line">
            <input
              type="checkbox"
              :checked="qq.enabled === true"
              :disabled="!qq.bound || qqPreferencePending"
              @click.prevent="saveQqPreference(qq.enabled !== true)"
            >
            <span>接收私聊告警</span>
          </label>
          <p v-else class="muted">通知模块暂不可用。</p>
        </template>
      </article>

      <article v-if="user" class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon name="folder" :size="15" />
            <h2>机器分组</h2>
          </div>
          <span class="count-chip">{{ groups.length }} 个</span>
        </div>

        <p v-if="!accountBound" class="muted" style="font-size: 12.5px">
          请先在上方绑定 {{ missingBindingsText(user) }} 后再管理机器分组。
        </p>
        <template v-else>
          <form class="action-row" @submit.prevent="saveGroup">
            <input v-model.trim="groupName" maxlength="48" aria-label="分组名称" placeholder="输入分组名称…" style="flex: 1; min-width: 140px">
            <button class="primary small" type="submit" :disabled="!groupName">{{ editGroup ? '保存名称' : '创建分组' }}</button>
            <button v-if="editGroup" type="button" class="small quiet" @click="editGroup = null; groupName = ''">取消</button>
          </form>

          <ul v-if="groups.length" class="settings-list">
            <li v-for="group in groups" :key="group.id">
              <span>{{ group.name }}</span>
              <button type="button" class="small quiet" @click="editGroup = group; groupName = group.name">改名</button>
              <button type="button" class="small danger-quiet" @click="deleteGroup(group)">删除分组</button>
            </li>
          </ul>
          <p v-else class="muted" style="font-size: 12.5px">尚未创建机器分组。</p>
        </template>
      </article>

      <article v-if="user" class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon name="eye-off" :size="15" />
            <h2>个人隐藏的机器</h2>
          </div>
          <span class="count-chip">{{ hidden.personal.length }} 项</span>
        </div>
        <p class="muted" style="font-size: 12.5px">仅对你自己生效；默认不显示在机器列表，可在列表工具栏点击「显示所有机器」随时查看。已被隐藏或全局隐藏的项已自动从下拉列表中过滤。</p>
        <p v-if="!accountBound" class="muted" style="font-size: 12.5px">
          请先在上方绑定 {{ missingBindingsText(user) }} 后再配置个人隐藏。
        </p>
        <template v-else>
          <form class="form-stack" @submit.prevent="addPersonalHidden">
            <div class="segmented" role="group" aria-label="个人隐藏粒度">
              <button type="button" :disabled="hidePending" :aria-pressed="personalHideScope === 'MACHINE'" @click="personalHideScope = 'MACHINE'; personalHideTargets = []">按单台机器</button>
              <button type="button" :disabled="hidePending" :aria-pressed="personalHideScope === 'MODEL'" @click="personalHideScope = 'MODEL'; personalHideTargets = []">按机器类型</button>
            </div>
            <div class="select-action-row">
              <SearchableSelect
                v-if="personalHideScope === 'MACHINE'"
                v-model="personalHideTargets"
                multiple
                :options="availablePersonalMachineOptions"
                aria-label="选择要隐藏的机器"
                placeholder="搜索并选择一台或多台机器…"
                search-placeholder="搜索机器名称、拼音、首字母或坐标…"
                empty-text="所有可用机器均已隐藏"
                :disabled="hidePending"
              />
              <SearchableSelect
                v-else
                v-model="personalHideTargets"
                multiple
                :options="availablePersonalModelOptions"
                aria-label="选择要隐藏的机器类型"
                placeholder="搜索并选择一种或多种机器类型…"
                search-placeholder="搜索机器类型名称、拼音或 meta…"
                empty-text="所有可用机器类型均已隐藏"
                :disabled="hidePending"
              />
              <button class="primary small" type="submit" :disabled="!personalHideTargets.length || hidePending">
                添加隐藏<template v-if="personalHideTargets.length > 1"> ({{ personalHideTargets.length }})</template>
              </button>
            </div>
          </form>
          <ul v-if="hidden.personal.length" class="settings-list">
            <li v-for="item in hidden.personal" :key="item.id">
              <span>
                <span class="tag-chip" style="margin-right: 6px">{{ item.scope === 'MODEL' ? '类型' : '单机' }}</span>
                {{ personalHiddenLabel(item) }}
              </span>
              <button type="button" class="small danger-quiet" @click="removePersonalHidden(item.id)">取消隐藏</button>
            </li>
          </ul>
          <p v-else class="muted" style="font-size: 12.5px">暂无个人隐藏项。</p>
        </template>
      </article>

      <template v-if="user?.role === 'admin'">
        <article class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="eye-off" :size="15" />
              <h2>全局隐藏机器类型</h2>
            </div>
            <span class="count-chip">{{ hidden.globalModels.length }} 种</span>
          </div>
          <p class="muted" style="font-size: 12.5px">对全服所有玩家默认隐藏所选机器类型（如线缆、仓室或发电机），玩家仍可通过「显示所有机器」查看。已全局隐藏的类型不再出现在候选列表中。</p>
          <form class="select-action-row" @submit.prevent="addGlobalHidden">
            <SearchableSelect
              v-model="globalHideModels"
              multiple
              :options="availableGlobalModelOptions"
              aria-label="全局隐藏机器类型"
              placeholder="搜索并选择要全局隐藏的机器类型…"
              search-placeholder="搜索机器类型名称、拼音、首字母或 meta…"
              empty-text="所有已知机器类型均已全局隐藏"
              :disabled="hidePending"
            />
            <button class="primary small" type="submit" :disabled="!globalHideModels.length || hidePending">
              全局隐藏<template v-if="globalHideModels.length > 1"> ({{ globalHideModels.length }})</template>
            </button>
          </form>
          <ul v-if="hidden.globalModels.length" class="settings-list">
            <li v-for="item in hidden.globalModels" :key="item.modelKey">
              <span>{{ item.displayName ?? item.modelKey }} <small class="subtle mono">{{ item.modelKey }}</small></span>
              <button type="button" class="small danger-quiet" @click="removeGlobalHidden(item.modelKey)">取消全局隐藏</button>
            </li>
          </ul>
          <p v-else class="muted" style="font-size: 12.5px">暂无全局隐藏的机器类型。</p>
        </article>

        <article class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="shield" :size="15" />
              <h2>告警群组</h2>
            </div>
            <span v-if="qqGroups" class="count-chip">{{ qqGroups.length }} 个</span>
          </div>

          <div v-if="qqBotDisabled" class="callout-banner fault" role="alert">
            <UiIcon name="alert" :size="15" />
            <div class="callout-body">
              <strong>QQ 机器人未启用</strong>
              <p>服务端配置中 <code>qq.enabled</code> 当前为关闭状态，已启用的告警群组不会收到故障推送。</p>
            </div>
          </div>
          <div v-else-if="qqRouteDisabled" class="callout-banner accent" role="alert">
            <UiIcon name="alert" :size="15" />
            <div class="callout-body">
              <strong>当前全服推送路由已设为「停用推送」</strong>
              <p>停用推送后，故障和通知规则均不会向 QQ 发送消息。</p>
              <div class="action-row" style="margin-top: 6px">
                <button
                  type="button"
                  class="small primary"
                  :disabled="routeQuickPending"
                  @click="enableRecommendedRoute"
                >
                  {{ routeQuickPending ? '正在启用…' : '一键启用推荐推送路由' }}
                </button>
              </div>
            </div>
          </div>

          <form class="action-row" @submit.prevent="getGroupCode">
            <input v-model.trim="qqGroupName" maxlength="48" aria-label="群组备注" placeholder="群组备注" style="flex: 1; min-width: 140px">
            <button class="primary small" type="submit">登记新群</button>
          </form>

          <div v-if="groupCode" class="binding-code">
            <p style="font-size: 12.5px">由群管理员在目标群中回复机器人。</p>
            <div class="code-box">
              <code>/绑定群 {{ groupCode.code }}</code>
              <button type="button" class="small quiet" @click="copyCode('grp', '/绑定群 ' + groupCode.code)">
                <UiIcon :name="copiedKey === 'grp' ? 'check' : 'copy'" :size="13" />
              </button>
            </div>
          </div>

          <p v-if="readErrors.groups" class="inline-warning" role="status">{{ readFailure('告警群组', readErrors.groups, qqGroups !== null) }}</p>
          <ul v-if="qqGroups?.length" class="settings-list">
            <li v-for="row in qqGroups" :key="row.id">
              <strong>{{ row.alias ?? row.name ?? row.maskedOpenId ?? 'QQ群' }}</strong>
              <span class="tag-chip" :class="row.enabled === false || row.available === false ? '' : qqRouteDisabled ? 'accent' : 'good'">
                {{ row.enabled === false ? '已停用' : qqRouteDisabled ? '已启用（路由停用）' : '已启用' }}
              </span>
              <span v-if="row.available === false" class="tag-chip fault">群不可用，请重新登记</span>
              <button type="button" class="small quiet" @click="act('/admin/qq/groups', 'PATCH', { id: row.id, enabled: row.enabled === false })">
                {{ row.enabled === false ? '启用' : '停用' }}
              </button>
              <button type="button" class="small quiet" :disabled="Boolean(testingGroupId) || !canTestQqGroup(row)" @click="testQqGroup(row)">
                {{ testingGroupId === row.id ? '发送中…' : '测试' }}
              </button>
              <button type="button" class="small danger-quiet" @click="removeQqGroup(row)">移除</button>
            </li>
          </ul>
          <p v-else-if="!readErrors.groups" class="muted" style="font-size: 12.5px">
            {{ qqGroups ? '尚未登记 QQ 告警群。' : '正在读取告警群组…' }}
          </p>
        </article>

        <article class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="settings" :size="15" />
              <h2>运行设置</h2>
            </div>
            <span v-if="parsedHealth?.status" class="tag-chip good">{{ parsedHealth.status }}</span>
          </div>

          <p v-if="readErrors.config" class="inline-warning" role="status">{{ readFailure('运行配置', readErrors.config, config !== null) }}</p>
          <div v-if="config" class="form-stack">
            <p class="muted" style="font-size: 12.5px">更改本地监听端口后，需从新端口打开网页（如经反向代理或内网隧道转发，请同步更新上游端口）。</p>
            <label>网页端口<input v-model.number="port" type="number" min="1024" max="65535" step="1"></label>
            <label class="switch-line"><input v-model="webEnabled" type="checkbox"><span>启用网页</span></label>
            <div class="action-row">
              <button
                type="button"
                class="primary small"
                :disabled="!validPort"
                @click="saveRuntimeConfig"
              >
                保存
              </button>
              <button type="button" class="small subtle-btn" @click="reloadConfig">重新加载</button>
              <span v-if="runtimeDirty" class="tag-chip accent">有未保存更改</span>
            </div>
          </div>
          <p v-else-if="!readErrors.config" class="muted">正在读取运行配置…</p>

          <p v-if="readErrors.health" class="inline-warning" role="status">{{ readFailure('运行状态', readErrors.health, health !== null) }}</p>
          <div v-if="parsedHealth" class="health-grid">
            <div class="health-tile">
              <span>存储引擎</span>
              <strong :class="parsedHealth.storageReady ? 'good-text' : 'fault-text'">
                {{ parsedHealth.storageReady ? '就绪' : '异常' }}
              </strong>
            </div>
            <div v-if="parsedHealth.droppedRecipes && !recipeStats" class="health-tile">
              <span>本次运行配方队列丢失</span>
              <strong class="fault-text">{{ parsedHealth.droppedRecipes }} 条</strong>
            </div>
            <div v-if="parsedHealth.displayAssets" class="health-tile">
              <span>显示资源包</span>
              <strong>{{ parsedHealth.displayAssets.icons ?? 0 }} 图标</strong>
            </div>
            <div v-if="parsedHealth.qq || parsedHealth.qqConfigState" class="health-tile">
              <span>QQ 状态</span>
              <strong :class="qqHealthTile.cls">{{ qqHealthTile.text }}</strong>
            </div>
          </div>

          <template v-if="recipeStats">
            <h3>配方历史存储</h3>
            <p v-if="parsedHealth?.lowRecipeSpace" class="inline-warning" role="alert">磁盘可用空间不足 64 MiB，配方明细暂停写入。空间恢复后自动继续。</p>
            <div class="health-grid">
              <div class="health-tile"><span>明细占用 / 独立预算</span>
                <strong>{{diskSize(recipeStats.dataBytes)}} / {{diskSize(recipeStats.budgetBytes)}}</strong></div>
              <div class="health-tile"><span>记录跨度 / 保留上限</span>
                <strong>{{recipeStats.firstAt ? duration(recipeStats.lastAt - recipeStats.firstAt) : '—'}} / {{recipeStats.retentionDays}} 天</strong></div>
              <div class="health-tile"><span>现有提交 / 近期写入</span>
                <strong>{{quantity(recipeStats.runs)}} / {{recipeStats.perSecond?.toFixed(1)}} 次/秒</strong></div>
              <div class="health-tile"><span>模板 / 压缩块</span>
                <strong>{{quantity(recipeStats.templates)}} / {{quantity(recipeStats.blocks)}}</strong></div>
              <div class="health-tile"><span>容量淘汰 / 正常过期</span>
                <strong>{{quantity(recipeStats.evicted)}} / {{quantity(recipeStats.expired)}} 条</strong></div>
              <div class="health-tile"><span>本次队列丢失 / 损坏块</span>
                <strong :class="{'fault-text': parsedHealth?.droppedRecipes || recipeStats.corrupt}">
                  {{quantity(parsedHealth?.droppedRecipes)}} 条 / {{quantity(recipeStats.corrupt)}} 块</strong></div>
            </div>
            <p v-if="recipeStats.migrationFailed" class="inline-warning" role="alert">旧版明细迁移失败，后台将重试。请检查服务端日志。</p>
            <p v-if="recipeStats.pendingMigration" class="muted">旧版明细迁移中，剩余 {{quantity(recipeStats.pendingMigration)}} 条</p>
            <p v-if="parsedHealth?.storage" class="muted">全库有效数据 {{diskSize(parsedHealth.storage.totalDataBytes)}} · 主文件 {{diskSize(parsedHealth.storage.fileBytes)}} · WAL {{diskSize(parsedHealth.storage.walBytes)}} · 备份 {{diskSize(parsedHealth.backupBytes)}}</p>
          </template>
          <template v-if="sampling?.maxNanos != null">
            <strong>主线程采集 · 最近 200 tick</strong>
            <p class="muted">{{sampling.machines}} 台 · P95 {{ms(sampling.p95Nanos)}} ms · P99 {{ms(sampling.p99Nanos)}} ms · 最大 {{ms(sampling.maxNanos)}} ms · 超预算 {{sampling.overBudgetTicks}} tick</p>
            <p class="muted">P95　采样 {{ms(sampling.sampleP95Nanos)}} ms · 回调 {{ms(sampling.hookP95Nanos)}} ms · 发现 {{ms(sampling.discoveryP95Nanos)}} ms</p>
            <p class="muted">待发现 {{sampling.awaitingDiscovery}} · 采样延迟 {{sampling.sampleLagTicks}} tick · 待写机器 {{parsedHealth?.pendingMachines}} · 待写配方 {{parsedHealth?.pendingRecipes}} {{parsedHealth?.backupRunning ? '· 备份中' : ''}}</p>
          </template>
          <details v-if="health" class="settings-details" @toggle="scheduleMasonry">
            <summary>模块状态</summary>
            <pre class="health-state">{{ JSON.stringify(health, null, 2) }}</pre>
          </details>
        </article>

        <article v-if="alerts" class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="alert" :size="15" />
              <h2>全服 QQ 告警</h2>
            </div>
            <span v-if="qqBotDisabled" class="tag-chip fault">机器人未启用</span>
            <span v-else-if="effectiveQqRoute === 'disabled'" class="tag-chip accent">推送已停用</span>
            <span v-else-if="effectiveQqRoute" class="tag-chip good">路由已启用</span>
          </div>

          <div v-if="alerts.route === 'disabled'" class="callout-banner accent">
            <UiIcon name="alert" :size="14" />
            <div class="callout-body">
              <p>保存「停用推送」后，内置故障和通知规则的 QQ 推送均会暂停。</p>
            </div>
          </div>

          <form class="form-stack" @submit.prevent="saveAlerts">
            <label v-if="alerts.route">默认 QQ 发送方式
              <select v-model="alerts.route">
                <option v-for="opt in qqRouteOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
              </select>
            </label>
            <label>同机器同故障的冷却时间（秒）
              <input v-model.number="alerts.cooldownSeconds" type="number" required min="1" max="86400" step="1">
            </label>
            <label>消息聚合窗口（秒）
              <input v-model.number="alerts.aggregateWindowSeconds" type="number" required min="0" max="120" step="1">
            </label>
            <label class="switch-line"><input v-model="alerts.sendRecovery" type="checkbox"><span>发送故障恢复通知</span></label>
            <fieldset class="fault-kind-options">
              <legend>推送的故障类型</legend>
              <label v-for="[value, name] in builtinFaultKindOptions" :key="value" class="checkbox-line">
                <input v-model="alerts.allowedFaultKinds" type="checkbox" :value="value">{{ name }}
              </label>
            </fieldset>
            <p class="muted" style="font-size: 12px; margin-top: -6px">
              以上类型同时控制内置 GT 故障的 QQ 与游戏内通知。自定义规则的渠道与发送方式在「通知规则」页设置。
            </p>
            <div class="action-row">
              <button type="submit" class="primary small" :disabled="!validAlerts">保存告警设置</button>
              <span v-if="alertsDirty" class="tag-chip accent">有未保存更改</span>
            </div>
          </form>
        </article>

        <article class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="shield" :size="15" />
              <h2>有效会话</h2>
            </div>
            <span v-if="sessions" class="count-chip">{{ sessions.length }} 个</span>
          </div>

          <p v-if="readErrors.sessions" class="inline-warning" role="status">{{ readFailure('会话列表', readErrors.sessions, sessions !== null) }}</p>
          <ul v-if="sessions?.length" class="settings-list">
            <li v-for="session in sessions" :key="session.id">
              <strong>{{ session.username }}</strong>
              <time>{{ shortTime(session.expiresAt) }}</time>
              <button type="button" class="small danger-quiet" @click="revokeSession(session)">撤销</button>
            </li>
          </ul>
          <p v-else-if="!readErrors.sessions" class="muted" style="font-size: 12.5px">
            {{ sessions ? '没有可显示的会话。' : '正在读取会话列表…' }}
          </p>

          <template v-if="bindings?.length || readErrors.bindings">
            <div class="settings-card-head" style="padding-top: 8px; border-top: 1px solid var(--line)">
              <h2>玩家 QQ 绑定</h2>
            </div>
            <p v-if="readErrors.bindings" class="inline-warning" role="status">{{ readFailure('玩家 QQ 绑定列表', readErrors.bindings, bindings !== null) }}</p>
            <ul v-if="bindings?.length" class="settings-list">
              <li v-for="binding in bindings" :key="binding.playerId">
                <span class="mono" style="font-size: 12px">{{ binding.playerId }}</span>
                <span class="muted">{{ binding.maskedOpenId ?? '—' }}</span>
                <button type="button" class="small danger-quiet" @click="adminUnbindQq(binding)">解绑</button>
              </li>
            </ul>
          </template>
        </article>
      </template>
    </div>
  </section>
</template>
