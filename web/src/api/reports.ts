import { get } from './http'
import { cleanParams } from './params'
import type { DailyReportQuery, DailyReportRow, DashboardReport } from './types'

export async function fetchDashboard(): Promise<DashboardReport> {
  return get<DashboardReport>('/reports/dashboard')
}

export async function fetchDailyReport(query: DailyReportQuery = {}): Promise<DailyReportRow[]> {
  return get<DailyReportRow[]>('/reports/daily', { params: cleanParams(query) })
}
