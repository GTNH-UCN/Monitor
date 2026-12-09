<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { AlertRule, AlertRuleTarget, AlertRuleType, Machine } from './api'
import {
  alertRuleTypeOptions, coordinates, dimensionName, duration, lower, machineModelKey,
  machineModelOptions, machineName, machineOptionLabel,
} from './display'
import SearchableSelect, { type SelectOption } from './components/SearchableSelect.vue'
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
const editingTargetLabels = ref<Record<string, string>>({})
const name = ref('')
const scope = ref<'MACHINE' | 'MODEL'>('MACHINE')
const selectedTargets = ref<string[]>([])
const ruleType = ref<AlertRuleType>('STOPPED_RUNNING')
const graceSeconds = ref(15)
const threshold = ref<number>(100)
const enabled = ref(true)
const notifyQq = ref(true)
const editingNotice = ref('')

const machineMap = computed(() => new Map(props.machines.map(m => [m.machineId, m])))

const orderedMachines = computed(() =>
  props.machines
    .filter(m => lower(m.availability) !== 'removed')
    .sort((a, b) => machineName(a).localeCompare(machineName(b), 'zh-CN')),
)

const orderedModels = computed(() => machineModelOptions(props.machines))
const modelMap = computed(() => new Map(orderedModels.value.map(m => [m.key, m])))

const machineOptions = computed<SelectOption[]>(() => {
  const list: SelectOption[] = []
  const seen = new Set<string>()
  for (const m of orderedMachines.value) {
    seen.add(m.machineId)
    list.push({
      value: m.machineId,
      label: machineName(m),
      sublabel: `${dimensionName(m.dimension)} · ${coordinates(m)}`,
      badge: m.metaId != null ? `GT #${m.metaId}` : undefined,
      searchText: `${machineName(m)} ${m.alias ?? ''} ${m.display?.name ?? ''} ${m.name} ${dimensionName(m.dimension)} ${coordinates(m)} ${machineModelKey(m)}`,
    })
  }
  if (scope.value === 'MACHINE') {
    for (const key of selectedTargets.value) {
      if (seen.has(key)) continue
      const existing = machineMap.value.get(key)
      const statusText = existing && lower(existing.availability) === 'removed' ? '已移除' : '未追踪'
      const baseLabel = existing ? machineName(existing) : (editingTargetLabels.value[key] || key.slice(0, 8))
      list.unshift({
        value: key,
        label: `${baseLabel}（${statusText}）`,
        sublabel: existing ? `${dimensionName(existing.dimension)} · ${coordinates(existing)}` : key,
        badge: statusText,
      })
    }
  }
  return list
})

const modelOptions = computed<SelectOption[]>(() => {
  const list: SelectOption[] = []
  const seen = new Set<string>()
  for (const item of orderedModels.value) {
    seen.add(item.key)
    list.push({
      value: item.key,
      label: item.label,
      sublabel: item.key,
      badge: `${item.count} 台`,
      searchText: `${item.label} ${item.key}`,
    })
  }
  if (scope.value === 'MODEL') {
    for (const key of selectedTargets.value) {
      if (seen.has(key)) continue
      const baseLabel = editingTargetLabels.value[key] || key
      list.unshift({
        value: key,
        label: `${baseLabel}（当前无存活实例）`,
        sublabel: key,
        badge: '0 台',
      })
    }
  }
  return list
})

const currentTypeInfo = computed(() =>
  alertRuleTypeOptions.find(opt => opt.value === ruleType.value) ?? alertRuleTypeOptions[0],
)

function normalizedTargets(rule: AlertRule): AlertRuleTarget[] {
  if (rule.targets && rule.targets.length > 0) return rule.targets
  return rule.targetKey ? [{ targetKey: rule.targetKey, targetLabel: rule.targetLabel ?? null }] : []
}

function labelForTarget(ruleScope: 'MACHINE' | 'MODEL', key: string, storedLabel?: string | null) {
  if (ruleScope === 'MACHINE') {
    const found = machineMap.value.get(key)
    if (found) {
      const removed = lower(found.availability) === 'removed'
      return removed ? `${machineName(found)}（已移除）` : machineName(found)
    }
    return `${storedLabel || key.slice(0, 8)}（未追踪）`
  }
  const found = modelMap.value.get(key)
  return found ? found.label : (storedLabel || key)
}

function detailLabelForTarget(ruleScope: 'MACHINE' | 'MODEL', key: string, storedLabel?: string | null) {
  if (ruleScope === 'MACHINE') {
    const found = machineMap.value.get(key)
    if (found) return machineOptionLabel(found)
    return `${storedLabel || key.slice(0, 8)}（未追踪）`
  }
  const found = modelMap.value.get(key)
  return found ? `${found.label}（${found.count} 台）` : (storedLabel || key)
}

function matchedModelMachineCount(rule: AlertRule) {
  if (rule.scope !== 'MODEL') return 0
  let total = 0
  for (const t of normalizedTargets(rule)) {
    total += modelMap.value.get(t.targetKey)?.count ?? 0
  }
  return total
}

function ruleTargetChips(rule: AlertRule) {
  const list = normalizedTargets(rule).map(t => ({
    key: t.targetKey,
    short: labelForTarget(rule.scope, t.targetKey, t.targetLabel),
    full: detailLabelForTarget(rule.scope, t.targetKey, t.targetLabel),
  }))
  return {
    visible: list.slice(0, 4),
    overflow: list.slice(4),
    total: list.length,
  }
}

const resolvedTargetEntries = computed<AlertRuleTarget[]>(() =>
  selectedTargets.value.map(key => {
    if (scope.value === 'MACHINE') {
      const found = machineMap.value.get(key)
      return { targetKey: key, targetLabel: found ? machineName(found) : (editingTargetLabels.value[key] || null) }
    }
    const found = modelMap.value.get(key)
    return { targetKey: key, targetLabel: found ? found.label : (editingTargetLabels.value[key] || null) }
  }),
)

const autoTargetSummary = computed(() => {
  const entries = resolvedTargetEntries.value
  if (!entries.length) return ''
  const first = entries[0].targetLabel || entries[0].targetKey
  return entries.length === 1 ? first : `${first} 等 ${entries.length} 项`
})

const selectedModelTotalMachines = computed(() => {
  if (scope.value !== 'MODEL') return 0
  return selectedTargets.value.reduce((sum, key) => sum + (modelMap.value.get(key)?.count ?? 0), 0)
})

const valid = computed(() =>
  selectedTargets.value.length > 0
  && selectedTargets.value.length <= 100
  && (ruleType.value === 'MACHINE_REMOVED'
    || (Number.isInteger(graceSeconds.value) && graceSeconds.value >= 0 && graceSeconds.value <= 86400))
  && (ruleType.value !== 'LOW_ENERGY_DRAW'
    || (Number.isInteger(threshold.value) && threshold.value >= 1 && threshold.value <= 1_000_000_000)),
)

watch(() => props.seed, seed => {
  if (!seed) return
  editingId.value = null
  editingNotice.value = ''
  editingTargetLabels.value = { [seed.targetKey]: seed.targetLabel }
  scope.value = seed.scope
  selectedTargets.value = [seed.targetKey]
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

// 轮询同步：若正在编辑的规则被他人删除，自动退出编辑态避免提交 404
watch(() => props.rules, rules => {
  if (editingId.value != null && !rules.some(r => r.id === editingId.value)) {
    resetForm()
    editingNotice.value = '原编辑的报警规则已被删除，已重置表单。'
  }
})

// 切换触发条件离开「机器移除报警」时，若防抖仍为 0 秒则恢复更安全的 15 秒默认防抖
watch(ruleType, (next, prev) => {
  if (prev === 'MACHINE_REMOVED' && next !== 'MACHINE_REMOVED' && graceSeconds.value === 0) {
    graceSeconds.value = 15
  }
})

function changeScope(next: 'MACHINE' | 'MODEL') {
  if (scope.value === next) return
  scope.value = next
  selectedTargets.value = []
  editingTargetLabels.value = {}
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

function startEdit(rule: AlertRule) {
  editingNotice.value = ''
  editingId.value = rule.id
  const targets = normalizedTargets(rule)
  const labels: Record<string, string> = {}
  for (const t of targets) {
    if (t.targetLabel) labels[t.targetKey] = t.targetLabel
  }
  editingTargetLabels.value = labels
  name.value = rule.name
  scope.value = rule.scope
  selectedTargets.value = targets.map(t => t.targetKey)
  ruleType.value = rule.ruleType
  graceSeconds.value = rule.graceSeconds
  threshold.value = rule.threshold ?? 100
  enabled.value = rule.enabled
  notifyQq.value = rule.notifyQq
}

function resetForm() {
  editingId.value = null
  editingNotice.value = ''
  editingTargetLabels.value = {}
  name.value = ''
  scope.value = 'MACHINE'
  selectedTargets.value = []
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
  const targets = normalizedTargets(rule)
  emit('update', rule.id, {
    name: rule.name,
    scope: rule.scope,
    targetKey: targets[0]?.targetKey ?? rule.targetKey,
    targetLabel: rule.targetLabel ?? null,
    targets,
    ruleType: rule.ruleType,
    graceSeconds: rule.graceSeconds,
    threshold: rule.threshold ?? null,
    enabled: !rule.enabled,
    notifyQq: rule.notifyQq,
  }, false)
}

function buildAutoRuleName(summary: string, suffix: string) {
  const tail = ` ${suffix}`
  const maxPrefix = Math.max(1, 80 - [...tail].length)
  const chars = [...summary]
  const head = chars.length > maxPrefix ? chars.slice(0, maxPrefix).join('').trim() : summary
  return (head + tail).trim()
}

function submit() {
  if (!valid.value || props.pending) return
  const targets = resolvedTargetEntries.value
  const summary = autoTargetSummary.value
  const finalName = name.value.trim() || buildAutoRuleName(summary, currentTypeInfo.value.label)
  const payload: Omit<AlertRule, 'id' | 'updatedAt'> = {
    name: finalName,
    scope: scope.value,
    targetKey: targets[0].targetKey,
    targetLabel: summary || null,
    targets,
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
        <p class="page-header-sub">完成 Minecraft 游戏账号与 QQ 双重绑定的成员均可查看和编辑。每条规则支持同时选择多个机器实例或多个机器型号。</p>
      </div>
      <span class="count-chip">{{ rules.length }} 条规则</span>
    </div>

    <p v-if="editingNotice" class="inline-warning" role="status">{{ editingNotice }}</p>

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
          <span class="empty-sub">可以在右侧将 LV / MV / HV 电动泵等多个型号或指定多台设备加入同一条规则进行监测。</span>
        </div>

        <ul v-else class="silence-cards">
          <li
            v-for="rule in rules"
            :key="rule.id"
            class="silence-item alert-rule-item"
            :class="{ editing: editingId === rule.id, disabled: !rule.enabled }"
          >
            <div class="silence-info">
              <div class="silence-title">
                <span class="tag-chip" :class="rule.scope === 'MODEL' ? 'accent' : ''">
                  {{ rule.scope === 'MODEL' ? '多型号监测' : '指定实例' }}
                </span>
                <strong>{{ rule.name }}</strong>
                <span v-if="editingId === rule.id" class="tag-chip accent">编辑中</span>
                <span v-if="rule.notifyQq" class="tag-chip good">QQ 推送</span>
                <span v-else class="tag-chip">仅网页记录</span>
              </div>

              <div class="rule-targets-row">
                <span
                  v-for="chip in ruleTargetChips(rule).visible"
                  :key="chip.key"
                  class="rule-target-chip"
                  :title="chip.full"
                >
                  {{ chip.short }}
                </span>
                <span
                  v-if="ruleTargetChips(rule).overflow.length"
                  class="rule-target-chip more"
                  :title="ruleTargetChips(rule).overflow.map(c => c.full).join('、')"
                >
                  +{{ ruleTargetChips(rule).overflow.length }} 项
                </span>
                <span v-if="rule.scope === 'MODEL'" class="rule-target-count">
                  共匹配 {{ matchedModelMachineCount(rule) }} 台
                </span>
              </div>

              <div class="silence-time">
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
            <input v-model.trim="name" maxlength="80" placeholder="例如：各阶段电动泵停止运行监测">
          </label>

          <div>
            <span class="muted" style="font-size: 12px; display: block; margin-bottom: 5px">作用范围</span>
            <div class="segmented" role="group" aria-label="规则作用范围">
              <button type="button" :aria-pressed="scope === 'MACHINE'" @click="changeScope('MACHINE')">指定机器实例（可多选）</button>
              <button type="button" :aria-pressed="scope === 'MODEL'" @click="changeScope('MODEL')">同型号机器（可多选）</button>
            </div>
          </div>

          <div v-if="scope === 'MACHINE'" class="form-field">
            <span class="form-field-label">目标机器（可多选；也可在机器详情页直接点击「配置报警」）</span>
            <SearchableSelect
              v-model="selectedTargets"
              multiple
              :options="machineOptions"
              aria-label="目标机器"
              placeholder="搜索并选择一台或多台机器实例…"
              search-placeholder="搜索名称、拼音、首字母、维度或坐标…"
              empty-text="未找到匹配的机器实例"
            />
          </div>

          <div v-else class="form-field">
            <div class="form-field-head">
              <span class="form-field-label">目标机器型号（支持同时添加 LV / MV / HV 等多种型号）</span>
              <span v-if="selectedTargets.length" class="subtle mono" style="font-size: 11.5px">
                已选 {{ selectedTargets.length }} 种 · 当前 {{ selectedModelTotalMachines }} 台
              </span>
            </div>
            <SearchableSelect
              v-model="selectedTargets"
              multiple
              :options="modelOptions"
              aria-label="目标机器型号"
              placeholder="搜索并选择一种或多种机器型号…"
              search-placeholder="搜索型号名称、拼音、首字母（如 ddb）或 meta…"
              empty-text="未找到匹配的机器型号"
            />
          </div>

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
