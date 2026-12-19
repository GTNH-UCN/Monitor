// 仅在预览页内模拟账号和配置，不读取或保存表单中的密码。
export const initialUser = {
  accountId: 'demo', username: 'Demo', role: 'admin', csrfToken: 'mock-demo',
  playerId: 'demo-mc', playerName: 'DemoMC', qqBound: true, qqBotEnabled: true,
}

function fail(status, message) {
  throw Object.assign(new Error(message), { status })
}

export function record(state, scope, action, target, actorName = state.user?.username) {
  state.audit.unshift({
    id: state.audit.length + 1, occurredAt: Date.now(),
    scope, actorName, action, target, result: 'done',
  })
}

function profile(user, favorites = []) {
  return {
    user, favorites, hidden: [], notifications: true,
    location: { dimension: 0, x: 320, y: 64, z: -240 },
  }
}

function session(username) {
  const createdAt = Date.now() - 3600000
  return { username, id: username, createdAt, expiresAt: createdAt + 86400000 }
}

function initialize(state) {
  const guest = { ...initialUser, username: 'Mira', accountId: 'mira', role: 'viewer',
    playerId: 'mira-mc', playerName: 'MiraMC', csrfToken: 'mock-mira' }
  const admin = { ...initialUser }
  if (state.user) state.user = admin
  const samples = [
    ['shared', 'create_group', state.groups[0]?.name ?? '生产线'],
    ['admin', 'qq_group_registered', '基地值班群'],
    ['shared', 'set_labels', state.machines[0]?.name ?? '电力高炉'],
    ['personal', 'login', 'Demo'],
  ]
  for (const [scope, action, target] of samples) {
    record(state, scope, action, target, 'Demo')
    state.audit[0].occurredAt -= (samples.length - state.audit.length + 1) * 900000
  }
  return {
    accounts: [profile(admin, state.favorites), profile(guest)],
    sessions: [session('Demo'), session('Mira')],
    globalModels: [],
    groups: [
      { id: 'qq-1', alias: '基地值班群', enabled: true, available: true },
      { id: 'qq-2', alias: '设备维护群', enabled: false, available: true },
    ],
    config: {
      web: { enabled: true, port: 8080 },
      qq: {
        enabled: true, route: 'online_private_fallback_group', cooldownSeconds: 120,
        aggregateWindowSeconds: 10, sendRecovery: true,
        allowedFaultKinds: ['ELECTRIC_POWER_LOSS', 'STEAM_SUPPLY_LOSS', 'STRUCTURE_INCOMPLETE', 'MAINTENANCE_FAILURE', 'OUTPUT_FAILURE'],
      },
    },
  }
}

function audit(state, query, admin) {
  const scope = query.get('scope')
  const action = query.get('action')
  const from = Number(query.get('from'))
  const to = Number(query.get('to')) || Infinity
  const offset = Number(query.get('cursor'))
  const end = offset + Number(query.get('limit') || 50)
  const rows = state.audit.filter(row =>
    (scope === 'all' || scope === row.scope) &&
    (admin || row.scope === 'shared' || row.actorName === state.user.username) &&
    (!action || action === row.action) && row.occurredAt >= from && row.occurredAt < to)
  return { items: rows.slice(offset, end), nextCursor: end < rows.length ? String(end) : '' }
}

function binding(account) {
  const { playerId, playerName, qqBound } = account.user
  return { playerId, nickname: qqBound ? playerName : undefined, bound: qqBound,
    botEnabled: true, available: true, enabled: account.notifications }
}

export function settings(path, method, body, query, state) {
  const data = state.settings ??= initialize(state)
  const user = state.user
  const account = data.accounts.find(a => a.user.accountId === user?.accountId)
  const id = decodeURIComponent(path.split('/').at(-1))
  const shared = (action, target) => record(state, 'shared', action, target)
  const personal = (action, target) => record(state, 'personal', action, target)
  const admin = (action, target) => record(state, 'admin', action, target)
  function logout() {
    account.favorites = state.favorites
    state.favorites = []
    state.user = null
    data.sessions = data.sessions.filter(s => s.username !== user.username)
  }

  if (path === '/auth/me') return user ?? fail(401, '请登录')
  if (path === '/auth/login' || path === '/auth/register') {
    const register = path.endsWith('/register')
    const name = body.username
    const key = name.toLowerCase()
    let found = data.accounts.find(a => a.user.username.toLowerCase() === key)
    if (found && register) fail(409, '用户名已存在')
    if (!found) {
      found = profile({
        accountId: key, username: name, role: 'viewer', csrfToken: 'mock-' + key,
        playerId: register ? null : key + '-mc', playerName: register ? null : name + 'MC',
        qqBound: !register, qqBotEnabled: true,
      })
      data.accounts.push(found)
    }
    state.user = found.user
    state.favorites = found.favorites
    if (!data.sessions.some(s => s.username === found.user.username)) data.sessions.push(session(found.user.username))
    personal(register ? 'register' : 'login', name)
    return {}
  }
  if (path === '/auth/password/reset') {
    record(state, 'personal', 'reset_password', body.username, body.username)
    return {}
  }
  if (path === '/auth/logout' || path === '/me/password') {
    personal(path === '/auth/logout' ? 'logout' : 'change_password', user.username)
    logout()
    return {}
  }
  if (path === '/groups' && method === 'GET') return state.groups
  if (path === '/hidden') return { globalModels: data.globalModels, personal: account?.hidden ?? [] }

  if (!account && /^\/(admin|me|audit|groups)\b/.test(path)) fail(401, '请登录')
  if (path.startsWith('/admin/') && user.role !== 'admin') fail(403, '需要管理员权限')
  if (path === '/audit' || path === '/admin/audit') return audit(state, query, path === '/admin/audit')
  if (path === '/me/location') return { ...account.location, observedAt: Date.now() }
  if (/^\/machines\/[^/]+\/teleport$/.test(path)) {
    const machine = state.machines.find(m => m.machineId === decodeURIComponent(path.split('/')[2]))
    if (!machine) fail(404, '机器不存在')
    account.location = { dimension: machine.dimension, x: machine.x + 0.5, y: machine.y + 1, z: machine.z + 0.5 }
    personal('teleport_machine', machine.name)
    return account.location
  }

  if (path === '/groups' || path.startsWith('/groups/')) {
    const group = state.groups.find(item => String(item.id) === id)
    if (!group && method !== 'POST') fail(404, '分组不存在')
    if (method === 'DELETE') {
      state.groups.splice(state.groups.indexOf(group), 1)
      for (const m of state.machines) if (String(m.groupId) === id) m.groupId = null
      shared('delete_group', group.name)
    } else {
      const name = body.name.trim()
      if (!name || state.groups.some(g => g !== group && g.name === name)) fail(400, '分组名称为空或重复')
      if (group) group.name = name
      else state.groups.push({ name, id: String(Date.now()) })
      shared(group ? 'rename_group' : 'create_group', name)
    }
    return {}
  }
  if (path === '/admin/hidden/models') {
    if (method === 'DELETE') {
      const key = query.get('modelKey')
      data.globalModels = data.globalModels.filter(item => item.modelKey !== key)
      admin('unhide_global_model', key)
    } else {
      data.globalModels.push({ ...body, createdAt: Date.now() })
      admin('hide_global_model', body.displayName)
    }
    return {}
  }
  if (path === '/me/hidden') {
    account.hidden.push({ ...body, id: state.audit.length + 1, createdAt: Date.now() })
    personal('hide_machine', body.label)
    return {}
  }
  if (path.startsWith('/me/hidden/')) {
    const item = account.hidden.find(row => row.id === Number(id))
    account.hidden = account.hidden.filter(row => row !== item)
    personal('unhide_machine', item?.label ?? id)
    return {}
  }

  // 真实的游戏、QQ 客户端不参与预览，刷新绑定状态时模拟对端完成确认。
  const challenge = code => ({ code, expiresAt: Date.now() + 300000 })
  if (path === '/me/minecraft/challenges') return challenge('MOCKGAME')
  if (path === '/me/minecraft/challenges/complete') {
    user.playerId = user.accountId + '-mc'
    user.playerName = user.username + 'MC'
    personal('bind_minecraft', user.playerName)
    return { status: 'bound' }
  }
  if (path === '/me/qq/challenges') {
    personal('qq_binding_code', user.playerName)
    account.pendingBinding = true
    return challenge('MOCKQQ')
  }
  if (path === '/me/qq/preferences') {
    account.notifications = body.enabled
    personal(body.enabled ? 'qq_notifications_enabled' : 'qq_notifications_disabled', user.playerName)
    return binding(account)
  }
  if (path === '/me/qq') {
    if (method === 'DELETE' || account.pendingBinding) {
      account.pendingBinding = false
      user.qqBound = method !== 'DELETE'
      personal(user.qqBound ? 'qq_bound' : 'qq_unbound', user.playerName)
    }
    return binding(account)
  }
  if (path === '/admin/qq/bindings') return data.accounts.filter(a => a.user.qqBound).map(binding)
  if (path.startsWith('/admin/qq/bindings/')) {
    const other = data.accounts.find(a => a.user.playerId === id)
    if (!other) fail(404, '绑定不存在')
    other.user.qqBound = false
    admin('qq_unbind', other.user.playerName)
    return {}
  }
  if (path === '/admin/qq/group-challenges') {
    const alias = body.alias.trim() || '新告警群'
    admin('qq_group_code', alias)
    data.groups.push({ id: 'qq-' + Date.now(), alias, enabled: true, available: true })
    admin('qq_group_registered', alias)
    return challenge('MOCKGROUP')
  }
  if (path === '/admin/qq/groups' && method === 'GET') return data.groups
  if (path.startsWith('/admin/qq/groups') || path === '/admin/qq/test') {
    const group = data.groups.find(g => g.id === (body?.id ?? body?.groupId ?? id))
    if (!group) fail(404, '告警群不存在')
    if (path === '/admin/qq/test') {
      admin('qq_test', group.alias)
      return { state: 'sent' }
    }
    if (method === 'DELETE') {
      data.groups = data.groups.filter(g => g !== group)
      admin('qq_group_removed', group.alias)
    } else {
      group.enabled = body.enabled
      admin(body.enabled ? 'qq_group_enabled' : 'qq_group_disabled', group.alias)
    }
    return {}
  }
  if (path === '/admin/sessions') return data.sessions
  if (path.startsWith('/admin/sessions/')) {
    admin('revoke_session', id)
    if (id === user.username) logout()
    else data.sessions = data.sessions.filter(s => s.id !== id)
    return {}
  }
  if (path === '/admin/config' || path === '/admin/config/reload') {
    if (method === 'PATCH') {
      Object.assign(data.config.web, body.web)
      Object.assign(data.config.qq, body.qq)
      admin('patch_config', body.web ? '网页服务' : 'QQ 告警')
    } else if (method === 'POST') admin('reload_config', '运行设置')
    return data.config
  }
  if (path === '/admin/health') return {
    status: '模拟运行', storageReady: true, droppedMachines: 0, droppedFaults: 0,
    displayAssets: { gtnh: '2.9.2', icons: 152310, resources: 111660 },
    qq: { gatewayReady: true, route: data.config.qq.route, enabled: true },
  }
}
