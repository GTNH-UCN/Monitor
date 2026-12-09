import { pinyin } from 'pinyin-pro'
import type { Fault, IconPack, Machine, Resource } from './api'

const stateLabels: Record<string, string> = {
  loaded: '已加载', unloaded: '区块未加载', removed: '已移除', running: '运行中',
  idle: '待机', blocked: '已阻塞', faulted: '故障', not_applicable: '不适用', unknown: '未知',
}

const faultLabels: Record<string, string> = {
  electric_power_loss: '电力不足', steam_supply_loss: '蒸汽不足',
  structure_incomplete: '结构不完整', maintenance_failure: '维护故障', output_failure: '输出异常',
  overheat: '过热', computation_loss: '算力不足', consumable_missing: '缺少耗材', other: '其他故障',
}

export const faultKindOptions = Object.entries(faultLabels).map(([kind, label]) => [kind.toUpperCase(), label] as const)

const deliveryLabels: Record<string, string> = {
  sent: '已送达', pending: '排队中', sending: '发送中', retry: '等待重试', collecting: '正在合并',
  rejected: '拒绝发送', target_unavailable: '目标暂不可用', delivery_unknown: '送达未知', suppressed: '冷却抑制',
  muted: '已静音', cancelled: '已取消', no_targets: '没有接收目标', expired: '已过期',
}

export const lower = (value?: string | null) => value?.toLowerCase() ?? ''
export const machineName = (machine: Machine) => machine.alias || machine.display?.name || machine.name || '未知机器'
export const faultName = (fault?: Fault) => fault
  ? faultLabels[lower(fault.faultKind ?? fault.kind)] ?? fault.faultKind ?? fault.kind ?? '未知原因'
  : '未知原因'
export const faultId = (fault: Fault) => String(fault.incidentId ?? fault.id ?? '')
export const stateName = (value?: string | null) => stateLabels[lower(value)] ?? value ?? '未知'
export const deliveryName = (value: string) => deliveryLabels[lower(value)] ?? value
export function machineState(machine: Machine) {
  const available = lower(machine.availability)
  return available === 'loaded' || available === '' ? lower(machine.activity) || 'unknown' : available
}
export function dimensionName(dimension: number) {
  return dimension === 0 ? '主世界' : dimension === -1 ? '下界' : dimension === 1 ? '末地' : `维度 ${dimension}`
}
export const coordinates = (machine: Machine) => `${machine.x}, ${machine.y}, ${machine.z}`
export const teleportCommand = (machine: Machine) => `/gtmon tp ${machine.machineId}`
export const shortTime = (time?: number | null) => time ? new Date(time).toLocaleString('zh-CN', { hour12: false }) : '—'
export function progressPercent(machine: Machine) {
  const total = machine.maxProgress
  return total && total > 0 && machine.progress != null
    ? Math.min(100, Math.max(0, Math.round(machine.progress * 100 / total))) : null
}
export function resourceIcon(resource: Resource | Machine, pack: IconPack = 'vanilla') {
  const display = 'display' in resource ? resource.display : undefined
  const icons = display?.icons ?? resource.icons
  return [icons?.[pack], icons?.vanilla, display?.iconUrl, resource.iconUrl, resource.icon]
    .find(url => url?.startsWith('/') && !url.startsWith('//'))
}
export function resourceName(resource: Resource) {
  return resource.displayName || resource.name || resource.registryId || resource.identifier || '未知资源'
}
export function quantity(value?: string | number | null) {
  if (value == null) return '—'
  try {
    return BigInt(value).toLocaleString('zh-CN')
  } catch {
    return String(value)
  }
}
export function duration(milliseconds: number) {
  const total = Math.max(0, Math.floor(milliseconds / 1000))
  if (total < 60) return `${total} 秒`
  const hours = Math.floor(total / 3600)
  const minutes = Math.floor((total % 3600) / 60)
  return hours ? `${hours} 小时 ${minutes} 分钟` : `${minutes} 分钟`
}
const pinyinCache = new Map<string, string>()
export function matchesMachine(machine: Machine, input: string) {
  const term = input.toLocaleLowerCase().trim()
  if (!term) return true
  const names = [machine.alias, machine.display?.name, machine.name].filter(Boolean).join(' ') || '未知机器'
  const text = `${names} ${machine.machineClass ?? ''} ${coordinates(machine)} ${dimensionName(machine.dimension)}`
    .toLocaleLowerCase()
  if (text.includes(term) || text.replaceAll(' ', '').includes(term.replaceAll(' ', ''))) return true
  let alternative = pinyinCache.get(names)
  if (alternative === undefined) {
    alternative = pinyin(names, { toneType: 'none', nonZh: 'consecutive' }).toLowerCase().replaceAll(' ', '')
    if (pinyinCache.size >= 4096) pinyinCache.clear()
    pinyinCache.set(names, alternative)
  }
  return alternative.includes(term.replaceAll(' ', ''))
}

export interface ThemeColors { background: string; panel: string; text: string; accent: string }
function luminance(hex: string) {
  const rgb = [1, 3, 5].map(index => Number.parseInt(hex.slice(index, index + 2), 16) / 255)
  return rgb.reduce((sum, channel, index) => sum + [0.2126, 0.7152, 0.0722][index]
    * (channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4), 0)
}
function contrast(a: string, b: string) {
  const one = luminance(a) + 0.05
  const two = luminance(b) + 0.05
  return Math.max(one, two) / Math.min(one, two)
}
export function validTheme(theme: ThemeColors) {
  return [theme.background, theme.panel, theme.text, theme.accent].every(value => /^#[\da-f]{6}$/i.test(value))
    && contrast(theme.background, theme.text) >= 4.5 && contrast(theme.panel, theme.text) >= 4.5
    && contrast(theme.panel, theme.accent) >= 3
}

export const lightSurface = (panel: string) => luminance(panel) > 0.28
