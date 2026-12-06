/** 错误码 → 中文文案映射 */
import { describe, expect, it } from 'vitest'
import {
  isAuthError,
  isMfaRequired,
  isRefreshableAuthError,
  isSuccessCode,
  isTokenReused,
  normalizeCode,
  resolveErrorMessage,
} from '@/utils/errorCode'

describe('错误码映射', () => {
  it('已知业务码返回中文提示（码值是字符串）', () => {
    expect(resolveErrorMessage('10008')).toBe('请先绑定动态验证码后再继续')
    expect(resolveErrorMessage('10009')).toBe('令牌已重用，为保护账号安全请重新登录')
    expect(resolveErrorMessage('40002')).toBe('退款金额超出可退余额')
    expect(resolveErrorMessage('50004')).toBe('对账批次不存在')
    expect(resolveErrorMessage('70003')).toBe('审计哈希链校验未通过，请联系安全负责人')
  })

  it('同码多义时优先用后端 message（10001/10002/70005）', () => {
    expect(resolveErrorMessage('10002', '用户名或密码不正确', 401)).toBe('用户名或密码不正确')
    expect(resolveErrorMessage('10001', '新密码至少 8 位', 400)).toBe('新密码至少 8 位')
    expect(resolveErrorMessage('70005', '动态码不正确', 429)).toBe('动态码不正确')
    // 没有后端 message 时回退到本地码表
    expect(resolveErrorMessage('10002', null, 401)).toBe('登录状态无效，请重新登录')
  })

  it('未知业务码回退到 HTTP 文案，再回退到后端 message', () => {
    expect(resolveErrorMessage('99999', 'internal detail', 500)).toBe('服务内部错误，请稍后重试')
    expect(resolveErrorMessage('99999', '后端说明')).toBe('后端说明')
    expect(resolveErrorMessage('99999', null)).toBe('请求失败，请稍后重试')
  })

  it('网络不可达（status=0）有专门文案', () => {
    expect(resolveErrorMessage(undefined, undefined, 0)).toContain('网络')
  })

  it('登录态失效判定', () => {
    expect(isAuthError('10002')).toBe(true)
    expect(isAuthError('10009')).toBe(true)
    expect(isAuthError(undefined, 401)).toBe(true)
    expect(isAuthError('40002')).toBe(false)
  })

  it('区分「可刷新」与「不可刷新」的认证错误', () => {
    // 只有 10002 才刷新
    expect(isRefreshableAuthError('10002', 401)).toBe(true)
    // 令牌重放绝不能刷新，否则会无限循环
    expect(isRefreshableAuthError('10009', 401)).toBe(false)
    // 需要先绑定动态码，刷新也没用
    expect(isRefreshableAuthError('10008', 401)).toBe(false)
    expect(isTokenReused('10009')).toBe(true)
    expect(isTokenReused('10002')).toBe(false)
    expect(isMfaRequired('10008')).toBe(true)
    expect(isMfaRequired('10009')).toBe(false)
  })

  it('成功码判定：后端是字符串 "0"', () => {
    expect(isSuccessCode('0')).toBe(true)
    expect(isSuccessCode(0)).toBe(true)
    expect(isSuccessCode('10002')).toBe(false)
    expect(isSuccessCode(undefined)).toBe(false)
  })

  it('normalizeCode 兼容数字与字符串', () => {
    expect(normalizeCode('10002')).toBe('10002')
    expect(normalizeCode(10002)).toBe('10002')
    expect(normalizeCode(undefined)).toBe('')
    expect(normalizeCode(null)).toBe('')
  })
})
