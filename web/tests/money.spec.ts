/**
 * 金额格式化：全链路整数「分」，绝不出现浮点误差。
 */
import { describe, expect, it } from 'vitest'
import {
  AMOUNT_PLACEHOLDER,
  centsInRange,
  centsToDecimalString,
  formatCents,
  formatCentsPlain,
  isValidCents,
  splitCents,
  sumCents,
  yuanToCents,
} from '@/utils/money'

describe('formatCents 展示格式', () => {
  it('把分格式化成带千分位的人民币', () => {
    expect(formatCents(0)).toBe('¥0.00')
    expect(formatCents(5)).toBe('¥0.05')
    expect(formatCents(99)).toBe('¥0.99')
    expect(formatCents(123456)).toBe('¥1,234.56')
    expect(formatCents(100000000)).toBe('¥1,000,000.00')
  })

  it('负数（退款/冲正）符号在前', () => {
    expect(formatCents(-123456)).toBe('-¥1,234.56')
    expect(formatCents(-5)).toBe('-¥0.05')
  })

  it('非法金额统一显示占位符，不抛错也不显示 NaN', () => {
    expect(formatCents(null)).toBe(AMOUNT_PLACEHOLDER)
    expect(formatCents(undefined)).toBe(AMOUNT_PLACEHOLDER)
    expect(formatCents(Number.NaN)).toBe(AMOUNT_PLACEHOLDER)
    expect(formatCents(12.5)).toBe(AMOUNT_PLACEHOLDER)
  })

  it('可选的正号用于退款/冲正对比', () => {
    expect(formatCents(123456, { sign: true })).toBe('+¥1,234.56')
    expect(formatCents(0, { sign: true })).toBe('¥0.00')
  })
})

describe('元 → 分 转换', () => {
  it('字符串拆分 + 整数乘加，规避浮点误差', () => {
    // 1.15 * 100 在 IEEE754 下等于 114.99999999999999
    expect(yuanToCents('1.15')).toBe(115)
    expect(yuanToCents('0.1')).toBe(10)
    expect(yuanToCents('0.2')).toBe(20)
    expect(yuanToCents('1234.56')).toBe(123456)
    expect(yuanToCents('1,234.56')).toBe(123456)
    expect(yuanToCents('¥1,234.56')).toBe(123456)
    expect(yuanToCents('12')).toBe(1200)
    expect(yuanToCents('12.5')).toBe(1250)
    expect(yuanToCents('12.50')).toBe(1250)
    expect(yuanToCents('0.05')).toBe(5)
  })

  it('0.1 + 0.2 的经典浮点问题在整数域内不存在', () => {
    const a = yuanToCents('0.1')
    const b = yuanToCents('0.2')
    expect(a).toBe(10)
    expect(b).toBe(20)
    expect(a! + b!).toBe(30)
    expect(formatCents(a! + b!)).toBe('¥0.30')
  })

  it('负数与零', () => {
    expect(yuanToCents('-1.23')).toBe(-123)
    expect(yuanToCents('0')).toBe(0)
    expect(yuanToCents('0.00')).toBe(0)
  })

  it('非法输入返回 null，绝不静默截断', () => {
    expect(yuanToCents('')).toBeNull()
    expect(yuanToCents('abc')).toBeNull()
    expect(yuanToCents('1.234')).toBeNull()
    expect(yuanToCents('1.2.3')).toBeNull()
    expect(yuanToCents(null)).toBeNull()
    expect(yuanToCents(Number.POSITIVE_INFINITY)).toBeNull()
  })
})

describe('其它金额工具', () => {
  it('centsToDecimalString 供导出/表单使用（无符号无千分位）', () => {
    expect(centsToDecimalString(123456)).toBe('1234.56')
    expect(centsToDecimalString(5)).toBe('0.05')
    expect(centsToDecimalString(-123)).toBe('-1.23')
    expect(centsToDecimalString(Number.NaN)).toBe(AMOUNT_PLACEHOLDER)
  })

  it('formatCentsPlain 保留千分位但不带货币符号', () => {
    expect(formatCentsPlain(123456789)).toBe('1,234,567.89')
  })

  it('sumCents 整数求和并忽略非法值', () => {
    expect(sumCents([100, 200, 300])).toBe(600)
    expect(sumCents([100, null, undefined, 23])).toBe(123)
    expect(sumCents([])).toBe(0)
  })

  it('splitCents 拆分整数与小数部分', () => {
    expect(splitCents(123456)).toEqual({ negative: false, integer: '1,234', fraction: '56' })
    expect(splitCents(-5)).toEqual({ negative: true, integer: '0', fraction: '05' })
  })

  it('isValidCents 只接受安全整数', () => {
    expect(isValidCents(0)).toBe(true)
    expect(isValidCents(-1)).toBe(true)
    expect(isValidCents(1.5)).toBe(false)
    expect(isValidCents('100')).toBe(false)
    expect(isValidCents(Number.MAX_SAFE_INTEGER + 2)).toBe(false)
  })

  it('centsInRange 用于列表金额区间筛选', () => {
    expect(centsInRange(500, 100, 1000)).toBe(true)
    expect(centsInRange(50, 100, 1000)).toBe(false)
    expect(centsInRange(5000, 100, 1000)).toBe(false)
    expect(centsInRange(500, null, null)).toBe(true)
  })
})
