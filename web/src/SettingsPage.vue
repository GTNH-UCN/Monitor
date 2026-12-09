<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import {
  ApiError, items, message, request, type Group, type HiddenConfig, type IconPack,
  type Machine, type Page, type User,
} from './api'
import {
  builtinFaultKindOptions, isAccountBound, lower, machineModelKey, machineModelLabel,
  machineName, machineOptionLabel, missingBindingsText, qqRouteOptions, shortTime,
  validTheme, type ThemeColors,
} from './display'
import UiIcon from './components/UiIcon.vue'

type Theme = 'dark' | 'light' | 'custom'
type Session = { id: string; username: string; createdAt: number; expiresAt: number }
type QQBinding = { botEnabled?: boolean; available?: boolean; enabled?: boolean; bound?: boolean; maskedOpenId?: string; nickname?: string; playerId?: string }
type QQGroup = { id: string; name?: string; alias?: string; enabled?: boolean; maskedOpenId?: string }
type Challenge = { code: string; expiresAt?: number }
type AlertConfig = { route?: string; cooldownSeconds: number; aggregateWindowSeconds: number; sendRecovery: boolean; allowedFaultKinds: string[] }
type RuntimeConfig = { web?: { enabled?: boolean; port?: number }; webEnabled?: boolean; webPort?: number; qq?: AlertConfig }
type HealthSummary = {
  status?: string
  storageReady?: boolean
  droppedMachines?: number
  droppedFaults?: number
  qqConfigState?: string
  displayAssets?: { gtnh?: string; icons?: number; resources?: number }
  qq?: { enabled?: boolean; connected?: boolean }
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
  refresh: []
}>()

const colors = ref<ThemeColors>({ ...props.palette })
const feedback = ref('')
const failure = ref('')
const copiedKey = ref('')
const qq = ref<QQBinding | null>(null)
const qqPreferencePending = ref(false)
let qqPreferenceRevision = 0
const qqGroups = ref<QQGroup[]>([])
const sessions = ref<Session[]>([])
const gameCode = ref<Challenge | null>(null)
const qqCode = ref<Challenge | null>(null)
const currentPassword = ref('')
const newPassword = ref('')
const passwordPending = ref(false)
const gamePending = ref(false)
let gameTimer: ReturnType<typeof setTimeout> | undefined
let copyTimer: ReturnType<typeof setTimeout> | undefined
let active = true
let loadSequence = 0
const groupCode = ref<Challenge | null>(null)
const config = ref<RuntimeConfig | null>(null)
const health = ref<unknown>(null)
const bindings = ref<QQBinding[]>([])
const groupName = ref('')
const editGroup = ref<Group | null>(null)
const qqGroupName = ref('')
const port = ref<number | null>(null)
const webEnabled = ref(true)
const alerts = ref<AlertConfig | null>(null)
const globalHideModel = ref('')
const personalHideScope = ref<'MACHINE' | 'MODEL'>('MACHINE')
const personalHideTarget = ref('')

const accountBound = computed(() => isAccountBound(props.user))

const knownModels = computed(() => {
  const map = new Map<string, { key: string; label: string; count: number }>()
  for (const m of props.machines) {
    if (lower(m.availability) === 'removed') continue
    const key = machineModelKey(m)
    if (!key) continue
    const existing = map.get(key)
    if (existing) existing.count++
    else map.set(key, { key, label: machineModelLabel(m), count: 1 })
  }
  return [...map.values()].sort((a, b) => a.label.localeCompare(b.label, 'zh-CN'))
})

const knownMachines = computed(() =>
  props.machines
    .filter(m => lower(m.availability) !== 'removed')
    .sort((a, b) => machineName(a).localeCompare(machineName(b), 'zh-CN'))
    .map(m => ({ id: m.machineId, label: machineOptionLabel(m) })),
)

function personalHiddenLabel(item: HiddenConfig['personal'][number]) {
  if (item.scope === 'MACHINE') {
    const found = props.machines.find(m => m.machineId === item.targetKey)
    return found ? machineOptionLabel(found) : (item.label ?? item.targetKey)
  }
  const found = knownModels.value.find(m => m.key === item.targetKey)
  return found ? found.label : (item.label ?? item.targetKey)
}

const validAlerts = computed(() => {
  const value = alerts.value
  return value && Number.isInteger(value.cooldownSeconds) && value.cooldownSeconds >= 1 && value.cooldownSeconds <= 86400
    && Number.isInteger(value.aggregateWindowSeconds) && value.aggregateWindowSeconds >= 0 && value.aggregateWindowSeconds <= 120
})

const parsedHealth = computed<HealthSummary | null>(() =>
  health.value && typeof health.value === 'object' ? (health.value as HealthSummary) : null,
)

watch(() => props.palette, value => { colors.value = { ...value } })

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

async function load() {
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
  if (data.some(result => result.status === 'rejected' && result.reason instanceof ApiError && result.reason.status === 401)) {
    emit('expired')
    return
  }
  const [personal, groupList, sessionResult, settings, status, known] = data
  if (qqRevision === qqPreferenceRevision) qq.value = personal.status === 'fulfilled' ? personal.value : null
  qqGroups.value = groupList.status === 'fulfilled' ? items(groupList.value) : []
  sessions.value = sessionResult.status === 'fulfilled' ? sessionResult.value : []
  config.value = settings.status === 'fulfilled' ? settings.value : null
  port.value = config.value?.web?.port ?? config.value?.webPort ?? null
  webEnabled.value = config.value?.web?.enabled ?? config.value?.webEnabled ?? true
  alerts.value = config.value?.qq ? { ...config.value.qq, allowedFaultKinds: [...config.value.qq.allowedFaultKinds] } : null
  health.value = status.status === 'fulfilled' ? status.value : null
  bindings.value = known.status === 'fulfilled' ? items(known.value) : []
}

function showFailure(ex: unknown) {
  if (!active) return
  if (ex instanceof ApiError && ex.status === 401) emit('expired')
  else failure.value = message(ex)
}

async function act<T>(path: string, method: string, data?: unknown, readBack = true) {
  const token = props.user?.csrfToken
  if (!token) return null
  feedback.value = ''
  failure.value = ''
  try {
    const result = await request<T>(path, method, token, data)
    if (!active) return null
    feedback.value = '操作已提交'
    if (readBack) {
      await load()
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
    if (active) emit('expired')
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
    if (binding.bound && binding.enabled === enabled) feedback.value = '通知偏好已保存'
    else failure.value = '通知偏好未保存，请检查当前绑定状态。'
  } catch (ex) {
    showFailure(ex)
    if (!(ex instanceof ApiError && ex.status === 401) && active) {
      try {
        qq.value = await request<QQBinding>('/me/qq')
      } catch (readError) {
        if (readError instanceof ApiError && readError.status === 401) showFailure(readError)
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

async function saveGroup() {
  if (!groupName.value) return
  const path = editGroup.value ? '/groups/' + editGroup.value.id : '/groups'
  await act(path, editGroup.value ? 'PATCH' : 'POST', { name: groupName.value })
  if (!failure.value) { groupName.value = ''; editGroup.value = null }
}

async function saveAlerts() {
  if (!alerts.value || !validAlerts.value) return
  const { route, cooldownSeconds, aggregateWindowSeconds, sendRecovery, allowedFaultKinds } = alerts.value
  const payload: Record<string, unknown> = { cooldownSeconds, aggregateWindowSeconds, sendRecovery, allowedFaultKinds }
  if (route) payload.route = route
  await act('/admin/config', 'PATCH', { qq: payload })
}

async function addGlobalHidden() {
  if (!globalHideModel.value) return
  const model = knownModels.value.find(m => m.key === globalHideModel.value)
  await act('/admin/hidden/models', 'POST', { modelKey: globalHideModel.value, displayName: model?.label ?? globalHideModel.value })
  if (!failure.value) globalHideModel.value = ''
}

async function removeGlobalHidden(modelKey: string) {
  await act('/admin/hidden/models?modelKey=' + encodeURIComponent(modelKey), 'DELETE')
}

async function addPersonalHidden() {
  if (!personalHideTarget.value) return
  const label = personalHideScope.value === 'MACHINE'
    ? knownMachines.value.find(m => m.id === personalHideTarget.value)?.label ?? personalHideTarget.value
    : knownModels.value.find(m => m.key === personalHideTarget.value)?.label ?? personalHideTarget.value
  await act('/me/hidden', 'POST', { scope: personalHideScope.value, targetKey: personalHideTarget.value, label })
  if (!failure.value) personalHideTarget.value = ''
}

async function removePersonalHidden(id: number) {
  await act('/me/hidden/' + id, 'DELETE')
}

watch(() => props.user?.playerId, load, { immediate: true })
onBeforeUnmount(() => {
  active = false
  clearTimeout(gameTimer)
  clearTimeout(copyTimer)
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

    <div class="settings-grid">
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

        <details class="settings-details">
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
            <UiIcon name="bell-off" :size="15" />
            <h2>QQ 通知</h2>
          </div>
          <span v-if="qq?.bound" class="tag-chip good">已绑定</span>
          <span v-else-if="user.playerId" class="tag-chip">未绑定</span>
        </div>

        <p v-if="!user.playerId" class="muted">绑定游戏 ID 后可关联 QQ。</p>
        <template v-else>
          <p v-if="qq?.botEnabled === false" class="muted">QQ 机器人已关闭。</p>
          <p v-else-if="qq?.bound && qq.available === false" class="inline-warning">这个 QQ 暂时无法接收通知。</p>
          <p>{{ qq?.bound || qq?.maskedOpenId || qq?.nickname ? '已绑定 ' + (qq.nickname ?? qq.maskedOpenId ?? '') : '当前未绑定' }}</p>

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
        <p class="muted" style="font-size: 12.5px">仅对你自己生效；默认不显示在机器列表，可在列表工具栏点击「显示所有机器」随时查看。</p>
        <p v-if="!accountBound" class="muted" style="font-size: 12.5px">
          请先在上方绑定 {{ missingBindingsText(user) }} 后再配置个人隐藏。
        </p>
        <template v-else>
          <form class="form-stack" @submit.prevent="addPersonalHidden">
            <div class="segmented" role="group" aria-label="个人隐藏粒度">
              <button type="button" :aria-pressed="personalHideScope === 'MACHINE'" @click="personalHideScope = 'MACHINE'; personalHideTarget = ''">按单台机器</button>
              <button type="button" :aria-pressed="personalHideScope === 'MODEL'" @click="personalHideScope = 'MODEL'; personalHideTarget = ''">按机器类型</button>
            </div>
            <div class="action-row">
              <select v-if="personalHideScope === 'MACHINE'" v-model="personalHideTarget" aria-label="选择要隐藏的机器" style="flex: 1">
                <option value="" disabled>选择一台机器…</option>
                <option v-for="item in knownMachines" :key="item.id" :value="item.id">{{ item.label }}</option>
              </select>
              <select v-else v-model="personalHideTarget" aria-label="选择要隐藏的机器类型" style="flex: 1">
                <option value="" disabled>选择一种机器类型…</option>
                <option v-for="item in knownModels" :key="item.key" :value="item.key">{{ item.label }}（{{ item.count }} 台）</option>
              </select>
              <button class="primary small" type="submit" :disabled="!personalHideTarget">添加隐藏</button>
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
          <p class="muted" style="font-size: 12.5px">对全服所有玩家默认隐藏所选机器类型（如线缆、箱子或发电机），玩家仍可通过「显示所有机器」查看。</p>
          <form class="action-row" @submit.prevent="addGlobalHidden">
            <select v-model="globalHideModel" aria-label="全局隐藏机器类型" style="flex: 1">
              <option value="" disabled>选择要全局隐藏的机器类型…</option>
              <option v-for="item in knownModels" :key="item.key" :value="item.key">{{ item.label }}（{{ item.count }} 台）</option>
            </select>
            <button class="primary small" type="submit" :disabled="!globalHideModel">全局隐藏</button>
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
            <span class="count-chip">{{ qqGroups.length }} 个</span>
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

          <ul v-if="qqGroups.length" class="settings-list">
            <li v-for="row in qqGroups" :key="row.id">
              <strong>{{ row.alias ?? row.name ?? row.maskedOpenId ?? 'QQ群' }}</strong>
              <span class="tag-chip" :class="row.enabled === false ? '' : 'good'">{{ row.enabled === false ? '已停用' : '已启用' }}</span>
              <button type="button" class="small quiet" @click="act('/admin/qq/groups', 'PATCH', { id: row.id, enabled: row.enabled === false })">
                {{ row.enabled === false ? '启用' : '停用' }}
              </button>
              <button type="button" class="small quiet" @click="act('/admin/qq/test', 'POST', { groupId: row.id })">测试</button>
              <button type="button" class="small danger-quiet" @click="removeQqGroup(row)">移除</button>
            </li>
          </ul>
          <p v-else class="muted" style="font-size: 12.5px">尚未登记 QQ 告警群。</p>
        </article>

        <article class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="settings" :size="15" />
              <h2>运行设置</h2>
            </div>
            <span v-if="parsedHealth?.status" class="tag-chip good">{{ parsedHealth.status }}</span>
          </div>

          <div v-if="config" class="form-stack">
            <p class="muted" style="font-size: 12.5px">更改端口后，从新端口打开网页。</p>
            <label>网页端口<input v-model.number="port" type="number" min="1024" max="65535"></label>
            <label class="switch-line"><input v-model="webEnabled" type="checkbox"><span>启用网页</span></label>
            <div class="action-row">
              <button
                type="button"
                class="primary small"
                :disabled="port == null || port < 1024 || port > 65535"
                @click="act('/admin/config', 'PATCH', { web: { enabled: webEnabled, port } })"
              >
                保存
              </button>
              <button type="button" class="small subtle-btn" @click="act('/admin/config/reload', 'POST')">重新加载</button>
            </div>
          </div>
          <p v-else class="muted">配置服务暂不可用。</p>

          <div v-if="parsedHealth" class="health-grid">
            <div class="health-tile">
              <span>存储引擎</span>
              <strong :class="parsedHealth.storageReady ? 'good-text' : 'fault-text'">
                {{ parsedHealth.storageReady ? '就绪' : '异常' }}
              </strong>
            </div>
            <div v-if="parsedHealth.displayAssets" class="health-tile">
              <span>显示资源包</span>
              <strong>{{ parsedHealth.displayAssets.icons ?? 0 }} 图标</strong>
            </div>
            <div v-if="parsedHealth.qqConfigState" class="health-tile">
              <span>QQ 状态</span>
              <strong>{{ parsedHealth.qqConfigState }}</strong>
            </div>
          </div>

          <details v-if="health" class="settings-details">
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
          </div>
          <form class="form-stack" @submit.prevent="saveAlerts">
            <label v-if="alerts.route">推送路由策略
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
              仅控制上述内置 GT 故障类型；自定义报警规则的 QQ 推送由「报警规则」页各自开关控制。
            </p>
            <div class="action-row">
              <button type="submit" class="primary small" :disabled="!validAlerts">保存告警设置</button>
            </div>
          </form>
        </article>

        <article class="settings-card panel">
          <div class="settings-card-head">
            <div class="settings-card-title">
              <UiIcon name="shield" :size="15" />
              <h2>有效会话</h2>
            </div>
            <span class="count-chip">{{ sessions.length }} 个</span>
          </div>

          <ul v-if="sessions.length" class="settings-list">
            <li v-for="session in sessions" :key="session.id">
              <strong>{{ session.username }}</strong>
              <time>{{ shortTime(session.expiresAt) }}</time>
              <button type="button" class="small danger-quiet" @click="act('/admin/sessions/' + session.id, 'DELETE')">撤销</button>
            </li>
          </ul>
          <p v-else class="muted" style="font-size: 12.5px">没有可显示的会话。</p>

          <template v-if="bindings.length">
            <div class="settings-card-head" style="padding-top: 8px; border-top: 1px solid var(--line)">
              <h2>玩家 QQ 绑定</h2>
            </div>
            <ul class="settings-list">
              <li v-for="binding in bindings" :key="binding.playerId">
                <span class="mono" style="font-size: 12px">{{ binding.playerId }}</span>
                <span class="muted">{{ binding.maskedOpenId ?? '—' }}</span>
                <button type="button" class="small danger-quiet" @click="act('/admin/qq/bindings/' + binding.playerId, 'DELETE')">解绑</button>
              </li>
            </ul>
          </template>
        </article>
      </template>
    </div>
  </section>
</template>
