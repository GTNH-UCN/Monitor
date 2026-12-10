import { pinyin } from 'pinyin-pro'
import type { Fault, IconPack, Machine, Resource, User } from './api'

const stateLabels: Record<string, string> = {
  loaded: '已加载', unloaded: '区块未加载', removed: '已移除', running: '运行中',
  idle: '待机', blocked: '已阻塞', faulted: '故障', not_applicable: '不适用', unknown: '未知',
}

const builtinFaultLabels: Record<string, string> = {
  electric_power_loss: '电力不足', steam_supply_loss: '蒸汽不足',
  structure_incomplete: '结构不完整', maintenance_failure: '维护故障', output_failure: '输出异常',
  overheat: '过热', computation_loss: '算力不足', consumable_missing: '缺少耗材', other: '其他故障',
}

const customFaultLabels: Record<string, string> = {
  stopped_running: '停止运行', chunk_unloaded: '区块卸载',
  prolonged_idle: '长时间待机', low_energy_draw: '耗能过低', machine_removed: '机器已移除',
}

const faultLabels: Record<string, string> = { ...builtinFaultLabels, ...customFaultLabels }

export const builtinFaultKindOptions = Object.entries(builtinFaultLabels)
  .map(([kind, label]) => [kind.toUpperCase(), label] as const)

export const faultKindOptions = Object.entries(faultLabels)
  .map(([kind, label]) => [kind.toUpperCase(), label] as const)

export const alertRuleTypeOptions = [
  { value: 'STOPPED_RUNNING', label: '停止运行报警', desc: '机器原本正在运行，变为非运行状态并持续超过设定秒数时报警（适合油泵、采矿机等 24 小时设备）' },
  { value: 'CHUNK_UNLOADED', label: '区块卸载报警', desc: '已加载的机器掉出加载区块并持续超过设定秒数时报警（适合监测常加载锚失效）' },
  { value: 'PROLONGED_IDLE', label: '长时间待机报警', desc: '机器持续处于待机或阻塞状态超过设定秒数时报警（适合监测产线断料或卡料）' },
  { value: 'LOW_ENERGY_DRAW', label: '耗能过低报警', desc: '机器运行中但耗能低于设定阈值并持续超过设定秒数时报警（适合监测多方块掉并行）' },
  { value: 'MACHINE_REMOVED', label: '机器移除报警', desc: '监控中的机器被拆除时立即报警' },
] as const

export const qqRouteOptions = [
  { value: 'online_private_fallback_group', label: '在线私聊优先，无人收到时回退群聊（推荐）' },
  { value: 'group_only', label: '仅推送 QQ 群' },
  { value: 'private_only', label: '仅推送在线玩家私聊' },
  { value: 'private_and_group', label: '在线私聊并同步推送 QQ 群' },
  { value: 'disabled', label: '停用推送' },
] as const

const deliveryLabels: Record<string, string> = {
  sent: '已送达', pending: '排队中', sending: '发送中', retry: '等待重试', collecting: '正在合并',
  rejected: '拒绝发送', target_unavailable: '目标暂不可用', delivery_unknown: '送达未知', suppressed: '冷却抑制',
  muted: '已静音', cancelled: '已取消', no_targets: '没有接收目标', expired: '已过期',
}

const deliveryCodeLabels: Record<string, string> = {
  fallback_not_needed: '已由在线私聊接管',
  no_target_available: '无可用推送目标',
  cooldown: '命中冷却窗口',
  muted: '已被静音规则屏蔽',
  qq_disabled: 'QQ 推送已停用',
  queue_expired: '排队超时过期',
  target_unavailable: '目标离线或拒收',
}

export const lower = (value?: string | null) => value?.toLowerCase() ?? ''
export function machineOriginalName(machine: Machine) {
  return machine.display?.name?.trim() || machine.name?.trim() || ''
}
export function machineAliasWithOriginal(alias?: string | null, original?: string | null) {
  const cleanAlias = alias?.trim() || ''
  const cleanOriginal = original?.trim() || ''
  if (!cleanAlias) return cleanOriginal || '未知机器'
  if (!cleanOriginal || cleanOriginal === cleanAlias
    || cleanAlias.endsWith(`(${cleanOriginal})`)
    || cleanAlias.endsWith(`（${cleanOriginal}）`)) {
    return cleanAlias
  }
  return `${cleanAlias} (${cleanOriginal})`
}
export function machineNameParts(machine: Machine): { primary: string; original: string } {
  const cleanAlias = machine.alias?.trim() || ''
  const cleanOriginal = machineOriginalName(machine)
  if (!cleanAlias) return { primary: cleanOriginal || '未知机器', original: '' }
  if (!cleanOriginal || cleanOriginal === cleanAlias
    || cleanAlias.endsWith(`(${cleanOriginal})`)
    || cleanAlias.endsWith(`（${cleanOriginal}）`)) {
    return { primary: cleanAlias, original: '' }
  }
  return { primary: cleanAlias, original: cleanOriginal }
}
export const machineName = (machine: Machine) =>
  machineAliasWithOriginal(machine.alias, machineOriginalName(machine))
export const machineModelLabel = (machine: Machine) => machineOriginalName(machine) || '未知机器'
export function machineModelKey(machine: Machine) {
  if (machine.modelKey) return machine.modelKey
  if (machine.metaId != null) return 'meta:' + machine.metaId
  if (machine.machineClass) return 'class:' + machine.machineClass
  return ''
}
export const faultName = (fault?: Fault) => fault
  ? faultLabels[lower(fault.faultKind ?? fault.kind)] ?? fault.faultKind ?? fault.kind ?? '未知原因'
  : '未知原因'
export const faultKindName = (kind?: string | null) => kind ? faultLabels[lower(kind)] ?? kind : ''
export const faultId = (fault: Fault) => String(fault.incidentId ?? fault.id ?? '')
export const faultEndLabel = (fault: Fault) => fault.endedAt
  ? lower(fault.endChange) === 'removed' ? '机器已移除' : '已恢复'
  : ''
export const stateName = (value?: string | null) => stateLabels[lower(value)] ?? value ?? '未知'
export const deliveryName = (value: string) => deliveryLabels[lower(value)] ?? value
export const deliveryReason = (code?: string | null) => code ? deliveryCodeLabels[lower(code)] ?? code : ''
export function machineState(machine: Machine) {
  const available = lower(machine.availability)
  return available === 'loaded' || available === '' ? lower(machine.activity) || 'unknown' : available
}
export function machineHasFault(machine: Machine) {
  return lower(machine.availability) !== 'removed'
    && (lower(machine.activity) === 'faulted' || Boolean(machine.faultKind))
}
export function machineOptionLabel(machine: Machine) {
  return `${machineName(machine)} · ${dimensionName(machine.dimension)} (${coordinates(machine)})`
}
export function isAccountBound(user: User | null) {
  return Boolean(user && user.playerId && user.qqBound === true)
}
export function missingBindingsText(user: User | null) {
  if (!user) return ''
  const missing: string[] = []
  if (!user.playerId) missing.push('Minecraft 游戏账号')
  if (!user.qqBound) missing.push('QQ 账号')
  return missing.join(' 和 ')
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
export function machineModelOptions(machines: Machine[]) {
  const map = new Map<string, { key: string; label: string; count: number }>()
  for (const machine of machines) {
    if (lower(machine.availability) === 'removed') continue
    const key = machineModelKey(machine)
    if (!key) continue
    const existing = map.get(key)
    if (existing) existing.count++
    else map.set(key, { key, label: machineModelLabel(machine), count: 1 })
  }
  return [...map.values()].sort((a, b) => a.label.localeCompare(b.label, 'zh-CN'))
}
const pinyinCache = new Map<string, { full: string; initials: string }>()
function pinyinForms(text: string) {
  let cached = pinyinCache.get(text)
  if (cached === undefined) {
    const full = pinyin(text, { toneType: 'none', nonZh: 'consecutive' }).toLowerCase().replaceAll(' ', '')
    const initials = pinyin(text, { pattern: 'first', toneType: 'none', nonZh: 'consecutive' }).toLowerCase().replaceAll(' ', '')
    cached = { full, initials }
    if (pinyinCache.size >= 4096) pinyinCache.clear()
    pinyinCache.set(text, cached)
  }
  return cached
}
/** 支持中英文子串、去空格、多词空格组合，以及中文全拼与拼音首字母缩写搜索。 */
export function matchesSearchText(haystack: string, input: string) {
  const raw = input.toLocaleLowerCase().trim()
  if (!raw) return true
  const tokens = raw.split(/\s+/).filter(Boolean)
  const lowerText = haystack.toLocaleLowerCase()
  const compactText = lowerText.replaceAll(' ', '')
  let forms: { full: string; initials: string } | null = null
  for (const token of tokens) {
    if (lowerText.includes(token) || compactText.includes(token)) continue
    if (forms === null) forms = pinyinForms(haystack)
    if (!forms.full.includes(token) && !forms.initials.includes(token)) return false
  }
  return true
}
export function matchesMachine(machine: Machine, input: string) {
  if (!input.trim()) return true
  const names = [machine.alias, machine.display?.name, machine.name].filter(Boolean).join(' ') || '未知机器'
  const meta = machine.metaId != null ? `meta:${machine.metaId} gt#${machine.metaId}` : ''
  const text = `${names} ${machine.machineClass ?? ''} ${meta} ${coordinates(machine)} ${dimensionName(machine.dimension)}`
  return matchesSearchText(text, input)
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
