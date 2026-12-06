/**
 * axios 拦截器：响应解包、错误码映射、401 刷新单飞，
 * 以及 10009（令牌重放）/10008（需绑定动态码）的特殊处理。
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
  setMfaRequiredHandler,
  tokenStore,
} from '@/api/http'
import type { ApiEnvelope } from '@/api/types'

function envelope<T>(data: T, code = '0', message = 'ok'): ApiEnvelope<T> {
  return { code, message, data, trace_id: 'trace-test' }
}

function respond<T>(
  config: InternalAxiosRequestConfig,
  body: ApiEnvelope<T>,
  status = 200,
): AxiosResponse<ApiEnvelope<T>> {
  return { data: body, status, statusText: 'OK', headers: {}, config, request: {} }
}

/** 构造一个「HTTP 4xx + 业务码」的 axios 错误，模拟后端 GlobalExceptionHandler */
function rejectWith<T>(
  config: InternalAxiosRequestConfig,
  body: ApiEnvelope<T>,
  status: number,
): never {
  const response = respond(config, body, status)
  throw Object.assign(new Error(`Request failed with status code ${status}`), {
    isAxiosError: true,
    code: 'ERR_BAD_REQUEST',
    config,
    response,
  })
}

function authHeader(config: InternalAxiosRequestConfig): string {
  const raw = config.headers as unknown as { get?: (name: string) => unknown }
  const value = typeof raw.get === 'function' ? raw.get('Authorization') : undefined
  return typeof value === 'string' ? value : ''
}

beforeEach(() => {
  resetHttpStateForTest()
  setAuthLostHandler(null)
  setMfaRequiredHandler(null)
  vi.restoreAllMocks()
})

describe('响应解包与错误映射', () => {
  it('成功响应（code="0"）返回 data，并透传 32 位 trace_id 请求头', async () => {
    let capturedTrace = ''
    http.defaults.adapter = async (config) => {
      const raw = config.headers as unknown as { get?: (name: string) => unknown }
      capturedTrace = String(raw.get?.('X-Trace-Id') ?? '')
      return respond(config, envelope({ id: 1 }))
    }

    const data = await get<{ id: number }>('/merchants/1')
    expect(data).toEqual({ id: 1 })
    expect(capturedTrace).toHaveLength(32)
  })

  it('业务错误码转成中文 ApiError，且带上 trace_id（HTTP 4xx）', async () => {
    http.defaults.adapter = async (config) =>
      rejectWith(config, {
        code: '40002',
        message: 'refund amount exceeded',
        data: null,
        trace_id: 'trace-9',
      }, 400)

    await expect(get('/refunds')).rejects.toMatchObject({
      name: 'ApiError',
      code: '40002',
      message: '退款金额超出可退余额',
      traceId: 'trace-9',
    })
  })

  it('响应结构不符合契约时报错，不会静默通过', async () => {
    http.defaults.adapter = async (config) =>
      ({ data: { ok: true }, status: 200, statusText: 'OK', headers: {}, config, request: {} }) as AxiosResponse

    await expect(get('/orders')).rejects.toBeInstanceOf(ApiError)
  })

  it('网络不可达给出中文提示', async () => {
    http.defaults.adapter = async (config) => {
      throw Object.assign(new Error('Network Error'), { isAxiosError: true, code: 'ERR_NETWORK', config })
    }
    await expect(get('/orders')).rejects.toMatchObject({ message: '网络异常，请检查网络连接' })
  })
})

describe('401 刷新单飞', () => {
  it('并发两个 10002 只触发一次 /auth/refresh，并各自重放请求', async () => {
    let businessCalls = 0
    let refreshCalls = 0

    http.defaults.adapter = async (config) => {
      businessCalls += 1
      if (authHeader(config) === 'Bearer at_new') return respond(config, envelope({ ok: true }))
      return rejectWith(config, { code: '10002', message: 'unauthenticated', data: null, trace_id: 't1' }, 401)
    }

    authRefreshClient.defaults.adapter = async (config) => {
      refreshCalls += 1
      await new Promise((resolve) => setTimeout(resolve, 10))
      return respond(config, envelope({ accessToken: 'at_new', refreshToken: 'rt_new', expiresInSeconds: 1800 }))
    }

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })

    const [a, b] = await Promise.all([get<{ ok: boolean }>('/orders'), get<{ ok: boolean }>('/orders')])

    expect(a).toEqual({ ok: true })
    expect(b).toEqual({ ok: true })
    expect(refreshCalls).toBe(1)
    expect(refreshStats.refreshCalls).toBe(1)
    expect(refreshStats.queuedRetries).toBe(2)
    expect(businessCalls).toBe(4)
    expect(tokenStore.getAccessToken()).toBe('at_new')
    expect(tokenStore.getRefreshToken()).toBe('rt_new')
  })

  it('刷新失败：清空会话并触发登录跳转回调，不会无限重试', async () => {
    const onAuthLost = vi.fn()
    setAuthLostHandler(onAuthLost)

    http.defaults.adapter = async (config) =>
      rejectWith(config, { code: '10002', message: 'unauthenticated', data: null, trace_id: 't1' }, 401)

    authRefreshClient.defaults.adapter = async (config) =>
      rejectWith(config, { code: '10002', message: 'refresh invalid', data: null, trace_id: 't2' }, 401)

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })

    await expect(get('/orders')).rejects.toMatchObject({
      code: '10002',
      message: '登录状态无效，请重新登录',
    })
    expect(onAuthLost).toHaveBeenCalledTimes(1)
    expect(tokenStore.getAccessToken()).toBeNull()
    expect(tokenStore.getRefreshToken()).toBeNull()
  })
})

describe('10009 令牌重放 / 10008 需绑定动态码', () => {
  it('10009 立即清会话、不发起刷新，并给出「令牌已重用」文案', async () => {
    const onAuthLost = vi.fn()
    const onMfaRequired = vi.fn()
    setAuthLostHandler(onAuthLost)
    setMfaRequiredHandler(onMfaRequired)

    let refreshCalls = 0
    http.defaults.adapter = async (config) =>
      rejectWith(config, { code: '10009', message: 'token reused', data: null, trace_id: 't3' }, 401)
    authRefreshClient.defaults.adapter = async (config) => {
      refreshCalls += 1
      return respond(config, envelope({ accessToken: 'at_x', refreshToken: 'rt_x', expiresInSeconds: 1800 }))
    }

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })

    await expect(get('/orders')).rejects.toMatchObject({
      code: '10009',
      message: '令牌已重用，为保护账号安全请重新登录',
    })
    // 关键：令牌重放不允许再刷新（否则会一直循环）
    expect(refreshCalls).toBe(0)
    expect(onAuthLost).toHaveBeenCalledTimes(1)
    expect(onMfaRequired).not.toHaveBeenCalled()
    expect(tokenStore.getAccessToken()).toBeNull()
  })

  it('10008 不清会话、不刷新，触发「去绑定」回调并给出不同文案', async () => {
    const onAuthLost = vi.fn()
    const onMfaRequired = vi.fn()
    setAuthLostHandler(onAuthLost)
    setMfaRequiredHandler(onMfaRequired)

    let refreshCalls = 0
    http.defaults.adapter = async (config) =>
      rejectWith(config, { code: '10008', message: 'mfa required', data: null, trace_id: 't4' }, 401)
    authRefreshClient.defaults.adapter = async (config) => {
      refreshCalls += 1
      return respond(config, envelope({ accessToken: 'at_x', refreshToken: 'rt_x', expiresInSeconds: 1800 }))
    }

    tokenStore.setTokens({ accessToken: 'at_old', refreshToken: 'rt_old' })

    await expect(get('/orders')).rejects.toMatchObject({
      code: '10008',
      message: '请先绑定动态验证码后再继续',
    })
    expect(refreshCalls).toBe(0)
    expect(onMfaRequired).toHaveBeenCalledTimes(1)
    expect(onAuthLost).not.toHaveBeenCalled()
    // 会话保留，用户绑定后还能继续用
    expect(tokenStore.getAccessToken()).toBe('at_old')
  })

  it('两个特殊码的文案与普通 10002 不同', async () => {
    const messages = new Set<string>()
    for (const code of ['10002', '10008', '10009']) {
      resetHttpStateForTest()
      http.defaults.adapter = async (config) =>
        rejectWith(config, { code, message: 'x', data: null, trace_id: 't' }, 401)
      authRefreshClient.defaults.adapter = async (config) =>
        rejectWith(config, { code: '10002', message: 'x', data: null, trace_id: 't' }, 401)
      tokenStore.setTokens({ accessToken: 'at', refreshToken: 'rt' })
      const error = (await get('/orders').catch((e: unknown) => e)) as ApiError
      messages.add(error.message)
    }
    expect(messages.size).toBe(3)
  })
})
