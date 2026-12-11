<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, useId } from 'vue'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  label?: string
  groupLabel: string
  menuLabel: string
  panelLabel: string
  menuWidth: number
  accent?: boolean
  busy?: boolean
  menuDisabled?: boolean
}>()
const emit = defineEmits<{ action: []; open: [] }>()

const control = ref<HTMLElement>()
const caret = ref<HTMLButtonElement>()
const panel = ref<HTMLElement>()
const expanded = ref(false)
const panelId = useId()

function positionPanel() {
  const menu = panel.value
  const trigger = control.value
  if (!menu?.matches(':popover-open') || !trigger) return
  const anchor = trigger.getBoundingClientRect()
  const pane = trigger.closest('.detail-pane')?.getBoundingClientRect()
  const visibleTop = Math.max(0, pane?.top ?? 0)
  const visibleBottom = Math.min(window.innerHeight, pane?.bottom ?? Infinity)
  if (anchor.bottom <= visibleTop || anchor.top >= visibleBottom) {
    close()
    return
  }
  const gap = 6
  const leftEdge = Math.max(0, pane?.left ?? 0) + gap
  const rightEdge = Math.min(document.documentElement.clientWidth, pane?.right ?? Infinity) - gap
  const width = Math.min(props.menuWidth, rightEdge - leftEdge)
  const above = anchor.top - 2 * gap
  const below = window.innerHeight - anchor.bottom - 2 * gap
  menu.style.width = `${width}px`
  menu.style.left = `${Math.max(leftEdge, Math.min(anchor.left, rightEdge - width))}px`
  const flip = menu.scrollHeight + 2 > below && above > below
  menu.style.maxHeight = `${Math.max(0, flip ? above : below)}px`
  menu.style.top = flip ? 'auto' : `${anchor.bottom + gap}px`
  menu.style.bottom = flip ? `${window.innerHeight - anchor.top + gap}px` : 'auto'
}

async function focusPanel(selector = 'button') {
  await nextTick()
  positionPanel()
  panel.value?.querySelector<HTMLElement>(selector)?.focus({ preventScroll: true })
}

function open() {
  if (props.menuDisabled || panel.value?.matches(':popover-open')) return
  emit('open')
  panel.value?.showPopover()
  positionPanel()
  void focusPanel()
}

function close(restoreFocus = false) {
  if (!panel.value?.matches(':popover-open')) return
  panel.value.hidePopover()
  if (restoreFocus) caret.value?.focus({ preventScroll: true })
}

function syncExpanded() {
  expanded.value = panel.value?.matches(':popover-open') ?? false
  if (expanded.value) {
    window.addEventListener('resize', positionPanel)
    window.addEventListener('scroll', positionPanel, true)
  } else stopPositioning()
}

function stopPositioning() {
  window.removeEventListener('resize', positionPanel)
  window.removeEventListener('scroll', positionPanel, true)
}

function leave(event: FocusEvent) {
  if (event.relatedTarget && !control.value?.contains(event.relatedTarget as Node)) close()
}

function escape(event: KeyboardEvent) {
  if (!expanded.value) return
  event.stopPropagation()
  event.preventDefault()
  close(true)
}

onBeforeUnmount(stopPositioning)
defineExpose({ close, focusPanel })
</script>

<template>
  <div ref="control" class="split-action" role="group" :aria-label="groupLabel" @focusout="leave" @keydown.esc="escape">
    <button
      type="button"
      class="small split-action-primary"
      :class="{ primary: accent }"
      :aria-label="label"
      :data-icon-tooltip="label"
      :aria-disabled="busy || undefined"
      :aria-busy="busy || undefined"
      @click="!busy && emit('action')"
    >
      <slot name="primary" />
    </button>
    <button
      ref="caret"
      type="button"
      class="small split-action-caret"
      :class="{ primary: accent }"
      :aria-label="menuLabel"
      :data-icon-tooltip="menuLabel"
      :aria-controls="panelId"
      :aria-expanded="expanded"
      :aria-disabled="menuDisabled || undefined"
      :popovertarget="panelId"
      @click.prevent="panel?.matches(':popover-open') ? close(true) : open()"
      @keydown.down.prevent="open()"
    >
      <UiIcon name="chevron-down" :size="12" />
    </button>
    <div :id="panelId" ref="panel" class="split-action-panel" popover="auto" role="group" :aria-label="panelLabel" @toggle="syncExpanded">
      <slot :close="close" />
    </div>
  </div>
</template>

<style scoped>
.split-action {
  display: inline-flex;
  flex: none;
}

.split-action > button {
  min-height: 32px;
}

.split-action > button[aria-disabled=true] {
  opacity: 0.65;
  cursor: wait;
}

.split-action > button:focus-visible {
  z-index: 1;
}

.split-action-primary {
  border-start-end-radius: 0;
  border-end-end-radius: 0;
}

.split-action-primary[data-icon-tooltip] {
  width: 34px;
  padding: 0;
}

.split-action-caret {
  width: 28px;
  padding: 0;
  border-start-start-radius: 0;
  border-end-start-radius: 0;
  margin-inline-start: -1px;
}

.split-action-caret.primary {
  border-inline-start-color: color-mix(in srgb, currentColor 25%, transparent);
}

.split-action-panel {
  position: fixed;
  inset: auto;
  margin: 0;
  overflow: auto;
  padding: 6px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  background: var(--surface-3);
  color: var(--text);
  box-shadow: var(--shadow-md);
}

.split-action-panel:popover-open {
  display: grid;
  gap: 2px;
}

.split-action-panel :slotted(.split-action-option) {
  width: 100%;
  justify-content: flex-start;
}
</style>
