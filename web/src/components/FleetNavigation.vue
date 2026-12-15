<script setup lang="ts">
import {computed, onMounted, onBeforeUnmount} from 'vue'
import Icon from './UiIcon.vue'
import {machineHasFault} from '../display'

import type {Machine} from '../api'

const props = defineProps<{machines:Machine[], selectedId:string, open:(id:string)=>void}>()
const index = computed(()=>props.machines.findIndex(m=>m.machineId===props.selectedId))
const faults = computed(()=>props.machines.filter(machineHasFault))
function jump(m:Machine | undefined) {
  if (!m) return
  props.open(m.machineId)
}
function move(step:number) {
  const list = props.machines
  if (!list.length) return
  const start = index.value < 0 && step < 0 ? 0 : index.value
  jump(list[(start+step+list.length)%list.length])
}
function nextFault() {
  if (!faults.value.length) return
  const pos = faults.value.findIndex(m=>m.machineId===props.selectedId)
  jump(faults.value[(pos+1)%faults.value.length])
}
function onKey(event:KeyboardEvent) {
  if (event.defaultPrevented || event.altKey || event.metaKey || event.ctrlKey || event.isComposing ||
      event.target instanceof Element && event.target.closest('input,textarea,select,[contenteditable=true],[role=combobox],dialog') ||
      document.querySelector('dialog[open],[role=dialog],[aria-haspopup][aria-expanded=true],.sselect.open')) return
  if (event.key==='j' || event.key==='k') {
    event.preventDefault()
    move(event.key==='j'?1:-1)
  }
}
onMounted(()=>window.addEventListener('keydown', onKey))
onBeforeUnmount(()=>window.removeEventListener('keydown', onKey))

</script>

<template>
  <div class="shortcuts">
    <button class="small" :disabled="!machines.length" aria-label="上一台机器" title="上一台 (K)" @click="move(-1)"><Icon name="chevron-left"/></button>
    <span class="mono">{{index<0?'–':index+1}} / {{machines.length}}</span>
    <button class="small" :disabled="!machines.length" aria-label="下一台机器" title="下一台 (J)" @click="move(1)"><Icon name="chevron-right"/></button>
    <button class="small jump-fault" :disabled="!faults.length" @click="nextFault"><Icon name="alert"/>下一故障 · {{faults.length}}</button>
  </div>
</template>
