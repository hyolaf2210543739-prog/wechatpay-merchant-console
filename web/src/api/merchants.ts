import { get, patch, post } from './http'
import { cleanParams } from './params'
import type {
  CertView,
  CreateMerchantPayload,
  ImportCertPayload,
  MerchantStatus,
  MerchantType,
  MerchantView,
  PlatformCertView,
  SecretsStatus,
  UpdateMerchantPayload,
} from './types'

export interface MerchantListQuery {
  status?: MerchantStatus | ''
  keyword?: string
  limit?: number
}

/** 注意：商户列表返回**纯数组**，不是游标分页 */
export async function listMerchants(query: MerchantListQuery = {}): Promise<MerchantView[]> {
  return get<MerchantView[]>('/merchants', {
    params: cleanParams({ ...query, limit: query.limit ?? 100 }),
  })
}

export async function createMerchant(payload: CreateMerchantPayload): Promise<MerchantView> {
  return post<MerchantView>('/merchants', payload)
}

export async function getMerchant(id: number): Promise<MerchantView> {
  return get<MerchantView>(`/merchants/${id}`)
}

export async function updateMerchant(id: number, payload: UpdateMerchantPayload): Promise<MerchantView> {
  return patch<MerchantView>(`/merchants/${id}`, payload)
}

export async function enableMerchant(id: number): Promise<MerchantView> {
  return post<MerchantView>(`/merchants/${id}/enable`)
}

export async function disableMerchant(id: number, reason: string): Promise<MerchantView> {
  return post<MerchantView>(`/merchants/${id}/disable`, { reason })
}

export async function bindSubAppId(id: number, subAppId: string): Promise<MerchantView> {
  return post<MerchantView>(`/merchants/${id}/sub-app-id`, { subAppId })
}

/* ---- 证书 ---- */

export async function listMerchantCerts(id: number, includeRetired = false): Promise<CertView[]> {
  return get<CertView[]>(`/merchants/${id}/certs`, { params: { includeRetired } })
}

export async function importMerchantCert(id: number, payload: ImportCertPayload): Promise<CertView> {
  return post<CertView>(`/merchants/${id}/certs`, payload)
}

export async function revokeCert(certId: number, reason: string): Promise<void> {
  await post<void>(`/certs/${certId}/revoke`, { reason })
}

export async function listPlatformCerts(): Promise<PlatformCertView[]> {
  return get<PlatformCertView[]>('/platform-certs')
}

/** 立即刷新平台证书，返回刷新成功的商户数 */
export async function refreshPlatformCerts(): Promise<number> {
  return post<number>('/platform-certs/refresh')
}

/* ---- 商户密钥（APIv3 / AppSecret） ---- */

export async function setApiV3Key(merchantId: number, secret: string): Promise<void> {
  await post<void>(`/merchants/${merchantId}/api-v3-key`, { secret })
}

export async function setAppSecret(merchantId: number, secret: string): Promise<void> {
  await post<void>(`/merchants/${merchantId}/app-secret`, { secret })
}

/** 只回答「配没配」，不会回显任何密钥内容 */
export async function getSecretsStatus(merchantId: number): Promise<SecretsStatus> {
  return get<SecretsStatus>(`/merchants/${merchantId}/secrets/status`)
}

export type { MerchantType }
