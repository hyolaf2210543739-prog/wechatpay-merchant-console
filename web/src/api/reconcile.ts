import { get, getFile, post } from './http'
import { cleanParams } from './params'
import type {
  DiffCode,
  DiffHandlePayload,
  DiffStatusCode,
  ReconcileBatch,
  ReconcileBatchDetail,
  ReconcileDiff,
} from './types'

export async function listBatches(date: string): Promise<ReconcileBatch[]> {
  return get<ReconcileBatch[]>('/reconcile/batches', { params: cleanParams({ date }) })
}

export async function runReconcile(date: string): Promise<{ taskId: string; queuedAt: string }> {
  return post<{ taskId: string; queuedAt: string }>('/reconcile/run', { date })
}

export async function getBatch(id: string): Promise<ReconcileBatchDetail> {
  return get<ReconcileBatchDetail>(`/reconcile/batches/${encodeURIComponent(id)}`)
}

export interface DiffListQuery {
  code?: DiffCode | ''
  status?: DiffStatusCode | ''
}

export async function listDiffs(id: string, query: DiffListQuery = {}): Promise<ReconcileDiff[]> {
  return get<ReconcileDiff[]>(`/reconcile/batches/${encodeURIComponent(id)}/diffs`, {
    params: cleanParams(query),
  })
}

export async function handleDiff(id: string, payload: DiffHandlePayload): Promise<ReconcileDiff> {
  return post<ReconcileDiff>(`/reconcile/diffs/${encodeURIComponent(id)}/handle`, payload)
}

/** 下载对账报告（CSV），返回 Blob 由页面触发下载 */
export async function downloadReport(id: string): Promise<{ blob: Blob; filename: string | null }> {
  return getFile(`/reconcile/batches/${encodeURIComponent(id)}/report`, {
    params: { format: 'csv' },
  })
}
