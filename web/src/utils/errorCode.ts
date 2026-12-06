/**
 * 错误码 → 中文文案（对齐后端 `io.github.wxmc.domain.common.ErrorCodes`）。
 *
 * 段位：1xxxx 通用/认证、2xxxx 商户与证书、3xxxx 订单、4xxxx 退款、
 *       5xxxx 对账、6xxxx 报表、7xxxx 权限与审计。
 *
 * `message` 由后端给出且不含内部细节，但前端仍优先用本地码表：
 * 文案可控、可统一语气，且后端换措辞不会打乱 UI。
 */

/** 成功码（后端是字符串 "0"） */
export const SUCCESS_CODE = '0'

/** 需要刷新访问令牌的认证错误（登录态无效） */
export const AUTH_REFRESH_CODES = ['10002']

/** 令牌重放：整族令牌已作废，必须重新登录，绝不能再刷新 */
export const TOKEN_REUSED = '10009'

/** 需要先完成动态码绑定/验证 */
export const MFA_REQUIRED = '10008'

export const ERROR_MESSAGES: Record<string, string> = {
  // ---- 1xxxx 通用 ----
  '10001': '请求参数不合法，请检查后重试',
  '10002': '登录状态无效，请重新登录',
  '10003': '没有该操作的权限',
  '10004': '操作太频繁，请稍后再试',
  '10005': '请勿重复提交',
  '10006': '请求的资源不存在',
  '10007': '服务暂时不可用，请稍后重试',
  '10008': '请先绑定动态验证码后再继续',
  '10009': '令牌已重用，为保护账号安全请重新登录',

  // ---- 2xxxx 商户与证书 ----
  '20001': '商户不存在',
  '20002': '商户已停用，无法发起交易',
  '20003': '商户未绑定 AppID',
  '20004': '证书已过期',
  '20005': '证书轮换失败',
  '20006': '密钥解密失败，请检查 KEK 配置',
  '20007': '未知的密钥版本，请检查 KEK 轮换记录',

  // ---- 3xxxx 订单 ----
  '30001': '订单不存在',
  '30002': '订单号重复',
  '30003': '订单当前状态不允许该操作',
  '30004': '订单金额不合法',
  '30005': '订单已支付，无法关闭',
  '30006': '渠道调用失败，请稍后重试',
  '30007': '订单已关闭',

  // ---- 4xxxx 退款 ----
  '40001': '退款单不存在',
  '40002': '退款金额超出可退余额',
  '40003': '退款当前状态不允许该操作',
  '40004': '大额退款需双人复核',
  '40005': '退款单重复提交',

  // ---- 5xxxx 对账 ----
  '50001': '账单下载失败',
  '50002': '账单格式不合法',
  '50003': '账单汇总金额与明细不一致',
  '50004': '对账批次不存在',
  '50005': '对账差异不存在',
  '50006': '该差异已结案，请刷新后查看',

  // ---- 6xxxx 报表 ----
  '60001': '报表时间范围不合法',

  // ---- 7xxxx 权限与审计 ----
  '70001': '权限不足',
  '70002': '请求超出你的数据范围',
  '70003': '审计哈希链校验未通过，请联系安全负责人',
  '70004': '账号已被锁定，请稍后再试',
  '70005': '动态验证码不正确',
}

/**
 * 同码多义的错误：这些码的后端 message 更具体，优先展示后端文案。
 * - 10001 参数校验：后端会指出是哪个字段不合法
 * - 10002 未认证：可能是"登录状态无效"，也可能是登录时的"用户名或密码不正确"
 * - 70005 动态码：可能过期、可能错误
 */
const PREFER_BACKEND_MESSAGE = new Set(['10001', '10002', '70005'])

/** HTTP 状态码兜底文案 */
const HTTP_FALLBACK: Record<number, string> = {
  0: '网络不可达，请检查网络或后端服务',
  400: '请求参数不合法',
  401: '登录已过期，请重新登录',
  403: '当前账号没有该操作权限',
  404: '请求的资源不存在',
  409: '数据已被他人修改，请刷新后重试',
  422: '提交的数据未通过校验',
  429: '请求过于频繁，请稍后再试',
  500: '服务内部错误，请稍后重试',
  502: '网关错误，后端服务可能正在重启',
  503: '服务暂时不可用',
  504: '请求超时，请稍后重试',
}

/** 归一化错误码：后端是字符串，兼容 mock/历史数据里的数字 */
export function normalizeCode(code: unknown): string {
  if (typeof code === 'string') return code
  if (typeof code === 'number' && Number.isFinite(code)) return String(code)
  return ''
}

/**
 * 解析最终展示文案：本地码表 → HTTP 兜底 → 后端 message → 通用兜底。
 */
export function resolveErrorMessage(
  code: string | number | null | undefined,
  backendMessage?: string | null,
  httpStatus?: number,
): string {
  const normalized = normalizeCode(code)
  if (
    normalized &&
    PREFER_BACKEND_MESSAGE.has(normalized) &&
    backendMessage &&
    backendMessage.trim() !== ''
  ) {
    return backendMessage
  }
  if (normalized && ERROR_MESSAGES[normalized]) return ERROR_MESSAGES[normalized]
  if (httpStatus !== undefined && HTTP_FALLBACK[httpStatus]) return HTTP_FALLBACK[httpStatus]
  if (backendMessage && backendMessage.trim() !== '') return backendMessage
  return '请求失败，请稍后重试'
}

/** 是否为业务码成功（后端用字符串 "0"） */
export function isSuccessCode(code: unknown): boolean {
  return normalizeCode(code) === SUCCESS_CODE
}

/** 是否需要刷新访问令牌（登录态无效） */
export function isRefreshableAuthError(code: string | number | null | undefined, httpStatus?: number): boolean {
  const normalized = normalizeCode(code)
  if (AUTH_REFRESH_CODES.includes(normalized)) return true
  // 只有 401 且没有业务码时才按登录态失效处理
  return httpStatus === 401 && normalized === ''
}

/** 令牌重放（整族令牌作废，不能再刷新） */
export function isTokenReused(code: string | number | null | undefined): boolean {
  return normalizeCode(code) === TOKEN_REUSED
}

/** 需要先绑定动态码 */
export function isMfaRequired(code: string | number | null | undefined): boolean {
  return normalizeCode(code) === MFA_REQUIRED
}

/** 是否为「需要重新登录」类错误（含令牌重放） */
export function isAuthError(code: string | number | null | undefined, httpStatus?: number): boolean {
  const normalized = normalizeCode(code)
  if (normalized === '10002' || normalized === '10009') return true
  return httpStatus === 401
}
