/**
 * 金额工具（企划书 13.8：全链路整数「分」，无浮点）。
 *
 * 后端所有金额字段都是「分」（整数），前端**只做整数运算**，
 * 展示时才拆成元/角/分三段拼字符串，因此永远不会出现 0.1 + 0.2 = 0.30000000000000004。
 */

/** 分（整数） */
export type Cents = number

/** 金额符号 */
export const CURRENCY_SYMBOL = '¥'

/** 非法金额的占位符 */
export const AMOUNT_PLACEHOLDER = '—'

/** 是否为合法的「分」值：必须是安全整数 */
export function isValidCents(value: unknown): value is Cents {
  return typeof value === 'number' && Number.isSafeInteger(value)
}

/** 千分位分组，纯字符串操作，不经过数字格式化 API */
function groupDigits(digits: string): string {
  let out = ''
  for (let i = 0; i < digits.length; i += 1) {
    if (i > 0 && (digits.length - i) % 3 === 0) out += ','
    out += digits[i]
  }
  return out
}

/**
 * 分 → "1234.56"（无货币符号、无千分位，用于导出 CSV / 表单回填）
 * 非法输入返回占位符。
 */
export function centsToDecimalString(cents: Cents | null | undefined): string {
  if (!isValidCents(cents)) return AMOUNT_PLACEHOLDER
  const negative = cents < 0
  const abs = Math.abs(cents)
  const yuan = Math.trunc(abs / 100)
  const fraction = abs % 100
  return `${negative ? '-' : ''}${yuan}.${String(fraction).padStart(2, '0')}`
}

/**
 * 分 → "1,234.56"（无货币符号，用于表格里分栏对齐的数字列）
 */
export function formatCentsPlain(cents: Cents | null | undefined): string {
  if (!isValidCents(cents)) return AMOUNT_PLACEHOLDER
  const negative = cents < 0
  const abs = Math.abs(cents)
  const yuan = Math.trunc(abs / 100)
  const fraction = abs % 100
  return `${negative ? '-' : ''}${groupDigits(String(yuan))}.${String(fraction).padStart(2, '0')}`
}

/**
 * 分 → "¥1,234.56"，负数为 "-¥1,234.56"
 * @param options.sign 正数是否显示 "+"（用于退款/冲正对比）
 */
export function formatCents(
  cents: Cents | null | undefined,
  options: { sign?: boolean } = {},
): string {
  if (!isValidCents(cents)) return AMOUNT_PLACEHOLDER
  if (cents < 0) return `-${CURRENCY_SYMBOL}${formatCentsPlain(-cents)}`
  return `${options.sign && cents > 0 ? '+' : ''}${CURRENCY_SYMBOL}${formatCentsPlain(cents)}`
}

/**
 * 元（"1234.56" / "1,234.56" / "¥1234.56" / 1234.56）→ 分（整数）
 *
 * 采用「字符串拆分 + 整数乘加」，不放大数再取整，避免 1.15 * 100 = 114.99999 这类误差。
 * 无法解析 / 超过 2 位小数 / 超范围时返回 null，由调用方提示用户，绝不静默截断。
 */
export function yuanToCents(input: string | number | null | undefined): Cents | null {
  if (input === null || input === undefined) return null
  if (typeof input === 'number') {
    if (!Number.isFinite(input)) return null
    // 数字入参必须先转成字符串，避免 114.99999999 之类被放大
    return yuanToCents(input.toFixed(2))
  }

  const raw = input.trim().replace(/[¥,，\s]/g, '')
  if (raw === '') return null

  // 整数部分最多 12 位（1 万亿），再大就超出安全整数范围，直接拒绝
  const matched = /^([+-]?)(\d{0,12})(?:\.(\d{0,2}))?$/.exec(raw)
  if (!matched) return null

  const [, sign, intPart, fracPart = ''] = matched
  if (intPart === '' && fracPart === '') return null

  const fraction = `${fracPart}00`.slice(0, 2)
  const cents = Number(intPart === '' ? '0' : intPart) * 100 + Number(fraction)
  if (!Number.isSafeInteger(cents)) return null
  return sign === '-' ? -cents : cents
}

/** 整数求和，忽略非法值（用于合计行） */
export function sumCents(values: ReadonlyArray<Cents | null | undefined>): Cents {
  let total = 0
  for (const value of values) {
    if (isValidCents(value)) total += value
  }
  return total
}

/** 把分拆成展示用的三段，便于表格里「元」和「分」用不同字号渲染 */
export function splitCents(cents: Cents): {
  negative: boolean
  integer: string
  fraction: string
} {
  const negative = cents < 0
  const abs = Math.abs(cents)
  return {
    negative,
    integer: groupDigits(String(Math.trunc(abs / 100))),
    fraction: String(abs % 100).padStart(2, '0'),
  }
}

/** 金额是否在闭区间内（分），用于列表的金额区间筛选 */
export function centsInRange(
  cents: Cents,
  min: Cents | null | undefined,
  max: Cents | null | undefined,
): boolean {
  if (isValidCents(min) && cents < min) return false
  if (isValidCents(max) && cents > max) return false
  return true
}
