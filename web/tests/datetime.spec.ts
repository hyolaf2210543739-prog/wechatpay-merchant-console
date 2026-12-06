/** 时间展示：UTC 存储 → Asia/Shanghai 展示 */
import { describe, expect, it } from 'vitest'
import {
  dateRangeToIso,
  daysUntil,
  formatDate,
  formatDateTime,
  formatDuration,
  formatDateTimeShort,
} from '@/utils/datetime'

describe('时区展示', () => {
  it('UTC 时间转北京时间（+8）', () => {
    expect(formatDateTime('2026-12-06T04:05:09.000Z')).toBe('2026-12-06 12:05:09')
    expect(formatDateTime('2026-12-06T16:30:00.000Z')).toBe('2026-12-07 00:30:00')
    expect(formatDate('2026-12-06T16:30:00.000Z')).toBe('2026-12-07')
    expect(formatDateTimeShort('2026-12-06T04:05:09.000Z')).toBe('12-06 12:05')
  })

  it('空值/非法值显示占位符', () => {
    expect(formatDateTime(null)).toBe('—')
    expect(formatDateTime(undefined)).toBe('—')
    expect(formatDateTime('not-a-date')).toBe('—')
  })
})

describe('区间与时长', () => {
  it('日期区间转成按上海时区切分的 ISO 区间', () => {
    const { from, to } = dateRangeToIso(['2026-12-06', '2026-12-07'])
    expect(from).toBe('2026-12-05T16:00:00.000Z')
    expect(to).toBe('2026-12-07T15:59:59.000Z')
  })

  it('空区间返回空对象', () => {
    expect(dateRangeToIso(null)).toEqual({})
    expect(dateRangeToIso(['', ''])).toEqual({})
  })

  it('formatDuration 人类可读', () => {
    expect(formatDuration(45)).toBe('45 秒')
    expect(formatDuration(125)).toBe('2 分 5 秒')
    expect(formatDuration(3725)).toBe('1 小时 2 分')
    expect(formatDuration(90000)).toBe('1 天 1 小时')
    expect(formatDuration(-1)).toBe('—')
  })

  it('daysUntil 用于证书到期提醒', () => {
    const future = new Date(Date.now() + 10 * 86400000).toISOString()
    expect(daysUntil(future)).toBe(10)
    expect(daysUntil(null)).toBeNull()
  })
})
