import { get, post } from './http'
import { cleanParams } from './params'
import type {
  CursorPage,
  RefundCreatePayload,
  RefundCreateResult,
  RefundListQuery,
  RefundQueryResult,
  RefundSummary,
} from './types'

export async function listRefunds(query: RefundListQuery = {}): Promise<CursorPage<RefundSummary>> {
  return get<CursorPage<RefundSummary>>('/refunds', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

export async function createRefund(payload: RefundCreatePayload): Promise<RefundCreateResult> {
  return post<RefundCreateResult>('/refunds', payload)
}

/** 大额退款复核 */
export async function approveRefund(outRefundNo: string, note: string): Promise<void> {
  await post<void>(`/refunds/${encodeURIComponent(outRefundNo)}/approve`, { note })
}

export async function queryRefund(outRefundNo: string): Promise<RefundQueryResult> {
  return post<RefundQueryResult>(`/refunds/${encodeURIComponent(outRefundNo)}/query`)
}
