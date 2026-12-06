import { get, getFile } from './http'
import { cleanParams } from './params'
import type { DailyRow, DashboardView } from './types'

export async function fetchDashboard(): Promise<DashboardView> {
  return get<DashboardView>('/reports/dashboard')
}

export interface DailyReportQuery {
  /** YYYY-MM-DD（后端用 LocalDate 接收，不是 Instant） */
  from: string
  to: string
  merchantId?: number
  storeId?: number
}

export async function fetchDailyReport(query: DailyReportQuery): Promise<DailyRow[]> {
  return get<DailyRow[]>('/reports/daily', { params: cleanParams(query) })
}

/** 服务端导出（金额已在后端格式化为 CSV，避免前端二次口径） */
export async function exportDailyReport(
  query: DailyReportQuery,
): Promise<{ blob: Blob; filename: string | null }> {
  return getFile('/reports/daily/export', { params: cleanParams(query) })
}
