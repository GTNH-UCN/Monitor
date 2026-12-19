<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { IconPack, Machine } from '../api'
import { resourceIcon } from '../display'
import AssetIcon from './AssetIcon.vue'
import FleetCards from './FleetCards.vue'
import UiIcon from './UiIcon.vue'

export interface FleetBoard {
  fullNames:boolean
  density:'grid'|'list'
  grouped:boolean
  compact:boolean
  selected:string
  multi:boolean
  checked:Set<string>
  groups:Map<string,string>
  favorites:Set<string>
  iconPack:IconPack
  hidden:(machine:Machine)=>string
  distance?:(machine:Machine)=>number|null
  voltage:(machine:Machine)=>string
  choose:(id:string)=>void
  favorite:(id:string)=>void
  check:(id:string,range:boolean)=>void
  canSelect:(id:string)=>boolean
}

export interface ModelBucket {
  key: string
  label: string
  items: Machine[]
  favorites: number
  running: number
  faulted: number
  blocked: number
  idle: number
  unloaded: number
  hidden: number
}
interface Tier {
  voltage: string
  count: number
  sections: { key: string; groups: ModelBucket[]; singles: ModelBucket[] }[]
}
interface Line {
  key: string
  tier?: Tier
  bucket?: ModelBucket
  collection?: string
  items?: Machine[]
  estimate: number
  gap: number
}
interface VisibleGroup {
  key: string
  bucket?: ModelBucket
  heading: boolean
  items: Machine[]
  selectable?: string[]
}
interface VisibleTier {
  tier: Tier
  heading: boolean
  groups: VisibleGroup[]
}

const props = defineProps<{
  board: FleetBoard
  rows: Machine[]
  live: Map<string, Machine>
  tiers: Tier[]
  searchExpands: boolean
  expandedModels: Set<string>
  collapsedVoltages: Set<string>
}>()
defineEmits<{toggleVoltage: [tier: string]; toggleModel: [key: string]; toggleSet: [ids: string[]]}>()
const root = ref<HTMLElement>()
const virtual = computed(() => props.rows.length > 150)
const grouped = computed(() => props.board.grouped)
const compact = computed(() => props.board.compact)
const grid = computed(() => props.board.density === 'grid')
const multi = computed(() => props.board.multi)
const fullNames = computed(() => props.board.fullNames)
const width = ref(0)
const pageWidth = ref(window.innerWidth)
const top = ref(0)
const viewportHeight = ref(750)
let pane: HTMLElement
let observer: ResizeObserver
let frame = 0
const measured = new Map<string, number>()
const pending = new Map<string, number>()
const revision = ref(0)
let navigation = 0
const openTier = (name: string) => props.searchExpands || !props.collapsedVoltages.has(name)
const openModel = (key: string) => props.searchExpands || props.expandedModels.has(key)

// 网格按整行裁剪，同一行以最高卡片为准。实际列数和 CSS auto-fill 的内边距、间距一致。
const gap = computed(() => !grid.value ? 0 : compact.value ? 5 : 7)
function columns(bucket: boolean) {
  if (!grid.value) return 1
  if (compact.value && pageWidth.value <= 540) return 2
  if (!compact.value && pageWidth.value <= 760) return 1
  const min = !compact.value ? 220 : multi.value ? 204 : 182
  const available = width.value - 14 - (grouped.value ? 14 : 0) - (bucket ? 2 : 0)
  return Math.max(1, Math.floor((available + gap.value) / (min + gap.value)))
}

// 电压标题、型号标题和机器行共用一个滚动窗口，折叠的机器不占高度。
const layout = computed(() => {
  const lines: Line[] = []
  const position = new Map<string, number>()
  const groupedView = grouped.value
  const estimate = (grid.value ? (compact.value ? 55 : 124) : (compact.value ? 35 : 54))
    + (fullNames.value ? 22 : 0)
  function addCards(items: Machine[], collection: string, tier?: Tier, bucket?: ModelBucket) {
    const count = columns(!!bucket)
    const edge = groupedView ? (grid.value ? 14 : 0) + (bucket ? 1 : 5) : 0
    for (let i = 0; i < items.length; i += count) {
      const row = items.slice(i, i + count)
      for (const machine of row) position.set(machine.machineId, lines.length)
      const last = i + count >= items.length
      lines.push({ key: row[0].machineId, tier, bucket, collection, items: row, estimate, gap: last ? edge : gap.value })
    }
  }
  if (groupedView) {
    for (const tier of props.tiers) {
      lines.push({ key: 'voltage:' + tier.voltage, tier, estimate: 36, gap: 6 })
      if (!openTier(tier.voltage)) continue
      for (const section of tier.sections) {
        for (const bucket of section.groups) {
          lines.push({ key: 'model:' + bucket.key, tier, bucket, collection: bucket.key, estimate: multi.value ? 92 : 48, gap: 7 })
          if (openModel(bucket.key)) addCards(bucket.items, bucket.key, tier, bucket)
        }
        if (section.singles.length) addCards(section.singles.map(item => item.items[0]), section.key, tier)
      }
    }
  } else addCards(props.rows, 'all')
  return { lines, position }
})

const offsets = computed(() => {
  revision.value
  const values = [0]
  for (const row of layout.value.lines) values.push(values[values.length - 1] + (measured.get(row.key) ?? row.estimate) + row.gap)
  return values
})
function indexAt(y: number) {
  const values = offsets.value
  let lo = 0, hi = values.length - 1
  while (lo + 1 < hi) {
    const mid = (lo + hi) >>> 1
    if (values[mid] > y) hi = mid
    else lo = mid
  }
  return lo
}
const start = computed(() => virtual.value ? indexAt(top.value - 200) : 0)
const end = computed(() => virtual.value ? indexAt(top.value + viewportHeight.value + 200) + 1 : layout.value.lines.length)
const before = computed(() => Math.max(0, offsets.value[start.value] - (grouped.value ? 0 : gap.value)))
const after = computed(() => Math.max(0, offsets.value.at(-1)! - offsets.value[end.value] - (grouped.value ? 0 : gap.value)))

const visible = computed(() => {
  const tiers: VisibleTier[] = [], flat: Machine[] = []
  const { lines } = layout.value
  for (let i = start.value; i < end.value; i++) {
    const line = lines[i]
    let rows = flat
    if (line.tier) {
      let t = tiers.at(-1)
      if (t?.tier !== line.tier) {
        t = { tier: line.tier, heading: !line.collection, groups: [] }
        tiers.push(t)
      }
      if (!line.collection) continue
      let group = t.groups.at(-1)
      if (group?.key !== line.collection) {
        group = { key: line.collection, bucket: line.bucket, heading: !line.items, items: [] }
        if (multi.value && group.heading && line.bucket) {
          group.selectable = line.bucket.items.map(m => m.machineId).filter(props.board.canSelect)
        }
        t.groups.push(group)
      }
      rows = group.items
    }
    if (line.items) for (const m of line.items) rows.push(props.live.get(m.machineId)!)
  }
  return { tiers, flat }
})

function viewport() {
  if (!root.value || !pane.clientWidth) return
  const rect = root.value.getBoundingClientRect()
  pageWidth.value = window.innerWidth
  width.value = rect.width
  const pageScroll = pageWidth.value <= 820
  viewportHeight.value = pageScroll ? window.innerHeight : pane.clientHeight
  top.value = Math.max(0, (pageScroll ? 0 : pane.getBoundingClientRect().top) - rect.top)
}
function schedule() {
  if (!frame && virtual.value) frame = requestAnimationFrame(() => {
    frame = 0
    if (pending.size) applySizes()
    viewport()
  })
}
function scrollBy(amount: number) {
  if (pageWidth.value <= 820) window.scrollBy(0, amount)
  else pane.scrollTop += amount
  viewport()
}

// ResizeObserver 回调中只读尺寸，统一到下一帧修改占位和滚动位置。
function resized(entries: ResizeObserverEntry[]) {
  for (const entry of entries) {
    const el = entry.target as HTMLElement
    const key = el.dataset.measure ?? el.dataset.id
    const height = entry.borderBoxSize[0].blockSize
    if (key && height && measured.get(key) !== height) pending.set(key, height)
  }
  schedule()
}

function applySizes() {
  const anchor = indexAt(top.value)
  const previous = offsets.value[anchor]
  for (const [key, height] of pending) measured.set(key, height)
  pending.clear()
  revision.value++
  const correction = offsets.value[anchor] - previous
  if (correction) void nextTick(() => { if (root.value) scrollBy(correction) })
}

function observeRows() {
  if (!root.value || !observer) return
  observer.disconnect()
  if (!virtual.value) return
  observer.observe(pane)
  observer.observe(root.value)
  const { lines, position } = layout.value
  for (const el of root.value.querySelectorAll<HTMLElement>('[data-measure],.fleet-entry')) {
    const id = el.dataset.id
    if (!id || lines[position.get(id)!]?.key === id) observer.observe(el)
  }
}

function entry(id: string) {
  return root.value?.querySelector<HTMLElement>('[data-id="' + CSS.escape(id) + '"]')
}

// 切换密度、展开全名或拖动分栏后，用原来可见的机器重新定位，而非沿用旧的像素位置。
function keepPosition() {
  if (!root.value || !virtual.value || !top.value || !pane.clientWidth) return
  const heading = pane.querySelector('.pane-heading')!
  const edge = pageWidth.value <= 820 ? document.querySelector('.masthead')!.getBoundingClientRect().bottom
    : heading.getBoundingClientRect().bottom
  const first = Array.from(root.value.querySelectorAll<HTMLElement>('.fleet-entry'))
    .find(el => el.getBoundingClientRect().top >= edge)
  if (!first) return
  const id = first.dataset.id!
  const y = first.getBoundingClientRect().top
  const token = navigation
  void nextTick(async () => {
    const index = layout.value.position.get(id)
    if (!root.value || token !== navigation || index === undefined) return
    if (!entry(id)) {
      scrollBy(root.value.getBoundingClientRect().top + offsets.value[index] - y)
      await nextTick()
    }
    const target = entry(id)
    if (target && token === navigation) scrollBy(target.getBoundingClientRect().top - y)
  })
}

watch([width, grid, compact, fullNames, multi, grouped, () => pageWidth.value <= 540, () => pageWidth.value <= 760], () => {
  keepPosition()
  pending.clear()
  measured.clear()
  revision.value++
})
watch([layout, start, end, virtual], () => {
  if (measured.size > Math.max(300, layout.value.lines.length * 2)) {
    measured.clear()
    revision.value++
  }
  observeRows()
}, { flush: 'post' })
onMounted(() => {
  pane = root.value!.parentElement!
  observer = new ResizeObserver(resized)
  viewport()
  observeRows()
  pane.addEventListener('scroll', schedule, { passive: true })
  window.addEventListener('scroll', schedule, { passive: true })
  window.addEventListener('resize', schedule)
})
onBeforeUnmount(() => {
  observer.disconnect()
  cancelAnimationFrame(frame)
  pane.removeEventListener('scroll', schedule)
  window.removeEventListener('scroll', schedule)
  window.removeEventListener('resize', schedule)
})

async function locate(id: string) {
  if (!root.value || !pane.clientWidth) return
  const token = ++navigation
  viewport()
  await nextTick()
  const pos = layout.value.position.get(id)
  if (pos === undefined || !root.value || props.board.selected !== id || token !== navigation) return
  if (pos < start.value || pos >= end.value) {
    const origin = pageWidth.value <= 820 ? 0 : pane.getBoundingClientRect().top
    scrollBy(root.value.getBoundingClientRect().top - origin + offsets.value[pos] - viewportHeight.value / 2)
    await nextTick()
  }
  const row = entry(id)
  if (!row || props.board.selected !== id || token !== navigation) return
  const sticky = pane.querySelectorAll<HTMLElement>(':scope > .pane-heading, .dense.caption')
  const inset = pageWidth.value <= 820 ? document.querySelector('.masthead')!.getBoundingClientRect().height
    : Array.from(sticky).reduce((sum, el) => sum + (getComputedStyle(el).position === 'sticky' ? el.offsetHeight : 0), 0)
  row.style.scrollMarginTop = (inset + 6) + 'px'
  row.scrollIntoView({ block: 'nearest' })
  return row
}
defineExpose({ locate })
</script>

<template>
  <div class="fleet-window" ref="root">
    <FleetCards v-if="!grouped" :rows="visible.flat" :before="before" :after="after" :board="board"/>
    <div v-else class="voltage-groups" :style="{paddingTop: (before + 7) + 'px', paddingBottom: (after + 7) + 'px'}">
      <section v-for="{tier,heading,groups} in visible.tiers" :key="tier.voltage" class="voltage-group">
        <button v-if="heading" type="button" class="voltage-group-header" :data-measure="'voltage:' + tier.voltage"
          :disabled="searchExpands" :aria-expanded="openTier(tier.voltage)" @click="$emit('toggleVoltage',tier.voltage)">
          <strong>{{ tier.voltage }}</strong>
          <span class="count-chip">{{ tier.count }} 台</span>
          <UiIcon :name="openTier(tier.voltage) ? 'chevron-down' : 'chevron-right'" :size="16"/>
        </button>
        <div v-if="groups.length" class="model-groups">
          <template v-for="group in groups" :key="group.key">
            <section v-if="group.bucket" class="model-group-card">
              <div v-if="group.heading" :data-measure="'model:' + group.bucket.key">
                <button v-if="group.selectable" class="small bucket-check" :disabled="!group.selectable.length"
                  :aria-pressed="group.selectable.length > 0 && group.selectable.every(id => board.checked.has(id))"
                  @click="$emit('toggleSet', group.selectable)">整组选取 · {{ group.selectable.length }}</button>
                <button type="button" class="model-group-header" :disabled="searchExpands"
                  :aria-expanded="openModel(group.bucket.key)" @click="$emit('toggleModel',group.bucket.key)">
                  <span class="model-group-left">
                    <AssetIcon :src="resourceIcon(live.get(group.bucket.items[0].machineId)!, board.iconPack)" size="md" fallback="machine"/>
                    <span class="model-group-title">
                      <strong>{{ group.bucket.label }}</strong>
                      <span class="model-group-stats">
                        <span class="count-chip">{{ group.bucket.items.length }} 台</span>
                        <span v-if="group.bucket.favorites" class="tag-chip accent">
                          <UiIcon name="star-fill" :size="11"/>{{ group.bucket.favorites }} 收藏
                        </span>
                        <span v-if="group.bucket.running" class="tag-chip good">{{ group.bucket.running }} 运行</span>
                        <span v-if="group.bucket.faulted" class="tag-chip fault">{{ group.bucket.faulted }} 故障</span>
                        <span v-if="group.bucket.blocked" class="tag-chip accent">{{ group.bucket.blocked }} 阻塞</span>
                        <span v-if="group.bucket.idle" class="tag-chip">{{ group.bucket.idle }} 待机</span>
                        <span v-if="group.bucket.unloaded" class="tag-chip">{{ group.bucket.unloaded }} 未加载</span>
                        <span v-if="group.bucket.hidden" class="tag-chip accent">{{ group.bucket.hidden }} 隐藏</span>
                      </span>
                    </span>
                  </span>
                  <UiIcon :name="openModel(group.bucket.key) ? 'chevron-down' : 'chevron-right'" :size="16"/>
                </button>
              </div>
              <div v-if="group.items.length" class="model-group-body">
                <FleetCards :rows="group.items" :board="board"/>
              </div>
            </section>
            <FleetCards v-else :rows="group.items" :board="board"/>
          </template>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.fleet-window { flex: none; min-width: 0; overflow-anchor: none }
</style>
