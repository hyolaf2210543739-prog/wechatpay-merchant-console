/**
 * Mock 数据库：用固定种子生成可复现的中文假数据。
 *
 * 订单/退款/对账/报表**共用同一份订单集合**，所以看板上的交易额、
 * 日报名细、对账批次总额彼此对得上（演示"可核对性"）。
 */
import type {
  AuditLogItem,
  BillType,
  CertStatus,
  CurrentUser,
  DiffCode,
  DiffStatusCode,
  Merchant,
  MerchantCert,
  MerchantType,
  OrderStateLog,
  OrderStatus,
  PayMethod,
  PermissionItem,
  PlatformCert,
  ReconcileBatch,
  ReconcileDiff,
  RefundStatus,
  StateSource,
  UserItem,
} from '../types'

/* ------------------------------------------------------------------ */
/* 随机数：mulberry32，保证每次刷新数据一致                            */
/* ------------------------------------------------------------------ */

function mulberry32(seed: number): () => number {
  let a = seed >>> 0
  return () => {
    a = (a + 0x6d2b79f5) >>> 0
    let t = a
    t = Math.imul(t ^ (t >>> 15), t | 1)
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61)
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

const rand = mulberry32(20261206)

function pick<T>(list: readonly T[]): T {
  return list[Math.floor(rand() * list.length)]
}

function randInt(min: number, max: number): number {
  return min + Math.floor(rand() * (max - min + 1))
}

function bytesHex(byteCount: number): string {
  let out = ''
  for (let i = 0; i < byteCount; i += 1) out += randInt(0, 255).toString(16).padStart(2, '0')
  return out
}

/** 确定性 32 位十六进制哈希（仅用于 mock 的审计链示意） */
export function fakeHash(input: string): string {
  let h1 = 0x811c9dc5
  let h2 = 0x01000193
  for (let i = 0; i < input.length; i += 1) {
    h1 ^= input.charCodeAt(i)
    h1 = Math.imul(h1, 0x01000193) >>> 0
    h2 = (Math.imul(h2 ^ input.charCodeAt(i), 0x85ebca6b) + i) >>> 0
  }
  return `${h1.toString(16).padStart(8, '0')}${h2.toString(16).padStart(8, '0')}`.repeat(2).slice(0, 32)
}

/* ------------------------------------------------------------------ */
/* 基础字典                                                            */
/* ------------------------------------------------------------------ */

const MERCHANT_SEEDS: Array<{
  name: string
  type: MerchantType
  feeRateBp: number
  contact: string
  stores: string[]
  status: Merchant['status']
}> = [
  { name: '望京小腰餐饮管理有限公司', type: 'SUB', feeRateBp: 60, contact: '王磊', stores: ['望京SOHO店', '中关村店'], status: 'ENABLED' },
  { name: '老王炭火烧烤（连锁）', type: 'SUB', feeRateBp: 60, contact: '王建国', stores: ['三里屯店'], status: 'ENABLED' },
  { name: '鲜果时光生鲜超市', type: 'DIRECT', feeRateBp: 38, contact: '李婷', stores: ['五道口店', '回龙观店'], status: 'ENABLED' },
  { name: '星火咖啡（中国）有限公司', type: 'SERVICE_PROVIDER', feeRateBp: 35, contact: '陈晓', stores: ['国贸店', '金融街店'], status: 'ENABLED' },
  { name: '康体健身工作室', type: 'SUB', feeRateBp: 55, contact: '赵敏', stores: ['朝阳门店'], status: 'ENABLED' },
  { name: '优品便利连锁', type: 'DIRECT', feeRateBp: 45, contact: '孙浩', stores: ['西二旗店'], status: 'DISABLED' },
  { name: '花young花艺工作室', type: 'SUB', feeRateBp: 60, contact: '周琳', stores: ['建外SOHO店'], status: 'ENABLED' },
  { name: '轻食沙拉吧', type: 'SUB', feeRateBp: 60, contact: '吴凡', stores: ['亦庄店'], status: 'PENDING' },
]

const DESCRIPTIONS = [
  '堂食消费',
  '外卖订单',
  '会员储值',
  '套餐购买',
  '门店自提',
  '月卡续费',
  '生鲜配送',
  '咖啡饮品',
]

const PAY_METHODS: PayMethod[] = ['JSAPI', 'NATIVE', 'H5', 'APP', 'MINI_PROGRAM']

const OPERATORS = ['admin', 'finance01', 'operator02', 'auditor03', 'system']

/* ------------------------------------------------------------------ */
/* 实体                                                                */
/* ------------------------------------------------------------------ */

export interface MerchantRecord extends Merchant {
  parentMerchantId: string | null
  contactName: string | null
  createdAt: string
  todayAmountCents: number
  monthAmountCents: number
  stores: Array<{ id: string; name: string }>
}

export interface OrderRecord {
  outTradeNo: string
  transactionId: string | null
  merchantId: string
  merchantName: string
  storeId: string | null
  storeName: string | null
  status: OrderStatus
  payMethod: PayMethod
  description: string
  totalCents: number
  paidCents: number
  refundedCents: number
  feeCents: number
  payerOpenId: string | null
  createdAt: string
  paidAt: string | null
  expireAt: string | null
  closedReason: string | null
  prepayId: string | null
  dataSource: StateSource[]
  reconcileStatus: 'MATCHED' | 'DIFF' | 'PENDING' | 'NOT_RECONCILED'
  reconcileBatchId: string | null
  stateLogs: OrderStateLog[]
  channelRawPayload: string | null
}

export interface RefundRecord {
  outRefundNo: string
  outTradeNo: string
  merchantId: string
  merchantName: string
  status: RefundStatus
  amountCents: number
  reason: string
  requiresApproval: boolean
  createdBy: string
  approvedBy: string | null
  createdAt: string
  finishedAt: string | null
}

export interface CertRecord extends MerchantCert {
  merchantId: string
}

export interface BatchRecord extends ReconcileBatch {
  matchedCount: number
  matchedAmountCents: number
  diffCount: number
  assetLossRiskCount: number
  finishedAt: string | null
}

export interface DiffRecord extends ReconcileDiff {
  batchId: string
}

export interface MockDb {
  merchants: MerchantRecord[]
  orders: OrderRecord[]
  refunds: RefundRecord[]
  certs: CertRecord[]
  platformCerts: PlatformCert[]
  batches: BatchRecord[]
  diffs: DiffRecord[]
  users: UserItem[]
  permissions: PermissionItem[]
  roles: Array<{
    code: string
    name: string
    description: string
    permissions: string[]
    dataScope: CurrentUser['dataScope']
    builtin: boolean
  }>
  auditLogs: AuditLogItem[]
}

/* ------------------------------------------------------------------ */
/* 权限点字典                                                          */
/* ------------------------------------------------------------------ */

export const PERMISSION_CATALOG: PermissionItem[] = [
  { code: 'dashboard:view', name: '查看仪表盘', group: '数据看板' },
  { code: 'merchant:view', name: '查看商户', group: '商户管理' },
  { code: 'merchant:create', name: '新增商户', group: '商户管理' },
  { code: 'merchant:update', name: '修改商户费率/联系人', group: '商户管理' },
  { code: 'merchant:enable', name: '启用商户', group: '商户管理' },
  { code: 'merchant:disable', name: '停用商户', group: '商户管理' },
  { code: 'merchant:subappid', name: '绑定子商户 AppID', group: '商户管理' },
  { code: 'merchant:cert:view', name: '查看商户证书', group: '商户管理' },
  { code: 'merchant:cert:manage', name: '上传/轮换/吊销证书', group: '商户管理' },
  { code: 'order:view', name: '查看订单', group: '订单中心' },
  { code: 'order:create', name: '创建订单', group: '订单中心' },
  { code: 'order:close', name: '关闭订单', group: '订单中心' },
  { code: 'order:query', name: '主动查单', group: '订单中心' },
  { code: 'order:export', name: '导出订单', group: '订单中心' },
  { code: 'refund:view', name: '查看退款', group: '退款管理' },
  { code: 'refund:create', name: '发起退款', group: '退款管理' },
  { code: 'refund:approve', name: '退款复核', group: '退款管理' },
  { code: 'refund:query', name: '查询退款', group: '退款管理' },
  { code: 'reconcile:view', name: '查看对账', group: '对账中心' },
  { code: 'reconcile:run', name: '触发对账', group: '对账中心' },
  { code: 'reconcile:handle', name: '处理差异', group: '对账中心' },
  { code: 'reconcile:report', name: '下载对账报告', group: '对账中心' },
  { code: 'report:view', name: '查看报表', group: '报表' },
  { code: 'report:export', name: '导出报表', group: '报表' },
  { code: 'user:view', name: '查看用户', group: '用户与角色' },
  { code: 'user:create', name: '新增用户', group: '用户与角色' },
  { code: 'user:update', name: '修改用户', group: '用户与角色' },
  { code: 'user:reset-password', name: '重置用户密码', group: '用户与角色' },
  { code: 'user:assign-role', name: '分配用户角色', group: '用户与角色' },
  { code: 'role:view', name: '查看角色', group: '用户与角色' },
  { code: 'role:create', name: '新增角色', group: '用户与角色' },
  { code: 'role:update', name: '修改角色权限', group: '用户与角色' },
  { code: 'audit:view', name: '查看审计日志', group: '审计' },
  { code: 'audit:verify', name: '校验审计哈希链', group: '审计' },
  { code: 'system:view', name: '查看系统状态', group: '系统' },
]

const ALL_PERMISSIONS = PERMISSION_CATALOG.map((item) => item.code)

export const ROLE_DEFINITIONS: MockDb['roles'] = [
  {
    code: 'SUPER_ADMIN',
    name: '超级管理员',
    description: '拥有全部权限，可管理用户与系统配置',
    permissions: ALL_PERMISSIONS,
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
    builtin: true,
  },
  {
    code: 'FINANCE',
    name: '财务',
    description: '看板、报表、退款复核、对账处理',
    permissions: [
      'dashboard:view',
      'merchant:view',
      'order:view',
      'order:export',
      'refund:view',
      'refund:create',
      'refund:approve',
      'refund:query',
      'reconcile:view',
      'reconcile:run',
      'reconcile:handle',
      'reconcile:report',
      'report:view',
      'report:export',
    ],
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
    builtin: true,
  },
  {
    code: 'OPERATOR',
    name: '运营',
    description: '日常订单与商户维护，不能复核退款',
    permissions: [
      'dashboard:view',
      'merchant:view',
      'merchant:update',
      'merchant:enable',
      'merchant:disable',
      'merchant:subappid',
      'merchant:cert:view',
      'order:view',
      'order:create',
      'order:close',
      'order:query',
      'refund:view',
      'refund:create',
      'refund:query',
      'report:view',
    ],
    dataScope: { type: 'MERCHANT', merchantIds: ['M0001', 'M0002'], storeIds: [] },
    builtin: false,
  },
  {
    code: 'AUDITOR',
    name: '审计',
    description: '只读，可校验审计哈希链',
    permissions: [
      'dashboard:view',
      'merchant:view',
      'order:view',
      'refund:view',
      'reconcile:view',
      'report:view',
      'audit:view',
      'audit:verify',
      'system:view',
    ],
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
    builtin: false,
  },
]

/* ------------------------------------------------------------------ */
/* 生成                                                                */
/* ------------------------------------------------------------------ */

function isoDaysAgo(days: number, hour: number, minute: number, second = 0): string {
  const now = new Date()
  const d = new Date(
    Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate() - days, hour, minute, second),
  )
  return d.toISOString()
}

function buildMerchants(): MerchantRecord[] {
  return MERCHANT_SEEDS.map((seed, index) => {
    const id = `M${String(index + 1).padStart(4, '0')}`
    const stores = seed.stores.map((name, storeIndex) => ({
      id: `S${String(index + 1).padStart(2, '0')}${String(storeIndex + 1)}`,
      name,
    }))
    return {
      id,
      merchantNo: `19000${String(index + 1).padStart(5, '0')}`,
      merchantName: seed.name,
      merchantType: seed.type,
      status: seed.status,
      appId: `wx${bytesHex(4)}${String(index).padStart(4, '0')}`,
      subAppId: index % 3 === 0 ? `wxa${bytesHex(8).slice(0, 14)}` : null,
      subAppIdBound: index % 3 === 0,
      feeRateBp: seed.feeRateBp,
      updatedAt: isoDaysAgo(randInt(0, 20), randInt(1, 20), randInt(0, 59)),
      parentMerchantId: seed.type === 'SUB' ? 'M0004' : null,
      contactName: seed.contact,
      createdAt: isoDaysAgo(randInt(30, 300), 10, 0),
      todayAmountCents: 0,
      monthAmountCents: 0,
      stores,
    }
  })
}

/** 状态分布：多数已支付，少量进行中/已关闭，保证列表筛选有东西可点 */
const ORDER_STATUS_POOL: OrderStatus[] = [
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'REFUNDED',
  'PAYING',
  'CLOSED',
  'CREATED',
  'FAILED',
]

function buildOrders(merchants: MerchantRecord[]): OrderRecord[] {
  const orders: OrderRecord[] = []
  const enabledMerchants = merchants.filter((m) => m.status !== 'DISABLED')

  for (let i = 0; i < 268; i += 1) {
    const merchant = enabledMerchants[i % enabledMerchants.length]
    const store = merchant.stores[i % merchant.stores.length]
    const daysAgo = i < 12 ? 0 : randInt(0, 29)
    const hour = randInt(1, 15) // UTC，对应北京时间 9:00~23:00
    const createdAt = isoDaysAgo(daysAgo, hour, randInt(0, 59), randInt(0, 59))
    const status = pick(ORDER_STATUS_POOL)
    const totalCents = randInt(1, 800) * 100 + randInt(0, 99)
    const payMethod = pick(PAY_METHODS)
    const paid = status === 'PAID' || status === 'REFUNDED' || status === 'REFUNDING'
    const seq = String(i + 1).padStart(6, '0')
    const datePart = createdAt.slice(0, 10).replace(/-/g, '')
    const outTradeNo = `T${datePart}${seq}`
    const feeCents = paid ? Math.round((totalCents * merchant.feeRateBp) / 10000) : 0

    const stateLogs: OrderStateLog[] = [
      {
        id: `${outTradeNo}-1`,
        fromStatus: null,
        toStatus: 'CREATED',
        source: 'MANUAL',
        operator: pick(OPERATORS),
        remark: '创建订单',
        createdAt,
      },
    ]
    if (status !== 'CREATED') {
      stateLogs.push({
        id: `${outTradeNo}-2`,
        fromStatus: 'CREATED',
        toStatus: 'PAYING',
        source: 'SYSTEM',
        operator: 'system',
        remark: '调用统一下单获得 prepay_id',
        createdAt,
      })
    }
    if (paid) {
      stateLogs.push({
        id: `${outTradeNo}-3`,
        fromStatus: 'PAYING',
        toStatus: 'PAID',
        source: pick<StateSource>(['CALLBACK', 'QUERY']),
        operator: 'system',
        remark: '支付成功通知已验签解密',
        createdAt,
      })
    }
    if (status === 'CLOSED') {
      stateLogs.push({
        id: `${outTradeNo}-3c`,
        fromStatus: 'CREATED',
        toStatus: 'CLOSED',
        source: 'MANUAL',
        operator: pick(OPERATORS),
        remark: '用户超时未支付，人工关单',
        createdAt,
      })
    }

    orders.push({
      outTradeNo,
      transactionId: paid ? `42000${bytesHex(8).toUpperCase()}` : null,
      merchantId: merchant.id,
      merchantName: merchant.merchantName,
      storeId: store.id,
      storeName: store.name,
      status,
      payMethod,
      description: pick(DESCRIPTIONS),
      totalCents,
      paidCents: paid ? totalCents : 0,
      refundedCents: 0,
      feeCents,
      payerOpenId: payMethod === 'JSAPI' || payMethod === 'MINI_PROGRAM' ? `o${bytesHex(13)}` : null,
      createdAt,
      paidAt: paid ? createdAt : null,
      expireAt: isoDaysAgo(daysAgo, hour + 1, 0),
      closedReason: status === 'CLOSED' ? '超时未支付' : null,
      prepayId: paid ? `wx${bytesHex(10)}` : null,
      dataSource: paid
        ? [pick<StateSource>(['CALLBACK', 'QUERY']), 'RECONCILE']
        : ['MANUAL'],
      reconcileStatus: paid ? pick(['MATCHED', 'MATCHED', 'MATCHED', 'DIFF', 'PENDING']) : 'NOT_RECONCILED',
      reconcileBatchId: null,
      stateLogs,
      channelRawPayload: paid
        ? JSON.stringify(
            {
              trade_state: 'SUCCESS',
              transaction_id: `42000${bytesHex(8).toUpperCase()}`,
              out_trade_no: outTradeNo,
              total: totalCents,
              payer: { openid: `o${bytesHex(6)}****` },
              success_time: createdAt,
            },
            null,
            2,
          )
        : null,
    })
  }
  return orders
}

const REFUND_REASONS = ['用户申请退货', '商品缺货', '重复支付', '服务未履约', '协商退款', '活动价差补偿']

function buildRefunds(orders: OrderRecord[]): RefundRecord[] {
  const paidOrders = orders.filter((order) => order.status === 'PAID' || order.status === 'REFUNDED')
  const refunds: RefundRecord[] = []

  for (let i = 0; i < 96; i += 1) {
    const order = paidOrders[(i * 7) % paidOrders.length]
    if (!order) continue
    const remaining = order.totalCents - order.refundedCents
    if (remaining <= 0) continue
    const isFull = i % 4 === 0
    const amountCents = isFull ? remaining : Math.max(100, Math.floor(remaining / 2 / 100) * 100)
    const status: RefundStatus = pick([
      'SUCCESS',
      'SUCCESS',
      'SUCCESS',
      'PENDING_APPROVAL',
      'PROCESSING',
      'FAILED',
      'CLOSED',
    ])
    const outRefundNo = `R${order.outTradeNo.slice(1)}${String(i + 1).padStart(3, '0')}`
    const createdAt = order.paidAt ?? order.createdAt
    const refund: RefundRecord = {
      outRefundNo,
      outTradeNo: order.outTradeNo,
      merchantId: order.merchantId,
      merchantName: order.merchantName,
      status,
      amountCents,
      reason: pick(REFUND_REASONS),
      requiresApproval: amountCents > 500000,
      createdBy: pick(['finance01', 'operator02', 'admin']),
      approvedBy: null,
      createdAt,
      finishedAt: status === 'SUCCESS' ? createdAt : null,
    }
    if (status === 'SUCCESS') {
      order.refundedCents += amountCents
      order.status = order.refundedCents >= order.totalCents ? 'REFUNDED' : 'REFUNDING'
      order.stateLogs.push({
        id: `${order.outTradeNo}-r${i}`,
        fromStatus: 'PAID',
        toStatus: order.status,
        source: 'MANUAL',
        operator: refund.createdBy,
        remark: `退款 ${outRefundNo} 成功`,
        createdAt,
      })
    }
    if (status === 'PROCESSING' || status === 'SUCCESS') {
      refund.approvedBy = refund.requiresApproval ? pick(['finance01', 'admin']) : refund.createdBy
    }
    refunds.push(refund)
  }
  refunds.sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))
  return refunds
}

function certStatus(notAfter: string): CertStatus {
  const days = (new Date(notAfter).valueOf() - Date.now()) / 86400000
  if (days < 0) return 'EXPIRED'
  if (days < 45) return 'EXPIRING'
  return 'ACTIVE'
}

function buildCerts(merchants: MerchantRecord[]): CertRecord[] {
  const certs: CertRecord[] = []
  merchants.forEach((merchant, merchantIndex) => {
    const count = merchantIndex % 3 === 0 ? 2 : 1
    for (let i = 0; i < count; i += 1) {
      const notBefore = isoDaysAgo(200 - i * 30, 0, 0)
      const notAfter = isoDaysAgo(-(140 + i * 30), 0, 0)
      certs.push({
        id: `C${String(merchantIndex + 1).padStart(2, '0')}${i + 1}`,
        merchantId: merchant.id,
        serialNo: bytesHex(16).toUpperCase(),
        status: certStatus(notAfter),
        notBefore,
        notAfter,
        createdAt: isoDaysAgo(200 - i * 30, 3, 0),
      })
    }
  })
  // 一枚快到期、一枚已吊销，便于演示提醒与徽标
  if (certs[1]) {
    certs[1].status = 'EXPIRING'
    certs[1].notAfter = isoDaysAgo(-12, 0, 0)
  }
  if (certs[2]) {
    certs[2].status = 'REVOKED'
  }
  return certs
}

function buildPlatformCerts(): PlatformCert[] {
  return [
    {
      serialNo: '5C1A2B3D4E5F60718293A4B5C6D7E8F9',
      notBefore: isoDaysAgo(240, 0, 0),
      notAfter: isoDaysAgo(-480, 0, 0),
      status: 'ACTIVE',
      fetchedAt: isoDaysAgo(1, 4, 0),
    },
    {
      serialNo: '9F8E7D6C5B4A39281706F5E4D3C2B1A0',
      notBefore: isoDaysAgo(700, 0, 0),
      notAfter: isoDaysAgo(30, 0, 0),
      status: 'EXPIRING',
      fetchedAt: isoDaysAgo(1, 4, 0),
    },
  ]
}

const DIFF_LABELS: Record<DiffCode, { label: string; risk: boolean }> = {
  D01: { label: '长款：渠道有、本地无', risk: false },
  D02: { label: '短款：本地有、渠道无', risk: true },
  D03: { label: '金额不符', risk: true },
  D04: { label: '状态不符（本地 PAYING / 渠道 SUCCESS）', risk: false },
  D05: { label: '退款差异：本地有退款、渠道无', risk: true },
  D06: { label: '手续费不符（费率配置错）', risk: true },
  D07: { label: '重复记录：同单号多条', risk: false },
}

function buildBatchesAndDiffs(
  orders: OrderRecord[],
  merchants: MerchantRecord[],
): { batches: BatchRecord[]; diffs: DiffRecord[] } {
  const batches: BatchRecord[] = []
  const diffs: DiffRecord[] = []
  const billTypes: BillType[] = ['TRANSACTION', 'REFUND']

  for (let day = 0; day < 7; day += 1) {
    const billDate = isoDaysAgo(day, 0, 0).slice(0, 10)
    const candidates = merchants.filter((m) => m.status !== 'PENDING').slice(0, 3)
    candidates.forEach((merchant, merchantIndex) => {
      const billType = billTypes[(day + merchantIndex) % billTypes.length]
      const batchId = `B${billDate.replace(/-/g, '')}${merchant.id}`
      const dayOrders = orders.filter(
        (order) => order.merchantId === merchant.id && order.createdAt.slice(0, 10) === billDate,
      )
      const totalCount = dayOrders.length
      const totalAmountCents = dayOrders.reduce((sum, order) => sum + order.totalCents, 0)
      const diffTotal = dayOrders.length === 0 ? 0 : randInt(0, 6)

      const batchDiffs: DiffRecord[] = []
      for (let d = 0; d < diffTotal; d += 1) {
        const code = pick(Object.keys(DIFF_LABELS) as DiffCode[])
        const meta = DIFF_LABELS[code]
        const baseOrder = dayOrders[d % Math.max(dayOrders.length, 1)]
        const localAmount = baseOrder ? baseOrder.totalCents : randInt(1, 3000) * 100
        const gap = code === 'D03' ? randInt(1, 20) * 100 : code === 'D06' ? randInt(1, 40) : 0
        const status: DiffStatusCode = pick(['OPEN', 'OPEN', 'OPEN', 'HANDLING', 'RESOLVED', 'IGNORED'])
        batchDiffs.push({
          id: `${batchId}-D${d + 1}`,
          batchId,
          diffCode: code,
          diffCodeLabel: meta.label,
          outTradeNo: baseOrder ? baseOrder.outTradeNo : `T${billDate.replace(/-/g, '')}9${String(d).padStart(5, '0')}`,
          outRefundNo: code === 'D05' ? `R${billDate.replace(/-/g, '')}9${String(d).padStart(5, '0')}` : null,
          channelTxnId: `42000${bytesHex(8).toUpperCase()}`,
          localAmountCents: code === 'D01' ? null : localAmount,
          channelAmountCents: code === 'D02' ? null : localAmount + gap,
          amountGapCents: gap,
          detail:
            code === 'D03'
              ? `本地记录 ${localAmount} 分，渠道账单 ${localAmount + gap} 分，差额 ${gap} 分`
              : code === 'D06'
                ? `按 ${merchant.feeRateBp}bp 计算手续费，渠道账单多收 ${gap} 分`
                : meta.label,
          status,
          assetLossRisk: meta.risk,
        })
      }

      const resolved = batchDiffs.filter((diff) => diff.status === 'RESOLVED' || diff.status === 'IGNORED')
      const openDiffs = batchDiffs.filter((diff) => diff.status === 'OPEN' || diff.status === 'HANDLING')
      const status: ReconcileBatch['status'] =
        diffTotal === 0 ? 'MATCHED' : openDiffs.length === 0 ? 'MATCHED' : 'DIFF'

      batches.push({
        id: batchId,
        merchantId: merchant.id,
        merchantName: merchant.merchantName,
        billType,
        billDate,
        status,
        totalCount,
        totalAmountCents,
        fileHash: fakeHash(`${batchId}:${billDate}`),
        createdAt: isoDaysAgo(day, 3, 20),
        matchedCount: totalCount - batchDiffs.length + resolved.length,
        matchedAmountCents: totalAmountCents,
        diffCount: batchDiffs.length,
        assetLossRiskCount: batchDiffs.filter((diff) => diff.assetLossRisk).length,
        finishedAt: isoDaysAgo(day, 3, 26),
      })
      diffs.push(...batchDiffs)

      dayOrders.forEach((order) => {
        order.reconcileBatchId = batchId
      })
    })
  }

  // 把订单与差异关联起来（可核对性：订单详情能看到差异标记）
  const openTradeNos = new Set(diffs.filter((d) => d.status !== 'RESOLVED').map((d) => d.outTradeNo))
  orders.forEach((order) => {
    if (openTradeNos.has(order.outTradeNo)) order.reconcileStatus = 'DIFF'
    else if (order.reconcileBatchId) order.reconcileStatus = 'MATCHED'
  })

  return { batches, diffs }
}

function buildUsers(): UserItem[] {
  const seeds = [
    { username: 'admin', displayName: '超级管理员', roles: ['SUPER_ADMIN'], status: 'ACTIVE' as const },
    { username: 'finance01', displayName: '财务-张萍', roles: ['FINANCE'], status: 'ACTIVE' as const },
    { username: 'operator02', displayName: '运营-刘洋', roles: ['OPERATOR'], status: 'ACTIVE' as const },
    { username: 'auditor03', displayName: '审计-郑楠', roles: ['AUDITOR'], status: 'ACTIVE' as const },
    { username: 'demo', displayName: '演示账号', roles: ['OPERATOR'], status: 'ACTIVE' as const },
    { username: 'leaver06', displayName: '离职-孙强', roles: ['OPERATOR'], status: 'DISABLED' as const },
  ]
  return seeds.map((seed, index) => ({
    id: `U${String(index + 1).padStart(4, '0')}`,
    username: seed.username,
    displayName: seed.displayName,
    mobile: `13${randInt(100000000, 999999999)}`,
    status: seed.status,
    roles: seed.roles,
    mfaBound: index % 2 === 0,
    lastLoginAt: isoDaysAgo(randInt(0, 9), randInt(1, 12), randInt(0, 59)),
    createdAt: isoDaysAgo(randInt(60, 400), 6, 0),
  }))
}

const AUDIT_ACTIONS: Array<{
  action: string
  label: string
  resourceType: string
  resourceId: () => string
}> = [
  { action: 'AUTH_LOGIN', label: '用户登录', resourceType: 'SESSION', resourceId: () => `S-${bytesHex(4)}` },
  { action: 'ORDER_CLOSE', label: '关闭订单', resourceType: 'ORDER', resourceId: () => 'T20261206' + String(randInt(1, 268)).padStart(6, '0') },
  { action: 'REFUND_CREATE', label: '发起退款', resourceType: 'REFUND', resourceId: () => `R2026120600${randInt(1, 96)}` },
  { action: 'REFUND_APPROVE', label: '复核退款', resourceType: 'REFUND', resourceId: () => `R2026120600${randInt(1, 96)}` },
  { action: 'MERCHANT_DISABLE', label: '停用商户', resourceType: 'MERCHANT', resourceId: () => `M000${randInt(1, 8)}` },
  { action: 'MERCHANT_PATCH', label: '修改商户费率', resourceType: 'MERCHANT', resourceId: () => `M000${randInt(1, 8)}` },
  { action: 'CERT_ROTATE', label: '轮换商户证书', resourceType: 'CERT', resourceId: () => `C0${randInt(1, 8)}1` },
  { action: 'DIFF_HANDLE', label: '处理对账差异', resourceType: 'RECONCILE_DIFF', resourceId: () => `B-${bytesHex(3)}` },
  { action: 'ROLE_UPDATE', label: '修改角色权限', resourceType: 'ROLE', resourceId: () => pick(ROLE_DEFINITIONS).code },
  { action: 'USER_RESET_PASSWORD', label: '重置用户密码', resourceType: 'USER', resourceId: () => `U000${randInt(1, 6)}` },
]

function buildAuditLogs(): AuditLogItem[] {
  const logs: AuditLogItem[] = []
  let prevHash = '0'.repeat(32)
  // 关键：哈希链顺序必须与时间顺序一致，否则校验永远「断链」
  let cursorMs = Date.now() - 21 * 86400000
  for (let i = 0; i < 226; i += 1) {
    const action = pick(AUDIT_ACTIONS)
    const actorType = pick<'USER' | 'SYSTEM' | 'API'>(['USER', 'USER', 'SYSTEM', 'API'])
    const resourceId = action.resourceId()
    cursorMs += randInt(30, 120) * 60000
    const createdAt = new Date(Math.min(cursorMs, Date.now() - 60000)).toISOString()
    const hash = fakeHash(`${prevHash}|${action.action}|${resourceId}|${createdAt}`)
    logs.push({
      id: `A${String(i + 1).padStart(5, '0')}`,
      traceId: bytesHex(16),
      actorType,
      actorId: actorType === 'USER' ? pick(['U0001', 'U0002', 'U0003']) : actorType.toLowerCase(),
      actorName: actorType === 'USER' ? pick(['超级管理员', '财务-张萍', '运营-刘洋']) : '系统任务',
      action: action.action,
      actionLabel: action.label,
      resourceType: action.resourceType,
      resourceId,
      before: action.action === 'MERCHANT_PATCH' ? '{"feeRateBp":55}' : null,
      after: action.action === 'MERCHANT_PATCH' ? '{"feeRateBp":60}' : null,
      ip: `10.20.${randInt(0, 255)}.${randInt(1, 254)}`,
      createdAt,
      hash,
      prevHash,
    })
    prevHash = hash
  }
  logs.sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))
  return logs
}

/* ------------------------------------------------------------------ */
/* 单例                                                                */
/* ------------------------------------------------------------------ */

let cachedDb: MockDb | null = null

export function getDb(): MockDb {
  if (cachedDb) return cachedDb
  const merchants = buildMerchants()
  const orders = buildOrders(merchants)
  const refunds = buildRefunds(orders)
  const certs = buildCerts(merchants)
  const platformCerts = buildPlatformCerts()
  const { batches, diffs } = buildBatchesAndDiffs(orders, merchants)

  // 商户的今日/本月交易额由订单派生，保证和看板、报表一致
  const today = new Date().toISOString().slice(0, 10)
  const month = today.slice(0, 7)
  merchants.forEach((merchant) => {
    const paid = orders.filter(
      (order) => order.merchantId === merchant.id && (order.status === 'PAID' || order.status === 'REFUNDED'),
    )
    merchant.todayAmountCents = paid
      .filter((order) => (order.paidAt ?? '').slice(0, 10) === today)
      .reduce((sum, order) => sum + order.paidCents, 0)
    merchant.monthAmountCents = paid
      .filter((order) => (order.paidAt ?? '').slice(0, 7) === month)
      .reduce((sum, order) => sum + order.paidCents, 0)
  })

  cachedDb = {
    merchants,
    orders,
    refunds,
    certs,
    platformCerts,
    batches,
    diffs,
    users: buildUsers(),
    permissions: PERMISSION_CATALOG,
    roles: ROLE_DEFINITIONS.map((role) => ({ ...role })),
    auditLogs: buildAuditLogs(),
  }
  return cachedDb
}

/** 测试用：丢弃缓存重新生成 */
export function resetDb(): void {
  cachedDb = null
}
