<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isUnauthorized, message, request, type ChartPoint, type Fault, type History, type Machine, type Page } from '../api'
import {
  coordinates, dimensionName, duration, faultEndLabel, faultId, faultKindOptions, faultName, lower,
  machineName, matchesSearchText, shortTime, stateName,
} from '../display'
import SearchableSelect, { type SelectOption } from './SearchableSelect.vue'
import TimeRangeBar, { type TimeRange } from './TimeRangeBar.vue'
import UiIcon from './UiIcon.vue'

type TimelineItem =
  | { kind: 'fault'; time: number; key: string; fault: Fault }
  | { kind: 'state'; time: number; key: string; event: ChartPoint; state: string; stateLabel: string; tags: string[] }

const props = defineProps<{
  machine: Machine
  initialRange: number | TimeRange
  initialShowFaults?: boolean
  initialShowStates?: boolean
  now: number
}>()

const emit = defineEmits<{
  close: []
  openFault: [fault: Fault]
  expired: []
}>()

const dialog = ref<HTMLDialogElement | null>(null)
const appliedRange = ref<number | TimeRange>(props.initialRange)
const editingRange = ref(false)
const customFrom = ref('')
const customTo = ref('')

const showFaults = ref(props.initialShowFaults ?? true)
const showStates = ref(props.initialShowStates ?? true)
const faultKindFilter = ref('')
const searchQuery = ref('')

const loading = ref(false)
const loadingMore = ref(false)
const loadError = ref('')
const faults = ref<Fault[]>([])
const faultCursor = ref('')
const stateEvents = ref<ChartPoint[]>([])
const stateCursor = ref('')
const gapCount = ref(0)
const activeWindow = ref<{ from: number; to: number }>({ from: 0, to: 0 })

let requestSeq = 0
let mounted = true

const faultKindSelectOptions = computed<SelectOption[]>(() => [
  { value: '', label: '所有故障类型' },
  ...faultKindOptions.map(([value, label]) => ({ value, label, searchText: `${label} ${value}` })),
])

const draftRange = computed<TimeRange | null>(() => {
  if (!customFrom.value || !customTo.value) return null
  const from = Date.parse(customFrom.value)
  const to = Date.parse(customTo.value)
  if (!Number.isFinite(from) || !Number.isFinite(to) || to <= from || to - from > 180 * 86_400_000) return null
  return [from, to]
})

function localInput(time: number) {
  const date = new Date(time)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`
}

function resolveWindow(range: number | TimeRange) {
  if (typeof range === 'number') {
    const to = Date.now()
    return { from: Math.max(0, to - range * 3_600_000), to }
  }
  return { from: range[0], to: range[1] }
}

function eventStateInfo(event: ChartPoint) {
  const avail = lower(event.availability)
  let state = 'unknown'
  let stateLabel = '未知'
  if (avail === 'unloaded') {
    state = 'unloaded'
    stateLabel = '区块未加载'
  } else if (avail === 'removed') {
    state = 'removed'
    stateLabel = '已移除'
  } else if (avail === 'unknown') {
    state = 'unknown'
    stateLabel = '未知'
  } else {
    state = lower(event.activity) || 'unknown'
    stateLabel = stateName(event.activity)
  }
  const tags: string[] = []
  if (event.enabled === false) tags.push('禁止工作')
  if (event.formed === false) tags.push('结构未成形')
  if (event.groupName) tags.push(`分组：${event.groupName}`)
  if (event.recipeId) tags.push('含配方快照')
  return { state, stateLabel, tags }
}

function faultDurationText(fault: Fault) {
  const end = fault.endedAt ?? props.now
  const ms = Math.max(0, end - fault.startedAt)
  return duration(ms)
}

async function fetchInitial() {
  const seq = ++requestSeq
  const win = resolveWindow(appliedRange.value)
  activeWindow.value = win
  loading.value = true
  loadingMore.value = false
  loadError.value = ''
  stateEvents.value = []
  stateCursor.value = ''
  faults.value = []
  faultCursor.value = ''
  gapCount.value = 0
  try {
    const queryBase = `from=${win.from}&to=${win.to}&limit=100`
    const [histRes, faultRes] = await Promise.all([
      request<History>(`/machines/${props.machine.machineId}/history?${queryBase}`),
      request<Page<Fault>>(`/faults?state=all&machineId=${props.machine.machineId}&${queryBase}`),
    ])
    if (!mounted || seq !== requestSeq) return
    stateEvents.value = histRes.events ?? []
    stateCursor.value = histRes.nextCursor ?? ''
    gapCount.value = histRes.gaps?.length ?? 0
    faults.value = faultRes.items ?? []
    faultCursor.value = faultRes.nextCursor ?? ''
  } catch (ex) {
    if (!mounted || seq !== requestSeq) return
    if (isUnauthorized(ex)) emit('expired')
    else loadError.value = message(ex)
  } finally {
    if (mounted && seq === requestSeq) loading.value = false
  }
}

async function loadMore() {
  if (loadingMore.value || loading.value) return
  const needStates = showStates.value && Boolean(stateCursor.value)
  const needFaults = showFaults.value && Boolean(faultCursor.value)
  if (!needStates && !needFaults) return
  const seq = requestSeq
  loadingMore.value = true
  loadError.value = ''
  const win = activeWindow.value
  try {
    const tasks: Promise<void>[] = []
    if (needStates) {
      const url = `/machines/${props.machine.machineId}/history?from=${win.from}&to=${win.to}&limit=100&cursor=${encodeURIComponent(stateCursor.value)}`
      tasks.push(request<History>(url).then(res => {
        if (!mounted || seq !== requestSeq) return
        stateEvents.value = [...stateEvents.value, ...(res.events ?? [])]
        stateCursor.value = res.nextCursor ?? ''
      }))
    }
    if (needFaults) {
      const url = `/faults?state=all&machineId=${props.machine.machineId}&from=${win.from}&to=${win.to}&limit=100&cursor=${encodeURIComponent(faultCursor.value)}`
      tasks.push(request<Page<Fault>>(url).then(res => {
        if (!mounted || seq !== requestSeq) return
        faults.value = [...faults.value, ...(res.items ?? [])]
        faultCursor.value = res.nextCursor ?? ''
      }))
    }
    const results = await Promise.allSettled(tasks)
    if (!mounted || seq !== requestSeq) return
    if (results.some(result => result.status === 'rejected' && isUnauthorized(result.reason))) {
      emit('expired')
    } else {
      const failed = results.find(result => result.status === 'rejected')
      if (failed) loadError.value = message(failed.reason)
    }
  } finally {
    if (mounted && seq === requestSeq) loadingMore.value = false
  }
}

function applyRange(next: number | TimeRange | null) {
  if (!next) return
  appliedRange.value = next
  editingRange.value = false
  if (typeof next !== 'number') {
    customFrom.value = localInput(next[0])
    customTo.value = localInput(next[1])
  }
  void fetchInitial()
}

function onlyFaults() {
  showFaults.value = true
  showStates.value = false
}

function showAllTypes() {
  showFaults.value = true
  showStates.value = true
}

const timeline = computed<TimelineItem[]>(() => {
  const result: TimelineItem[] = []
  const query = searchQuery.value.trim()
  if (showFaults.value) {
    for (const fault of faults.value) {
      const kindCode = fault.faultKind ?? fault.kind ?? ''
      if (faultKindFilter.value && kindCode.toUpperCase() !== faultKindFilter.value.toUpperCase()) continue
      const label = faultName(fault)
      const haystack = `${label} ${kindCode} ${fault.gtReason ?? ''} ${faultEndLabel(fault) || '进行中'}`
      if (query && !matchesSearchText(haystack, query)) continue
      result.push({
        kind: 'fault',
        time: fault.startedAt,
        key: `f-${faultId(fault)}-${fault.startedAt}`,
        fault,
      })
    }
  }
  if (showStates.value) {
    for (let i = 0; i < stateEvents.value.length; i++) {
      const event = stateEvents.value[i]
      const time = event.observedAt ?? event.at ?? 0
      const info = eventStateInfo(event)
      const haystack = `${info.stateLabel} ${info.state} ${info.tags.join(' ')}`
      if (query && !matchesSearchText(haystack, query)) continue
      result.push({
        kind: 'state',
        time,
        key: `s-${event.id ?? i}-${time}`,
        event,
        state: info.state,
        stateLabel: info.stateLabel,
        tags: info.tags,
      })
    }
  }
  return result.sort((a, b) => b.time - a.time || (a.kind === b.kind ? 0 : a.kind === 'fault' ? -1 : 1))
})

const openFaultCount = computed(() => faults.value.filter(f => !f.endedAt).length)
const canLoadMore = computed(() =>
  (showStates.value && Boolean(stateCursor.value)) || (showFaults.value && Boolean(faultCursor.value)),
)

function openFaultDetail(fault: Fault) {
  emit('openFault', fault)
  dialog.value?.close()
}

function onBackdropClick(event: MouseEvent) {
  if (event.target === dialog.value) dialog.value?.close()
}

watch(editingRange, editing => {
  if (editing && !customFrom.value) {
    const win = activeWindow.value.to > activeWindow.value.from ? activeWindow.value : resolveWindow(appliedRange.value)
    customFrom.value = localInput(win.from)
    customTo.value = localInput(win.to)
  }
})

onMounted(() => {
  dialog.value?.showModal()
  void fetchInitial()
})

onBeforeUnmount(() => {
  mounted = false
  requestSeq++
})
</script>

<template>
  <dialog
    ref="dialog"
    class="history-modal"
    aria-labelledby="history-modal-title"
    @click="onBackdropClick"
    @close="$emit('close')"
  >
    <div class="history-modal-shell">
      <header class="history-modal-header">
        <div class="history-modal-title-group">
          <div class="history-modal-heading">
            <UiIcon name="clock" :size="17" />
            <h2 id="history-modal-title">{{ machineName(machine) }} · 完整运行与故障记录</h2>
          </div>
          <p class="history-modal-sub">
            <span>{{ dimensionName(machine.dimension) }}</span>
            <code>{{ coordinates(machine) }}</code>
            <span v-if="activeWindow.to > activeWindow.from" class="subtle">
              · 窗口 {{ shortTime(activeWindow.from) }} — {{ shortTime(activeWindow.to) }}
            </span>
          </p>
        </div>
        <button type="button" class="small quiet icon-only" aria-label="关闭历史记录窗口" @click="dialog?.close()">
          <UiIcon name="close" :size="16" />
        </button>
      </header>

      <div class="history-modal-controls">
        <div class="history-modal-range-row">
          <TimeRangeBar
            compact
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
          <button
            type="button"
            class="small quiet"
            :aria-pressed="appliedRange === 2160"
            @click="applyRange(2160)"
          >
            90 天
          </button>
        </div>

        <div class="history-modal-filter-row">
          <div class="history-check-group">
            <label class="history-check-pill" :class="{ active: showFaults, fault: showFaults && faults.length > 0 }">
              <input v-model="showFaults" type="checkbox">
              <span>故障记录</span>
              <strong class="mono">{{ faults.length }}{{ faultCursor ? '+' : '' }}</strong>
            </label>
            <label class="history-check-pill" :class="{ active: showStates }">
              <input v-model="showStates" type="checkbox">
              <span>状态变更</span>
              <strong class="mono">{{ stateEvents.length }}{{ stateCursor ? '+' : '' }}</strong>
            </label>
            <button
              type="button"
              class="small quiet"
              :aria-pressed="showFaults && !showStates"
              @click="showFaults && !showStates ? showAllTypes() : onlyFaults()"
            >
              {{ showFaults && !showStates ? '显示全部' : '仅看故障' }}
            </button>
          </div>

          <div class="history-modal-search-group">
            <SearchableSelect
              v-if="showFaults"
              v-model="faultKindFilter"
              compact
              clearable
              :options="faultKindSelectOptions"
              aria-label="筛选故障类型"
              placeholder="全部故障类型"
              search-placeholder="搜索故障类型或拼音…"
              empty-text="无匹配故障类型"
            />
            <div class="search-field compact">
              <UiIcon name="search" :size="13" />
              <input
                v-model="searchQuery"
                type="search"
                aria-label="搜索运行与故障记录"
                placeholder="搜索故障、原因、状态或拼音…"
              >
            </div>
          </div>
        </div>

        <div class="history-modal-summary">
          <span class="tag-chip" :class="faults.length ? 'fault' : 'good'">
            故障 {{ faults.length }}{{ faultCursor ? '+' : '' }} 次
            <template v-if="openFaultCount">（{{ openFaultCount }} 进行中）</template>
          </span>
          <span class="tag-chip">状态变更 {{ stateEvents.length }}{{ stateCursor ? '+' : '' }} 条</span>
          <span v-if="gapCount" class="tag-chip accent">{{ gapCount }} 段观测缺口</span>
          <span class="muted" style="margin-left: auto; font-size: 12px">当前展示 {{ timeline.length }} 条</span>
        </div>
      </div>

      <div class="history-modal-body">
        <p v-if="loadError" class="warning" style="margin-bottom: 10px" role="alert">{{ loadError }}</p>
        <div v-if="loading && !timeline.length" class="empty">
          <UiIcon name="refresh" :size="22" spin />
          <p>正在加载完整历史记录…</p>
        </div>
        <div v-else-if="!showFaults && !showStates" class="empty">
          <UiIcon name="filter" :size="24" />
          <p>请至少勾选「故障记录」或「状态变更」。</p>
        </div>
        <div v-else-if="!timeline.length && !loadError" class="empty">
          <UiIcon name="clock" :size="24" />
          <p>当前时间范围与筛选条件下没有匹配的记录。</p>
          <span class="empty-sub">可以尝试切换到「近 24 小时」「7 天」「30 天」或清空关键词筛选。</span>
        </div>

        <ul v-else-if="timeline.length" class="timeline-list modal-timeline">
          <li
            v-for="item in timeline"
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
                  <span class="timeline-duration mono">持续 {{ faultDurationText(item.fault) }}</span>
                  <span v-if="item.fault.acknowledgedAt" class="tag-chip">已确认</span>
                </div>
                <div v-if="item.fault.gtReason" class="timeline-sub">
                  <span class="subtle">原因：</span>
                  <code>{{ item.fault.gtReason }}</code>
                </div>
              </div>
              <button
                type="button"
                class="small quiet timeline-jump"
                @click="openFaultDetail(item.fault)"
              >
                故障详情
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
      </div>

      <footer class="history-modal-footer">
        <span class="muted" style="font-size: 12px">
          <template v-if="canLoadMore">仍有更早记录可继续加载</template>
          <template v-else-if="!loading && !loadError">已加载该时间窗口内全部匹配记录</template>
        </span>
        <div class="action-row">
          <button
            v-if="canLoadMore"
            type="button"
            class="subtle-btn small"
            :disabled="loadingMore || loading"
            @click="loadMore"
          >
            <UiIcon v-if="loadingMore" name="refresh" :size="13" spin />
            {{ loadingMore ? '正在加载更多…' : '加载更多更早记录' }}
          </button>
          <button type="button" class="primary small" @click="dialog?.close()">关闭</button>
        </div>
      </footer>
    </div>
  </dialog>
</template>
