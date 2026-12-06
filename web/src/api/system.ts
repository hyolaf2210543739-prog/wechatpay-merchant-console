import { get } from './http'
import type { ConfigView, HealthView } from './types'

export async function fetchHealth(): Promise<HealthView> {
  return get<HealthView>('/system/health')
}

export async function fetchSystemConfig(): Promise<ConfigView> {
  return get<ConfigView>('/system/config')
}
