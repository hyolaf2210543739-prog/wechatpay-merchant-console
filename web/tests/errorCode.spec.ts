/** 错误码 → 中文文案映射 */
import { describe, expect, it } from 'vitest'
import { isAuthError, isSuccessCode, resolveErrorMessage } from '@/utils/errorCode'

describe('错误码映射', () => {
  it('已知业务码返回中文提示', () => {
    expect(resolveErrorMessage(10008)).toBe('动态验证码不正确或已过期')
    expect(resolveErrorMessage(40002)).toBe('退款金额超出可退金额')
    expect(resolveErrorMessage(50001)).toBe('对账批次不存在')
  })

  it('未知业务码回退到 HTTP 文案，再回退到后端 message', () => {
    expect(resolveErrorMessage(99999, 'internal detail', 500)).toBe('服务内部错误，请稍后重试')
    expect(resolveErrorMessage(99999, '后端说明')).toBe('后端说明')
    expect(resolveErrorMessage(99999, null)).toBe('请求失败，请稍后重试')
  })

  it('网络不可达（status=0）有专门文案', () => {
    expect(resolveErrorMessage(undefined, undefined, 0)).toContain('网络')
  })

  it('登录态失效判定', () => {
    expect(isAuthError(10004)).toBe(true)
    expect(isAuthError(10002)).toBe(true)
    expect(isAuthError(undefined, 401)).toBe(true)
    expect(isAuthError(40002)).toBe(false)
  })

  it('成功码判定兼容 0 / "0" / 200', () => {
    expect(isSuccessCode(0)).toBe(true)
    expect(isSuccessCode('0')).toBe(true)
    expect(isSuccessCode(200)).toBe(true)
    expect(isSuccessCode(10004)).toBe(false)
  })
})
