import { get, getFile, post } from './http'
import { cleanParams } from './params'
import type {
  BatchDetailView,
  BatchView,
  CodeLabel,
  DiffCode,
  DiffHandlePayload,
  DiffStatus,
  ReconcileDiffView,
  ReconcileRunResult,
} from './types'

/** 批次列表：date 必填（YYYY-MM-DD） */
export async function listBatches(date: string): Promise<BatchView[]> {
  return get<BatchView[]>('/reconcile/batches', { params: { date } })
}

/** 触发对账；返回本次任务的统计与失败明细 */
export async function runReconcile(date: string): Promise<ReconcileRunResult> {
  return post<ReconcileRunResult>('/reconcile/run', { date })
}

export async function getBatch(id: number): Promise<BatchDetailView> {
  return get<BatchDetailView>(`/reconcile/batches/${id}`)
}

export interface DiffListQuery {
  code?: DiffCode | ''
  /** 默认只返回未结案的差异 */
  onlyOpen?: boolean
}

export async function listDiffs(batchId: number, query: DiffListQuery = {}): Promise<ReconcileDiffView[]> {
  return get<ReconcileDiffView[]>(`/reconcile/batches/${batchId}/diffs`, {
    params: cleanParams({ code: query.code, onlyOpen: query.onlyOpen ?? true }),
  })
}

/** 处理差异：路径必须带 batchId（后端按批次校验数据范围） */
export async function handleDiff(
  batchId: number,
  diffId: number,
  payload: DiffHandlePayload,
): Promise<void> {
  await post<void>(`/reconcile/batches/${batchId}/diffs/${diffId}/handle`, payload)
}

/** 可选处理动作（含中文说明，由后端给出，避免前后端文案漂移） */
export async function listActions(): Promise<CodeLabel[]> {
  return get<CodeLabel[]>('/reconcile/actions')
}

/** 下载对账报告（CSV） */
export async function downloadReport(id: number): Promise<{ blob: Blob; filename: string | null }> {
  return getFile(`/reconcile/batches/${id}/report`, { params: { format: 'csv' } })
}

export type { DiffStatus }
