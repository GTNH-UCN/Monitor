import type { Machine } from './api'
import type { TimeRange } from './components/TimeRangeBar.vue'

export type EnergyGroup = 'voltage' | 'type'
export type EnergyMetric = 'power' | 'energy'
export interface Category {
  key: string
  name: string
  metaId?: number
}
export interface EnergyRank extends Category {
  totalEu: string
  display?: Machine['display']
  iconUrl?: string
}
export interface EnergyReport {
  from: number
  to: number
  bucketMs: number
  availableFrom?: number
  availableTo?: number
  averageEut?: number | null
  peakEut?: number | null
  peakAt?: number
  totalEu: string
  buckets: { startedAt: number; ticks: number; eu?: string | null; partial: boolean; noMatch?: boolean }[]
  series: (Category & { eu: (string | null)[] })[]
  ranking: EnergyRank[]
}

// 绘图按索引对齐时间和分类；错位或损坏的数据不能当作正常的零耗电。
export function validEnergyReport(report: EnergyReport) {
  const validEu = (value: unknown) => typeof value === 'string' && /^\d+$/.test(value) && Number.isFinite(Number(value))
  const validCategory = (row: Category) => typeof row?.key === 'string' && typeof row.name === 'string'
  return report?.to > report?.from && report.bucketMs > 0 && validEu(report.totalEu)
    && Array.isArray(report.buckets) && report.buckets.every(bucket => Number.isFinite(bucket?.startedAt)
      && (bucket.noMatch === undefined || bucket.noMatch === false || bucket.noMatch === true && bucket.ticks === 0)
      && Number.isInteger(bucket.ticks) && (bucket.ticks > 0 ? validEu(bucket.eu) : bucket.ticks === 0))
    && Array.isArray(report.ranking) && report.ranking.every(row => validCategory(row) && validEu(row.totalEu))
    && Array.isArray(report.series) && report.series.every(row => validCategory(row) && Array.isArray(row.eu)
      && row.eu.length === report.buckets.length && row.eu.every(value => value == null || validEu(value)))
}

export function energyRange(range: number | TimeRange, now: number): TimeRange {
  if (typeof range !== 'number') return range
  // 留出一个 10 秒桶，避免将仍在入库的末尾误报为低负载。
  const end = Math.floor(now / 10_000) * 10_000 - 10_000
  return [end - range * 3600_000, end]
}

export function energyQuery(range: TimeRange, group: EnergyGroup, scope: Partial<Record<EnergyGroup, Category>>) {
  const query = new URLSearchParams({ from: String(range[0]), to: String(range[1]), groupBy: group })
  if (scope.voltage) query.set('voltageTier', scope.voltage.key)
  if (scope.type) query.set('machineTypeKey', scope.type.key)
  return '/statistics/energy?' + query
}

const prefixes = ['', 'k', 'M', 'G', 'T', 'P', 'E', 'Z', 'Y']
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })

/** 图表和摘要采用 1000 进制，完整的 EU 整数另用原始十进制字符串展示。 */
export function scaled(value: number | string, unit = '') {
  let n = Number(value), i = 0
  while (n >= 999.995 && i < prefixes.length - 1) {
    i++
    n /= 1000
  }
  const digits = n > 0 && n < .01 ? '<0.01' : n >= 1000 ? n.toExponential(2) : number.format(n)
  return digits + (unit ? ' ' : '') + prefixes[i] + unit
}

export function percentage(value: number | string, total: number | string) {
  return Number(total) ? 100 * Number(value) / Number(total) : 0
}

export function shareOf(value: number | string, total: number | string) {
  const fraction = percentage(value, total)
  return fraction > 0 && fraction < .1 ? '<0.1%' : fraction.toFixed(1) + '%'
}

// 电压按 GT 等级固定色相。型号以注册键选色，同名和排序变化都不影响归属。
const voltageHues = [125, 223, 5, 42, 198, 154, 269, 324, 177, 80, 245, 22, 343, 65, 300, 114]
export function energyColor(group: EnergyGroup, key: string, light: boolean) {
  if (key === '__other__' || key === '-1') return light ? '#64748b' : '#94a3b8'
  let hue = voltageHues[Number(key)]
  if (group === 'type' || hue == null) {
    let hash = 0
    for (const char of key) hash = (Math.imul(hash, 31) + char.charCodeAt(0)) | 0
    hue = Math.abs(hash * 137) % 360
  }
  return 'hsl(' + hue + ',' + (light ? '74%,40%' : '76%,63%') + ')'
}

export function energyData(report: EnergyReport, metric: EnergyMetric, percent: boolean) {
  const totals = report.buckets.map(b => !b.ticks || b.eu == null ? null : Number(b.eu))
  const values = (data: (string | number | null)[]) => data.map((eu, i) => {
    const total = totals[i]
    if (total == null || eu == null) return null
    if (percent) return percentage(eu, total)
    return Number(eu) / (metric === 'power' ? report.buckets[i].ticks : 1)
  })
  return { totals: values(totals), series: report.series.map(row => values(row.eu)) }
}
