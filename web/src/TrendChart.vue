<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { init, use, type ComposeOption, type EChartsType } from 'echarts/core'
import { LineChart, type LineSeriesOption } from 'echarts/charts'
import { DataZoomInsideComponent, DataZoomSliderComponent, GridSimpleComponent, TooltipComponent,
  type DataZoomComponentOption, type GridComponentOption, type TooltipComponentOption } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

// TooltipComponent 注册坐标指示器，这里只需要网格的坐标功能。
use([LineChart, DataZoomInsideComponent, DataZoomSliderComponent, GridSimpleComponent, TooltipComponent, CanvasRenderer])
const props = defineProps<{ points: [number, number | null][]; label: string; daily?: boolean }>()
const element = ref<HTMLDivElement>()
let chart: EChartsType | undefined
let resize: ResizeObserver | undefined
let themeObserver: MutationObserver | undefined
let lastModel = ''
let hadData = false

function blend(first: string, second: string, ratio: number) {
  // ECharts 解析 Canvas 样式，直接传入 RGB 避免依赖 CSS color-mix 支持。
  const channels = [1, 3, 5].map(offset => Math.round(
    Number.parseInt(first.slice(offset, offset + 2), 16) * ratio
      + Number.parseInt(second.slice(offset, offset + 2), 16) * (1 - ratio),
  ))
  return '#' + channels.map(channel => channel.toString(16).padStart(2, '0')).join('')
}

function update() {
  if (!element.value || !chart) return
  const css = getComputedStyle(element.value)
  const foreground = css.getPropertyValue('--text').trim()
  const panel = css.getPropertyValue('--panel').trim()
  const text = blend(foreground, panel, .68)
  const accent = css.getPropertyValue('--accent').trim()
  const options: ComposeOption<LineSeriesOption | DataZoomComponentOption | GridComponentOption | TooltipComponentOption> = {
    animation: false,
    useUTC: props.daily,
    textStyle: { color: text },
    grid: { left: 50, right: 16, top: 16, bottom: 42 },
    xAxis: { type: 'time', axisLabel: { color: text, hideOverlap: true } },
    yAxis: { type: 'value', axisLabel: { color: text }, splitLine: { lineStyle: { color: blend(foreground, panel, .16) } } },
    tooltip: { trigger: 'axis', renderMode: 'richText' },
    series: [{ type: 'line', name: props.label, data: props.points, itemStyle: { color: accent }, connectNulls: false,
      showSymbol: props.daily, step: props.label === '运行率' ? 'end' : undefined }],
  }
  if (!hadData || lastModel !== props.label) {
    options.dataZoom = [{ type: 'inside', xAxisIndex: 0 }, { type: 'slider', xAxisIndex: 0, height: 15, bottom: 3 }]
  }
  chart.setOption(options)
  lastModel = props.label
  hadData = true
}

onMounted(async () => {
  await nextTick()
  if (!element.value) return
  chart = init(element.value)
  resize = new ResizeObserver(() => {
    chart?.resize()
    update()
  })
  resize.observe(element.value)
  const app = element.value.closest('.app')
  if (app) {
    themeObserver = new MutationObserver(update)
    themeObserver.observe(app, { attributes: true, attributeFilter: ['data-theme', 'style'] })
  }
  update()
})
watch(() => [props.points, props.label], update)
onBeforeUnmount(() => {
  resize?.disconnect()
  themeObserver?.disconnect()
  chart?.dispose()
})
</script>

<template>
  <div ref="element" class="trend-chart" role="img" :aria-label="label + '变化趋势'" />
</template>
