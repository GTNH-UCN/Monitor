<script setup lang="ts">
export type TimeRange = [from: number, to: number]

const presets = [
  { label: '近 1 小时', hours: 1 },
  { label: '近 24 小时', hours: 24 },
  { label: '7 天', hours: 168 },
  { label: '30 天', hours: 720 },
]

defineProps<{
  appliedRange: number | TimeRange
  editingRange: boolean
  customFrom: string
  customTo: string
  draftRange: TimeRange | null
  compact?: boolean
}>()

defineEmits<{
  apply: [next: number | TimeRange | null]
  'update:editingRange': [value: boolean]
  'update:customFrom': [value: string]
  'update:customTo': [value: string]
}>()
</script>

<template>
  <div class="range-bar" :class="{ compact }">
    <span v-if="!compact" class="label">历史范围</span>
    <div class="segmented" role="group" aria-label="历史范围">
      <button
        v-for="preset in presets"
        :key="preset.hours"
        type="button"
        :aria-pressed="appliedRange === preset.hours"
        @click="$emit('apply', preset.hours)"
      >
        {{ preset.label }}
      </button>
      <button
        type="button"
        :aria-pressed="typeof appliedRange !== 'number'"
        :aria-expanded="editingRange"
        @click="$emit('update:editingRange', !editingRange)"
      >
        自定义
      </button>
    </div>
    <div v-if="editingRange" class="range-custom-inputs">
      <input
        :value="customFrom"
        type="datetime-local"
        aria-label="开始时间"
        @input="$emit('update:customFrom', ($event.target as HTMLInputElement).value)"
      >
      <span class="subtle">至</span>
      <input
        :value="customTo"
        type="datetime-local"
        aria-label="结束时间"
        @input="$emit('update:customTo', ($event.target as HTMLInputElement).value)"
      >
      <button type="button" class="small primary" :disabled="!draftRange" @click="$emit('apply', draftRange)">应用</button>
    </div>
  </div>
</template>
