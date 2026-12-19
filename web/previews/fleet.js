import { recipeAt } from './recipes'
// 型号、电压等级（null 表示蒸汽）、模板输入、模板产物、辅助流体。
const models = [
  ['电力高炉', 6, '钛粉', '热钛锭', '氩气'],
  ['大型化学反应釜', 6, '四氟乙烯', '聚四氟乙烯', '氧气'],
  ['真空冷冻机', 6, '热钛锭', '钛锭'],
  ['工业离心机', 5, '铂族金属粉', '铂粉'],
  ['硅岩单晶炉', 6, '富集硅岩粉', '硅岩晶体', '氡气'],
  ['精密组装机', 5, '量子晶片', '量子处理器', '熔融焊锡'],
  ['工业研磨机', 4, '铜矿石', '粉碎铜矿石'],
  ['蒸馏塔', 5, '重油', '轻燃油'],
  ['工业电解机', 4, '蒸馏水', '氢气'],
  ['聚爆压缩机', 4, '压缩煤球', '工业钻石'],
  ['工业切割机', 5, '单晶硅', '晶圆', '润滑油'],
  ['大型蒸汽研磨机', null, '锡矿石', '粉碎锡矿石'],
  ['大型洗矿厂', 3, '粉碎铜矿石', '纯净铜矿石', '水'],
  ['工业搅拌机', 4, '镍粉', '因瓦合金粉'],
  ['热解炉', 3, '橡木原木', '木炭', '氮气'],
  ['大型流体固化器', 4, '熔融钢', '钢锭'],
  ['工业压模机', 3, '钢锭', '钢板'],
  ['工业焦炉', 3, '煤炭', '焦煤'],
  ['大型蒸汽压缩机', null, '煤粉', '压缩煤球'],
  ['大型燃烧室', 4, '柴油', '过热蒸汽', '氧气'],
  ['大型蒸汽合金炉', null, '铜锭', '青铜锭'],
]
const fluids = new Set(['四氟乙烯', '聚四氟乙烯', '重油', '轻燃油', '蒸馏水', '氢气', '熔融钢', '柴油', '过热蒸汽'])
const faults = {
  2: 'OUTPUT_FAILURE', 8: 'ELECTRIC_POWER_LOSS', 11: 'STEAM_SUPPLY_LOSS',
  19: 'OVERHEAT', 25: 'MAINTENANCE_FAILURE', 43: 'STRUCTURE_INCOMPLETE',
  46: 'LOW_ENERGY_DRAW', 56: 'PROLONGED_IDLE', 65: 'CHUNK_UNLOADED',
}

function icons(index) {
  const vanilla = '/mock-icons/' + index + '.svg'
  return { vanilla, modernity: vanilla + '?pack=modernity' }
}

function resource(displayName, index, quantity, fluid = fluids.has(displayName)) {
  return {
    displayName, icons: icons(12 + index % 12), type: fluid ? 'fluid' : 'item',
    quantity: fluid ? quantity * 1000 : quantity, unit: fluid ? 'mB' : '',
  }
}

export function createFleet() {
  const groups = ['冶炼区', '化工区', '选矿区', '晶圆厂', '能源站', '蒸汽区']
    .map((name, i) => ({ id: String(i + 1), name }))
  const now = Date.now()
  const machines = Array.from({ length: 84 }, (_, i) => {
    const model = i % models.length
    const [name, baseTier, input, output, catalyst] = models[model]
    const line = Math.floor(i / models.length)
    // 同类设备跨多个电压和型号，供流向分析验证归并。
    const delta = baseTier === null ? 0 : [0, 1, -1, 0][line]
    const voltageTier = baseTier === null ? null : baseTier + delta
    const metaId = 1500 + model + (delta === 1 ? 100 : delta === -1 ? 200 : 0)
    const faultKind = faults[i]
    const availability = i >= 82 ? 'REMOVED' : i === 81 ? 'UNKNOWN'
      : [10, 26, 54, 65, 79].includes(i) ? 'UNLOADED' : 'LOADED'
    const activity = availability !== 'LOADED' ? 'UNKNOWN'
      : faultKind === 'LOW_ENERGY_DRAW' ? 'RUNNING'
      : faultKind === 'PROLONGED_IDLE' ? 'IDLE'
      : faultKind ? 'FAULTED' : i % 13 === 7 ? 'BLOCKED' : i % 7 === 5 ? 'IDLE' : 'RUNNING'
    const hasRecipe = !['REMOVED', 'UNKNOWN'].includes(availability) && activity !== 'IDLE'
    const inputs = [resource(input, model + 3, 4)]
    if (catalyst) inputs.push(resource(catalyst, model + 5, 1, true))
    const outputs = [resource(output, model, 4)]
    if (model === 3) outputs.push({ ...resource('钯粉', 8, 1), chance: 2500 })
    const durationTicks = 600 + model * 120
    const energyPerTick = voltageTier === null ? 160 : 30 * 4 ** (voltageTier - 1)
    const parallel = 2 ** line
    const column = i % 12
    return {
      machineId: '1d25a901-cc37-489b-815d-' + String(i + 1).padStart(12, '0'),
      name, display: model === 1 ? {name:'大型多方块化学反应釜（耐腐蚀强化型）'} : undefined,
      alias: ['西区高纯钛生产线 · 高温冶炼 A-01', '西区氟化工车间 · 聚四氟乙烯合成 R-01', '冷却站'][i] ?? (line === 1 && model === 1 ? '西区氟化工车间 · 聚四氟乙烯合成 R-02' : line ? 'BCD'[line - 1] + String(model + 1).padStart(2, '0') : ''),
      groupId: null, notes: i === 0 ? '氩气由西侧储罐供应，产物送往冷却站。' : '',
      machineType: name, modelKey: 'meta:' + metaId, metaId, icons: icons(model % 12),
      dimension: i >= 77 ? 1 : i >= 70 ? -1 : 0,
      x: 320 + (column % 2 ? -1 : 1) * (2 + 6 * Math.floor(column / 2)),
      y: 64, z: -240 + Math.floor(i / 12) * 6,
      availability, activity, faultKind,
      enabled: activity !== 'IDLE', formed: faultKind !== 'STRUCTURE_INCOMPLETE',
      voltageTier, energyKind: voltageTier === null ? 'STEAM' : 'EU',
      energyPerTick: activity === 'RUNNING' ? (faultKind ? 120 : energyPerTick) : 0,
      hasRecipe, recipeSummary: hasRecipe ? output : undefined,
      recipe: hasRecipe ? { inputs, outputs, parallel, durationTicks, energyPerTick } : null,
      pendingOutputs: hasRecipe ? [{ ...outputs[0], quantity: outputs[0].quantity * parallel }] : [],
      progress: hasRecipe ? (311 + i * 373) % durationTicks : 0,
      maxProgress: hasRecipe ? durationTicks : 0,
      observedAt: now - (availability === 'LOADED' ? i * 20 : 900000),
      removedAt: availability === 'REMOVED' ? now - 900000 : null,
    }
  })
  return { machines, groups }
}

function snapshot(machine, now) {
  if (machine.availability !== 'LOADED') return machine
  const ticks = Math.floor((now - machine.observedAt) / 50)
  return {
    ...machine, observedAt: now,
    progress: machine.activity === 'RUNNING' ? (machine.progress + ticks) % machine.maxProgress : machine.progress,
  }
}

function history(machine, query, groups) {
  const from = Number(query.get('from'))
  const to = Number(query.get('to'))
  const limit = Number(query.get('limit') || 100)
  const cursor = Number(query.get('cursor'))
  const duration = to - from
  const step = Math.max(120000, Math.ceil(duration / 245))
  const end = Math.min(cursor + limit, Math.ceil(duration / step))
  const groupName = groups.find(g => g.id === machine.groupId)?.name
  const events = Array.from({ length: end - cursor }, (_, j) => {
    const id = cursor + j
    const activity = id === 0 ? machine.activity : id % 2 ? 'IDLE' : 'RUNNING'
    return {
      id, observedAt: to - id * step - 1, activity, groupName,
      availability: id ? 'LOADED' : machine.availability,
      recipeId: activity === 'RUNNING' ? machine.modelKey : null,
      recipe: activity === 'RUNNING' ? recipeAt(machine, to - id * step - 1) : null,
    }
  })
  const buckets = Array.from({ length: 60 }, (_, i) => {
    const startedAt = Math.floor(from + i * duration / 60)
    const observedMs = Math.floor(duration / 60)
    const rate = .7 + .17 * Math.sin(i / 4 + machine.metaId) + .11 * Math.cos(i * 2)
    return {
      startedAt, observedMs, runningMs: Math.round(rate * observedMs),
      energyPerTick: Math.round(rate * (machine.recipe?.energyPerTick ?? machine.energyPerTick)),
    }
  })
  return {
    events, buckets, coverage: { actualFrom: from, actualTo: to },
    nextCursor: end * step < duration ? String(end) : undefined,
  }
}

export function fleet(path, method, body, query, state) {
  const { machines, groups } = state
  const now = Date.now()
  if (path === '/overview') {
    const active = machines.filter(m => m.availability !== 'REMOVED')
    return {
      discovered: active.length, updatedAt: now,
      loaded: active.filter(m => m.availability === 'LOADED').length,
      unloaded: active.filter(m => m.availability === 'UNLOADED').length,
      running: active.filter(m => m.activity === 'RUNNING').length,
      faulted: active.filter(m => m.faultKind).length,
    }
  }
  if (path === '/machines') {
    const start = machines.findIndex(m => m.machineId === query.get('after')) + 1
    const end = start + Number(query.get('limit') || 100)
    const items = machines.slice(start, end).map(m => {
      const { recipe, pendingOutputs, ...summary } = snapshot(m, now)
      return summary
    })
    return { items, total: machines.length, nextCursor: end < machines.length ? items.at(-1).machineId : undefined }
  }
  if (path === '/me/favorites') return state.favorites
  const match = path.match(/^\/(machines|me\/favorites)\/([^/]+)(?:\/(labels|history))?$/)
  if (!match) return
  const [, route, id, action] = match
  const machine = machines.find(m => m.machineId === id)
  if (!machine) throw Object.assign(new Error('暂无可查看的机器快照'), { status: 404, code: 'not_found' })
  if (route === 'me/favorites') {
    state.favorites = state.favorites.filter(value => value !== id)
    if (method === 'PUT') state.favorites.push(id)
    return {}
  }
  if (action === 'labels') {
    machine.alias = body.alias.trim()
    machine.groupId = body.groupId
    machine.notes = body.notes.trim()
    return {}
  }
  if (action === 'history') return history(machine, query, groups)
  return snapshot(machine, now)
}
