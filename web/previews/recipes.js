// 为历史运行提供不同于当前配方的样本。数量和概率均按单次配方记录。
const variants = {
  电力高炉: ['铝粉', '热铝锭'],
  大型化学反应釜: ['乙烯', '聚乙烯'],
  真空冷冻机: ['热钨钢锭', '钨钢锭'],
  工业离心机: ['铝土矿粉', '氧化铝粉'],
  硅岩单晶炉: ['硅岩粉', '硅岩晶体'],
  精密组装机: ['纳米晶片', '纳米处理器'],
  工业研磨机: ['铁矿石', '粉碎铁矿石'],
  蒸馏塔: ['原油', '石脑油'],
  工业电解机: ['水', '氢气'],
  聚爆压缩机: ['钻石粉', '工业钻石'],
  工业切割机: ['磷掺杂单晶硅', '磷掺杂晶圆'],
  大型蒸汽研磨机: ['金矿石', '粉碎金矿石'],
  大型洗矿厂: ['粉碎锡矿石', '纯净锡矿石'],
  工业搅拌机: ['铜粉', '青铜粉'],
  热解炉: ['云杉原木', '木炭'],
  大型流体固化器: ['熔融铜', '铜锭'],
  工业压模机: ['铜锭', '铜板'],
  工业焦炉: ['橡木原木', '木炭'],
  大型蒸汽压缩机: ['红石粉', '红石块'],
  大型燃烧室: ['轻燃油', '过热蒸汽'],
  大型蒸汽合金炉: ['铁锭', '因瓦合金锭'],
}
const fluids = new Set(['乙烯', '聚乙烯', '原油', '石脑油', '水', '氢气', '熔融铜', '轻燃油', '过热蒸汽'])
const minute = 60000
const day = 1440 * minute

function resource(displayName) {
  return fluids.has(displayName)
    ? { displayName, type: 'fluid', quantity: 1000, unit: 'mB' }
    : { displayName, type: 'item', quantity: 4 }
}
const start = machine => machine.observedAt - machine.progress * 50

// 以原始采样进度反推当前批次的开始时间，与列表的实时进度共用 20 tick/s 时钟。
export function recipeAt(machine, time) {
  const pair = variants[machine.machineType ?? machine.name]
  const earlier = Math.max(0, Math.ceil((start(machine) - time) / (5 * minute)))
  if (machine.recipe && (!pair || earlier % 2 === 0)) return structuredClone(machine.recipe)
  if (!pair) return null
  return {
    inputs: [resource(pair[0])], outputs: [resource(pair[1])],
    parallel: machine.recipe?.parallel ?? 1, durationTicks: 600,
    energyPerTick: machine.recipe?.energyPerTick ?? (machine.energyKind === 'STEAM' ? 160 : 30 * 4 ** (machine.voltageTier - 1)),
  }
}

function createLog(machines) {
  const rows = []
  const streams = []
  for (const m of machines) {
    const first = start(m)
    const current = recipeAt(m, first)
    if (!current) continue
    const prior = recipeAt(m, first - 1)
    const base = { machineId: m.machineId, unit: m.energyKind === 'STEAM' ? 'mB/t' : 'EU/t' }
    // 老样本只填入间隔采样的运行记录。不同时间筛选共享同一份历史。
    for (let offset = 5; offset <= 30 * 1440; offset += offset < 60 ? 5 : offset < 1440 ? 60 : 1440) {
      const startedAt = first - offset * minute
      const recipe = offset / 5 % 2 ? prior : current
      rows.push({ ...base, startedAt, endedAt: startedAt + recipe.durationTicks * 50, recipe })
    }
    if (m.activity === 'RUNNING' && m.availability === 'LOADED' && m.recipe) {
      streams.push({ ...base, next: first, recipe: current })
    }
  }
  return { rows, streams }
}

export function recipes(path, method, body, query, state) {
  if (path !== '/recipes' || method !== 'GET') return
  const log = state.recipeLog ??= createLog(state.machines)
  const now = Date.now()
  for (const stream of log.streams) {
    const { machineId, unit, recipe } = stream
    while (stream.next <= now) {
      const startedAt = stream.next
      stream.next += recipe.durationTicks * 50
      log.rows.push({ machineId, unit, startedAt, endedAt: stream.next, recipe })
    }
  }
  const machineId = query.get('machineId')
  const from = Number(query.get('from'))
  const to = Number(query.get('to') || now)
  const term = query.get('q')?.trim().toLowerCase()
  const offset = Number(query.get('cursor'))
  const rows = log.rows.filter(r => r.startedAt >= from && r.startedAt < to &&
    (!machineId || r.machineId === machineId) &&
    (!term || [...r.recipe.inputs, ...r.recipe.outputs].some(item => item.displayName.toLowerCase().includes(term))))
    .sort((a,b) => b.startedAt - a.startedAt || a.machineId.localeCompare(b.machineId))
  const items = rows.slice(offset, offset + 40).map(row => ({
    ...row, endedAt: row.endedAt <= now ? row.endedAt : null,
  }))
  const next = offset + items.length
  return { items, total: rows.length, nextCursor: next < rows.length ? String(next) : '' }
}
