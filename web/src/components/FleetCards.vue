<script setup lang="ts">
import {ref, onBeforeUnmount, nextTick} from 'vue'
import MachineCard from './MachineCard.vue'
import FleetName from './FleetName.vue'
import UiIcon from './UiIcon.vue'
import {currentConsumption, machineNameParts, machineName, machineState, stateName, progressPercent, machineHasFault, faultKindName, quantity, resourceIcon, dimensionName} from '../display'

import type {Machine} from '../api'
import type {FleetBoard} from './FleetWindow.vue'
import AssetIcon from './AssetIcon.vue'

const props = defineProps<{rows:Machine[],board:FleetBoard,before?:number,after?:number}>()
const hint = ref<ReturnType<typeof machineNameParts> | null>(null)
const bubble = ref<HTMLElement | null>(null)
let timer:number | undefined
function dismiss() {
  clearTimeout(timer)
  hint.value = null
  window.removeEventListener('scroll',dismiss,true)
  window.removeEventListener('resize',dismiss)
  window.removeEventListener('keydown',dismiss)
}
onBeforeUnmount(dismiss)
function reveal(event:PointerEvent | FocusEvent, m:Machine) {
  dismiss()
  if (props.board.fullNames || ('pointerType' in event && event.pointerType === 'touch') || !(event.target instanceof Element) || !(event.currentTarget instanceof Element)) return
  const keyboard = event.type === 'focusin'
  if (keyboard && !event.target.matches(':focus-visible')) return
  const label = event.currentTarget.querySelector<HTMLElement>('.fleet-name')
  if (!label) return
  if (!keyboard && !label.contains(event.target)) return
  window.addEventListener('scroll',dismiss,true)
  window.addEventListener('resize',dismiss)
  window.addEventListener('keydown',dismiss)
  timer = setTimeout(async () => {
    if (!label.isConnected || !Array.from(label.querySelectorAll('span')).some(el =>
      !el.offsetHeight || el.scrollWidth > el.clientWidth)) return dismiss()
    hint.value = machineNameParts(m)
    await nextTick()
    const el = bubble.value
    if (!el) return
    const rect = label.getBoundingClientRect()
    el.style.left = Math.max(8, Math.min(rect.left, innerWidth-el.offsetWidth-12))+'px'
    el.style.top = (rect.bottom+el.offsetHeight+12 < innerHeight ? rect.bottom+6 : Math.max(6,rect.top-el.offsetHeight-6))+'px'
  }, keyboard ? 0 : 280)
}
function power(m: Machine) {
  const value = currentConsumption(m)
  if (value == null) return '—'
  const unit = m.energyKind === 'EU' ? ' EU/t' : m.energyKind === 'STEAM' ? ' mB/t' : ''
  return quantity(value) + unit
}
function progress(m:Machine) {
  return m.availability === 'LOADED' ? progressPercent(m) : null
}
function checkBox(id: string, event: MouseEvent) {
  const input = event.currentTarget as HTMLInputElement
  props.board.check(id, event.shiftKey)
  // Shift 重选已勾选项时集合不会变化，Vue 也不会重新写入原生 checked。
  input.checked = props.board.checked.has(id)
}
function select(id:string, event:MouseEvent) {
  dismiss()
  if (props.board.multi || event.ctrlKey || event.metaKey || event.shiftKey) {
    props.board.check(id, event.shiftKey)
  } else {
    props.board.choose(id)
  }
}
</script>

<template>
  <div class="machine-collection" :data-layout="board.density" :class="{'full-names':board.fullNames,compact:board.compact,selecting:board.multi}">
    <div v-if="board.compact && board.density==='list' && !board.grouped" class="dense caption">
      <span/><span>机器名称</span><span>电压</span><span class="group">分组</span><span class="dim">维度</span>
      <span class="recipe">配方产物</span><span class="watts">当前功耗</span><span class="state">状态</span><span class="pct">{{board.distance?'距离':'进度'}}</span>
    </div>
    <div v-if="before" class="spacer" aria-hidden="true" :style="{height:before+'px'}"/>
    <div v-for="m in rows" :key="m.machineId" class="fleet-entry"
      :data-id="m.machineId" :class="{marked:board.multi && board.checked.has(m.machineId)}"
      @pointerover="reveal($event,m)" @pointerleave="dismiss" @focusin="reveal($event,m)" @focusout="dismiss">
      <label v-if="board.multi" class="check">
        <input type="checkbox" :disabled="m.availability === 'REMOVED' && !board.checked.has(m.machineId)" :aria-label="'选择 '+machineName(m)" :checked="board.checked.has(m.machineId)" @click="checkBox(m.machineId, $event)">
      </label>
      <MachineCard v-if="!board.compact" :machine="m" :selected="board.selected===m.machineId"
        :favorite="board.favorites.has(m.machineId)" :layout="board.density" :icon-pack="board.iconPack"
        :group-name="board.groups.get(String(m.groupId))" :hidden-reason="board.hidden(m)" :distance="board.distance?.(m)"
        @select="select" @toggle-favorite="board.favorite"/>
      <article v-else class="dense-wrap" :data-machine-id="m.machineId">
        <button class="dense" :class="{alarm:machineHasFault(m)}" :data-state="machineState(m)"
          :aria-label="[machineName(m),dimensionName(m.dimension),board.groups.get(String(m.groupId)),m.recipeSummary,faultKindName(m.faultKind) || stateName(machineState(m))].filter(Boolean).join(' · ')"
          :aria-pressed="board.selected===m.machineId" @click="select(m.machineId, $event)">
          <AssetIcon :src="resourceIcon(m,board.iconPack)" size="sm" fallback="machine"/>
          <FleetName :machine="m"/>
          <span class="level">{{board.voltage(m)}}</span>
          <span class="group">{{board.groups.get(String(m.groupId)) || '—'}}</span>
          <span class="dim">{{dimensionName(m.dimension)}}</span>
          <span class="recipe">{{board.hidden(m) || m.recipeSummary || '—'}}</span>
          <span class="watts">{{power(m)}}</span>
          <span class="state">{{faultKindName(m.faultKind) || stateName(machineState(m))}}</span>
          <span class="pct">
            <span v-if="progress(m)!=null && !board.distance" class="track"><span :style="{width:progress(m)+'%'}"/></span>
            {{board.distance ? board.distance(m)?.toFixed(1)+' 格' : progress(m)==null?'—':progress(m)+'%'}}</span>
          <i v-if="progress(m)!=null" :style="{width:progress(m)+'%'}"/>
        </button>
        <button class="favorite-btn" :aria-label="(board.favorites.has(m.machineId)?'取消收藏 ':'收藏 ')+machineName(m)" :aria-pressed="board.favorites.has(m.machineId)"
          @click="board.favorite(m.machineId)"><UiIcon :name="board.favorites.has(m.machineId)?'star-fill':'star'" :size="13"/></button>
      </article>
    </div>
    <div v-if="after" class="spacer" aria-hidden="true" :style="{height:after+'px'}"/>
  </div>
  <Teleport defer to=".app">
    <div v-if="hint" ref="bubble" class="name-hint" role="tooltip">
      <strong>{{hint.primary}}</strong>
      <div v-if="hint.original">原名 · {{hint.original}}</div>
    </div>
  </Teleport>
</template>

<style scoped>
.spacer {grid-column:1/-1}
.fleet-entry {display:grid;position:relative;min-width:0}
.selecting .fleet-entry {grid-template-columns:24px minmax(0,1fr)}
.check {display:grid;place-items:center;cursor:pointer;background:var(--well)}
.check input {accent-color:var(--accent);width:15px;height:15px}
.marked {outline:1px solid var(--accent-border);background:var(--active)}
.marked .check {background:var(--active)}
.dense-wrap {position:relative;min-width:0;display:grid}
.dense {position:relative;isolation:isolate;--signal:var(--muted);display:grid;align-items:center;text-align:left;gap:6px;width:100%;overflow:hidden;min-width:0;padding:3px 31px 3px 7px;font-size:12px;color:var(--muted);border:1px solid transparent;border-radius:0;background:transparent;min-height:34px}
.dense[data-state=running] {--signal:var(--good)}
.dense[data-state=blocked] {--signal:var(--accent)}
.dense.alarm {--signal:var(--fault)}
.dense[aria-pressed=true] {background:var(--active);border-color:var(--accent-border)}
.dense .asset-icon {width:21px;height:21px}
.dense .fleet-name,.dense span {overflow:hidden;text-overflow:ellipsis;min-width:0}
.dense .fleet-name {color:var(--text);font-size:13px}
.dense i {position:absolute;bottom:0;left:0;height:2px;background:var(--signal);opacity:.6;z-index:-1}
.state {color:var(--signal)}
.pct,.watts {text-align:right;font:11px var(--font-mono)}
.dense-wrap .favorite-btn {right:2px;top:50%;transform:translateY(-50%)}
.machine-collection.compact[data-layout=list] {container-type:inline-size;grid-template-columns:minmax(0,1fr)}
[data-layout=list] .dense {grid-template-columns:21px minmax(105px,1.6fr) 50px minmax(95px,.9fr) 90px 62px 1fr 105px minmax(98px,1fr);gap:10px}
[data-layout=list] .state {grid-area:1/4}
[data-layout=list] .dense:not(.caption) .state::before {content:"";display:inline-block;width:6px;height:6px;border-radius:50%;background:var(--signal);margin-right:6px;vertical-align:2px}
[data-layout=list] .pct {display:flex;gap:6px;align-items:center;justify-content:flex-end}
.track {background:var(--surface-3);height:5px;border-radius:5px;flex:1}
.track span {background:var(--signal);height:100%;display:block}
@container (min-width:880px) {
  [data-layout=list] .dense i {display:none}
  [data-layout=list] .dense {font-size:13px}
  [data-layout=list] .watts {padding-right:12px}
  [data-layout=list] .dense.alarm {background:var(--fault-soft)}
  [data-layout=list] .dense[aria-pressed=true] {background:var(--active)}
}
@container (max-width:879px) {
  [data-layout=list] .dense {grid-template-columns:21px minmax(95px,2fr) 37px 82px 1fr 1fr 100px 46px;gap:6px}
  [data-layout=list] .dim {display:none}
}
@container (max-width:879px) {.track {display:none}}
[data-layout=list] .fleet-entry {border-bottom:1px solid var(--line)}
@container (max-width:710px) {
  [data-layout=list] .dense {grid-template-columns:21px minmax(85px,2fr) 34px 66px 1fr 43px}
  [data-layout=list] .dense:not(.caption) .state::before {display:none}
  [data-layout=list] :is(.watts,.group) {display:none}
}
@container (max-width:460px) {
  [data-layout=list] .dense {grid-template-columns:21px minmax(70px,1fr) 29px 56px 39px;gap:3px}
  [data-layout=list] .recipe {display:none}
}
.machine-collection.compact[data-layout=grid] {grid-template-columns:repeat(auto-fill,minmax(min(182px,100%),1fr));gap:5px}
.machine-collection.compact.selecting[data-layout=grid] {grid-template-columns:repeat(auto-fill,minmax(min(204px,100%),1fr))}
[data-layout=grid] .dense {grid-template-columns:20px minmax(0,1fr) auto auto;grid-template-rows:minmax(22px,auto) 19px;gap:2px 5px;border-radius:var(--radius-xs);background:var(--surface-2);border-color:var(--line);padding:5px 27px 5px 6px}
[data-layout=grid] .dense[aria-pressed=true] {background:var(--active);border-color:var(--accent-border)}
[data-layout=grid] .dense:hover {border-color:var(--line-strong)}
[data-layout=grid] .fleet-name {grid-column:2/-1}
[data-layout=grid] .level {grid-area:2/3;font:11px var(--font-mono)}
[data-layout=grid] .state {grid-area:2/1/3/3;font-size:11px}
[data-layout=grid] :is(.recipe,.group,.watts,.dim,.track) {display:none}
@media(max-width:540px){
  .machine-collection.compact.selecting[data-layout=grid],
  .machine-collection.compact[data-layout=grid] {grid-template-columns:repeat(2,minmax(0,1fr));padding:4px}
  [data-layout=grid] .dense {padding-inline:4px 25px;column-gap:3px}
  [data-layout=grid] .dense .fleet-name {font-size:12px}
  [data-layout=grid] .dense .asset-icon {width:17px;height:17px}
  [data-layout=grid] .dense {grid-template-columns:17px minmax(0,1fr) auto auto}
  [data-layout=grid] .dense-wrap .favorite-btn {right:0;width:24px}
}
.dense.caption {position:sticky;top:45px;z-index:3;min-height:28px;background:var(--surface-3);font-size:11px;color:var(--muted)}
.selecting .dense.caption {margin-left:24px;width:calc(100% - 24px);position:static}
@media(max-width:820px) {.dense.caption {position:static}}
.name-hint {position:fixed;pointer-events:none;z-index:1000;max-width:min(380px,calc(100vw - 24px));padding:9px 13px;border:1px solid var(--accent-border);border-radius:var(--radius-xs);background:var(--panel);box-shadow:0 6px 20px #0004;color:var(--text);font-size:14px;line-height:1.55;overflow-wrap:anywhere}
.name-hint div {color:var(--muted);font-size:13px}
</style>
