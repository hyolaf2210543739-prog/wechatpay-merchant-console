/**
 * Mock 接口实现：覆盖契约里的全部路由（57 个），字段名严格对齐后端 record。
 *
 * 与真实后端的额外一致性：
 * - 业务错误用 4xx/5xx + `{code:string,message,data:null,trace_id}` 返回；
 * - 每个路由声明所需权限点，缺权限返回 10003（403）；
 * - 数据范围（dataScopeType=MERCHANT）会真实过滤订单/退款/看板/报表/对账；
 * - 差异处理动作白名单与后端 `ReconcileApplicationService.allowedActions` 一致。
 */
import { ERROR_MESSAGES } from '@/utils/errorCode'
import {
  fakeHash,
  getDb,
  paidLike,
  permissionsOf,
  type DiffRecord,
  type MockDb,
  type OrderRecord,
  type StoreRecord,
  type UserRecord,
} from './data'
import type {
  AuditView,
  BatchDetailView,
  BatchView,
  ChainView,
  CodeLabel,
  CurrentUser,
  DailyRow,
  DashboardView,
  DiffHandleAction,
  LoginResult,
  MerchantType,
  MerchantView,
  OrderView,
  PrepayView,
  ReconcileDiffView,
  ReconcileRunResult,
  RefundView,
  RoleView,
  StoreView,
  TokenPair,
  UserView,
} from '../types'

/* ------------------------------------------------------------------ */
/* 会话状态                                                            */
/* ------------------------------------------------------------------ */

interface Session {
  username: string
  expiresAt: number
}

const accessSessions = new Map<string, Session>()
const refreshSessions = new Map<string, { username: string }>()
const mfaChallenges = new Map<string, { username: string; expiresAt: number }>()

const ACCESS_TTL_SECONDS = 1800
const CHALLENGE_TTL_MS = 5 * 60 * 1000

/** 演示用固定动态码 */
const DEMO_MFA_CODE = '123456'

let tokenSeq = 0
function newToken(prefix: string): string {
  tokenSeq += 1
  return `${prefix}_${Date.now().toString(36)}${tokenSeq.toString(36)}${Math.random().toString(36).slice(2, 8)}`
}

/* ------------------------------------------------------------------ */
/* 请求 / 响应                                                         */
/* ------------------------------------------------------------------ */

export interface MockRequest {
  method: string
  path: string
  params: Record<string, string>
  query: Record<string, string>
  body: Record<string, unknown>
  headers: Record<string, string>
}

export interface MockResponsePayload {
  body: unknown
  status: number
  headers?: Record<string, string>
}

type Json = Record<string, unknown>

function traceOf(req: MockRequest): string {
  return req.headers['x-trace-id'] ?? fakeHash(`${req.method}${req.path}${Date.now()}`)
}

function ok(data: unknown, req: MockRequest): MockResponsePayload {
  return {
    status: 200,
    body: { code: '0', message: 'ok', data: data ?? null, trace_id: traceOf(req) },
  }
}

/** 业务码 → HTTP 状态（对齐后端 GlobalExceptionHandler.mapStatus） */
function statusFor(code: string): number {
  switch (code) {
    case '10002':
    case '10008':
    case '10009':
      return 401
    case '10003':
    case '70001':
    case '70002':
      return 403
    case '10004':
    case '70004':
    case '70005':
      return 429
    case '10005':
    case '30002':
    case '30005':
    case '40005':
    case '50006':
      return 409
    case '10006':
    case '20001':
    case '30001':
    case '40001':
    case '50004':
    case '50005':
      return 404
    case '10007':
      return 500
    default:
      return 400
  }
}

function fail(code: string, req: MockRequest, message?: string, status?: number): MockResponsePayload {
  return {
    status: status ?? statusFor(code),
    body: {
      code,
      message: message ?? ERROR_MESSAGES[code] ?? '请求失败',
      data: null,
      trace_id: traceOf(req),
    },
  }
}

/* ------------------------------------------------------------------ */
/* 小工具                                                              */
/* ------------------------------------------------------------------ */

function str(body: Json, key: string): string {
  const value = body[key]
  return typeof value === 'string' ? value : ''
}

function optionalStr(body: Json, key: string): string | null {
  const value = body[key]
  return typeof value === 'string' && value.trim() !== '' ? value : null
}

function num(body: Json, key: string): number | null {
  const value = body[key]
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value))) return Number(value)
  return null
}

function strArray(body: Json, key: string): string[] {
  const value = body[key]
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : []
}

function paginate<T>(items: T[], query: Record<string, string>): { items: T[]; nextCursor: string | null } {
  const limitRaw = Number(query.limit ?? 20)
  const limit = Number.isFinite(limitRaw) ? Math.min(Math.max(1, Math.trunc(limitRaw)), 100) : 20
  const offsetRaw = Number(query.cursor ?? 0)
  const offset = Number.isFinite(offsetRaw) && offsetRaw > 0 ? Math.trunc(offsetRaw) : 0
  const slice = items.slice(offset, offset + limit)
  const nextOffset = offset + slice.length
  return { items: slice, nextCursor: nextOffset < items.length ? String(nextOffset) : null }
}

function inInstantRange(iso: string | null, from?: string, to?: string): boolean {
  if (!iso) return !from && !to
  if (from && iso < from) return false
  if (to && iso > to) return false
  return true
}

/** 逗号分隔的多值参数 → 数组 */
function listParam(value: string | undefined): string[] {
  if (!value) return []
  return value
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean)
}

function bearer(req: MockRequest): string | null {
  const header = req.headers.authorization
  if (!header) return null
  const matched = /^Bearer\s+(.+)$/i.exec(header)
  return matched ? matched[1] : null
}

function resolveActor(req: MockRequest): UserView | null {
  const token = bearer(req)
  if (!token) return null
  const session = accessSessions.get(token)
  if (!session || session.expiresAt < Date.now()) return null
  const db = getDb()
  return db.users.find((item) => item.username === session.username) ?? null
}

function buildCurrentUser(db: MockDb, actor: UserView): CurrentUser {
  const scoped = db.users.find((user) => user.username === actor.username)
  return {
    userId: actor.id,
    username: actor.username,
    displayName: actor.displayName,
    mfaBound: actor.mfaEnabled,
    mustChangePassword: actor.mustChangePassword,
    roles: [...actor.roles],
    permissions: permissionsOf(actor.roles, db.roles),
    dataScope: {
      type: actor.dataScopeType,
      merchantIds: scoped?.dataScopeMerchantIds ?? [],
      storeIds: scoped?.dataScopeStoreIds ?? [],
    },
  }
}

/** 数据范围：null 表示不限 */
function scopeMerchantIds(actor: UserView | null): number[] | null {
  if (!actor) return null
  if (actor.dataScopeType === 'ALL') return null
  const db = getDb()
  const scoped = db.users.find((user) => user.username === actor.username)
  return scoped?.dataScopeMerchantIds ?? []
}

function withinScope(actor: UserView | null, merchantId: number): boolean {
  const scope = scopeMerchantIds(actor)
  return scope === null || scope.includes(merchantId)
}

/* ------------------------------------------------------------------ */
/* 视图映射                                                            */
/* ------------------------------------------------------------------ */

function percentString(numerator: number, denominator: number): string {
  if (denominator === 0) return '0.00%'
  // 与后端 Percent.ratio 一致：万分比取整后输出 "x.yy%"
  const bp = Math.round((numerator * 10000) / denominator)
  const whole = Math.trunc(bp / 100)
  const fraction = Math.abs(bp % 100)
  return `${whole}.${String(fraction).padStart(2, '0')}%`
}

function merchantView(db: MockDb, id: number): MerchantView | null {
  const merchant = db.merchants.find((item) => item.id === id)
  if (!merchant) return null
  return {
    id: merchant.id,
    merchantNo: merchant.merchantNo,
    merchantName: merchant.merchantName,
    merchantType: merchant.merchantType,
    status: merchant.status,
    parentMerchantId: merchant.parentMerchantId,
    appId: merchant.appId,
    subAppId: merchant.subAppId,
    subAppIdBound: merchant.subAppIdBound,
    feeRateBp: merchant.feeRateBp,
    feeRatePercent: `${(merchant.feeRateBp / 100).toFixed(2)}%`,
    contactName: merchant.contactName,
    disabledReason: merchant.disabledReason,
    createdAt: merchant.createdAt,
    updatedAt: merchant.updatedAt,
  }
}

function maskOpenId(openId: string | null): string | null {
  if (!openId) return null
  if (openId.length <= 10) return '***'
  return `${openId.slice(0, 6)}****${openId.slice(-4)}`
}

function refundsOfOrder(db: MockDb, outTradeNo: string): RefundView[] {
  return db.refunds.filter((refund) => refund.outTradeNo === outTradeNo)
}

function orderView(db: MockDb, order: OrderRecord, withRelations = true): OrderView {
  const refunded = order.refundedAmountCents
  const refundableAmountCents = Math.max(0, order.paidAmountCents - refunded)
  return {
    id: order.id,
    outTradeNo: order.outTradeNo,
    merchantId: order.merchantId,
    storeId: order.storeId,
    appId: order.appId,
    subAppId: order.subAppId,
    channel: order.channel,
    payMethod: order.payMethod,
    amountCents: order.amountCents,
    paidAmountCents: order.paidAmountCents,
    refundedAmountCents: refunded,
    refundableAmountCents,
    feeAmountCents: order.feeAmountCents,
    feeRateBp: order.feeRateBp,
    status: order.status,
    refundable: paidLike(order.status) && refundableAmountCents > 0,
    transactionId: order.transactionId,
    description: order.description,
    payerOpenIdMasked: maskOpenId(order.payerOpenId),
    createdAt: order.createdAt,
    expireAt: order.expireAt,
    paidAt: order.paidAt,
    closedAt: order.closedAt,
    closeReason: order.closeReason,
    stateLogs: withRelations ? [...order.stateLogs].sort((a, b) => (a.occurredAt < b.occurredAt ? 1 : -1)) : [],
    refunds: withRelations ? refundsOfOrder(db, order.outTradeNo) : [],
  }
}

/* ------------------------------------------------------------------ */
/* 认证 handler                                                        */
/* ------------------------------------------------------------------ */

function issueTokens(username: string, mustChangePassword: boolean): LoginResult {
  const accessToken = newToken('at')
  const refreshToken = newToken('rt')
  accessSessions.set(accessToken, { username, expiresAt: Date.now() + ACCESS_TTL_SECONDS * 1000 })
  refreshSessions.set(refreshToken, { username })
  return {
    requiresMfa: false,
    challengeToken: null,
    accessToken,
    refreshToken,
    expiresInSeconds: ACCESS_TTL_SECONDS,
    mustChangePassword,
  }
}

const handleLogin: Handler = (req) => {
  const db = getDb()
  const username = str(req.body, 'username').trim()
  const password = str(req.body, 'password')
  if (!username || !password) return fail('10001', req)
  const user = db.users.find((item) => item.username === username)
  // 统一提示，避免用户名枚举
  if (!user || user.password !== password) return fail('10002', req, '用户名或密码不正确')
  if (user.status === 'DISABLED') return fail('70004', req)

  if (user.mfaEnabled) {
    const challengeToken = newToken('mfa')
    mfaChallenges.set(challengeToken, { username, expiresAt: Date.now() + CHALLENGE_TTL_MS })
    return ok(
      {
        requiresMfa: true,
        challengeToken,
        accessToken: null,
        refreshToken: null,
        expiresInSeconds: 0,
        mustChangePassword: user.mustChangePassword,
      } satisfies LoginResult,
      req,
    )
  }
  return ok(issueTokens(username, user.mustChangePassword), req)
}

const handleMfaVerify: Handler = (req) => {
  const challengeToken = str(req.body, 'challengeToken')
  const code = str(req.body, 'code')
  const challenge = mfaChallenges.get(challengeToken)
  if (!challenge || challenge.expiresAt < Date.now()) return fail('70005', req, '动态验证码已过期，请重新登录')
  if (code !== DEMO_MFA_CODE) return fail('70005', req)
  mfaChallenges.delete(challengeToken)
  const db = getDb()
  const user = db.users.find((item) => item.username === challenge.username)
  const issued = issueTokens(challenge.username, user?.mustChangePassword ?? false)
  const pair: TokenPair = {
    accessToken: issued.accessToken as string,
    refreshToken: issued.refreshToken as string,
    expiresInSeconds: issued.expiresInSeconds,
  }
  return ok(pair, req)
}

const handleRefresh: Handler = (req) => {
  const refreshToken = str(req.body, 'refreshToken')
  const session = refreshSessions.get(refreshToken)
  if (!session) return fail('10002', req)
  refreshSessions.delete(refreshToken)
  const db = getDb()
  const user = db.users.find((item) => item.username === session.username)
  const issued = issueTokens(session.username, user?.mustChangePassword ?? false)
  const pair: TokenPair = {
    accessToken: issued.accessToken as string,
    refreshToken: issued.refreshToken as string,
    expiresInSeconds: issued.expiresInSeconds,
  }
  return ok(pair, req)
}

const handleLogout: Handler = (req) => {
  const refreshToken = str(req.body, 'refreshToken')
  if (refreshToken) refreshSessions.delete(refreshToken)
  const token = bearer(req)
  if (token) accessSessions.delete(token)
  return ok(null, req)
}

const handleMe: Handler = (req) => {
  const actor = resolveActor(req)
  if (!actor) return fail('10002', req)
  return ok(buildCurrentUser(getDb(), actor), req)
}

const handleChangePassword: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  if (!actor) return fail('10002', req)
  const oldPassword = str(req.body, 'oldPassword')
  const newPassword = str(req.body, 'newPassword')
  if (!oldPassword || !newPassword) return fail('10001', req)
  if (newPassword.length < 8) return fail('10001', req, '新密码至少 8 位')
  const record = db.users.find((item) => item.username === actor.username)
  if (!record || record.password !== oldPassword) return fail('10001', req, '原密码不正确')
  record.password = newPassword
  record.mustChangePassword = false
  return ok(null, req)
}

const handleMfaBind: Handler = (req) => {
  const actor = resolveActor(req)
  if (!actor) return fail('10002', req)
  const secretBase32 = 'JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP'
  return ok(
    {
      secretBase32,
      otpauthUri: `otpauth://totp/%E5%BE%AE%E4%BF%A1%E6%94%AF%E4%BB%98%E5%90%8E%E5%8F%B0:${actor.username}?secret=${secretBase32}&issuer=WXMC`,
    },
    req,
  )
}

const handleMfaBindConfirm: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  if (!actor) return fail('10002', req)
  if (str(req.body, 'code') !== DEMO_MFA_CODE) return fail('70005', req)
  const record = db.users.find((item) => item.username === actor.username)
  if (record) record.mfaEnabled = true
  return ok(null, req)
}

/* ------------------------------------------------------------------ */
/* 订单 handler                                                        */
/* ------------------------------------------------------------------ */

const listOrders: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const statuses = listParam(req.query.status)
  const merchantId = req.query.merchantId ? Number(req.query.merchantId) : null
  const storeId = req.query.storeId ? Number(req.query.storeId) : null
  const { outTradeNo, transactionId, from, to } = req.query

  const filtered = db.orders
    .filter((order) => withinScope(actor, order.merchantId))
    .filter((order) => (statuses.length > 0 ? statuses.includes(order.status) : true))
    .filter((order) => (merchantId !== null ? order.merchantId === merchantId : true))
    .filter((order) => (storeId !== null ? order.storeId === storeId : true))
    .filter((order) => (outTradeNo ? order.outTradeNo.includes(outTradeNo) : true))
    .filter((order) => (transactionId ? (order.transactionId ?? '').includes(transactionId) : true))
    .filter((order) => inInstantRange(order.createdAt, from, to))
    .sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))

  const page = paginate(filtered, req.query)
  return ok({ items: page.items.map((order) => orderView(db, order, false)), nextCursor: page.nextCursor }, req)
}

const getOrder: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail('30001', req)
  if (!withinScope(actor, order.merchantId)) return fail('70002', req)
  return ok(orderView(db, order), req)
}

const createOrder: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const merchantId = num(req.body, 'merchantId')
  const amountCents = num(req.body, 'amountCents')
  const payMethod = str(req.body, 'payMethod')
  if (!merchantId || amountCents === null || !payMethod) return fail('10001', req)
  if (amountCents < 1 || amountCents > 100000000) return fail('30004', req)
  if (!withinScope(actor, merchantId)) return fail('70002', req)

  const merchant = db.merchants.find((item) => item.id === merchantId)
  if (!merchant) return fail('20001', req)
  if (merchant.status !== 'ACTIVE') return fail('20002', req)
  if (payMethod === 'JSAPI' && !str(req.body, 'payerOpenId')) {
    return fail('10001', req, 'JSAPI 支付需要 payerOpenId')
  }

  const now = new Date().toISOString()
  const storeId = num(req.body, 'storeId')
  const store = merchant.stores.find((item) => item.id === storeId) ?? merchant.stores[0]
  const outTradeNo = `T${now.slice(0, 10).replace(/-/g, '')}${String(db.orders.length + 1).padStart(6, '0')}`
  const order: OrderRecord = {
    id: db.orders.length + 1,
    outTradeNo,
    merchantId,
    storeId: store?.id ?? null,
    appId: merchant.appId,
    subAppId: merchant.subAppId,
    channel: 'WECHAT',
    payMethod: payMethod as OrderRecord['payMethod'],
    amountCents,
    paidAmountCents: 0,
    refundedAmountCents: 0,
    feeAmountCents: 0,
    feeRateBp: merchant.feeRateBp,
    status: 'CREATED',
    transactionId: null,
    description: optionalStr(req.body, 'description'),
    payerOpenId: optionalStr(req.body, 'payerOpenId'),
    createdAt: now,
    expireAt: new Date(Date.now() + 2 * 3600 * 1000).toISOString(),
    paidAt: null,
    closedAt: null,
    closeReason: null,
    stateLogs: [
      {
        fromStatus: null,
        toStatus: 'CREATED',
        event: 'PREPAY_CREATED',
        source: 'MANUAL',
        sourceLabel: '人工',
        detail: '后台创建订单',
        occurredAt: now,
      },
    ],
  }
  db.orders.unshift(order)

  const prepay: PrepayView = {
    outTradeNo,
    prepayId: `wx${fakeHash(outTradeNo).slice(0, 16)}`,
    codeUrl: payMethod === 'NATIVE' ? `weixin://wxpay/bizpayurl?pr=${fakeHash(outTradeNo).slice(0, 10)}` : null,
    status: 'CREATED',
    expireAt: order.expireAt,
    message: '预支付单已创建',
  }
  return ok(prepay, req)
}

const reprepayOrder: Handler = (req) => {
  const db = getDb()
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail('30001', req)
  if (paidLike(order.status)) return fail('30003', req, '订单已支付，无需重新发起')
  if (order.status === 'CLOSED') return fail('30007', req)
  const prepay: PrepayView = {
    outTradeNo: order.outTradeNo,
    prepayId: `wx${fakeHash(`${order.outTradeNo}${Date.now()}`).slice(0, 16)}`,
    codeUrl: order.payMethod === 'NATIVE' ? `weixin://wxpay/bizpayurl?pr=${fakeHash(order.outTradeNo).slice(0, 10)}` : null,
    status: order.status,
    expireAt: order.expireAt,
    message: '已重新生成预支付单',
  }
  return ok(prepay, req)
}

const closeOrder: Handler = (req) => {
  const db = getDb()
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail('30001', req)
  if (paidLike(order.status)) return fail('30005', req)
  if (order.status === 'CLOSED') return fail('30003', req)
  const reason = str(req.body, 'reason')
  if (!reason) return fail('10001', req, '关单原因必填')
  const now = new Date().toISOString()
  order.status = 'CLOSED'
  order.closedAt = now
  order.closeReason = reason
  order.stateLogs.push({
    fromStatus: 'PAYING',
    toStatus: 'CLOSED',
    event: 'ORDER_CLOSED',
    source: 'MANUAL',
    sourceLabel: '人工',
    detail: reason,
    occurredAt: now,
  })
  return ok(orderView(db, order), req)
}

const queryOrder: Handler = (req) => {
  const db = getDb()
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail('30001', req)
  const now = new Date().toISOString()
  if (order.status === 'PAYING' || order.status === 'CREATED') {
    // 模拟「回调丢失、主动查单补齐」
    order.status = 'PAID'
    order.paidAmountCents = order.amountCents
    order.paidAt = now
    order.transactionId = `42000${fakeHash(order.outTradeNo).slice(0, 16).toUpperCase()}`
    order.feeAmountCents = Math.round((order.amountCents * order.feeRateBp) / 10000)
    order.stateLogs.push({
      fromStatus: 'PAYING',
      toStatus: 'PAID',
      event: 'PAY_SUCCEEDED',
      source: 'QUERY',
      sourceLabel: '主动查单',
      detail: '主动查单发现渠道已支付，本地修正为 PAID',
      occurredAt: now,
    })
  }
  return ok(orderView(db, order), req)
}

/* ------------------------------------------------------------------ */
/* 退款 handler                                                        */
/* ------------------------------------------------------------------ */

const listRefunds: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const statuses = listParam(req.query.status)
  const merchantId = req.query.merchantId ? Number(req.query.merchantId) : null
  const { outRefundNo, outTradeNo, from, to } = req.query

  const orderMerchant = new Map(db.orders.map((order) => [order.outTradeNo, order.merchantId]))

  const filtered = db.refunds
    .filter((refund) => {
      const owner = orderMerchant.get(refund.outTradeNo)
      return owner === undefined ? true : withinScope(actor, owner)
    })
    .filter((refund) => (statuses.length > 0 ? statuses.includes(refund.status) : true))
    .filter((refund) =>
      merchantId !== null ? orderMerchant.get(refund.outTradeNo) === merchantId : true,
    )
    .filter((refund) => (outRefundNo ? refund.outRefundNo.includes(outRefundNo) : true))
    .filter((refund) => (outTradeNo ? refund.outTradeNo.includes(outTradeNo) : true))
    .filter((refund) => inInstantRange(refund.createdAt, from, to))
    .sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))

  return ok(paginate(filtered, req.query), req)
}

const createRefund: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const outTradeNo = str(req.body, 'outTradeNo')
  const amountCents = num(req.body, 'amountCents')
  if (!outTradeNo || amountCents === null) return fail('10001', req)
  if (amountCents < 1 || amountCents > 100000000) return fail('30004', req)
  const order = db.orders.find((item) => item.outTradeNo === outTradeNo)
  if (!order) return fail('30001', req)
  if (!withinScope(actor, order.merchantId)) return fail('70002', req)
  if (!paidLike(order.status)) return fail('30003', req)
  const remaining = order.amountCents - order.refundedAmountCents
  if (amountCents > remaining) return fail('40002', req, `最多可退 ${remaining} 分`)

  const now = new Date().toISOString()
  const requiresApproval = amountCents > 500000
  const refund: RefundView = {
    id: db.refunds.length + 1,
    outRefundNo: `R${outTradeNo.slice(1)}${String(db.refunds.length + 1).padStart(3, '0')}`,
    outTradeNo,
    amountCents,
    status: requiresApproval ? 'CREATED' : 'PROCESSING',
    channelRefundId: null,
    reason: optionalStr(req.body, 'reason'),
    operatorId: actor ? `U${actor.id}` : null,
    requiresApproval,
    approvedBy: null,
    approvedAt: null,
    failureCode: null,
    createdAt: now,
    finishedAt: null,
  }
  db.refunds.unshift(refund)

  // 小额直接成功（模拟渠道同步返回），大额留在 CREATED 等复核
  if (!requiresApproval) {
    refund.status = 'SUCCESS'
    refund.finishedAt = now
    refund.channelRefundId = `50300${fakeHash(`${refund.outRefundNo}${now}`).slice(0, 16).toUpperCase()}`
    order.refundedAmountCents += amountCents
    order.status = order.refundedAmountCents >= order.amountCents ? 'REFUNDED' : 'PARTIAL_REFUNDED'
    order.stateLogs.push({
      fromStatus: 'PAID',
      toStatus: order.status,
      event: 'REFUND_SUCCEEDED',
      source: 'MANUAL',
      sourceLabel: '人工',
      detail: `退款 ${refund.outRefundNo} 成功`,
      occurredAt: now,
    })
  } else {
    order.stateLogs.push({
      fromStatus: order.status,
      toStatus: 'REFUNDING',
      event: 'REFUND_REQUESTED',
      source: 'MANUAL',
      sourceLabel: '人工',
      detail: `发起退款 ${refund.outRefundNo}，待复核`,
      occurredAt: now,
    })
  }
  return ok(refund, req)
}

const approveRefund: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const refund = db.refunds.find((item) => item.outRefundNo === req.params.outRefundNo)
  if (!refund) return fail('40001', req)
  if (refund.status !== 'CREATED') return fail('40003', req, '仅待复核的退款可以审批')
  if (!refund.requiresApproval) return fail('40003', req)
  const note = str(req.body, 'note')
  if (!note) return fail('10001', req, '复核意见不能为空')
  // 双人复核：不能自己批自己
  const selfId = actor ? `U${actor.id}` : null
  if (refund.operatorId && refund.operatorId === selfId) {
    return fail('70001', req, '不能复核自己发起的退款')
  }

  const now = new Date().toISOString()
  refund.status = 'SUCCESS'
  refund.approvedBy = actor ? `U${actor.id}` : 'system'
  refund.approvedAt = now
  refund.finishedAt = now
  refund.channelRefundId = `50300${fakeHash(`${refund.outRefundNo}${now}`).slice(0, 16).toUpperCase()}`

  const order = db.orders.find((item) => item.outTradeNo === refund.outTradeNo)
  if (order) {
    order.refundedAmountCents += refund.amountCents
    order.status = order.refundedAmountCents >= order.amountCents ? 'REFUNDED' : 'PARTIAL_REFUNDED'
    order.stateLogs.push({
      fromStatus: 'REFUNDING',
      toStatus: order.status,
      event: 'REFUND_SUCCEEDED',
      source: 'MANUAL',
      sourceLabel: '人工',
      detail: `退款 ${refund.outRefundNo} 复核通过：${note}`,
      occurredAt: now,
    })
  }
  return ok(refund, req)
}

const queryRefund: Handler = (req) => {
  const db = getDb()
  const refund = db.refunds.find((item) => item.outRefundNo === req.params.outRefundNo)
  if (!refund) return fail('40001', req)
  const now = new Date().toISOString()
  if (refund.status === 'PROCESSING') {
    refund.status = 'SUCCESS'
    refund.finishedAt = now
    refund.channelRefundId = `50300${fakeHash(`${refund.outRefundNo}${now}`).slice(0, 16).toUpperCase()}`
    const order = db.orders.find((item) => item.outTradeNo === refund.outTradeNo)
    if (order) {
      order.refundedAmountCents += refund.amountCents
      order.status = order.refundedAmountCents >= order.amountCents ? 'REFUNDED' : 'PARTIAL_REFUNDED'
    }
  }
  return ok(refund, req)
}

/* ------------------------------------------------------------------ */
/* 商户与证书 handler                                                  */
/* ------------------------------------------------------------------ */

const listMerchants: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const status = req.query.status
  const keyword = req.query.keyword ?? ''
  const limitRaw = Number(req.query.limit ?? 100)
  const limit = Number.isFinite(limitRaw) ? Math.min(Math.max(1, Math.trunc(limitRaw)), 100) : 100

  const items = db.merchants
    .filter((merchant) => withinScope(actor, merchant.id))
    .filter((merchant) => (status ? merchant.status === status : true))
    .filter((merchant) =>
      keyword
        ? merchant.merchantName.includes(keyword) ||
          merchant.merchantNo.includes(keyword) ||
          (merchant.contactName ?? '').includes(keyword)
        : true,
    )
    .sort((a, b) => (a.updatedAt < b.updatedAt ? 1 : -1))
    .slice(0, limit)
    .map((merchant) => merchantView(db, merchant.id))
    .filter((view): view is MerchantView => view !== null)

  return ok(items, req)
}

const createMerchant: Handler = (req) => {
  const db = getDb()
  const merchantNo = str(req.body, 'merchantNo').trim()
  const merchantName = str(req.body, 'merchantName').trim()
  const merchantType = str(req.body, 'merchantType')
  const feeRateBp = num(req.body, 'feeRateBp')
  if (!merchantNo || !merchantName || !merchantType || feeRateBp === null) return fail('10001', req)
  if (feeRateBp < 0 || feeRateBp > 10000) return fail('10001', req, '费率必须在 0~10000 基点之间')
  if (db.merchants.some((merchant) => merchant.merchantNo === merchantNo)) {
    return fail('10001', req, '商户号已存在')
  }
  const now = new Date().toISOString()
  const id = db.merchants.length + 1
  db.merchants.unshift({
    id,
    merchantNo,
    merchantName,
    merchantType: merchantType as MerchantType,
    status: 'PENDING',
    parentMerchantId: num(req.body, 'parentMerchantId'),
    appId: optionalStr(req.body, 'appId'),
    subAppId: optionalStr(req.body, 'subAppId'),
    subAppIdBound: false,
    feeRateBp,
    contactName: optionalStr(req.body, 'contactName'),
    disabledReason: null,
    createdAt: now,
    updatedAt: now,
    stores: [],
    apiV3KeyConfigured: false,
    appSecretConfigured: false,
  })
  return ok(merchantView(db, id), req)
}

const getMerchant: Handler = (req) => {
  const db = getDb()
  const id = Number(req.params.id)
  const view = merchantView(db, id)
  if (!view) return fail('20001', req)
  return ok(view, req)
}

const updateMerchant: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === Number(req.params.id))
  if (!merchant) return fail('20001', req)
  const feeRateBp = num(req.body, 'feeRateBp')
  if (feeRateBp !== null) {
    if (feeRateBp < 0 || feeRateBp > 10000) return fail('10001', req, '费率必须在 0~10000 基点之间')
    merchant.feeRateBp = feeRateBp
  }
  if ('contactName' in req.body) merchant.contactName = optionalStr(req.body, 'contactName')
  merchant.updatedAt = new Date().toISOString()
  return ok(merchantView(db, merchant.id), req)
}

const toggleMerchant = (activate: boolean): Handler => (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === Number(req.params.id))
  if (!merchant) return fail('20001', req)
  if (activate) {
    merchant.status = 'ACTIVE'
    merchant.disabledReason = null
  } else {
    const reason = str(req.body, 'reason')
    if (!reason) return fail('10001', req, '停用原因必填')
    merchant.status = 'DISABLED'
    merchant.disabledReason = reason
  }
  merchant.updatedAt = new Date().toISOString()
  return ok(merchantView(db, merchant.id), req)
}

const bindSubAppId: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === Number(req.params.id))
  if (!merchant) return fail('20001', req)
  const subAppId = str(req.body, 'subAppId').trim()
  if (!/^wx[0-9a-fA-F]{16}$/.test(subAppId)) {
    return fail('10001', req, '子商户 AppID 格式不正确（wx + 16 位十六进制）')
  }
  if (db.merchants.some((item) => item.id !== merchant.id && item.subAppId === subAppId)) {
    return fail('20003', req, '该 AppID 已绑定其他商户')
  }
  merchant.subAppId = subAppId
  merchant.subAppIdBound = true
  merchant.updatedAt = new Date().toISOString()
  return ok(merchantView(db, merchant.id), req)
}

const listMerchantCerts: Handler = (req) => {
  const db = getDb()
  const merchantId = Number(req.params.id)
  if (!db.merchants.some((item) => item.id === merchantId)) return fail('20001', req)
  const includeRetired = req.query.includeRetired === 'true'
  const items = db.certs
    .filter((cert) => cert.merchantId === merchantId)
    .filter((cert) => (includeRetired ? true : cert.status !== 'RETIRED'))
    .map((cert) => ({
      id: cert.id,
      serialNo: cert.serialNo,
      status: cert.status,
      notBefore: cert.notBefore,
      notAfter: cert.notAfter,
      createdAt: cert.createdAt,
      retiredAt: cert.retiredAt,
    }))
  return ok(items, req)
}

const importMerchantCert: Handler = (req) => {
  const db = getDb()
  const merchantId = Number(req.params.id)
  if (!db.merchants.some((item) => item.id === merchantId)) return fail('20001', req)
  const serialNo = str(req.body, 'serialNo').trim()
  const privateKeyPem = str(req.body, 'privateKeyPem')
  const notBefore = str(req.body, 'notBefore')
  const notAfter = str(req.body, 'notAfter')
  if (!serialNo || !privateKeyPem || !notBefore || !notAfter) return fail('10001', req)
  if (!privateKeyPem.includes('PRIVATE KEY')) return fail('10001', req, '私钥 PEM 格式不正确')
  if (notAfter <= notBefore) return fail('20004', req, '证书有效期不合法')
  if (db.certs.some((cert) => cert.serialNo === serialNo)) return fail('10001', req, '证书序列号已存在')

  // 新证书接入：原 ACTIVE 降级为 ROTATING（与后端轮换语义一致）
  db.certs
    .filter((cert) => cert.merchantId === merchantId && cert.status === 'ACTIVE')
    .forEach((cert) => {
      cert.status = 'ROTATING'
    })

  const cert = {
    id: db.certs.length + 1,
    merchantId,
    serialNo,
    status: (new Date(notAfter).valueOf() < Date.now() ? 'EXPIRED' : 'ACTIVE') as CertViewStatus,
    notBefore,
    notAfter,
    createdAt: new Date().toISOString(),
    retiredAt: null,
  }
  db.certs.push(cert)
  return ok(
    {
      id: cert.id,
      serialNo: cert.serialNo,
      status: cert.status,
      notBefore: cert.notBefore,
      notAfter: cert.notAfter,
      createdAt: cert.createdAt,
      retiredAt: cert.retiredAt,
    },
    req,
  )
}

type CertViewStatus = 'ACTIVE' | 'ROTATING' | 'EXPIRED' | 'RETIRED'

const revokeCert: Handler = (req) => {
  const db = getDb()
  const cert = db.certs.find((item) => item.id === Number(req.params.certId))
  if (!cert) return fail('20005', req, '证书不存在')
  const reason = str(req.body, 'reason')
  if (!reason) return fail('10001', req, '吊销原因必填')
  cert.status = 'RETIRED'
  cert.retiredAt = new Date().toISOString()
  return ok(null, req)
}

const listPlatformCerts: Handler = (req) => ok(getDb().platformCerts, req)

const refreshPlatformCerts: Handler = (req) => {
  const db = getDb()
  db.platformCerts.forEach((cert) => {
    cert.usable = new Date(cert.notAfter).valueOf() > Date.now()
  })
  return ok(db.merchants.filter((merchant) => merchant.status === 'ACTIVE').length, req)
}

const setMerchantSecret = (kind: 'apiV3Key' | 'appSecret'): Handler => (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === Number(req.params.id))
  if (!merchant) return fail('20001', req)
  const secret = str(req.body, 'secret')
  if (!secret) return fail('10001', req, '密钥不能为空')
  if (kind === 'apiV3Key' && secret.length !== 32) return fail('10001', req, 'APIv3 密钥必须为 32 个字符')
  if (kind === 'appSecret' && secret.length !== 32) return fail('10001', req, 'AppSecret 必须为 32 个字符')
  if (kind === 'apiV3Key') merchant.apiV3KeyConfigured = true
  else merchant.appSecretConfigured = true
  merchant.updatedAt = new Date().toISOString()
  return ok(null, req)
}

const merchantSecretsStatus: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === Number(req.params.id))
  if (!merchant) return fail('20001', req)
  return ok(
    {
      apiV3KeyConfigured: merchant.apiV3KeyConfigured,
      appSecretConfigured: merchant.appSecretConfigured,
    },
    req,
  )
}

/* ------------------------------------------------------------------ */
/* 门店 handler                                                        */
/* ------------------------------------------------------------------ */

/** 门店编码规则与后端 Store.CODE_PATTERN 一致 */
const STORE_CODE_PATTERN = /^[A-Za-z0-9_-]{6,32}$/
/** 门店名称上限与 DDL VARCHAR(64) 一致 */
const STORE_NAME_MAX_LENGTH = 64

function toStoreView(store: StoreRecord): StoreView {
  return {
    id: store.id,
    merchantId: store.merchantId,
    storeCode: store.storeCode,
    storeName: store.storeName,
    status: store.status,
    version: store.version,
    createdAt: store.createdAt,
    updatedAt: store.updatedAt,
  }
}

function nextStoreId(): number {
  const db = getDb()
  return db.stores.reduce((max, store) => Math.max(max, store.id), 0) + 1
}

const listStores: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const merchantIdRaw = req.query.merchantId
  // 后端 merchantId 必填：缺失即 400/10001
  if (!merchantIdRaw) return fail('10001', req, 'merchantId 必填')
  const merchantId = Number(merchantIdRaw)
  if (!Number.isFinite(merchantId)) return fail('10001', req, 'merchantId 必须是数字')
  // 越权先拦（后端也是先 scope.requireMerchantAccess）
  if (!withinScope(actor, merchantId)) return fail('70002', req)
  if (!db.merchants.some((merchant) => merchant.id === merchantId)) {
    return fail('20001', req)
  }

  const includeDisabled = req.query.includeDisabled === 'true'
  const limitRaw = Number(req.query.limit ?? 100)
  const limit = Number.isFinite(limitRaw) ? Math.min(Math.max(1, Math.trunc(limitRaw)), 100) : 100

  const items = db.stores
    .filter((store) => store.merchantId === merchantId)
    .filter((store) => (includeDisabled ? true : store.status === 'ACTIVE'))
    .sort((a, b) => a.id - b.id)
    .slice(0, limit)
    .map(toStoreView)

  return ok(items, req)
}

const createStore: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const merchantId = num(req.body, 'merchantId')
  const storeCode = str(req.body, 'storeCode').trim()
  const storeName = str(req.body, 'storeName').trim()

  if (merchantId === null || !storeCode || !storeName) return fail('10001', req)
  if (!withinScope(actor, merchantId)) return fail('70002', req)

  const merchant = db.merchants.find((item) => item.id === merchantId)
  if (!merchant) return fail('20001', req, `商户不存在: ${merchantId}`)
  if (!STORE_CODE_PATTERN.test(storeCode)) {
    return fail('10001', req, '门店编码需为 6~32 位字母、数字、下划线或中划线')
  }
  if (storeName.length > STORE_NAME_MAX_LENGTH) {
    return fail('10001', req, `门店名称不能超过 ${STORE_NAME_MAX_LENGTH} 个字符`)
  }
  if (db.stores.some((store) => store.merchantId === merchantId && store.storeCode === storeCode)) {
    return fail('10001', req, `门店编码已存在: ${storeCode}`)
  }

  const now = new Date().toISOString()
  const store: StoreRecord = {
    id: nextStoreId(),
    merchantId,
    storeCode,
    storeName,
    status: 'ACTIVE',
    version: 1,
    createdAt: now,
    updatedAt: now,
  }
  // merchant.stores 与 db.stores 共享同一批对象引用，两处都要挂上
  db.stores.push(store)
  merchant.stores.push(store)
  merchant.updatedAt = now

  return ok(toStoreView(store), req)
}

const updateStore: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const store = db.stores.find((item) => item.id === Number(req.params.id))
  if (!store) return fail('10006', req, '门店不存在')
  if (!withinScope(actor, store.merchantId)) return fail('70002', req)

  const hasName = 'storeName' in req.body
  const hasStatus = 'status' in req.body
  if (!hasName && !hasStatus) return fail('10001', req, '至少提供 storeName 或 status')

  if (hasName) {
    const storeName = str(req.body, 'storeName').trim()
    if (!storeName) return fail('10001', req, '门店名称不能为空')
    if (storeName.length > STORE_NAME_MAX_LENGTH) {
      return fail('10001', req, `门店名称不能超过 ${STORE_NAME_MAX_LENGTH} 个字符`)
    }
    store.storeName = storeName
  }
  if (hasStatus) {
    const status = str(req.body, 'status')
    if (status !== 'ACTIVE' && status !== 'DISABLED') {
      return fail('10001', req, 'status 只能是 ACTIVE 或 DISABLED')
    }
    store.status = status
  }

  // 与后端乐观锁一致：每次成功修改 version +1
  store.version += 1
  store.updatedAt = new Date().toISOString()
  return ok(toStoreView(store), req)
}

/* ------------------------------------------------------------------ */
/* 对账 handler                                                        */
/* ------------------------------------------------------------------ */

const listBatches: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const date = req.query.date
  if (!date) return fail('10001', req, 'date 必填（YYYY-MM-DD）')
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) return fail('10001', req, 'date 格式应为 YYYY-MM-DD')

  const items: BatchView[] = db.batches
    .filter((batch) => withinScope(actor, batch.merchantId))
    .filter((batch) => batch.billDate === date)
    .map((batch) => ({
      id: batch.id,
      merchantId: batch.merchantId,
      billType: batch.billType,
      billDate: batch.billDate,
      status: batch.status,
      totalCount: batch.totalCount,
      totalAmountCents: batch.totalAmountCents,
      fileHash: batch.fileHash,
      failureReason: batch.failureReason,
      createdAt: batch.createdAt,
      finishedAt: batch.finishedAt,
    }))
  return ok(items, req)
}

const runReconcile: Handler = (req) => {
  const db = getDb()
  const date = str(req.body, 'date')
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) return fail('10001', req, 'date 格式应为 YYYY-MM-DD')
  if (db.batches.some((batch) => batch.billDate === date && batch.status === 'RUNNING')) {
    return fail('10001', req, '该日期对账任务正在执行中')
  }

  const existing = db.batches.filter((batch) => batch.billDate === date)
  if (existing.length === 0) {
    const merchants = db.merchants.filter((merchant) => merchant.status === 'ACTIVE').slice(0, 2)
    merchants.forEach((merchant) => {
      const dayOrders = db.orders.filter(
        (order) => order.merchantId === merchant.id && order.createdAt.slice(0, 10) === date,
      )
      const id = db.batches.length + 1
      db.batches.unshift({
        id,
        merchantId: merchant.id,
        billType: 'TRADE',
        billDate: date,
        status: 'SUCCESS',
        totalCount: dayOrders.length,
        totalAmountCents: dayOrders.reduce((sum, order) => sum + order.amountCents, 0),
        fileHash: fakeHash(`${id}:${date}`),
        failureReason: null,
        createdAt: new Date().toISOString(),
        finishedAt: new Date().toISOString(),
        fileName: `TRADE_${date}_${merchant.merchantNo}.csv`,
        storagePath: `/data/bills/${date}/${merchant.merchantNo}.csv.gz`,
      })
    })
  }

  const created = db.batches.filter((batch) => batch.billDate === date)
  const result: ReconcileRunResult = {
    batchesCreated: created.length,
    batchesSucceeded: created.filter((batch) => batch.status !== 'FAILED').length,
    batchesFailed: created.filter((batch) => batch.status === 'FAILED').length,
    diffCount: db.diffs.filter((diff) => created.some((batch) => batch.id === diff.batchId)).length,
    assetLossRiskCount: db.diffs.filter(
      (diff) => diff.assetLossRisk && created.some((batch) => batch.id === diff.batchId),
    ).length,
    failures: [],
  }
  return ok(result, req)
}

const getBatch: Handler = (req) => {
  const db = getDb()
  const batch = db.batches.find((item) => item.id === Number(req.params.id))
  if (!batch) return fail('50004', req)
  const batchDiffs = db.diffs.filter((diff) => diff.batchId === batch.id)
  const detail: BatchDetailView = {
    id: batch.id,
    merchantId: batch.merchantId,
    billType: batch.billType,
    billDate: batch.billDate,
    status: batch.status,
    totalCount: batch.totalCount,
    totalAmountCents: batch.totalAmountCents,
    fileHash: batch.fileHash,
    failureReason: batch.failureReason,
    createdAt: batch.createdAt,
    finishedAt: batch.finishedAt,
    diffTotal: batchDiffs.length,
    diffOpen: batchDiffs.filter((diff) => diff.status === 'OPEN').length,
    assetLossRiskCount: batchDiffs.filter((diff) => diff.assetLossRisk).length,
    fileName: batch.fileName,
    storagePath: batch.storagePath,
  }
  return ok(detail, req)
}

const listDiffs: Handler = (req) => {
  const db = getDb()
  const batchId = Number(req.params.id)
  if (!db.batches.some((item) => item.id === batchId)) return fail('50004', req)
  const code = req.query.code
  const onlyOpen = req.query.onlyOpen === undefined ? true : req.query.onlyOpen === 'true'
  const items: ReconcileDiffView[] = db.diffs
    .filter((diff) => diff.batchId === batchId)
    .filter((diff) => (code ? diff.diffCode === code : true))
    .filter((diff) => (onlyOpen ? diff.status === 'OPEN' : true))
    .map(toDiffView)
  return ok(items, req)
}

function toDiffView(diff: DiffRecord): ReconcileDiffView {
  return {
    id: diff.id,
    batchId: diff.batchId,
    diffCode: diff.diffCode,
    diffCodeLabel: diff.diffCodeLabel,
    outTradeNo: diff.outTradeNo,
    outRefundNo: diff.outRefundNo,
    channelTxnId: diff.channelTxnId,
    localAmountCents: diff.localAmountCents,
    channelAmountCents: diff.channelAmountCents,
    amountGapCents: diff.amountGapCents,
    detail: diff.detail,
    status: diff.status,
    assetLossRisk: diff.assetLossRisk,
    autoFixable: diff.autoFixable,
    handledBy: diff.handledBy,
    handlingAction: diff.handlingAction,
    handledNote: diff.handledNote,
  }
}

/** 与后端 ReconcileApplicationService.allowedActions 保持一致 */
const ALLOWED_ACTIONS: Record<string, DiffHandleAction[]> = {
  D01: ['REBUILD_ORDER', 'FREEZE', 'IGNORE'],
  D02: ['FREEZE', 'IGNORE'],
  D03: ['FREEZE', 'IGNORE'],
  D04: ['SYNC_STATUS', 'IGNORE'],
  D05: ['FREEZE', 'IGNORE'],
  D06: ['FREEZE', 'IGNORE'],
  D07: ['MARK_DUPLICATE', 'IGNORE'],
}

const handleDiff: Handler = (req) => {
  const db = getDb()
  const batchId = Number(req.params.batchId)
  const diffId = Number(req.params.diffId)
  const diff = db.diffs.find((item) => item.id === diffId && item.batchId === batchId)
  if (!diff) return fail('50005', req)
  if (diff.status !== 'OPEN') return fail('50006', req)
  const action = str(req.body, 'action') as DiffHandleAction
  const note = str(req.body, 'note')
  if (!action) return fail('10001', req, '处理动作必填')
  const allowed = ALLOWED_ACTIONS[diff.diffCode] ?? ['IGNORE']
  if (!allowed.includes(action)) {
    return fail('10001', req, `${diff.diffCode} 不支持动作 ${action}，可选：${allowed.join('/')}`)
  }
  if (action === 'IGNORE' && !note.trim()) return fail('10001', req, '结案必须填写理由')

  diff.status = action === 'IGNORE' ? 'IGNORED' : 'HANDLED'
  diff.handledBy = resolveActor(req)?.username ?? 'system'
  diff.handlingAction = action
  diff.handledNote = note || null
  diff.detail = `${diff.detail}｜处理：${action}（${diff.handledBy}）${note ? `备注：${note}` : ''}`

  const batch = db.batches.find((item) => item.id === batchId)
  if (batch) {
    const remaining = db.diffs.filter((item) => item.batchId === batchId && item.status === 'OPEN').length
    batch.status = remaining === 0 ? 'SUCCESS' : 'DIFF'
  }
  return ok(null, req)
}

export const RECONCILE_ACTIONS: CodeLabel[] = [
  { code: 'REBUILD_ORDER', label: '补录订单（长款）' },
  { code: 'MARK_DUPLICATE', label: '标记重复' },
  { code: 'SYNC_STATUS', label: '以渠道为准修正状态' },
  { code: 'FREEZE', label: '冻结待人工核查' },
  { code: 'IGNORE', label: '结案（需填写理由）' },
]

const listReconcileActions: Handler = (req) => ok(RECONCILE_ACTIONS, req)

const downloadReport: Handler = (req) => {
  const db = getDb()
  const batch = db.batches.find((item) => item.id === Number(req.params.id))
  if (!batch) return fail('50004', req)
  const rows = db.diffs.filter((diff) => diff.batchId === batch.id)
  const header = '差异码,差异类型,商户订单号,渠道单号,本地金额(分),渠道金额(分),差额(分),状态,资损风险,处理动作,处理人'
  const body = rows
    .map((diff) =>
      [
        diff.diffCode,
        diff.diffCodeLabel,
        diff.outTradeNo ?? '',
        diff.channelTxnId ?? '',
        diff.localAmountCents,
        diff.channelAmountCents,
        diff.amountGapCents,
        diff.status,
        diff.assetLossRisk ? '是' : '否',
        diff.handlingAction ?? '',
        diff.handledBy ?? '',
      ]
        .map((cell) => `"${String(cell).replace(/"/g, '""')}"`)
        .join(','),
    )
    .join('\r\n')
  return {
    status: 200,
    body: `\uFEFF${header}\r\n${body}\r\n`,
    headers: {
      'content-type': 'text/csv;charset=utf-8',
      'content-disposition': `attachment; filename="${batch.fileName.replace(/\.csv$/, '')}-diffs.csv"`,
    },
  }
}

/* ------------------------------------------------------------------ */
/* 报表 handler                                                        */
/* ------------------------------------------------------------------ */

function scopedPaidOrders(db: MockDb, actor: UserView | null): OrderRecord[] {
  return db.orders
    .filter((order) => withinScope(actor, order.merchantId))
    .filter((order) => paidLike(order.status))
}

function dayKey(iso: string | null): string {
  return (iso ?? '').slice(0, 10)
}

const dashboard: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const paid = scopedPaidOrders(db, actor)
  const today = dayKey(new Date().toISOString())
  const todayPaid = paid.filter((order) => dayKey(order.paidAt ?? order.createdAt) === today)
  const visibleMerchant = (merchantId: number): boolean => withinScope(actor, merchantId)
  const todayRefunds = db.refunds.filter(
    (refund) =>
      refund.status === 'SUCCESS' &&
      dayKey(refund.finishedAt ?? refund.createdAt) === today &&
      visibleMerchant(db.orders.find((order) => order.outTradeNo === refund.outTradeNo)?.merchantId ?? -1),
  )

  const transactionAmountCents = todayPaid.reduce((sum, order) => sum + order.paidAmountCents, 0)
  const refundAmountCents = todayRefunds.reduce((sum, refund) => sum + refund.amountCents, 0)
  const feeAmountCents = todayPaid.reduce((sum, order) => sum + order.feeAmountCents, 0)

  const trend: DashboardView['trend'] = []
  for (let i = 29; i >= 0; i -= 1) {
    const date = new Date(Date.now() - i * 86400000).toISOString().slice(0, 10)
    const dayPaid = paid.filter((order) => dayKey(order.paidAt ?? order.createdAt) === date)
    const dayRefundTotal = db.refunds
      .filter((refund) => refund.status === 'SUCCESS' && dayKey(refund.finishedAt ?? refund.createdAt) === date)
      .filter((refund) =>
        visibleMerchant(db.orders.find((order) => order.outTradeNo === refund.outTradeNo)?.merchantId ?? -1),
      )
      .reduce((sum, refund) => sum + refund.amountCents, 0)
    trend.push({
      date,
      transactionAmountCents: dayPaid.reduce((sum, order) => sum + order.paidAmountCents, 0),
      refundAmountCents: dayRefundTotal,
      orderCount: dayPaid.length,
    })
  }

  const byMerchant = new Map<number, { name: string; amount: number; count: number }>()
  paid.forEach((order) => {
    const merchant = db.merchants.find((item) => item.id === order.merchantId)
    const current = byMerchant.get(order.merchantId) ?? { name: merchant?.merchantName ?? `商户${order.merchantId}`, amount: 0, count: 0 }
    current.amount += order.paidAmountCents
    current.count += 1
    byMerchant.set(order.merchantId, current)
  })
  const topMerchants = Array.from(byMerchant.entries())
    .map(([merchantId, value]) => ({
      merchantId,
      merchantName: value.name,
      transactionAmountCents: value.amount,
      orderCount: value.count,
    }))
    .sort((a, b) => b.transactionAmountCents - a.transactionAmountCents)
    .slice(0, 5)

  const stuckOrders = db.orders.filter(
    (order) =>
      withinScope(actor, order.merchantId) &&
      order.status === 'PAYING' &&
      Date.now() - new Date(order.createdAt).valueOf() > 30 * 60 * 1000,
  ).length

  const result: DashboardView = {
    today: {
      transactionAmountCents,
      refundAmountCents,
      netReceivedAmountCents: transactionAmountCents - refundAmountCents,
      feeAmountCents,
      refundRate: percentString(refundAmountCents, transactionAmountCents),
      orderCount: todayPaid.length,
      refundCount: todayRefunds.length,
    },
    trend,
    topMerchants,
    alerts: {
      openDiffs: db.diffs.filter(
        (diff) => diff.status === 'OPEN' && withinScope(actor, batchMerchantId(db, diff.batchId)),
      ).length,
      stuckOrders,
      certsExpiring: db.certs.filter(
        (cert) =>
          withinScope(actor, cert.merchantId) &&
          (cert.status === 'EXPIRED' || cert.status === 'ROTATING'),
      ).length,
      pendingRefunds: db.refunds.filter(
        (refund) =>
          refund.status === 'CREATED' &&
          withinScope(actor, db.orders.find((order) => order.outTradeNo === refund.outTradeNo)?.merchantId ?? -1),
      ).length,
    },
  }
  return ok(result, req)
}

function batchMerchantId(db: MockDb, batchId: number): number {
  return db.batches.find((batch) => batch.id === batchId)?.merchantId ?? -1
}

const dailyReport: Handler = (req) => {
  const db = getDb()
  const actor = resolveActor(req)
  const from = req.query.from
  const to = req.query.to
  if (!from || !to) return fail('10001', req, 'from 与 to 必填（YYYY-MM-DD）')
  if (from > to) return fail('60001', req)
  const merchantFilter = req.query.merchantId ? Number(req.query.merchantId) : null
  const storeFilter = req.query.storeId ? Number(req.query.storeId) : null

  const paid = scopedPaidOrders(db, actor)
    .filter((order) => {
      const date = dayKey(order.paidAt ?? order.createdAt)
      return date >= from && date <= to
    })
    .filter((order) => (merchantFilter !== null ? order.merchantId === merchantFilter : true))
    .filter((order) => (storeFilter !== null ? order.storeId === storeFilter : true))

  const groups = new Map<string, DailyRow>()
  paid.forEach((order) => {
    const statDate = dayKey(order.paidAt ?? order.createdAt)
    const key = `${statDate}|${order.merchantId}|${order.storeId ?? ''}`
    const current =
      groups.get(key) ??
      ({
        statDate,
        merchantId: String(order.merchantId),
        storeId: order.storeId,
        transactionAmountCents: 0,
        refundAmountCents: 0,
        feeAmountCents: 0,
        netReceivedAmountCents: 0,
        netSettlementAmountCents: 0,
        orderCount: 0,
        refundCount: 0,
        refundRate: '0.00%',
      } satisfies DailyRow)
    current.transactionAmountCents += order.paidAmountCents
    current.feeAmountCents += order.feeAmountCents
    current.orderCount += 1
    groups.set(key, current)
  })

  db.refunds
    .filter((refund) => refund.status === 'SUCCESS')
    .forEach((refund) => {
      const order = db.orders.find((item) => item.outTradeNo === refund.outTradeNo)
      if (!order) return
      if (!withinScope(actor, order.merchantId)) return
      const statDate = dayKey(refund.finishedAt ?? refund.createdAt)
      if (statDate < from || statDate > to) return
      if (merchantFilter !== null && order.merchantId !== merchantFilter) return
      if (storeFilter !== null && order.storeId !== storeFilter) return
      const key = `${statDate}|${order.merchantId}|${order.storeId ?? ''}`
      const current = groups.get(key)
      if (!current) return
      current.refundAmountCents += refund.amountCents
      current.refundCount += 1
    })

  const rows = Array.from(groups.values())
    .map((row) => ({
      ...row,
      netReceivedAmountCents: row.transactionAmountCents - row.refundAmountCents,
      netSettlementAmountCents: row.transactionAmountCents - row.refundAmountCents - row.feeAmountCents,
      refundRate: percentString(row.refundAmountCents, row.transactionAmountCents),
    }))
    .sort((a, b) => (a.statDate < b.statDate ? 1 : a.statDate > b.statDate ? -1 : 0))

  return ok(rows, req)
}

const exportDailyReport: Handler = (req) => {
  const generated = dailyReport(req)
  const payload = generated.body as { data: DailyRow[] }
  const rows = payload.data
  const header = '统计日期,商户ID,门店ID,交易金额(分),退款金额(分),手续费(分),净入账(分),净结算(分),交易笔数,退款笔数,退款率'
  const body = rows
    .map((row) =>
      [
        row.statDate,
        row.merchantId,
        row.storeId ?? '',
        row.transactionAmountCents,
        row.refundAmountCents,
        row.feeAmountCents,
        row.netReceivedAmountCents,
        row.netSettlementAmountCents,
        row.orderCount,
        row.refundCount,
        row.refundRate,
      ]
        .map((cell) => `"${String(cell).replace(/"/g, '""')}"`)
        .join(','),
    )
    .join('\r\n')
  return {
    status: 200,
    body: `\uFEFF${header}\r\n${body}\r\n`,
    headers: {
      'content-type': 'text/csv;charset=utf-8',
      'content-disposition': `attachment; filename="daily-${req.query.from}_${req.query.to}.csv"`,
    },
  }
}

/* ------------------------------------------------------------------ */
/* 用户 / 角色 handler                                                 */
/* ------------------------------------------------------------------ */

const listUsers: Handler = (req) => {
  const db = getDb()
  const limitRaw = Number(req.query.limit ?? 100)
  const offsetRaw = Number(req.query.offset ?? 0)
  const limit = Number.isFinite(limitRaw) ? Math.min(Math.max(1, Math.trunc(limitRaw)), 200) : 100
  const offset = Number.isFinite(offsetRaw) && offsetRaw > 0 ? Math.trunc(offsetRaw) : 0
  const items = db.users.slice(offset, offset + limit).map(toUserView)
  return ok(items, req)
}

function toUserView(user: UserRecord): UserView {
  return {
    id: user.id,
    username: user.username,
    displayName: user.displayName,
    status: user.status,
    mfaEnabled: user.mfaEnabled,
    roles: [...user.roles],
    permissions: [...user.permissions],
    dataScopeType: user.dataScopeType,
    mustChangePassword: user.mustChangePassword,
    lastLoginAt: user.lastLoginAt,
  }
}

const createUser: Handler = (req) => {
  const db = getDb()
  const username = str(req.body, 'username').trim()
  const password = str(req.body, 'password')
  const displayName = optionalStr(req.body, 'displayName') ?? username
  if (!username || !password) return fail('10001', req)
  if (password.length < 8) return fail('10001', req, '初始密码至少 8 位')
  if (db.users.some((user) => user.username === username)) return fail('10001', req, '用户名已存在')
  const roleCodes = strArray(req.body, 'roleCodes')
  const unknown = roleCodes.filter((code) => !db.roles.some((role) => role.code === code))
  if (unknown.length > 0) return fail('10001', req, `角色不存在：${unknown.join(', ')}`)

  const roleScope = db.roles.find((role) => role.code === roleCodes[0])?.dataScopeType ?? 'ALL'
  const record = {
    id: db.users.length + 1,
    username,
    displayName,
    status: 'ACTIVE',
    mfaEnabled: false,
    roles: roleCodes,
    permissions: permissionsOf(roleCodes, db.roles),
    dataScopeType: roleScope,
    mustChangePassword: true,
    lastLoginAt: null,
    password,
    dataScopeMerchantIds: [] as number[],
    dataScopeStoreIds: [] as number[],
  }
  db.users.push(record)
  return ok(toUserView(record), req)
}

const setUserStatus = (enable: boolean): Handler => (req) => {
  const db = getDb()
  const user = db.users.find((item) => item.id === Number(req.params.id))
  if (!user) return fail('10001', req, '用户不存在')
  if (enable) {
    user.status = 'ACTIVE'
  } else {
    if (!str(req.body, 'reason')) return fail('10001', req, '停用原因必填')
    user.status = 'DISABLED'
  }
  return ok(null, req)
}

const resetUserPassword: Handler = (req) => {
  const db = getDb()
  const user = db.users.find((item) => item.id === Number(req.params.id))
  if (!user) return fail('10001', req, '用户不存在')
  const newPassword = str(req.body, 'newPassword')
  if (!newPassword || newPassword.length < 8) return fail('10001', req, '新密码至少 8 位')
  user.password = newPassword
  user.mustChangePassword = true
  return ok(null, req)
}

const replaceUserRoles: Handler = (req) => {
  const db = getDb()
  const user = db.users.find((item) => item.id === Number(req.params.id))
  if (!user) return fail('10001', req, '用户不存在')
  const roleCodes = strArray(req.body, 'roleCodes')
  const unknown = roleCodes.filter((code) => !db.roles.some((role) => role.code === code))
  if (unknown.length > 0) return fail('10001', req, `角色不存在：${unknown.join(', ')}`)
  user.roles = roleCodes
  user.permissions = permissionsOf(roleCodes, db.roles)
  user.dataScopeType = db.roles.find((role) => role.code === roleCodes[0])?.dataScopeType ?? 'ALL'
  return ok(null, req)
}

const listRoles: Handler = (req) => ok(getDb().roles, req)

const createRole: Handler = (req) => {
  const db = getDb()
  const code = str(req.body, 'code').trim().toUpperCase()
  const name = str(req.body, 'name').trim()
  if (!/^[A-Z][A-Z0-9_]{2,31}$/.test(code)) {
    return fail('10001', req, '角色编码需为大写字母开头，3~32 位')
  }
  if (!name) return fail('10001', req, '角色名称必填')
  if (db.roles.some((role) => role.code === code)) return fail('10001', req, '角色编码已存在')
  const permissions = strArray(req.body, 'permissions')
  const unknown = permissions.filter((code) => !db.permissions.some((item) => item.code === code))
  if (unknown.length > 0) return fail('10001', req, `权限点不存在：${unknown.join(', ')}`)

  const role: RoleView = {
    code,
    name,
    description: optionalStr(req.body, 'description'),
    permissions,
    dataScopeType: (str(req.body, 'dataScopeType') || 'ALL') as RoleView['dataScopeType'],
  }
  db.roles.push(role)
  return ok(role, req)
}

const listPermissions: Handler = (req) => ok(getDb().permissions, req)

/* ------------------------------------------------------------------ */
/* 审计 handler                                                        */
/* ------------------------------------------------------------------ */

const listAudit: Handler = (req) => {
  const db = getDb()
  const { actorId, action, resourceType, from, to } = req.query
  const filtered = db.auditLogs
    .filter((log) => (actorId ? log.actorId === actorId : true))
    .filter((log) => (action ? log.action === action : true))
    .filter((log) => (resourceType ? log.resourceType === resourceType : true))
    .filter((log) => inInstantRange(log.createdAt, from, to))
  return ok(paginate(filtered, req.query), req)
}

const verifyAudit: Handler = (req) => {
  const db = getDb()
  const { from, to } = req.query
  if (!from || !to) return fail('10001', req, 'from 与 to 必填（ISO-8601）')
  const logs: AuditView[] = [...db.auditLogs]
    .filter((log) => inInstantRange(log.createdAt, from, to))
    .sort((a, b) => (a.createdAt < b.createdAt ? -1 : 1))
  let brokenIndex: number | null = null
  for (let i = 1; i < logs.length; i += 1) {
    if (logs[i].prevHash !== logs[i - 1].hash) {
      brokenIndex = i
      break
    }
  }
  const result: ChainView = {
    valid: brokenIndex === null,
    checkedCount: logs.length,
    brokenIndex,
    reason: brokenIndex === null ? null : `第 ${brokenIndex + 1} 条记录的 prevHash 与上一条 hash 不一致`,
  }
  return ok(result, req)
}

export const AUDIT_ACTIONS: CodeLabel[] = [
  { code: 'AUTH_LOGIN', label: '用户登录' },
  { code: 'ORDER_CLOSE', label: '关闭订单' },
  { code: 'REFUND_CREATE', label: '发起退款' },
  { code: 'REFUND_APPROVE', label: '复核退款' },
  { code: 'MERCHANT_DISABLE', label: '停用商户' },
  { code: 'MERCHANT_UPDATE', label: '修改商户' },
  { code: 'CERT_IMPORT', label: '导入证书' },
  { code: 'RECONCILE_DIFF_HANDLE', label: '处理对账差异' },
  { code: 'ROLE_PERMISSION_REPLACE', label: '修改角色权限' },
  { code: 'USER_PASSWORD_RESET', label: '重置用户密码' },
  { code: 'SECRET_UPDATE', label: '更新商户密钥' },
]

const listAuditActions: Handler = (req) => ok(AUDIT_ACTIONS, req)

/* ------------------------------------------------------------------ */
/* 系统 handler                                                        */
/* ------------------------------------------------------------------ */

const health: Handler = (req) => {
  const db = getDb()
  const certAlerts = db.certs
    .filter((cert) => cert.status === 'EXPIRED' || cert.status === 'ROTATING')
    .map((cert) => ({
      merchantId: cert.merchantId,
      serialNo: cert.serialNo,
      notAfter: cert.notAfter,
      level: cert.status === 'EXPIRED' ? 2 : 1,
    }))
  return ok(
    {
      version: '0.1.0',
      uptimeSeconds: 3 * 86400 + 7814,
      database: { status: 'UP', latencyMs: 3 },
      redis: { status: 'UP', latencyMs: 1 },
      openDiffs: db.diffs.filter((diff) => diff.status === 'OPEN').length,
      stuckOrders: db.orders.filter((order) => order.status === 'PAYING').length,
      certAlerts,
      auditChain: { valid: true, checkedCount: db.auditLogs.length, reason: null },
    },
    req,
  )
}

const systemConfig: Handler = (req) =>
  ok(
    {
      version: '0.1.0',
      timezone: 'Asia/Shanghai',
      currency: 'CNY',
      pageSizeLimit: 100,
      conventions:
        '金额一律整数分（字段名以 Cents 结尾）；时间统一 ISO-8601 UTC，展示转 Asia/Shanghai；分页统一游标 {items,nextCursor}；错误码字符串，成功为 "0"',
    },
    req,
  )

/* ------------------------------------------------------------------ */
/* 路由表                                                              */
/* ------------------------------------------------------------------ */

type Handler = (req: MockRequest) => MockResponsePayload

interface RouteDef {
  method: string
  pattern: string
  handler: Handler
  /** 需要的权限点（null 表示只需登录） */
  permission?: string | null
}

export const ROUTES: RouteDef[] = [
  // ---- 认证（公开）----
  { method: 'POST', pattern: '/auth/login', handler: handleLogin },
  { method: 'POST', pattern: '/auth/mfa/verify', handler: handleMfaVerify },
  { method: 'POST', pattern: '/auth/refresh', handler: handleRefresh },
  { method: 'POST', pattern: '/auth/logout', handler: handleLogout, permission: null },
  { method: 'GET', pattern: '/auth/me', handler: handleMe, permission: null },
  { method: 'POST', pattern: '/auth/password', handler: handleChangePassword, permission: null },
  { method: 'POST', pattern: '/auth/mfa/bind', handler: handleMfaBind, permission: null },
  { method: 'POST', pattern: '/auth/mfa/bind/confirm', handler: handleMfaBindConfirm, permission: null },

  // ---- 订单 ----
  { method: 'GET', pattern: '/orders', handler: listOrders, permission: 'order:read' },
  { method: 'POST', pattern: '/orders', handler: createOrder, permission: 'order:fix' },
  { method: 'GET', pattern: '/orders/:outTradeNo', handler: getOrder, permission: 'order:read' },
  { method: 'POST', pattern: '/orders/:outTradeNo/close', handler: closeOrder, permission: 'order:fix' },
  { method: 'POST', pattern: '/orders/:outTradeNo/query', handler: queryOrder, permission: 'order:read' },
  { method: 'POST', pattern: '/orders/:outTradeNo/reprepay', handler: reprepayOrder, permission: 'order:fix' },

  // ---- 退款 ----
  { method: 'GET', pattern: '/refunds', handler: listRefunds, permission: 'order:read' },
  { method: 'POST', pattern: '/refunds', handler: createRefund, permission: 'refund:create' },
  { method: 'POST', pattern: '/refunds/:outRefundNo/approve', handler: approveRefund, permission: 'refund:approve' },
  { method: 'POST', pattern: '/refunds/:outRefundNo/query', handler: queryRefund, permission: 'refund:create' },

  // ---- 商户与证书 ----
  { method: 'GET', pattern: '/merchants', handler: listMerchants, permission: 'merchant:read' },
  { method: 'POST', pattern: '/merchants', handler: createMerchant, permission: 'merchant:manage' },
  { method: 'GET', pattern: '/merchants/:id', handler: getMerchant, permission: 'merchant:read' },
  { method: 'PATCH', pattern: '/merchants/:id', handler: updateMerchant, permission: 'merchant:manage' },
  { method: 'POST', pattern: '/merchants/:id/enable', handler: toggleMerchant(true), permission: 'merchant:manage' },
  { method: 'POST', pattern: '/merchants/:id/disable', handler: toggleMerchant(false), permission: 'merchant:manage' },
  { method: 'POST', pattern: '/merchants/:id/sub-app-id', handler: bindSubAppId, permission: 'merchant:manage' },
  { method: 'GET', pattern: '/merchants/:id/certs', handler: listMerchantCerts, permission: 'merchant:read' },
  { method: 'POST', pattern: '/merchants/:id/certs', handler: importMerchantCert, permission: 'cert:manage' },
  { method: 'POST', pattern: '/certs/:certId/revoke', handler: revokeCert, permission: 'cert:manage' },
  { method: 'GET', pattern: '/platform-certs', handler: listPlatformCerts, permission: 'cert:manage' },
  { method: 'POST', pattern: '/platform-certs/refresh', handler: refreshPlatformCerts, permission: 'cert:manage' },
  { method: 'POST', pattern: '/merchants/:id/api-v3-key', handler: setMerchantSecret('apiV3Key'), permission: 'cert:manage' },
  { method: 'POST', pattern: '/merchants/:id/app-secret', handler: setMerchantSecret('appSecret'), permission: 'cert:manage' },
  { method: 'GET', pattern: '/merchants/:id/secrets/status', handler: merchantSecretsStatus, permission: 'cert:manage' },

  // ---- 门店（挂在商户维度下，无独立一级菜单）----
  { method: 'GET', pattern: '/stores', handler: listStores, permission: 'merchant:read' },
  { method: 'POST', pattern: '/stores', handler: createStore, permission: 'merchant:manage' },
  { method: 'PATCH', pattern: '/stores/:id', handler: updateStore, permission: 'merchant:manage' },

  // ---- 对账 ----
  { method: 'GET', pattern: '/reconcile/batches', handler: listBatches, permission: 'reconcile:read' },
  { method: 'POST', pattern: '/reconcile/run', handler: runReconcile, permission: 'reconcile:handle' },
  { method: 'GET', pattern: '/reconcile/batches/:id', handler: getBatch, permission: 'reconcile:read' },
  { method: 'GET', pattern: '/reconcile/batches/:id/diffs', handler: listDiffs, permission: 'reconcile:read' },
  {
    method: 'POST',
    pattern: '/reconcile/batches/:batchId/diffs/:diffId/handle',
    handler: handleDiff,
    permission: 'reconcile:handle',
  },
  { method: 'GET', pattern: '/reconcile/actions', handler: listReconcileActions, permission: 'reconcile:read' },
  { method: 'GET', pattern: '/reconcile/batches/:id/report', handler: downloadReport, permission: 'reconcile:read' },

  // ---- 报表 ----
  { method: 'GET', pattern: '/reports/dashboard', handler: dashboard, permission: 'report:read' },
  { method: 'GET', pattern: '/reports/daily', handler: dailyReport, permission: 'report:read' },
  { method: 'GET', pattern: '/reports/daily/export', handler: exportDailyReport, permission: 'data:export' },

  // ---- 用户与角色 ----
  { method: 'GET', pattern: '/users', handler: listUsers, permission: 'user:manage' },
  { method: 'POST', pattern: '/users', handler: createUser, permission: 'user:manage' },
  { method: 'POST', pattern: '/users/:id/disable', handler: setUserStatus(false), permission: 'user:manage' },
  { method: 'POST', pattern: '/users/:id/enable', handler: setUserStatus(true), permission: 'user:manage' },
  { method: 'POST', pattern: '/users/:id/reset-password', handler: resetUserPassword, permission: 'user:manage' },
  { method: 'POST', pattern: '/users/:id/roles', handler: replaceUserRoles, permission: 'role:manage' },
  { method: 'GET', pattern: '/roles', handler: listRoles, permission: 'role:manage' },
  { method: 'POST', pattern: '/roles', handler: createRole, permission: 'role:manage' },
  { method: 'GET', pattern: '/permissions', handler: listPermissions, permission: 'role:manage' },

  // ---- 审计 ----
  { method: 'GET', pattern: '/audit', handler: listAudit, permission: 'audit:read' },
  { method: 'GET', pattern: '/audit/verify', handler: verifyAudit, permission: 'audit:read' },
  { method: 'GET', pattern: '/audit/actions', handler: listAuditActions, permission: 'audit:read' },

  // ---- 系统 ----
  { method: 'GET', pattern: '/system/health', handler: health, permission: 'config:manage' },
  { method: 'GET', pattern: '/system/config', handler: systemConfig, permission: 'config:manage' },
]

/** 无需登录即可访问的路由 */
const PUBLIC_ROUTES = new Set(['POST /auth/login', 'POST /auth/mfa/verify', 'POST /auth/refresh'])

/**
 * 匹配路由。`:param` 形式的段按顺序捕获；静态段多的 pattern 优先，
 * 保证 `/orders/:x/close` 不被 `/orders/:x` 抢走。
 */
export function matchRoute(
  method: string,
  path: string,
): { route: RouteDef; params: Record<string, string> } | null {
  const segments = path.replace(/\/+$/, '').split('/').filter(Boolean)
  let best: { route: RouteDef; params: Record<string, string>; score: number } | null = null

  for (const route of ROUTES) {
    if (route.method !== method) continue
    const patternSegments = route.pattern.split('/').filter(Boolean)
    if (patternSegments.length !== segments.length) continue
    const params: Record<string, string> = {}
    let matched = true
    for (let i = 0; i < patternSegments.length; i += 1) {
      const pattern = patternSegments[i]
      if (pattern.startsWith(':')) {
        params[pattern.slice(1)] = decodeURIComponent(segments[i])
      } else if (pattern !== segments[i]) {
        matched = false
        break
      }
    }
    if (!matched) continue
    const score = patternSegments.filter((segment) => !segment.startsWith(':')).length
    if (!best || score > best.score) best = { route, params, score }
  }

  return best ? { route: best.route, params: best.params } : null
}

export function isPublicRoute(method: string, path: string): boolean {
  return PUBLIC_ROUTES.has(`${method} ${path.replace(/\/+$/, '')}`)
}

/** 鉴权 + 权限校验，再执行 handler */
export function buildResponse(
  req: MockRequest,
  matched: { route: RouteDef; params: Record<string, string> },
): MockResponsePayload {
  req.params = matched.params
  const actor = resolveActor(req)
  if (!isPublicRoute(req.method, req.path)) {
    if (!actor) return fail('10002', req)
    const required = matched.route.permission
    if (required && !permissionsOf(actor.roles, getDb().roles).includes(required)) {
      return fail('10003', req)
    }
  }
  return matched.route.handler(req)
}

export { resolveActor, orderView, toDiffView }
