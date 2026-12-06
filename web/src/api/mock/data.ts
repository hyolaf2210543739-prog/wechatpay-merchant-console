/**
 * Mock 数据库：固定种子生成可复现的中文假数据。
 *
 * 设计原则（保持既有设计）：
 * 订单 / 退款 / 对账差异 / 看板 / 报表**共用同一份订单集合**，
 * 所以看板交易额、日报净入账、对账批次总额彼此能对上；报表口径
 * （净入账 = 实收 − 手续费、实收 = 交易 − 退款）在聚合时只有一处实现。
 *
 * 字段名严格对齐后端 record（OrderView / RefundView / MerchantView / …）。
 */
import type {
  AuditView,
  BatchStatus,
  BatchView,
  BillType,
  CertStatus,
  CertView,
  DiffCode,
  DiffStatus,
  MerchantStatus,
  MerchantType,
  OrderEvent,
  OrderSource,
  OrderStateLogView,
  OrderStatus,
  PayMethod,
  PermissionView,
  PlatformCertView,
  ReconcileDiffView,
  RefundStatus,
  RefundView,
  RoleView,
  StoreStatus,
  UserView,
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

function isoDaysAgo(days: number, hour: number, minute: number, second = 0): string {
  const now = new Date()
  const d = new Date(
    Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate() - days, hour, minute, second),
  )
  return d.toISOString()
}

/* ------------------------------------------------------------------ */
/* 权限点与角色（逐字对齐 V2__seed_rbac.sql）                          */
/* ------------------------------------------------------------------ */

export const PERMISSION_CATALOG: PermissionView[] = [
  { code: 'order:read', label: '订单查看' },
  { code: 'order:fix', label: '订单人工处置' },
  { code: 'refund:create', label: '发起退款' },
  { code: 'refund:approve', label: '退款复核' },
  { code: 'merchant:read', label: '商户查看' },
  { code: 'merchant:manage', label: '商户维护' },
  { code: 'cert:manage', label: '证书管理' },
  { code: 'reconcile:read', label: '对账查看' },
  { code: 'reconcile:handle', label: '对账差异处理' },
  { code: 'report:read', label: '报表查看' },
  { code: 'data:export', label: '数据导出' },
  { code: 'user:manage', label: '用户管理' },
  { code: 'role:manage', label: '角色与权限管理' },
  { code: 'audit:read', label: '审计日志查看' },
  { code: 'config:manage', label: '系统配置' },
]

const ALL_PERMISSIONS = PERMISSION_CATALOG.map((item) => item.code)

export const ROLE_DEFINITIONS: RoleView[] = [
  {
    code: 'SUPER_ADMIN',
    name: '超级管理员',
    description: '全部功能权限，数据范围全公司',
    permissions: ALL_PERMISSIONS,
    dataScopeType: 'ALL',
  },
  {
    code: 'FINANCE',
    name: '财务',
    description: '退款发起与复核、对账差异处理；数据范围需显式授权',
    permissions: [
      'order:read',
      'refund:create',
      'refund:approve',
      'merchant:read',
      'reconcile:read',
      'reconcile:handle',
      'report:read',
      'data:export',
      'audit:read',
    ],
    dataScopeType: 'MERCHANT',
  },
  {
    code: 'OPERATOR',
    name: '运营',
    description: '订单查看与人工处置；数据范围需显式授权',
    permissions: ['order:read', 'order:fix', 'refund:create', 'merchant:read', 'report:read'],
    dataScopeType: 'MERCHANT',
  },
  {
    code: 'AUDITOR',
    name: '审计',
    description: '只读：审计日志、对账、报表、导出；数据范围全公司',
    permissions: ['order:read', 'merchant:read', 'reconcile:read', 'report:read', 'audit:read', 'data:export'],
    dataScopeType: 'ALL',
  },
]

/* ------------------------------------------------------------------ */
/* 实体                                                                */
/* ------------------------------------------------------------------ */

/** 门店聚合（对齐后端 StoreView；mock 里也用于订单归属） */
export interface StoreRecord {
  id: number
  merchantId: number
  storeCode: string
  storeName: string
  status: StoreStatus
  version: number
  createdAt: string
  updatedAt: string
}

export interface MerchantRecord {
  id: number
  merchantNo: string
  merchantName: string
  merchantType: MerchantType
  status: MerchantStatus
  parentMerchantId: number | null
  appId: string | null
  subAppId: string | null
  subAppIdBound: boolean
  feeRateBp: number
  contactName: string | null
  disabledReason: string | null
  createdAt: string
  updatedAt: string
  stores: StoreRecord[]
  apiV3KeyConfigured: boolean
  appSecretConfigured: boolean
}

export interface OrderRecord {
  id: number
  outTradeNo: string
  merchantId: number
  storeId: number | null
  appId: string | null
  subAppId: string | null
  channel: string
  payMethod: PayMethod
  amountCents: number
  paidAmountCents: number
  refundedAmountCents: number
  feeAmountCents: number
  feeRateBp: number
  status: OrderStatus
  transactionId: string | null
  description: string | null
  payerOpenId: string | null
  createdAt: string
  expireAt: string | null
  paidAt: string | null
  closedAt: string | null
  closeReason: string | null
  stateLogs: OrderStateLogView[]
}

export interface CertRecord extends CertView {
  merchantId: number
}

export interface BatchRecord
  extends Omit<BatchView, 'fileHash' | 'failureReason' | 'finishedAt'> {
  fileHash: string
  failureReason: string | null
  finishedAt: string | null
  fileName: string
  storagePath: string
}

export interface DiffRecord extends ReconcileDiffView {
  batchId: number
}

export interface UserRecord extends UserView {
  password: string
  dataScopeMerchantIds: number[]
  dataScopeStoreIds: number[]
}

export interface MockDb {
  merchants: MerchantRecord[]
  /** 与 merchants[].stores 是同一批对象引用，便于 /stores 直接按 merchantId 过滤 */
  stores: StoreRecord[]
  orders: OrderRecord[]
  refunds: RefundView[]
  certs: CertRecord[]
  platformCerts: PlatformCertView[]
  batches: BatchRecord[]
  diffs: DiffRecord[]
  users: UserRecord[]
  roles: RoleView[]
  permissions: PermissionView[]
  auditLogs: AuditView[]
}

/* ------------------------------------------------------------------ */
/* 生成：商户                                                          */
/* ------------------------------------------------------------------ */

const MERCHANT_SEEDS: Array<{
  name: string
  type: MerchantType
  feeRateBp: number
  contact: string
  stores: string[]
  status: MerchantStatus
}> = [
  { name: '望京小腰餐饮管理有限公司', type: 'SUB_MERCHANT', feeRateBp: 60, contact: '王磊', stores: ['望京SOHO店', '中关村店'], status: 'ACTIVE' },
  { name: '老王炭火烧烤（连锁）', type: 'SUB_MERCHANT', feeRateBp: 60, contact: '王建国', stores: ['三里屯店'], status: 'ACTIVE' },
  { name: '鲜果时光生鲜超市', type: 'NORMAL', feeRateBp: 38, contact: '李婷', stores: ['五道口店', '回龙观店'], status: 'ACTIVE' },
  { name: '星火咖啡（中国）有限公司', type: 'SERVICE_PROVIDER', feeRateBp: 35, contact: '陈晓', stores: ['国贸店', '金融街店'], status: 'ACTIVE' },
  { name: '康体健身工作室', type: 'SUB_MERCHANT', feeRateBp: 55, contact: '赵敏', stores: ['朝阳门店'], status: 'ACTIVE' },
  { name: '优品便利连锁', type: 'NORMAL', feeRateBp: 45, contact: '孙浩', stores: ['西二旗店'], status: 'DISABLED' },
  { name: '花young花艺工作室', type: 'SUB_MERCHANT', feeRateBp: 60, contact: '周琳', stores: ['建外SOHO店'], status: 'ACTIVE' },
  { name: '轻食沙拉吧', type: 'NORMAL', feeRateBp: 60, contact: '吴凡', stores: ['亦庄店'], status: 'PENDING' },
]

const DESCRIPTIONS = ['堂食消费', '外卖订单', '会员储值', '套餐购买', '门店自提', '月卡续费', '生鲜配送', '咖啡饮品']
const PAY_METHODS: PayMethod[] = ['JSAPI', 'NATIVE', 'H5', 'APP']

const ORDER_SOURCE_LABELS: Record<OrderSource, string> = {
  CALLBACK: '回调',
  QUERY: '主动查单',
  MANUAL: '人工',
  RECONCILE: '对账',
}

function buildMerchants(): MerchantRecord[] {
  return MERCHANT_SEEDS.map((seed, index) => {
    const id = index + 1
    const stores: StoreRecord[] = seed.stores.map((storeName, storeIndex) => {
      const createdAt = isoDaysAgo(randInt(20, 200), 2, 0)
      return {
        id: id * 10 + storeIndex + 1,
        merchantId: id,
        storeCode: `STORE${String(id).padStart(2, '0')}${String(storeIndex + 1).padStart(2, '0')}`,
        storeName,
        // 让「已停用商户」下的门店也有一条停用的，便于演示 includeDisabled
        status: seed.status === 'DISABLED' && storeIndex === 0 ? 'DISABLED' : 'ACTIVE',
        version: 1,
        createdAt,
        updatedAt: createdAt,
      }
    })
    return {
      id,
      merchantNo: `19000${String(id).padStart(5, '0')}`,
      merchantName: seed.name,
      merchantType: seed.type,
      status: seed.status,
      parentMerchantId: seed.type === 'SUB_MERCHANT' ? 4 : null,
      appId: `wx${bytesHex(4)}${String(index).padStart(4, '0')}`,
      subAppId: index % 3 === 0 ? `wx${bytesHex(8).slice(0, 16)}` : null,
      subAppIdBound: index % 3 === 0,
      feeRateBp: seed.feeRateBp,
      contactName: seed.contact,
      disabledReason: seed.status === 'DISABLED' ? '经营异常，暂停收款' : null,
      createdAt: isoDaysAgo(randInt(30, 300), 10, 0),
      updatedAt: isoDaysAgo(randInt(0, 20), randInt(1, 20), randInt(0, 59)),
      stores,
      apiV3KeyConfigured: index % 4 !== 3,
      appSecretConfigured: index % 3 !== 2,
    }
  })
}

/* ------------------------------------------------------------------ */
/* 生成：订单                                                          */
/* ------------------------------------------------------------------ */

/** 状态分布：多数已支付，少量进行中/异常，保证筛选有东西可点 */
const ORDER_STATUS_POOL: OrderStatus[] = [
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'PAID',
  'REFUNDED',
  'PARTIAL_REFUNDED',
  'REFUNDING',
  'PAYING',
  'CLOSED',
  'CREATED',
  'PAY_FAILED',
]

function paidLike(status: OrderStatus): boolean {
  return status === 'PAID' || status === 'REFUNDING' || status === 'PARTIAL_REFUNDED' || status === 'REFUNDED'
}

function transition(
  from: OrderStatus | null,
  to: OrderStatus,
  event: OrderEvent,
  source: OrderSource,
  detail: string,
  occurredAt: string,
): OrderStateLogView {
  return { fromStatus: from, toStatus: to, event, source, sourceLabel: ORDER_SOURCE_LABELS[source], detail, occurredAt }
}

function buildOrders(merchants: MerchantRecord[]): OrderRecord[] {
  const orders: OrderRecord[] = []
  const activeMerchants = merchants.filter((m) => m.status === 'ACTIVE')

  for (let i = 0; i < 268; i += 1) {
    const merchant = activeMerchants[i % activeMerchants.length]
    const store = merchant.stores[i % merchant.stores.length]
    const daysAgo = i < 12 ? 0 : randInt(0, 29)
    const hour = randInt(1, 15) // UTC，对应北京时间 9:00~23:00
    const createdAt = isoDaysAgo(daysAgo, hour, randInt(0, 59), randInt(0, 59))
    const status = pick(ORDER_STATUS_POOL)
    const amountCents = randInt(1, 800) * 100 + randInt(0, 99)
    const payMethod = pick(PAY_METHODS)
    const paid = paidLike(status)
    const seq = String(i + 1).padStart(6, '0')
    const datePart = createdAt.slice(0, 10).replace(/-/g, '')
    const outTradeNo = `T${datePart}${seq}`
    const feeAmountCents = paid ? Math.round((amountCents * merchant.feeRateBp) / 10000) : 0

    const stateLogs: OrderStateLogView[] = [
      transition(null, 'CREATED', 'PREPAY_CREATED', 'MANUAL', '后台创建订单', createdAt),
    ]
    if (status !== 'CREATED') {
      stateLogs.push(transition('CREATED', 'PAYING', 'PREPAY_CREATED', 'MANUAL', '调用统一下单取得 prepay_id', createdAt))
    }
    if (paid) {
      stateLogs.push(
        transition('PAYING', 'PAID', 'PAY_SUCCEEDED', pick<OrderSource>(['CALLBACK', 'QUERY']), '支付结果已验签解密', createdAt),
      )
    }
    if (status === 'PAY_FAILED') {
      stateLogs.push(transition('PAYING', 'PAY_FAILED', 'PAY_FAILED', 'CALLBACK', '渠道返回支付失败', createdAt))
    }
    if (status === 'CLOSED') {
      stateLogs.push(transition('CREATED', 'CLOSED', 'ORDER_CLOSED', 'MANUAL', '用户超时未支付，人工关单', createdAt))
    }

    orders.push({
      id: i + 1,
      outTradeNo,
      merchantId: merchant.id,
      storeId: store?.id ?? null,
      appId: merchant.appId,
      subAppId: merchant.subAppId,
      channel: 'WECHAT',
      payMethod,
      amountCents,
      paidAmountCents: paid ? amountCents : 0,
      refundedAmountCents: 0,
      feeAmountCents,
      feeRateBp: merchant.feeRateBp,
      status,
      transactionId: paid ? `42000${bytesHex(8).toUpperCase()}` : null,
      description: pick(DESCRIPTIONS),
      payerOpenId: payMethod === 'JSAPI' ? `o${bytesHex(13)}` : null,
      createdAt,
      expireAt: isoDaysAgo(daysAgo, hour + 1, 0),
      paidAt: paid ? createdAt : null,
      closedAt: status === 'CLOSED' ? createdAt : null,
      closeReason: status === 'CLOSED' ? '超时未支付' : null,
      stateLogs,
    })
  }
  return orders
}

/* ------------------------------------------------------------------ */
/* 生成：退款                                                          */
/* ------------------------------------------------------------------ */

const REFUND_REASONS = ['用户申请退货', '商品缺货', '重复支付', '服务未履约', '协商退款', '活动价差补偿']

function buildRefunds(orders: OrderRecord[]): RefundView[] {
  const paidOrders = orders.filter((order) => paidLike(order.status))
  const refunds: RefundView[] = []

  for (let i = 0; i < 96; i += 1) {
    const order = paidOrders[(i * 7) % paidOrders.length]
    if (!order) continue
    const remaining = order.amountCents - order.refundedAmountCents
    if (remaining <= 0) continue
    const isFull = i % 4 === 0
    const amountCents = isFull ? remaining : Math.max(100, Math.floor(remaining / 2 / 100) * 100)
    const status = pick<RefundStatus>(['SUCCESS', 'SUCCESS', 'SUCCESS', 'CREATED', 'PROCESSING', 'FAILED'])

    const createdAt = order.paidAt ?? order.createdAt
    const refund: RefundView = {
      id: i + 1,
      outRefundNo: `R${order.outTradeNo.slice(1)}${String(i + 1).padStart(3, '0')}`,
      outTradeNo: order.outTradeNo,
      amountCents,
      status,
      channelRefundId: status === 'SUCCESS' ? `50300${bytesHex(8).toUpperCase()}` : null,
      reason: pick(REFUND_REASONS),
      operatorId: pick(['U1', 'U2', 'U3']),
      requiresApproval: amountCents > 500000,
      approvedBy: null,
      approvedAt: null,
      failureCode: status === 'FAILED' ? 'NOT_ENOUGH' : null,
      createdAt,
      finishedAt: status === 'SUCCESS' || status === 'FAILED' ? createdAt : null,
    }

    if (refund.requiresApproval && status !== 'FAILED') {
      refund.approvedBy = pick(['U1', 'U2'])
      refund.approvedAt = createdAt
    }
    if (status === 'SUCCESS') {
      order.refundedAmountCents += amountCents
      order.status =
        order.refundedAmountCents >= order.amountCents ? 'REFUNDED' : 'PARTIAL_REFUNDED'
      order.stateLogs.push(
        transition(
          'PAID',
          order.status,
          'REFUND_SUCCEEDED',
          'MANUAL',
          `退款 ${refund.outRefundNo} 成功`,
          createdAt,
        ),
      )
    }
    refunds.push(refund)
  }
  refunds.sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1))
  return refunds
}

/* ------------------------------------------------------------------ */
/* 生成：证书                                                          */
/* ------------------------------------------------------------------ */

function certStatusOf(notAfter: string): CertStatus {
  return new Date(notAfter).valueOf() < Date.now() ? 'EXPIRED' : 'ACTIVE'
}

function buildCerts(merchants: MerchantRecord[]): CertRecord[] {
  const certs: CertRecord[] = []
  let id = 1
  merchants.forEach((merchant, merchantIndex) => {
    const count = merchantIndex % 3 === 0 ? 2 : 1
    for (let i = 0; i < count; i += 1) {
      const notBefore = isoDaysAgo(200 - i * 30, 0, 0)
      const notAfter = isoDaysAgo(-(140 + i * 30), 0, 0)
      certs.push({
        id: id++,
        merchantId: merchant.id,
        serialNo: bytesHex(16).toUpperCase(),
        status: certStatusOf(notAfter),
        notBefore,
        notAfter,
        createdAt: isoDaysAgo(200 - i * 30, 3, 0),
        retiredAt: null,
      })
    }
  })
  // 一张已过期、一张处于轮换并存期、一张已下线，便于演示各种状态
  if (certs[0]) {
    certs[0].notAfter = isoDaysAgo(5, 0, 0)
    certs[0].status = 'EXPIRED'
  }
  if (certs[1]) {
    certs[1].status = 'ROTATING'
    certs[1].notAfter = isoDaysAgo(-12, 0, 0)
  }
  if (certs[2]) {
    certs[2].status = 'RETIRED'
    certs[2].retiredAt = isoDaysAgo(3, 0, 0)
  }
  return certs
}

function buildPlatformCerts(): PlatformCertView[] {
  return [
    {
      serialNo: '5C1A2B3D4E5F60718293A4B5C6D7E8F9',
      notBefore: isoDaysAgo(240, 0, 0),
      notAfter: isoDaysAgo(-480, 0, 0),
      usable: true,
    },
    {
      serialNo: '9F8E7D6C5B4A39281706F5E4D3C2B1A0',
      notBefore: isoDaysAgo(700, 0, 0),
      notAfter: isoDaysAgo(30, 0, 0),
      usable: false,
    },
  ]
}

/* ------------------------------------------------------------------ */
/* 生成：对账批次与差异                                                */
/* ------------------------------------------------------------------ */

const DIFF_LABELS: Record<DiffCode, { label: string; risk: boolean; autoFixable: boolean }> = {
  D01: { label: '长款', risk: false, autoFixable: true },
  D02: { label: '短款', risk: true, autoFixable: false },
  D03: { label: '金额不符', risk: true, autoFixable: false },
  D04: { label: '状态不符', risk: false, autoFixable: true },
  D05: { label: '退款差异', risk: true, autoFixable: false },
  D06: { label: '手续费不符', risk: true, autoFixable: false },
  D07: { label: '重复记录', risk: false, autoFixable: true },
}

function buildBatchesAndDiffs(
  orders: OrderRecord[],
  merchants: MerchantRecord[],
): { batches: BatchRecord[]; diffs: DiffRecord[] } {
  const batches: BatchRecord[] = []
  const diffs: DiffRecord[] = []
  const billTypes: BillType[] = ['TRADE', 'REFUND', 'FUND']
  let batchId = 1
  let diffId = 1

  for (let day = 0; day < 7; day += 1) {
    const billDate = isoDaysAgo(day, 0, 0).slice(0, 10)
    const candidates = merchants.filter((m) => m.status !== 'PENDING').slice(0, 3)
    candidates.forEach((merchant, merchantIndex) => {
      const billType = billTypes[(day + merchantIndex) % billTypes.length]
      const dayOrders = orders.filter(
        (order) => order.merchantId === merchant.id && order.createdAt.slice(0, 10) === billDate,
      )
      const totalCount = dayOrders.length
      const totalAmountCents = dayOrders.reduce((sum, order) => sum + order.amountCents, 0)
      const diffTotal = dayOrders.length === 0 ? 0 : randInt(0, 6)
      const currentBatchId = batchId++

      for (let d = 0; d < diffTotal; d += 1) {
        const code = pick(Object.keys(DIFF_LABELS) as DiffCode[])
        const meta = DIFF_LABELS[code]
        const baseOrder = dayOrders[d % Math.max(dayOrders.length, 1)]
        const localAmount = baseOrder ? baseOrder.amountCents : randInt(1, 3000) * 100
        const gap = code === 'D03' ? randInt(1, 20) * 100 : code === 'D06' ? randInt(1, 40) : 0
        const status: DiffStatus = pick<DiffStatus>(['OPEN', 'OPEN', 'OPEN', 'OPEN', 'HANDLED', 'IGNORED'])
        const handled = status !== 'OPEN'
        diffs.push({
          id: diffId++,
          batchId: currentBatchId,
          diffCode: code,
          diffCodeLabel: meta.label,
          outTradeNo: baseOrder
            ? baseOrder.outTradeNo
            : `T${billDate.replace(/-/g, '')}9${String(d).padStart(5, '0')}`,
          outRefundNo: code === 'D05' ? `R${billDate.replace(/-/g, '')}9${String(d).padStart(5, '0')}` : null,
          channelTxnId: `42000${bytesHex(8).toUpperCase()}`,
          localAmountCents: localAmount,
          channelAmountCents: localAmount + gap,
          amountGapCents: gap,
          detail:
            code === 'D03'
              ? `本地记录 ${localAmount} 分，渠道账单 ${localAmount + gap} 分，差额 ${gap} 分`
              : code === 'D06'
                ? `按 ${merchant.feeRateBp}bp 计算手续费，渠道账单多收 ${gap} 分`
                : `${meta.label}：${DIFF_DESCRIPTIONS[code]}`,
          status,
          assetLossRisk: meta.risk,
          autoFixable: meta.autoFixable,
          handledBy: handled ? 'admin' : null,
          handlingAction: handled ? (status === 'IGNORED' ? 'IGNORE' : 'FREEZE') : null,
          handledNote: handled ? '已核对渠道账单，留待财务复核' : null,
        })
      }

      const batchDiffs = diffs.filter((diff) => diff.batchId === currentBatchId)
      const openDiffs = batchDiffs.filter((diff) => diff.status === 'OPEN')
      const status: BatchStatus =
        diffTotal === 0 || openDiffs.length === 0 ? 'SUCCESS' : 'DIFF'

      batches.push({
        id: currentBatchId,
        merchantId: merchant.id,
        billType,
        billDate,
        status,
        totalCount,
        totalAmountCents,
        fileHash: fakeHash(`${currentBatchId}:${billDate}`),
        failureReason: null,
        createdAt: isoDaysAgo(day, 3, 20),
        finishedAt: isoDaysAgo(day, 3, 26),
        fileName: `${billType}_${billDate}_${merchant.merchantNo}.csv`,
        storagePath: `/data/bills/${billDate}/${merchant.merchantNo}.csv.gz`,
      })
    })
  }

  return { batches, diffs }
}

const DIFF_DESCRIPTIONS: Record<DiffCode, string> = {
  D01: '渠道有记录、本地无订单',
  D02: '本地有订单、渠道无记录',
  D03: '本地与渠道金额不一致',
  D04: '本地状态与渠道状态不一致',
  D05: '本地退款单在渠道账单中不存在',
  D06: '手续费与费率表不一致',
  D07: '同一单号出现多条记录',
}

/* ------------------------------------------------------------------ */
/* 生成：用户                                                          */
/* ------------------------------------------------------------------ */

function permissionsOf(roles: string[], roleTable: RoleView[]): string[] {
  const set = new Set<string>()
  roles.forEach((code) => {
    roleTable.find((role) => role.code === code)?.permissions.forEach((p) => set.add(p))
  })
  return Array.from(set)
}

function buildUsers(roleTable: RoleView[]): UserRecord[] {
  const seeds: Array<{
    username: string
    displayName: string
    password: string
    roles: string[]
    status: string
    mfaEnabled: boolean
    mustChangePassword: boolean
    merchantIds?: number[]
  }> = [
    {
      username: 'admin',
      displayName: '超级管理员',
      password: 'demo123456',
      roles: ['SUPER_ADMIN'],
      status: 'ACTIVE',
      mfaEnabled: true,
      mustChangePassword: false,
    },
    {
      username: 'finance01',
      displayName: '财务-张萍',
      password: 'demo123456',
      roles: ['FINANCE'],
      status: 'ACTIVE',
      mfaEnabled: false,
      mustChangePassword: false,
      merchantIds: [1, 2, 3],
    },
    {
      username: 'operator02',
      displayName: '运营-刘洋',
      password: 'demo123456',
      roles: ['OPERATOR'],
      status: 'ACTIVE',
      mfaEnabled: false,
      mustChangePassword: false,
      merchantIds: [1, 2],
    },
    {
      username: 'auditor03',
      displayName: '审计-郑楠',
      password: 'demo123456',
      roles: ['AUDITOR'],
      status: 'ACTIVE',
      mfaEnabled: true,
      mustChangePassword: false,
    },
    {
      username: 'demo',
      displayName: '演示账号',
      password: 'demo123456',
      roles: ['OPERATOR'],
      status: 'ACTIVE',
      mfaEnabled: false,
      mustChangePassword: false,
      merchantIds: [1, 2],
    },
    {
      username: 'newbie',
      displayName: '新人-孙强',
      password: 'demo123456',
      roles: ['OPERATOR'],
      status: 'ACTIVE',
      mfaEnabled: false,
      mustChangePassword: true,
      merchantIds: [1],
    },
    {
      username: 'leaver06',
      displayName: '离职-周涛',
      password: 'demo123456',
      roles: ['OPERATOR'],
      status: 'DISABLED',
      mfaEnabled: false,
      mustChangePassword: false,
    },
  ]

  return seeds.map((seed, index) => {
    const roleScope = roleTable.find((role) => role.code === seed.roles[0])?.dataScopeType ?? 'ALL'
    return {
      id: index + 1,
      username: seed.username,
      displayName: seed.displayName,
      status: seed.status,
      mfaEnabled: seed.mfaEnabled,
      roles: [...seed.roles],
      permissions: permissionsOf(seed.roles, roleTable),
      dataScopeType: roleScope,
      mustChangePassword: seed.mustChangePassword,
      lastLoginAt: isoDaysAgo(randInt(0, 9), randInt(1, 12), randInt(0, 59)),
      password: seed.password,
      dataScopeMerchantIds: seed.merchantIds ?? [],
      dataScopeStoreIds: [],
    }
  })
}

/* ------------------------------------------------------------------ */
/* 生成：审计日志（哈希链）                                            */
/* ------------------------------------------------------------------ */

const AUDIT_ACTIONS: Array<{ action: string; resourceType: string; resourceId: () => string }> = [
  { action: 'AUTH_LOGIN', resourceType: 'SESSION', resourceId: () => `S-${bytesHex(4)}` },
  {
    action: 'ORDER_CLOSE',
    resourceType: 'ORDER',
    resourceId: () => `T20261206${String(randInt(1, 268)).padStart(6, '0')}`,
  },
  { action: 'REFUND_CREATE', resourceType: 'REFUND', resourceId: () => `R20261206${String(randInt(1, 96)).padStart(5, '0')}` },
  { action: 'REFUND_APPROVE', resourceType: 'REFUND', resourceId: () => `R20261206${String(randInt(1, 96)).padStart(5, '0')}` },
  { action: 'MERCHANT_DISABLE', resourceType: 'MERCHANT', resourceId: () => String(randInt(1, 8)) },
  { action: 'MERCHANT_UPDATE', resourceType: 'MERCHANT', resourceId: () => String(randInt(1, 8)) },
  { action: 'CERT_IMPORT', resourceType: 'CERT', resourceId: () => String(randInt(1, 12)) },
  { action: 'RECONCILE_DIFF_HANDLE', resourceType: 'RECONCILE_DIFF', resourceId: () => `B-${bytesHex(3)}` },
  { action: 'ROLE_PERMISSION_REPLACE', resourceType: 'ROLE', resourceId: () => pick(ROLE_DEFINITIONS).code },
  { action: 'USER_PASSWORD_RESET', resourceType: 'USER', resourceId: () => String(randInt(1, 7)) },
  { action: 'SECRET_UPDATE', resourceType: 'MERCHANT_SECRET', resourceId: () => String(randInt(1, 8)) },
]

function buildAuditLogs(): AuditView[] {
  const logs: AuditView[] = []
  let prevHash = '0'.repeat(32)
  // 关键：哈希链顺序必须与时间顺序一致，否则校验永远「断链」
  let cursorMs = Date.now() - 21 * 86400000
  for (let i = 0; i < 226; i += 1) {
    const action = pick(AUDIT_ACTIONS)
    const actorType = pick<string>(['USER', 'USER', 'SYSTEM', 'API'])
    const resourceId = action.resourceId()
    cursorMs += randInt(30, 120) * 60000
    const createdAt = new Date(Math.min(cursorMs, Date.now() - 60000)).toISOString()
    const hash = fakeHash(`${prevHash}|${action.action}|${resourceId}|${createdAt}`)
    logs.push({
      id: i + 1,
      traceId: bytesHex(16),
      actorType,
      actorId: actorType === 'USER' ? pick(['1', '2', '3']) : actorType.toLowerCase(),
      action: action.action,
      resourceType: action.resourceType,
      resourceId,
      ip: `10.20.${randInt(0, 255)}.${randInt(1, 254)}`,
      result: rand() > 0.04 ? 'SUCCESS' : 'FAILED',
      createdAt,
      prevHash,
      hash,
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
  const roles = ROLE_DEFINITIONS.map((role) => ({ ...role, permissions: [...role.permissions] }))

  cachedDb = {
    merchants,
    // 与 merchants[].stores 共享同一批对象引用，改名/停用后两边同时生效
    stores: merchants.flatMap((merchant) => merchant.stores),
    orders,
    refunds,
    certs,
    platformCerts,
    batches,
    diffs,
    users: buildUsers(roles),
    roles,
    permissions: PERMISSION_CATALOG,
    auditLogs: buildAuditLogs(),
  }
  return cachedDb
}

/** 测试用：丢弃缓存重新生成 */
export function resetDb(): void {
  cachedDb = null
}

export { paidLike, permissionsOf, DIFF_LABELS }
