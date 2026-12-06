/**
 * Mock 适配器：以 axios adapter 的形式拦截全部请求。
 *
 * 只在 VITE_USE_MOCK=true 时由 main.ts 动态 import 安装，
 * 生产环境不会加载这段代码（独立 chunk）。
 */
import { AxiosError, type AxiosAdapter, type AxiosInstance, type InternalAxiosRequestConfig } from 'axios'
import { API_BASE_URL } from '../http'
import { buildResponse, matchRoute, type MockRequest, type MockResponsePayload } from './handlers'

/** Mock 响应延迟，模拟真实网络，便于观察 loading 态 */
const DEFAULT_DELAY = Number(import.meta.env.VITE_MOCK_DELAY ?? 260)

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

function normalizeHeaders(config: InternalAxiosRequestConfig): Record<string, string> {
  const output: Record<string, string> = {}
  const raw = config.headers as unknown
  const entries: Array<[string, unknown]> =
    raw && typeof (raw as { toJSON?: () => unknown }).toJSON === 'function'
      ? Object.entries((raw as { toJSON: () => Record<string, unknown> }).toJSON())
      : raw && typeof raw === 'object'
        ? Object.entries(raw as Record<string, unknown>)
        : []
  for (const [key, value] of entries) {
    if (value === undefined || value === null) continue
    output[key.toLowerCase()] = Array.isArray(value) ? value.join(', ') : String(value)
  }
  return output
}

/** 解析 URL 上的查询串（契约里的 `?limit=` 这类写法必须支持） */
function parseUrlQuery(url: string | undefined): Record<string, string> {
  const query: Record<string, string> = {}
  if (!url) return query
  const queryIndex = url.indexOf('?')
  if (queryIndex < 0) return query
  const search = new URLSearchParams(url.slice(queryIndex + 1))
  search.forEach((value, key) => {
    query[key] = value
  })
  return query
}

function normalizeQuery(config: InternalAxiosRequestConfig): Record<string, string> {
  const query: Record<string, string> = parseUrlQuery(config.url)
  const params = config.params as Record<string, unknown> | undefined
  if (params && typeof params === 'object') {
    for (const [key, value] of Object.entries(params)) {
      if (value === undefined || value === null || value === '') continue
      query[key] = String(value)
    }
  }
  return query
}

function normalizeBody(config: InternalAxiosRequestConfig): Record<string, unknown> {
  const data = config.data as unknown
  if (data === undefined || data === null || data === '') return {}
  if (typeof data === 'string') {
    try {
      const parsed = JSON.parse(data) as unknown
      return parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : {}
    } catch {
      return {}
    }
  }
  if (typeof data === 'object') return data as Record<string, unknown>
  return {}
}

/** 把绝对 URL / 带 baseURL 的 URL 还原成路由表里的相对路径 */
export function normalizePath(url: string): string {
  let path = url
  if (/^https?:\/\//i.test(path)) {
    try {
      path = new URL(path).pathname
    } catch {
      /* 保底：继续用原串匹配 */
    }
  }
  const queryIndex = path.indexOf('?')
  if (queryIndex >= 0) path = path.slice(0, queryIndex)
  if (API_BASE_URL && path.startsWith(API_BASE_URL)) path = path.slice(API_BASE_URL.length)
  if (!path.startsWith('/')) path = `/${path}`
  return path.replace(/\/{2,}/g, '/')
}

function toAxiosResponse(
  config: InternalAxiosRequestConfig,
  payload: MockResponsePayload,
): ReturnType<AxiosAdapter> {
  const response = {
    data: payload.body,
    status: payload.status,
    statusText: payload.status === 200 ? 'OK' : 'ERROR',
    headers: payload.headers ?? { 'content-type': 'application/json;charset=utf-8' },
    config,
    request: {},
  }

  if (config.responseType === 'blob' && typeof payload.body === 'string') {
    const mime = (payload.headers?.['content-type'] ?? 'text/csv;charset=utf-8').split(';')[0]
    return Promise.resolve({ ...response, data: new Blob([payload.body], { type: mime }) })
  }

  if (payload.status >= 400) {
    return Promise.reject(
      new AxiosError(
        `Request failed with status code ${payload.status}`,
        payload.status >= 500 ? AxiosError.ERR_BAD_RESPONSE : AxiosError.ERR_BAD_REQUEST,
        config,
        {},
        response,
      ),
    )
  }

  return Promise.resolve(response)
}

export function createMockAdapter(delay = DEFAULT_DELAY): AxiosAdapter {
  return async (config: InternalAxiosRequestConfig) => {
    const method = (config.method ?? 'get').toUpperCase()
    const path = normalizePath(config.url ?? '')
    const request: MockRequest = {
      method,
      path,
      params: {},
      query: normalizeQuery(config),
      body: normalizeBody(config),
      headers: normalizeHeaders(config),
    }

    if (delay > 0) await sleep(delay * (0.6 + Math.random() * 0.8))

    const matched = matchRoute(method, path)
    if (!matched) {
      const payload: MockResponsePayload = {
        status: 404,
        body: {
          code: 10007,
          message: `Mock 未实现该接口：${method} ${path}`,
          data: null,
          trace_id: request.headers['x-trace-id'] ?? '',
        },
      }
      return toAxiosResponse(config, payload)
    }

    request.params = matched.params
    const payload = buildResponse(request, matched.handler)
    return toAxiosResponse(config, payload)
  }
}

/** 安装到指定 axios 实例 */
export function installMockAdapter(instance: AxiosInstance, delay = DEFAULT_DELAY): void {
  instance.defaults.adapter = createMockAdapter(delay)
}

export const MOCK_DELAY = DEFAULT_DELAY
