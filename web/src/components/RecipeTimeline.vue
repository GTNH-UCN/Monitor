<script setup lang="ts">
import { onBeforeUnmount, onMounted, shallowRef, ref } from 'vue'
import { ApiError, message, request, type Page } from '../api'
import type { TimeRange } from './TimeRangeBar.vue'
import Icon from './UiIcon.vue'

const props = defineProps<{
  machineId:string
  segmentId:string
  range:TimeRange
  format:(timestamp:number) => string
}>()
defineEmits<{ refresh: [] }>()
interface Commit { id:string; startedAt:number }
interface DetailPage extends Page<Commit> { hasCorruption?:boolean }

const commits = shallowRef<Commit[]>([])
const controller = new AbortController()
const error = ref('')
const expired = ref(false)
const pending = ref(false)
const nextCursor = ref('')
const page = ref(0)
// 仅缓存各页起点，避免展开长时间连续生产的加工段后保留全部配方。
const starts = ['']
async function load(index:number) {
  if (pending.value) return
  pending.value = true
  error.value = ''
  const query = new URLSearchParams({
    view:'runs', machineId:props.machineId, segmentId:props.segmentId, limit:'40',
    from:String(props.range[0]), to:String(props.range[1]), cursor:starts[index],
  })
  try {
    const result = await request<DetailPage>('/recipes?' + query, 'GET', undefined, undefined, controller.signal)
    page.value = index
    commits.value = result.items
    nextCursor.value = result.nextCursor ?? ''
    if (nextCursor.value) starts[index+1] = nextCursor.value
    if (result.hasCorruption) error.value = '部分配方记录损坏，以下明细可能不完整。'
    else if (!result.items.length) {
      expired.value = true
      error.value = '此段已无可查询的明细，请刷新历史。'
    }
  } catch (e) {
    error.value = message(e)
    expired.value = e instanceof ApiError && (e.status === 400 || e.status === 409)
  } finally {
    pending.value = false
  }
}
onMounted(() => load(0))
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="timeline" aria-label="逐次提交时间">
    <header>
      <b>逐次提交时间 · 从新到旧</b>
      <span v-if="pending">读取中…</span>
      <span v-else>第 {{page+1}} 页</span>
      <button class="small" aria-label="上一页提交时间" :disabled="pending || !page || expired" @click="load(page-1)"><Icon name="chevron-left"/></button>
      <button class="small" aria-label="下一页提交时间" :disabled="pending || !nextCursor || expired" @click="load(page+1)"><Icon name="chevron-right"/></button>
    </header>
    <div class="warning" role="alert" v-if="error">
      {{error}}
      <button class="small" v-if="expired" @click="$emit('refresh')">刷新历史</button>
      <button class="small" v-else-if="!commits.length" @click="load(0)">重试</button>
    </div>
    <div class="times">
      <time v-for="entry in commits" :key="entry.id" class="mono">{{format(entry.startedAt)}}</time>
    </div>
  </section>
</template>

<style scoped>
.timeline {margin-top:8px;padding:9px;background:var(--surface-2);border:1px solid var(--line);border-radius:var(--radius-sm)}
header {display:flex;align-items:center;gap:5px;flex-wrap:wrap;color:var(--muted);font-size:12px}
b {margin-right:auto}
.times {display:grid;grid-template-columns:repeat(auto-fill,minmax(min(180px,100%),1fr));gap:4px;max-height:260px;overflow:auto}
time {font-size:12px;padding:5px;background:var(--well);text-align:center}
</style>
