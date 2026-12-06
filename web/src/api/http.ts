/**
 * axios 实例与全局请求策略（对齐后端 `ApiResponse` / `GlobalExceptionHandler`）。
 *
 * 职责：
 * 1. 注入 Authorization（访问令牌只存在内存，永不写 localStorage）；
 * 2. 每个请求生成并透传 trace_id（X-Trace-Id），响应里的 trace_id 一并带出；
 * 3. 解包 `{code:string, message, data, trace_id}`，`code === "0"` 为成功；
 * 4. 错误码 → 中文文案（本地码表优先，后端 message 兜底）；
 * 5. 401 自动刷新：**单飞 + 等待队列**，并发 401 只发一次 `/auth/refresh`；
 *    但下列情况**绝不刷新**：
 *      - `10009` 令牌重放（TOKEN_REUSED）：整族令牌已作废，必须重新登录；
 *      - `10008` 需要先绑定动态码（MFA_REQUIRED）：刷新也没用，引导去绑定。
 */
import axios, {
  AxiosError,
  type AxiosAdapter,
  type AxiosInstance,
  type AxiosRequestConfig,
  type AxiosResponse,
  type InternalAxiosRequestConfig,
} from 'axios'
import {
  isMfaRequired,
  isRefreshableAuthError,
  isSuccessCode,
  isTokenReused,
  normalizeCode,
  resolveErrorMessage,
  MFA_REQUIRED,
  TOKEN_REUSED,
} from '@/utils/errorCode'
import { createTraceId } from '@/utils/id'
import { parseFilename } from '@/utils/download'
import type { ApiEnvelope, TokenPair } from './types'

/** 后端 API 前缀 */
export const API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? '/api/v1'

const TIMEOUT = Number(import.meta.env.VITE_API_TIMEOUT ?? 20000)

/** 业务/网络错误统一异常（code 为字符串，与后端一致） */
export class ApiError extends Error {
  readonly code: string
  readonly traceId: string
  readonly httpStatus?: number

  constructor(code: string, message: string, traceId = '', httpStatus?: number) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.traceId = traceId
    this.httpStatus = httpStatus
  }
}

/* ------------------------------------------------------------------ */
/* 令牌仓库：只存在于模块作用域（内存），不写 localStorage              */
/* ------------------------------------------------------------------ */

let accessToken: string | null = null
let refreshToken: string | null = null
let authLostHandler: (() => void) | null = null
let mfaRequiredHandler: (() => void) | null = null

const REFRESH_STORAGE_KEY = 'wxmc.refresh_token'
const refreshStorageMode = import.meta.env.VITE_REFRESH_TOKEN_STORAGE ?? 'session'

function readPersistedRefreshToken(): string | null {
  if (refreshStorageMode !== 'session') return null
  try {
    return globalThis.sessionStorage?.getItem(REFRESH_STORAGE_KEY) ?? null
  } catch {
    return null
  }
}

function persistRefreshToken(token: string | null): void {
  if (refreshStorageMode !== 'session') return
  try {
    if (token) globalThis.sessionStorage?.setItem(REFRESH_STORAGE_KEY, token)
    else globalThis.sessionStorage?.removeItem(REFRESH_STORAGE_KEY)
  } catch {
    /* 隐私模式下 sessionStorage 可能不可用，退化为纯内存 */
  }
}

export const tokenStore = {
  getAccessToken(): string | null {
    return accessToken
  },
  getRefreshToken(): string | null {
    return refreshToken
  },
  /** 页面刷新后从 sessionStorage 恢复刷新令牌（访问令牌仍然只能靠 refresh 换取） */
  restoreRefreshToken(): string | null {
    if (!refreshToken) refreshToken = readPersistedRefreshToken()
    return refreshToken
  },
  setTokens(pair: Pick<TokenPair, 'accessToken' | 'refreshToken'>): void {
    accessToken = pair.accessToken
    refreshToken = pair.refreshToken
    persistRefreshToken(pair.refreshToken)
  },
  clear(): void {
    accessToken = null
    refreshToken = null
    persistRefreshToken(null)
  },
}

/** 会话彻底失效时的回调（router 注册：跳登录页并清空 Pinia） */
export function setAuthLostHandler(handler: (() => void) | null): void {
  authLostHandler = handler
}

/** 需要先绑定动态码时的回调（router 注册：跳个人设置页） */
export function setMfaRequiredHandler(handler: (() => void) | null): void {
  mfaRequiredHandler = handler
}

/* ------------------------------------------------------------------ */
/* 实例                                                                */
/* ------------------------------------------------------------------ */

export const http: AxiosInstance = axios.create({
  baseURL: API_BASE_URL,
  timeout: TIMEOUT,
  withCredentials: true,
  headers: { 'Content-Type': 'application/json' },
})

/**
 * 刷新令牌专用裸实例：不挂拦截器，避免 401 → refresh → 401 的递归。
 * 单独导出便于测试里替换 adapter。
 */
export const authRefreshClient: AxiosInstance = axios.create({
  baseURL: API_BASE_URL,
  timeout: TIMEOUT,
  withCredentials: true,
  headers: { 'Content-Type': 'application/json' },
})

/** 允许外部（mock / 测试）替换请求适配器 */
export function setAdapter(adapter: AxiosAdapter): void {
  http.defaults.adapter = adapter
}

/* ------------------------------------------------------------------ */
/* 请求拦截：注入令牌与 trace_id                                       */
/* ------------------------------------------------------------------ */

function attachCommonHeaders(config: InternalAxiosRequestConfig): InternalAxiosRequestConfig {
  if (!config.headers) return config
  if (accessToken) config.headers.set('Authorization', `Bearer ${accessToken}`)
  if (!config.headers.get('X-Trace-Id')) config.headers.set('X-Trace-Id', createTraceId())
  config.headers.set('X-Requested-With', 'XMLHttpRequest')
  return config
}

http.interceptors.request.use((config) => attachCommonHeaders(config))

/* ------------------------------------------------------------------ */
/* 401 刷新：单飞 + 等待队列                                           */
/* ------------------------------------------------------------------ */

let refreshFlight: Promise<TokenPair> | null = null

/** 便于测试断言「并发 401 只刷新一次」 */
export const refreshStats = { refreshCalls: 0, queuedRetries: 0 }

function requestRefresh(): Promise<TokenPair> {
  const token = tokenStore.getRefreshToken()
  if (!token) {
    return Promise.reject(new ApiError('10002', resolveErrorMessage('10002'), '', 401))
  }
  refreshStats.refreshCalls += 1
  return authRefreshClient
    .post<ApiEnvelope<TokenPair>>('/auth/refresh', { refreshToken: token })
    .then((response) => {
      const envelope = response.data
      if (!isSuccessCode(envelope?.code) || !envelope?.data?.accessToken) {
        throw new ApiError(
          normalizeCode(envelope?.code) || '10002',
          resolveErrorMessage(envelope?.code, envelope?.message, response.status),
          envelope?.trace_id ?? '',
          response.status,
        )
      }
      tokenStore.setTokens({
        accessToken: envelope.data.accessToken,
        refreshToken: envelope.data.refreshToken,
      })
      return envelope.data
    })
}

/**
 * 单飞刷新：任意时刻最多一个刷新请求在飞，其余调用复用同一个 Promise。
 * 刷新失败时统一清会话并触发 onAuthLost，所有等待者一起失败。
 */
export function refreshAccessToken(): Promise<TokenPair> {
  if (!refreshFlight) {
    refreshFlight = requestRefresh().finally(() => {
      refreshFlight = null
    })
  }
  return refreshFlight
}

function isRefreshing(): boolean {
  return refreshFlight !== null
}

/** 会话失效：清空 + 通知上层跳登录 */
function handleAuthLost(): void {
  tokenStore.clear()
  try {
    authLostHandler?.()
  } catch {
    /* 回调里再抛错不应影响请求链 */
  }
}

/** 需要先绑定动态码：不清会话，引导用户去绑定 */
function handleMfaRequired(): void {
  try {
    mfaRequiredHandler?.()
  } catch {
    /* 同上 */
  }
}

interface RetryableConfig extends InternalAxiosRequestConfig {
  /** 内部标记：已重试过，避免死循环 */
  __wxmcRetried?: boolean
  /** 内部标记：该请求不参与自动刷新（登录/刷新接口本身） */
  __wxmcSkipAuthRefresh?: boolean
}

function canRetry(config: RetryableConfig | undefined): config is RetryableConfig {
  return !!config && !config.__wxmcRetried && !config.__wxmcSkipAuthRefresh
}

/**
 * 401 后：等待（或发起）刷新，然后重放原请求。
 * 并发场景下所有请求等的是同一个 refreshFlight。
 */
async function retryAfterRefresh(config: RetryableConfig): Promise<AxiosResponse> {
  config.__wxmcRetried = true
  await refreshAccessToken()
  refreshStats.queuedRetries += 1
  return http.request(config)
}

/* ------------------------------------------------------------------ */
/* 响应拦截：解包 + 错误映射                                           */
/* ------------------------------------------------------------------ */

function toApiError(source: unknown, httpStatus?: number): ApiError {
  if (source instanceof ApiError) return source
  const envelope = (source as Partial<ApiEnvelope<unknown>> | undefined) ?? undefined
  const code = normalizeCode(envelope?.code) || '10007'
  return new ApiError(
    code,
    resolveErrorMessage(code, envelope?.message ?? null, httpStatus),
    envelope?.trace_id ?? '',
    httpStatus,
  )
}

http.interceptors.response.use(
  async (response: AxiosResponse) => {
    // 文件下载 / 二进制响应原样返回
    if (response.config.responseType === 'blob' || response.config.responseType === 'arraybuffer') {
      return response
    }

    const envelope = response.data as ApiEnvelope<unknown> | undefined
    if (!envelope || typeof envelope !== 'object' || envelope.code === undefined) {
      throw new ApiError('10007', '响应格式不正确，请联系后端确认接口契约', '', response.status)
    }

    if (isSuccessCode(envelope.code)) return response

    // 后端契约要求 code!=="0" 时用 4xx/5xx，这里兜底处理"2xx 但业务失败"的异常情况
    const code = normalizeCode(envelope.code)
    const error = new ApiError(
      code,
      resolveErrorMessage(code, envelope.message, response.status),
      envelope.trace_id ?? '',
      response.status,
    )
    if (isTokenReused(code)) {
      handleAuthLost()
      throw error
    }
    if (isMfaRequired(code)) {
      handleMfaRequired()
      throw error
    }
    throw error
  },
  async (error: unknown) => {
    if (!axios.isAxiosError(error)) return Promise.reject(toApiError(error))

    const axiosError = error as AxiosError<ApiEnvelope<unknown>>
    const config = axiosError.config as RetryableConfig | undefined
    const status = axiosError.response?.status
    const envelope = axiosError.response?.data
    const code = normalizeCode(envelope?.code)

    // 网络层 / 超时
    if (!axiosError.response) {
      const message =
        axiosError.code === 'ECONNABORTED'
          ? '请求超时，请检查网络后重试'
          : '网络异常，请检查网络连接'
      return Promise.reject(new ApiError('', message, '', status))
    }

    // 令牌重放：整族作废，清会话并且**不重试**
    if (isTokenReused(code)) {
      handleAuthLost()
      return Promise.reject(
        new ApiError(TOKEN_REUSED, resolveErrorMessage(TOKEN_REUSED), envelope?.trace_id ?? '', status),
      )
    }

    // 需要先绑定动态码：不刷新、不清会话，引导去绑定
    if (isMfaRequired(code)) {
      handleMfaRequired()
      return Promise.reject(
        new ApiError(MFA_REQUIRED, resolveErrorMessage(MFA_REQUIRED), envelope?.trace_id ?? '', status),
      )
    }

    // 登录态无效 → 单飞刷新后重放
    if (isRefreshableAuthError(code, status) && canRetry(config)) {
      try {
        return await retryAfterRefresh(config)
      } catch {
        handleAuthLost()
        return Promise.reject(
          new ApiError('10002', resolveErrorMessage('10002'), envelope?.trace_id ?? '', 401),
        )
      }
    }

    const finalCode = code || normalizeCode(status) || '10007'
    return Promise.reject(
      new ApiError(
        finalCode,
        resolveErrorMessage(finalCode, envelope?.message, status),
        envelope?.trace_id ?? '',
        status,
      ),
    )
  },
)

/** 供测试重置内部状态 */
export function resetHttpStateForTest(): void {
  tokenStore.clear()
  refreshFlight = null
  refreshStats.refreshCalls = 0
  refreshStats.queuedRetries = 0
  authLostHandler = null
  mfaRequiredHandler = null
}

/* ------------------------------------------------------------------ */
/* 便捷方法                                                            */
/* ------------------------------------------------------------------ */

function unwrap<T>(response: AxiosResponse<ApiEnvelope<T>>): T {
  return response.data.data
}

export async function get<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
  return unwrap<T>(await http.get<ApiEnvelope<T>>(url, config))
}

export async function post<T>(
  url: string,
  data?: unknown,
  config?: AxiosRequestConfig,
): Promise<T> {
  return unwrap<T>(await http.post<ApiEnvelope<T>>(url, data, config))
}

export async function patch<T>(
  url: string,
  data?: unknown,
  config?: AxiosRequestConfig,
): Promise<T> {
  return unwrap<T>(await http.patch<ApiEnvelope<T>>(url, data, config))
}

export async function put<T>(
  url: string,
  data?: unknown,
  config?: AxiosRequestConfig,
): Promise<T> {
  return unwrap<T>(await http.put<ApiEnvelope<T>>(url, data, config))
}

export async function del<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
  return unwrap<T>(await http.delete<ApiEnvelope<T>>(url, config))
}

/** 文件下载：返回二进制与建议文件名 */
export async function getFile(
  url: string,
  config?: AxiosRequestConfig,
): Promise<{ blob: Blob; filename: string | null }> {
  const response = await http.get<Blob>(url, { ...config, responseType: 'blob' })
  const disposition = response.headers?.['content-disposition'] as string | undefined
  return { blob: response.data, filename: parseFilename(disposition, '') || null }
}

/** 主动标记「本次调用不参与 401 自动刷新」（登录、刷新令牌自身） */
export function skipAuthRefresh(config: AxiosRequestConfig = {}): AxiosRequestConfig {
  return { ...config, __wxmcSkipAuthRefresh: true } as AxiosRequestConfig
}

/** 是否正在刷新令牌（UI 可据此显示「正在续期会话」） */
export const isRefreshingToken = isRefreshing

export default http
