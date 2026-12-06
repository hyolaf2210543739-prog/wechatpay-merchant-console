/**
 * 字典：状态枚举 → 中文标签 + 语义色。
 * 状态色规范见设计稿：PAID 绿、REFUNDING 橙、CLOSED 灰、差异资损红。
 */
export type TagEffect = 'primary' | 'success' | 'info' | 'warning' | 'danger'

export interface DictEntry {
  label: string
  effect: TagEffect
  /** 是否属于需要引起注意的异常态（列表里可高亮） */
  alert?: boolean
}

export type DictKind =
  | 'orderStatus'
  | 'refundStatus'
  | 'merchantStatus'
  | 'merchantType'
  | 'certStatus'
  | 'batchStatus'
  | 'billType'
  | 'diffStatus'
  | 'diffCode'
  | 'reconcileStatus'
  | 'userStatus'
  | 'healthStatus'
  | 'payMethod'
  | 'stateSource'
  | 'handleAction'

export const DICTS: Record<DictKind, Record<string, DictEntry>> = {
  orderStatus: {
    CREATED: { label: '已创建', effect: 'info' },
    PAYING: { label: '支付中', effect: 'warning', alert: true },
    PAID: { label: '已支付', effect: 'success' },
    CLOSED: { label: '已关闭', effect: 'info' },
    REFUNDING: { label: '退款中', effect: 'warning' },
    REFUNDED: { label: '已退款', effect: 'info' },
    FAILED: { label: '支付失败', effect: 'danger', alert: true },
  },
  refundStatus: {
    PENDING_APPROVAL: { label: '待复核', effect: 'warning', alert: true },
    PROCESSING: { label: '退款中', effect: 'warning' },
    SUCCESS: { label: '退款成功', effect: 'success' },
    FAILED: { label: '退款失败', effect: 'danger', alert: true },
    CLOSED: { label: '已关闭', effect: 'info' },
  },
  merchantStatus: {
    ENABLED: { label: '已启用', effect: 'success' },
    DISABLED: { label: '已停用', effect: 'info' },
    PENDING: { label: '待开通', effect: 'warning', alert: true },
  },
  merchantType: {
    DIRECT: { label: '直连商户', effect: 'primary' },
    SUB: { label: '子商户', effect: 'info' },
    SERVICE_PROVIDER: { label: '服务商', effect: 'primary' },
  },
  certStatus: {
    ACTIVE: { label: '有效', effect: 'success' },
    EXPIRING: { label: '即将到期', effect: 'warning', alert: true },
    EXPIRED: { label: '已过期', effect: 'danger', alert: true },
    REVOKED: { label: '已吊销', effect: 'info' },
  },
  batchStatus: {
    RUNNING: { label: '执行中', effect: 'primary' },
    MATCHED: { label: '已对平', effect: 'success' },
    DIFF: { label: '存在差异', effect: 'danger', alert: true },
    FAILED: { label: '执行失败', effect: 'danger', alert: true },
  },
  billType: {
    TRANSACTION: { label: '交易账单', effect: 'primary' },
    REFUND: { label: '退款账单', effect: 'info' },
    SETTLEMENT: { label: '结算账单', effect: 'info' },
  },
  diffStatus: {
    OPEN: { label: '待处理', effect: 'danger', alert: true },
    HANDLING: { label: '处理中', effect: 'warning', alert: true },
    RESOLVED: { label: '已处理', effect: 'success' },
    IGNORED: { label: '已忽略', effect: 'info' },
  },
  diffCode: {
    D01: { label: 'D01 长款', effect: 'warning' },
    D02: { label: 'D02 短款', effect: 'danger', alert: true },
    D03: { label: 'D03 金额不符', effect: 'danger', alert: true },
    D04: { label: 'D04 状态不符', effect: 'warning' },
    D05: { label: 'D05 退款差异', effect: 'warning', alert: true },
    D06: { label: 'D06 手续费不符', effect: 'warning', alert: true },
    D07: { label: 'D07 重复记录', effect: 'info' },
  },
  reconcileStatus: {
    MATCHED: { label: '已对平', effect: 'success' },
    DIFF: { label: '有差异', effect: 'danger', alert: true },
    PENDING: { label: '待对账', effect: 'warning' },
    NOT_RECONCILED: { label: '未对账', effect: 'info' },
  },
  userStatus: {
    ACTIVE: { label: '正常', effect: 'success' },
    DISABLED: { label: '已停用', effect: 'info' },
    LOCKED: { label: '已锁定', effect: 'danger', alert: true },
  },
  healthStatus: {
    UP: { label: '正常', effect: 'success' },
    DOWN: { label: '异常', effect: 'danger', alert: true },
    DEGRADED: { label: '降级', effect: 'warning', alert: true },
  },
  payMethod: {
    JSAPI: { label: '公众号支付', effect: 'info' },
    NATIVE: { label: '扫码支付', effect: 'info' },
    H5: { label: 'H5 支付', effect: 'info' },
    APP: { label: 'APP 支付', effect: 'info' },
    MINI_PROGRAM: { label: '小程序支付', effect: 'info' },
  },
  stateSource: {
    CALLBACK: { label: '支付回调', effect: 'success' },
    QUERY: { label: '主动查单', effect: 'primary' },
    MANUAL: { label: '人工操作', effect: 'warning' },
    RECONCILE: { label: '对账修正', effect: 'info' },
    SYSTEM: { label: '系统任务', effect: 'info' },
  },
  handleAction: {
    REBUILD_ORDER: { label: '补建订单', effect: 'primary' },
    MARK_DUPLICATE: { label: '标记重复', effect: 'info' },
    SYNC_STATUS: { label: '以渠道为准修正', effect: 'primary' },
    FREEZE: { label: '冻结订单', effect: 'danger' },
    IGNORE: { label: '忽略', effect: 'info' },
  },
}

/** 取字典项，取不到时原样展示编码，避免页面出现空白 */
export function dictOf(kind: DictKind, code: string | null | undefined): DictEntry {
  if (!code) return { label: '—', effect: 'info' }
  return DICTS[kind][code] ?? { label: code, effect: 'info' }
}

export function labelOf(kind: DictKind, code: string | null | undefined): string {
  return dictOf(kind, code).label
}

/** 差异码 D01~D07 的业务含义（企划书 13.3 处理矩阵） */
export const DIFF_CODE_RULES: Record<
  string,
  { meaning: string; assetLossRisk: boolean; actions: string[] }
> = {
  D01: { meaning: '长款：微信有、本地无', assetLossRisk: false, actions: ['REBUILD_ORDER', 'IGNORE'] },
  D02: { meaning: '短款：本地有、微信无', assetLossRisk: true, actions: ['SYNC_STATUS', 'FREEZE', 'IGNORE'] },
  D03: { meaning: '金额不符，必须冻结人工核查', assetLossRisk: true, actions: ['FREEZE'] },
  D04: { meaning: '状态不符，以微信为准修正', assetLossRisk: false, actions: ['SYNC_STATUS', 'IGNORE'] },
  D05: { meaning: '退款差异：本地有退款、渠道无', assetLossRisk: true, actions: ['SYNC_STATUS', 'FREEZE', 'IGNORE'] },
  D06: { meaning: '手续费不符，费率配置错', assetLossRisk: true, actions: ['SYNC_STATUS', 'IGNORE'] },
  D07: { meaning: '重复记录：保留最早，其余标重复', assetLossRisk: false, actions: ['MARK_DUPLICATE', 'IGNORE'] },
}

/** 订单状态可选筛选项 */
export const ORDER_STATUS_OPTIONS = Object.entries(DICTS.orderStatus).map(([value, item]) => ({
  value,
  label: item.label,
}))

export const REFUND_STATUS_OPTIONS = Object.entries(DICTS.refundStatus).map(([value, item]) => ({
  value,
  label: item.label,
}))

export const MERCHANT_STATUS_OPTIONS = Object.entries(DICTS.merchantStatus).map(([value, item]) => ({
  value,
  label: item.label,
}))

export const MERCHANT_TYPE_OPTIONS = Object.entries(DICTS.merchantType).map(([value, item]) => ({
  value,
  label: item.label,
}))

export const PAY_METHOD_OPTIONS = Object.entries(DICTS.payMethod).map(([value, item]) => ({
  value,
  label: item.label,
}))

export const DIFF_CODE_OPTIONS = Object.entries(DICTS.diffCode).map(([value, item]) => ({
  value,
  label: item.label,
}))

export const DIFF_STATUS_OPTIONS = Object.entries(DICTS.diffStatus).map(([value, item]) => ({
  value,
  label: item.label,
}))
