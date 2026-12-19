<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { init, use, type ComposeOption, type EChartsType } from 'echarts/core'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import { DataZoomSliderComponent, GridSimpleComponent, type DataZoomComponentOption, type GridComponentOption } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { energyColor, energyData, scaled, shareOf, type Category, type EnergyGroup, type EnergyMetric, type EnergyReport } from '../energyHistory'
import type { TimeRange } from './TimeRangeBar.vue'

use([LineChart, DataZoomSliderComponent, GridSimpleComponent, CanvasRenderer])

const props = defineProps<{ report: EnergyReport; group: EnergyGroup; metric: EnergyMetric; percent: boolean; light: boolean }>()
const emit = defineEmits<{ hover: [key: string]; pick: [category: Category]; zoom: [bounds: TimeRange] }>()
const element = ref<HTMLDivElement>()
const layers = ref<HTMLCanvasElement>()
const values = computed(() => energyData(props.report, props.metric, props.percent))
const unit = computed(() => props.metric === 'power' ? 'EU/t' : 'EU')
const colors = computed(() => props.report.series.map(row => energyColor(props.group, row.key, props.light)))
const index = ref<number>()
const active = ref(-1)
const anchor = ref<number>()
const bucket = computed(() => index.value == null ? undefined : props.report.buckets[index.value])
const time = new Intl.DateTimeFormat('zh-CN', { timeStyle:'medium', hourCycle:'h23' })
const day = new Intl.DateTimeFormat('zh-CN', { month:'2-digit', day:'2-digit' })
const pos = (n:number) => (n + .5) * 100 / props.report.buckets.length + '%'
const label = (t:number) => (props.report.to - props.report.from > 86400_000 ? day.format(t) + ' ' : '')
  + time.format(t).slice(0, props.report.bucketMs < 60_000 ? 8 : 5)
const formatted = (eu: string, ticks:number) => scaled(props.metric === 'power' ? Number(eu) / ticks : eu, unit.value)
let chart: EChartsType | undefined
let resize: ResizeObserver | undefined
let theme: MutationObserver | undefined
let frame = 0, startX = 0

// 只移动独立的提示层，悬停时无须重绘 Canvas。
function inspect(n: number | undefined, pointerY?: number) {
  index.value = n
  active.value = -1
  if (n != null && chart && pointerY != null) {
    const [, y] = chart.convertFromPixel({gridIndex:0}, [0, pointerY])
    let sum = 0
    active.value = values.value.series.findIndex(row => {
      sum += row[n] ?? 0
      return y > 0 && sum >= y
    })
  }
  emit('hover', props.report.series[active.value]?.key ?? '')
}
function move(event: PointerEvent) {
  const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
  const n = props.report.buckets.length
  const i = Math.min(n - 1, Math.max(0, Math.floor((event.clientX - rect.left) / rect.width * n)))
  inspect(i, event.clientY - element.value!.getBoundingClientRect().top)
}
function begin(event: PointerEvent) {
  if (event.button !== 0 || !event.isPrimary) return
  move(event)
  anchor.value = index.value
  startX = event.clientX
  const target = event.currentTarget as HTMLElement
  target.setPointerCapture(event.pointerId)
}
function finish(event: PointerEvent) {
  if (anchor.value == null || !event.isPrimary) return
  move(event)
  const start = anchor.value, end = index.value!
  anchor.value = undefined
  // 触屏轻点保留提示，水平拖动框选；纵向拖动由浏览器滚动页面。
  if (start !== end && Math.abs(event.clientX - startX) > 5) zoom(Math.min(start,end), Math.max(start,end))
  else if (event.pointerType !== 'touch' && active.value >= 0) emit('pick', props.report.series[active.value])
}
function zoom(start: number, end: number) {
  const { buckets, bucketMs, to } = props.report
  if (start === 0 && end === buckets.length - 1) return
  const until = Math.min(to, buckets[end].startedAt + bucketMs)
  const from = Math.max(buckets[start].startedAt, until - 30 * 86400_000)
  inspect(undefined)
  emit('zoom', [from, until])
}
function keyboard(event: KeyboardEvent) {
  const last = props.report.buckets.length - 1
  if (event.key === 'Escape') inspect(undefined)
  else if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
    event.preventDefault()
    inspect(Math.max(0, Math.min(last, (index.value ?? last) + (event.key === 'ArrowLeft' ? -1 : 1))))
  }
}
function draw(metricOnly = false) {
  if (!element.value || !chart || document.hidden) return
  const css = getComputedStyle(element.value)
  const text = css.getPropertyValue('--text').trim()
  const accent = css.getPropertyValue('--accent').trim()
  const line = css.getPropertyValue('--line-strong').trim()
  const { buckets } = props.report
  const totals = values.value.totals
  const options: ComposeOption<LineSeriesOption | GridComponentOption | DataZoomComponentOption> = {
    animation:false,
    textStyle:{fontFamily:'ui-monospace,Consolas,monospace', fontSize:11},
    grid:{left:57, right:20, top:42, bottom:76},
    xAxis:{
      type:'category', boundaryGap:true, data:buckets.map(b => String(b.startedAt)),
      axisLabel:{color:text,opacity:.68,hideOverlap:true,formatter:t => label(Number(t)),fontSize:11,margin:12,
        interval:Math.max(0, Math.ceil(buckets.length * (props.report.bucketMs >= 900_000 ? 112 : 80)
          / Math.max(1, element.value.clientWidth - 77)) - 1)},
      axisTick:{show:false},axisLine:{lineStyle:{color:line}},
    },
    yAxis:{
      type:'value', min:0, max:() => props.percent ? 100 : undefined, splitNumber:5,
      axisLabel:{color:text,opacity:.68,formatter:n => props.percent ? n + '%' : scaled(n),fontSize:11},
      splitLine:{lineStyle:{color:line,type:'dashed',opacity:.65}},
    },
    // ECharts 负责坐标系、总量缩略图和滑块。堆积层共用同一坐标系，在单独的画布上批量绘制。
    series:[{ type:'line', silent:true, showSymbol:false, data:totals, lineStyle:{opacity:0} }],
    dataZoom:[{
      type:'slider', xAxisIndex:0, realtime:false, filterMode:'none', start:0,end:100, brushSelect:true,
      height:22, bottom:9, borderColor:line, backgroundColor:'transparent', fillerColor:accent+'19',
      moveHandleStyle:{color:accent},handleStyle:{color:accent,borderColor:accent},
      dataBackground:{lineStyle:{color:accent},areaStyle:{color:accent,opacity:.15}},
      selectedDataBackground:{lineStyle:{color:accent},areaStyle:{color:accent,opacity:.18}},
      labelFormatter:(_, t) => label(Number(t)),textStyle:{color:text,fontSize:10},
    }],
  }
  chart.setOption(metricOnly ? { series:options.series, yAxis:options.yAxis } : options)
  drawLayers(text)
}

// 每层各用一条面积路径或直接填充柱子，避免创建数以万计的图形对象。空桶分隔连续的面积段。
function drawLayers(text: string) {
  const canvas = layers.value
  const ctx = canvas?.getContext('2d')
  if (!canvas || !ctx || !chart) return
  const { clientWidth: width, clientHeight: height } = canvas
  if (!width || !height) return
  const dpr = window.devicePixelRatio || 1
  if (canvas.width !== Math.round(width * dpr)) canvas.width = Math.round(width * dpr)
  if (canvas.height !== Math.round(height * dpr)) canvas.height = Math.round(height * dpr)
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  ctx.clearRect(0, 0, width, height)
  const { series, totals } = values.value
  const maximum = Math.max(1, ...totals.map(v => v ?? 0))
  const scale = (chart.convertToPixel({yAxisIndex:0}, 0) - chart.convertToPixel({yAxisIndex:0}, maximum)) / maximum
  const dx = width / totals.length
  const top = new Float64Array(totals.length).fill(height)
  const power = props.metric === 'power'
  const segments: [number, number][] = []
  for (let i = 0; i < totals.length;) {
    if (totals[i] == null) { i++; continue }
    const start = i
    while (totals[i] != null) i++
    segments.push([start, i - 1])
  }
  const barWidth = dx * (totals.length > 180 ? 1 : .8)
  for (const [layer, data] of series.entries()) {
    ctx.fillStyle = colors.value[layer]
    ctx.globalAlpha = power ? .76 : 1
    ctx.beginPath()
    for (const [start, end] of segments) {
      if (power && start < end) {
        ctx.moveTo((end + .5) * dx, top[end])
        for (let i = end - 1; i >= start; i--) ctx.lineTo((i + .5) * dx, top[i])
        for (let i = start; i <= end; i++) {
          top[i] -= (data[i] ?? 0) * scale
          ctx.lineTo((i + .5) * dx, top[i])
        }
        ctx.closePath()
      } else {
        for (let i = start; i <= end; i++) {
          const h = (data[i] ?? 0) * scale
          top[i] -= h
          ctx.fillRect((i + .5) * dx - barWidth / 2, top[i], barWidth, h)
        }
      }
    }
    if (power) ctx.fill()
  }
  if (!power) return
  ctx.globalAlpha = .9
  ctx.strokeStyle = ctx.fillStyle = text
  ctx.lineWidth = 1.4
  for (const [start, end] of segments) {
    ctx.beginPath()
    if (start === end) {
      ctx.arc((start + .5) * dx, top[start], 2.5, 0, 2 * Math.PI)
      ctx.fill()
    } else {
      for (let i = start; i <= end; i++) ctx.lineTo((i + .5) * dx, top[i])
      ctx.stroke()
    }
  }
}

function schedule() {
  if (frame || document.hidden) return
  frame = requestAnimationFrame(() => {
    frame = 0
    draw()
  })
}
onMounted(() => {
  const el = element.value!
  chart = init(el)
  chart.on('datazoom', event => {
    const { start, end } = event as { start:number; end:number }
    // 滑块只在松开时提交范围。新数据返回前，横轴与独立画布都沿用完整的旧区间。
    chart?.dispatchAction({type:'dataZoom', start:0, end:100}, {silent:true})
    const max = props.report.buckets.length - 1
    zoom(Math.round(start * max / 100), Math.round(end * max / 100))
  })
  draw()
  resize = new ResizeObserver(() => {
    if (chart?.getWidth() !== el.clientWidth || chart?.getHeight() !== el.clientHeight) {
      chart?.resize()
      schedule()
    }
  })
  resize.observe(el)
  theme = new MutationObserver(schedule)
  theme.observe(el.closest('.app')!, {attributes:true,attributeFilter:['style','data-theme']})
  document.addEventListener('visibilitychange', schedule)
})
watch(() => [props.report, props.metric, props.percent, props.light], (next, previous) => {
  anchor.value = undefined
  inspect(undefined)
  // 本地指标切换在本轮 DOM 更新后立即绘制，数据和主题的联动刷新合并到下一帧。
  if (next[0] === previous[0] && (next[1] !== previous[1] || next[2] !== previous[2])) draw(true)
  else schedule()
}, { flush:'post' })
onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', schedule)
  cancelAnimationFrame(frame)
  resize?.disconnect()
  theme?.disconnect()
  chart?.dispose()
})
</script>

<template>
  <div class="energy-chart">
    <div class="plot-heading">
      <b>{{ percent ? '占比 · %' : unit }}</b>
      <span>拖动框选时间段</span>
    </div>
    <div class="canvas" ref="element" role="img" :aria-label="(metric === 'power' ? '平均功率' : '用电量') + (percent ? '占比' : '') + '趋势'"/>
    <div class="plot" tabindex="0" role="group" aria-label="方向键查看各时段用电" @keydown="keyboard" @blur="inspect(undefined)"
      @pointermove="move" @pointerdown="begin" @pointerup="finish" @pointercancel="anchor=undefined; inspect(undefined)"
      @pointerleave="anchor == null && $event.pointerType !== 'touch' && inspect(undefined)">
      <canvas ref="layers" class="layers" aria-hidden="true" />
      <template v-if="index != null && bucket">
        <span class="marker" :style="{left:pos(index)}"/>
        <div v-if="anchor != null && anchor !== index" class="selection" :style="{
          left:pos(Math.min(index, anchor)), right:'calc(100% - '+pos(Math.max(index, anchor))+')'
        }"/>
        <div v-else class="tip" :class="{ right:index < report.buckets.length / 2 }" role="tooltip">
          <strong>{{ day.format(bucket.startedAt) }} {{ time.format(bucket.startedAt) }} – {{ time.format(Math.min(report.to, bucket.startedAt + report.bucketMs)) }}</strong>
          <template v-if="bucket.ticks && bucket.eu != null">
            <div class="total"><b>合计</b><b>{{ formatted(bucket.eu, bucket.ticks) }}</b></div>
            <div v-for="(row, i) in report.series" :key="row.key" :class="{active:active===i}">
              <i :style="{background:colors[i]}"/><span>{{ row.name }}</span>
              <b>{{ row.eu[index] == null ? '—' : formatted(row.eu[index]!, bucket.ticks) }}</b>
              <small>{{ row.eu[index] == null ? '—' : shareOf(row.eu[index]!, bucket.eu) }}</small>
            </div>
            <p v-if="bucket.partial" class="accent-text">本时间段数据不完整</p>
          </template>
          <p v-else-if="bucket.noMatch">所选分类无读数</p>
          <p v-else>{{ report.availableFrom && bucket.startedAt < report.availableFrom ? '尚未采集' : '无有效读数' }}</p>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.energy-chart {position:relative;height:var(--plot-height);min-width:0}
.canvas {width:100%;height:100%}
.plot-heading {position:absolute;left:16px;right:20px;top:12px;color:var(--muted);font-size:12px;display:flex;justify-content:space-between}
.plot {position:absolute;inset:42px 20px 76px 57px;user-select:none;cursor:crosshair;touch-action:pan-y}
.plot>* {pointer-events:none;position:absolute;top:0}
.layers {width:100%;height:100%;left:0}
.marker {height:100%;border-left:1px dashed var(--text);opacity:.8}
.selection {height:100%;background:var(--active);border-inline:1px solid var(--accent)}
.tip {z-index:2;left:4px;max-width:100%;width:292px;padding:9px 11px;background:var(--surface-2);border-radius:var(--radius-sm);border:1px solid var(--line-strong);box-shadow:var(--shadow-md);font-size:12px}
.tip.right {right:4px;left:auto}
.tip>strong {display:block;color:var(--muted);font:12px var(--font-mono);padding-bottom:4px}
.tip div {display:flex;gap:7px;align-items:center;padding:3px 0}
.tip .total {justify-content:space-between;border-block:1px solid var(--line);margin-bottom:4px}
.tip i {height:8px;width:8px;border-radius:2px;flex:none}
.tip span {white-space:nowrap;text-overflow:ellipsis;overflow:hidden;margin-right:auto}
.tip b,.tip small {font:12px var(--font-mono)}
.tip small {min-width:44px;text-align:right;color:var(--muted)}
.tip .active,.tip .active b,.tip .total b {font-weight:700}
.tip .active {color:var(--accent)}
@media(max-width:600px) {
  .tip {padding:7px}
  .tip div {padding:2px 0}
}
</style>
