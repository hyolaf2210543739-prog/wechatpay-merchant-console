import { get } from './http'
import { cleanParams } from './params'
import type { AuditListQuery, AuditLogItem, AuditVerifyResult, CursorPage } from './types'

export async function listAuditLogs(query: AuditListQuery = {}): Promise<CursorPage<AuditLogItem>> {
  return get<CursorPage<AuditLogItem>>('/audit', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

export async function verifyAuditChain(from: string, to: string): Promise<AuditVerifyResult> {
  return get<AuditVerifyResult>('/audit/verify', { params: cleanParams({ from, to }) })
}
