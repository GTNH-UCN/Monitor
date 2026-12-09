import { expect, test } from 'vitest'
import type { Machine } from '../src/api'
import { machineState, matchesMachine, progressPercent, quantity, validTheme } from '../src/display'
import { computeTrimTransform } from '../src/utils/iconTrim'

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
  for (const query of ['矿场一号', 'steam macerator', '蒸汽研磨机', 'zhengqiyanmoji']) {
    expect(matchesMachine(located, query)).toBe(true)
  }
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
