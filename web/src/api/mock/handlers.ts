/**
 * Mock 接口实现：覆盖契约里的全部路由，返回中文假数据。
 *
 * 只在 VITE_USE_MOCK=true 时由 src/api/mock/index.ts 安装为 axios adapter，
 * 生产构建不会下载这段代码（动态 import 的独立 chunk）。
 */
import { ERROR_MESSAGES } from '@/utils/errorCode'
import { fakeHash, getDb, type DiffRecord, type MockDb, type OrderRecord } from './data'
import type {
  AuditLogItem,
  AuditVerifyResult,
  CertStatus,
  CurrentUser,
  DailyReportRow,
  DashboardReport,
  DiffCode,
  DiffHandleAction,
  Merchant,
  MerchantCert,
  MerchantDetail,
  OrderDetail,
  OrderStatus,
  ReconcileBatch,
  ReconcileBatchDetail,
  ReconcileDiff,
  RefundStatus,
  RoleItem,
  SystemConfig,
  SystemHealth,
  UserItem,
} from '../types'

/* ------------------------------------------------------------------ */
/* 会话状态                                                            */
/* ------------------------------------------------------------------ */

interface AccessSession {
  username: string
  expiresAt: number
}

const accessSessions = new Map<string, AccessSession>()
const refreshSessions = new Map<string, { username: string }>()
const mfaChallenges = new Map<string, { username: string; expiresAt: number }>()

const ACCESS_TTL_MS = 30 * 60 * 1000
const CHALLENGE_TTL_MS = 5 * 60 * 1000

/** 演示用固定动态码 */
const DEMO_MFA_CODE = '123456'
/** 所有演示账号统一密码 */
const DEMO_PASSWORD = 'demo123456'

let tokenSeq = 0
function newToken(prefix: string): string {
  tokenSeq += 1
  return `${prefix}_${Date.now().toString(36)}${tokenSeq.toString(36)}${Math.random().toString(36).slice(2, 8)}`
}

/* ------------------------------------------------------------------ */
/* 请求 / 响应结构                                                     */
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

const TRACE_HEADER = 'x-trace-id'

function traceOf(req: MockRequest): string {
  return req.headers[TRACE_HEADER] ?? fakeHash(`${req.method}${req.path}${Date.now()}`)
}

function ok(data: unknown, req: MockRequest): MockResponsePayload {
  return {
    status: 200,
    body: { code: 0, message: 'success', data: data ?? null, trace_id: traceOf(req) },
  }
}

function fail(code: number, req: MockRequest, message?: string, status = 200): MockResponsePayload {
  return {
    status,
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

function num(body: Json, key: string): number | null {
  const value = body[key]
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value))) {
    return Number(value)
  }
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

function inDateRange(iso: string | null, from?: string, to?: string): boolean {
  if (!iso) return !from && !to
  if (from && iso < from) return false
  if (to && iso > to) return false
  return true
}

function bearer(req: MockRequest): string | null {
  const header = req.headers.authorization ?? req.headers.Authorization
  if (!header) return null
  const matched = /^Bearer\s+(.+)$/i.exec(header)
  return matched ? matched[1] : null
}

function resolveActor(req: MockRequest): { username: string; user: UserItem } | null {
  const token = bearer(req)
  if (!token) return null
  const session = accessSessions.get(token)
  if (!session || session.expiresAt < Date.now()) return null
  const db = getDb()
  const user = db.users.find((item) => item.username === session.username)
  return user ? { username: user.username, user } : null
}

function permissionsOf(db: MockDb, user: UserItem): string[] {
  const set = new Set<string>()
  user.roles.forEach((code) => {
    const role = db.roles.find((item) => item.code === code)
    role?.permissions.forEach((permission) => set.add(permission))
  })
  return Array.from(set)
}

function buildCurrentUser(db: MockDb, user: UserItem): CurrentUser {
  const primaryRole = db.roles.find((role) => user.roles.includes(role.code))
  return {
    userId: user.id,
    username: user.username,
    displayName: user.displayName,
    roles: [...user.roles],
    permissions: permissionsOf(db, user),
    dataScope: primaryRole?.dataScope ?? { type: 'ALL', merchantIds: [], storeIds: [] },
  }
}

function certStatusOf(notAfter: string): CertStatus {
  const days = (new Date(notAfter).valueOf() - Date.now()) / 86400000
  if (days < 0) return 'EXPIRED'
  if (days < 45) return 'EXPIRING'
  return 'ACTIVE'
}

/* ------------------------------------------------------------------ */
/* 聚合计算（与报表口径一致，只有一处实现）                            */
/* ------------------------------------------------------------------ */

function dayKey(iso: string | null): string {
  return (iso ?? '').slice(0, 10)
}

function paidOrders(db: MockDb): OrderRecord[] {
  return db.orders.filter((order) => order.status === 'PAID' || order.status === 'REFUNDED' || order.status === 'REFUNDING')
}

function sumCents(values: number[]): number {
  return values.reduce((sum, value) => sum + value, 0)
}

function buildDashboard(db: MockDb): DashboardReport {
  const today = dayKey(new Date().toISOString())
  const paid = paidOrders(db)
  const todayPaid = paid.filter((order) => dayKey(order.paidAt ?? order.createdAt) === today)
  const todayRefunds = db.refunds.filter(
    (refund) => refund.status === 'SUCCESS' && dayKey(refund.finishedAt ?? refund.createdAt) === today,
  )

  const transactionAmountCents = sumCents(todayPaid.map((order) => order.paidCents))
  const refundAmountCents = sumCents(todayRefunds.map((refund) => refund.amountCents))
  const feeAmountCents = sumCents(todayPaid.map((order) => order.feeCents))

  const trend: DashboardReport['trend'] = []
  for (let i = 29; i >= 0; i -= 1) {
    const date = new Date(Date.now() - i * 86400000).toISOString().slice(0, 10)
    const dayPaid = paid.filter((order) => dayKey(order.paidAt ?? order.createdAt) === date)
    const dayRefunds = db.refunds.filter(
      (refund) => refund.status === 'SUCCESS' && dayKey(refund.finishedAt ?? refund.createdAt) === date,
    )
    trend.push({
      date,
      transactionAmountCents: sumCents(dayPaid.map((order) => order.paidCents)),
      refundAmountCents: sumCents(dayRefunds.map((refund) => refund.amountCents)),
      orderCount: dayPaid.length,
    })
  }

  const byMerchant = new Map<string, { name: string; amount: number; count: number }>()
  paid.forEach((order) => {
    const current = byMerchant.get(order.merchantId) ?? { name: order.merchantName, amount: 0, count: 0 }
    current.amount += order.paidCents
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
    (order) => order.status === 'PAYING' && Date.now() - new Date(order.createdAt).valueOf() > 30 * 60 * 1000,
  ).length

  return {
    today: {
      transactionAmountCents,
      refundAmountCents,
      netReceivedAmountCents: transactionAmountCents - refundAmountCents,
      feeAmountCents,
      refundRate: transactionAmountCents === 0 ? 0 : refundAmountCents / transactionAmountCents,
      orderCount: todayPaid.length,
      refundCount: todayRefunds.length,
    },
    trend,
    topMerchants,
    alerts: {
      openDiffs: db.diffs.filter((diff) => diff.status === 'OPEN' || diff.status === 'HANDLING').length,
      stuckOrders,
      certsExpiring: db.certs.filter((cert) => cert.status === 'EXPIRING' || cert.status === 'EXPIRED').length,
      pendingRefunds: db.refunds.filter((refund) => refund.status === 'PENDING_APPROVAL').length,
    },
  }
}

/* ------------------------------------------------------------------ */
/* 各模块 handler                                                      */
/* ------------------------------------------------------------------ */

type Handler = (req: MockRequest) => MockResponsePayload

/* ---- 认证 ---- */

function handleLogin(req: MockRequest): MockResponsePayload {
  const db = getDb()
  const username = str(req.body, 'username').trim()
  const password = str(req.body, 'password')
  if (!username || !password) return fail(10001, req)
  const user = db.users.find((item) => item.username === username)
  if (!user) return fail(10009, req)
  if (user.status === 'DISABLED') return fail(10010, req)
  if (password !== DEMO_PASSWORD && password !== '123456') return fail(10009, req)

  const mfaRequired = user.mfaBound || username === 'admin'
  if (mfaRequired) {
    const challengeToken = newToken('mfa')
    mfaChallenges.set(challengeToken, { username, expiresAt: Date.now() + CHALLENGE_TTL_MS })
    return ok(
      { requiresMfa: true, challengeToken, accessToken: null, refreshToken: null, expiresIn: null },
      req,
    )
  }
  return ok(issueTokens(username), req)
}

function issueTokens(username: string): {
  requiresMfa: boolean
  challengeToken: null
  accessToken: string
  refreshToken: string
  expiresIn: number
} {
  const accessToken = newToken('at')
  const refreshToken = newToken('rt')
  accessSessions.set(accessToken, { username, expiresAt: Date.now() + ACCESS_TTL_MS })
  refreshSessions.set(refreshToken, { username })
  return {
    requiresMfa: false,
    challengeToken: null,
    accessToken,
    refreshToken,
    expiresIn: Math.floor(ACCESS_TTL_MS / 1000),
  }
}

const handleMfaVerify: Handler = (req) => {
  const challengeToken = str(req.body, 'challengeToken')
  const code = str(req.body, 'code')
  const challenge = mfaChallenges.get(challengeToken)
  if (!challenge || challenge.expiresAt < Date.now()) return fail(10008, req, '动态验证码已过期，请重新登录')
  if (code !== DEMO_MFA_CODE) return fail(10008, req)
  mfaChallenges.delete(challengeToken)
  return ok(issueTokens(challenge.username), req)
}

const handleRefresh: Handler = (req) => {
  const refreshToken = str(req.body, 'refreshToken')
  const session = refreshSessions.get(refreshToken)
  if (!session) return fail(10005, req)
  refreshSessions.delete(refreshToken)
  return ok(issueTokens(session.username), req)
}

const handleLogout: Handler = (req) => {
  const token = bearer(req)
  if (token) accessSessions.delete(token)
  return ok(null, req)
}

const handleMe: Handler = (req) => {
  const actor = resolveActor(req)
  if (!actor) return fail(10004, req)
  return ok(buildCurrentUser(getDb(), actor.user), req)
}

const handleChangePassword: Handler = (req) => {
  const actor = resolveActor(req)
  if (!actor) return fail(10004, req)
  const oldPassword = str(req.body, 'oldPassword')
  const newPassword = str(req.body, 'newPassword')
  if (!oldPassword || !newPassword) return fail(10001, req)
  if (newPassword.length < 8) return fail(10001, req, '新密码至少 8 位')
  if (oldPassword !== DEMO_PASSWORD && oldPassword !== '123456') return fail(10011, req)
  return ok(null, req)
}

const handleMfaBind: Handler = (req) => {
  const actor = resolveActor(req)
  if (!actor) return fail(10004, req)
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
  const actor = resolveActor(req)
  if (!actor) return fail(10004, req)
  if (str(req.body, 'code') !== DEMO_MFA_CODE) return fail(10008, req)
  return ok(null, req)
}

/* ---- 订单 ---- */

function orderAmounts(order: OrderRecord) {
  return {
    totalCents: order.totalCents,
    paidCents: order.paidCents,
    refundedCents: order.refundedCents,
    feeCents: order.feeCents,
    netCents: order.paidCents - order.refundedCents - order.feeCents,
  }
}

function toOrderSummary(order: OrderRecord) {
  return {
    outTradeNo: order.outTradeNo,
    transactionId: order.transactionId,
    merchantId: order.merchantId,
    merchantName: order.merchantName,
    storeId: order.storeId,
    storeName: order.storeName,
    status: order.status,
    payMethod: order.payMethod,
    description: order.description,
    amounts: orderAmounts(order),
    payerOpenId: order.payerOpenId,
    createdAt: order.createdAt,
    paidAt: order.paidAt,
    dataSource: order.dataSource,
    reconcileStatus: order.reconcileStatus,
  }
}

const listOrders: Handler = (req) => {
  const db = getDb()
  const { status, merchantId, storeId, outTradeNo, transactionId, from, to } = req.query
  const minAmount = req.query.minAmountCents ? Number(req.query.minAmountCents) : null
  const maxAmount = req.query.maxAmountCents ? Number(req.query.maxAmountCents) : null

  const filtered = db.orders
    .filter((order) => (status ? order.status === status : true))
    .filter((order) => (merchantId ? order.merchantId === merchantId : true))
    .filter((order) => (storeId ? order.storeId === storeId : true))
    .filter((order) => (outTradeNo ? order.outTradeNo.includes(outTradeNo) : true))
    .filter((order) => (transactionId ? (order.transactionId ?? '').includes(transactionId) : true))
    .filter((order) => inDateRange(order.createdAt, from, to))
    .filter((order) => (minAmount === null ? true : order.totalCents >= minAmount))
    .filter((order) => (maxAmount === null ? true : order.totalCents <= maxAmount))
    .sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))

  const page = paginate(filtered, req.query)
  return ok({ items: page.items.map(toOrderSummary), nextCursor: page.nextCursor }, req)
}

const getOrder: Handler = (req) => {
  const db = getDb()
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail(30001, req)
  const refunds = db.refunds.filter((refund) => refund.outTradeNo === order.outTradeNo)
  const detail: OrderDetail = {
    ...toOrderSummary(order),
    expireAt: order.expireAt,
    closedReason: order.closedReason,
    prepayId: order.prepayId,
    stateLogs: [...order.stateLogs].sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1)),
    refunds,
    channelRawPayload: order.channelRawPayload,
    reconcileBatchId: order.reconcileBatchId,
  }
  return ok(detail, req)
}

const createOrder: Handler = (req) => {
  const db = getDb()
  const merchantId = str(req.body, 'merchantId')
  const amountCents = num(req.body, 'amountCents')
  const payMethod = str(req.body, 'payMethod')
  const description = str(req.body, 'description')
  if (!merchantId || amountCents === null || !payMethod || !description) return fail(10001, req)
  if (amountCents <= 0) return fail(30004, req)
  const merchant = db.merchants.find((item) => item.id === merchantId)
  if (!merchant) return fail(20001, req)
  if (merchant.status !== 'ENABLED') return fail(20002, req)
  const storeId = str(req.body, 'storeId')
  const store = merchant.stores.find((item) => item.id === storeId) ?? merchant.stores[0]
  const now = new Date().toISOString()
  const outTradeNo = `T${now.slice(0, 10).replace(/-/g, '')}${String(db.orders.length + 1).padStart(6, '0')}`
  const record: OrderRecord = {
    outTradeNo,
    transactionId: null,
    merchantId,
    merchantName: merchant.merchantName,
    storeId: store?.id ?? null,
    storeName: store?.name ?? null,
    status: 'CREATED',
    payMethod: payMethod as OrderRecord['payMethod'],
    description,
    totalCents: amountCents,
    paidCents: 0,
    refundedCents: 0,
    feeCents: 0,
    payerOpenId: str(req.body, 'payerOpenId') || null,
    createdAt: now,
    paidAt: null,
    expireAt: new Date(Date.now() + 2 * 3600 * 1000).toISOString(),
    closedReason: null,
    prepayId: `wx${fakeHash(outTradeNo).slice(0, 16)}`,
    dataSource: ['MANUAL'],
    reconcileStatus: 'NOT_RECONCILED',
    reconcileBatchId: null,
    stateLogs: [
      {
        id: `${outTradeNo}-1`,
        fromStatus: null,
        toStatus: 'CREATED',
        source: 'MANUAL',
        operator: resolveActor(req)?.username ?? 'system',
        remark: '后台创建订单',
        createdAt: now,
      },
    ],
    channelRawPayload: null,
  }
  db.orders.unshift(record)
  return ok(
    {
      outTradeNo,
      prepayId: record.prepayId,
      codeUrl: `weixin://wxpay/bizpayurl?pr=${fakeHash(outTradeNo).slice(0, 10)}`,
      status: 'CREATED',
      expireAt: record.expireAt,
    },
    req,
  )
}

const closeOrder: Handler = (req) => {
  const db = getDb()
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail(30001, req)
  if (order.status === 'PAID' || order.status === 'REFUNDED' || order.status === 'REFUNDING') {
    return fail(30003, req)
  }
  if (order.status === 'CLOSED') return fail(30002, req)
  const reason = str(req.body, 'reason') || '人工关单'
  order.status = 'CLOSED'
  order.closedReason = reason
  order.stateLogs.push({
    id: `${order.outTradeNo}-close${order.stateLogs.length}`,
    fromStatus: 'PAYING',
    toStatus: 'CLOSED',
    source: 'MANUAL',
    operator: resolveActor(req)?.username ?? 'system',
    remark: reason,
    createdAt: new Date().toISOString(),
  })
  return ok(null, req)
}

const queryOrder: Handler = (req) => {
  const db = getDb()
  const order = db.orders.find((item) => item.outTradeNo === req.params.outTradeNo)
  if (!order) return fail(30001, req)
  const now = new Date().toISOString()
  if (order.status === 'PAYING' || order.status === 'CREATED') {
    // 模拟「回调丢失、主动查单补齐」
    order.status = 'PAID'
    order.paidCents = order.totalCents
    order.paidAt = now
    order.transactionId = `42000${fakeHash(order.outTradeNo).slice(0, 16).toUpperCase()}`
    order.feeCents = Math.round((order.totalCents * 60) / 10000)
    order.dataSource = Array.from(new Set([...order.dataSource, 'QUERY']))
    order.stateLogs.push({
      id: `${order.outTradeNo}-query${order.stateLogs.length}`,
      fromStatus: 'PAYING',
      toStatus: 'PAID',
      source: 'QUERY',
      operator: 'system',
      remark: '主动查单发现渠道已支付，本地修正为 PAID',
      createdAt: now,
    })
  }
  return ok(
    {
      outTradeNo: order.outTradeNo,
      status: order.status,
      transactionId: order.transactionId,
      paidAt: order.paidAt,
      queriedAt: now,
      message: `渠道返回 trade_state=${order.status === 'PAID' ? 'SUCCESS' : order.status}`,
    },
    req,
  )
}

/* ---- 退款 ---- */

const listRefunds: Handler = (req) => {
  const db = getDb()
  const { status, merchantId, outRefundNo, outTradeNo, from, to } = req.query
  const filtered = db.refunds
    .filter((refund) => (status ? refund.status === status : true))
    .filter((refund) => (merchantId ? refund.merchantId === merchantId : true))
    .filter((refund) => (outRefundNo ? refund.outRefundNo.includes(outRefundNo) : true))
    .filter((refund) => (outTradeNo ? refund.outTradeNo.includes(outTradeNo) : true))
    .filter((refund) => inDateRange(refund.createdAt, from, to))
    .sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))
  const page = paginate(filtered, req.query)
  return ok(page, req)
}

const createRefund: Handler = (req) => {
  const db = getDb()
  const outTradeNo = str(req.body, 'outTradeNo')
  const amountCents = num(req.body, 'amountCents')
  const reason = str(req.body, 'reason')
  if (!outTradeNo || amountCents === null || !reason) return fail(10001, req)
  if (amountCents <= 0) return fail(40006, req)
  const order = db.orders.find((item) => item.outTradeNo === outTradeNo)
  if (!order) return fail(30001, req)
  if (order.status !== 'PAID' && order.status !== 'REFUNDING') return fail(30002, req)
  const remaining = order.totalCents - order.refundedCents
  if (amountCents > remaining) return fail(40002, req, `最多可退 ${remaining} 分`)

  const requiresApproval = amountCents > 500000
  const outRefundNo = `R${outTradeNo.slice(1)}${String(db.refunds.length + 1).padStart(3, '0')}`
  db.refunds.unshift({
    outRefundNo,
    outTradeNo,
    merchantId: order.merchantId,
    merchantName: order.merchantName,
    status: requiresApproval ? 'PENDING_APPROVAL' : 'PROCESSING',
    amountCents,
    reason,
    requiresApproval,
    createdBy: resolveActor(req)?.username ?? 'system',
    approvedBy: null,
    createdAt: new Date().toISOString(),
    finishedAt: null,
  })
  return ok(
    { outRefundNo, status: requiresApproval ? 'PENDING_APPROVAL' : 'PROCESSING', requiresApproval },
    req,
  )
}

const approveRefund: Handler = (req) => {
  const db = getDb()
  const refund = db.refunds.find((item) => item.outRefundNo === req.params.outRefundNo)
  if (!refund) return fail(40001, req)
  if (refund.status !== 'PENDING_APPROVAL') return fail(40004, req)
  const actor = resolveActor(req)?.username ?? 'system'
  // 双人复核：创建人不能自己批
  if (actor === refund.createdBy) return fail(40005, req)
  const note = str(req.body, 'note')
  if (!note) return fail(10001, req, '复核意见不能为空')

  refund.status = 'SUCCESS'
  refund.approvedBy = actor
  refund.finishedAt = new Date().toISOString()

  const order = db.orders.find((item) => item.outTradeNo === refund.outTradeNo)
  if (order) {
    order.refundedCents += refund.amountCents
    order.status = order.refundedCents >= order.totalCents ? 'REFUNDED' : 'REFUNDING'
    order.stateLogs.push({
      id: `${order.outTradeNo}-approve${order.stateLogs.length}`,
      fromStatus: 'PAID',
      toStatus: order.status,
      source: 'MANUAL',
      operator: actor,
      remark: `退款 ${refund.outRefundNo} 复核通过：${note}`,
      createdAt: refund.finishedAt,
    })
  }
  return ok(null, req)
}

const queryRefund: Handler = (req) => {
  const db = getDb()
  const refund = db.refunds.find((item) => item.outRefundNo === req.params.outRefundNo)
  if (!refund) return fail(40001, req)
  const now = new Date().toISOString()
  if (refund.status === 'PROCESSING') {
    refund.status = 'SUCCESS'
    refund.finishedAt = now
    const order = db.orders.find((item) => item.outTradeNo === refund.outTradeNo)
    if (order) {
      order.refundedCents += refund.amountCents
      order.status = order.refundedCents >= order.totalCents ? 'REFUNDED' : 'REFUNDING'
    }
  }
  return ok(
    {
      outRefundNo: refund.outRefundNo,
      status: refund.status,
      amountCents: refund.amountCents,
      queriedAt: now,
      message: `渠道返回 refund_status=${refund.status === 'SUCCESS' ? 'SUCCESS' : refund.status}`,
    },
    req,
  )
}

/* ---- 商户与证书 ---- */

const listMerchants: Handler = (req) => {
  const db = getDb()
  const { status, keyword } = req.query
  const filtered = db.merchants
    .filter((merchant) => (status ? merchant.status === status : true))
    .filter((merchant) =>
      keyword
        ? merchant.merchantName.includes(keyword) ||
          merchant.merchantNo.includes(keyword) ||
          (merchant.contactName ?? '').includes(keyword)
        : true,
    )
    .sort((a, b) => (a.updatedAt < b.updatedAt ? 1 : -1))
  const page = paginate(filtered, req.query)
  const items: Merchant[] = page.items.map((merchant) => ({
    id: merchant.id,
    merchantNo: merchant.merchantNo,
    merchantName: merchant.merchantName,
    merchantType: merchant.merchantType,
    status: merchant.status,
    appId: merchant.appId,
    subAppId: merchant.subAppId,
    subAppIdBound: merchant.subAppIdBound,
    feeRateBp: merchant.feeRateBp,
    updatedAt: merchant.updatedAt,
  }))
  return ok({ items, nextCursor: page.nextCursor }, req)
}

const createMerchant: Handler = (req) => {
  const db = getDb()
  const merchantNo = str(req.body, 'merchantNo').trim()
  const merchantName = str(req.body, 'merchantName').trim()
  const merchantType = str(req.body, 'merchantType')
  const feeRateBp = num(req.body, 'feeRateBp')
  if (!merchantNo || !merchantName || !merchantType || feeRateBp === null) return fail(10001, req)
  if (db.merchants.some((merchant) => merchant.merchantNo === merchantNo)) return fail(20003, req)

  const id = `M${String(db.merchants.length + 1).padStart(4, '0')}`
  db.merchants.unshift({
    id,
    merchantNo,
    merchantName,
    merchantType: merchantType as Merchant['merchantType'],
    status: 'PENDING',
    appId: str(req.body, 'appId') || null,
    subAppId: null,
    subAppIdBound: false,
    feeRateBp,
    updatedAt: new Date().toISOString(),
    parentMerchantId: str(req.body, 'parentMerchantId') || null,
    contactName: str(req.body, 'contactName') || null,
    createdAt: new Date().toISOString(),
    todayAmountCents: 0,
    monthAmountCents: 0,
    stores: [],
  })
  return ok({ id, merchantNo, merchantName, status: 'PENDING' }, req)
}

const getMerchant: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === req.params.id)
  if (!merchant) return fail(20001, req)
  const detail: MerchantDetail = {
    id: merchant.id,
    merchantNo: merchant.merchantNo,
    merchantName: merchant.merchantName,
    merchantType: merchant.merchantType,
    status: merchant.status,
    appId: merchant.appId,
    subAppId: merchant.subAppId,
    subAppIdBound: merchant.subAppIdBound,
    feeRateBp: merchant.feeRateBp,
    updatedAt: merchant.updatedAt,
    parentMerchantId: merchant.parentMerchantId,
    contactName: merchant.contactName,
    createdAt: merchant.createdAt,
    certCount: db.certs.filter((cert) => cert.merchantId === merchant.id).length,
    todayAmountCents: merchant.todayAmountCents,
    monthAmountCents: merchant.monthAmountCents,
  }
  return ok(detail, req)
}

const patchMerchant: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === req.params.id)
  if (!merchant) return fail(20001, req)
  const feeRateBp = num(req.body, 'feeRateBp')
  if (feeRateBp !== null) {
    if (feeRateBp < 0 || feeRateBp > 10000) return fail(10001, req, '费率必须在 0~10000 基点之间')
    merchant.feeRateBp = feeRateBp
  }
  const contactName = str(req.body, 'contactName')
  if (contactName) merchant.contactName = contactName
  merchant.updatedAt = new Date().toISOString()
  return ok({ id: merchant.id, feeRateBp: merchant.feeRateBp, contactName: merchant.contactName }, req)
}

const toggleMerchant = (enable: boolean): Handler => (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === req.params.id)
  if (!merchant) return fail(20001, req)
  if (enable) {
    merchant.status = 'ENABLED'
  } else {
    const reason = str(req.body, 'reason')
    if (!reason) return fail(10001, req, '停用原因必填')
    merchant.status = 'DISABLED'
  }
  merchant.updatedAt = new Date().toISOString()
  return ok({ id: merchant.id, status: merchant.status }, req)
}

const bindSubAppId: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === req.params.id)
  if (!merchant) return fail(20001, req)
  const subAppId = str(req.body, 'subAppId').trim()
  if (!/^wx[0-9a-f]{16}$/i.test(subAppId)) return fail(10001, req, '子商户 AppID 格式不正确（wx + 16 位十六进制）')
  if (db.merchants.some((item) => item.id !== merchant.id && item.subAppId === subAppId)) {
    return fail(20004, req)
  }
  merchant.subAppId = subAppId
  merchant.subAppIdBound = true
  merchant.updatedAt = new Date().toISOString()
  return ok({ id: merchant.id, subAppId, subAppIdBound: true }, req)
}

const listMerchantCerts: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === req.params.id)
  if (!merchant) return fail(20001, req)
  const items: MerchantCert[] = db.certs
    .filter((cert) => cert.merchantId === merchant.id)
    .map((cert) => ({
      id: cert.id,
      serialNo: cert.serialNo,
      status: cert.status,
      notBefore: cert.notBefore,
      notAfter: cert.notAfter,
      createdAt: cert.createdAt,
    }))
  return ok(items, req)
}

const createMerchantCert: Handler = (req) => {
  const db = getDb()
  const merchant = db.merchants.find((item) => item.id === req.params.id)
  if (!merchant) return fail(20001, req)
  const serialNo = str(req.body, 'serialNo').trim()
  const privateKeyPem = str(req.body, 'privateKeyPem')
  const notBefore = str(req.body, 'notBefore')
  const notAfter = str(req.body, 'notAfter')
  if (!serialNo || !privateKeyPem || !notBefore || !notAfter) return fail(10001, req)
  if (!privateKeyPem.includes('PRIVATE KEY')) return fail(20008, req)
  if (db.certs.some((cert) => cert.serialNo === serialNo)) return fail(20007, req)
  const cert = {
    id: `C${String(db.certs.length + 1).padStart(3, '0')}`,
    merchantId: merchant.id,
    serialNo,
    status: certStatusOf(notAfter),
    notBefore,
    notAfter,
    createdAt: new Date().toISOString(),
  }
  db.certs.push(cert)
  return ok(cert, req)
}

const rotateCert: Handler = (req) => {
  const db = getDb()
  const cert = db.certs.find((item) => item.id === req.params.certId)
  if (!cert) return fail(20005, req)
  cert.status = 'ACTIVE'
  cert.serialNo = fakeHash(`${cert.id}${Date.now()}`).toUpperCase()
  cert.notBefore = new Date().toISOString()
  cert.notAfter = new Date(Date.now() + 365 * 86400000).toISOString()
  return ok(cert, req)
}

const revokeCert: Handler = (req) => {
  const db = getDb()
  const cert = db.certs.find((item) => item.id === req.params.certId)
  if (!cert) return fail(20005, req)
  if (!str(req.body, 'reason')) return fail(10001, req, '吊销原因必填')
  cert.status = 'REVOKED'
  return ok(null, req)
}

const listPlatformCerts: Handler = (req) => ok(getDb().platformCerts, req)

/* ---- 对账 ---- */

const listBatches: Handler = (req) => {
  const db = getDb()
  const date = req.query.date
  const items: ReconcileBatch[] = db.batches
    .filter((batch) => (date ? batch.billDate === date : true))
    .map((batch) => ({
      id: batch.id,
      merchantId: batch.merchantId,
      merchantName: batch.merchantName,
      billType: batch.billType,
      billDate: batch.billDate,
      status: batch.status,
      totalCount: batch.totalCount,
      totalAmountCents: batch.totalAmountCents,
      fileHash: batch.fileHash,
      createdAt: batch.createdAt,
    }))
  return ok(items, req)
}

const runReconcile: Handler = (req) => {
  const db = getDb()
  const date = str(req.body, 'date')
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) return fail(10001, req, '日期格式应为 YYYY-MM-DD')
  if (db.batches.some((batch) => batch.billDate === date && batch.status === 'RUNNING')) {
    return fail(50002, req)
  }
  const merchant = db.merchants.find((item) => item.status === 'ENABLED')
  if (merchant && !db.batches.some((batch) => batch.billDate === date)) {
    db.batches.unshift({
      id: `B${date.replace(/-/g, '')}${merchant.id}`,
      merchantId: merchant.id,
      merchantName: merchant.merchantName,
      billType: 'TRANSACTION',
      billDate: date,
      status: 'RUNNING',
      totalCount: 0,
      totalAmountCents: 0,
      fileHash: fakeHash(date),
      createdAt: new Date().toISOString(),
      matchedCount: 0,
      matchedAmountCents: 0,
      diffCount: 0,
      assetLossRiskCount: 0,
      finishedAt: null,
    })
  }
  return ok({ taskId: `TASK${Date.now().toString().slice(-8)}`, queuedAt: new Date().toISOString() }, req)
}

const getBatch: Handler = (req) => {
  const db = getDb()
  const batch = db.batches.find((item) => item.id === req.params.id)
  if (!batch) return fail(50001, req)
  const batchDiffs = db.diffs.filter((diff) => diff.batchId === batch.id)
  const summary: ReconcileBatchDetail = {
    ...batch,
    diffSummary: (Object.keys(diffCodeLabels) as DiffCode[]).map((code) => ({
      diffCode: code,
      count: batchDiffs.filter((diff) => diff.diffCode === code).length,
      assetLossRisk: diffCodeLabels[code].risk,
    })),
  }
  return ok(summary, req)
}

const diffCodeLabels: Record<DiffCode, { label: string; risk: boolean }> = {
  D01: { label: '长款：渠道有、本地无', risk: false },
  D02: { label: '短款：本地有、渠道无', risk: true },
  D03: { label: '金额不符', risk: true },
  D04: { label: '状态不符', risk: false },
  D05: { label: '退款差异', risk: true },
  D06: { label: '手续费不符', risk: true },
  D07: { label: '重复记录', risk: false },
}

const listDiffs: Handler = (req) => {
  const db = getDb()
  const batch = db.batches.find((item) => item.id === req.params.id)
  if (!batch) return fail(50001, req)
  const { code, status } = req.query
  const items: ReconcileDiff[] = db.diffs
    .filter((diff) => diff.batchId === batch.id)
    .filter((diff) => (code ? diff.diffCode === code : true))
    .filter((diff) => (status ? diff.status === status : true))
    .map(toDiffView)
  return ok(items, req)
}

function toDiffView(diff: DiffRecord): ReconcileDiff {
  return {
    id: diff.id,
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
  }
}

const ALLOWED_ACTIONS: Record<DiffCode, DiffHandleAction[]> = {
  D01: ['REBUILD_ORDER', 'IGNORE'],
  D02: ['SYNC_STATUS', 'FREEZE', 'IGNORE'],
  D03: ['FREEZE'],
  D04: ['SYNC_STATUS', 'IGNORE'],
  D05: ['SYNC_STATUS', 'FREEZE', 'IGNORE'],
  D06: ['SYNC_STATUS', 'IGNORE'],
  D07: ['MARK_DUPLICATE', 'IGNORE'],
}

const handleDiff: Handler = (req) => {
  const db = getDb()
  const diff = db.diffs.find((item) => item.id === req.params.id)
  if (!diff) return fail(50001, req)
  if (diff.status === 'RESOLVED' || diff.status === 'IGNORED') return fail(50003, req)
  const action = str(req.body, 'action') as DiffHandleAction
  const note = str(req.body, 'note').trim()
  if (!action || !note) return fail(10001, req, '处理动作与备注必填')
  const allowed = ALLOWED_ACTIONS[diff.diffCode]
  if (!allowed.includes(action)) {
    return fail(50003, req, `${diff.diffCode} 不支持动作 ${action}，可选：${allowed.join('/')}`)
  }
  diff.status = action === 'IGNORE' ? 'IGNORED' : 'RESOLVED'
  diff.detail = `${diff.detail}｜处理：${action}（${resolveActor(req)?.username ?? 'system'}）备注：${note}`
  return ok(toDiffView(diff), req)
}

const downloadReport: Handler = (req) => {
  const db = getDb()
  const batch = db.batches.find((item) => item.id === req.params.id)
  if (!batch) return fail(50001, req)
  const rows = db.diffs.filter((diff) => diff.batchId === batch.id)
  const header = '差异码,差异类型,商户订单号,渠道单号,本地金额(分),渠道金额(分),差额(分),状态,资损风险'
  const body = rows
    .map((diff) =>
      [
        diff.diffCode,
        diff.diffCodeLabel,
        diff.outTradeNo ?? '',
        diff.channelTxnId ?? '',
        diff.localAmountCents ?? '',
        diff.channelAmountCents ?? '',
        diff.amountGapCents ?? '',
        diff.status,
        diff.assetLossRisk ? '是' : '否',
      ]
        .map((cell) => `"${String(cell).replace(/"/g, '""')}"`)
        .join(','),
    )
    .join('\r\n')
  const csv = `\uFEFF${header}\r\n${body}\r\n`
  return {
    status: 200,
    body: csv,
    headers: {
      'content-type': 'text/csv;charset=utf-8',
      'content-disposition': `attachment; filename="recon-${batch.id}.csv"`,
    },
  }
}

/* ---- 报表 ---- */

const dashboard: Handler = (req) => ok(buildDashboard(getDb()), req)

const dailyReport: Handler = (req) => {
  const db = getDb()
  const { from, to, merchantId, storeId } = req.query
  const paid = paidOrders(db)
    .filter((order) => inDateRange(order.paidAt ?? order.createdAt, from, to))
    .filter((order) => (merchantId ? order.merchantId === merchantId : true))
    .filter((order) => (storeId ? order.storeId === storeId : true))

  const groups = new Map<string, DailyReportRow>()
  paid.forEach((order) => {
    const statDate = dayKey(order.paidAt ?? order.createdAt)
    const key = `${statDate}|${order.merchantId}|${order.storeId ?? ''}`
    const current =
      groups.get(key) ??
      ({
        statDate,
        merchantId: order.merchantId,
        merchantName: order.merchantName,
        storeId: order.storeId,
        storeName: order.storeName,
        transactionAmountCents: 0,
        refundAmountCents: 0,
        feeAmountCents: 0,
        netReceivedAmountCents: 0,
        netSettlementAmountCents: 0,
        orderCount: 0,
        refundCount: 0,
        refundRate: 0,
      } satisfies DailyReportRow)
    current.transactionAmountCents += order.paidCents
    current.feeAmountCents += order.feeCents
    current.orderCount += 1
    groups.set(key, current)
  })

  db.refunds
    .filter((refund) => refund.status === 'SUCCESS')
    .filter((refund) => inDateRange(refund.finishedAt ?? refund.createdAt, from, to))
    .filter((refund) => (merchantId ? refund.merchantId === merchantId : true))
    .forEach((refund) => {
      const order = db.orders.find((item) => item.outTradeNo === refund.outTradeNo)
      const statDate = dayKey(refund.finishedAt ?? refund.createdAt)
      const key = `${statDate}|${refund.merchantId}|${order?.storeId ?? ''}`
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
      refundRate:
        row.transactionAmountCents === 0 ? 0 : row.refundAmountCents / row.transactionAmountCents,
    }))
    .sort((a, b) => (a.statDate < b.statDate ? 1 : a.statDate > b.statDate ? -1 : 0))

  return ok(rows, req)
}

/* ---- 用户与角色 ---- */

const listUsers: Handler = (req) => {
  const db = getDb()
  const { keyword, status } = req.query
  const filtered = db.users
    .filter((user) => (status ? user.status === status : true))
    .filter((user) =>
      keyword ? user.username.includes(keyword) || user.displayName.includes(keyword) : true,
    )
  return ok(paginate(filtered, req.query), req)
}

const createUser: Handler = (req) => {
  const db = getDb()
  const username = str(req.body, 'username').trim()
  const displayName = str(req.body, 'displayName').trim()
  const password = str(req.body, 'password')
  if (!username || !displayName || !password) return fail(10001, req)
  if (password.length < 8) return fail(10001, req, '初始密码至少 8 位')
  if (db.users.some((user) => user.username === username)) return fail(60004, req)
  const user: UserItem = {
    id: `U${String(db.users.length + 1).padStart(4, '0')}`,
    username,
    displayName,
    mobile: str(req.body, 'mobile') || null,
    status: 'ACTIVE',
    roles: strArray(req.body, 'roles'),
    mfaBound: false,
    lastLoginAt: null,
    createdAt: new Date().toISOString(),
  }
  db.users.unshift(user)
  return ok(user, req)
}

const patchUser: Handler = (req) => {
  const db = getDb()
  const user = db.users.find((item) => item.id === req.params.id)
  if (!user) return fail(60001, req)
  const displayName = str(req.body, 'displayName')
  if (displayName) user.displayName = displayName
  const mobile = str(req.body, 'mobile')
  if (mobile) user.mobile = mobile
  const status = str(req.body, 'status')
  if (status) user.status = status as UserItem['status']
  return ok(user, req)
}

const resetPassword: Handler = (req) => {
  const db = getDb()
  const user = db.users.find((item) => item.id === req.params.id)
  if (!user) return fail(60001, req)
  return ok({ tempPassword: `Wx${fakeHash(user.id).slice(0, 10)}!` }, req)
}

const assignRoles: Handler = (req) => {
  const db = getDb()
  const user = db.users.find((item) => item.id === req.params.id)
  if (!user) return fail(60001, req)
  const codes = strArray(req.body, 'roleCodes')
  const unknown = codes.filter((code) => !db.roles.some((role) => role.code === code))
  if (unknown.length > 0) return fail(60002, req, `角色不存在：${unknown.join(', ')}`)
  user.roles = codes
  return ok(null, req)
}

const listRoles: Handler = (req) => {
  const db = getDb()
  const items: RoleItem[] = db.roles.map((role) => ({
    code: role.code,
    name: role.name,
    description: role.description,
    permissions: [...role.permissions],
    dataScope: role.dataScope,
    builtin: role.builtin,
    userCount: db.users.filter((user) => user.roles.includes(role.code)).length,
  }))
  return ok(items, req)
}

const createRole: Handler = (req) => {
  const db = getDb()
  const code = str(req.body, 'code').trim().toUpperCase()
  if (!/^[A-Z][A-Z0-9_]{2,31}$/.test(code)) return fail(10001, req, '角色编码需为大写字母开头，3~32 位')
  if (db.roles.some((role) => role.code === code)) return fail(10001, req, '角色编码已存在')
  db.roles.push({
    code,
    name: str(req.body, 'name') || code,
    description: str(req.body, 'description'),
    permissions: strArray(req.body, 'permissions'),
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
    builtin: false,
  })
  return ok({ code }, req)
}

const updateRole: Handler = (req) => {
  const db = getDb()
  const role = db.roles.find((item) => item.code === req.params.code)
  if (!role) return fail(60002, req)
  if (role.builtin) return fail(10003, req, '内置角色不允许修改权限')
  role.name = str(req.body, 'name') || role.name
  role.description = str(req.body, 'description') || role.description
  const permissions = strArray(req.body, 'permissions')
  role.permissions = permissions
  const scope = req.body.dataScope
  if (scope && typeof scope === 'object') {
    const scopeObj = scope as Json
    role.dataScope = {
      type: (str(scopeObj, 'type') || 'ALL') as CurrentUser['dataScope']['type'],
      merchantIds: strArray(scopeObj, 'merchantIds'),
      storeIds: strArray(scopeObj, 'storeIds'),
    }
  }
  return ok({ code: role.code }, req)
}

const listPermissions: Handler = (req) => ok(getDb().permissions, req)

/* ---- 审计 ---- */

const listAudit: Handler = (req) => {
  const db = getDb()
  const { actorId, action, resourceType, from, to } = req.query
  const filtered = db.auditLogs
    .filter((log) => (actorId ? log.actorId === actorId : true))
    .filter((log) => (action ? log.action === action : true))
    .filter((log) => (resourceType ? log.resourceType === resourceType : true))
    .filter((log) => inDateRange(log.createdAt, from, to))
  return ok(paginate(filtered, req.query), req)
}

const verifyAudit: Handler = (req) => {
  const db = getDb()
  const from = req.query.from
  const to = req.query.to
  const logs: AuditLogItem[] = [...db.auditLogs]
    .filter((log) => inDateRange(log.createdAt, from, to))
    .sort((a, b) => (a.createdAt < b.createdAt ? -1 : 1))
  let brokenIndex: number | null = null
  for (let i = 1; i < logs.length; i += 1) {
    if (logs[i].prevHash !== logs[i - 1].hash) {
      brokenIndex = i
      break
    }
  }
  const result: AuditVerifyResult = {
    valid: brokenIndex === null,
    checkedCount: logs.length,
    brokenIndex,
    reason: brokenIndex === null ? null : `第 ${brokenIndex + 1} 条记录的 prevHash 与上一条 hash 不一致`,
  }
  return ok(result, req)
}

/* ---- 系统 ---- */

const health: Handler = (req) => {
  const db = getDb()
  const certAlerts = db.certs
    .filter((cert) => cert.status === 'EXPIRING' || cert.status === 'EXPIRED')
    .map((cert) => {
      const merchant = db.merchants.find((item) => item.id === cert.merchantId)
      return {
        merchantId: cert.merchantId,
        merchantName: merchant?.merchantName ?? '未知商户',
        serialNo: cert.serialNo,
        notAfter: cert.notAfter,
        daysLeft: Math.round((new Date(cert.notAfter).valueOf() - Date.now()) / 86400000),
      }
    })
  const result: SystemHealth = {
    version: '0.1.0',
    uptimeSeconds: 3 * 86400 + 7814,
    db: { status: 'UP', latencyMs: 3 },
    redis: { status: 'UP' },
    queueBacklog: 12,
    openDiffs: db.diffs.filter((diff) => diff.status === 'OPEN').length,
    stuckOrders: db.orders.filter((order) => order.status === 'PAYING').length,
    certAlerts,
    auditChainValid: true,
  }
  return ok(result, req)
}

const systemConfig: Handler = (req) => {
  const items: SystemConfig = [
    { key: 'reconcile.run.cron', value: '0 30 3 * * ?', description: '每日对账任务触发时间', secret: false, updatedAt: new Date().toISOString() },
    { key: 'refund.approval.thresholdCents', value: '500000', description: '超过该金额（分）的退款需双人复核', secret: false, updatedAt: new Date().toISOString() },
    { key: 'order.query.scanIntervalSeconds', value: '120', description: 'PAYING 订单主动查单间隔', secret: false, updatedAt: new Date().toISOString() },
    { key: 'wechat.apiv3.key', value: '******', description: 'APIv3 密钥（已脱敏展示）', secret: true, updatedAt: new Date().toISOString() },
    { key: 'audit.retentionDays', value: '365', description: '审计日志保留天数', secret: false, updatedAt: new Date().toISOString() },
  ]
  return ok(items, req)
}

/* ------------------------------------------------------------------ */
/* 路由表                                                              */
/* ------------------------------------------------------------------ */

interface RouteDef {
  method: string
  pattern: string
  handler: Handler
}

export const ROUTES: RouteDef[] = [
  { method: 'POST', pattern: '/auth/login', handler: handleLogin },
  { method: 'POST', pattern: '/auth/mfa/verify', handler: handleMfaVerify },
  { method: 'POST', pattern: '/auth/refresh', handler: handleRefresh },
  { method: 'POST', pattern: '/auth/logout', handler: handleLogout },
  { method: 'GET', pattern: '/auth/me', handler: handleMe },
  { method: 'POST', pattern: '/auth/password', handler: handleChangePassword },
  { method: 'POST', pattern: '/auth/mfa/bind', handler: handleMfaBind },
  { method: 'POST', pattern: '/auth/mfa/bind/confirm', handler: handleMfaBindConfirm },

  { method: 'GET', pattern: '/orders', handler: listOrders },
  { method: 'POST', pattern: '/orders', handler: createOrder },
  { method: 'GET', pattern: '/orders/:outTradeNo', handler: getOrder },
  { method: 'POST', pattern: '/orders/:outTradeNo/close', handler: closeOrder },
  { method: 'POST', pattern: '/orders/:outTradeNo/query', handler: queryOrder },

  { method: 'GET', pattern: '/refunds', handler: listRefunds },
  { method: 'POST', pattern: '/refunds', handler: createRefund },
  { method: 'POST', pattern: '/refunds/:outRefundNo/approve', handler: approveRefund },
  { method: 'POST', pattern: '/refunds/:outRefundNo/query', handler: queryRefund },

  { method: 'GET', pattern: '/merchants', handler: listMerchants },
  { method: 'POST', pattern: '/merchants', handler: createMerchant },
  { method: 'GET', pattern: '/merchants/:id', handler: getMerchant },
  { method: 'PATCH', pattern: '/merchants/:id', handler: patchMerchant },
  { method: 'POST', pattern: '/merchants/:id/enable', handler: toggleMerchant(true) },
  { method: 'POST', pattern: '/merchants/:id/disable', handler: toggleMerchant(false) },
  { method: 'POST', pattern: '/merchants/:id/sub-app-id', handler: bindSubAppId },
  { method: 'GET', pattern: '/merchants/:id/certs', handler: listMerchantCerts },
  { method: 'POST', pattern: '/merchants/:id/certs', handler: createMerchantCert },
  { method: 'POST', pattern: '/certs/:certId/rotate', handler: rotateCert },
  { method: 'POST', pattern: '/certs/:certId/revoke', handler: revokeCert },
  { method: 'GET', pattern: '/platform-certs', handler: listPlatformCerts },

  { method: 'GET', pattern: '/reconcile/batches', handler: listBatches },
  { method: 'POST', pattern: '/reconcile/run', handler: runReconcile },
  { method: 'GET', pattern: '/reconcile/batches/:id', handler: getBatch },
  { method: 'GET', pattern: '/reconcile/batches/:id/diffs', handler: listDiffs },
  { method: 'GET', pattern: '/reconcile/batches/:id/report', handler: downloadReport },
  { method: 'POST', pattern: '/reconcile/diffs/:id/handle', handler: handleDiff },

  { method: 'GET', pattern: '/reports/dashboard', handler: dashboard },
  { method: 'GET', pattern: '/reports/daily', handler: dailyReport },

  { method: 'GET', pattern: '/users', handler: listUsers },
  { method: 'POST', pattern: '/users', handler: createUser },
  { method: 'PATCH', pattern: '/users/:id', handler: patchUser },
  { method: 'POST', pattern: '/users/:id/reset-password', handler: resetPassword },
  { method: 'POST', pattern: '/users/:id/roles', handler: assignRoles },
  { method: 'GET', pattern: '/roles', handler: listRoles },
  { method: 'POST', pattern: '/roles', handler: createRole },
  { method: 'PUT', pattern: '/roles/:code', handler: updateRole },
  { method: 'GET', pattern: '/permissions', handler: listPermissions },

  { method: 'GET', pattern: '/audit', handler: listAudit },
  { method: 'GET', pattern: '/audit/verify', handler: verifyAudit },

  { method: 'GET', pattern: '/system/health', handler: health },
  { method: 'GET', pattern: '/system/config', handler: systemConfig },
]

/** 无需登录即可访问的路由 */
const PUBLIC_ROUTES = new Set([
  'POST /auth/login',
  'POST /auth/mfa/verify',
  'POST /auth/refresh',
])

/**
 * 匹配路由。:param 形式的段按顺序捕获。
 * 更长的 pattern 优先，保证 /orders/:x/close 不被 /orders/:x 抢走。
 */
export function matchRoute(
  method: string,
  path: string,
): { handler: Handler; params: Record<string, string> } | null {
  const segments = path.replace(/\/+$/, '').split('/').filter(Boolean)
  let best: { handler: Handler; params: Record<string, string>; score: number } | null = null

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
    if (!best || score > best.score) best = { handler: route.handler, params, score }
  }

  return best ? { handler: best.handler, params: best.params } : null
}

/** 认证判定：契约要求除登录/刷新外的接口都带有效访问令牌 */
export function isPublicRoute(method: string, path: string): boolean {
  return PUBLIC_ROUTES.has(`${method} ${path.replace(/\/+$/, '')}`)
}

export function buildResponse(
  req: MockRequest,
  handler: Handler,
): MockResponsePayload {
  if (!isPublicRoute(req.method, req.path) && !resolveActor(req)) {
    return fail(10004, req)
  }
  return handler(req)
}

export { toOrderSummary, orderAmounts, buildDashboard as computeDashboard }
export type { OrderStatus, RefundStatus, Merchant }
