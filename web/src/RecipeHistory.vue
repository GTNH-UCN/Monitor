<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ApiError, request, message, type Machine, type Recipe, type Resource, type IconPack, type Page } from './api'
import { coordinates, dimensionName, machineName, quantity, resourceName, shortTime } from './display'
import ResourceRows from './ResourceRows.vue'
import RecipeTimeline from './components/RecipeTimeline.vue'
import SearchableSelect from './components/SearchableSelect.vue'
import TimeRangeBar, { type TimeRange } from './components/TimeRangeBar.vue'
import Icon from './components/UiIcon.vue'

interface RecipeRun {
  id: string
  machineId: string
  recipeId?: string
  segmentId?: string
  startedAt: number
  lastAt?: number
  count?: number
  source: 'commit' | 'observation'
  running: boolean
  stale?: boolean
  observedAt?: number
  sequence?: string
  recipe?: Recipe
  truncated: boolean
  unit: string
}
interface RecipePage extends Page<RecipeRun> {
  detailFrom: number
  hasGaps: boolean
  hasCaptureGaps?: boolean
  hasExpired?: boolean
  hasEvictions?: boolean
  hasCorruption?: boolean
  searchTruncated?: boolean
}
const props = defineProps<{ machines: Machine[], machineId: string, iconPack: IconPack }>()
defineEmits<{ open: [id:string] }>()
const selected = ref(props.machineId)
const search = ref('')
const view = ref<'segments' | 'runs'>('segments')
const exact = ref<{id:string; label:string}>()
const range = ref<number | TimeRange>(1)
const editing = ref(false)
const from = ref('')
const to = ref('')
const draft = computed<TimeRange | null>(() => {
  const a = Date.parse(from.value), b = Date.parse(to.value)
  return a >= 0 && a < b && b <= Date.now() + 86400000 ? [a, b] : null
})
const machinesById = computed(() => new Map(props.machines.map(m => [m.machineId, m])))
const options = computed(() => props.machines.map(m => ({
  value: m.machineId, label: machineName(m), sublabel: dimensionName(m.dimension) + ' · ' + coordinates(m),
})))
const rows = shallowRef<RecipeRun[]>([])
const loadedMachines = computed(() => new Set(rows.value.map(row => row.machineId)).size)
const detailFrom = ref(0)
const hasGaps = ref(false)
const hasExpired = ref(false)
const hasEvictions = ref(false)
const hasCorruption = ref(false)
const searchTruncated = ref(false)
const cursor = ref('')
const expanded = ref('')
const timeline = ref(false)
const pending = ref(false)
const appended = ref(false)
const error = ref('')
const now = ref(Date.now())
const summaries = new WeakMap<Resource[], string>()
function summary(items?: Resource[]) {
  if (!items?.length) return '—'
  let text = summaries.get(items)
  if (!text) {
    text = items.map(resourceName).join(' + ')
    summaries.set(items, text)
  }
  return text
}
const stamp = new Intl.DateTimeFormat('zh-CN', {year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',
  minute:'2-digit',second:'2-digit',fractionalSecondDigits:3,hourCycle:'h23'})
const precise = (at:number) => stamp.format(at)
function interval(row:RecipeRun) {
  if (!row.count || row.count < 2 || row.lastAt == null) return '—'
  const ms = (row.lastAt - row.startedAt) / (row.count - 1)
  return ms < 1000 ? ms.toLocaleString('zh-CN') + ' ms' : (ms / 1000).toLocaleString('zh-CN') + ' 秒'
}
function theoretical(row:RecipeRun) {
  const parallel = row.recipe?.parallel
  const count = view.value === 'segments' ? row.count : 1
  if (row.source !== 'commit' || !count || !parallel) return '未知'
  return (BigInt(parallel) * BigInt(count)).toLocaleString('zh-CN') + ' 份'
}
function stale(row:RecipeRun) {
  if (!row.running) return row.stale
  if (row.stale) return true
  // 展开行或翻页时暂停自动刷新，避免无限期沿用加载时的运行状态。
  const machine = machinesById.value.get(row.machineId)
  if (machine && row.sequence && machine.runSequence != null && machine.observedAt >= (row.observedAt ?? 0)) {
    return machine.availability !== 'LOADED' || machine.activity !== 'RUNNING'
      || String(machine.runSequence) !== row.sequence || machine.observedAt < now.value - 60_000
  }
  return row.observedAt != null && row.observedAt < now.value - 60_000
}
function sameRecipe(row:RecipeRun) {
  if (!row.recipeId) return
  selected.value = search.value = ''
  exact.value = { id:row.recipeId, label:row.recipe ? summary(row.recipe.inputs) + ' → ' + summary(row.recipe.outputs) : row.recipeId }
}
function toggle(id:string) {
  expanded.value = expanded.value === id ? '' : id
  timeline.value = false
}

let epoch = 0
let controller: AbortController | undefined
const windowRange = ref<TimeRange>([0, 0])
let debounce: number
function apply(value:number | TimeRange | null) {
  if (value == null) return
  range.value = value
  editing.value = false
}
async function load(append = false, automatic = false) {
  clearTimeout(debounce)
  const token = ++epoch
  controller?.abort()
  controller = new AbortController()
  pending.value = true
  error.value = ''
  // 追加分页与展开逐次明细都沿用首次查询范围，刷新成功后再替换。
  const end = Date.now()
  const bounds:TimeRange = append ? windowRange.value : Array.isArray(range.value) ? range.value : [end - range.value * 3600000, end]
  const query = new URLSearchParams({
    view:view.value, machineId:selected.value, q:search.value, from:String(bounds[0]), to:String(bounds[1]),
    limit:'40', cursor:append ? cursor.value : '',
  })
  if (exact.value) query.set('recipeId', exact.value.id)
  try {
    const result = await request<RecipePage>('/recipes?' + query, 'GET', undefined, undefined, controller.signal)
    if (token !== epoch || automatic && expanded.value) return
    if (!append) {
      expanded.value = ''
      timeline.value = false
    }
    windowRange.value = bounds
    appended.value = append
    rows.value = append ? [...rows.value, ...result.items] : result.items
    cursor.value = result.nextCursor ?? ''
    detailFrom.value = result.detailFrom
    hasGaps.value = (result.hasCaptureGaps ?? result.hasGaps) || append && hasGaps.value
    hasExpired.value = Boolean(result.hasExpired || append && hasExpired.value)
    hasEvictions.value = Boolean(result.hasEvictions || append && hasEvictions.value)
    hasCorruption.value = Boolean(result.hasCorruption || append && hasCorruption.value)
    searchTruncated.value = Boolean(result.searchTruncated || append && searchTruncated.value)
  } catch (e) {
    if (token !== epoch) return
    error.value = message(e)
    if (append && e instanceof ApiError && (e.status === 400 || e.status === 409)) cursor.value = ''
  } finally {
    if (token === epoch) pending.value = false
  }
}
watch(() => props.machineId, value => { selected.value = value; exact.value = undefined })
watch([range, selected, search, view, exact], () => {
  ++epoch
  controller?.abort()
  clearTimeout(debounce)
  pending.value = true
  rows.value = []
  expanded.value = cursor.value = error.value = ''
  hasGaps.value = hasExpired.value = hasEvictions.value = hasCorruption.value = searchTruncated.value = false
  detailFrom.value = 0
  debounce = window.setTimeout(() => load(), search.value ? 150 : 0)
}, { immediate:true })
// 只在下一条运行记录实际过期时重绘。暂停翻页刷新期间仍按最后观测时间判定。
let expiryTimer = 0
function scheduleExpiry() {
  clearTimeout(expiryTimer)
  if (document.hidden) return
  now.value = Date.now()
  let next = Infinity
  for (const row of rows.value) {
    if (!row.running || row.stale) continue
    const machine = machinesById.value.get(row.machineId)
    const at = machine && row.sequence && machine.runSequence != null
      ? Math.max(machine.observedAt, row.observedAt ?? 0) : row.observedAt
    if (at && at + 60001 > now.value) next = Math.min(next, at + 60001)
  }
  if (isFinite(next)) expiryTimer = window.setTimeout(scheduleExpiry, Math.min(next - now.value, 60001))
}
watch([rows, machinesById], scheduleExpiry)
document.addEventListener('visibilitychange', scheduleExpiry)
const timer = setInterval(() => {
  if (!document.hidden && !pending.value && !error.value && !expanded.value && !appended.value && !Array.isArray(range.value)) load(false, true)
}, 10000)
defineExpose({ reload: load })
onBeforeUnmount(() => {
  ++epoch
  controller?.abort()
  clearTimeout(debounce)
  clearInterval(timer)
  clearTimeout(expiryTimer)
  document.removeEventListener('visibilitychange', scheduleExpiry)
})
</script>

<template>
  <section class="recipe-history panel" :data-view="view" aria-label="配方历史">
    <header>
      <h2><Icon name="layers"/> 配方历史 <span class="count-chip">已加载 {{rows.length}} 条 · {{loadedMachines}} 台</span></h2>
      <TimeRangeBar compact :applied-range="range" :draft-range="draft" v-model:editing-range="editing"
        v-model:custom-from="from" v-model:custom-to="to" @apply="apply"/>
    </header>
    <div class="query">
      <div role="group" aria-label="配方显示方式" class="segmented">
        <button :aria-pressed="view==='segments'" @click="view='segments'">合并显示</button>
        <button :aria-pressed="view==='runs'" @click="view='runs'">逐次显示</button>
      </div>
      <SearchableSelect v-model="selected" :options="options" clearable aria-label="按机器查询配方"
        placeholder="全部机器" search-placeholder="搜索机器名称、别名或拼音"/>
      <input type="search" v-model.trim="search" maxlength="128" aria-label="搜索原料或产物" placeholder="搜索原料、流体或产物…">
      <button class="small" aria-label="刷新配方历史" :disabled="pending" @click="load()"><Icon name="refresh" :spin="pending"/>刷新</button>
    </div>
    <div v-if="exact" class="query">
      <button class="small exact" :title="exact.label" aria-label="清除同配方筛选" @click="exact=undefined">
        <Icon name="filter"/><span>同配方 · {{exact.label}}</span><Icon name="close"/>
      </button>
    </div>
    <p v-if="searchTruncated" class="warning">部分配方过大，未参与关键词搜索。</p>
    <p v-if="hasCorruption" class="warning" role="alert">部分配方数据损坏，已跳过受影响的记录。</p>
    <p v-if="hasGaps" class="warning" role="status">此时间段存在采集缺口，记录可能不完整。</p>
    <p v-if="hasEvictions" class="muted">部分逐次明细已因容量限制提前淘汰。</p>
    <p v-if="hasExpired" class="muted">部分逐次明细已超过保留期限。</p>
    <p v-if="detailFrom && windowRange[0] < detailFrom" class="muted">
      {{shortTime(detailFrom)}} 以前仅保留配方变化观测。连续加工同一配方可能只显示一条。
    </p>
    <p v-if="error" class="warning" role="alert">{{error}} <button class="small" @click="load()">刷新历史</button></p>
    <p v-if="!error && !rows.length" class="empty">{{pending ? '正在读取配方…' : '没有匹配的配方运行记录，请调整时间或筛选条件。'}}</p>
    <div v-if="rows.length" class="head cells">
      <span>{{view==='segments'?'首次 / 末次提交':'提交 / 观测时间'}}</span><span>机器</span><span>原料 → 产物</span>
      <span>基础功耗</span><span>并行</span><span v-if="view==='segments'">提交次数</span>
    </div>
    <article v-for="row in rows" :key="row.id">
      <button class="cells run" :aria-expanded="expanded===row.id" @click="toggle(row.id)">
        <span class="when">
          <time>{{view==='runs' ? precise(row.startedAt) : shortTime(row.startedAt)}}</time>
          <time v-if="view==='segments' && row.lastAt!=null && (row.count??0)>1">至 {{shortTime(row.lastAt)}}</time>
        </span>
        <span class="machine">{{machinesById.has(row.machineId) ? machineName(machinesById.get(row.machineId)!) : '已移除机器'}}</span>
        <span class="route">
          <span v-if="row.truncated || !row.recipe">配方明细超出读取限制</span>
          <template v-else>
            <span>{{summary(row.recipe.inputs)}}</span>
            <span>→</span>
            <b>{{summary(row.recipe.outputs)}}</b>
          </template>
          <small v-if="row.source === 'observation'" class="tag-chip">历史观测</small>
          <small v-else-if="stale(row)" class="tag-chip">状态未知</small>
          <small v-else-if="row.running" class="tag-chip good">运行中</small>
        </span>
        <span class="mono">{{row.recipe?.energyPerTick != null ? quantity(row.recipe.energyPerTick) + ' ' + row.unit : '—'}}</span>
        <span class="mono">{{row.recipe?.parallel ? '×' + row.recipe.parallel : '—'}}</span>
        <b v-if="view==='segments'" class="mono count">{{row.count ? quantity(row.count)+' 次' : '—'}}</b>
        <Icon :name="expanded===row.id?'chevron-down':'chevron-right'"/>
      </button>
      <div v-if="expanded===row.id" class="snapshot">
        <div class="facts">
          <strong v-if="machinesById.has(row.machineId)">{{machineName(machinesById.get(row.machineId)!)}}</strong>
          <span>{{row.source==='observation' ? '历史观测' : view==='segments' ? '连续加工段' : '加工提交'}}</span>
          <span>{{stale(row) ? '状态未知' : row.running ? '运行中' : '结束时间未知'}}</span>
          <span v-if="row.recipe?.durationTicks != null">单次配方时长　{{row.recipe.durationTicks}} tick（{{row.recipe.durationTicks/20}} 秒）</span>
          <div class="actions">
            <button v-if="row.recipeId && (!exact || selected)" class="small" @click="sameRecipe(row)"><Icon name="filter"/>查看同配方机器</button>
            <button v-if="machinesById.has(row.machineId)" class="small" @click="$emit('open',row.machineId)">查看机器<Icon name="chevron-right"/></button>
          </div>
        </div>
        <div class="facts" v-if="row.source==='commit'">
          <template v-if="view==='segments'">
            <span>首次提交　{{precise(row.startedAt)}}</span>
            <span v-if="row.lastAt!=null">末次提交　{{precise(row.lastAt)}}</span>
            <span>平均提交间隔　{{interval(row)}}</span>
          </template>
          <span title="提交次数乘以已知并行数，实际排料以游戏为准">理论加工量　{{theoretical(row)}}</span>
          <button class="small" v-if="view==='segments' && row.segmentId" :aria-expanded="timeline" @click="timeline=!timeline">
            <Icon name="clock"/>{{timeline?'收起提交时间':'查看逐次提交时间'}}
          </button>
        </div>
        <div v-if="row.recipe" class="recipe-flow">
          <div class="recipe-side">
            <h4>单次输入</h4>
            <ResourceRows :items="row.recipe.inputs ?? []" :icon-pack="iconPack"/>
          </div>
          <div class="recipe-side">
            <h4>单次输出</h4>
            <ResourceRows :items="row.recipe.outputs ?? []" show-chance :icon-pack="iconPack"/>
          </div>
        </div>
        <RecipeTimeline v-if="timeline && row.segmentId" :machine-id="row.machineId" :segment-id="row.segmentId"
          :range="windowRange" :format="precise" @refresh="load()"/>
      </div>
    </article>
    <button v-if="cursor" class="load-more" :disabled="pending" @click="load(true)">加载更多</button>
  </section>
</template>

<style scoped>
.recipe-history {container-type:inline-size;font-size:13px}
header,.query,.facts,h2,.route,.actions {display:flex;align-items:center;gap:8px}
header,.query,.facts,.actions {flex-wrap:wrap}
p,header,.query,.cells {padding:9px 14px}
header {justify-content:space-between}
.query {padding-top:0}
.query .sselect,.query input {flex:1 1 180px;min-width:0}
.exact {max-width:100%;color:var(--accent)}
.exact span,.route,.route span,.route b,.machine {white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.cells {display:grid;grid-template-columns:164px minmax(110px,1fr) minmax(165px,2fr) 112px 54px 82px 18px;gap:10px;align-items:center}
[data-view=runs] .cells {
  grid-template-columns:180px minmax(110px,1fr) minmax(165px,2fr) 112px 54px 18px
}
.head {background:var(--surface-2);color:var(--muted);font-size:12px}
.run {width:100%;background:none;border:0;border-radius:0;border-top:1px solid var(--line);text-align:left;font-size:12.5px}
.run[aria-expanded=true] {background:var(--active)}
.when {display:grid;gap:3px}
time,.facts,.route span {font-size:12px;color:var(--muted)}
.route b,.count {color:var(--accent)}
.route small {flex:none}
.run .mono {overflow-wrap:anywhere}
.snapshot {background:var(--well);padding:8px 14px 12px}
.facts {margin-bottom:8px;gap:8px 20px}
.facts strong {overflow-wrap:anywhere}
.actions {margin-left:auto}
@container (max-width:839px) {
  .head {display:none}
  .run.cells {grid-template-columns:minmax(0,1fr) auto auto auto;gap:5px 9px}
  .machine {grid-row:1;grid-column:1/4}
  .route {grid-row:2;grid-column:1/-1}
  .run .ui-icon {grid-row:1;grid-column:4}
  .when {grid-row:3}
  .run time,.run .mono {font-size:11px;white-space:normal}
  .recipe-flow {grid-template-columns:minmax(0,1fr)}
}
</style>
