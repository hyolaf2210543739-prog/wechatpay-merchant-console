/**
 * Mock 契约校验：契约里列出的每个接口都能被 mock 覆盖并返回一致结构。
 * 这既是 mock 覆盖率证据，也是前端对后端契约的一遍自检
 * （字段名、HTTP 状态、权限点、数据范围、差异处理白名单）。
 */
import { beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { ApiError, authRefreshClient, http, resetHttpStateForTest, tokenStore } from '@/api/http'
import { login as loginApi } from '@/api/auth'
import { createMockAdapter } from '@/api/mock'
import type { ApiEnvelope } from '@/api/types'

beforeAll(() => {
  http.defaults.adapter = createMockAdapter(0)
  authRefreshClient.defaults.adapter = createMockAdapter(0)
})

beforeEach(() => {
  resetHttpStateForTest()
})

interface Tokens {
  accessToken: string
  refreshToken: string
}

/** 用某个账号登录（自动处理 MFA），返回令牌 */
async function loginAs(username: string, password = 'demo123456'): Promise<Tokens> {
  const loginResponse = await http.post('/auth/login', { username, password })
  const loginBody = loginResponse.data as ApiEnvelope<{
    requiresMfa: boolean
    challengeToken: string | null
    accessToken: string | null
    refreshToken: string | null
    mustChangePassword: boolean
  }>

  let tokens: Tokens
  if (loginBody.data.requiresMfa) {
    const mfaResponse = await http.post('/auth/mfa/verify', {
      challengeToken: loginBody.data.challengeToken,
      code: '123456',
    })
    const mfaBody = mfaResponse.data as ApiEnvelope<Tokens & { expiresInSeconds: number }>
    tokens = { accessToken: mfaBody.data.accessToken, refreshToken: mfaBody.data.refreshToken }
  } else {
    tokens = {
      accessToken: loginBody.data.accessToken as string,
      refreshToken: loginBody.data.refreshToken as string,
    }
  }
  tokenStore.setTokens(tokens)
  return tokens
}

async function call<T>(
  method: 'get' | 'post' | 'patch' | 'put',
  url: string,
  body?: unknown,
): Promise<T> {
  const response =
    method === 'get'
      ? await http.get(url)
      : method === 'post'
        ? await http.post(url, body)
        : method === 'patch'
          ? await http.patch(url, body)
          : await http.put(url, body)
  const envelope = response.data as ApiEnvelope<T>
  expect(envelope.code).toBe('0')
  expect(typeof envelope.trace_id).toBe('string')
  return envelope.data
}

function today(): string {
  return new Date().toISOString().slice(0, 10)
}

describe('认证链路', () => {
  it('登录 → MFA → me → 刷新 → 改密 → 绑定动态码 → 登出', async () => {
    const loginResponse = await http.post('/auth/login', { username: 'admin', password: 'demo123456' })
    const login = loginResponse.data as ApiEnvelope<{
      requiresMfa: boolean
      challengeToken: string
      mustChangePassword: boolean
    }>
    expect(login.code).toBe('0')
    expect(login.data.requiresMfa).toBe(true)
    expect(login.data.mustChangePassword).toBe(false)

    const tokens = await loginAs('admin')
    const me = await call<{
      userId: number
      username: string
      mfaBound: boolean
      mustChangePassword: boolean
      roles: string[]
      permissions: string[]
      dataScope: { type: string; merchantIds: number[] }
    }>('get', '/auth/me')
    expect(me.username).toBe('admin')
    expect(me.mfaBound).toBe(true)
    expect(me.permissions.length).toBe(15)
    expect(me.dataScope.type).toBe('ALL')

    // 刷新令牌
    const refreshed = await call<{ accessToken: string; expiresInSeconds: number }>(
      'post',
      '/auth/refresh',
      { refreshToken: tokens.refreshToken },
    )
    expect(refreshed.accessToken.length).toBeGreaterThan(0)
    expect(refreshed.expiresInSeconds).toBe(1800)

    // 改密验证放在 demo 账号上，避免影响后续用例用 admin 登录
    await loginAs('demo')
    await call<null>('post', '/auth/password', {
      oldPassword: 'demo123456',
      newPassword: 'newpass12345',
    })
    // 通过 api/auth 的登录封装调用（它带 skipAuthRefresh，不会误触发 401 刷新链）
    const badRelogin = (await loginApi({
      username: 'demo',
      password: 'demo123456',
    }).catch((error: unknown) => error)) as ApiError
    expect(badRelogin).toBeInstanceOf(ApiError)
    expect(badRelogin.code).toBe('10002')
    expect(badRelogin.message).toBe('用户名或密码不正确')
    const goodRelogin = await loginApi({ username: 'demo', password: 'newpass12345' })
    expect(goodRelogin.requiresMfa).toBe(false)

    // 回到 admin 继续后面的断言
    await loginAs('admin')

    const bind = await call<{ secretBase32: string; otpauthUri: string }>('post', '/auth/mfa/bind')
    expect(bind.otpauthUri.startsWith('otpauth://totp/')).toBe(true)
    await call<null>('post', '/auth/mfa/bind/confirm', { code: '123456' })
    await call<null>('post', '/auth/logout', { refreshToken: 'whatever' })
  })

  it('首次登录强制改密账号登录后 mustChangePassword=true', async () => {
    const loginResponse = await http.post('/auth/login', { username: 'newbie', password: 'demo123456' })
    const body = loginResponse.data as ApiEnvelope<{ mustChangePassword: boolean; requiresMfa: boolean }>
    expect(body.data.requiresMfa).toBe(false)
    expect(body.data.mustChangePassword).toBe(true)
  })

  it('未登录访问受保护接口返回 10002（前端据此刷新或跳登录）', async () => {
    resetHttpStateForTest()
    const error = (await http.get('/orders').catch((e: unknown) => e)) as ApiError
    expect(error).toBeInstanceOf(ApiError)
    expect(error.code).toBe('10002')
  })

  it('动态码错误返回 70005', async () => {
    const loginResponse = await http.post('/auth/login', { username: 'admin', password: 'demo123456' })
    const challenge = (loginResponse.data as ApiEnvelope<{ challengeToken: string }>).data.challengeToken
    const error = (await http
      .post('/auth/mfa/verify', { challengeToken: challenge, code: '000000' })
      .catch((e: unknown) => e)) as ApiError
    expect(error.code).toBe('70005')
  })
})

describe('订单', () => {
  it('列表（游标分页）→ 详情 → 创建 → 关单 → 查单 → 重新发起', async () => {
    await loginAs('admin')

    const page = await call<{ items: Array<{ outTradeNo: string; status: string }>; nextCursor: string | null }>(
      'get',
      '/orders?limit=5',
    )
    expect(page.items).toHaveLength(5)
    expect(page.nextCursor).not.toBeNull()

    // 多状态筛选：status=PAID,REFUNDING
    const multi = await call<{ items: Array<{ status: string }> }>('get', '/orders?status=PAID,REFUNDING&limit=20')
    expect(multi.items.every((item) => ['PAID', 'REFUNDING'].includes(item.status))).toBe(true)

    const detail = await call<{
      outTradeNo: string
      amountCents: number
      paidAmountCents: number
      refundedAmountCents: number
      refundableAmountCents: number
      feeAmountCents: number
      feeRateBp: number
      stateLogs: Array<{ source: string; event: string; occurredAt: string }>
      refunds: unknown[]
      payerOpenIdMasked: string | null
    }>('get', `/orders/${page.items[0].outTradeNo}`)
    expect(Number.isSafeInteger(detail.amountCents)).toBe(true)
    expect(detail.refundableAmountCents).toBe(
      Math.max(0, detail.paidAmountCents - detail.refundedAmountCents),
    )
    expect(detail.stateLogs.length).toBeGreaterThan(0)
    expect(detail.stateLogs[0].occurredAt).toMatch(/T/)

    // 创建订单：NATIVE 不需要 openId
    const prepay = await call<{ outTradeNo: string; prepayId: string; codeUrl: string | null }>('post', '/orders', {
      merchantId: 1,
      amountCents: 12345,
      payMethod: 'NATIVE',
      description: '单元测试下单',
    })
    expect(prepay.outTradeNo).toHaveLength(15)
    expect(prepay.prepayId.length).toBeGreaterThan(0)
    expect(prepay.codeUrl ?? '').toContain('weixin://')

    // JSAPI 缺 payerOpenId → 10001
    const jsapiError = (await http
      .post('/orders', { merchantId: 1, amountCents: 100, payMethod: 'JSAPI' })
      .catch((e: unknown) => e)) as ApiError
    expect(jsapiError.code).toBe('10001')

    const closed = await call<{ status: string; closeReason: string }>(
      'post',
      `/orders/${prepay.outTradeNo}/close`,
      { reason: '测试关单' },
    )
    expect(closed.status).toBe('CLOSED')
    expect(closed.closeReason).toBe('测试关单')

    // 已关闭订单不能重新发起
    const reprepayError = (await http
      .post(`/orders/${prepay.outTradeNo}/reprepay`)
      .catch((e: unknown) => e)) as ApiError
    expect(reprepayError.code).toBe('30007')

    // 查单：对 PAYING 订单补齐为 PAID
    const paying = await call<{ items: Array<{ outTradeNo: string; status: string }> }>(
      'get',
      '/orders?status=PAYING&limit=1',
    )
    if (paying.items.length > 0) {
      const queried = await call<{ status: string; transactionId: string | null }>(
        'post',
        `/orders/${paying.items[0].outTradeNo}/query`,
      )
      expect(['PAID', 'PAYING', 'CLOSED']).toContain(queried.status)
    }
  })
})

describe('退款', () => {
  it('列表 → 发起（小额即时成功）→ 查退款 → 大额需复核且不能自审', async () => {
    await loginAs('admin')

    const page = await call<{ items: Array<{ outRefundNo: string; status: string }> }>('get', '/refunds?limit=10')
    expect(page.items.length).toBeGreaterThan(0)

    const paidOrders = await call<{ items: Array<{ outTradeNo: string; refundableAmountCents: number }> }>(
      'get',
      '/orders?status=PAID&limit=5',
    )
    const target = paidOrders.items.find((item) => item.refundableAmountCents > 1000)
    expect(target).toBeDefined()

    const refund = await call<{ outRefundNo: string; status: string; requiresApproval: boolean }>(
      'post',
      '/refunds',
      { outTradeNo: target!.outTradeNo, amountCents: 100, reason: '单元测试退款' },
    )
    expect(refund.requiresApproval).toBe(false)
    expect(refund.status).toBe('SUCCESS')

    const queried = await call<{ status: string; outRefundNo: string }>(
      'post',
      `/refunds/${refund.outRefundNo}/query`,
    )
    expect(queried.outRefundNo).toBe(refund.outRefundNo)

    // 超出可退余额 → 40002
    const overError = (await http
      .post('/refunds', { outTradeNo: target!.outTradeNo, amountCents: 99999999, reason: '超额' })
      .catch((e: unknown) => e)) as ApiError
    expect(overError.code).toBe('40002')

    // 大额退款：需复核，且发起人不能自审自批
    const bigOrder = await call<{ items: Array<{ outTradeNo: string; refundableAmountCents: number }> }>(
      'get',
      '/orders?status=PAID,REFUNDING&limit=50',
    )
    const bigTarget = bigOrder.items.find((item) => item.refundableAmountCents > 600000)
    if (bigTarget) {
      const big = await call<{ outRefundNo: string; requiresApproval: boolean; status: string }>(
        'post',
        '/refunds',
        { outTradeNo: bigTarget.outTradeNo, amountCents: 600001, reason: '大额测试' },
      )
      expect(big.requiresApproval).toBe(true)
      expect(big.status).toBe('CREATED')

      const selfReviewError = (await http
        .post(`/refunds/${big.outRefundNo}/approve`, { note: '自己批自己' })
        .catch((e: unknown) => e)) as ApiError
      expect(selfReviewError.code).toBe('70001')

      // 换一个财务账号复核
      await loginAs('finance01')
      const approved = await call<{ status: string; approvedBy: string | null }>(
        'post',
        `/refunds/${big.outRefundNo}/approve`,
        { note: '已电话确认，同意退款' },
      )
      expect(approved.status).toBe('SUCCESS')
      expect(approved.approvedBy).not.toBeNull()
    }
  })
})

describe('商户与证书', () => {
  it('列表是纯数组 → 详情 → 改费率 → 启停用 → 绑 AppID → 证书 → 平台证书 → 密钥', async () => {
    await loginAs('admin')

    const merchants = await call<
      Array<{
        id: number
        merchantNo: string
        merchantType: string
        status: string
        feeRatePercent: string
        subAppIdBound: boolean
      }>
    >('get', '/merchants?limit=5')
    expect(Array.isArray(merchants)).toBe(true)
    expect(merchants.length).toBeGreaterThan(0)
    expect(merchants[0].feeRatePercent).toMatch(/^\d+\.\d{2}%$/)
    expect(merchants[0].merchantNo).toMatch(/^19000\d{5}$/)

    const target = merchants.find((item) => item.status === 'ACTIVE') ?? merchants[0]
    const detail = await call<{ id: number; merchantNo: string; feeRateBp: number }>(
      'get',
      `/merchants/${target.id}`,
    )
    expect(detail.id).toBe(target.id)

    const updated = await call<{ feeRateBp: number; feeRatePercent: string }>(
      'patch',
      `/merchants/${detail.id}`,
      { feeRateBp: 55 },
    )
    expect(updated.feeRateBp).toBe(55)

    await call<unknown>('post', `/merchants/${detail.id}/disable`, { reason: '测试停用' })
    const enabled = await call<{ status: string }>('post', `/merchants/${detail.id}/enable`)
    expect(enabled.status).toBe('ACTIVE')
    await call<unknown>('post', `/merchants/${detail.id}/sub-app-id`, { subAppId: 'wx0123456789abcdef' })

    const certs = await call<Array<{ id: number; status: string }>>('get', `/merchants/${detail.id}/certs`)
    expect(Array.isArray(certs)).toBe(true)
    const withRetired = await call<Array<{ status: string }>>(
      'get',
      `/merchants/${detail.id}/certs?includeRetired=true`,
    )
    expect(withRetired.length).toBeGreaterThanOrEqual(certs.length)

    const imported = await call<{ id: number; status: string }>('post', `/merchants/${detail.id}/certs`, {
      serialNo: `TEST${Date.now()}`,
      privateKeyPem: '-----BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----',
      notBefore: new Date().toISOString(),
      notAfter: new Date(Date.now() + 86400000).toISOString(),
    })
    expect(imported.status).toBe('ACTIVE')
    await call<null>('post', `/certs/${imported.id}/revoke`, { reason: '测试吊销' })

    const platformCerts = await call<Array<{ usable: boolean }>>('get', '/platform-certs')
    expect(platformCerts.length).toBeGreaterThan(0)
    const refreshed = await call<number>('post', '/platform-certs/refresh')
    expect(refreshed).toBeGreaterThan(0)

    // 密钥：32 字符校验
    const shortError = (await http
      .post(`/merchants/${detail.id}/api-v3-key`, { secret: 'short' })
      .catch((e: unknown) => e)) as ApiError
    expect(shortError.code).toBe('10001')

    await call<null>('post', `/merchants/${detail.id}/api-v3-key`, { secret: 'a'.repeat(32) })
    await call<null>('post', `/merchants/${detail.id}/app-secret`, { secret: 'b'.repeat(32) })
    const secrets = await call<{ apiV3KeyConfigured: boolean; appSecretConfigured: boolean }>(
      'get',
      `/merchants/${detail.id}/secrets/status`,
    )
    expect(secrets.apiV3KeyConfigured).toBe(true)
    expect(secrets.appSecretConfigured).toBe(true)
  })

  it('数据范围：运营账号只看到被授权商户', async () => {
    await loginAs('admin')
    const adminMerchants = await call<Array<{ id: number }>>('get', '/merchants?limit=100')

    await loginAs('operator02')
    const scopedMerchants = await call<Array<{ id: number }>>('get', '/merchants?limit=100')

    expect(scopedMerchants.length).toBeLessThan(adminMerchants.length)
    expect(scopedMerchants.every((merchant) => [1, 2].includes(merchant.id))).toBe(true)
  })
})

/** 与后端白名单一致的可用动作（用来挑选一个合法动作） */
const DIFF_ACTIONS: Record<string, string[]> = {
  D01: ['REBUILD_ORDER', 'FREEZE', 'IGNORE'],
  D02: ['FREEZE', 'IGNORE'],
  D03: ['FREEZE', 'IGNORE'],
  D04: ['SYNC_STATUS', 'IGNORE'],
  D05: ['FREEZE', 'IGNORE'],
  D06: ['FREEZE', 'IGNORE'],
  D07: ['MARK_DUPLICATE', 'IGNORE'],
}

describe('对账', () => {
  it('批次（date 必填）→ 详情 → 差异 → 处理 → 报告 → 触发对账', async () => {
    await loginAs('admin')

    // date 必填
    const missingDateError = (await http.get('/reconcile/batches').catch((e: unknown) => e)) as ApiError
    expect(missingDateError.code).toBe('10001')

    const batches = await call<Array<{ id: number; billDate: string; status: string }>>(
      'get',
      `/reconcile/batches?date=${today()}`,
    )
    expect(batches.length).toBeGreaterThan(0)
    const batchId = batches[0].id

    const batch = await call<{
      id: number
      diffTotal: number
      diffOpen: number
      assetLossRiskCount: number
      fileName: string | null
      fileHash: string | null
    }>('get', `/reconcile/batches/${batchId}`)
    expect(batch.id).toBe(batchId)
    expect(batch.diffTotal).toBeGreaterThanOrEqual(batch.diffOpen)
    expect(batch.fileName).not.toBeNull()

    const allDiffs = await call<Array<{ id: number; diffCode: string; status: string; autoFixable: boolean }>>(
      'get',
      `/reconcile/batches/${batchId}/diffs?onlyOpen=false`,
    )
    expect(allDiffs.length).toBe(batch.diffTotal)

    const openDiffs = await call<Array<{ status: string }>>('get', `/reconcile/batches/${batchId}/diffs`)
    expect(openDiffs.every((diff) => diff.status === 'OPEN')).toBe(true)

    const actions = await call<Array<{ code: string; label: string }>>('get', '/reconcile/actions')
    expect(actions.map((item) => item.code)).toEqual([
      'REBUILD_ORDER',
      'MARK_DUPLICATE',
      'SYNC_STATUS',
      'FREEZE',
      'IGNORE',
    ])

    const openDiff = allDiffs.find((diff) => diff.status === 'OPEN')
    if (openDiff) {
      // 白名单校验：只有 D01 允许 REBUILD_ORDER、只有 D07 允许 MARK_DUPLICATE
      const illegalAction = openDiff.diffCode === 'D01' ? 'MARK_DUPLICATE' : 'REBUILD_ORDER'
      const illegal = (await http
        .post(`/reconcile/batches/${batchId}/diffs/${openDiff.id}/handle`, { action: illegalAction })
        .catch((e: unknown) => e)) as ApiError
      expect(illegal.code).toBe('10001')

      const legalAction = DIFF_ACTIONS[openDiff.diffCode]?.[0] ?? 'IGNORE'
      await call<null>('post', `/reconcile/batches/${batchId}/diffs/${openDiff.id}/handle`, {
        action: legalAction,
        note: '单元测试处理',
      })

      // 已处理的差异不能重复处理
      const repeatError = (await http
        .post(`/reconcile/batches/${batchId}/diffs/${openDiff.id}/handle`, {
          action: 'IGNORE',
          note: '重复',
        })
        .catch((e: unknown) => e)) as ApiError
      expect(repeatError.code).toBe('50006')
    }

    const report = await http.get(`/reconcile/batches/${batchId}/report`, { responseType: 'blob' })
    expect(report.data).toBeInstanceOf(Blob)

    const run = await call<{
      batchesCreated: number
      batchesSucceeded: number
      batchesFailed: number
      diffCount: number
      failures: string[]
    }>('post', '/reconcile/run', { date: today() })
    expect(run.batchesCreated).toBeGreaterThanOrEqual(0)
    expect(Array.isArray(run.failures)).toBe(true)
  })
})

describe('报表', () => {
  it('看板与日报口径自洽（净入账 = 实收 − 手续费，退款率是百分比字符串）', async () => {
    await loginAs('admin')

    const dashboard = await call<{
      today: {
        transactionAmountCents: number
        refundAmountCents: number
        netReceivedAmountCents: number
        feeAmountCents: number
        refundRate: string
      }
      trend: unknown[]
      topMerchants: Array<{ merchantId: number; merchantName: string }>
      alerts: Record<string, number>
    }>('get', '/reports/dashboard')
    expect(dashboard.trend).toHaveLength(30)
    expect(dashboard.today.netReceivedAmountCents).toBe(
      dashboard.today.transactionAmountCents - dashboard.today.refundAmountCents,
    )
    expect(dashboard.today.refundRate).toMatch(/^\d+\.\d{2}%$/)
    expect(Object.keys(dashboard.alerts)).toEqual(
      expect.arrayContaining(['openDiffs', 'stuckOrders', 'certsExpiring', 'pendingRefunds']),
    )
    expect(dashboard.topMerchants.length).toBeGreaterThan(0)

    const from = new Date(Date.now() - 29 * 86400000).toISOString().slice(0, 10)
    const daily = await call<
      Array<{
        statDate: string
        merchantId: string
        netReceivedAmountCents: number
        transactionAmountCents: number
        refundAmountCents: number
        netSettlementAmountCents: number
        feeAmountCents: number
        refundRate: string
      }>
    >('get', `/reports/daily?from=${from}&to=${today()}`)
    expect(daily.length).toBeGreaterThan(0)
    daily.forEach((row) => {
      expect(typeof row.merchantId).toBe('string')
      expect(row.netReceivedAmountCents).toBe(row.transactionAmountCents - row.refundAmountCents)
      expect(row.netSettlementAmountCents).toBe(row.netReceivedAmountCents - row.feeAmountCents)
      expect(row.refundRate).toMatch(/^\d+\.\d{2}%$/)
      expect(Number.isSafeInteger(row.transactionAmountCents)).toBe(true)
    })

    // 日报导出（服务端 CSV）
    const exported = await http.get(`/reports/daily/export?from=${from}&to=${today()}`, {
      responseType: 'blob',
    })
    expect(exported.data).toBeInstanceOf(Blob)
  })

  it('报表时间区间非法返回 60001', async () => {
    await loginAs('admin')
    const error = (await http
      .get(`/reports/daily?from=${today()}&to=2020-01-01`)
      .catch((e: unknown) => e)) as ApiError
    expect(error.code).toBe('60001')
  })
})

describe('用户与角色', () => {
  it('用户列表（数组）→ 新增 → 停用/启用 → 重置密码 → 分配角色；角色与权限字典', async () => {
    await loginAs('admin')

    const users = await call<Array<{ id: number; username: string; mfaEnabled: boolean }>>(
      'get',
      '/users?limit=100',
    )
    expect(Array.isArray(users)).toBe(true)
    expect(users.length).toBeGreaterThan(3)

    const created = await call<{ id: number; username: string; mustChangePassword: boolean }>('post', '/users', {
      username: `tester_${Date.now()}`,
      displayName: '测试用户',
      password: 'password123',
      roleCodes: ['OPERATOR'],
    })
    expect(created.mustChangePassword).toBe(true)

    await call<null>('post', `/users/${created.id}/disable`, { reason: '测试停用' })
    await call<null>('post', `/users/${created.id}/enable`)
    await call<null>('post', `/users/${created.id}/reset-password`, { newPassword: 'another12345' })
    await call<null>('post', `/users/${created.id}/roles`, { roleCodes: ['FINANCE'] })

    const roles = await call<Array<{ code: string; permissions: string[]; dataScopeType: string }>>(
      'get',
      '/roles',
    )
    expect(roles.length).toBe(4)
    const superAdmin = roles.find((role) => role.code === 'SUPER_ADMIN')
    expect(superAdmin?.permissions).toHaveLength(15)

    const newRole = await call<{ code: string; permissions: string[] }>('post', '/roles', {
      code: 'TEST_ROLE',
      name: '测试角色',
      description: '单元测试',
      permissions: ['order:read', 'refund:create'],
      dataScopeType: 'ALL',
    })
    expect(newRole.code).toBe('TEST_ROLE')

    // 未知权限点 → 10001
    const badRole = (await http
      .post('/roles', {
        code: 'BAD_ROLE',
        name: '坏角色',
        permissions: ['nope:nope'],
        dataScopeType: 'ALL',
      })
      .catch((e: unknown) => e)) as ApiError
    expect(badRole.code).toBe('10001')

    const permissions = await call<Array<{ code: string; label: string }>>('get', '/permissions')
    expect(permissions).toHaveLength(15)
    expect(permissions.every((item) => item.code.includes(':') && item.label.length > 0)).toBe(true)
  })

  it('缺少权限点时返回 10003（运营账号不能建用户）', async () => {
    await loginAs('operator02')
    const error = (await http.get('/users').catch((e: unknown) => e)) as ApiError
    expect(error.code).toBe('10003')
    expect(error.httpStatus).toBe(403)
  })
})

describe('审计', () => {
  it('列表游标分页 + 哈希链校验 + 动作字典', async () => {
    await loginAs('admin')

    const first = await call<{ items: Array<{ hash: string; prevHash: string }>; nextCursor: string | null }>(
      'get',
      '/audit?limit=20',
    )
    expect(first.items).toHaveLength(20)
    expect(first.nextCursor).not.toBeNull()

    const from = new Date(Date.now() - 30 * 86400000).toISOString()
    const to = new Date().toISOString()
    const verified = await call<{ valid: boolean; checkedCount: number; brokenIndex: number | null }>(
      'get',
      `/audit/verify?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`,
    )
    expect(verified.valid).toBe(true)
    expect(verified.brokenIndex).toBeNull()
    expect(verified.checkedCount).toBeGreaterThan(100)

    const actions = await call<Array<{ code: string; label: string }>>('get', '/audit/actions')
    expect(actions.length).toBeGreaterThan(5)
  })
})

describe('系统', () => {
  it('健康看板与系统约定', async () => {
    await loginAs('admin')

    const health = await call<{
      version: string
      database: { status: string; latencyMs: number }
      redis: { status: string; latencyMs: number }
      openDiffs: number
      stuckOrders: number
      certAlerts: Array<{ level: number }>
      auditChain: { valid: boolean; checkedCount: number }
    }>('get', '/system/health')
    expect(health.database.status).toBe('UP')
    expect(health.redis.status).toBe('UP')
    expect(health.auditChain.valid).toBe(true)
    expect(Array.isArray(health.certAlerts)).toBe(true)

    const config = await call<{
      version: string
      timezone: string
      currency: string
      pageSizeLimit: number
      conventions: string
    }>('get', '/system/config')
    expect(config.timezone).toBe('Asia/Shanghai')
    expect(config.currency).toBe('CNY')
    expect(config.pageSizeLimit).toBeGreaterThan(0)
    expect(config.conventions).toContain('分')
  })

  it('系统接口需要 config:manage（财务账号无权访问）', async () => {
    await loginAs('finance01')
    const error = (await http.get('/system/health').catch((e: unknown) => e)) as ApiError
    expect(error.code).toBe('10003')
  })
})
