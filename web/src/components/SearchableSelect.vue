<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { matchesSearchText } from '../display'
import UiIcon from './UiIcon.vue'

export interface SelectOption {
  value: string
  label: string
  sublabel?: string
  badge?: string
  searchText?: string
  disabled?: boolean
}

const props = withDefaults(defineProps<{
  modelValue: string | string[]
  options: SelectOption[]
  multiple?: boolean
  placeholder?: string
  searchPlaceholder?: string
  emptyText?: string
  ariaLabel?: string
  clearable?: boolean
  compact?: boolean
  disabled?: boolean
  maxVisibleChips?: number
  maxRender?: number
  maxSelected?: number
}>(), {
  multiple: false,
  placeholder: '请选择…',
  searchPlaceholder: '搜索名称、拼音或首字母…',
  emptyText: '没有匹配选项',
  ariaLabel: '',
  clearable: false,
  compact: false,
  disabled: false,
  maxVisibleChips: 5,
  maxRender: 160,
  maxSelected: 100,
})

const emit = defineEmits<{
  'update:modelValue': [value: string | string[]]
}>()

const open = ref(false)
const query = ref('')
const highlighted = ref(0)
const triggerEl = ref<HTMLElement | null>(null)
const panelEl = ref<HTMLElement | null>(null)
const listEl = ref<HTMLElement | null>(null)
const searchInputEl = ref<HTMLInputElement | null>(null)
const panelStyle = ref<Record<string, string>>({})
const placement = ref<'bottom' | 'top'>('bottom')
const uid = `sselect-${Math.random().toString(36).slice(2, 9)}`
let triggerResizeObserver: ResizeObserver | null = null

// 若位于原生 <dialog>（showModal 顶层）内，将浮层传送到该 <dialog> 内部，避免被顶层遮罩与 inert 阻断
const teleportTarget = computed<string | HTMLElement>(() => {
  if (!open.value) return '.app'
  return triggerEl.value?.closest('dialog') ?? '.app'
})

const optionMap = computed(() => {
  const map = new Map<string, SelectOption>()
  for (const opt of props.options) map.set(opt.value, opt)
  return map
})

const selectedValues = computed<string[]>(() => {
  if (props.multiple) return Array.isArray(props.modelValue) ? props.modelValue : []
  return typeof props.modelValue === 'string' && props.modelValue !== '' ? [props.modelValue] : []
})

const selectedSet = computed(() => new Set(selectedValues.value))

const singleSelected = computed<SelectOption | null>(() => {
  if (props.multiple || typeof props.modelValue !== 'string' || props.modelValue === '') return null
  return optionMap.value.get(props.modelValue) ?? { value: props.modelValue, label: props.modelValue }
})

const selectedItems = computed(() =>
  selectedValues.value.map(value => optionMap.value.get(value) ?? { value, label: value }),
)

const visibleChips = computed(() => selectedItems.value.slice(0, props.maxVisibleChips))
const hiddenChipCount = computed(() => Math.max(0, selectedItems.value.length - props.maxVisibleChips))
const hiddenChipTooltip = computed(() =>
  selectedItems.value.slice(props.maxVisibleChips).map(item => item.label).join('、'),
)

const filteredOptions = computed(() => {
  const term = query.value.trim()
  if (!term) return props.options
  return props.options.filter(opt => {
    const haystack = opt.searchText ?? `${opt.label} ${opt.sublabel ?? ''} ${opt.badge ?? ''} ${opt.value}`
    return matchesSearchText(haystack, term)
  })
})

const renderedOptions = computed(() => filteredOptions.value.slice(0, props.maxRender))
const truncatedCount = computed(() => Math.max(0, filteredOptions.value.length - renderedOptions.value.length))

const selectableFiltered = computed(() => filteredOptions.value.filter(opt => !opt.disabled))
const allFilteredSelected = computed(() =>
  selectableFiltered.value.length > 0 && selectableFiltered.value.every(opt => selectedSet.value.has(opt.value)),
)

const hasClearableValue = computed(() => {
  if (props.disabled) return false
  if (props.multiple) return selectedValues.value.length > 0
  return props.clearable && typeof props.modelValue === 'string' && props.modelValue !== ''
})

function firstEnabledIndex(list: SelectOption[]) {
  const idx = list.findIndex(opt => !opt.disabled)
  return idx >= 0 ? idx : 0
}

function moveHighlight(step: 1 | -1) {
  const list = renderedOptions.value
  const len = list.length
  if (len === 0) return
  let next = highlighted.value
  for (let i = 0; i < len; i++) {
    next = (next + step + len) % len
    if (!list[next]?.disabled) {
      highlighted.value = next
      scrollHighlightedIntoView()
      return
    }
  }
}

function scrollHighlightedIntoView() {
  nextTick(() => {
    const optionNodes = listEl.value?.querySelectorAll<HTMLElement>('.sselect-option')
    optionNodes?.[highlighted.value]?.scrollIntoView({ block: 'nearest' })
  })
}

function updatePosition() {
  const trigger = triggerEl.value
  if (!trigger) return
  const rect = trigger.getBoundingClientRect()
  const vw = window.innerWidth
  const vh = window.innerHeight
  const margin = 8
  const minWidth = props.compact ? 250 : Math.min(rect.width, vw - margin * 2)
  const width = Math.min(Math.max(rect.width, minWidth), vw - margin * 2)
  let left = rect.left
  if (left + width > vw - margin) left = Math.max(margin, vw - margin - width)
  if (left < margin) left = margin

  const spaceBelow = vh - rect.bottom - margin
  const spaceAbove = rect.top - margin
  const preferTop = spaceBelow < 240 && spaceAbove > spaceBelow
  placement.value = preferTop ? 'top' : 'bottom'

  const style: Record<string, string> = {
    left: `${Math.round(left)}px`,
    width: `${Math.round(width)}px`,
  }
  if (preferTop) {
    style.bottom = `${Math.round(vh - rect.top + 6)}px`
    style.maxHeight = `${Math.max(180, Math.min(360, Math.floor(spaceAbove - 10)))}px`
  } else {
    style.top = `${Math.round(rect.bottom + 6)}px`
    style.maxHeight = `${Math.max(180, Math.min(360, Math.floor(spaceBelow - 10)))}px`
  }
  panelStyle.value = style
}

function openDropdown() {
  if (props.disabled || open.value) return
  open.value = true
  query.value = ''
  const activeIdx = !props.multiple && typeof props.modelValue === 'string'
    ? props.options.findIndex(o => o.value === props.modelValue && !o.disabled)
    : -1
  highlighted.value = activeIdx >= 0 && activeIdx < props.maxRender ? activeIdx : firstEnabledIndex(renderedOptions.value)
  nextTick(() => {
    updatePosition()
    searchInputEl.value?.focus({ preventScroll: true })
    scrollHighlightedIntoView()
  })
}

function closeDropdown(restoreFocus = false) {
  if (!open.value) return
  open.value = false
  query.value = ''
  if (restoreFocus) triggerEl.value?.focus({ preventScroll: true })
}

function toggleDropdown() {
  if (open.value) closeDropdown(false)
  else openDropdown()
}

function selectOption(opt: SelectOption) {
  if (opt.disabled) return
  if (props.multiple) {
    const next = new Set(selectedValues.value)
    if (next.has(opt.value)) {
      next.delete(opt.value)
    } else if (next.size < props.maxSelected) {
      next.add(opt.value)
    }
    emit('update:modelValue', [...next])
  } else {
    emit('update:modelValue', opt.value)
    closeDropdown(true)
  }
}

function removeValue(value: string) {
  if (props.disabled) return
  if (props.multiple) {
    emit('update:modelValue', selectedValues.value.filter(v => v !== value))
  } else {
    emit('update:modelValue', '')
  }
}

function clearSelection() {
  if (props.disabled) return
  // 清空后按钮会消失，先把焦点移回仍可操作的控件。
  const focusTarget = open.value ? searchInputEl.value : triggerEl.value
  focusTarget?.focus({ preventScroll: true })
  emit('update:modelValue', props.multiple ? [] : '')
}

function toggleSelectAllFiltered() {
  if (!props.multiple || props.disabled) return
  const next = new Set(selectedValues.value)
  if (allFilteredSelected.value) {
    for (const opt of selectableFiltered.value) next.delete(opt.value)
  } else {
    for (const opt of selectableFiltered.value) {
      if (next.size >= props.maxSelected) break
      next.add(opt.value)
    }
  }
  emit('update:modelValue', [...next])
}

function onKeydown(event: KeyboardEvent) {
  // 中文输入法（IME）组字期间不拦截按键，避免按回车上屏时误选中选项
  if (event.isComposing || event.keyCode === 229) return
  if (!open.value) {
    if (event.target !== triggerEl.value) return
    if (event.key === 'ArrowDown' || event.key === 'Enter' || event.key === ' ') {
      event.preventDefault()
      openDropdown()
    }
    return
  }
  if (event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    closeDropdown(true)
  } else if (event.target !== searchInputEl.value && event.target !== triggerEl.value) {
    // 浮层里的原生按钮保留 Tab 焦点和 Enter 激活行为。
    return
  } else if (event.key === 'ArrowDown') {
    event.preventDefault()
    moveHighlight(1)
  } else if (event.key === 'ArrowUp') {
    event.preventDefault()
    moveHighlight(-1)
  } else if (event.key === 'Enter') {
    event.preventDefault()
    const target = renderedOptions.value[highlighted.value]
    if (target && !target.disabled) selectOption(target)
  }
}

function onOutsidePointer(event: PointerEvent) {
  const target = event.target as Node | null
  if (!target) return
  if (triggerEl.value?.contains(target) || panelEl.value?.contains(target)) return
  closeDropdown(false)
}

function onViewportChange(event: Event) {
  if (!open.value) return
  if (panelEl.value && event.target instanceof Node && panelEl.value.contains(event.target)) return
  updatePosition()
}

// 仅搜索词变化时重置高亮至首项；后台轮询刷新 options 数组时尽量保持当前高亮选项不跳动
watch(query, () => {
  highlighted.value = firstEnabledIndex(renderedOptions.value)
  if (open.value) nextTick(updatePosition)
})

watch(renderedOptions, (next, prev) => {
  const prevValue = prev?.[highlighted.value]?.value
  if (prevValue != null) {
    const keep = next.findIndex(opt => opt.value === prevValue && !opt.disabled)
    if (keep >= 0) {
      highlighted.value = keep
      return
    }
  }
  if (highlighted.value >= next.length || next[highlighted.value]?.disabled) {
    highlighted.value = firstEnabledIndex(next)
  }
})

watch(selectedValues, () => {
  if (open.value) nextTick(updatePosition)
})

watch(open, isOpen => {
  if (isOpen) {
    document.addEventListener('pointerdown', onOutsidePointer, true)
    window.addEventListener('scroll', onViewportChange, true)
    window.addEventListener('resize', onViewportChange)
    if (triggerEl.value && typeof ResizeObserver !== 'undefined') {
      triggerResizeObserver = new ResizeObserver(() => { if (open.value) updatePosition() })
      triggerResizeObserver.observe(triggerEl.value)
    }
  } else {
    document.removeEventListener('pointerdown', onOutsidePointer, true)
    window.removeEventListener('scroll', onViewportChange, true)
    window.removeEventListener('resize', onViewportChange)
    triggerResizeObserver?.disconnect()
    triggerResizeObserver = null
  }
})

watch(() => props.disabled, isDisabled => {
  if (isDisabled) closeDropdown(false)
})

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onOutsidePointer, true)
  window.removeEventListener('scroll', onViewportChange, true)
  window.removeEventListener('resize', onViewportChange)
  triggerResizeObserver?.disconnect()
})
</script>

<template>
  <div class="sselect" :class="{ compact, open, disabled, multiple }">
    <div
      ref="triggerEl"
      class="sselect-trigger"
      role="combobox"
      :tabindex="disabled ? -1 : 0"
      :aria-label="ariaLabel || placeholder"
      :aria-expanded="open"
      :aria-controls="open ? uid : undefined"
      :aria-disabled="disabled || undefined"
      aria-haspopup="listbox"
      @click="toggleDropdown"
      @keydown="onKeydown"
    >
      <div class="sselect-value">
        <template v-if="multiple">
          <template v-if="selectedItems.length">
            <span v-for="item in visibleChips" :key="item.value" class="sselect-chip" :title="item.label">
              <span class="sselect-chip-text">{{ item.label }}</span>
              <button
                type="button"
                class="sselect-chip-remove"
                :aria-label="'移除 ' + item.label"
                :disabled="disabled"
                @click.stop="removeValue(item.value)"
              >
                <UiIcon name="close" :size="10" />
              </button>
            </span>
            <span v-if="hiddenChipCount > 0" class="sselect-chip-more" :title="hiddenChipTooltip">
              +{{ hiddenChipCount }} 项
            </span>
          </template>
          <span v-else class="sselect-placeholder">{{ placeholder }}</span>
        </template>
        <template v-else>
          <span v-if="singleSelected" class="sselect-single">
            <span class="sselect-single-label" :title="singleSelected.label">{{ singleSelected.label }}</span>
            <span v-if="singleSelected.badge && !compact" class="sselect-trigger-badge">{{ singleSelected.badge }}</span>
          </span>
          <span v-else class="sselect-placeholder">{{ placeholder }}</span>
        </template>
      </div>

      <div class="sselect-indicators">
        <button
          v-if="hasClearableValue"
          type="button"
          class="sselect-clear"
          aria-label="清空选择"
          @click.stop="clearSelection"
        >
          <UiIcon name="close" :size="12" />
        </button>
        <span class="sselect-caret" aria-hidden="true">
          <UiIcon name="chevron-down" :size="14" />
        </span>
      </div>
    </div>

    <Teleport v-if="open" :to="teleportTarget">
      <div
        ref="panelEl"
        class="sselect-popover"
        :class="placement"
        :style="panelStyle"
        @keydown="onKeydown"
      >
        <div class="sselect-search-wrap">
          <UiIcon name="search" :size="14" class="sselect-search-icon" />
          <input
            ref="searchInputEl"
            v-model="query"
            type="search"
            class="sselect-search"
            :placeholder="searchPlaceholder"
            :aria-label="'搜索' + (ariaLabel || '选项')"
            autocomplete="off"
          >
          <span class="sselect-count">{{ filteredOptions.length }}</span>
        </div>

        <div v-if="multiple && options.length" class="sselect-toolbar">
          <span class="sselect-toolbar-stat">
            已选 <strong>{{ selectedValues.length }}</strong> 项
            <template v-if="selectedValues.length >= maxSelected">（已达上限）</template>
          </span>
          <div class="sselect-toolbar-btns">
            <button
              v-if="selectableFiltered.length"
              type="button"
              class="sselect-mini-btn"
              @click="toggleSelectAllFiltered"
            >
              {{ allFilteredSelected ? '取消当前结果' : `全选结果 (${selectableFiltered.length})` }}
            </button>
            <button
              v-if="selectedValues.length"
              type="button"
              class="sselect-mini-btn danger"
              @click="clearSelection"
            >
              清空
            </button>
          </div>
        </div>

        <div
          :id="uid"
          ref="listEl"
          class="sselect-list"
          role="listbox"
          :aria-label="ariaLabel || placeholder"
          :aria-multiselectable="multiple || undefined"
        >
          <button
            v-for="(opt, index) in renderedOptions"
            :key="opt.value"
            type="button"
            class="sselect-option"
            role="option"
            :class="{
              selected: selectedSet.has(opt.value),
              highlighted: index === highlighted,
              disabled: opt.disabled,
            }"
            :aria-selected="selectedSet.has(opt.value)"
            :disabled="opt.disabled"
            @mouseenter="highlighted = index"
            @focus="highlighted = index"
            @click="selectOption(opt)"
          >
            <span v-if="multiple" class="sselect-check" :class="{ checked: selectedSet.has(opt.value) }" aria-hidden="true">
              <UiIcon v-if="selectedSet.has(opt.value)" name="check" :size="11" />
            </span>
            <span class="sselect-option-body">
              <span class="sselect-option-label">{{ opt.label }}</span>
              <span v-if="opt.sublabel" class="sselect-option-sub">{{ opt.sublabel }}</span>
            </span>
            <span v-if="opt.badge" class="sselect-option-badge">{{ opt.badge }}</span>
            <UiIcon
              v-if="!multiple && selectedSet.has(opt.value)"
              name="check"
              :size="14"
              class="sselect-single-check"
            />
          </button>

          <div v-if="!renderedOptions.length" class="sselect-empty">
            <UiIcon name="search" :size="18" />
            <span>{{ emptyText }}</span>
          </div>
          <div v-if="truncatedCount > 0" class="sselect-more-hint">
            还有 {{ truncatedCount }} 项未展开，请输入名称、拼音或首字母缩小范围
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
