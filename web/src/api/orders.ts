import { get, post } from './http'
import { cleanParams } from './params'
import type {
  CursorPage,
  OrderCreatePayload,
  OrderCreateResult,
  OrderDetail,
  OrderListQuery,
  OrderQueryResult,
  OrderSummary,
} from './types'

export async function listOrders(query: OrderListQuery = {}): Promise<CursorPage<OrderSummary>> {
  return get<CursorPage<OrderSummary>>('/orders', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

export async function getOrderDetail(outTradeNo: string): Promise<OrderDetail> {
  return get<OrderDetail>(`/orders/${encodeURIComponent(outTradeNo)}`)
}

export async function createOrder(payload: OrderCreatePayload): Promise<OrderCreateResult> {
  return post<OrderCreateResult>('/orders', payload)
}

export async function closeOrder(outTradeNo: string, reason: string): Promise<void> {
  await post<void>(`/orders/${encodeURIComponent(outTradeNo)}/close`, { reason })
}

export async function queryOrder(outTradeNo: string): Promise<OrderQueryResult> {
  return post<OrderQueryResult>(`/orders/${encodeURIComponent(outTradeNo)}/query`)
}
