/**
 * 时间工具：后端统一返回 ISO-8601 UTC，展示统一转 Asia/Shanghai（企划书 8 / 13.7）。
 */
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import relativeTime from 'dayjs/plugin/relativeTime'
import 'dayjs/locale/zh-cn'

dayjs.extend(utc)
dayjs.extend(timezone)
dayjs.extend(relativeTime)
dayjs.locale('zh-cn')

/** 展示时区：全系统唯一口径 */
export const DISPLAY_TIMEZONE = 'Asia/Shanghai'

export const PLACEHOLDER = '—'

function toDayjs(value: string | number | Date | null | undefined) {
  if (value === null || value === undefined || value === '') return null
  const parsed = dayjs(value)
  return parsed.isValid() ? parsed : null
}

/** UTC → Asia/Shanghai 的 "2026-12-06 14:05:09" */
export function formatDateTime(value: string | number | Date | null | undefined): string {
  const d = toDayjs(value)
  return d ? d.tz(DISPLAY_TIMEZONE).format('YYYY-MM-DD HH:mm:ss') : PLACEHOLDER
}

/** UTC → Asia/Shanghai 的 "2026-12-06" */
export function formatDate(value: string | number | Date | null | undefined): string {
  const d = toDayjs(value)
  return d ? d.tz(DISPLAY_TIMEZONE).format('YYYY-MM-DD') : PLACEHOLDER
}

/** UTC → Asia/Shanghai 的 "12-06 14:05"（列表里省空间） */
export function formatDateTimeShort(value: string | number | Date | null | undefined): string {
  const d = toDayjs(value)
  return d ? d.tz(DISPLAY_TIMEZONE).format('MM-DD HH:mm') : PLACEHOLDER
}

/** 相对时间："3 分钟前"，用于审计日志 */
export function formatFromNow(value: string | number | Date | null | undefined): string {
  const d = toDayjs(value)
  return d ? d.fromNow() : PLACEHOLDER
}

/** 毫秒 → 人类可读时长（系统健康看板的 uptime） */
export function formatDuration(totalSeconds: number | null | undefined): string {
  if (typeof totalSeconds !== 'number' || !Number.isFinite(totalSeconds) || totalSeconds < 0) {
    return PLACEHOLDER
  }
  const seconds = Math.floor(totalSeconds)
  const days = Math.floor(seconds / 86400)
  const hours = Math.floor((seconds % 86400) / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const rest = seconds % 60
  if (days > 0) return `${days} 天 ${hours} 小时`
  if (hours > 0) return `${hours} 小时 ${minutes} 分`
  if (minutes > 0) return `${minutes} 分 ${rest} 秒`
  return `${rest} 秒`
}

/** 距今天数（负数表示已过期），用于证书到期提醒 */
export function daysUntil(value: string | null | undefined): number | null {
  const d = toDayjs(value)
  if (!d) return null
  const diff = d.valueOf() - dayjs().valueOf()
  return Math.ceil(diff / 86400000)
}

/** 今天的日期字符串（Asia/Shanghai），用于对账批次默认日期 */
export function todayString(): string {
  return dayjs().tz(DISPLAY_TIMEZONE).format('YYYY-MM-DD')
}

/** 距今 N 天的日期字符串 */
export function daysAgoString(days: number): string {
  return dayjs().tz(DISPLAY_TIMEZONE).subtract(days, 'day').format('YYYY-MM-DD')
}

/** 把 "YYYY-MM-DD" 的区间转成后端要的 ISO 区间（按上海时区当天 00:00:00 / 23:59:59） */
export function dateRangeToIso(range: [string, string] | null | undefined): {
  from?: string
  to?: string
} {
  if (!range || range.length !== 2) return {}
  const [start, end] = range
  if (!start || !end) return {}
  return {
    from: dayjs.tz(`${start} 00:00:00`, DISPLAY_TIMEZONE).toISOString(),
    to: dayjs.tz(`${end} 23:59:59`, DISPLAY_TIMEZONE).toISOString(),
  }
}
