/**
 * 后端接口契约类型 —— 逐字段对齐 `server/pay-adapter-web` 的 record 定义。
 *
 * 约定（来自后端，不可自行发挥）：
 * - 统一响应 `{code, message, data, trace_id}`，`code` 是**字符串**，成功为 `"0"`；
 * - 分页统一游标 `{items, nextCursor}`；`merchants` / `users` / `roles` 等返回**纯数组**；
 * - 金额一律整数「分」（`long` → number），字段名以 `Cents` 结尾；
 * - 时间一律 ISO-8601 Instant（UTC）；报表日期用 `YYYY-MM-DD`；
 * - `refundRate` / `feeRatePercent` 是后端格式化好的**百分比字符串**（如 `"1.23%"`）；
 * - 后端 Jackson 配置 `default-property-inclusion: non_null`，**null 字段会被整个省略**
 *   （不是 `null`），所以可能为空的可选结构用 `?:` 声明，读的时候按 `undefined` 处理。
 */

/* ------------------------------------------------------------------ */
/* 通用                                                                */
/* ------------------------------------------------------------------ */

export interface ApiEnvelope<T> {
  /** 业务码，字符串；"0" 表示成功 */
  code: string
  message: string
  data: T
  trace_id: string | null
}

export interface CursorPage<T> {
  items: T[]
  nextCursor: string | null
}

export interface CursorQuery {
  cursor?: string | null
  limit?: number
}

/** 时间区间（ISO-8601 Instant） */
export interface InstantRangeQuery {
  from?: string
  to?: string
}

/** 日期区间（YYYY-MM-DD） */
export interface DateRangeQuery {
  from?: string
  to?: string
}

/** 只有 code + label 的字典项（/reconcile/actions、/audit/actions） */
export interface CodeLabel {
  code: string
  label: string
}

/* ------------------------------------------------------------------ */
/* 认证                                                                */
/* ------------------------------------------------------------------ */

export interface LoginPayload {
  username: string
  password: string
}

/** POST /auth/login 响应；MFA 挑战时 token 为 null 且 expiresInSeconds=0 */
export interface LoginResult {
  requiresMfa: boolean
  challengeToken: string | null
  accessToken: string | null
  refreshToken: string | null
  expiresInSeconds: number
  mustChangePassword: boolean
}

/** POST /auth/mfa/verify、/auth/refresh 响应 */
export interface TokenPair {
  accessToken: string
  refreshToken: string
  expiresInSeconds: number
}

export interface MfaVerifyPayload {
  challengeToken: string
  code: string
}

export interface MfaBindResult {
  secretBase32: string
  otpauthUri: string
}

export type DataScopeType = 'ALL' | 'MERCHANT' | 'STORE'

export interface DataScope {
  type: DataScopeType
  merchantIds: number[]
  storeIds: number[]
}

/** GET /auth/me */
export interface CurrentUser {
  userId: number
  username: string
  displayName: string
  mfaBound: boolean
  mustChangePassword: boolean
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

export type MerchantStatus = 'PENDING' | 'ACTIVE' | 'DISABLED' | 'EXPIRED'
export type MerchantType = 'NORMAL' | 'SERVICE_PROVIDER' | 'SUB_MERCHANT'

/** GET /merchants 的元素 */
export interface MerchantView {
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
  /** 后端已格式化的百分比字符串，如 "0.60%" */
  feeRatePercent: string
  contactName: string | null
  disabledReason: string | null
  createdAt: string
  updatedAt: string
}

export interface CreateMerchantPayload {
  merchantNo: string
  merchantName: string
  merchantType: MerchantType
  parentMerchantId?: number
  appId?: string
  subAppId?: string
  feeRateBp: number
  contactName?: string
}

export interface UpdateMerchantPayload {
  feeRateBp?: number
  contactName?: string
}

/** 0 基点范围：0~10000 */
export const FEE_RATE_BP_MAX = 10000

export type CertStatus = 'ACTIVE' | 'ROTATING' | 'EXPIRED' | 'RETIRED'

/** GET /merchants/{id}/certs 的元素 */
export interface CertView {
  id: number
  serialNo: string
  status: CertStatus
  notBefore: string
  notAfter: string
  createdAt: string
  retiredAt: string | null
}

export interface ImportCertPayload {
  serialNo: string
  privateKeyPem: string
  notBefore: string
  notAfter: string
}

/** GET /platform-certs 的元素 */
export interface PlatformCertView {
  serialNo: string
  notBefore: string
  notAfter: string
  usable: boolean
}

/** GET /merchants/{id}/secrets/status */
export interface SecretsStatus {
  apiV3KeyConfigured: boolean
  appSecretConfigured: boolean
}

/* ------------------------------------------------------------------ */
/* 门店                                                                */
/* ------------------------------------------------------------------ */

/**
 * 门店状态。门店**不能删除**（历史订单引用 store_id），只能停用。
 */
export type StoreStatus = 'ACTIVE' | 'DISABLED'

/** GET /stores 的元素；POST/PATCH 也返回同一结构（回读后的聚合） */
export interface StoreView {
  id: number
  merchantId: number
  /** 业务侧对外的门店标识，创建后不可修改；6~32 位 [A-Za-z0-9_-] */
  storeCode: string
  storeName: string
  status: StoreStatus
  /** 乐观锁版本号，每次改名/启停用 +1（并发冲突时后端返回 10005） */
  version: number
  createdAt: string
  updatedAt: string
}

export interface CreateStorePayload {
  merchantId: number
  storeCode: string
  storeName: string
}

/** 至少给一个字段；storeCode 不可改 */
export interface UpdateStorePayload {
  storeName?: string
  status?: StoreStatus
}

/** 门店编码规则（与后端 Store.CODE_PATTERN 一致） */
export const STORE_CODE_PATTERN = /^[A-Za-z0-9_-]{6,32}$/
/** 门店名称上限（与 DDL VARCHAR(64) 一致） */
export const STORE_NAME_MAX_LENGTH = 64

/* ------------------------------------------------------------------ */
/* 订单                                                                */
/* ------------------------------------------------------------------ */

export type OrderStatus =
  | 'CREATED'
  | 'PAYING'
  | 'PAID'
  | 'REFUNDING'
  | 'PARTIAL_REFUNDED'
  | 'REFUNDED'
  | 'CLOSED'
  | 'PAY_FAILED'

export type PayMethod = 'JSAPI' | 'NATIVE' | 'H5' | 'APP'

export type OrderEvent =
  | 'PREPAY_CREATED'
  | 'PAY_SUCCEEDED'
  | 'PAY_FAILED'
  | 'ORDER_CLOSED'
  | 'REFUND_REQUESTED'
  | 'REFUND_SUCCEEDED'
  | 'REFUND_FAILED'

/** 状态变更来源（可核对性的关键字段，企划书 13.6） */
export type OrderSource = 'CALLBACK' | 'QUERY' | 'MANUAL' | 'RECONCILE'

export interface OrderStateLogView {
  fromStatus: OrderStatus | null
  toStatus: OrderStatus
  event: OrderEvent
  source: OrderSource
  /** 后端给的中文标签，如"回调" */
  sourceLabel: string
  detail: string | null
  occurredAt: string
}

/** GET /orders/{outTradeNo} 与列表元素 */
export interface OrderView {
  id: number
  outTradeNo: string
  merchantId: number
  /** 未指定门店时后端会整个省略该字段（non_null） */
  storeId?: number | null
  appId: string | null
  subAppId: string | null
  channel: string
  payMethod: PayMethod
  amountCents: number
  paidAmountCents: number
  refundedAmountCents: number
  refundableAmountCents: number
  feeAmountCents: number
  feeRateBp: number
  status: OrderStatus
  refundable: boolean
  transactionId: string | null
  description: string | null
  /** 后端已脱敏（前 6 后 4） */
  payerOpenIdMasked: string | null
  createdAt: string
  expireAt: string | null
  paidAt: string | null
  closedAt: string | null
  closeReason: string | null
  stateLogs: OrderStateLogView[]
  refunds: RefundView[]
}

export interface OrderListQuery extends CursorQuery, InstantRangeQuery {
  /** 可传多状态，前端拼成逗号分隔（Spring 会拆成 List） */
  status?: string[]
  merchantId?: number
  storeId?: number
  outTradeNo?: string
  transactionId?: string
}

export interface CreateOrderPayload {
  merchantId: number
  storeId?: number
  appId?: string
  subAppId?: string
  amountCents: number
  payMethod: PayMethod
  description?: string
  payerOpenId?: string
  attach?: string
}

/** POST /orders 与 /orders/{outTradeNo}/reprepay 的响应 */
export interface PrepayView {
  outTradeNo: string
  prepayId: string
  codeUrl: string | null
  status: OrderStatus
  expireAt: string | null
  message: string | null
}

/* ------------------------------------------------------------------ */
/* 退款                                                                */
/* ------------------------------------------------------------------ */

export type RefundStatus = 'CREATED' | 'PROCESSING' | 'SUCCESS' | 'FAILED'

export interface RefundView {
  id: number
  outRefundNo: string
  outTradeNo: string
  amountCents: number
  status: RefundStatus
  channelRefundId: string | null
  reason: string | null
  operatorId: string | null
  requiresApproval: boolean
  approvedBy: string | null
  approvedAt: string | null
  failureCode: string | null
  createdAt: string
  finishedAt: string | null
}

export interface RefundListQuery extends CursorQuery, InstantRangeQuery {
  status?: string[]
  merchantId?: number
  outRefundNo?: string
  outTradeNo?: string
}

export interface CreateRefundPayload {
  outTradeNo: string
  amountCents: number
  reason?: string
}

/* ------------------------------------------------------------------ */
/* 对账                                                                */
/* ------------------------------------------------------------------ */

export type BillType = 'TRADE' | 'REFUND' | 'FUND'
export type BatchStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'DIFF' | 'FAILED' | 'MATCHED'

/** GET /reconcile/batches 的元素 */
export interface BatchView {
  id: number
  merchantId: number
  billType: BillType
  billDate: string
  status: BatchStatus
  totalCount: number
  totalAmountCents: number
  fileHash: string | null
  failureReason: string | null
  createdAt: string
  finishedAt: string | null
}

/** GET /reconcile/batches/{id} */
export interface BatchDetailView {
  id: number
  merchantId: number
  billType: BillType
  billDate: string
  status: BatchStatus
  totalCount: number
  totalAmountCents: number
  fileHash: string | null
  failureReason: string | null
  createdAt: string
  finishedAt: string | null
  diffTotal: number
  diffOpen: number
  assetLossRiskCount: number
  fileName: string | null
  storagePath: string | null
}

export type DiffCode = 'D01' | 'D02' | 'D03' | 'D04' | 'D05' | 'D06' | 'D07'
export type DiffStatus = 'OPEN' | 'HANDLED' | 'IGNORED'

export interface ReconcileDiffView {
  id: number
  batchId: number
  diffCode: DiffCode
  diffCodeLabel: string
  outTradeNo: string | null
  outRefundNo: string | null
  channelTxnId: string | null
  localAmountCents: number
  channelAmountCents: number
  amountGapCents: number
  detail: string
  status: DiffStatus
  assetLossRisk: boolean
  autoFixable: boolean
  handledBy: string | null
  handlingAction: string | null
  handledNote: string | null
}

export type DiffHandleAction =
  | 'REBUILD_ORDER'
  | 'MARK_DUPLICATE'
  | 'SYNC_STATUS'
  | 'FREEZE'
  | 'IGNORE'

export interface DiffHandlePayload {
  action: DiffHandleAction
  note?: string
}

/** POST /reconcile/run */
export interface ReconcileRunResult {
  batchesCreated: number
  batchesSucceeded: number
  batchesFailed: number
  diffCount: number
  assetLossRiskCount: number
  failures: string[]
}

/* ------------------------------------------------------------------ */
/* 报表                                                                */
/* ------------------------------------------------------------------ */

export interface DashboardToday {
  transactionAmountCents: number
  refundAmountCents: number
  netReceivedAmountCents: number
  feeAmountCents: number
  /** 后端格式化的百分比字符串，如 "1.23%" */
  refundRate: string
  orderCount: number
  refundCount: number
}

export interface TrendPoint {
  date: string
  transactionAmountCents: number
  refundAmountCents: number
  orderCount: number
}

export interface MerchantRank {
  merchantId: number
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

export interface DashboardView {
  today: DashboardToday
  trend: TrendPoint[]
  topMerchants: MerchantRank[]
  alerts: DashboardAlerts
}

/** GET /reports/daily 的行 */
export interface DailyRow {
  statDate: string
  /** 后端返回字符串 */
  merchantId: string
  storeId?: number | null
  transactionAmountCents: number
  refundAmountCents: number
  feeAmountCents: number
  netReceivedAmountCents: number
  netSettlementAmountCents: number
  orderCount: number
  refundCount: number
  /** 后端格式化的百分比字符串 */
  refundRate: string
}

/* ------------------------------------------------------------------ */
/* 用户与角色                                                          */
/* ------------------------------------------------------------------ */

export type UserStatus = 'ACTIVE' | 'DISABLED' | 'LOCKED'

/** GET /users 的元素 */
export interface UserView {
  id: number
  username: string
  displayName: string
  status: string
  mfaEnabled: boolean
  roles: string[]
  permissions: string[]
  dataScopeType: DataScopeType
  mustChangePassword: boolean
  lastLoginAt: string | null
}

export interface CreateUserPayload {
  username: string
  displayName: string
  password: string
  roleCodes: string[]
}

export interface RoleView {
  code: string
  name: string
  description: string | null
  permissions: string[]
  dataScopeType: DataScopeType
}

export interface CreateRolePayload {
  code: string
  name: string
  description?: string
  permissions: string[]
  dataScopeType: DataScopeType
  merchantIds?: number[]
  storeIds?: number[]
}

export interface PermissionView {
  code: string
  label: string
}

/* ------------------------------------------------------------------ */
/* 审计                                                                */
/* ------------------------------------------------------------------ */

export interface AuditView {
  id: number
  traceId: string
  actorType: string
  actorId: string
  action: string
  resourceType: string
  resourceId: string
  ip: string | null
  result: string
  createdAt: string
  prevHash: string
  hash: string
}

export interface AuditListQuery extends CursorQuery, InstantRangeQuery {
  actorId?: string
  action?: string
  resourceType?: string
}

export interface ChainView {
  valid: boolean
  checkedCount: number
  brokenIndex: number | null
  reason: string | null
}

/* ------------------------------------------------------------------ */
/* 系统                                                                */
/* ------------------------------------------------------------------ */

export interface DependencyStatus {
  status: 'UP' | 'DOWN' | 'DEGRADED'
  latencyMs: number
}

export interface CertAlert {
  merchantId: number
  serialNo: string
  notAfter: string
  /** 1=即将到期 2=已过期，数值越大越紧急 */
  level: number
}

export interface ChainStatus {
  valid: boolean
  checkedCount: number
  reason: string | null
}

export interface HealthView {
  version: string
  uptimeSeconds: number
  database: DependencyStatus
  redis: DependencyStatus
  openDiffs: number
  stuckOrders: number
  certAlerts: CertAlert[]
  auditChain: ChainStatus
}

export interface ConfigView {
  version: string
  timezone: string
  currency: string
  pageSizeLimit: number
  conventions: string
}
