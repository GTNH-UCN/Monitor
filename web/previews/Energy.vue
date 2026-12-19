<script setup>
import { computed, ref, watch } from 'vue'
import { machineName, machineState, machineHasFault, stateName, resourceIcon, quantity, matchesSearchText } from '../src/display'
import Icon from '../src/components/UiIcon.vue'

const props = defineProps(['board'])
const mode = ref('eu')
const query = ref('')
const picked = ref(null)
const hovered = ref(null)
const rank = ref()
const analysis = ref()
const unit = computed(() => ({eu:'EU/t', steam:'mB/t', count:'台'})[mode.value])
const data = computed(() => {
  const text = query.value.trim()
  const matches = new Map()
  const rows = []
  for (const m of props.board.machines) {
    if (mode.value !== 'count' && m.energyKind.toLowerCase() !== mode.value) continue
    // 按跨电压的机器种类归并，别名、分组和具体型号均不参与。
    const type = m.machineType
    if (text) {
      if (!matches.has(type)) matches.set(type, matchesSearchText(type, text))
      if (!matches.get(type)) continue
    }
    rows.push({
      m, left:props.board.voltage(m), right:type,
      value:mode.value === 'count' ? 1 : Number(m.energyPerTick ?? 0),
    })
  }
  return rows
})
const total = computed(() => data.value.reduce((sum,r) => sum+r.value,0))
const percent = n => total.value ? (n*100/total.value).toFixed(1)+'%' : '—'
const colors = ['--accent','--eu','--good','--steam','--fault','--muted']

function aggregate(side) {
  const nodes = new Map()
  for (const row of data.value) {
    const name = row[side]
    if (!nodes.has(name)) nodes.set(name, {
      side, name, value:0, count:0, key:{[side]:name}, icon:resourceIcon(row.m,props.board.iconPack),
    })
    const node = nodes.get(name)
    node.value += row.value
    node.count++
  }
  return [...nodes.values()].sort((a,b) => b.value-a.value || a.name.localeCompare(b.name,'zh-CN'))
}

const graph = computed(() => {
  const left = aggregate('left')
  const right = aggregate('right')
  const height = Math.max(390, left.length*56, right.length*32)
  const paths = new Map(left.map(node => [node.name,new Map()]))
  for (const row of data.value) {
    const band = paths.get(row.left)
    band.set(row.right,(band.get(row.right) ?? 0) + row.value)
  }

  // 最小行高保证小负载与零功耗机型仍可点选；二分求得两端都容得下的统一流带比例。
  const rowHeight = (node,scale) => Math.max(node.side === 'left' ? 52 : 29, node.value*scale+6)
  let scale = 0, upper = total.value ? height*.62/total.value : 0
  for (let i=0; i<16; i++) {
    const trial = (scale+upper)/2
    if ([left,right].every(list => list.reduce((sum,n) => sum + rowHeight(n,trial),0) <= height)) scale = trial
    else upper = trial
  }
  for (const list of [left,right]) {
    const extra = (height-list.reduce((sum,n) => sum+rowHeight(n,scale),0)) / (list.length || 1)
    let start = 0
    for (const [i,n] of list.entries()) {
      n.color = 'var('+colors[i%colors.length]+')'
      const space = rowHeight(n,scale)+extra
      n.size = n.value*scale
      n.center = start+space/2
      n.offset = n.center-n.size/2
      start += space
    }
  }
  const links = []
  for (const l of left) for (const r of right) {
    const value = paths.get(l.name).get(r.name)
    if (!value) continue
    const width=value*scale, y=l.offset, z=r.offset
    links.push({value, color:l.color, key:{left:l.name,right:r.name},
      d:`M0 ${y} C180 ${y} 180 ${z} 360 ${z} v${width} C180 ${z+width} 180 ${y+width} 0 ${y+width} Z`})
    l.offset += width
    r.offset += width
  }
  return {left,right,height,links}
})

function matches(row,key) {
  return !key || ((!key.left || key.left===row.left) && (!key.right || key.right===row.right))
}
function select(key) {
  hovered.value = null
  picked.value = picked.value && matches(key,picked.value) && matches(picked.value,key) ? null : key
  if (rank.value) rank.value.scrollTop = 0
}
const highlight = computed(() => hovered.value ?? picked.value)
const label = key => [key?.left,key?.right].filter(Boolean).join(' → ') || '全部'
watch([mode,query],() => { picked.value=null; hovered.value=null })
watch(data,rows => {
  if (!rows.some(row => matches(row,picked.value))) picked.value=null
  if (!rows.some(row => matches(row,hovered.value))) hovered.value=null
})
const ranking = computed(() => data.value.filter(r => matches(r,picked.value)).sort((a,b) => b.value-a.value))
const sum = computed(() => ranking.value.reduce((n,r) => n+r.value,0))
const current = computed(() => data.value.reduce((n,r) => n+(matches(r,highlight.value)?r.value:0),0))
</script>

<template>
  <section class="energy panel" :style="{'--flow-height':graph.height+'px'}">
    <header>
      <h1><Icon name="bolt" :size="19"/>能耗流向</h1>
      <div class="segmented">
        <button v-for="(text,key) in {eu:'电力',steam:'蒸汽',count:'按台数'}" :key="key"
          :aria-pressed="mode===key" @click="mode=key">{{text}}</button>
      </div>
      <input v-model="query" type="search" placeholder="搜索机器种类或拼音" aria-label="筛选机器种类">
      <span>{{graph.right.length}} 种 · {{data.length}} 台</span>
      <strong>{{quantity(total)}} <small>{{unit}}</small></strong>
    </header>
    <div class="split">
      <section ref="analysis" class="analysis">
        <div class="caption"><b>电压等级</b><span>点节点或流带筛选</span><b>机器种类 · 跨电压合并</b></div>
        <div v-if="data.length" class="flow" @mouseleave="hovered=null">
          <svg :viewBox="'0 0 360 '+graph.height" preserveAspectRatio="none">
            <path v-for="link in graph.links" :key="label(link.key)" :d="link.d" :fill="link.color" :stroke="link.color"
              :opacity="highlight ? matches(link.key,highlight) ? .89 : .07 : .5"
              @mouseenter="hovered=link.key" @mouseleave="hovered=null" @click="select(link.key)">
              <title>{{label(link.key)}} · {{quantity(link.value)}} {{unit}}</title>
            </path>
          </svg>
          <div v-for="(list,i) in [graph.left,graph.right]" :key="i" class="nodes" :class="{right:i}">
            <button v-for="node in list" :key="node.name" class="node" :data-node="node.name"
              :title="node.name+' · '+node.count+' 台 · '+quantity(node.value)+' '+unit+' · '+percent(node.value)"
              :style="{top:(node.center/graph.height*100)+'%','--tone':node.color,'--size':node.size+'px'}"
              :aria-pressed="picked?.[node.side]===node.name"
              @mouseenter="hovered=node.key" @mouseleave="hovered=null" @click="select(node.key)">
              <img v-if="i" :src="node.icon" alt="">
              <b>{{node.name}}</b>
              <small v-if="mode!=='count'">{{node.count}} 台</small>
              <span>{{quantity(node.value)}}</span><em>{{percent(node.value)}}</em>
            </button>
          </div>
        </div>
        <div v-else class="empty">没有匹配的机器种类<button v-if="query" class="small" @click="query=''">清除搜索</button></div>
        <footer>
          <span>{{label(highlight)}}　{{quantity(current)}} {{unit}} · {{percent(current)}}</span>
          <button class="small" :disabled="!picked" @click="picked=null">清除选择</button>
        </footer>
      </section>
      <aside>
        <div class="caption">
          <b>{{label(picked)}} · {{ranking.length}} 台</b><span>{{quantity(sum)}} {{unit}}</span>
          <button class="small back" @click="analysis.scrollIntoView({block:'start'})">返回图表</button>
        </div>
        <div ref="rank" class="rank">
          <button v-for="r in ranking" :key="r.m.machineId" class="consumer" @click="board.choose(r.m.machineId)"
            @mouseenter="hovered=r" @mouseleave="hovered=null">
            <img :src="resourceIcon(r.m,board.iconPack)" alt="">
            <span>{{machineName(r.m)}}<small :class="{'fault-text':machineHasFault(r.m)}">{{r.left}} · {{stateName(machineState(r.m))}}</small></span>
            <b>{{quantity(r.m.energyPerTick)}} <small>{{r.m.energyKind.toLowerCase()==='steam'?'mB/t':'EU/t'}}</small></b>
            <i v-if="mode!=='count'" :style="{width:sum ? r.value/sum*100+'%' : 0}"/>
          </button>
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
header strong {font:700 21px var(--font-mono);color:var(--accent)}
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
.node {position:absolute;display:grid;grid-template-columns:1fr auto;justify-items:start;gap:3px;transform:translateY(-50%);width:100%;border:1px solid transparent;background:var(--surface-2);padding:5px 9px}
.node::after {top:50%;transform:translateY(-50%);content:'';position:absolute;height:max(4px,var(--size));width:6px;background:var(--tone);right:-1px;border-radius:3px}
.node b {font-size:14px;overflow:hidden;text-overflow:ellipsis;max-width:100%}
.node span {font:12px var(--font-mono);justify-self:end}
.node em,.node small {font-size:11px;justify-self:end}
.nodes:not(.right) .node b {color:var(--tone)}
.right .node {height:27px;min-height:0;grid-template-columns:20px minmax(0,1fr) 36px 56px 43px;gap:4px;padding:1px 6px 1px 10px}
.right .node::after {left:-1px}
.right .node span {grid-column:4}
.right .node img {width:20px;height:21px}
.right .node b {font-size:12.5px}
.node[aria-pressed=true],.node:hover {border-color:var(--tone);background:var(--surface-3)}
.rank {max-height:calc(var(--flow-height) + 65px);overflow:auto}
.consumer {display:grid;grid-template-columns:32px minmax(0,1fr) auto;text-align:left;background:transparent;width:100%;position:relative;padding:7px 12px;border:0;border-bottom:1px solid var(--line);border-radius:0}
.consumer span {overflow:hidden;text-overflow:ellipsis}
.consumer img {width:28px}
.consumer span small {display:block;margin-top:2px}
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
  .node em,.node small,.right .node img,.analysis .caption span {display:none}
  .node span {font-size:11px;justify-self:start}
  .right .node {grid-template-columns:minmax(0,1fr) auto;height:32px}
  .right .node b {font-size:12px}
  .right .node span {grid-column:2}
  .node::after {height:max(3px,calc(var(--size) * 1.18))}
}
</style>
