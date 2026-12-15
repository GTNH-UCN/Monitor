<script lang="ts">
// 全部机器复用分词器，避免刷新大型列表时重复创建。
const segments = new Intl.Segmenter('zh', {granularity:'grapheme'})
</script>

<script setup lang="ts">
import {computed} from 'vue'
import {machineNameParts} from '../display'
import type {Machine} from '../api'

const props = defineProps<{machine: Machine}>()
const parts = computed<ReturnType<typeof machineNameParts>>(previous => {
  const next = machineNameParts(props.machine)
  return previous?.primary === next.primary && previous.original === next.original ? previous : next
})
const names = computed(() => [parts.value.primary, parts.value.original].filter(Boolean).map(name => {
  const chars = Array.from(segments.segment(name), s => s.segment)
  // 优先保留完整设备编号，普通名称则留出最后两个字。
  const suffix = name.match(/[A-Za-z]{0,2}[-_#]?\d{1,5}[号台线]?$/)?.[0]
  const length = suffix?.length ?? 2
  return {head:chars.slice(0,-length).join(''), tail:chars.slice(-length).join(''), short:chars.length<=4}
}))
</script>

<template>
  <strong class="fleet-name" :class="{'short-alias':names[0].short}">
    <span v-for="(name,i) in names" :key="i" :class="i?'original':'primary'">
      <span v-if="name.head" class="name-head">{{name.head}}</span><span>{{name.tail}}</span>
    </span>
  </strong>
</template>

<style scoped>
.fleet-name {container-type:inline-size;display:flex;align-items:baseline;gap:.45em;min-width:0;color:var(--text);font-weight:620;line-height:1.35}
.primary,.original {display:flex;min-width:0;white-space:nowrap}
.original {color:var(--muted);font-weight:450;font-size:.92em;flex-shrink:2}
.name-head {min-width:0;overflow:hidden;text-overflow:ellipsis}
.fleet-name>span>span:last-child {flex:none;max-width:100%;overflow:hidden;}
@container (max-width: 225px) {
  .fleet-name:not(.short-alias) .original {display:none}
  .short-alias .primary {flex-shrink:0}
}
@container (max-width: 85px) {
  .fleet-name .original {display:none}
}
.full-names .fleet-name {display:block;overflow-wrap:anywhere}
.full-names .fleet-name>span:is(.primary,.original) {display:block;white-space:normal}
.full-names .fleet-name>span>span {display:inline}
.full-names .fleet-name>span>span:last-child {white-space:nowrap}
</style>
