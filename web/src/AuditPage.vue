<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { isUnauthorized, message, request, type Page } from './api'
import { lower, shortTime } from './display'
import SearchableSelect, { type SelectOption } from './components/SearchableSelect.vue'
import UiIcon from './components/UiIcon.vue'

type Scope = 'shared' | 'personal' | 'admin'
type Entry = {
  id: number; actorName?: string; occurredAt: number; action: string; target: string; result: string; scope: Scope
}

const props = defineProps<{ admin: boolean; canReadShared: boolean }>()
const emit = defineEmits<{ expired: [] }>()
const scope = ref<Scope>(props.canReadShared ? 'shared' : 'admin')
const adminScope = ref<Scope | 'all'>('admin')
const rows = ref<Entry[]>([])
const nextCursor = ref('')
const pending = ref(false)
const failure = ref('')
const from = ref('')
const to = ref('')
const action = ref('')
let activeQuery = ''
let sequence = 0

const titles: Record<Scope, string> = { shared: '共享操作', personal: '我的操作', admin: '管理操作' }
const actions: Record<Scope, Record<string, string>> = {
  shared: {
    acknowledge_fault: '确认故障', set_labels: '编辑机器标签', create_group: '创建分组', rename_group: '分组改名',
    delete_group: '删除分组', set_silence: '创建静音', delete_silence: '取消静音',
    create_alert_rule: '创建通知规则', update_alert_rule: '修改通知规则', delete_alert_rule: '删除通知规则',
    consume_alert_rule: '触发并自动删除一次性规则',
  },
  personal: {
    register: '注册账号', login: '登录', logout: '退出登录', change_password: '修改密码', reset_password: '重置密码',
    bind_minecraft: '绑定游戏 ID', qq_binding_code: '申请 QQ 绑定码', qq_bound: '绑定 QQ', qq_unbound: '解除 QQ 绑定',
    qq_notifications_enabled: '开启 QQ 私聊通知', qq_notifications_disabled: '关闭 QQ 私聊通知',
    add_favorite: '收藏机器', remove_favorite: '取消收藏', teleport_machine: '传送到机器',
    hide_machine: '隐藏机器', unhide_machine: '取消隐藏机器',
    create_alert_rule: '创建通知规则', update_alert_rule: '修改通知规则', delete_alert_rule: '删除通知规则',
    consume_alert_rule: '触发并自动删除一次性规则',
  },
  admin: {
    grant_admin: '授予管理员权限', revoke_admin: '撤销管理员权限', issue_password_reset: '生成密码重置码',
    revoke_session: '撤销会话', set_config: '修改配置项', patch_config: '更新配置', reload_config: '重载配置',
    restart_web: '重启网页服务', backup_storage: '备份监控数据库', qq_unbind: '解除用户 QQ 绑定',
    qq_group_code: '生成告警群登记码', qq_group_registered: '登记告警群', qq_group_enabled: '启用告警群',
    qq_group_disabled: '停用告警群', qq_group_removed: '移除告警群', qq_test: '测试 QQ 投递',
    hide_global_model: '全局隐藏机器类型', unhide_global_model: '取消全局隐藏机器类型',
  },
}
const results: Record<string, string> = {
  done: '成功', success: '成功', pending: '待确认', failed: '失败', no_change: '无变更',
  sent: '已送达', delivery_unknown: '投递结果待确认', rejected: '拒绝投递',
}

const scopes = computed<Scope[]>(() => {
  const available: Scope[] = props.canReadShared ? ['shared', 'personal'] : []
  if (props.admin) available.push('admin')
  return available
})
const queryScope = computed(() => scope.value === 'admin' ? adminScope.value : scope.value)
const actionOptions = computed(() => queryScope.value === 'all'
  ? { ...actions.shared, ...actions.personal, ...actions.admin }
  : actions[queryScope.value])

const actionSelectOptions = computed<SelectOption[]>(() => [
  { value: '', label: '全部动作' },
  ...Object.entries(actionOptions.value).map(([key, label]) => ({
    value: key,
    label,
    sublabel: key,
    searchText: `${label} ${key}`,
  })),
])

const validRange = computed(() => {
  const first = from.value ? Date.parse(from.value) : 0
  const last = to.value ? Date.parse(to.value) : Number.POSITIVE_INFINITY
  return first >= 0 && last > first
})

function actionLabel(row: Entry) {
  const normalized = lower(row.scope) as Scope
  return actions[normalized]?.[row.action] ?? row.action
}

function resultClass(value: string) {
  const valueLower = value.toLowerCase()
  if (['success', 'done', 'sent'].includes(valueLower)) return 'good'
  if (valueLower === 'failed' || valueLower === 'rejected') return 'fault'
  if (valueLower === 'pending' || valueLower === 'delivery_unknown') return 'accent'
  return ''
}

function apply() {
  if (!validRange.value) return
  const query = new URLSearchParams({ limit: '50' })
  query.set('scope', queryScope.value)
  if (from.value) query.set('from', String(Date.parse(from.value)))
  if (to.value) query.set('to', String(Date.parse(to.value)))
  if (action.value) query.set('action', action.value)
  activeQuery = query.toString()
  void load()
}

async function load(append = false) {
  if (append && (!nextCursor.value || pending.value)) return
  const epoch = ++sequence
  const path = scope.value === 'admin' ? '/admin/audit' : '/audit'
  const query = new URLSearchParams(activeQuery)
  if (append) query.set('cursor', nextCursor.value)
  else {
    rows.value = []
    nextCursor.value = ''
  }
  pending.value = true
  failure.value = ''
  try {
    const response = await request<Page<Entry>>(path + '?' + query)
    if (epoch !== sequence) return
    rows.value = append ? [...rows.value, ...response.items] : response.items
    nextCursor.value = response.nextCursor ?? ''
  } catch (ex) {
    if (epoch !== sequence) return
    if (isUnauthorized(ex)) emit('expired')
    else failure.value = message(ex)
  } finally {
    if (epoch === sequence) pending.value = false
  }
}

watch(adminScope, () => {
  action.value = ''
  if (scope.value === 'admin') apply()
})
watch(() => props.canReadShared, canRead => {
  if (!canRead && props.admin) scope.value = 'admin'
})
watch(scope, () => {
  from.value = ''
  to.value = ''
  action.value = ''
  apply()
}, { immediate: true })

defineExpose({ reload: apply })
onBeforeUnmount(() => { sequence++ })
</script>

<template>
  <section class="panel" aria-labelledby="audit-title">
    <div class="pane-heading">
      <div class="pane-heading-title">
        <UiIcon name="audit" :size="16" />
        <h1 id="audit-title">操作日志</h1>
        <span class="count-chip">{{ rows.length }}{{ nextCursor ? '+' : '' }} 条</span>
      </div>
      <div class="segmented" aria-label="日志范围">
        <button v-for="name in scopes" :key="name" type="button" :aria-pressed="scope === name" @click="scope = name">
          {{ titles[name] }}
        </button>
      </div>
    </div>

    <div class="audit-content">
      <form class="audit-filters" @submit.prevent="apply">
        <label v-if="scope === 'admin'">管理视图范围
          <select v-model="adminScope">
            <option value="admin">管理操作</option>
            <option value="personal">所有人的个人操作</option>
            <option value="shared">共享操作</option>
            <option value="all">全部记录</option>
          </select>
        </label>
        <label>起始时间<input v-model="from" type="datetime-local"></label>
        <label>结束时间<input v-model="to" type="datetime-local"></label>
        <div class="form-field audit-action-field">
          <span class="form-field-label">动作</span>
          <SearchableSelect
            v-model="action"
            compact
            clearable
            :options="actionSelectOptions"
            aria-label="动作"
            placeholder="全部动作"
            search-placeholder="搜索操作类型或拼音…"
            empty-text="未找到匹配动作"
          />
        </div>
        <button type="submit" class="primary small" :disabled="!validRange">查询</button>
      </form>

      <p v-if="!validRange" class="inline-warning" role="alert">结束时间必须晚于起始时间。</p>
      <p v-if="failure" class="warning" role="alert">{{ failure }}</p>
      <p v-else-if="pending && !rows.length" class="muted" role="status">正在读取日志…</p>
      <div v-else-if="!rows.length" class="empty">
        <UiIcon name="audit" :size="24" />
        <p>此处没有符合条件的操作。</p>
      </div>

      <ul v-if="rows.length" class="audit-rows">
        <li v-for="row in rows" :key="row.id">
          <div class="audit-main">
            <strong>{{ actionLabel(row) }}</strong>
            <span v-if="row.target" class="muted">· {{ row.target }}</span>
          </div>
          <div class="audit-meta">
            <span class="tag-chip">{{ row.actorName ?? '系统' }}</span>
            <time>{{ shortTime(row.occurredAt) }}</time>
            <span class="tag-chip" :class="resultClass(row.result)">
              {{ results[row.result.toLowerCase()] ?? row.result }}
            </span>
          </div>
        </li>
      </ul>

      <div v-if="nextCursor" class="action-row">
        <button type="button" class="subtle-btn" :disabled="pending" @click="load(true)">加载更多</button>
      </div>
    </div>
  </section>
</template>
