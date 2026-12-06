import { get, post } from './http'
import { cleanParams } from './params'
import type {
  CursorPage,
  CreateOrderPayload,
  OrderListQuery,
  OrderView,
  PrepayView,
} from './types'

/**
 * 订单列表。状态支持多选，按 `status=PAID,REFUNDING` 传（Spring 会拆成 List）。
 */
export async function listOrders(query: OrderListQuery = {}): Promise<CursorPage<OrderView>> {
  return get<CursorPage<OrderView>>('/orders', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

export async function getOrderDetail(outTradeNo: string): Promise<OrderView> {
  return get<OrderView>(`/orders/${encodeURIComponent(outTradeNo)}`)
}

export async function createOrder(payload: CreateOrderPayload): Promise<PrepayView> {
  return post<PrepayView>('/orders', payload)
}

/** 关单；返回更新后的订单视图 */
export async function closeOrder(outTradeNo: string, reason: string): Promise<OrderView> {
  return post<OrderView>(`/orders/${encodeURIComponent(outTradeNo)}/close`, { reason })
}

/** 主动查单；返回最新的订单视图（回调丢失时靠它补齐状态） */
export async function queryOrder(outTradeNo: string): Promise<OrderView> {
  return post<OrderView>(`/orders/${encodeURIComponent(outTradeNo)}/query`)
}

/** 重新发起支付（原 prepay_id 失效时） */
export async function reprepayOrder(outTradeNo: string): Promise<PrepayView> {
  return post<PrepayView>(`/orders/${encodeURIComponent(outTradeNo)}/reprepay`)
}
