<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { AlertRule, AlertRuleType, Machine } from './api'
import {
  alertRuleTypeOptions, duration, lower, machineModelKey, machineModelLabel,
  machineName, machineOptionLabel,
} from './display'
import UiIcon from './components/UiIcon.vue'

export interface AlertDraftSeed {
  scope: 'MACHINE' | 'MODEL'
  targetKey: string
  targetLabel: string
}

const props = defineProps<{
  rules: AlertRule[]
  machines: Machine[]
  pending: boolean
  seed?: AlertDraftSeed | null
  resetToken?: number
}>()

const emit = defineEmits<{
  create: [payload: Omit<AlertRule, 'id' | 'updatedAt'>]
  update: [id: number, payload: Omit<AlertRule, 'id' | 'updatedAt'>, fromForm: boolean]
  remove: [id: number]
  consumeSeed: []
}>()

const gracePresets = [
  { label: '立即 (0秒)', value: 0 },
  { label: '15 秒', value: 15 },
  { label: '1 分钟', value: 60 },
  { label: '5 分钟', value: 300 },
  { label: '15 分钟', value: 900 },
]

const editingId = ref<number | null>(null)
const editingTargetLabel = ref('')
const name = ref('')
const scope = ref<'MACHINE' | 'MODEL'>('MACHINE')
const targetKey = ref('')
const ruleType = ref<AlertRuleType>('STOPPED_RUNNING')
const graceSeconds = ref(15)
const threshold = ref<number>(100)
const enabled = ref(true)
const notifyQq = ref(true)

const orderedMachines = computed(() =>
  props.machines
    .filter(m => lower(m.availability) !== 'removed')
    .sort((a, b) => machineName(a).localeCompare(machineName(b), 'zh-CN'))
    .map(m => ({ id: m.machineId, label: machineOptionLabel(m) })),
)

const orderedModels = computed(() => {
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

const currentTypeInfo = computed(() => alertRuleTypeOptions.find(opt => opt.value === ruleType.value) ?? alertRuleTypeOptions[0])

const missingEditingMachine = computed(() =>
  editingId.value != null && scope.value === 'MACHINE' && Boolean(targetKey.value)
  && !orderedMachines.value.some(m => m.id === targetKey.value),
)

const missingEditingModel = computed(() =>
  editingId.value != null && scope.value === 'MODEL' && Boolean(targetKey.value)
  && !orderedModels.value.some(m => m.key === targetKey.value),
)

const resolvedTargetLabel = computed(() => {
  if (scope.value === 'MACHINE') {
    const found = props.machines.find(m => m.machineId === targetKey.value)
    return found ? machineName(found) : (editingTargetLabel.value || targetKey.value)
  }
  const found = orderedModels.value.find(m => m.key === targetKey.value)
  return found ? found.label : (editingTargetLabel.value || targetKey.value)
})

const validTarget = computed(() => {
  const key = targetKey.value.trim()
  if (!key) return false
  if (scope.value === 'MACHINE') {
    return orderedMachines.value.some(m => m.id === key) || missingEditingMachine.value
  }
  return orderedModels.value.some(m => m.key === key) || missingEditingModel.value
})

const valid = computed(() =>
  validTarget.value
  && (ruleType.value === 'MACHINE_REMOVED'
    || (Number.isInteger(graceSeconds.value) && graceSeconds.value >= 0 && graceSeconds.value <= 86400))
  && (ruleType.value !== 'LOW_ENERGY_DRAW'
    || (Number.isInteger(threshold.value) && threshold.value >= 1 && threshold.value <= 1_000_000_000)),
)

watch(() => props.seed, seed => {
  if (!seed) return
  editingId.value = null
  editingTargetLabel.value = seed.targetLabel
  scope.value = seed.scope
  targetKey.value = seed.targetKey
  ruleType.value = 'STOPPED_RUNNING'
  graceSeconds.value = 15
  enabled.value = true
  notifyQq.value = true
  name.value = `${seed.targetLabel} 停止运行报警`
  emit('consumeSeed')
}, { immediate: true })

watch(() => props.resetToken, (next, prev) => {
  if (next != null && next !== prev) resetForm()
})

function changeScope(next: 'MACHINE' | 'MODEL') {
  if (scope.value === next) return
  scope.value = next
  targetKey.value = ''
  editingTargetLabel.value = ''
}

function ruleTypeLabel(type: string) {
  return alertRuleTypeOptions.find(o => o.value === type)?.label ?? type
}

function describeRule(rule: AlertRule) {
  const base = ruleTypeLabel(rule.ruleType)
  const extra = rule.ruleType === 'LOW_ENERGY_DRAW' && rule.threshold != null ? ` (< ${rule.threshold} EU/t 或 mB/t)` : ''
  const grace = rule.graceSeconds > 0 ? ` · 持续 ${duration(rule.graceSeconds * 1000)}` : ' · 立即触发'
  return base + extra + grace
}

function displayTarget(rule: AlertRule) {
  if (rule.scope === 'MACHINE') {
    const found = props.machines.find(m => m.machineId === rule.targetKey)
    return found ? machineOptionLabel(found) : `${rule.targetLabel || rule.targetKey.slice(0, 8)}（未追踪）`
  }
  const found = orderedModels.value.find(m => m.key === rule.targetKey)
  return found ? `${found.label} (${found.count} 台)` : (rule.targetLabel || rule.targetKey)
}

function startEdit(rule: AlertRule) {
  editingId.value = rule.id
  editingTargetLabel.value = rule.targetLabel ?? ''
  name.value = rule.name
  scope.value = rule.scope
  targetKey.value = rule.targetKey
  ruleType.value = rule.ruleType
  graceSeconds.value = rule.graceSeconds
  threshold.value = rule.threshold ?? 100
  enabled.value = rule.enabled
  notifyQq.value = rule.notifyQq
}

function resetForm() {
  editingId.value = null
  editingTargetLabel.value = ''
  name.value = ''
  targetKey.value = ''
  ruleType.value = 'STOPPED_RUNNING'
  graceSeconds.value = 15
  threshold.value = 100
  enabled.value = true
  notifyQq.value = true
}

function removeRule(rule: AlertRule) {
  if (props.pending) return
  if (!window.confirm(`确定删除报警规则「${rule.name}」？`)) return
  if (editingId.value === rule.id) resetForm()
  emit('remove', rule.id)
}

function toggleEnabled(rule: AlertRule) {
  if (props.pending) return
  emit('update', rule.id, {
    name: rule.name,
    scope: rule.scope,
    targetKey: rule.targetKey,
    targetLabel: rule.targetLabel ?? null,
    ruleType: rule.ruleType,
    graceSeconds: rule.graceSeconds,
    threshold: rule.threshold ?? null,
    enabled: !rule.enabled,
    notifyQq: rule.notifyQq,
  }, false)
}

function submit() {
  if (!valid.value || props.pending) return
  const finalName = name.value.trim() || `${resolvedTargetLabel.value} ${currentTypeInfo.value.label}`
  const payload: Omit<AlertRule, 'id' | 'updatedAt'> = {
    name: finalName,
    scope: scope.value,
    targetKey: targetKey.value,
    targetLabel: resolvedTargetLabel.value || null,
    ruleType: ruleType.value,
    graceSeconds: ruleType.value === 'MACHINE_REMOVED' ? 0 : graceSeconds.value,
    threshold: ruleType.value === 'LOW_ENERGY_DRAW' ? threshold.value : null,
    enabled: enabled.value,
    notifyQq: notifyQq.value,
  }
  if (editingId.value != null) {
    emit('update', editingId.value, payload, true)
  } else {
    emit('create', payload)
  }
}
</script>

<template>
  <section class="settings-page" aria-label="报警规则">
    <div class="page-header">
      <div>
        <h1>自定义报警规则</h1>
        <p class="page-header-sub">所有登录用户均可查看和编辑。触发后将记录到故障列表，并按规则设置推送 QQ（遵循在线私聊优先、无人收到回退群聊）。</p>
      </div>
      <span class="count-chip">{{ rules.length }} 条规则</span>
    </div>

    <div class="two-col-page">
      <article class="panel">
        <div class="pane-heading">
          <div class="pane-heading-title">
            <UiIcon name="bell" :size="15" />
            <h2>已配置的规则</h2>
          </div>
          <span class="count-chip">{{ rules.filter(r => r.enabled).length }} 条启用</span>
        </div>

        <div v-if="!rules.length" class="empty">
          <UiIcon name="bell" :size="26" />
          <p>当前还没有自定义报警规则。</p>
          <span class="empty-sub">可以在右侧为油泵、采矿机等关键设备添加「停止运行报警」或「区块卸载报警」。</span>
        </div>

        <ul v-else class="silence-cards">
          <li v-for="rule in rules" :key="rule.id" class="silence-item" :style="{ opacity: rule.enabled ? 1 : 0.62 }">
            <div class="silence-info">
              <div class="silence-title">
                <span class="tag-chip" :class="rule.scope === 'MODEL' ? 'accent' : ''">
                  {{ rule.scope === 'MODEL' ? '同型号全部' : '单台机器' }}
                </span>
                <strong>{{ rule.name }}</strong>
                <span v-if="rule.notifyQq" class="tag-chip good">QQ 推送</span>
                <span v-else class="tag-chip">仅网页记录</span>
              </div>
              <div class="silence-time">
                <span>目标：{{ displayTarget(rule) }}</span>
                <span class="subtle">·</span>
                <span>{{ describeRule(rule) }}</span>
              </div>
            </div>
            <div class="action-row" style="flex: none">
              <label class="switch-line" :title="rule.enabled ? '点击停用规则' : '点击启用规则'">
                <input
                  type="checkbox"
                  :checked="rule.enabled"
                  :disabled="pending"
                  :aria-label="'启用规则 ' + rule.name"
                  @click.prevent="toggleEnabled(rule)"
                >
              </label>
              <button type="button" class="small quiet" :disabled="pending" @click="startEdit(rule)">编辑</button>
              <button type="button" class="small danger-quiet" :disabled="pending" @click="removeRule(rule)">删除</button>
            </div>
          </li>
        </ul>
      </article>

      <article class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon :name="editingId != null ? 'edit' : 'plus'" :size="15" />
            <h2>{{ editingId != null ? '编辑报警规则' : '新建报警规则' }}</h2>
          </div>
          <button v-if="editingId != null" type="button" class="small quiet" @click="resetForm">取消编辑</button>
        </div>

        <form class="form-stack" @submit.prevent="submit">
          <label>规则名称（可选，留空自动生成）
            <input v-model.trim="name" maxlength="80" placeholder="例如：采矿机停止运行监测">
          </label>

          <div>
            <span class="muted" style="font-size: 12px; display: block; margin-bottom: 5px">作用范围</span>
            <div class="segmented" role="group" aria-label="规则作用范围">
              <button type="button" :aria-pressed="scope === 'MACHINE'" @click="changeScope('MACHINE')">单台机器实例</button>
              <button type="button" :aria-pressed="scope === 'MODEL'" @click="changeScope('MODEL')">同型号全部实例</button>
            </div>
          </div>

          <label v-if="scope === 'MACHINE'">目标机器（也可在机器详情页直接点击「配置报警」）
            <select v-model="targetKey" required>
              <option value="" disabled>选择一台机器…</option>
              <option v-if="missingEditingMachine" :value="targetKey">{{ editingTargetLabel || targetKey }}（当前未追踪）</option>
              <option v-for="item in orderedMachines" :key="item.id" :value="item.id">{{ item.label }}</option>
            </select>
          </label>

          <label v-else>目标机器型号
            <select v-model="targetKey" required>
              <option value="" disabled>选择一种机器型号…</option>
              <option v-if="missingEditingModel" :value="targetKey">{{ editingTargetLabel || targetKey }}（当前未追踪）</option>
              <option v-for="item in orderedModels" :key="item.key" :value="item.key">
                {{ item.label }}（当前 {{ item.count }} 台）
              </option>
            </select>
          </label>

          <label>触发条件
            <select v-model="ruleType">
              <option v-for="opt in alertRuleTypeOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
            </select>
          </label>
          <p class="muted" style="font-size: 12px; margin-top: -6px">{{ currentTypeInfo.desc }}</p>

          <template v-if="ruleType === 'LOW_ENERGY_DRAW'">
            <label>耗能下限阈值（EU/t 或 mB/t）
              <input v-model.number="threshold" type="number" required min="1" max="1000000000" step="1">
            </label>
          </template>

          <template v-if="ruleType !== 'MACHINE_REMOVED'">
            <label>防抖持续时间（秒，防止配方切换瞬间误报）
              <input v-model.number="graceSeconds" type="number" required min="0" max="86400" step="1">
            </label>
            <div class="preset-chips" aria-label="防抖快捷预设">
              <button
                v-for="preset in gracePresets"
                :key="preset.value"
                type="button"
                class="small"
                :aria-pressed="graceSeconds === preset.value"
                @click="graceSeconds = preset.value"
              >
                {{ preset.label }}
              </button>
            </div>
          </template>

          <label class="switch-line">
            <input v-model="notifyQq" type="checkbox">
            <span>触发与恢复时推送 QQ 通知</span>
          </label>
          <label class="switch-line">
            <input v-model="enabled" type="checkbox">
            <span>立即启用此规则</span>
          </label>

          <div class="action-row" style="padding-top: 4px">
            <button type="submit" class="primary" :disabled="!valid || pending">
              {{ editingId != null ? '保存修改' : '添加报警规则' }}
            </button>
          </div>
        </form>
      </article>
    </div>
  </section>
</template>
