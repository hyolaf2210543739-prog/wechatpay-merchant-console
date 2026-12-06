import { get } from './http'
import type { SystemConfig, SystemHealth } from './types'

export async function fetchHealth(): Promise<SystemHealth> {
  return get<SystemHealth>('/system/health')
}

export async function fetchSystemConfig(): Promise<SystemConfig> {
  return get<SystemConfig>('/system/config')
}
