import { expect, test } from 'vitest'
import type { Machine } from '../src/api'
import {
  currentConsumption, machineModelOptions, machineName, machineNameParts, machineState, matchesMachine, matchesSearchText,
  prepareSearch, progressPercent, quantity, validTheme,
} from '../src/display'
import { computeTrimTransform } from '../src/utils/iconTrim'

await prepareSearch()

const machine: Machine = {
  machineId: 'd56464f7-4862-41f4-a4de-d3e231d88d01', dimension: 0, x: -948, y: 64, z: -1038,
  name: '大型蒸汽研磨机', availability: 'UNLOADED', activity: 'RUNNING', energyKind: 'STEAM',
  observedAt: 1, progress: 70, maxProgress: 120,
}

test('未加载状态优先于上次运行状态，支持中文、拼音与坐标定位', () => {
  expect(machineState(machine)).toBe('unloaded')
  expect(progressPercent(machine)).toBe(58)
  expect(matchesMachine(machine, 'zhengqi')).toBe(true)
  expect(matchesMachine(machine, '-948,64,-1038')).toBe(true)
  expect(matchesMachine(machine, '锅炉')).toBe(false)
})

test('设置别名后仍可按原英文名、中文名和中文拼音查询', () => {
  const located = { ...machine, alias: '矿场一号', name: 'Large Steam Macerator', display: { name: '大型蒸汽研磨机' } }
  for (const query of ['矿场一号', 'steam macerator', '蒸汽研磨机', 'zhengqiyanmoji', 'dxzqymj', 'kcyh']) {
    expect(matchesMachine(located, query)).toBe(true)
  }
})

test('通用搜索支持全拼、首字母缩写与多词组合，并能按型号聚合并排序', () => {
  expect(matchesSearchText('LV 电动泵 meta:1140', 'ddb')).toBe(true)
  expect(matchesSearchText('LV 电动泵 meta:1140', 'lv ddb')).toBe(true)
  expect(matchesSearchText('进阶离心机 meta:362', 'jjlxj')).toBe(true)
  expect(matchesSearchText('进阶离心机 meta:362', 'hv ddb')).toBe(false)

  const models = machineModelOptions([
    { ...machine, machineId: '1', metaId: 1140, name: 'LV 电动泵', availability: 'LOADED' },
    { ...machine, machineId: '2', metaId: 1140, name: 'LV 电动泵', availability: 'LOADED' },
    { ...machine, machineId: '3', metaId: 1141, name: 'MV 电动泵', availability: 'REMOVED' },
    { ...machine, machineId: '4', metaId: 362, name: '进阶离心机', availability: 'LOADED' },
  ])
  expect(models).toHaveLength(2)
  expect(models.find(m => m.key === 'meta:1140')?.count).toBe(2)
  expect(models.find(m => m.key === 'meta:1141')).toBeUndefined()
})

test('大整数保持精度，自定义配色拒绝不可读组合', () => {
  expect(quantity('9007199254740993').replaceAll(',', '')).toBe('9007199254740993')
  expect(validTheme({ background: '#18212b', panel: '#202c38', text: '#e6edf3', accent: '#d8aa62' })).toBe(true)
  expect(validTheme({ background: '#111111', panel: '#222222', text: '#222222', accent: '#ffffff' })).toBe(false)
})

test('透明边距较大的图标自动计算居中放大系数，已满幅图标保持原样', () => {
  const padded = computeTrimTransform(64, 64, 18, 16, 46, 47)
  expect(padded.scale).toBeCloseTo(1.8, 2)
  expect(Math.abs(padded.tx)).toBeLessThan(1.5)
  expect(Math.abs(padded.ty)).toBeLessThan(1.5)

  const filled = computeTrimTransform(64, 64, 2, 2, 61, 61)
  expect(filled).toEqual({ scale: 1, tx: 0, ty: 0 })

  const tinyPlaceholder = computeTrimTransform(1, 1, 0, 0, 0, 0)
  expect(tinyPlaceholder).toEqual({ scale: 1, tx: 0, ty: 0 })
})

test('设置机器别名后附带括号展示原名，且避免重复括号', () => {
  expect(machineName(machine)).toBe('大型蒸汽研磨机')
  expect(machineNameParts(machine)).toEqual({ primary: '大型蒸汽研磨机', original: '' })

  const aliased = { ...machine, alias: '石油蒸馏', name: 'Distillation Tower', display: { name: '进阶蒸馏室' } }
  expect(machineName(aliased)).toBe('石油蒸馏 (进阶蒸馏室)')
  expect(machineNameParts(aliased)).toEqual({ primary: '石油蒸馏', original: '进阶蒸馏室' })

  const rawOnly = { ...machine, alias: '石油蒸馏', name: '进阶蒸馏室' }
  expect(machineName(rawOnly)).toBe('石油蒸馏 (进阶蒸馏室)')

  const sameAsOriginal = { ...machine, alias: '进阶蒸馏室', display: { name: '进阶蒸馏室' } }
  expect(machineName(sameAsOriginal)).toBe('进阶蒸馏室')
  expect(machineNameParts(sameAsOriginal)).toEqual({ primary: '进阶蒸馏室', original: '' })

  const alreadyHalfWidth = { ...machine, alias: '石油蒸馏 (进阶蒸馏室)', display: { name: '进阶蒸馏室' } }
  expect(machineName(alreadyHalfWidth)).toBe('石油蒸馏 (进阶蒸馏室)')

  const alreadyFullWidth = { ...machine, alias: '石油蒸馏（进阶蒸馏室）', display: { name: '进阶蒸馏室' } }
  expect(machineName(alreadyFullWidth)).toBe('石油蒸馏（进阶蒸馏室）')
})

test('列表与详情使用换算后的多方块功耗，停机和卸载时不展示旧读数', () => {
  const running = { ...machine, availability: 'LOADED', energyKind: 'EU', energyPerTick: '-120', consumptionPerTick: '120' }
  expect(currentConsumption(running)).toBe('120')
  expect(currentConsumption({ ...running, activity: 'IDLE' })).toBeNull()
  expect(currentConsumption({ ...running, availability: 'UNLOADED' })).toBeNull()
  expect(currentConsumption({ ...running, consumptionPerTick: null })).toBeNull()
})
