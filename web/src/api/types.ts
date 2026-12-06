/**
 * 后端接口契约类型（严格对应《企划书》第 8 节与后端 api.md）。
 *
 * 约定：
 * - 金额字段一律「分」（整数，number），字段名以 Cents 结尾；
 * - 时间字段一律 ISO-8601 UTC 字符串，展示时转 Asia/Shanghai；
 * - 分页一律游标分页 { items, nextCursor }。
 */

/** 统一响应包装 */
export interface ApiEnvelope<T> {
  code: number
  message: string
  data: T
  trace_id: string
}

/** 游标分页结果 */
export interface CursorPage<T> {
  items: T[]
  nextCursor: string | null
}

/** 游标分页查询参数 */
export interface CursorQuery {
  cursor?: string | null
  limit?: number
}

/** 日期区间查询参数（值为 "YYYY-MM-DD"，由前端转 ISO） */
export interface DateRangeQuery {
  from?: string
  to?: string
}

/* ------------------------------------------------------------------ */
/* 认证                                                                */
/* ------------------------------------------------------------------ */

export interface LoginPayload {
  username: string
  password: string
}

export interface LoginResult {
  requiresMfa: boolean
  challengeToken: string | null
  accessToken: string | null
  refreshToken: string | null
  expiresIn: number | null
}

export interface TokenPair {
  accessToken: string
  refreshToken: string
  expiresIn: number
}

export interface MfaVerifyPayload {
  challengeToken: string
  code: string
}

export interface MfaBindResult {
  secretBase32: string
  otpauthUri: string
}

/** 数据权限范围 */
export interface DataScope {
  type: 'ALL' | 'MERCHANT' | 'STORE' | 'SELF'
  merchantIds: string[]
  storeIds: string[]
}

export interface CurrentUser {
  userId: string
  username: string
  displayName: string
  roles: string[]
  permissions: string[]
  dataScope: DataScope
}

export interface ChangePasswordPayload {
  oldPassword: string
  newPassword: string
}

/* ------------------------------------------------------------------ */
/* 商户与证书                                                          */
/* ------------------------------------------------------------------ */

export type MerchantStatus = 'ENABLED' | 'DISABLED' | 'PENDING'
export type MerchantType = 'DIRECT' | 'SUB' | 'SERVICE_PROVIDER'

export interface Merchant {
  id: string
  merchantNo: string
  merchantName: string
  merchantType: MerchantType
  status: MerchantStatus
  appId: string | null
  subAppId: string | null
  subAppIdBound: boolean
  feeRateBp: number
  updatedAt: string
}

export interface MerchantDetail extends Merchant {
  parentMerchantId: string | null
  contactName: string | null
  createdAt: string
  certCount: number
  todayAmountCents: number
  monthAmountCents: number
}

export interface MerchantCreatePayload {
  merchantNo: string
  merchantName: string
  merchantType: MerchantType
  parentMerchantId?: string
  appId?: string
  feeRateBp: number
  contactName?: string
}

export interface MerchantPatchPayload {
  feeRateBp?: number
  contactName?: string
}

export type CertStatus = 'ACTIVE' | 'EXPIRING' | 'EXPIRED' | 'REVOKED'

export interface MerchantCert {
  id: string
  serialNo: string
  status: CertStatus
  notBefore: string
  notAfter: string
  createdAt: string
}

export interface MerchantCertCreatePayload {
  serialNo: string
  privateKeyPem: string
  notBefore: string
  notAfter: string
}

export interface PlatformCert {
  serialNo: string
  notBefore: string
  notAfter: string
  status: CertStatus
  fetchedAt: string
}

/* ------------------------------------------------------------------ */
/* 订单                                                                */
/* ------------------------------------------------------------------ */

export type OrderStatus =
  | 'CREATED'
  | 'PAYING'
  | 'PAID'
  | 'CLOSED'
  | 'REFUNDING'
  | 'REFUNDED'
  | 'FAILED'

export type PayMethod = 'JSAPI' | 'NATIVE' | 'H5' | 'APP' | 'MINI_PROGRAM'

/** 状态来源：数据可核对性的关键字段（企划书 13.6） */
export type StateSource = 'CALLBACK' | 'QUERY' | 'MANUAL' | 'RECONCILE' | 'SYSTEM'

export interface OrderAmounts {
  /** 订单原始金额 */
  totalCents: number
  /** 用户实付金额 */
  paidCents: number
  /** 已退金额 */
  refundedCents: number
  /** 手续费（逐笔计算后求和，不含浮点） */
  feeCents: number
  /** 净入账 = 实收 - 手续费 */
  netCents: number
}

export interface OrderSummary {
  outTradeNo: string
  transactionId: string | null
  merchantId: string
  merchantName: string
  storeId: string | null
  storeName: string | null
  status: OrderStatus
  payMethod: PayMethod
  description: string
  amounts: OrderAmounts
  payerOpenId: string | null
  createdAt: string
  paidAt: string | null
  /** 该订单数据来源标签，详情页展示"本页数据来自哪里" */
  dataSource: StateSource[]
  reconcileStatus: 'MATCHED' | 'DIFF' | 'PENDING' | 'NOT_RECONCILED'
}

export interface OrderStateLog {
  id: string
  fromStatus: OrderStatus | null
  toStatus: OrderStatus
  source: StateSource
  operator: string
  remark: string | null
  createdAt: string
}

export interface OrderDetail extends OrderSummary {
  amounts: OrderAmounts
  expireAt: string | null
  closedReason: string | null
  prepayId: string | null
  stateLogs: OrderStateLog[]
  refunds: RefundSummary[]
  /** 微信渠道返回的原始报文（已脱敏，仅展示用） */
  channelRawPayload: string | null
  /** 对账单批次号（可核对性） */
  reconcileBatchId: string | null
}

export interface OrderListQuery extends CursorQuery, DateRangeQuery {
  status?: OrderStatus | ''
  merchantId?: string
  storeId?: string
  outTradeNo?: string
  transactionId?: string
  /** 金额区间（分） */
  minAmountCents?: number
  maxAmountCents?: number
}

export interface OrderCreatePayload {
  merchantId: string
  storeId?: string
  amountCents: number
  payMethod: PayMethod
  description: string
  payerOpenId?: string
}

export interface OrderCreateResult {
  outTradeNo: string
  prepayId: string
  codeUrl: string
  status: OrderStatus
  expireAt: string
}

export interface OrderQueryResult {
  outTradeNo: string
  status: OrderStatus
  transactionId: string | null
  paidAt: string | null
  queriedAt: string
  message: string
}

/* ------------------------------------------------------------------ */
/* 退款                                                                */
/* ------------------------------------------------------------------ */

export type RefundStatus =
  | 'PENDING_APPROVAL'
  | 'PROCESSING'
  | 'SUCCESS'
  | 'FAILED'
  | 'CLOSED'

export interface RefundSummary {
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

export interface RefundListQuery extends CursorQuery, DateRangeQuery {
  status?: RefundStatus | ''
  merchantId?: string
  outRefundNo?: string
  outTradeNo?: string
}

export interface RefundCreatePayload {
  outTradeNo: string
  amountCents: number
  reason: string
}

export interface RefundCreateResult {
  outRefundNo: string
  status: RefundStatus
  requiresApproval: boolean
}

export interface RefundQueryResult {
  outRefundNo: string
  status: RefundStatus
  amountCents: number
  queriedAt: string
  message: string
}

/* ------------------------------------------------------------------ */
/* 对账                                                                */
/* ------------------------------------------------------------------ */

export type ReconcileBatchStatus = 'RUNNING' | 'MATCHED' | 'DIFF' | 'FAILED'
export type BillType = 'TRANSACTION' | 'REFUND' | 'SETTLEMENT'

export interface ReconcileBatch {
  id: string
  merchantId: string
  merchantName: string
  billType: BillType
  billDate: string
  status: ReconcileBatchStatus
  totalCount: number
  totalAmountCents: number
  fileHash: string
  createdAt: string
}

export interface ReconcileBatchDetail extends ReconcileBatch {
  matchedCount: number
  matchedAmountCents: number
  diffCount: number
  assetLossRiskCount: number
  finishedAt: string | null
  diffSummary: Array<{ diffCode: string; count: number; assetLossRisk: boolean }>
}

/** 差异码 D01~D07（企划书 13.3） */
export type DiffCode = 'D01' | 'D02' | 'D03' | 'D04' | 'D05' | 'D06' | 'D07'

export type DiffStatusCode = 'OPEN' | 'HANDLING' | 'RESOLVED' | 'IGNORED'

export interface ReconcileDiff {
  id: string
  diffCode: DiffCode
  diffCodeLabel: string
  outTradeNo: string | null
  outRefundNo: string | null
  channelTxnId: string | null
  localAmountCents: number | null
  channelAmountCents: number | null
  amountGapCents: number | null
  detail: string
  status: DiffStatusCode
  assetLossRisk: boolean
}

export type DiffHandleAction =
  | 'REBUILD_ORDER'
  | 'MARK_DUPLICATE'
  | 'SYNC_STATUS'
  | 'FREEZE'
  | 'IGNORE'

export interface DiffHandlePayload {
  action: DiffHandleAction
  note: string
}

/* ------------------------------------------------------------------ */
/* 报表                                                                */
/* ------------------------------------------------------------------ */

export interface DashboardMetrics {
  transactionAmountCents: number
  refundAmountCents: number
  netReceivedAmountCents: number
  feeAmountCents: number
  refundRate: number
  orderCount: number
  refundCount: number
}

export interface DashboardTrendPoint {
  date: string
  transactionAmountCents: number
  refundAmountCents: number
  orderCount: number
}

export interface DashboardTopMerchant {
  merchantId: string
  merchantName: string
  transactionAmountCents: number
  orderCount: number
}

export interface DashboardAlerts {
  openDiffs: number
  stuckOrders: number
  certsExpiring: number
  pendingRefunds: number
}

export interface DashboardReport {
  today: DashboardMetrics
  trend: DashboardTrendPoint[]
  topMerchants: DashboardTopMerchant[]
  alerts: DashboardAlerts
}

export interface DailyReportRow {
  statDate: string
  merchantId: string
  merchantName: string
  storeId: string | null
  storeName: string | null
  transactionAmountCents: number
  refundAmountCents: number
  feeAmountCents: number
  netReceivedAmountCents: number
  netSettlementAmountCents: number
  orderCount: number
  refundCount: number
  refundRate: number
}

export interface DailyReportQuery extends DateRangeQuery {
  merchantId?: string
  storeId?: string
  granularity?: 'day' | 'week' | 'month'
}

/* ------------------------------------------------------------------ */
/* 用户与角色                                                          */
/* ------------------------------------------------------------------ */

export type UserStatus = 'ACTIVE' | 'DISABLED' | 'LOCKED'

export interface UserItem {
  id: string
  username: string
  displayName: string
  mobile: string | null
  status: UserStatus
  roles: string[]
  mfaBound: boolean
  lastLoginAt: string | null
  createdAt: string
}

export interface UserCreatePayload {
  username: string
  displayName: string
  password: string
  mobile?: string
  roles?: string[]
}

export interface UserPatchPayload {
  displayName?: string
  mobile?: string
  status?: UserStatus
}

export interface RoleItem {
  code: string
  name: string
  description: string
  permissions: string[]
  dataScope: DataScope
  builtin: boolean
  userCount: number
}

export interface RoleUpsertPayload {
  name: string
  description?: string
  permissions: string[]
  dataScope: DataScope
}

export interface PermissionItem {
  code: string
  name: string
  /** 分组，用于权限矩阵按模块分行 */
  group: string
  description?: string
}

/* ------------------------------------------------------------------ */
/* 审计                                                                */
/* ------------------------------------------------------------------ */

export interface AuditLogItem {
  id: string
  traceId: string
  actorType: 'USER' | 'SYSTEM' | 'API'
  actorId: string
  actorName: string
  action: string
  actionLabel: string
  resourceType: string
  resourceId: string
  before: string | null
  after: string | null
  ip: string | null
  createdAt: string
  /** 本条记录的哈希与指向前一条的哈希 */
  hash: string
  prevHash: string
}

export interface AuditListQuery extends CursorQuery, DateRangeQuery {
  actorId?: string
  action?: string
  resourceType?: string
}

export interface AuditVerifyResult {
  valid: boolean
  checkedCount: number
  brokenIndex: number | null
  reason: string | null
}

/* ------------------------------------------------------------------ */
/* 系统                                                                */
/* ------------------------------------------------------------------ */

export interface DependencyHealth {
  status: 'UP' | 'DOWN' | 'DEGRADED'
  latencyMs?: number
}

export interface CertAlert {
  merchantId: string
  merchantName: string
  serialNo: string
  notAfter: string
  daysLeft: number
}

export interface SystemHealth {
  version: string
  uptimeSeconds: number
  db: DependencyHealth
  redis: DependencyHealth
  queueBacklog: number
  openDiffs: number
  stuckOrders: number
  certAlerts: CertAlert[]
  auditChainValid: boolean
}

export interface SystemConfigItem {
  key: string
  value: string
  description: string
  /** 是否敏感（敏感项后端返回掩码） */
  secret: boolean
  updatedAt: string
}

export type SystemConfig = SystemConfigItem[]
