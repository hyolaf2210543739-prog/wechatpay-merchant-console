import { get } from './http'
import { cleanParams } from './params'
import type { AuditListQuery, AuditView, ChainView, CodeLabel, CursorPage } from './types'

export async function listAuditLogs(query: AuditListQuery = {}): Promise<CursorPage<AuditView>> {
  return get<CursorPage<AuditView>>('/audit', {
    params: cleanParams({ ...query, limit: query.limit ?? 50 }),
  })
}

/** 校验哈希链：from/to 必须是 ISO-8601 Instant（后端 @RequestParam Instant） */
export async function verifyAuditChain(from: string, to: string): Promise<ChainView> {
  return get<ChainView>('/audit/verify', { params: cleanParams({ from, to }) })
}

/** 可选动作字典 */
export async function listAuditActions(): Promise<CodeLabel[]> {
  return get<CodeLabel[]>('/audit/actions')
}
