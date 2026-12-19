import { alertRuleTypeOptions, machineName } from '../src/display.ts'

const minute = 60000
const day = 1440 * minute

function missing(message) {
  throw Object.assign(new Error(message), { status: 404, code: 'not_found' })
}

function seedIncidents(machines, now) {
  const active = machines.filter(m => m.faultKind).map((m, i) => ({
    machineId: m.machineId, groupId: m.groupId, kind: m.faultKind,
    startedAt: now - (i * 8 + 2) * minute, baseline: i === 3,
    acknowledgedAt: i === 1 ? now - minute : null,
  }))
  const kinds = ['STRUCTURE_INCOMPLETE', 'ELECTRIC_POWER_LOSS', 'MAINTENANCE_FAILURE', 'OUTPUT_FAILURE', 'PROLONGED_IDLE']
  // 保留近期的第二页以及跨周数据，便于试用追加分页和日期选择。
  const history = Array.from({ length: 320 }, (_, i) => {
    const m = machines[(i * 13) % machines.length]
    const startedAt = now - (i < 120 ? i * 11 + 60 : 1440 + (i - 120) * 173) * minute
    return {
      machineId: m.machineId, groupId: m.groupId, kind: kinds[i % kinds.length],
      startedAt, endedAt: startedAt + (2 + i % 7) * minute,
      acknowledgedAt: i % 3 === 0 ? startedAt + minute : null,
    }
  })
  return [...active, ...history].sort((a, b) => b.startedAt - a.startedAt)
    .map((row, i) => ({ ...row, id: i + 1, gtReason: row.kind === 'MAINTENANCE_FAILURE' ? '缺少扳手维护' : row.kind.toLowerCase() }))
}

function faultView(state, row, now) {
  const m = state.machines.find(m => m.machineId === row.machineId)
  const silenced = state.silences.some(s => s.until > now
    && (!s.machineId || s.machineId === row.machineId) && (!s.kind || s.kind === row.kind))
  return {
    ...row, silenced, machinePresent: true, machineName: machineName(m),
    dimension: m.dimension, x: m.x, y: m.y, z: m.z, availability: m.availability,
  }
}

function faultPage(state, query, now) {
  const mode = query.get('state') || 'current'
  const from = Number(query.get('from'))
  const to = Number(query.get('to') || now)
  const start = Number(query.get('cursor'))
  const end = start + Number(query.get('limit') || 100)
  const matches = state.incidents.filter(row =>
    (mode === 'all' || (mode === 'history') === !!row.endedAt)
    && row.startedAt >= from && row.startedAt < to
    && (!query.has('machineId') || row.machineId === query.get('machineId'))
    && (!query.has('groupId') || String(row.groupId) === query.get('groupId')))
  return {
    items: matches.slice(start, end).map(row => faultView(state, row, now)),
    nextCursor: end < matches.length ? String(end) : null,
  }
}

function statistics(state, query, now) {
  const from = Math.floor(Number(query.get('from') || now - 7 * day) / day) * day
  const to = Math.ceil(Number(query.get('to') || now) / day) * day
  const dates = new Map()
  const counts = new Map()
  for (const row of state.incidents) {
    if (row.startedAt < from || row.startedAt >= to || row.baseline) continue
    const date = Math.floor(row.startedAt / day) * day
    dates.set(date, (dates.get(date) ?? 0) + 1)
    counts.set(row.machineId, (counts.get(row.machineId) ?? 0) + 1)
  }
  const observedMs = Math.max(0, Math.min(now, to) - from)
  const machineRanks = state.machines.map((m, i) => ({
    machineId: m.machineId, name: machineName(m), machinePresent: true,
    observedMs, runningMs: Math.floor(observedMs * (97 - i * 17 % 55) / 100),
    faultCount: counts.get(m.machineId) ?? 0,
  })).sort((a, b) => b.faultCount - a.faultCount || b.runningMs - a.runningMs)
  const days = [...dates].map(([startedAt, faultCount]) => ({ startedAt, faultCount }))
  return { from, to, machineRanks, days }
}

function machineRule(m, ruleType, threshold = null) {
  const target = { targetKey: m.machineId, targetLabel: machineName(m) }
  const condition = alertRuleTypeOptions.find(option => option.value === ruleType).label
  return {
    ...target, name: target.targetLabel + ' ' + condition + '提醒', scope: 'MACHINE', targets: [target],
    ruleType, threshold, graceSeconds: ruleType === 'MACHINE_REMOVED' ? 0 : 15,
    enabled: true, notifyQq: true, notifyGame: true, recipientScope: 'SELF',
    qqMode: 'PREFER_PRIVATE', category: 'NOTICE', oneShot: true,
  }
}

function alertRules(state, method, key, body, now) {
  const owner = state.user
  if (!state.alertRules) {
    const [a, b] = state.machines
    const target = { targetKey: b.modelKey, targetLabel: b.name }
    const defaults = { creatorName: owner.username, canMakePersonal: true, updatedAt: now }
    state.alertRules = [
      { ...defaults, id: 1, ...machineRule(a, 'STOPPED_RUNNING') },
      { ...defaults, id: 2, ...machineRule(b, 'PROLONGED_IDLE'), scope: 'MODEL',
        ...target, targets: [target], name: b.name + ' 持续待机', oneShot: false,
        graceSeconds: 300, recipientScope: 'ALL', qqMode: 'INHERIT', category: 'FAULT' },
    ]
  }
  const visible = state.alertRules.filter(r => r.recipientScope === 'ALL' || r.creatorName === owner.username || owner.role === 'admin')
  if (method === 'GET') return visible
  if (method === 'POST') {
    if (key === 'quick') {
      const m = state.machines.find(m => m.machineId === body.machineId && m.availability !== 'REMOVED')
      if (!m) missing('目标机器不存在或已被移除')
      body = machineRule(m, body.ruleType, body.threshold)
      const duplicate = visible.find(r => r.quick && r.enabled && r.creatorName === owner.username
        && r.targetKey === body.targetKey && r.ruleType === body.ruleType && r.threshold === body.threshold)
      if (duplicate) return duplicate
    }
    const id = Math.max(0, ...state.alertRules.map(r => r.id)) + 1
    const rule = { ...body, id, quick: key === 'quick', creatorName: owner.username, canMakePersonal: true, updatedAt: now }
    state.alertRules.unshift(rule)
    return rule
  }
  const rule = visible.find(r => r.id === Number(key))
  if (!rule) missing('通知规则不存在')
  if (method === 'PATCH') return Object.assign(rule, body, { updatedAt: now, quick: false })
  if (method === 'DELETE') {
    state.alertRules.splice(state.alertRules.indexOf(rule), 1)
    return { changed: true }
  }
}

export function rules(path, method, body, query, state) {
  const [, resource, key, action] = path.split('/')
  const now = Date.now()
  if (resource === 'alert-rules') return alertRules(state, method, key, body, now)
  if (!['silences', 'faults', 'statistics'].includes(resource)) return
  if (!state.silences) {
    const idle = state.machines.find(m => m.faultKind === 'PROLONGED_IDLE')
    state.silences = idle ? [{ id: 1, machineId: idle.machineId, kind: idle.faultKind, until: now + 45 * minute }] : []
  }
  if (resource === 'silences') {
    if (method === 'GET') return state.silences.filter(s => s.until > now)
    if (method === 'POST') {
      const id = Math.max(0, ...state.silences.map(s => s.id)) + 1
      const silence = { ...body, id }
      state.silences.unshift(silence)
      return silence
    }
    if (method === 'DELETE') {
      const index = state.silences.findIndex(s => s.id === Number(key))
      if (index < 0) missing('静音规则不存在')
      state.silences.splice(index, 1)
      return { changed: true }
    }
  }
  state.incidents ??= seedIncidents(state.machines, now)
  if (resource === 'statistics') return statistics(state, query, now)
  if (!key) return faultPage(state, query, now)
  const row = state.incidents.find(r => r.id === Number(key))
  if (!row) missing('故障记录不存在')
  if (action === 'ack' && method === 'POST') {
    const changed = !row.acknowledgedAt
    row.acknowledgedAt ??= now
    return { changed }
  }
  const view = faultView(state, row, now)
  if (state.user?.role === 'admin') {
    view.deliveries = [{ id: 1, target: '生产告警群', kind: 'FAULT', status: 'SENT', attemptedAt: row.startedAt + 5000 }]
    if (row.endedAt) view.deliveries.push({ id: 2, target: '生产告警群', kind: 'RECOVERY', status: 'SENT', attemptedAt: row.endedAt + 5000 })
  }
  return view
}
