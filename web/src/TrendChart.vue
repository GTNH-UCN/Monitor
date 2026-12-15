<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { init, use, type ComposeOption, type EChartsType } from 'echarts/core'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import {
  DataZoomInsideComponent, DataZoomSliderComponent, GridSimpleComponent, TooltipComponent,
  type DataZoomComponentOption, type GridComponentOption, type TooltipComponentOption,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

use([LineChart, DataZoomInsideComponent, DataZoomSliderComponent, GridSimpleComponent, TooltipComponent, CanvasRenderer])

const props = defineProps<{ points: [number, number | null][]; label: string; daily?: boolean }>()
const element = ref<HTMLDivElement>()
let chart: EChartsType | undefined
let resize: ResizeObserver | undefined
let themeObserver: MutationObserver | undefined
let lastModel = ''
let hadData = false

function parseHex(value: string, fallback: [number, number, number]): [number, number, number] {
  const clean = value.trim()
  if (/^#[\da-f]{6}$/i.test(clean)) {
    return [
      Number.parseInt(clean.slice(1, 3), 16),
      Number.parseInt(clean.slice(3, 5), 16),
      Number.parseInt(clean.slice(5, 7), 16),
    ]
  }
  return fallback
}

function blend(first: string, second: string, ratio: number) {
  const a = parseHex(first, [238, 241, 245])
  const b = parseHex(second, [19, 22, 27])
  const channels = a.map((v, i) => Math.round(v * ratio + b[i] * (1 - ratio)))
  return '#' + channels.map(channel => channel.toString(16).padStart(2, '0')).join('')
}

function rgba(hex: string, alpha: number) {
  const [r, g, b] = parseHex(hex, [229, 169, 60])
  return `rgba(${r}, ${g}, ${b}, ${alpha})`
}

let frame = 0
let resizePending = false
let dataPending = false
function schedule(resizeOnly = false) {
  if (resizeOnly) resizePending = true
  else dataPending = true
  if (frame || document.hidden) return
  frame = requestAnimationFrame(() => {
    frame = 0
    if (resizePending) chart?.resize()
    if (dataPending) update()
    resizePending = dataPending = false
  })
}
function redraw() { schedule() }

function update() {
  if (!element.value || !chart) return
  const css = getComputedStyle(element.value)
  const foreground = css.getPropertyValue('--text').trim() || '#eef1f5'
  const panel = css.getPropertyValue('--panel').trim() || '#13161b'
  const accent = css.getPropertyValue('--accent').trim() || '#e5a93c'
  const good = css.getPropertyValue('--good').trim() || '#34d399'
  const fault = css.getPropertyValue('--fault').trim() || '#f26457'
  const seriesColor = props.daily ? fault : props.label === '运行率' ? good : accent
  const text = blend(foreground, panel, 0.62)
  const splitColor = blend(foreground, panel, 0.1)
  const axisLineColor = blend(foreground, panel, 0.18)

  const options: ComposeOption<LineSeriesOption | DataZoomComponentOption | GridComponentOption | TooltipComponentOption> = {
    animation: false,
    useUTC: props.daily,
    textStyle: { color: text, fontFamily: 'ui-monospace, Consolas, monospace', fontSize: 11 },
    grid: { left: 48, right: 20, top: 18, bottom: 44 },
    xAxis: {
      type: 'time',
      axisLine: { lineStyle: { color: axisLineColor } },
      axisTick: { show: false },
      axisLabel: { color: text, hideOverlap: true, margin: 10 },
      splitLine: { show: false },
    },
    yAxis: {
      type: 'value',
      max: props.label === '运行率' ? 100 : undefined,
      min: 0,
      axisLabel: {
        color: text,
        formatter: props.label === '运行率' ? '{value}%' : '{value}',
      },
      splitLine: { lineStyle: { color: splitColor, type: 'dashed' } },
    },
    tooltip: {
      trigger: 'axis',
      renderMode: 'richText',
      backgroundColor: blend(panel, foreground, 0.94),
      borderColor: axisLineColor,
      borderWidth: 1,
      textStyle: { color: foreground, fontSize: 12 },
      axisPointer: {
        lineStyle: { color: rgba(seriesColor, 0.5), type: 'dashed' },
      },
    },
    series: [{
      type: 'line',
      name: props.label,
      data: props.points,
      itemStyle: { color: seriesColor },
      lineStyle: { width: 2, color: seriesColor },
      areaStyle: {
        color: {
          type: 'linear',
          x: 0,
          y: 0,
          x2: 0,
          y2: 1,
          colorStops: [
            { offset: 0, color: rgba(seriesColor, 0.24) },
            { offset: 1, color: rgba(seriesColor, 0.01) },
          ],
        },
      },
      connectNulls: false,
      showSymbol: props.daily,
      symbolSize: 6,
      step: props.label === '运行率' ? 'end' : undefined,
    }],
  }

  if (!hadData || lastModel !== props.label) {
    options.dataZoom = [
      { type: 'inside', xAxisIndex: 0 },
      {
        type: 'slider',
        xAxisIndex: 0,
        height: 16,
        bottom: 4,
        borderColor: 'transparent',
        backgroundColor: blend(panel, foreground, 0.93),
        fillerColor: rgba(seriesColor, 0.2),
        handleStyle: { color: seriesColor, borderColor: seriesColor },
        dataBackground: {
          lineStyle: { color: rgba(seriesColor, 0.35) },
          areaStyle: { color: rgba(seriesColor, 0.1) },
        },
        textStyle: { color: text, fontSize: 10 },
      },
    ]
  }
  chart.setOption(options)
  lastModel = props.label
  hadData = true
}

onMounted(async () => {
  await nextTick()
  if (!element.value) return
  chart = init(element.value)
  document.addEventListener('visibilitychange', redraw)
  resize = new ResizeObserver(() => schedule(true))
  resize.observe(element.value)
  const app = element.value.closest('.app')
  if (app) {
    themeObserver = new MutationObserver(redraw)
    themeObserver.observe(app, { attributes: true, attributeFilter: ['data-theme', 'style'] })
  }
  update()
})

watch(() => [props.points, props.label], redraw)
onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', redraw)
  cancelAnimationFrame(frame)
  resize?.disconnect()
  themeObserver?.disconnect()
  chart?.dispose()
})
</script>

<template>
  <div ref="element" class="trend-chart" role="img" :aria-label="label + '变化趋势'" />
</template>
