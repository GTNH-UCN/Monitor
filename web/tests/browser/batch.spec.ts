import { expect, test } from '@playwright/test'

test('机器多选跨布局和筛选保留，批量修改冲突时保留草稿并重新核对', async ({ page }) => {
  const ids = ['01', '02', '03'].map(n => 'd56464f7-4862-41f4-a4de-d3e231d88d' + n)
  const rows = ids.map((machineId, i) => ({
    machineId, name: i === 2 ? '蒸馏塔' : '工业研磨机', groupId: null as string | null,
    dimension: 0, x: i, y: 64, z: 12, availability: 'LOADED', activity: 'IDLE',
    energyKind: 'EU', observedAt: Date.now(),
  }))
  const groups = [{ id: 12, name: '备用线' }]
  let attempts = 0
  await page.route('**/api/v1/**', async route => {
    const request = route.request()
    const endpoint = new URL(request.url()).pathname.slice('/api/v1'.length)
    switch (endpoint) {
      case '/auth/me':
        return route.fulfill({ json: {
          accountId: ids[0], username: 'Alisa', playerId: ids[1], playerName: 'AlisaMC',
          qqBound: true, role: 'viewer', csrfToken: 'test-token',
        } })
      case '/overview': return route.fulfill({ json: { discovered: 3, loaded: 3, running: 0, faulted: 0 } })
      case '/hidden': return route.fulfill({ json: { globalModels: [], personal: [] } })
      case '/groups': return route.fulfill({ json: groups })
      case '/me/favorites': return route.fulfill({ json: attempts === 2 ? ids : [] })
      case '/machines': return route.fulfill({ json: { items: rows, total: rows.length } })
      case '/machines/batch': {
        expect(request.method()).toBe('POST')
        expect(request.headers()['x-csrf-token']).toBe('test-token')
        expect(request.postDataJSON()).toEqual({
          ids, newGroup: '钛冶炼线', favorite: true, notes: '周一检修', expectedNotes: 'd94d12186c0f2fb7',
          expectedGroupIds: rows.map(row => row.groupId), expectedFavorites: [false, false, false],
        })
        if (++attempts === 1) {
          rows[1].groupId = '12'
          return route.fulfill({ status: 409, json: { code: 'batch_conflict', message: '分组已变更' } })
        }
        groups.push({ id: 13, name: '钛冶炼线' })
        rows.forEach(row => { row.groupId = '13' })
        return route.fulfill({ json: { changed: 3 } })
      }
      default: return route.fulfill({ status: 404, json: { message: '无此接口' } })
    }
  })

  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Alisa', exact: true })).toBeVisible()
  const cards = page.locator('.fleet-entry')
  await expect(cards).toHaveCount(3)
  await cards.first().locator('.fleet-name').click({ modifiers: ['Control'] })
  await page.getByRole('button', { name: '网格', exact: true }).click()
  await cards.last().locator('.fleet-name').click({ modifiers: ['Shift'] })
  const checks = cards.locator('.check input')
  await checks.last().click({ modifiers: ['Shift'] })
  await expect(page.locator('.check input:checked')).toHaveCount(3)
  await checks.last().click()
  await checks.last().click()
  await checks.first().click({ modifiers: ['Shift'] })
  await expect(page.locator('.check input:checked')).toHaveCount(3)
  await expect(page.locator('.fleet-entry.marked')).toHaveCount(3)
  await page.getByRole('searchbox', { name: '搜索机器' }).fill('蒸馏塔')
  await expect(page.locator('.batch-bar')).toContainText('筛选外 2 台')
  await page.getByRole('button', { name: '批量编辑', exact: true }).click()

  const dialog = page.getByRole('dialog', { name: '批量编辑机器' })
  await dialog.getByLabel('目标分组').selectOption('@new')
  await dialog.getByLabel('新分组名称').fill('钛冶炼线')
  await dialog.getByLabel('收藏操作').selectOption('add')
  await dialog.getByLabel('追加备注').fill('周一检修')
  const apply = dialog.getByRole('button', { name: '确认修改 3 台' })
  await apply.click()
  await expect(dialog).toContainText('备用线 → 钛冶炼线')
  await expect(dialog.getByLabel('追加备注')).toHaveValue('周一检修')
  await expect(apply).toBeDisabled()
  await dialog.getByRole('button', { name: '已核对' }).click()
  await apply.click()
  await expect(dialog).toBeHidden()
  await expect(page.locator('.batch-bar')).toHaveCount(0)
  await expect(page.getByRole('searchbox', { name: '搜索机器' })).toHaveValue('蒸馏塔')
  expect(attempts).toBe(2)
})
