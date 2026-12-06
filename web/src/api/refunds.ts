import { get, post } from './http'
import { cleanParams } from './params'
import type {
  CreateRefundPayload,
  CursorPage,
  RefundListQuery,
  RefundView,
} from './types'

export async function listRefunds(query: RefundListQuery = {}): Promise<CursorPage<RefundView>> {
  return get<CursorPage<RefundView>>('/refunds', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

/** 发起退款；返回退款单视图（requiresApproval=true 表示待双人复核） */
export async function createRefund(payload: CreateRefundPayload): Promise<RefundView> {
  return post<RefundView>('/refunds', payload)
}

/** 大额退款复核 */
export async function approveRefund(outRefundNo: string, note: string): Promise<RefundView> {
  return post<RefundView>(`/refunds/${encodeURIComponent(outRefundNo)}/approve`, { note })
}

/** 查询退款（主动向渠道确认） */
export async function queryRefund(outRefundNo: string): Promise<RefundView> {
  return post<RefundView>(`/refunds/${encodeURIComponent(outRefundNo)}/query`)
}
