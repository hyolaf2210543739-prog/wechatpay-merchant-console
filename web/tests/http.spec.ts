/**
 * axios 拦截器：响应解包、错误码映射、401 刷新单飞（并发只刷新一次）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { AxiosResponse, InternalAxiosRequestConfig } from 'axios'
import {
  ApiError,
  authRefreshClient,
  get,
  http,
  refreshStats,
  resetHttpStateForTest,
  setAuthLostHandler,
  tokenStore,
} from '@/api/http'
import type { ApiEnvelope } from '@/api/types'

function envelope<T>(data: T, code = 0, message = 'success'): ApiEnvelope<T> {
  return { code, message, data, trace_id: 'trace-test' }
}

function respond<T>(
  config: InternalAxiosRequestConfig,
  body: ApiEnvelope<T>,
  status = 200,
): AxiosResponse<ApiEnvelope<T>> {
  return { data: body, status, statusText: 'OK', headers: {}, config, request: {} }
}

function authHeader(config: InternalAxiosRequestConfig): string {
  const raw = config.headers as unknown as { get?: (name: string) => unknown }
  const value = typeof raw.get === 'function' ? raw.get('Authorization') : undefined
  return typeof value === 'string' ? value : ''
}

beforeEach(() => {
  resetHttpStateForTest()
  setAuthLostHandler(null)
  vi.restoreAllMocks()
})

describe('响应解包与错误映射', () => {
  it('成功响应直接返回 data，并透传 trace_id 请求头', async () => {
    let capturedTrace = ''
    http.defaults.adapter = async (config) => {
      const raw = config.headers as unknown as { get?: (name: string) => unknown }
      capturedTrace = String(raw.get?.('X-Trace-Id') ?? '')
      return respond(config, envelope({ id: 'M0001' }))
    }

    const data = await get<{ id: string }>('/merchants/M0001')
    expect(data).toEqual({ id: 'M0001' })
    expect(capturedTrace).toHaveLength(32)
  })

  it('业务错误码转成中文 ApiError，且带上 trace_id', async () => {
    http.defaults.adapter = async (config) =>
      respond(config, { code: 40002, message: 'insufficient balance', data: null, trace_id: 'trace-9' })

    await expect(get('/refunds')).rejects.toMatchObject({
      name: 'ApiError',
      code: 40002,
      message: '退款金额超出可退金额',
      traceId: 'trace-9',
    })
  })

  it('响应结构不符合契约时报错，不会静默通过', async () => {
    http.defaults.adapter = async (config) =>
      ({ data: { ok: true }, status: 200, statusText: 'OK', headers: {}, config, request: {} }) as AxiosResponse

    await expect(get('/orders')).rejects.toBeInstanceOf(ApiError)
  })
})

describe('401 刷新单飞', () => {
  it('并发两个 401 只触发一次 /auth/refresh，并各自重放请求', async () => {
    let businessCalls = 0
    let refreshCalls = 0

    http.defaults.adapter = async (config) => {
      businessCalls += 1
      if (authHeader(config) === 'Bearer at_new') {
        return respond(config, envelope({ ok: true }))
      }
      return respond(config, { code: 10004, message: 'token expired', data: null, trace_id: 't1' })
    }

    authRefreshClient.defaults.adapter = async (config) => {
      refreshCalls += 1
      // 模拟网络延迟，让两个请求真正并发地撞上 401
      await new Promise((resolve) => setTimeout(resolve, 10))
      return respond(
        config,
        envelope({ accessToken: 'at_new', refreshToken: 'rt_new', expiresIn: 1800 }),
      )
    }

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })

    const [a, b] = await Promise.all([get<{ ok: boolean }>('/orders'), get<{ ok: boolean }>('/orders')])

    expect(a).toEqual({ ok: true })
    expect(b).toEqual({ ok: true })
    expect(refreshCalls).toBe(1)
    expect(refreshStats.refreshCalls).toBe(1)
    expect(refreshStats.queuedRetries).toBe(2)
    // 首次两个请求 + 重放两个请求
    expect(businessCalls).toBe(4)
    // 新令牌已落到内存
    expect(tokenStore.getAccessToken()).toBe('at_new')
    expect(tokenStore.getRefreshToken()).toBe('rt_new')
  })

  it('HTTP 401 同样走刷新，重放时携带新令牌', async () => {
    const seen: string[] = []
    http.defaults.adapter = async (config) => {
      seen.push(authHeader(config))
      if (authHeader(config) === 'Bearer at_new') return respond(config, envelope('ok'))
      const response = respond(config, envelope(null), 401)
      throw Object.assign(new Error('Unauthorized'), {
        isAxiosError: true,
        config,
        response,
      })
    }

    authRefreshClient.defaults.adapter = async (config) =>
      respond(config, envelope({ accessToken: 'at_new', refreshToken: 'rt_new', expiresIn: 1800 }))

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })
    const result = await get<string>('/orders')
    expect(result).toBe('ok')
    expect(seen).toContain('Bearer at_new')
  })

  it('刷新失败：清空会话并触发登录跳转回调，不会无限重试', async () => {
    const onAuthLost = vi.fn()
    setAuthLostHandler(onAuthLost)

    http.defaults.adapter = async (config) =>
      respond(config, { code: 10004, message: 'token expired', data: null, trace_id: 't1' })

    authRefreshClient.defaults.adapter = async (config) =>
      respond(config, { code: 10005, message: 'refresh invalid', data: null, trace_id: 't2' })

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })

    await expect(get('/orders')).rejects.toMatchObject({ message: '会话已失效，请重新登录' })
    expect(onAuthLost).toHaveBeenCalledTimes(1)
    expect(tokenStore.getAccessToken()).toBeNull()
    expect(tokenStore.getRefreshToken()).toBeNull()
  })
})
