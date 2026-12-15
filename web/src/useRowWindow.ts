import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'

// 单列长列表使用实际行高修正估算。滚动容器在手机上可能变为窗口，未展开的弹窗没有布局尺寸。
export function useRowWindow<T>(items: Readonly<Ref<T[]>>, key: (item: T) => string, estimate: number, gap = 0) {
  const list = ref<HTMLElement>()
  const top = ref(0)
  const height = ref(800)
  const measured = new Map<string, number>()
  const revision = ref(0)
  const active = computed(() => items.value.length > 150)
  const offsets = computed(() => {
    revision.value
    const ys = [0]
    if (active.value) {
      for (const item of items.value) ys.push(ys[ys.length - 1] + (measured.get(key(item)) ?? estimate) + gap)
    }
    return ys
  })
  function indexAt(y: number) {
    let low = 0, high = offsets.value.length - 1
    while (low + 1 < high) {
      const mid = (low + high) >>> 1
      if (offsets.value[mid] > y) high = mid
      else low = mid
    }
    return low
  }
  const start = computed(() => active.value ? indexAt(top.value - 300) : 0)
  const end = computed(() => active.value ? indexAt(top.value + height.value + 300) + 1 : items.value.length)
  const visible = computed(() => active.value ? items.value.slice(start.value, end.value) : items.value)
  const before = computed(() => Math.max(0, offsets.value[start.value] - gap))
  const after = computed(() => active.value ? Math.max(0, offsets.value.at(-1)! - offsets.value[end.value] - gap) : 0)

  let frame = 0
  let observer: ResizeObserver | undefined
  let width = 0
  let dirty = false
  function measure() {
    frame = 0
    const root = list.value
    if (!active.value || !root?.clientWidth) return
    if (dirty) {
      dirty = false
      revision.value++
    }
    if (width !== root.clientWidth) {
      measured.clear()
      width = root.clientWidth
      revision.value++
    }
    // 故障列表由外层面板滚动，批量预览虽位于机器面板内，弹窗有自己的滚动容器。
    const pane = root.parentElement?.matches('.list-pane') ? root.parentElement : null
    if (pane && getComputedStyle(pane).overflowY === 'visible') {
      height.value = innerHeight
      top.value = -root.getBoundingClientRect().top
    } else {
      const scroller = pane ?? root
      height.value = scroller.clientHeight
      top.value = pane ? pane.getBoundingClientRect().top - root.getBoundingClientRect().top : root.scrollTop
    }
  }
  function schedule() {
    if (!frame && active.value) frame = requestAnimationFrame(measure)
  }
  function observe() {
    observer?.disconnect()
    if (!list.value || !active.value) return
    observer?.observe(list.value)
    for (const row of list.value.querySelectorAll<HTMLElement>(':scope > [data-row]')) observer?.observe(row)
    schedule()
  }
  watch(items, () => {
    if (measured.size) {
      const live = new Set(items.value.map(key))
      for (const id of measured.keys()) if (!live.has(id)) measured.delete(id)
    }
  })
  watch([visible, list], observe, { flush: 'post' })
  onMounted(() => {
    observer = new ResizeObserver(entries => {
      for (const entry of entries) {
        const row = entry.target as HTMLElement
        const id = row.dataset.row
        const h = entry.borderBoxSize[0]?.blockSize ?? row.offsetHeight
        if (id && h && h !== measured.get(id)) {
          measured.set(id, h)
          dirty = true
        }
      }
      schedule()
    })
    observe()
    window.addEventListener('scroll', schedule, true)
    window.addEventListener('resize', schedule)
  })
  onBeforeUnmount(() => {
    observer?.disconnect()
    cancelAnimationFrame(frame)
    window.removeEventListener('scroll', schedule, true)
    window.removeEventListener('resize', schedule)
  })
  return { list, visible, before, after }
}
