<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRowWindow } from './useRowWindow'
import type { IconPack, Machine } from './api'
import { lower, machineName, machineState, machineHasFault, stateName, resourceIcon } from './display'
import { flowGraph, flowRows, type FlowKey, type FlowMode } from './energy'
import AssetIcon from './components/AssetIcon.vue'
import Icon from './components/UiIcon.vue'

defineEmits<{ history: [] }>()
const props = defineProps<{
  board: {
    machines: Machine[]
    voltage: (machine: Machine) => string
    iconPack: IconPack
    choose: (id: string) => void
  }
  now: number
}>()
const mode = ref<FlowMode>('eu')
const query = ref('')
const picked = ref<FlowKey | null>(null)
const hovered = ref<FlowKey | null>(null)

const analysis = ref<HTMLElement>()
const unit = computed(() => ({eu:'EU/t', steam:'mB/t', count:'台'})[mode.value])
const observed = ref(props.now)
const data = computed(() => flowRows(props.board.machines, props.board.voltage, mode.value, query.value.trim(), observed.value))
const expiry = computed(() => data.value.reduce((at, r) => r.load == null ? at : Math.min(at, r.m.observedAt + 60001), Infinity))
watch(() => props.now, now => {
  if (now >= expiry.value || now < observed.value) observed.value = now
})
watch(() => [props.board.machines, mode.value, query.value], () => { observed.value = props.now })
const unknown = computed(() => data.value.filter(row => row.load === null).length)
const graph = computed(() => flowGraph(data.value))
const names = computed(() => new Map(graph.value.right.map(n => [n.id, n.name])))
const total = computed(() => graph.value.total)
const compact = new Intl.NumberFormat('en-US', { notation:'compact', maximumFractionDigits:1 })
const full = new Intl.NumberFormat('zh-CN')
const quantity = (n: bigint) => full.format(n)
const short = (n: bigint) => n < 1000000n ? quantity(n) : n >= 10n ** 15n ? Number(n).toExponential(1) : compact.format(n)
function percent(n: bigint) {
  if (!total.value) return '—'
  const ratio = Number(n) * 100 / Number(total.value)
  return ratio && ratio < .1 ? '<0.1%' : ratio.toFixed(1) + '%'
}

function matches(row: FlowKey, key: FlowKey | null) {
  return !key || ((!key.left || key.left === row.left) && (!key.right || key.right === row.right))
}
function select(key: FlowKey) {
  hovered.value = null
  picked.value = picked.value && matches(key,picked.value) && matches(picked.value,key) ? null : key
  if (rank.value) rank.value.scrollTop = 0
}
const highlight = computed(() => hovered.value ?? picked.value)
const label = (key: FlowKey | null) =>
  [key?.left, key?.right && names.value.get(key.right)].filter(Boolean).join(' → ') || '全部'
watch([mode,query], () => { picked.value = null; hovered.value = null })
watch(data, rows => {
  if (!rows.some(row => matches(row,picked.value))) picked.value = null
  if (!rows.some(row => matches(row,hovered.value))) hovered.value = null
})
const ranking = computed(() => data.value.filter(r => matches(r,picked.value)).sort((a,b) => Number(b.value - a.value)))
const {list: rank, visible, before, after} = useRowWindow(ranking, r => r.m.machineId, 52)
// 悬停时直接读取节点和流带累计值，区分零功耗与全无读数。
const totals = computed(() => {
  const sums = new Map<string, bigint>()
  for (const r of data.value) {
    if (r.load === null && mode.value !== 'count') continue
    for (const id of ['', r.left + '|', '|' + r.right, r.left + '|' + r.right]) {
      sums.set(id, (sums.get(id) ?? 0n) + r.value)
    }
  }
  return sums
})
function sumOf(key: FlowKey | null) {
  const id = key ? (key.left ?? '') + '|' + (key.right ?? '') : ''
  return totals.value.get(id) ?? null
}
const sum = computed(() => sumOf(picked.value))
const current = computed(() => sumOf(highlight.value))
</script>

<template>
  <section class="energy panel" :style="{'--flow-height':graph.height+'px'}">
    <header>
      <h1><Icon name="bolt" :size="19"/>能耗流向</h1>
      <button class="small" @click="$emit('history')"><Icon name="chart"/>用电统计</button>
      <div class="segmented">
        <button v-for="(text,key) in {eu:'电力',steam:'蒸汽',count:'按台数'}" :key="key"
          :aria-pressed="mode===key" @click="mode=key">{{text}}</button>
      </div>
      <input v-model="query" type="search" placeholder="搜索种类、型号或拼音" aria-label="筛选机器种类">
      <span>{{graph.right.length}} 种 · {{data.length}} 台</span>
      <small v-if="mode!=='count' && unknown" title="未加载、数据过期或未测得功耗的机器，仅计入台数">{{unknown}} 台无读数</small>
      <strong>{{mode!=='count' && unknown===data.length ? '—' : quantity(total)}} <small>{{unit}}</small></strong>
    </header>
    <div class="split">
      <section ref="analysis" class="analysis">
        <div class="caption"><b>电压等级</b><span>点节点或流带筛选</span><b>机器种类 · 跨电压合并</b></div>
        <div v-if="data.length" class="flow" @mouseleave="hovered=null">
          <svg :viewBox="'0 0 360 '+graph.height" preserveAspectRatio="none">
            <path v-for="link in graph.links" :key="link.key.left + link.key.right" :d="link.d" :fill="link.color" :stroke="link.color"
              :opacity="highlight ? matches(link.key,highlight) ? .89 : .07 : .5"
              @mouseenter="hovered=link.key" @mouseleave="hovered=null" @click="select(link.key)">
              <title>{{label(link.key)}} · {{quantity(link.value)}} {{unit}}</title>
            </path>
          </svg>
          <div v-for="(list,i) in [graph.left,graph.right]" :key="i" class="nodes" :class="{right:i}">
            <button v-for="node in list" :key="node.id" class="node" :data-node="node.name"
              :title="node.name+' · '+node.count+' 台 · '+(mode!=='count' && node.missing===node.count ? '无读数' : quantity(node.value)+' '+unit+' · '+percent(node.value))"
              :style="{top:(node.center/graph.height*100)+'%','--tone':node.color,'--size':node.size+'px'}"
              :aria-pressed="picked?.[node.side]===node.id"
              @mouseenter="hovered=node.key" @mouseleave="hovered=null" @click="select(node.key)">
              <AssetIcon v-if="i" :src="resourceIcon(node.machine,board.iconPack)" size="sm"/>
              <b>{{node.name}}</b>
              <small v-if="mode!=='count'">{{node.count}} 台</small>
              <template v-if="mode!=='count' && node.missing===node.count"><span>—</span><em>无读数</em></template>
              <template v-else><span>{{short(node.value)}}</span><em>{{percent(node.value)}}</em></template>
            </button>
          </div>
        </div>
        <div v-else class="empty">没有匹配的机器种类<button v-if="query" class="small" @click="query=''">清除搜索</button></div>
        <footer>
          <span>{{label(highlight)}}　{{current===null ? '无读数' : quantity(current)+' '+unit+' · '+percent(current)}}</span>
          <button class="small" :disabled="!picked" @click="picked=null">清除选择</button>
        </footer>
      </section>
      <aside>
        <div class="caption">
          <b>{{label(picked)}} · {{ranking.length}} 台</b><span>{{sum===null ? '无读数' : quantity(sum)+' '+unit}}</span>
          <button class="small back" @click="analysis?.scrollIntoView({block:'start'})">返回图表</button>
        </div>
        <div ref="rank" class="rank">
          <div v-if="before" aria-hidden="true" :style="{height:before+'px'}"/>
          <button v-for="r in visible" :data-row="r.m.machineId" :key="r.m.machineId" class="consumer" @click="board.choose(r.m.machineId)"
            @mouseenter="hovered=r" @mouseleave="hovered=null">
            <AssetIcon :src="resourceIcon(r.m,board.iconPack)" size="md"/>
            <span class="consumer-name" :title="machineName(r.m)">{{machineName(r.m)}}<small :class="{'fault-text':machineHasFault(r.m)}">{{r.left}} · {{stateName(machineState(r.m))}}</small></span>
            <b v-if="r.load!=null" :title="quantity(r.load)">{{short(r.load)}} <small>{{lower(r.m.energyKind)==='steam'?'mB/t':'EU/t'}}</small></b>
            <small v-else>无读数</small>
            <i v-if="mode!=='count'" :style="{width:sum ? Number(r.value)/Number(sum)*100+'%' : 0}"/>
          </button>
          <div v-if="after" aria-hidden="true" :style="{height:after+'px'}"/>
        </div>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.energy {font-size:13px;overflow:hidden}
header,h1,.caption,footer {display:flex;align-items:center;gap:10px}
header,.caption,footer {padding:10px 16px;border-bottom:1px solid var(--line)}
header {flex-wrap:wrap;gap:12px}
header input[type=search] {font-size:13px;min-width:0;width:210px}
header span {margin-left:auto;color:var(--muted)}
header strong {font:700 21px var(--font-mono);color:var(--accent);overflow-wrap:anywhere}
small,em,.caption span,footer {font:12px var(--font-mono);color:var(--muted)}
.split {display:grid;grid-template-columns:minmax(0,1fr) minmax(330px,29%)}
.analysis {scroll-margin-top:calc(var(--header-h) + 8px)}
aside {border-left:1px solid var(--line);min-width:0}
.caption,footer {justify-content:space-between;background:var(--surface-2);flex-wrap:wrap}
.flow {position:relative;height:var(--flow-height);--source:clamp(126px,15%,160px);--target:clamp(284px,31%,315px);margin:8px 12px;background:radial-gradient(var(--line) .9px,transparent 1px) 0 0/15px 15px}
.flow>svg {position:absolute;left:var(--source);width:calc(100% - var(--source) - var(--target));height:100%;overflow:visible}
.flow path {transition:opacity .14s;cursor:pointer;stroke-width:1}
.nodes {position:absolute;top:0;bottom:0;width:var(--source)}
.nodes.right {right:0;width:var(--target)}
.node {position:absolute;display:grid;grid-template-columns:minmax(0,1fr) auto;justify-items:start;gap:3px;transform:translateY(-50%);width:100%;border:1px solid transparent;background:var(--surface-2);padding:5px 9px}
.node::after {top:50%;transform:translateY(-50%);content:'';position:absolute;height:max(4px,var(--size));width:6px;background:var(--tone);right:-1px;border-radius:3px}
.node b {white-space:nowrap;font-size:14px;overflow:hidden;text-overflow:ellipsis;max-width:100%}
.node>span:not(.asset-icon) {font:12px var(--font-mono);justify-self:end}
.node em,.node small {font-size:11px;justify-self:end}
.nodes:not(.right) .node b {color:var(--tone)}
.right .node {height:27px;min-height:0;grid-template-columns:20px minmax(0,1fr) auto auto 43px;gap:4px;padding:1px 6px 1px 10px}
.right .node::after {left:-1px}
.right .node>span:not(.asset-icon) {grid-column:4}
.right .node .asset-icon {width:20px;height:21px}
.right .node b {font-size:12.5px}
.node[aria-pressed=true],.node:hover {border-color:var(--tone);background:var(--surface-3)}
.rank {max-height:calc(var(--flow-height) + 65px);overflow:auto}
.consumer {display:grid;grid-template-columns:32px minmax(0,1fr) auto;text-align:left;background:transparent;width:100%;position:relative;padding:7px 12px;border:0;border-bottom:1px solid var(--line);border-radius:0}
.consumer-name {overflow:hidden;text-overflow:ellipsis;white-space:nowrap;min-width:0}
.consumer .asset-icon {width:28px;height:28px}
.consumer-name small {display:block;margin-top:2px}
.consumer b {font:13px var(--font-mono)}
.consumer i {position:absolute;bottom:0;left:0;background:var(--accent);height:2px}
footer {border-bottom:none;border-top:1px solid var(--line)}
.back {display:none}
@media(max-width:960px){
  .split {display:block}
  .back {display:inline-flex}
  .caption,header,footer {padding:8px}
  .caption span {font-size:11px}
  header {gap:6px}
  header input[type=search] {width:100%}
  header span {margin-left:0;margin-right:auto}
}
@media(max-width:600px){
  .flow {--source:67px;--target:155px;margin:4px;height:calc(var(--flow-height) * 1.18)}
  .node {padding:4px 7px;grid-template-columns:1fr}
  .node b {font-size:12px}
  .node em,.node small,.right .node .asset-icon,.analysis .caption span {display:none}
  .node>span:not(.asset-icon) {font-size:11px;justify-self:start}
  .right .node {grid-template-columns:minmax(0,1fr) auto;height:32px}
  .right .node b {font-size:12px}
  .right .node>span:not(.asset-icon) {grid-column:2}
  .node::after {height:max(3px,calc(var(--size) * 1.18))}
}
</style>
