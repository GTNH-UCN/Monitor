<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ApiError, message, request, type IconPack } from './api'
import { matchesSearchText, quantity, resourceIcon } from './display'
import { energyColor, energyQuery, energyRange, percentage, scaled, shareOf, validEnergyReport,
  type Category, type EnergyGroup, type EnergyMetric, type EnergyReport } from './energyHistory'
import { useRowWindow } from './useRowWindow'
import AssetIcon from './components/AssetIcon.vue'
import FieldHelp from './components/FieldHelp.vue'
import TimeRangeBar, { type TimeRange } from './components/TimeRangeBar.vue'
import Icon from './components/UiIcon.vue'
import EnergyChart from './components/EnergyChart.vue'

const props = defineProps<{ iconPack: IconPack; light: boolean; accessExpired: boolean }>()
const metrics = { power: '平均功率', energy: '用电量' } as const
const groups = { voltage: '按电压等级', type: '按机器类型' } as const
const metric = ref<EnergyMetric>('power')
const percent = ref(false)
const group = ref<EnergyGroup>('voltage')
type Selection = { group: EnergyGroup; category: Category }
const path = shallowRef<Selection[]>([])
const range = ref<number | TimeRange>(1)
const zoom = ref<TimeRange>()
const editing = ref(false)
const from = ref('')
const to = ref('')
const draft = computed<TimeRange | null>(() => {
  const a = Date.parse(from.value), b = Date.parse(to.value)
  return a >= 0 && b > a && b - a <= 30 * 86400_000 && b <= Date.now() ? [a, b] : null
})
const report = shallowRef<EnergyReport>()
const error = ref('')
const pending = ref(false)
const switching = ref(false)
const updated = ref(0)
const hovered = ref('')
const query = ref('')
const search = ref<HTMLInputElement>()
const analysis = ref<HTMLElement>()
const expanded = ref(false)

const granularity = computed(() => {
  const seconds = (report.value?.bucketMs ?? 0) / 1000
  return seconds < 60 ? seconds + ' 秒' : seconds < 3600 ? seconds / 60 + ' 分钟' : seconds / 3600 + ' 小时'
})
const stamp = new Intl.DateTimeFormat('zh-CN', {
  month:'2-digit', day:'2-digit', hour:'2-digit', minute:'2-digit', second:'2-digit', hourCycle:'h23',
})
const clock = new Intl.DateTimeFormat('zh-CN', { timeStyle:'medium', hourCycle:'h23' })
const lead = computed(() => report.value?.ranking[0])
const coverage = computed(() => {
  const { buckets = [], availableFrom } = report.value ?? {}
  let hasData = false, partial = 0, gaps = 0, noMatch = 0
  for (const bucket of buckets) {
    if (bucket.ticks > 0) {
      hasData = true
      if (bucket.partial) partial++
    } else if (bucket.noMatch) noMatch++
    else if (availableFrom != null && bucket.startedAt >= availableFrom) gaps++
  }
  return { hasData, partial, gaps, noMatch }
})
const ranks = computed(() => {
  const rows = report.value?.ranking ?? []
  if (expanded.value) return rows.filter(row => matchesSearchText(row.name, query.value))
  const top = rows.slice(0, 8)
  const other = report.value?.series.find(row => row.key === '__other__')
  if (other) {
    const totalEu = other.eu.reduce((sum, value) => sum + BigInt(value ?? 0), 0n).toString()
    top.push({key:other.key, name:other.name, totalEu})
  }
  return top
})
const { list, before, after, visible } = useRowWindow(ranks, row => row.key, 46)
watch([query, expanded, path, group], () => { if (list.value) list.value.scrollTop = 0 })

function focusSearch() {
  expanded.value = true
  void nextTick(() => search.value?.focus())
}
function select(next: EnergyGroup, selection: Selection[] = []) {
  group.value = next
  path.value = selection
  query.value = hovered.value = ''
  expanded.value = false
}
function pick(category: Category) {
  if (switching.value) return
  if (category.key === '__other__') { focusSearch(); return }
  if (path.value.length >= 2) return
  const other: EnergyGroup = group.value === 'voltage' ? 'type' : 'voltage'
  const selection = { group: group.value, category: { key: category.key, name: category.name } }
  select(path.value.length ? group.value : other, [...path.value, selection])
  if (analysis.value && analysis.value.getBoundingClientRect().top < 0) {
    analysis.value.scrollIntoView({ block: 'start' })
  }
}
function apply(value: number | TimeRange | null) {
  if (value == null) return
  zoom.value = undefined
  range.value = value
  editing.value = false
}
function narrow(bounds: TimeRange) {
  zoom.value = bounds
  editing.value = false
}

let timer: number | undefined
let controller: AbortController | undefined
const live = computed(() => typeof range.value === 'number' && !zoom.value)

async function load(change = false) {
  clearTimeout(timer)
  controller?.abort()
  if (props.accessExpired) {
    pending.value = switching.value = false
    return
  }
  const signal = (controller = new AbortController()).signal
  const scope: Partial<Record<EnergyGroup, Category>> = {}
  for (const item of path.value) scope[item.group] = item.category
  const url = energyQuery(zoom.value ?? energyRange(range.value, Date.now()), group.value, scope)
  pending.value = true
  switching.value = change
  error.value = ''
  try {
    const result = await request<EnergyReport>(url, 'GET', undefined, undefined, signal)
    if (signal.aborted) return
    if (!validEnergyReport(result)) throw new ApiError(502, '用电统计数据格式异常')
    report.value = result
    updated.value = Date.now()
    hovered.value = ''
  } catch (ex) {
    if (signal.aborted) return
    if (change) report.value = undefined
    error.value = message(ex)
  } finally {
    if (!signal.aborted) {
      pending.value = switching.value = false
      if (live.value && !document.hidden && !props.accessExpired) {
        timer = window.setTimeout(() => load(), range.value === 1 ? 10_000 : 60_000)
      }
    }
  }
}
function visibility() {
  clearTimeout(timer)
  if (!document.hidden && live.value && !pending.value) void load()
}
watch([range, zoom, path, group, () => props.accessExpired], () => load(true), { immediate: true })
onMounted(() => document.addEventListener('visibilitychange', visibility))
onBeforeUnmount(() => {
  controller?.abort()
  clearTimeout(timer)
  document.removeEventListener('visibilitychange', visibility)
})
defineExpose({ reload: () => load(switching.value), focusSearch })
</script>

<template>
  <section class="energy-history panel" :aria-busy="pending">
    <header>
      <h1><Icon name="bolt" :size="19"/>用电统计</h1>
      <FieldHelp label="用电统计口径">统计全站用电，含已隐藏及已拆除机器的历史，不含发电及蒸汽。按采样间实际经过的游戏 tick 估算。区间平均功率按全站有效 tick 计算，分类未出现的时段不计用电量。峰值取各时段平均功率的最大值。区间边界按可用粒度对齐。</FieldHelp>
      <span class="muted">全站 · 采样估算</span>
      <TimeRangeBar :applied-range="range" v-model:editing-range="editing" v-model:custom-from="from"
        v-model:custom-to="to" :draft-range="draft" compact @apply="apply" />
      <p v-if="editing && !draft" class="muted draft">请选择过去的时间段，单次最多 30 天。</p>
    </header>
    <div v-if="error" class="warning" role="alert">
      {{ error }} <span v-if="report">当前显示上次成功获取的数据。</span>
      <button class="small" @click="load()">重试</button>
    </div>
    <div ref="analysis" class="analysis">
      <div class="trail" v-if="path.length || zoom">
        <button v-if="path.length" class="quiet small" @click="select(path[0].group)"><Icon name="chevron-left"/>全部</button>
        <template v-for="(item, index) in path" :key="item.group">
          <Icon name="chevron-right" />
          <button class="small" @click="select(item.group, path.slice(0, index))" :title="'移除筛选 · ' + item.category.name">
            <span>{{ item.category.name }}</span><Icon name="close" :size="12"/>
          </button>
        </template>
        <button v-if="zoom" class="small reset" @click="zoom = undefined"><Icon name="expand"/>恢复范围</button>
      </div>
      <div v-if="report && coverage.hasData" class="summary" :class="{ switching }">
        <div>
          <span><Icon name="bolt"/>区间用电量</span>
          <strong class="accent-text" :title="quantity(report.totalEu) + ' EU'">{{ scaled(report.totalEu, 'EU') }}</strong>
        </div>
        <div>
          <span><Icon name="activity"/>平均功率</span>
          <strong>{{ report.averageEut == null ? '—' : scaled(report.averageEut, 'EU/t') }}</strong>
        </div>
        <div>
          <span><Icon name="chart"/>峰值功率 <small v-if="report.peakAt != null">{{ report.to - report.from >= 86400_000 ? stamp.format(report.peakAt).slice(0, -3) : clock.format(report.peakAt) }}</small></span>
          <strong>{{ report.peakEut == null ? '—' : scaled(report.peakEut, 'EU/t') }}</strong>
        </div>
        <div>
          <span><Icon name="layers"/>主要耗电{{ group === 'type' ? '类型' : '等级' }}</span>
          <strong v-if="lead && report.totalEu !== '0'" class="leader">
            <b :title="lead.name">{{ lead.name }}</b>
            <small>{{ shareOf(lead.totalEu, report.totalEu) }}</small>
          </strong>
          <strong v-else>—</strong>
        </div>
      </div>
      <div class="controls">
        <div class="segmented" role="group" aria-label="统计指标">
          <button v-for="(label, key) in metrics" :key="key" :aria-pressed="metric === key" @click="metric = key">{{ label }}</button>
        </div>
        <div class="segmented" role="group" aria-label="切分方式">
          <button v-for="(label, key) in groups" :key="key" :aria-pressed="group === key" @click="select(key)">{{ label }}</button>
        </div>
        <div class="segmented" role="group" aria-label="显示方式">
          <button :aria-pressed="!percent" @click="percent = false">绝对值</button>
          <button :aria-pressed="percent" @click="percent = true">占比</button>
        </div>
        <span v-if="report" class="times"><Icon name="clock"/>{{ stamp.format(report.from) }} – {{ stamp.format(report.to) }}</span>
      </div>
      <div v-if="report && coverage.hasData" class="body" :class="{ switching }" :inert="switching">
        <EnergyChart :report="report" :group="group" :metric="metric" :percent="percent" :light="light"
          @hover="hovered = $event" @pick="pick" @zoom="narrow"/>
        <aside>
          <div class="caption">
            <h2>用电构成</h2>
            <span class="count-chip">{{ report.ranking.length }} 类</span>
            <button class="small quiet" :aria-expanded="expanded" @click="expanded ? expanded = false : focusSearch()">
              <Icon :name="expanded ? 'close' : 'search'"/>{{ expanded ? '收起' : '全部分类' }}
            </button>
          </div>
          <input v-if="expanded" ref="search" v-model="query" type="search" aria-label="搜索用电分类" placeholder="搜索分类或拼音">
          <div ref="list" class="energy-rank">
            <div v-if="before" :style="{height:before+'px'}"/>
            <button v-for="row in visible" :key="row.key" :data-row="row.key" :style="{'--tone':energyColor(group, row.key, light)}"
              :title="row.name + ' · ' + quantity(row.totalEu) + ' EU'" :class="{ highlight: hovered === row.key }"
              :aria-disabled="path.length === 2" @click="pick(row)">
              <i/><AssetIcon v-if="group === 'type' && row.key !== '__other__'" size="sm" :src="resourceIcon(row, iconPack)"/>
              <b>{{ row.name }}</b><span>{{ scaled(row.totalEu, 'EU') }}</span>
              <small>{{ shareOf(row.totalEu, report.totalEu) }}</small>
              <em :style="{width:percentage(row.totalEu, report.totalEu) + '%'}"/>
            </button>
            <p v-if="!ranks.length" class="muted">{{ query ? '没有匹配的分类' : '这段时间没有耗电' }}</p>
            <div v-if="after" :style="{height:after+'px'}"/>
          </div>
          <p v-if="path.length < 2 && ranks.length" class="guide">点击分类，按{{ group === 'voltage' ? '机器类型' : '电压等级' }}细分</p>
        </aside>
      </div>
      <div v-else-if="pending" class="skeleton" role="status">正在加载用电趋势…</div>
      <div v-else-if="report" class="empty">
        <Icon name="chart" :size="32" />
        <p>{{ report.availableFrom == null ? '尚未采集到用电数据' : coverage.noMatch ? '所选分类无读数' : '所选范围内没有有效读数' }}</p>
        <span class="empty-sub">{{ report.availableFrom == null ? '新版本启用后开始统计，请等待首个完整采样区间。' : '请调整时间或分类筛选。' }}</span>
      </div>
    </div>
    <footer v-if="report">
      <span>每 {{ granularity }}一格</span>
      <span v-if="report.availableFrom != null">可用数据 {{ stamp.format(report.availableFrom) }}<template v-if="report.availableTo"> – {{ stamp.format(report.availableTo) }}</template></span>
      <span v-if="report.availableFrom != null && report.from < report.availableFrom" class="accent-text">起点前无历史</span>
      <span v-if="coverage.gaps" class="accent-text">{{ coverage.gaps }} 格采集缺口</span>
      <span v-if="coverage.noMatch">所选分类有 {{ coverage.noMatch }} 格无读数</span>
      <span v-if="coverage.partial" class="accent-text">{{ coverage.partial }} 格数据不完整</span>
      <span class="updated"><Icon v-if="pending" name="refresh" spin/>{{ clock.format(updated) }} 更新</span>
    </footer>
  </section>
</template>

<style scoped>
.energy-history {font-size:13px;--plot-height:clamp(396px,calc(100dvh - 392px),660px)}
.analysis {scroll-margin-top:calc(var(--header-h) + 10px)}
header,footer,.controls,.caption,.trail,h1,.summary span,.times,.updated,.leader {display:flex;align-items:center;gap:8px}
header,.trail,.controls,footer {padding:11px 16px;flex-wrap:wrap}
header,.controls,.trail,.caption {border-bottom:1px solid var(--line)}
header h1 .ui-icon {color:var(--accent)}
header .range-bar {margin-left:auto;justify-content:flex-end}
header :deep(.range-custom-inputs) {justify-content:flex-end}
header :deep(.range-bar .segmented button) {font-size:12px;padding-inline:10px;min-height:27px}
.draft {width:100%;text-align:right}
.warning {margin:10px 14px;display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.trail {padding-block:6px;background:var(--well);color:var(--muted)}
.trail button {max-width:100%;color:var(--text)}
.trail span,.summary strong,.leader b,.energy-rank b {overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
.reset,.updated,.times,.caption button {margin-left:auto}
.summary {display:grid;grid-template-columns:repeat(4,minmax(0,1fr));padding:20px 0;border-bottom:1px solid var(--line)}
.summary>div {padding:0 clamp(12px,2vw,32px)}
.summary>div+div {border-left:1px solid var(--line-strong)}
.summary span {color:var(--muted);font-size:12px;margin-bottom:6px}
.summary small {font:12px var(--font-mono);color:var(--muted)}
.summary strong {display:block;font:650 clamp(18px,1.7vw,26px)/1.25 var(--font-mono);letter-spacing:-.035em}
.summary .leader {display:flex}
.leader b {font:600 .92em/1.3 var(--font-sans)}
.leader small {color:var(--eu);font-size:15px}
.times {font:12px var(--font-mono);color:var(--muted)}
.body {display:grid;grid-template-columns:minmax(0,1fr) clamp(330px,28%,480px)}
.switching {opacity:.54;pointer-events:none}
aside {border-left:1px solid var(--line);display:flex;flex-direction:column;min-width:0;height:var(--plot-height)}
.caption {padding:10px 14px 10px 16px}
h2 {font-size:14px}
.caption button {padding:3px 6px}
aside input[type=search] {margin:8px 12px}
.energy-rank {overflow:auto;min-height:0}
.energy-rank button {position:relative;width:100%;display:flex;justify-content:flex-start;gap:9px;border:0;border-radius:0;background:transparent;padding:4px 16px;height:clamp(34px,calc((var(--plot-height) - 98px) / 9),46px)}
.energy-rank button:hover,.energy-rank button.highlight {background:color-mix(in srgb,var(--tone) 12%,var(--panel))}
.energy-rank button[aria-disabled=true] {cursor:default}
.energy-rank button:focus-visible {outline-offset:-2px}
.energy-rank i {height:9px;width:9px;flex:none;background:var(--tone);border-radius:2px}
.energy-rank b {font-weight:600}
.energy-rank span:not(.asset-icon),.energy-rank small {font:12px var(--font-mono)}
.energy-rank span:not(.asset-icon) {margin-left:auto}
.energy-rank small {text-align:right;min-width:46px;color:var(--muted)}
.energy-rank em {position:absolute;bottom:0;left:0;height:2px;background:var(--tone);border-radius:0 3px 3px 0}
.guide,.energy-rank p {padding:14px 16px;font-size:12px;color:var(--muted)}
.guide {margin-top:auto;border-top:1px solid var(--line)}
footer {border-top:1px solid var(--line);font-size:12px;color:var(--muted);gap:6px 16px}
.empty,.skeleton {min-height:var(--plot-height)}
.skeleton {display:grid;place-content:center;background:repeating-linear-gradient(transparent 0 60px,var(--line) 60px 61px);color:var(--muted)}
@media(max-width:960px) {
  .body {display:block}
  aside {border:0;border-top:1px solid var(--line);height:auto;max-height:480px}
  .summary {padding:14px 0}
  .energy-rank button {height:44px}
  .times {margin-left:0}
}
@media(max-width:760px) {
  .energy-history {--plot-height:360px}
  header,.controls,.trail,footer {padding:9px 10px;gap:7px}
  header .range-bar {margin:0;width:100%;justify-content:start}
  header :deep(.range-custom-inputs) {justify-content:flex-start}
  header :deep(.range-bar .segmented button),.controls button {padding-inline:7px}
  .summary {grid-template-columns:repeat(2,minmax(0,1fr));gap:14px 0}
  .summary>div:nth-child(3) {border-left:0}
  .summary span {gap:5px}
  .summary strong {font-size:clamp(15px,4.5vw,20px)}
  .leader small {font-size:12px}
  .summary span small {font-size:10px}
  .times {font-size:11px}
  .updated {margin-left:0}
}
@media(max-width:380px) {
  .summary>div {padding-inline:7px}
  .summary span small {display:none}
  header :deep(.range-bar .segmented button),.controls button {padding-inline:5px}
}
</style>
