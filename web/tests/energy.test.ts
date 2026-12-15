import { prepareSearch } from '../src/display'
import { expect, test } from 'vitest'
import type { Machine } from '../src/api'
import { flowGraph, flowRows } from '../src/energy'

const now = 1700000000000
await prepareSearch()

const base: Machine = {
  machineId:'A', dimension:0, x:0, y:0, z:0, availability:'LOADED', activity:'RUNNING', energyKind:'EU',
  machineTypeKey:'basicmachine.circuitassembler', machineTypeName:'电路组装机', observedAt:now, voltageTier:1,
  metaId:1180, name:'Basic Circuit Assembler', alias:'一线', display:{name:'基础电路组装机'}, consumptionPerTick:'30',
}
const higher: Machine = {
  ...base, machineId:'B', metaId:12096, name:'Legendary Circuit Architect', display:{name:'传奇电路缔造者'},
  voltageTier:14, groupId:'5', alias:'二线', consumptionPerTick:'9007199254740993',
}
const voltage = (m: Machine) => m.energyKind === 'STEAM' ? '蒸汽' : m.voltageTier === 1 ? 'LV' : 'MAX'

test('跨电压、不同注册名与别名按种类合并，流带及两端功耗合计精确一致', () => {
  const second = {...base, machineId:'C'}
  const other = {...base, machineId:'D', machineTypeKey:'basicmachine.assembler', machineTypeName:'组装机'}
  const rows = flowRows([base, higher, second, other], voltage, 'eu', '', now)
  const graph = flowGraph(rows)
  expect(graph.right).toHaveLength(2)
  expect(graph.right[0]).toMatchObject({ count:3, name:'电路组装机', value:9007199254741053n })
  expect(graph.total).toBe(9007199254741083n)
  expect(graph.links).toHaveLength(3)
  for (const items of [graph.left, graph.right, graph.links, rows]) {
    expect(items.reduce((sum, row) => sum + row.value, 0n)).toBe(graph.total)
  }
})

test('机型名、中文拼音和原文均可查询，不按相同翻译名称错误合并', () => {
  for (const q of ['电路组装机', 'dlzzj', 'dianluzuzhuangji']) {
    expect(flowRows([base, higher], voltage, 'eu', q, now)).toHaveLength(2)
  }
  for (const q of ['传奇电路缔造者', 'Legendary Circuit', 'cqdl dzz']) {
    expect(flowRows([base, higher], voltage, 'eu', q, now).map(row => row.m.machineId)).toEqual(['B'])
  }
  const unknown = [base,higher].map(m => ({...m, machineTypeKey:'meta:' + m.metaId, display:{name:'重名机'}}))
  expect(flowGraph(flowRows(unknown, voltage, 'eu', '', now)).right).toHaveLength(2)
})

test('蒸汽与电力分开统计，卸载、过期、缺测不沿用历史功耗，按台数排除移除机器', () => {
  const machines = [base, {...base, energyKind:'STEAM', consumptionPerTick:'160'},
    {...base, observedAt:now - 61000}, {...base, availability:'UNKNOWN'}, {...base, availability:'UNLOADED'},
    {...base, dataQuality:'stale'}, {...base, energyPerTick:'200', consumptionPerTick:null},
    {...base, activity:'IDLE'}, {...base, availability:'REMOVED'}]
  const rows = flowRows(machines, voltage, 'eu', '', now)
  expect(rows.map(r => r.load)).toEqual([30n,null,null,null,null,null,0n])
  expect(flowGraph(rows).total).toBe(30n)
  expect(flowGraph(flowRows(machines, voltage, 'steam', '', now)).total).toBe(160n)
  expect(flowGraph(flowRows(machines, voltage, 'count', '', now)).total).toBe(8n)
  const stale = flowGraph(flowRows([base], voltage, 'eu', '', now + 61000))
  expect(stale.links).toHaveLength(0)
  expect(stale.total).toBe(0n)
  expect(stale.right[0].count).toBe(1)
})
