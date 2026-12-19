<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import {
  isUnauthorized, message, request, type ChartPoint, type Fault, type Group, type History,
  type AlertRule, type IconPack, type Machine, type QuickAlertRequest, type TeleportDestination, type User,
} from './api'
import {
  coordinates, currentConsumption, dimensionName, duration, faultEndLabel, faultId, faultKindName, faultName, isAccountBound,
  lower, machineHasFault, machineNameParts, machineState, missingBindingsText, progressPercent,
  quantity, resourceIcon, shortTime, stateName, teleportCommand,
} from './display'
import AssetIcon from './components/AssetIcon.vue'
import MachineHistoryModal from './components/MachineHistoryModal.vue'
import QuickAlertButton from './components/QuickAlertButton.vue'
import SearchableSelect, { type SelectOption } from './components/SearchableSelect.vue'
import SplitActionButton from './components/SplitActionButton.vue'
import TimeRangeBar, { type TimeRange } from './components/TimeRangeBar.vue'
import UiIcon from './components/UiIcon.vue'
import ResourceRows from './ResourceRows.vue'

const TrendChart = defineAsyncComponent(() => import('./TrendChart.vue'))

type InlineTimelineItem =
  | { kind: 'fault'; time: number; key: string; fault: Fault }
  | { kind: 'state'; time: number; key: string; state: string; stateLabel: string; tags: string[] }

type MachineLabels = {
  alias: string
  groupId: string | null
  notes: string
  expectedLabels: { alias: string | null; groupId: string | null; notes: string | null }
}

const props = defineProps<{
  machine: Machine
  history: History | null
  historyError: string
  historyLoading?: boolean
  machineFaults?: Fault[]
  machineFaultsCursor?: string
  machineFaultsError: string
  user: User | null
  groups: Group[]
  iconPack: IconPack
  appliedRange: number | TimeRange
  editingRange: boolean
  customFrom: string
  customTo: string
  draftRange: TimeRange | null
  personalHiddenId?: number | null
  hiddenReason?: string
  now: number
  saveLabels: (labels: MachineLabels, onConflict: () => void) => Promise<boolean>
  createQuickAlert: (data: QuickAlertRequest) => Promise<AlertRule | null>
}>()

const emit = defineEmits<{
  login: []
  expired: []
  account: []
  applyRange: [next: number | TimeRange | null]
  'update:editingRange': [value: boolean]
  'update:customFrom': [value: string]
  'update:customTo': [value: string]
  toggleHide: [machine: Machine]
  createAlert: [machine: Machine]
  openFault: [fault: Fault]
}>()

const editingLabels = ref(false)
const savingLabels = ref(false)
const draft = ref({ alias: '', groupId: '', notes: '' })
const original = ref({ ...draft.value })
const conflict = ref(false)
const labels = computed(() => ({
  alias: props.machine.alias ?? '',
  groupId: String(props.machine.groupId ?? ''),
  notes: props.machine.notes ?? props.machine.remark ?? '',
}))
const labelKeys = ['alias', 'groupId', 'notes'] as const
const labelsChanged = computed(() => labelKeys.some(key => original.value[key] !== labels.value[key]))
const positionStatus = ref('')
const positionError = ref('')
const quickAlertFeedback = ref({ text: '', error: false })
const copyFallback = ref('')
const teleporting = ref(false)
let active = true
const chartKind = ref<'running' | 'energy'>('running')
const showFaultRecords = ref(true)
const showStateRecords = ref(true)
const historyModalOpen = ref(false)

watch(() => props.machine.machineId, () => {
  editingLabels.value = false
  historyModalOpen.value = false
  quickAlertFeedback.value = { text: '', error: false }
  clearPositionFeedback()
})
onBeforeUnmount(() => { active = false })

const state = computed(() => machineState(props.machine))
const nameParts = computed(() => machineNameParts(props.machine))
const icon = computed(() => resourceIcon(props.machine, props.iconPack))
const removedRemaining = computed(() => {
  if (lower(props.machine.availability) !== 'removed') return ''
  const removedAt = props.machine.removedAt ?? props.machine.observedAt
  const remaining = removedAt + 86_400_000 - props.now
  return remaining > 0 ? duration(remaining) : '即将清理'
})
const groupLabel = computed(() => {
  if (!props.machine.groupId) return ''
  return props.groups.find(g => String(g.id) === String(props.machine.groupId))?.name ?? ''
})
const groupOptions = computed<SelectOption[]>(() => [
  { value: '', label: '未分组' },
  ...props.groups.map(g => ({ value: String(g.id), label: g.name })),
])
const hiddenByRule = computed(() => Boolean(props.hiddenReason) && props.personalHiddenId == null)
const hideLabel = computed(() => props.personalHiddenId != null ? '取消个人隐藏' : '隐藏此机器')
const progress = computed(() => progressPercent(props.machine))
const consumption = computed(() => currentConsumption(props.machine))
const energyKind = computed(() => lower(props.machine.energyKind))

const inputs = computed(() => {
  const recipe = props.machine.recipe
  return recipe?.inputs ?? [...(recipe?.itemInputs ?? []), ...(recipe?.fluidInputs ?? [])]
})
const outputs = computed(() => {
  const recipe = props.machine.recipe
  return recipe?.outputs ?? [...(recipe?.itemOutputs ?? []), ...(recipe?.fluidOutputs ?? [])]
})
const recipeSides = computed(() => [
  { label: '模板输入', items: inputs.value },
  { label: '模板产物', items: outputs.value },
])
const pendingOutputs = computed(() => props.machine.pendingOutputs ?? [])

const points = computed<[number, number | null][]>(() => {
  // 附带优先级权重，避免缺口边界与桶时间戳重合时排序不稳定
  const tagged: [number, number | null, number][] = []
  for (const point of props.history?.buckets ?? []) {
    const time = point.observedAt ?? point.startedAt ?? point.at
    if (time == null) continue
    if (chartKind.value === 'running') {
      tagged.push([time, point.observedMs ? Math.round((point.runningMs ?? 0) / point.observedMs * 1000) / 10 : null, 1])
    } else {
      const value = point.energyPerTick
      const energy = value == null ? null : Number(value)
      tagged.push([time, energy !== null && Number.isFinite(energy) ? energy : null, 1])
    }
  }
  for (const row of props.history?.gaps ?? []) {
    if ((row.fromAt ?? row.from) != null) tagged.push([row.fromAt ?? row.from!, null, 0])
    if ((row.toAt ?? row.to) != null) tagged.push([row.toAt ?? row.to!, null, 2])
  }
  return tagged.sort((a, b) => a[0] - b[0] || a[2] - b[2]).map(([t, v]) => [t, v])
})

function formatStateEvent(event: ChartPoint) {
  const avail = lower(event.availability)
  let st = 'unknown'
  let stLabel = '未知'
  if (avail === 'unloaded') {
    st = 'unloaded'
    stLabel = '区块未加载'
  } else if (avail === 'removed') {
    st = 'removed'
    stLabel = '已移除'
  } else if (avail === 'unknown') {
    st = 'unknown'
    stLabel = '未知'
  } else {
    st = lower(event.activity) || 'unknown'
    stLabel = stateName(event.activity)
  }
  const tags: string[] = []
  if (event.enabled === false) tags.push('禁止工作')
  if (event.formed === false) tags.push('未成形')
  if (event.recipeId) tags.push('含配方')
  return { state: st, stateLabel: stLabel, tags }
}

const faultsList = computed(() => props.machineFaults ?? [])
const eventsList = computed(() => props.history?.events ?? [])

const mergedTimeline = computed<InlineTimelineItem[]>(() => {
  const rows: InlineTimelineItem[] = []
  if (showFaultRecords.value) {
    for (const fault of faultsList.value) {
      rows.push({ kind: 'fault', time: fault.startedAt, key: `f-${faultId(fault)}-${fault.startedAt}`, fault })
    }
  }
  if (showStateRecords.value) {
    for (let i = 0; i < eventsList.value.length; i++) {
      const event = eventsList.value[i]
      const time = event.observedAt ?? event.at ?? 0
      const info = formatStateEvent(event)
      rows.push({ kind: 'state', time, key: `s-${event.id ?? i}-${time}`, ...info })
    }
  }
  return rows.sort((a, b) => b.time - a.time || (a.kind === b.kind ? 0 : a.kind === 'fault' ? -1 : 1))
})

const inlineTimeline = computed(() => mergedTimeline.value.slice(0, 16))
const hasMoreTimeline = computed(() =>
  mergedTimeline.value.length > 16
  || Boolean(props.history?.nextCursor)
  || Boolean(props.machineFaultsCursor),
)

function toggleOnlyFaults() {
  if (showFaultRecords.value && !showStateRecords.value) {
    showStateRecords.value = true
  } else {
    showFaultRecords.value = true
    showStateRecords.value = false
  }
}

function beginEditing() {
  if (!props.user) { emit('login'); return }
  if (!isAccountBound(props.user)) {
    positionError.value = `请先在设置中绑定 ${missingBindingsText(props.user)}。`
    emit('account')
    return
  }
  conflict.value = false
  original.value = labels.value
  draft.value = { ...labels.value }
  editingLabels.value = true
}

function reviewLabels() {
  // 只合并未编辑字段。用户改过的字段仍显示在表单中，核对后再手动保存。
  for (const key of labelKeys) {
    if (draft.value[key] === original.value[key]) draft.value[key] = labels.value[key]
  }
  original.value = labels.value
  conflict.value = false
}

async function submit() {
  if (savingLabels.value || labelsChanged.value) return
  savingLabels.value = true
  try {
    const { alias, groupId, notes } = original.value
    const saved = await props.saveLabels({
      ...draft.value, groupId: draft.value.groupId || null,
      expectedLabels: { alias: alias || null, groupId: groupId || null, notes: notes || null },
    }, () => { conflict.value = true })
    if (active && saved) editingLabels.value = false
  } finally {
    savingLabels.value = false
  }
}

function clearPositionFeedback() {
  positionStatus.value = ''
  positionError.value = ''
  copyFallback.value = ''
}

async function copy(text: string, description: string) {
  clearPositionFeedback()
  try {
    await navigator.clipboard.writeText(text)
    positionStatus.value = `已复制${description}`
  } catch {
    copyFallback.value = text
    positionError.value = '无法访问剪贴板，可以手动复制下方内容。'
  }
}

async function teleport() {
  if (teleporting.value) return
  const user = props.user
  if (!user) { emit('login'); return }
  if (!isAccountBound(user)) { emit('account'); return }
  clearPositionFeedback()
  const machine = props.machine.machineId
  teleporting.value = true
  try {
    const reached = await request<TeleportDestination>(`/machines/${machine}/teleport`, 'POST', user.csrfToken)
    if (active && props.user?.csrfToken === user.csrfToken && props.machine.machineId === machine) {
      const format = (value: number) => value.toLocaleString('zh-CN', { maximumFractionDigits: 3, useGrouping: false })
      const location = [reached.x, reached.y, reached.z].map(format).join(', ')
      positionStatus.value = `已传送至${dimensionName(reached.dimension)} · ${location}`
    }
  } catch (ex) {
    if (!active || props.user?.csrfToken !== user.csrfToken || props.machine.machineId !== machine) return
    if (isUnauthorized(ex)) emit('expired')
    else positionError.value = message(ex)
  } finally {
    teleporting.value = false
  }
}
</script>

<template>
  <article class="detail-content">
    <div class="detail-hero">
      <AssetIcon :src="icon" size="xl" fallback="machine" eager />
      <div class="detail-hero-info">
        <div class="detail-hero-top">
          <h2>
            <template v-if="nameParts.original">{{ nameParts.primary }}<span class="detail-original-name"> ({{ nameParts.original }})</span></template>
            <template v-else>{{ nameParts.primary }}</template>
          </h2>
          <span class="state-pill" :data-state="state">{{ stateName(state) }}</span>
          <span v-if="machineHasFault(machine) && machine.faultKind" class="tag-chip fault">
            {{ faultKindName(machine.faultKind) }}
          </span>
        </div>
        <div class="detail-subtitle">
          <span v-if="machine.metaId != null" class="tag-chip mono">GT #{{ machine.metaId }}</span>
          <span v-if="groupLabel" class="tag-chip accent">{{ groupLabel }}</span>
          <span v-if="energyKind === 'eu'" class="tag-chip eu">
            <UiIcon name="bolt" :size="11" />
            电力
          </span>
          <span v-else-if="energyKind === 'steam'" class="tag-chip steam">
            <UiIcon name="flame" :size="11" />
            蒸汽
          </span>
        </div>
      </div>
    </div>

    <div class="location-card">
      <div class="position-line">
        <span class="tag-chip">{{ dimensionName(machine.dimension) }}</span>
        <code>{{ coordinates(machine) }}</code>
        <time v-if="machine.observedAt">观测于 {{ shortTime(machine.observedAt) }}</time>
      </div>
      <div class="action-row">
        <button type="button" class="small subtle-btn" @click="copy(coordinates(machine), '坐标')">
          <UiIcon name="copy" :size="13" />
          复制坐标
        </button>
        <SplitActionButton group-label="传送" menu-label="更多传送操作" panel-label="传送操作" :menu-width="156" :busy="teleporting" accent @action="teleport">
          <template #primary>
            <UiIcon name="teleport" :size="13" />
            {{ teleporting ? '正在传送…' : '传送' }}
          </template>
          <template #default="{ close }">
            <button type="button" class="small quiet split-action-option" @click="close(true); copy(teleportCommand(machine), '传送指令')">
              <UiIcon name="terminal" :size="13" />
              复制传送指令
            </button>
          </template>
        </SplitActionButton>
        <QuickAlertButton
          v-if="user && lower(machine.availability) !== 'removed'"
          :machine-id="machine.machineId"
          :create-rule="createQuickAlert"
          @customize="$emit('createAlert', machine)"
          @feedback="(text, error = false) => quickAlertFeedback = { text, error }"
        />
        <button
          v-if="user && lower(machine.availability) !== 'removed' && !hiddenByRule"
          type="button"
          class="small subtle-btn machine-hide-button"
          :aria-label="hideLabel"
          :data-icon-tooltip="hideLabel"
          @click="$emit('toggleHide', machine)"
        >
          <UiIcon :name="personalHiddenId != null ? 'eye' : 'eye-off'" :size="13" />
        </button>
      </div>
      <p
        v-if="quickAlertFeedback.text"
        class="quick-alert-feedback"
        :class="quickAlertFeedback.error ? 'inline-warning' : 'good-text'"
        :role="quickAlertFeedback.error ? 'alert' : 'status'"
      >{{ quickAlertFeedback.text }}</p>
      <p v-if="removedRemaining" class="inline-warning" style="font-size: 12px">
        该机器已移除并自动隐藏，预计 {{ removedRemaining }} 后永久清理。
      </p>
      <p v-else-if="hiddenReason" class="muted" style="font-size: 12px">
        当前处于「{{ hiddenReason }}」状态，默认列表中不展示<template v-if="hiddenByRule">（由型号或全局隐藏规则控制，可在「设置」中调整）</template>。
      </p>
      <p v-if="positionStatus" class="good-text" style="font-size: 12px" role="status">{{ positionStatus }}</p>
      <p v-if="positionError" class="inline-warning" style="font-size: 12px" role="alert">{{ positionError }}</p>
      <input
        v-if="copyFallback"
        :value="copyFallback"
        class="copy-fallback"
        aria-label="手动复制的内容"
        readonly
        @focus="($event.target as HTMLInputElement).select()"
      >
    </div>

    <dl class="machine-metrics">
      <div class="metric-card">
        <dt>{{ lower(machine.availability) === 'unloaded' ? '上次进度' : '本轮进度' }}</dt>
        <dd>{{ progress != null ? progress + '%' : '—' }}</dd>
        <span v-if="progress != null" class="progress-track" :data-state="state">
          <span class="progress-fill" :style="{ width: progress + '%' }" />
        </span>
      </div>
      <div class="metric-card">
        <dt>耗能 / tick</dt>
        <dd :class="energyKind === 'eu' ? 'accent-text' : ''">
          {{ quantity(consumption) }}
          <small v-if="consumption != null">{{ energyKind === 'eu' ? 'EU' : energyKind === 'steam' ? 'mB' : '' }}</small>
        </dd>
      </div>
      <div class="metric-card">
        <dt>允许工作</dt>
        <dd :class="machine.enabled === true ? 'good-text' : machine.enabled === false ? 'fault-text' : ''">
          {{ machine.enabled == null ? '—' : machine.enabled ? '是' : '否' }}
        </dd>
      </div>
      <div v-if="machine.formed != null" class="metric-card">
        <dt>结构</dt>
        <dd :class="machine.formed ? 'good-text' : 'fault-text'">
          {{ machine.formed ? '完整' : '未成形' }}
        </dd>
      </div>
    </dl>

    <section class="detail-section">
      <div class="section-line">
        <h3>当前配方</h3>
        <span v-if="machine.recipe?.parallel" class="tag-chip accent mono">×{{ machine.recipe.parallel }} 并行</span>
      </div>
      <div v-if="machine.recipe" class="recipe-flow">
        <div v-for="side in recipeSides" :key="side.label" class="recipe-side">
          <h4>{{ side.label }}</h4>
          <p v-if="!side.items.length" class="muted" style="font-size: 12px">无已记录资源</p>
          <ResourceRows :items="side.items" :icon-pack="iconPack" show-chance />
        </div>
      </div>
      <p v-else class="muted" style="font-size: 12.5px">
        {{ state === 'running' ? '当前周期的完整配方尚未捕获。' : '暂无可显示的运行配方。' }}
      </p>
    </section>

    <section v-if="pendingOutputs.length" class="detail-section" aria-labelledby="pending-outputs">
      <h3 id="pending-outputs">{{ lower(machine.availability) === 'loaded' ? '本轮待输出' : '上次观测的待输出' }}</h3>
      <div class="recipe-side">
        <ResourceRows :items="pendingOutputs" :icon-pack="iconPack" />
      </div>
    </section>

    <section class="detail-section">
      <div class="section-line">
        <div class="section-title-group">
          <h3>运行历史</h3>
          <span v-if="historyLoading" class="tag-chip" role="status">
            <UiIcon name="refresh" :size="11" spin />
            更新中
          </span>
        </div>
        <div class="action-row" style="gap: 6px">
          <div v-if="points.length" class="segmented">
            <button type="button" :aria-pressed="chartKind === 'running'" @click="chartKind = 'running'">运行率</button>
            <button type="button" :aria-pressed="chartKind === 'energy'" @click="chartKind = 'energy'">耗能</button>
          </div>
          <button type="button" class="small subtle-btn" @click="historyModalOpen = true">
            <UiIcon name="expand" :size="13" />
            查看完整记录
          </button>
        </div>
      </div>

      <TimeRangeBar
        compact
        :applied-range="appliedRange"
        :editing-range="editingRange"
        :custom-from="customFrom"
        :custom-to="customTo"
        :draft-range="draftRange"
        @apply="$emit('applyRange', $event)"
        @update:editing-range="$emit('update:editingRange', $event)"
        @update:custom-from="$emit('update:customFrom', $event)"
        @update:custom-to="$emit('update:customTo', $event)"
      />

      <p v-if="historyError" class="inline-warning" style="font-size: 12.5px">{{ historyError }}</p>
      <div v-else-if="points.some(point => point[1] != null)" class="chart-stage" :class="{ loading: historyLoading }">
        <TrendChart
          :key="machine.machineId"
          :points="points"
          :label="chartKind === 'running' ? '运行率' : '耗能'"
        />
      </div>
      <p v-else-if="historyLoading" class="muted" style="font-size: 12.5px">正在加载历史观测…</p>
      <p v-else class="muted" style="font-size: 12.5px">此时间范围内暂无可绘制的观测。</p>

      <div v-if="history?.coverage?.actualFrom != null" class="history-meta">
        <span>历史库覆盖范围：{{ shortTime(history.coverage.actualFrom) }} 至 {{ shortTime(history.coverage.actualTo) }}</span>
      </div>
      <p v-if="history?.gaps?.length" class="inline-warning" style="font-size: 12px">
        这一时段有{{ history.coverage?.gapsTruncated ? '至少' : '' }} {{ history.gaps.length }} 段观测缺口。
      </p>
      <p v-if="history?.coverage?.bucketsTruncated" class="inline-warning" style="font-size: 12px">
        历史数据按当前显示上限截取，可缩短时间范围或打开完整记录窗口查看明细。
      </p>

      <div class="history-record-bar">
        <div class="history-check-group">
          <label class="history-check-pill" :class="{ active: showFaultRecords, fault: showFaultRecords && faultsList.length > 0 }">
            <input v-model="showFaultRecords" type="checkbox">
            <span>故障记录</span>
            <strong class="mono">{{ faultsList.length }}{{ machineFaultsCursor ? '+' : '' }}</strong>
          </label>
          <label class="history-check-pill" :class="{ active: showStateRecords }">
            <input v-model="showStateRecords" type="checkbox">
            <span>状态变更</span>
            <strong class="mono">{{ eventsList.length }}{{ history?.nextCursor ? '+' : '' }}</strong>
          </label>
          <button
            type="button"
            class="small quiet"
            :aria-pressed="showFaultRecords && !showStateRecords"
            @click="toggleOnlyFaults"
          >
            {{ showFaultRecords && !showStateRecords ? '显示全部' : '仅看故障' }}
          </button>
        </div>
      </div>

      <p v-if="showFaultRecords && machineFaultsError" class="inline-warning" role="alert">
        读取故障记录失败：{{ machineFaultsError }}
      </p>
      <p v-if="!showFaultRecords && !showStateRecords" class="muted" style="font-size: 12px">
        请勾选「故障记录」或「状态变更」查看该时段的运行明细。
      </p>
      <ul v-else-if="inlineTimeline.length" class="timeline-list">
        <li
          v-for="item in inlineTimeline"
          :key="item.key"
          class="timeline-row"
          :class="item.kind === 'fault' ? (item.fault.endedAt ? 'is-fault-resolved' : 'is-fault-open') : 'is-state'"
        >
          <span
            class="timeline-dot"
            :data-state="item.kind === 'fault' ? (item.fault.endedAt ? 'resolved' : 'faulted') : item.state"
            aria-hidden="true"
          />
          <template v-if="item.kind === 'fault'">
            <div class="timeline-content">
              <div class="timeline-main">
                <time>{{ shortTime(item.fault.startedAt) }}</time>
                <span class="tag-chip fault">{{ faultName(item.fault) }}</span>
                <span class="tag-chip" :class="item.fault.endedAt ? 'good' : 'fault'">
                  {{ faultEndLabel(item.fault) || '进行中' }}
                </span>
                <span class="timeline-duration mono">{{ duration(Math.max(0, (item.fault.endedAt ?? now) - item.fault.startedAt)) }}</span>
              </div>
              <div v-if="item.fault.gtReason" class="timeline-sub">
                <code>{{ item.fault.gtReason }}</code>
              </div>
            </div>
            <button type="button" class="small quiet timeline-jump" @click="$emit('openFault', item.fault)">
              详情
              <UiIcon name="chevron-right" :size="12" />
            </button>
          </template>
          <template v-else>
            <div class="timeline-content">
              <div class="timeline-main">
                <time>{{ shortTime(item.time) }}</time>
                <span class="state-pill" :data-state="item.state">{{ item.stateLabel }}</span>
                <span v-for="tag in item.tags" :key="tag" class="tag-chip">{{ tag }}</span>
              </div>
            </div>
          </template>
        </li>
      </ul>
      <p v-else-if="!historyLoading && !(showFaultRecords && machineFaultsError) && !(showStateRecords && historyError)" class="muted" style="font-size: 12px">
        当前所选时间范围内暂无{{ showFaultRecords && !showStateRecords ? '故障' : '运行' }}记录，可切换更长时间范围或打开「查看完整记录」。
      </p>

      <button
        v-if="hasMoreTimeline"
        type="button"
        class="subtle-btn small history-expand-btn"
        @click="historyModalOpen = true"
      >
        <UiIcon name="expand" :size="13" />
        当前展示最近 {{ inlineTimeline.length }} 条 · 打开完整记录窗口查看更多或更早时段
      </button>
    </section>

    <section class="detail-section">
      <div class="section-line">
        <h3>标签与备注</h3>
        <button v-if="!editingLabels" type="button" class="small quiet" @click="beginEditing">
          <UiIcon name="edit" :size="13" />
          编辑
        </button>
      </div>
      <form v-if="editingLabels" class="form-stack" @submit.prevent="submit">
        <label>别名<input v-model.trim="draft.alias" maxlength="64" :disabled="savingLabels" placeholder="例如：主线 1 号发电机"></label>
        <div class="form-field">
          <span class="form-field-label">分组</span>
          <SearchableSelect
            v-model="draft.groupId"
            :options="groupOptions"
            aria-label="机器所属分组"
            placeholder="未分组"
            search-placeholder="搜索分组名称…"
            empty-text="暂无匹配分组"
            :disabled="savingLabels"
          />
        </div>
        <label>备注<textarea v-model.trim="draft.notes" maxlength="280" rows="3" :disabled="savingLabels" placeholder="记录供电线路、配方用途或维护说明…" /></label>
        <div v-if="labelsChanged && !savingLabels" class="warning" role="alert">
          <strong>标签已变更，请核对最新内容</strong>
          <p>别名　{{ labels.alias || '无' }}　分组　{{ groupLabel || labels.groupId || '未分组' }}</p>
          <p class="notes-box">备注　{{ labels.notes || '无' }}</p>
          <button type="button" class="small" @click="reviewLabels">已核对，更新未编辑的字段</button>
        </div>
        <p v-else-if="conflict && !savingLabels" class="warning" role="alert">保存时标签已变更，请刷新页面数据后再核对。</p>
        <div class="action-row">
          <button class="primary small" type="submit" :disabled="savingLabels || labelsChanged">{{ savingLabels ? '保存中…' : '保存' }}</button>
          <button type="button" class="small quiet" :disabled="savingLabels" @click="editingLabels = false">取消</button>
        </div>
      </form>
      <p v-else-if="machine.notes || machine.remark" class="notes-box">{{ machine.notes ?? machine.remark }}</p>
      <p v-else class="muted" style="font-size: 12px">尚未添加备注。</p>
    </section>

    <MachineHistoryModal
      v-if="historyModalOpen"
      :machine="machine"
      :initial-range="appliedRange"
      :initial-show-faults="showFaultRecords"
      :initial-show-states="showStateRecords"
      :now="now"
      @close="historyModalOpen = false"
      @open-fault="fault => $emit('openFault', fault)"
      @expired="$emit('expired')"
    />
  </article>
</template>
