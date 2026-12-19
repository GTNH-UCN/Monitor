import { shallowRef } from 'vue'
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
  { value: 'STOPPED_RUNNING', label: '停止运行', desc: '机器从运行变为停止，并持续达到设定时间时触发。' },
  { value: 'CHUNK_UNLOADED', label: '区块卸载', desc: '机器所在的区块卸载，并持续达到设定时间时触发。' },
  { value: 'PROLONGED_IDLE', label: '长时间待机', desc: '机器处于待机或阻塞状态，并持续达到设定时间时触发。' },
  { value: 'LOW_ENERGY_DRAW', label: '耗能过低', desc: '机器运行时，耗能低于设定值并持续达到设定时间时触发。' },
  { value: 'MACHINE_REMOVED', label: '机器移除', desc: '机器被拆除时立即触发。' },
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
// 列表和详情优先使用服务端按设备适配器换算的耗能，保留旧接口的兼容显示。
export function currentConsumption(machine: Machine) {
  if (machineState(machine) !== 'running') return null
  return machine.consumptionPerTick === undefined ? machine.energyPerTick : machine.consumptionPerTick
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
const stamp = new Intl.DateTimeFormat('zh-CN', { year: 'numeric', month: 'numeric', day: 'numeric',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false })
const numbers = new Intl.NumberFormat('zh-CN')
export const shortTime = (time?: number | null) => time ? stamp.format(time) : '—'
export function progressPercent(machine: Machine) {
  const total = machine.maxProgress
  return total && total > 0 && machine.progress != null
    ? Math.min(100, Math.max(0, Math.round(machine.progress * 100 / total))) : null
}
export function resourceIcon(resource: Resource | Pick<Machine, 'display' | 'icons' | 'icon' | 'iconUrl'>, pack: IconPack = 'vanilla') {
  const display = 'display' in resource ? resource.display : undefined
  const icons = display?.icons ?? resource.icons
  const path = [icons?.[pack], icons?.vanilla, display?.iconUrl, resource.iconUrl, resource.icon]
    .find(url => url?.startsWith('/') && !url.startsWith('//'))
  return path && import.meta.env.BASE_URL + path.slice(1)
}
export function resourceName(resource: Resource) {
  return resource.displayName || resource.name || resource.registryId || resource.identifier || '未知资源'
}
export function quantity(value?: string | number | null) {
  if (value == null) return '—'
  try {
    return numbers.format(BigInt(value))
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
type Transliterate = typeof import('pinyin-pro')['pinyin']
const convert = shallowRef<Transliterate>()
let loading: Promise<void> | undefined
export function prepareSearch() {
  return loading ??= import('pinyin-pro').then(module => { convert.value = module.pinyin })
    .catch(error => {
      loading = undefined
      throw error
    })
}

type Forms = { full: string; initials: string }
const pinyinCache = new Map<string, Forms>()
function forms(text: string, pinyin: Transliterate) {
  let full = '', initials = ''
  // 同一型号的坐标、编号不同，只为连续中文片段建立拼音索引。
  for (const part of text.match(/\p{Script=Han}+|[^\p{Script=Han}]+/gu) ?? []) {
    if (!/^\p{Script=Han}/u.test(part)) {
      const plain = part.replaceAll(' ', '')
      full += plain
      initials += plain
      continue
    }
    let cached = pinyinCache.get(part)
    if (!cached) {
      const syllables = pinyin(part, { toneType: 'none', type: 'array' })
      cached = { full: syllables.join(''), initials: syllables.map(word => word[0]).join('') }
      if (pinyinCache.size >= 4096) pinyinCache.delete(pinyinCache.keys().next().value!)
      pinyinCache.set(part, cached)
    }
    full += cached.full
    initials += cached.initials
  }
  return {full, initials}
}

interface SearchRecord { text: string; compact: string; forms?: Forms }
function record(text: string): SearchRecord {
  text = text.toLowerCase()
  return { text, compact: text.replaceAll(' ', '') }
}
function tokens(input: string) {
  return input.toLowerCase().trim().split(/\s+/).filter(Boolean)
}
function matches(row: SearchRecord, terms: string[]) {
  for (const token of terms) {
    if (row.text.includes(token) || row.compact.includes(token)) continue
    if (!/[a-z]/.test(token)) return false
    if (!row.forms) {
      const pinyin = convert.value
      if (!pinyin) {
        void prepareSearch().catch(error => console.error('拼音词库加载失败', error))
        return false
      }
      row.forms = forms(row.text, pinyin)
    }
    if (!row.forms.full.includes(token) && !row.forms.initials.includes(token)) return false
  }
  return true
}

export function matchesSearchText(haystack: string, input: string) {
  return !input.trim() || matches(record(haystack), tokens(input))
}
const index = new WeakMap<Machine, SearchRecord>()
function machineSearch(machine: Machine) {
  let value = index.get(machine)
  if (value) return value
  const names = [machine.alias, machine.display?.name, machine.name].filter(Boolean).join(' ') || '未知机器'
  const meta = machine.metaId != null ? 'meta:' + machine.metaId + ' gt#' + machine.metaId : ''
  value = record([names, machine.machineClass ?? '', meta, coordinates(machine), dimensionName(machine.dimension)].join(' '))
  index.set(machine, value)
  return value
}
export function machineMatcher(input: string) {
  const terms = tokens(input)
  return (machine: Machine) => !terms.length || matches(machineSearch(machine), terms)
}
export function matchesMachine(machine: Machine, input: string) {
  return machineMatcher(input)(machine)
}

let warmId = 0
export function warmMachineSearch(machines: Machine[]) {
  const id = ++warmId
  let pos = 0
  const schedule = (fn: () => void) => window.requestIdleCallback
    ? window.requestIdleCallback(fn, { timeout: 1000 }) : window.setTimeout(fn, 32)
  const batch = () => {
    if (warmId !== id || !convert.value || document.hidden) return
    const end = performance.now() + 4
    while (pos < machines.length && performance.now() < end) {
      const row = machineSearch(machines[pos++])
      row.forms ??= forms(row.text, convert.value)
    }
    if (pos < machines.length) schedule(batch)
  }
  if (machines.length) schedule(() => {
    if (id === warmId && !document.hidden) void prepareSearch().then(batch)
      .catch(error => console.error('拼音索引预加载失败', error))
  })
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
