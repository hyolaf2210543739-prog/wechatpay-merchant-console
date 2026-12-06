import { get, patch, post } from './http'
import { cleanParams } from './params'
import type {
  CursorPage,
  Merchant,
  MerchantCert,
  MerchantCertCreatePayload,
  MerchantCreatePayload,
  MerchantDetail,
  MerchantPatchPayload,
  PlatformCert,
} from './types'

export interface MerchantListQuery {
  cursor?: string | null
  limit?: number
  status?: string
  keyword?: string
}

export async function listMerchants(query: MerchantListQuery = {}): Promise<CursorPage<Merchant>> {
  return get<CursorPage<Merchant>>('/merchants', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

/** 下拉选择用：取前 100 个启用的商户 */
export async function listAllMerchants(keyword = ''): Promise<Merchant[]> {
  const page = await listMerchants({ limit: 100, status: 'ENABLED', keyword })
  return page.items
}

export async function createMerchant(payload: MerchantCreatePayload): Promise<Merchant> {
  return post<Merchant>('/merchants', payload)
}

export async function getMerchant(id: string): Promise<MerchantDetail> {
  return get<MerchantDetail>(`/merchants/${encodeURIComponent(id)}`)
}

export async function patchMerchant(id: string, payload: MerchantPatchPayload): Promise<Merchant> {
  return patch<Merchant>(`/merchants/${encodeURIComponent(id)}`, payload)
}

export async function enableMerchant(id: string): Promise<void> {
  await post<void>(`/merchants/${encodeURIComponent(id)}/enable`)
}

export async function disableMerchant(id: string, reason: string): Promise<void> {
  await post<void>(`/merchants/${encodeURIComponent(id)}/disable`, { reason })
}

export async function bindSubAppId(id: string, subAppId: string): Promise<void> {
  await post<void>(`/merchants/${encodeURIComponent(id)}/sub-app-id`, { subAppId })
}

export async function listMerchantCerts(id: string): Promise<MerchantCert[]> {
  return get<MerchantCert[]>(`/merchants/${encodeURIComponent(id)}/certs`)
}

export async function createMerchantCert(
  id: string,
  payload: MerchantCertCreatePayload,
): Promise<MerchantCert> {
  return post<MerchantCert>(`/merchants/${encodeURIComponent(id)}/certs`, payload)
}

export async function rotateCert(certId: string): Promise<MerchantCert> {
  return post<MerchantCert>(`/certs/${encodeURIComponent(certId)}/rotate`)
}

export async function revokeCert(certId: string, reason: string): Promise<void> {
  await post<void>(`/certs/${encodeURIComponent(certId)}/revoke`, { reason })
}

export async function listPlatformCerts(): Promise<PlatformCert[]> {
  return get<PlatformCert[]>('/platform-certs')
}
