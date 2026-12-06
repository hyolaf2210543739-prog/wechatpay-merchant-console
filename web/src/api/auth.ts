import { get, post, skipAuthRefresh, tokenStore } from './http'
import type {
  ChangePasswordPayload,
  CurrentUser,
  LoginPayload,
  LoginResult,
  MfaBindResult,
  MfaVerifyPayload,
  TokenPair,
} from './types'

/** 账号密码登录；requiresMfa=true 时用 challengeToken 继续第二步 */
export async function login(payload: LoginPayload): Promise<LoginResult> {
  const result = await post<LoginResult>('/auth/login', payload, skipAuthRefresh())
  if (!result.requiresMfa && result.accessToken && result.refreshToken) {
    tokenStore.setTokens({ accessToken: result.accessToken, refreshToken: result.refreshToken })
  }
  return result
}

/** 动态码校验（MFA 第二步） */
export async function verifyMfa(payload: MfaVerifyPayload): Promise<TokenPair> {
  const result = await post<TokenPair>('/auth/mfa/verify', payload, skipAuthRefresh())
  tokenStore.setTokens({ accessToken: result.accessToken, refreshToken: result.refreshToken })
  return result
}

/** 用刷新令牌换访问令牌（页面刷新后恢复会话） */
export async function refreshSession(): Promise<TokenPair> {
  const refreshToken = tokenStore.restoreRefreshToken()
  if (!refreshToken) throw new Error('no refresh token')
  const result = await post<TokenPair>('/auth/refresh', { refreshToken }, skipAuthRefresh())
  tokenStore.setTokens({ accessToken: result.accessToken, refreshToken: result.refreshToken })
  return result
}

/** 登出：后端要求带上刷新令牌以吊销整族令牌 */
export async function logout(): Promise<void> {
  const refreshToken = tokenStore.getRefreshToken()
  if (refreshToken) {
    try {
      await post<void>('/auth/logout', { refreshToken })
    } catch {
      /* 令牌已失效也要清本地态，不阻塞退出 */
    }
  }
  tokenStore.clear()
}

export async function fetchCurrentUser(): Promise<CurrentUser> {
  return get<CurrentUser>('/auth/me')
}

export async function changePassword(payload: ChangePasswordPayload): Promise<void> {
  await post<void>('/auth/password', payload)
}

/** 开启两步验证：拿 Base32 密钥 + otpauth 链接 */
export async function bindMfa(): Promise<MfaBindResult> {
  return post<MfaBindResult>('/auth/mfa/bind')
}

export async function confirmMfaBind(code: string): Promise<void> {
  await post<void>('/auth/mfa/bind/confirm', { code })
}
