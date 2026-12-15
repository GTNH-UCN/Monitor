import type { Machine } from './api'
import { lower, machineModelLabel, machineState, matchesSearchText } from './display'

export type FlowMode = 'eu' | 'steam' | 'count'
export interface FlowKey { left?: string; right?: string }
export interface FlowRow {
  m: Machine
  left: string
  right: string
  name: string
  load: bigint | null
  value: bigint
}

// 服务端采样最大间隔为 15 秒。断连期间最多保留一分钟，避免继续累加旧的功耗。
function loadOf(m: Machine, now: number): bigint | null {
  if (lower(m.availability) !== 'loaded' || m.dataQuality === 'stale' || !(m.observedAt >= now - 60_000)) return null
  const state = machineState(m)
  if (state === 'idle' || state === 'blocked' || state === 'faulted') return 0n
  // GT 单方块和多方块耗电的符号相反，使用服务端按适配器判定的消耗量。
  const raw = m.consumptionPerTick
  if (state !== 'running' || raw == null || !/^\d+$/.test(raw)) return null
  return BigInt(raw)
}

export function flowRows(machines: Machine[], voltage: (m: Machine) => string, mode: FlowMode, query: string, now: number) {
  const rows: FlowRow[] = []
  const search = new Map<string, boolean>()
  for (const m of machines) {
    if (lower(m.availability) === 'removed' || (mode !== 'count' && lower(m.energyKind) !== mode)) continue
    const right = m.machineTypeKey || m.modelKey || (m.metaId != null ? 'meta:' + m.metaId : m.machineId)
    const name = right.startsWith('meta:') ? machineModelLabel(m) : m.machineTypeName || machineModelLabel(m)
    if (query) {
      const names = [name, m.display?.name, m.name].join(' ')
      if (!search.has(names)) search.set(names, matchesSearchText(names, query))
      if (!search.get(names)) continue
    }
    const load = loadOf(m, now)
    rows.push({m, left:voltage(m), right, name, load, value:mode === 'count' ? 1n : load ?? 0n})
  }
  return rows
}

interface FlowNode {
  side: 'left' | 'right'
  id: string
  name: string
  key: FlowKey
  machine: Machine
  value: bigint
  count: number
  missing: number
  color: string
  center: number
  size: number
  offset: number
}

const colors = ['--accent', '--eu', '--good', '--steam', '--fault', '--muted']
function aggregate(rows: FlowRow[], side: FlowNode['side']) {
  const nodes = new Map<string, FlowNode>()
  for (const row of rows) {
    const id = row[side]
    let node = nodes.get(id)
    if (!node) {
      node = {
        id, side, name:side === 'left' ? id : row.name, key:{[side]:id}, machine:row.m,
        value:0n, count:0, missing:0, color:'', center:0, size:0, offset:0,
      }
      nodes.set(id, node)
    }
    node.value += row.value
    node.count++
    if (row.load === null) node.missing++
  }
  return Array.from(nodes.values()).sort((a,b) => Number(b.value - a.value) || a.name.localeCompare(b.name, 'zh-CN'))
}

// 只为绘图转换为浮点数，节点、流带、明细合计始终按整数计算。
export function flowGraph(rows: FlowRow[]) {
  const left = aggregate(rows, 'left')
  const right = aggregate(rows, 'right')
  const height = Math.max(390, left.length * 56, right.length * 32)
  const paths = new Map(left.map(node => [node.id, new Map<string, bigint>()]))
  let total = 0n
  for (const row of rows) {
    const band = paths.get(row.left)!
    band.set(row.right, (band.get(row.right) ?? 0n) + row.value)
    total += row.value
  }

  // 最小行高保证小负载与零功耗机型仍可点选，二分求两端都放得下的统一流带比例。
  const rowHeight = (node: FlowNode, scale: number) =>
    Math.max(node.side === 'left' ? 52 : 29, Number(node.value) * scale + 6)
  let scale = 0, upper = total ? height * .62 / Number(total) : 0
  for (let i = 0; i < 16; i++) {
    const trial = (scale + upper) / 2
    if ([left,right].every(list => list.reduce((sum,n) => sum + rowHeight(n,trial), 0) <= height)) scale = trial
    else upper = trial
  }
  for (const list of [left,right]) {
    const extra = (height - list.reduce((sum,n) => sum + rowHeight(n,scale), 0)) / (list.length || 1)
    let start = 0
    for (const [i,n] of list.entries()) {
      n.color = 'var(' + colors[i % colors.length] + ')'
      const space = rowHeight(n,scale) + extra
      n.size = Number(n.value) * scale
      n.center = start + space / 2
      n.offset = n.center - n.size / 2
      start += space
    }
  }
  const links = []
  for (const l of left) for (const r of right) {
    const value = paths.get(l.id)!.get(r.id)
    if (!value) continue
    const width = Number(value) * scale, y = l.offset, z = r.offset
    links.push({value, color:l.color, key:{left:l.id, right:r.id},
      d:`M0 ${y} C180 ${y} 180 ${z} 360 ${z} v${width} C180 ${z+width} 180 ${y+width} 0 ${y+width} Z`})
    l.offset += width
    r.offset += width
  }
  return {left, right, height, links, total}
}
