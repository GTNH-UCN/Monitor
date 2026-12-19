<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { request, message } from '../src/api'
import { coordinates, dimensionName, machineName, quantity, resourceName, shortTime } from '../src/display'
import ResourceRows from '../src/ResourceRows.vue'
import SearchableSelect from '../src/components/SearchableSelect.vue'
import TimeRangeBar from '../src/components/TimeRangeBar.vue'
import Icon from '../src/components/UiIcon.vue'

const props = defineProps(['machines', 'machineId', 'iconPack'])
defineEmits(['open'])
const selected = ref(props.machineId ?? '')
const search = ref('')
const range = ref(1)
const editing = ref(false)
const from = ref('')
const to = ref('')
const draft = computed(() => {
  const a = Date.parse(from.value), b = Date.parse(to.value)
  return a < b ? [a, b] : null
})
const machinesById = computed(() => new Map(props.machines.map(m => [m.machineId, m])))
const options = computed(() => props.machines.map(m => ({
  value: m.machineId, label: machineName(m), sublabel: dimensionName(m.dimension) + ' · ' + coordinates(m),
})))
const rows = ref([])
const total = ref(0)
const cursor = ref('')
const expanded = ref('')
const pending = ref(false)
const error = ref('')
const key = row => row.machineId + '/' + row.startedAt
const summary = items => items.map(resourceName).join(' + ')
let epoch = 0
let windowRange
let debounce

function apply(value) {
  range.value = value
  editing.value = false
}
async function load(append = false) {
  const token = ++epoch
  pending.value = true
  error.value = ''
  // 追加分页时固定查询的上界，避免刚记录的运行推动下一页游标。
  if (!append) {
    const now = Date.now()
    windowRange = Array.isArray(range.value) ? range.value : [now - range.value * 3600000, now]
  }
  const query = new URLSearchParams({
    machineId: selected.value, q: search.value, from: windowRange[0], to: windowRange[1],
    cursor: append ? cursor.value : '',
  })
  try {
    const result = await request('/recipes?' + query)
    if (token !== epoch) return
    rows.value = append ? [...rows.value, ...result.items] : result.items
    cursor.value = result.nextCursor
    total.value = result.total
  } catch (e) {
    if (token === epoch) error.value = message(e)
  } finally {
    if (token === epoch) pending.value = false
  }
}
watch(() => props.machineId, value => { selected.value = value ?? '' })
watch([range, selected, search], () => {
  ++epoch
  clearTimeout(debounce)
  pending.value = true
  rows.value = []
  expanded.value = cursor.value = error.value = ''
  total.value = 0
  debounce = setTimeout(load, search.value ? 150 : 0)
}, { immediate:true })
const timer = setInterval(() => {
  if (!document.hidden && !pending.value && !expanded.value && rows.value.length <= 40 && !Array.isArray(range.value)) load()
}, 10000)
onBeforeUnmount(() => {
  ++epoch
  clearTimeout(debounce)
  clearInterval(timer)
})
</script>

<template>
  <section class="recipe-history panel" aria-label="配方历史">
    <header>
      <h2><Icon name="layers"/> 配方历史 <span class="count-chip">{{total}} 条</span></h2>
      <TimeRangeBar compact :applied-range="range" :draft-range="draft" v-model:editing-range="editing"
        v-model:custom-from="from" v-model:custom-to="to" @apply="apply"/>
    </header>
    <div class="query">
      <SearchableSelect v-model="selected" :options="options" clearable aria-label="按机器查询配方"
        placeholder="全部机器" search-placeholder="搜索机器名称、别名或拼音"/>
      <input type="search" v-model.trim="search" aria-label="搜索原料或产物" placeholder="搜索原料、流体或产物…">
      <button class="small" :disabled="pending" @click="load()"><Icon name="refresh" :spin="pending"/>刷新</button>
    </div>
    <p v-if="error" class="warning" role="alert">{{error}}</p>
    <p v-else-if="!rows.length" class="empty">{{pending ? '正在读取配方…' : '没有匹配的配方运行记录，请调整时间或筛选条件。'}}</p>
    <div v-else class="head cells"><span>开始时间</span><span>机器</span><span>原料 → 产物</span><span>配方功耗</span><span>并行</span></div>
    <article v-for="row in rows" :key="key(row)">
      <button class="cells run" :aria-expanded="expanded===key(row)" @click="expanded=expanded===key(row)?'':key(row)">
        <time>{{shortTime(row.startedAt)}}</time>
        <span class="machine">{{machinesById.has(row.machineId) ? machineName(machinesById.get(row.machineId)) : '已移除机器'}}</span>
        <span class="route">
          <span>{{summary(row.recipe.inputs)}}</span>
          <span>→</span>
          <b>{{summary(row.recipe.outputs)}}</b>
          <small v-if="!row.endedAt" class="tag-chip good">运行中</small>
        </span>
        <span class="mono">{{quantity(row.recipe.energyPerTick)}} {{row.unit}}</span>
        <span class="mono">×{{row.recipe.parallel}}</span>
        <Icon :name="expanded===key(row)?'chevron-down':'chevron-right'"/>
      </button>
      <div v-if="expanded===key(row)" class="snapshot">
        <div class="facts">
          <span>结束时间　{{row.endedAt ? shortTime(row.endedAt) : '运行中'}}</span>
          <span>配方时长　{{row.recipe.durationTicks}} tick（{{row.recipe.durationTicks/20}} 秒）</span>
          <button v-if="machinesById.has(row.machineId)" class="small" @click="$emit('open',row.machineId)">查看机器<Icon name="chevron-right"/></button>
        </div>
        <div class="recipe-flow">
          <div class="recipe-side">
            <h4>单次输入</h4>
            <ResourceRows :items="row.recipe.inputs" :icon-pack="iconPack"/>
          </div>
          <div class="recipe-side">
            <h4>单次输出</h4>
            <ResourceRows :items="row.recipe.outputs" show-chance :icon-pack="iconPack"/>
          </div>
        </div>
      </div>
    </article>
    <button v-if="cursor" class="load-more" :disabled="pending" @click="load(true)">加载更多（{{rows.length}} / {{total}}）</button>
  </section>
</template>

<style scoped>
.recipe-history {container-type:inline-size;font-size:13px}
header,.query,.facts,h2,.route {display:flex;align-items:center;gap:8px}
header,.query,.facts {flex-wrap:wrap}
header,.query,.cells {padding:9px 14px}
header {justify-content:space-between}
.query {padding-top:0}
.query .sselect,.query input {flex:1 1 180px;min-width:0}
.cells {display:grid;grid-template-columns:155px minmax(110px,1fr) minmax(165px,2fr) 112px 42px 18px;gap:10px;align-items:center}
.head {background:var(--surface-2);color:var(--muted);font-size:12px}
.run {width:100%;background:none;border:0;border-radius:0;border-top:1px solid var(--line);text-align:left;font-size:12.5px}
.run[aria-expanded=true] {background:var(--active)}
time,.facts,.route span {font-size:12px;color:var(--muted)}
.route,.route span,.route b,.machine {overflow:hidden;text-overflow:ellipsis}
.route b {color:var(--accent)}
.snapshot {background:var(--well);padding:8px 14px 12px}
.facts {margin-bottom:8px;gap:8px 20px}
.facts button {margin-left:auto}
@container (max-width:760px) {
  .head {display:none}
  .cells {grid-template-columns:minmax(0,1fr) auto auto;gap:5px 9px}
  .machine {grid-row:1;grid-column:1/3}
  .route {grid-row:2;grid-column:1/-1}
  .run .ui-icon {grid-row:1;grid-column:3}
  .run time {grid-row:3;font-size:11px;white-space:normal}
  .run .mono {font-size:11px}
  .recipe-flow {grid-template-columns:minmax(0,1fr)}
}
</style>
