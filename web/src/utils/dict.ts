/**
 * 字典：后端枚举 → 中文标签 + 语义色。
 *
 * 所有码值严格对齐 `server/pay-domain` 里的枚举，改名会直接导致状态显示成原始码值，
 * 因此这里与后端保持逐字一致：
 * - OrderStatus：CREATED/PAYING/PAID/REFUNDING/PARTIAL_REFUNDED/REFUNDED/CLOSED/PAY_FAILED
 * - RefundStatus：CREATED/PROCESSING/SUCCESS/FAILED
 * - MerchantStatus：PENDING/ACTIVE/DISABLED/EXPIRED
 * - MerchantType：NORMAL/SERVICE_PROVIDER/SUB_MERCHANT
 * - CertStatus：ACTIVE/ROTATING/EXPIRED/RETIRED
 * - BillType：TRADE/REFUND/FUND
 * - 差异状态：OPEN/HANDLED/IGNORED
 * - 门店状态：ACTIVE/DISABLED
 */
export type TagEffect = 'primary' | 'success' | 'info' | 'warning' | 'danger'

export interface DictEntry {
  label: string
  effect: TagEffect
  /** 是否属于需要引起注意的异常态 */
  alert?: boolean
}

export type DictKind =
  | 'orderStatus'
  | 'orderEvent'
  | 'orderSource'
  | 'refundStatus'
  | 'merchantStatus'
  | 'merchantType'
  | 'certStatus'
  | 'batchStatus'
  | 'billType'
  | 'diffStatus'
  | 'diffCode'
  | 'userStatus'
  | 'healthStatus'
  | 'payMethod'
  | 'dataScope'
  | 'handleAction'
  | 'auditResult'
  | 'storeStatus'

export const DICTS: Record<DictKind, Record<string, DictEntry>> = {
  orderStatus: {
    CREATED: { label: '已创建', effect: 'info' },
    PAYING: { label: '支付中', effect: 'warning', alert: true },
    PAID: { label: '已支付', effect: 'success' },
    REFUNDING: { label: '退款中', effect: 'warning' },
    PARTIAL_REFUNDED: { label: '部分退款', effect: 'warning' },
    REFUNDED: { label: '已退款', effect: 'info' },
    CLOSED: { label: '已关闭', effect: 'info' },
    PAY_FAILED: { label: '支付失败', effect: 'danger', alert: true },
  },
  orderEvent: {
    PREPAY_CREATED: { label: '预支付创建', effect: 'info' },
    PAY_SUCCEEDED: { label: '支付成功', effect: 'success' },
    PAY_FAILED: { label: '支付失败', effect: 'danger' },
    ORDER_CLOSED: { label: '订单关闭', effect: 'info' },
    REFUND_REQUESTED: { label: '发起退款', effect: 'warning' },
    REFUND_SUCCEEDED: { label: '退款成功', effect: 'success' },
    REFUND_FAILED: { label: '退款失败', effect: 'danger' },
  },
  orderSource: {
    CALLBACK: { label: '支付回调', effect: 'success' },
    QUERY: { label: '主动查单', effect: 'primary' },
    MANUAL: { label: '人工操作', effect: 'warning' },
    RECONCILE: { label: '对账修正', effect: 'info' },
  },
  refundStatus: {
    CREATED: { label: '已创建', effect: 'info' },
    PROCESSING: { label: '退款中', effect: 'warning' },
    SUCCESS: { label: '退款成功', effect: 'success' },
    FAILED: { label: '退款失败', effect: 'danger', alert: true },
  },
  merchantStatus: {
    PENDING: { label: '待开通', effect: 'warning', alert: true },
    ACTIVE: { label: '已启用', effect: 'success' },
    DISABLED: { label: '已停用', effect: 'info' },
    EXPIRED: { label: '已过期', effect: 'danger', alert: true },
  },
  merchantType: {
    NORMAL: { label: '普通商户', effect: 'primary' },
    SERVICE_PROVIDER: { label: '服务商', effect: 'primary' },
    SUB_MERCHANT: { label: '子商户', effect: 'info' },
  },
  certStatus: {
    ACTIVE: { label: '使用中', effect: 'success' },
    ROTATING: { label: '轮换并存期', effect: 'warning', alert: true },
    EXPIRED: { label: '已过期', effect: 'danger', alert: true },
    RETIRED: { label: '已下线', effect: 'info' },
  },
  batchStatus: {
    RUNNING: { label: '执行中', effect: 'primary' },
    SUCCESS: { label: '已对平', effect: 'success' },
    DIFF: { label: '存在差异', effect: 'danger', alert: true },
    MATCHED: { label: '已对平', effect: 'success' },
    FAILED: { label: '执行失败', effect: 'danger', alert: true },
    PENDING: { label: '待执行', effect: 'info' },
  },
  billType: {
    TRADE: { label: '交易账单', effect: 'primary' },
    REFUND: { label: '退款账单', effect: 'info' },
    FUND: { label: '资金账单', effect: 'info' },
  },
  diffStatus: {
    OPEN: { label: '待处理', effect: 'danger', alert: true },
    HANDLED: { label: '已处理', effect: 'success' },
    IGNORED: { label: '已结案', effect: 'info' },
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
    JSAPI: { label: 'JSAPI 支付', effect: 'info' },
    NATIVE: { label: '扫码支付', effect: 'info' },
    H5: { label: 'H5 支付', effect: 'info' },
    APP: { label: 'APP 支付', effect: 'info' },
  },
  dataScope: {
    ALL: { label: '全部数据', effect: 'primary' },
    MERCHANT: { label: '指定商户', effect: 'info' },
    STORE: { label: '指定门店', effect: 'info' },
  },
  handleAction: {
    REBUILD_ORDER: { label: '补录订单（长款）', effect: 'primary' },
    MARK_DUPLICATE: { label: '标记重复', effect: 'info' },
    SYNC_STATUS: { label: '以渠道为准修正状态', effect: 'primary' },
    FREEZE: { label: '冻结待人工核查', effect: 'danger' },
    IGNORE: { label: '结案（需填写理由）', effect: 'info' },
  },
  auditResult: {
    SUCCESS: { label: '成功', effect: 'success' },
    FAILED: { label: '失败', effect: 'danger', alert: true },
  },
  storeStatus: {
    ACTIVE: { label: '启用中', effect: 'success' },
    DISABLED: { label: '已停用', effect: 'info' },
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

/**
 * D01~D07 处理矩阵。
 *
 * **必须与后端 `ReconcileApplicationService.allowedActions` 完全一致**，
 * 否则前端会放出一个后端必然拒绝的按钮（10001）。
 */
export const DIFF_CODE_RULES: Record<
  string,
  { meaning: string; assetLossRisk: boolean; actions: string[] }
> = {
  D01: {
    meaning: '长款：渠道有记录、本地无订单',
    assetLossRisk: false,
    actions: ['REBUILD_ORDER', 'FREEZE', 'IGNORE'],
  },
  D02: { meaning: '短款：本地有订单、渠道无记录', assetLossRisk: true, actions: ['FREEZE', 'IGNORE'] },
  D03: { meaning: '金额不符：本地与渠道金额不一致', assetLossRisk: true, actions: ['FREEZE', 'IGNORE'] },
  D04: { meaning: '状态不符：本地与渠道状态不一致', assetLossRisk: false, actions: ['SYNC_STATUS', 'IGNORE'] },
  D05: { meaning: '退款差异：本地退款单在渠道账单中不存在', assetLossRisk: true, actions: ['FREEZE', 'IGNORE'] },
  D06: { meaning: '手续费不符：手续费与费率表不一致', assetLossRisk: true, actions: ['FREEZE', 'IGNORE'] },
  D07: { meaning: '重复记录：同一单号出现多条记录', assetLossRisk: false, actions: ['MARK_DUPLICATE', 'IGNORE'] },
}

/** 订单状态可选项 */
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

export const DATA_SCOPE_OPTIONS = Object.entries(DICTS.dataScope).map(([value, item]) => ({
  value,
  label: item.label,
}))
