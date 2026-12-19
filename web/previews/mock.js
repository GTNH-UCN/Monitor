import { createFleet, fleet } from './fleet'
import { settings, initialUser, record } from './settings'
import { recipes } from './recipes'
import { rules } from './rules'

function auditMutation(state, path, method, result, previousRule) {
  const [, route, id, action] = path.split('/')
  const machine = state.machines.find(m => m.machineId === (route === 'me' ? action : id))
  if (route === 'me' && id === 'favorites') {
    record(state, 'personal', method === 'PUT' ? 'add_favorite' : 'remove_favorite', machine.name)
  } else if (action === 'labels') {
    record(state, 'shared', 'set_labels', machine.name)
  } else if (route === 'faults' && result.changed) {
    record(state, 'shared', 'acknowledge_fault', '#' + id)
  } else if (route === 'silences') {
    record(state, 'shared', method === 'POST' ? 'set_silence' : 'delete_silence', '#' + (id ?? result.id))
  } else if (route === 'alert-rules') {
    const rule = previousRule ?? result
    const verb = { POST: 'create', PATCH: 'update', DELETE: 'delete' }[method]
    record(state, rule.recipientScope === 'ALL' ? 'shared' : 'personal', verb + '_alert_rule', rule.name)
  }
}

function batch(state, body) {
  const selected = state.machines.filter(m => body.ids.includes(m.machineId))
  const fail = message => { throw Object.assign(new Error(message), {status:400}) }
  if (!selected.length || selected.length !== body.ids.length) fail('选中机器已变化，请重新选择')
  const name = body.newGroup?.trim()
  if (name && state.groups.some(g=>g.name===name)) fail('分组名称重复')
  if (body.groupId && !state.groups.some(g=>g.id===body.groupId)) fail('分组不存在')
  const note = m => [m.notes,body.notes].filter(Boolean).join('\n')
  if (body.notes && selected.some(m=>note(m).length>280)) fail('备注长度超过限制')
  let groupId = body.groupId
  if (name) {
    groupId = String(Date.now())
    state.groups.push({name,id:groupId})
    record(state,'shared','create_group',name)
  }
  const favorites = new Set(state.favorites)
  for (const m of selected) {
    const label = m.alias || m.name
    if (groupId!==undefined && groupId!==m.groupId || body.notes) {
      if (groupId!==undefined) m.groupId=groupId
      if (body.notes) m.notes=note(m)
      record(state,'shared','set_labels',label)
    }
    if (body.favorite!==undefined && favorites.has(m.machineId)!==body.favorite) {
      if (body.favorite) favorites.add(m.machineId)
      else favorites.delete(m.machineId)
      record(state,'personal',body.favorite?'add_favorite':'remove_favorite',label)
    }
  }
  state.favorites=[...favorites]
  return {count:selected.length}
}

// 只替换预览页的 API 请求。表单内容不出浏览器，未覆盖的端点也不会转发。
export function installMock() {
  const state = { ...createFleet(), user: {...initialUser}, audit: [] }
  state.favorites = state.machines.filter(m => /(?:A-01|R-0[12])$/.test(m.alias)).map(m => m.machineId)
  const original = window.fetch.bind(window)
  window.fetch = async (input, options = {}) => {
    const url = new URL(input instanceof Request ? input.url : input, location.href)
    if (!url.pathname.startsWith('/api/')) return original(input, options)
    const path = url.pathname.slice('/api/v1'.length)
    const method = options.method ?? 'GET'
    const body = options.body ? JSON.parse(options.body) : {}
    try {
      if (path==='/draft/batch' && method==='POST') return Response.json(batch(state,body))
      const previous = method === 'DELETE' && path.startsWith('/alert-rules/')
        ? state.alertRules?.find(r => r.id === Number(path.split('/').at(-1))) : undefined
      for (const handler of [settings, fleet, rules, recipes]) {
        const result = handler(path, method, body, url.searchParams, state)
        if (result === undefined) continue
        if (method !== 'GET' && handler !== settings) auditMutation(state, path, method, result, previous)
        return Response.json(result)
      }
      throw new Error('缺少模拟接口 ' + method + ' ' + path)
    } catch (error) {
      if (!error.status) console.error(error)
      return Response.json({message:error.message, code:error.code}, {status:error.status ?? 500})
    }
  }
}
