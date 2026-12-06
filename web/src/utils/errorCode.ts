/**
 * 错误码 → 中文文案（企划书 8：5 位数字分段，message 不暴露内部异常）。
 *
 * 1xxxx 通用 / 2xxxx 商户 / 3xxxx 订单 / 4xxxx 退款 / 5xxxx 对账 /
 * 6xxxx 用户与角色 / 7xxxx 审计与系统
 */

export const SUCCESS_CODE = 0

/** 业务错误码 → 面向运营的中文提示 */
export const ERROR_MESSAGES: Record<number, string> = {
  10001: '请求参数不合法，请检查后重试',
  10002: '登录已过期，请重新登录',
  10003: '当前账号没有该操作权限',
  10004: '登录凭证已失效，请重新登录',
  10005: '会话已失效，请重新登录',
  10006: '操作太频繁了，请稍后再试',
  10007: '服务开小差了，请稍后重试',
  10008: '动态验证码不正确或已过期',
  10009: '账号或密码错误',
  10010: '账号已被锁定，请联系管理员',
  10011: '原密码不正确',
  10012: '已绑定动态验证码，请先解绑',
  10013: '接口版本已废弃，请升级前端',

  20001: '商户不存在',
  20002: '商户当前状态不允许该操作',
  20003: '商户号已存在',
  20004: '该子商户 AppID 已绑定其他商户',
  20005: '证书不存在',
  20006: '证书已过期或已吊销',
  20007: '证书序列号重复',
  20008: '私钥格式不正确',

  30001: '订单不存在',
  30002: '订单当前状态不允许该操作',
  30003: '订单已支付，无法关闭',
  30004: '金额不合法',
  30005: '向微信查单失败，请稍后重试',
  30006: '商户与门店不匹配',

  40001: '退款单不存在',
  40002: '退款金额超出可退金额',
  40003: '大额退款需双人复核，请提交复核',
  40004: '退款当前状态不允许该操作',
  40005: '退款需不同账号复核，不能自审自批',
  40006: '退款金额必须大于 0',

  50001: '对账批次不存在',
  50002: '该日期的对账任务正在执行中',
  50003: '该差异已处理，请刷新后查看',
  50004: '对账报告生成失败',
  50005: '对账单文件校验失败（SHA256 不一致）',

  60001: '用户不存在',
  60002: '角色不存在',
  60003: '角色仍被用户引用，无法删除',
  60004: '用户名已存在',

  70001: '审计哈希链校验未通过，请联系安全负责人',
  70002: '系统配置不存在',
}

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

/**
 * 解析最终展示文案。
 * 优先用本地码表（可控、不含内部细节），其次用后端 message，最后用 HTTP 兜底。
 */
export function resolveErrorMessage(
  code: number | null | undefined,
  backendMessage?: string | null,
  httpStatus?: number,
): string {
  if (typeof code === 'number' && ERROR_MESSAGES[code]) return ERROR_MESSAGES[code]
  if (httpStatus !== undefined && HTTP_FALLBACK[httpStatus]) return HTTP_FALLBACK[httpStatus]
  if (backendMessage && backendMessage.trim() !== '') return backendMessage
  return '请求失败，请稍后重试'
}

/** 是否为「需要重新登录」类错误 */
export function isAuthError(code: number | null | undefined, httpStatus?: number): boolean {
  if (httpStatus === 401) return true
  return code === 10002 || code === 10004 || code === 10005
}

/** 是否为业务码成功 */
export function isSuccessCode(code: unknown): boolean {
  return code === SUCCESS_CODE || code === '0' || code === 200 || code === '200'
}
