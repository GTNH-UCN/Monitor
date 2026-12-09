<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import {
  ApiError, message, request, type Group, type History, type IconPack,
  type Machine, type TeleportDestination, type User,
} from './api'
import {
  coordinates, dimensionName, duration, faultKindName, isAccountBound, lower,
  machineHasFault, machineName, machineState, missingBindingsText, progressPercent,
  quantity, resourceIcon, shortTime, stateName, teleportCommand,
} from './display'
import AssetIcon from './components/AssetIcon.vue'
import TimeRangeBar, { type TimeRange } from './components/TimeRangeBar.vue'
import UiIcon from './components/UiIcon.vue'
import ResourceRows from './ResourceRows.vue'

const TrendChart = defineAsyncComponent(() => import('./TrendChart.vue'))

const props = defineProps<{
  machine: Machine
  history: History | null
  historyError: string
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
}>()

const emit = defineEmits<{
  save: [label: { alias: string; groupId: string | null; notes: string }]
  login: []
  expired: []
  account: []
  applyRange: [next: number | TimeRange | null]
  'update:editingRange': [value: boolean]
  'update:customFrom': [value: string]
  'update:customTo': [value: string]
  toggleHide: [machine: Machine]
  createAlert: [machine: Machine]
}>()

const editingLabels = ref(false)
const draft = ref({ alias: '', groupId: '', notes: '' })
const positionStatus = ref('')
const positionError = ref('')
const copyFallback = ref('')
const teleporting = ref(false)
let active = true
const chartKind = ref<'running' | 'energy'>('running')

watch(() => props.machine.machineId, () => {
  editingLabels.value = false
  clearPositionFeedback()
})
onBeforeUnmount(() => { active = false })

const state = computed(() => machineState(props.machine))
const localizedName = computed(() => props.machine.display?.name || props.machine.name)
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
const progress = computed(() => progressPercent(props.machine))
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
  const result: [number, number | null][] = []
  for (const point of props.history?.buckets ?? []) {
    const time = point.observedAt ?? point.startedAt ?? point.at
    if (time == null) continue
    if (chartKind.value === 'running') {
      result.push([time, point.observedMs ? Math.round((point.runningMs ?? 0) / point.observedMs * 1000) / 10 : null])
    } else {
      const value = point.energyPerTick
      const energy = value == null ? null : Number(value)
      result.push([time, energy !== null && Number.isFinite(energy) ? energy : null])
    }
  }
  for (const row of props.history?.gaps ?? []) {
    if ((row.fromAt ?? row.from) != null) result.push([row.fromAt ?? row.from!, null])
    if ((row.toAt ?? row.to) != null) result.push([row.toAt ?? row.to!, null])
  }
  return result.sort((a, b) => a[0] - b[0])
})

function beginEditing() {
  if (!props.user) { emit('login'); return }
  if (!isAccountBound(props.user)) {
    positionError.value = `请先在设置中绑定 ${missingBindingsText(props.user)}。`
    emit('account')
    return
  }
  draft.value = {
    alias: props.machine.alias ?? '',
    groupId: String(props.machine.groupId ?? ''),
    notes: props.machine.notes ?? props.machine.remark ?? '',
  }
  editingLabels.value = true
}

function submit() {
  emit('save', { ...draft.value, groupId: draft.value.groupId || null })
  editingLabels.value = false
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
    if (ex instanceof ApiError && ex.status === 401) emit('expired')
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
          <h2>{{ machineName(machine) }}</h2>
          <span class="state-pill" :data-state="state">{{ stateName(state) }}</span>
          <span v-if="machineHasFault(machine) && state !== 'faulted' && machine.faultKind" class="tag-chip fault">
            {{ faultKindName(machine.faultKind) }}
          </span>
        </div>
        <div class="detail-subtitle">
          <span v-if="machine.alias && machine.alias !== localizedName">{{ localizedName }}</span>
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
        <button type="button" class="small subtle-btn" @click="copy(teleportCommand(machine), '传送指令')">
          <UiIcon name="terminal" :size="13" />
          复制传送指令
        </button>
        <button type="button" class="small primary" :disabled="teleporting" @click="teleport">
          <UiIcon name="teleport" :size="13" />
          {{ teleporting ? '正在传送…' : '传送过去' }}
        </button>
        <button
          v-if="user && lower(machine.availability) !== 'removed'"
          type="button"
          class="small quiet"
          @click="$emit('toggleHide', machine)"
        >
          <UiIcon :name="personalHiddenId != null ? 'eye' : 'eye-off'" :size="13" />
          {{ personalHiddenId != null ? '取消个人隐藏' : '隐藏此机器' }}
        </button>
        <button
          v-if="user && lower(machine.availability) !== 'removed'"
          type="button"
          class="small quiet"
          @click="$emit('createAlert', machine)"
        >
          <UiIcon name="bell" :size="13" />
          配置报警
        </button>
      </div>
      <p v-if="removedRemaining" class="inline-warning" style="font-size: 12px">
        该机器已移除并自动隐藏，预计 {{ removedRemaining }} 后永久清理。
      </p>
      <p v-else-if="hiddenReason" class="muted" style="font-size: 12px">
        当前处于「{{ hiddenReason }}」状态，默认列表中不展示。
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
          {{ quantity(machine.energyPerTick) }}
          <small v-if="machine.energyPerTick != null">{{ energyKind === 'eu' ? 'EU' : energyKind === 'steam' ? 'mB' : '' }}</small>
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
        <h3>运行历史</h3>
        <div v-if="points.length" class="segmented">
          <button type="button" :aria-pressed="chartKind === 'running'" @click="chartKind = 'running'">运行率</button>
          <button type="button" :aria-pressed="chartKind === 'energy'" @click="chartKind = 'energy'">耗能</button>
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
      <TrendChart
        v-else-if="points.some(point => point[1] != null)"
        :key="machine.machineId"
        :points="points"
        :label="chartKind === 'running' ? '运行率' : '耗能'"
      />
      <p v-else class="muted" style="font-size: 12.5px">此时间范围内暂无可绘制的观测。</p>

      <div v-if="history?.coverage?.actualFrom != null" class="history-meta">
        <span>已覆盖 {{ shortTime(history.coverage.actualFrom) }} 至 {{ shortTime(history.coverage.actualTo) }}</span>
      </div>
      <p v-if="history?.gaps?.length" class="inline-warning" style="font-size: 12px">
        这一时段有{{ history.coverage?.gapsTruncated ? '至少' : '' }} {{ history.gaps.length }} 段观测缺口。
      </p>
      <p v-if="history?.coverage?.bucketsTruncated" class="inline-warning" style="font-size: 12px">
        历史数据按当前显示上限截取，请缩短时间范围。
      </p>
      <p v-if="(history?.events?.length ?? 0) > 12 || history?.nextCursor" class="muted" style="font-size: 11.5px">
        显示最近 12 条状态记录。缩短时间范围可查看其他时段。
      </p>

      <ul v-if="history?.events?.length" class="history-list">
        <li v-for="(event, i) in history.events.slice(0, 12)" :key="i">
          <time>{{ shortTime(event.observedAt ?? event.at) }}</time>
          <span
            class="state-pill"
            :data-state="lower(event.availability) === 'unloaded' ? 'unloaded' : lower(event.availability) === 'removed' ? 'removed' : lower(event.activity)"
          >
            {{ lower(event.availability) === 'unloaded' ? '区块未加载' : lower(event.availability) === 'removed' ? '已移除' : stateName(event.activity) }}
          </span>
        </li>
      </ul>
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
        <label>别名<input v-model.trim="draft.alias" maxlength="64" placeholder="例如：主线 1 号发电机"></label>
        <label>分组
          <select v-model="draft.groupId">
            <option value="">未分组</option>
            <option v-for="g in groups" :key="g.id" :value="String(g.id)">{{ g.name }}</option>
          </select>
        </label>
        <label>备注<textarea v-model.trim="draft.notes" maxlength="512" rows="3" placeholder="记录供电线路、配方用途或维护说明…" /></label>
        <div class="action-row">
          <button class="primary small" type="submit">保存</button>
          <button type="button" class="small quiet" @click="editingLabels = false">取消</button>
        </div>
      </form>
      <p v-else-if="machine.notes || machine.remark" class="notes-box">{{ machine.notes ?? machine.remark }}</p>
      <p v-else class="muted" style="font-size: 12px">尚未添加备注。</p>
    </section>
  </article>
</template>
