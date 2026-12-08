<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { items, message, request, type Group, type Page, type User } from './api'
import { shortTime, validTheme, type ThemeColors } from './display'

type Theme = 'dark' | 'light' | 'custom'
type Session = { id: string; playerName: string; createdAt: number; expiresAt: number }
type QQBinding = { enabled?: boolean; bound?: boolean; maskedOpenId?: string; nickname?: string; playerId?: string }
type QQGroup = { id: string; name?: string; alias?: string; enabled?: boolean; maskedOpenId?: string }
type Challenge = { code: string; expiresAt?: number }
type RuntimeConfig = { web?: { enabled?: boolean; port?: number }; webEnabled?: boolean; webPort?: number; revision?: string }
const props = defineProps<{ user: User; theme: Theme; palette: ThemeColors; split: number; groups: Group[] }>()
const emit = defineEmits<{ theme: [theme: Theme, colors?: ThemeColors]; split: [value: number]; logout: []; refresh: [] }>()
const colors = ref<ThemeColors>({ ...props.palette })
const feedback = ref('')
const failure = ref('')
const qq = ref<QQBinding | null>(null)
const qqPreferencePending = ref(false)
let qqPreferenceRevision = 0
const qqGroups = ref<QQGroup[]>([])
const sessions = ref<Session[]>([])
const qqCode = ref<Challenge | null>(null)
const groupCode = ref<Challenge | null>(null)
const config = ref<RuntimeConfig | null>(null)
const health = ref<unknown>(null)
const bindings = ref<QQBinding[]>([])
const groupName = ref('')
const editGroup = ref<Group | null>(null)
const qqGroupName = ref('')
const port = ref<number | null>(null)
const webEnabled = ref(true)

watch(() => props.palette, value => { colors.value = { ...value } })

async function load() {
  const qqRevision = qqPreferencePending.value ? null : qqPreferenceRevision
  const data = await Promise.allSettled([
    qqRevision === null ? Promise.resolve(null) : request<QQBinding>('/me/qq'),
    props.user.role === 'admin' ? request<QQGroup[] | Page<QQGroup>>('/admin/qq/groups') : Promise.resolve([]),
    props.user.role === 'admin' ? request<Session[]>('/admin/sessions') : Promise.resolve([]),
    props.user.role === 'admin' ? request<RuntimeConfig>('/admin/config') : Promise.resolve(null),
    props.user.role === 'admin' ? request<unknown>('/admin/health') : Promise.resolve(null),
    props.user.role === 'admin' ? request<QQBinding[] | Page<QQBinding>>('/admin/qq/bindings') : Promise.resolve([]),
  ] as const)
  const [personal, groups, active, settings, status, known] = data
  if (qqRevision === qqPreferenceRevision) qq.value = personal.status === 'fulfilled' ? personal.value : null
  qqGroups.value = groups.status === 'fulfilled' ? items(groups.value) : []
  sessions.value = active.status === 'fulfilled' ? active.value : []
  config.value = settings.status === 'fulfilled' ? settings.value : null
  port.value = config.value?.web?.port ?? config.value?.webPort ?? null
  webEnabled.value = config.value?.web?.enabled ?? config.value?.webEnabled ?? true
  health.value = status.status === 'fulfilled' ? status.value : null
  bindings.value = known.status === 'fulfilled' ? items(known.value) : []
}

async function act<T>(path: string, method: string, data?: unknown, readBack = true) {
  feedback.value = ''
  failure.value = ''
  try {
    const result = await request<T>(path, method, props.user.csrfToken, data)
    feedback.value = '操作已提交'
    if (readBack) { await load(); emit('refresh') }
    return result
  } catch (ex) {
    failure.value = message(ex)
    return null
  }
}

async function getQqCode() {
  qqCode.value = await act<Challenge>('/me/qq/challenges', 'POST', undefined, false)
}
async function saveQqPreference(enabled: boolean) {
  if (!qq.value?.bound || qqPreferencePending.value) return
  const csrf = props.user.csrfToken
  qqPreferencePending.value = true
  qqPreferenceRevision++
  feedback.value = ''
  failure.value = ''
  try {
    const binding = await request<QQBinding>('/me/qq/preferences', 'PATCH', csrf, { enabled })
    qq.value = binding
    if (binding.bound && binding.enabled === enabled) feedback.value = '通知偏好已保存'
    else failure.value = '通知偏好未保存，请检查当前绑定状态。'
  } catch (ex) {
    failure.value = message(ex)
    try {
      qq.value = await request<QQBinding>('/me/qq')
    } catch {
      failure.value += ' 未能重新读取绑定状态。'
    }
  } finally {
    qqPreferencePending.value = false
  }
}
async function getGroupCode() {
  groupCode.value = await act<Challenge>('/admin/qq/group-challenges', 'POST', { alias: qqGroupName.value }, false)
}
async function saveGroup() {
  if (!groupName.value) return
  const path = editGroup.value ? '/groups/' + editGroup.value.id : '/groups'
  await act(path, editGroup.value ? 'PATCH' : 'POST', { name: groupName.value })
  if (!failure.value) { groupName.value = ''; editGroup.value = null }
}

onMounted(load)
</script>

<template>
  <section class="settings-layout">
    <div class="settings-toolbar"><h1>设置</h1><button class="quiet" @click="$emit('logout')">退出登录</button></div>
    <p v-if="failure" class="warning" role="alert">{{ failure }}</p>
    <p v-if="feedback" class="save-hint" role="status">{{ feedback }}</p>

    <article class="settings-card panel">
      <h2>外观</h2>
      <div class="segmented">
        <button :aria-pressed="theme === 'dark'" @click="$emit('theme', 'dark')">深色</button>
        <button :aria-pressed="theme === 'light'" @click="$emit('theme', 'light')">浅色</button>
        <button :aria-pressed="theme === 'custom'" :disabled="!validTheme(colors)" @click="$emit('theme', 'custom', colors)">自定义</button>
      </div>
      <div class="color-inputs">
        <label>背景<input v-model="colors.background" type="color"></label>
        <label>面板<input v-model="colors.panel" type="color"></label>
        <label>正文<input v-model="colors.text" type="color"></label>
        <label>强调色<input v-model="colors.accent" type="color"></label>
      </div>
      <p v-if="!validTheme(colors)" class="inline-warning">颜色对比度过低，请提高文字或强调色与背景的对比。</p>
      <button v-else class="small quiet" @click="$emit('theme', 'custom', colors)">应用自定义配色</button>
      <label class="split-input">列表宽度 <strong>{{ split }}%</strong>
        <input type="range" min="40" max="70" step="1" :value="split" @input="$emit('split', Number(($event.target as HTMLInputElement).value))">
      </label>
    </article>

    <article class="settings-card panel">
      <h2>QQ 通知</h2>
      <p>{{ qq?.bound || qq?.maskedOpenId || qq?.nickname ? '已绑定 ' + (qq.nickname ?? qq.maskedOpenId ?? '') : '当前未绑定' }}</p>
      <button :disabled="qq === null" @click="getQqCode">获取绑定码</button>
      <button v-if="qq?.bound || qq?.maskedOpenId" class="quiet" :disabled="qqPreferencePending" @click="act('/me/qq', 'DELETE')">解除绑定</button>
      <div v-if="qqCode" class="binding-code">
        <p>在 QQ 私聊机器人发送下列指令。</p>
        <code>/绑定 {{ qqCode.code }}</code>
        <p class="muted">{{ qqCode.expiresAt ? '有效至 ' + shortTime(qqCode.expiresAt) : '绑定码十分钟内有效' }}</p>
        <button class="small" @click="load">刷新绑定状态</button>
      </div>
      <label v-if="qq" class="checkbox-line"><input type="checkbox" :checked="qq.enabled === true"
        :disabled="!qq.bound || qqPreferencePending" @click.prevent="saveQqPreference(qq.enabled !== true)">接收私聊告警</label>
      <p v-else class="muted">通知模块暂不可用。</p>
    </article>

    <template v-if="user.role === 'admin'">
      <article class="settings-card panel">
        <h2>机器分组</h2>
        <form class="action-row" @submit.prevent="saveGroup">
          <input v-model.trim="groupName" maxlength="48" aria-label="分组名称" placeholder="分组名称">
          <button class="primary" type="submit" :disabled="!groupName">{{ editGroup ? '保存名称' : '创建分组' }}</button>
          <button v-if="editGroup" type="button" @click="editGroup = null; groupName = ''">取消</button>
        </form>
        <ul class="settings-list">
          <li v-for="group in groups" :key="group.id">
            <span>{{ group.name }}</span><button class="small quiet" @click="editGroup = group; groupName = group.name">改名</button>
            <button class="small quiet" @click="act('/groups/' + group.id, 'DELETE')">删除分组</button>
          </li>
        </ul>
      </article>
      <article class="settings-card panel">
        <h2>告警群组</h2>
        <form class="action-row" @submit.prevent="getGroupCode">
          <input v-model.trim="qqGroupName" maxlength="48" aria-label="群组备注" placeholder="群组备注">
          <button class="primary" type="submit">登记新群</button>
        </form>
        <div v-if="groupCode" class="binding-code"><p>由群管理员在目标群中回复机器人。</p><code>/绑定群 {{ groupCode.code }}</code></div>
        <ul class="settings-list">
          <li v-for="row in qqGroups" :key="row.id">
            <strong>{{ row.alias ?? row.name ?? row.maskedOpenId ?? 'QQ群' }}</strong>
            <button class="small quiet" @click="act('/admin/qq/groups', 'PATCH', { id: row.id, enabled: row.enabled === false })">{{ row.enabled === false ? '启用' : '停用' }}</button>
            <button class="small quiet" @click="act('/admin/qq/test', 'POST', { groupId: row.id })">测试</button>
            <button class="small quiet" @click="act('/admin/qq/groups/' + row.id, 'DELETE')">移除</button>
          </li>
        </ul>
      </article>
      <article class="settings-card panel">
        <h2>运行设置</h2>
        <div v-if="config" class="form-stack">
          <p class="muted">更改端口后，从新端口打开网页。</p>
          <label>网页端口 <input v-model.number="port" type="number" min="1024" max="65535"></label>
          <label class="checkbox-line"><input v-model="webEnabled" type="checkbox">启用网页</label>
          <div class="action-row">
            <button class="primary" :disabled="port == null || port < 1024 || port > 65535"
              @click="act('/admin/config', 'PATCH', { web: { enabled: webEnabled, port } })">保存</button>
            <button @click="act('/admin/config/reload', 'POST')">重新加载</button>
          </div>
        </div>
        <p v-else class="muted">配置服务暂不可用。</p>
        <details v-if="health"><summary>模块状态</summary><pre class="health-state">{{ JSON.stringify(health, null, 2) }}</pre></details>
      </article>
      <article class="settings-card panel">
        <h2>有效会话</h2>
        <ul v-if="sessions.length" class="settings-list">
          <li v-for="session in sessions" :key="session.id">
            <strong>{{ session.playerName }}</strong><time>{{ shortTime(session.expiresAt) }}</time>
            <button class="small quiet" @click="act('/admin/sessions/' + session.id, 'DELETE')">撤销</button>
          </li>
        </ul>
        <p v-else class="muted">没有可显示的会话。</p>
        <h2 v-if="bindings.length">玩家 QQ 绑定</h2>
        <ul v-if="bindings.length" class="settings-list">
          <li v-for="binding in bindings" :key="binding.playerId">
            <span>{{ binding.playerId }}</span><span>{{ binding.maskedOpenId ?? '—' }}</span>
            <button class="small quiet" @click="act('/admin/qq/bindings/' + binding.playerId, 'DELETE')">解绑</button>
          </li>
        </ul>
      </article>
    </template>
  </section>
</template>
