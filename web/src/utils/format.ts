/** 通用展示格式化（不含金额，金额统一走 utils/money） */

export const PLACEHOLDER = '—'

/** 比率（0~1）→ 百分比字符串，默认 2 位小数 */
export function formatPercent(rate: number | null | undefined, digits = 2): string {
  if (typeof rate !== 'number' || !Number.isFinite(rate)) return PLACEHOLDER
  return `${(rate * 100).toFixed(digits)}%`
}

/** 费率基点（1 bp = 0.01%）→ "0.60%" */
export function formatBasisPoints(bp: number | null | undefined): string {
  if (typeof bp !== 'number' || !Number.isFinite(bp)) return PLACEHOLDER
  return `${(bp / 100).toFixed(2)}%`
}

/** 整数千分位 */
export function formatCount(value: number | null | undefined): string {
  if (typeof value !== 'number' || !Number.isFinite(value)) return PLACEHOLDER
  return Math.trunc(value).toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',')
}

/** 文本兜底 */
export function text(value: string | null | undefined, fallback = PLACEHOLDER): string {
  if (value === null || value === undefined) return fallback
  const trimmed = String(value).trim()
  return trimmed === '' ? fallback : trimmed
}

/** 脱敏：手机号 / openid 之类只留头尾 */
export function maskMiddle(value: string | null | undefined, head = 4, tail = 4): string {
  if (!value) return PLACEHOLDER
  if (value.length <= head + tail) return value
  return `${value.slice(0, head)}****${value.slice(-tail)}`
}

/** 文件大小 */
export function formatBytes(bytes: number | null | undefined): string {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes < 0) return PLACEHOLDER
  const units = ['B', 'KB', 'MB', 'GB']
  let size = bytes
  let unit = 0
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024
    unit += 1
  }
  return `${size.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`
}
