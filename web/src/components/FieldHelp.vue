<script setup lang="ts">
import { computed, ref, useId } from 'vue'

defineProps<{ label: string }>()

const id = useId()
const hovered = ref(false)
const opened = ref(false)
const dismissed = ref(false)
const visible = computed(() => opened.value || (hovered.value && !dismissed.value))

function enter(event: PointerEvent) {
  hovered.value = event.pointerType === 'mouse'
  dismissed.value = false
}

function close() {
  opened.value = false
  dismissed.value = true
}

function toggle() {
  if (opened.value) close()
  else opened.value = true
}
</script>

<template>
  <span class="field-help" @pointerenter="enter" @pointerleave="hovered = false">
    <button
      type="button"
      class="field-help-trigger"
      :aria-label="label"
      :aria-describedby="id"
      @click="toggle"
      @blur="close"
      @keydown.esc.stop="close"
    >?</button>
    <span v-show="visible" :id="id" class="field-help-tooltip" role="tooltip"><slot /></span>
  </span>
</template>

<style scoped>
.field-help {
  position: relative;
  display: inline-flex;
  color: var(--muted);
}

.field-help-trigger {
  width: 22px;
  min-height: 22px;
  padding: 0;
  border-radius: 50%;
  color: var(--muted);
  font-size: 12px;
}

.field-help-tooltip {
  position: absolute;
  z-index: 10;
  top: 100%;
  left: 0;
  width: min(232px, 57vw);
  padding: 8px 10px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  background: var(--surface-3);
  box-shadow: var(--shadow-md);
  color: var(--text);
  font-size: 12px;
  font-weight: 400;
  line-height: 1.5;
}
</style>
