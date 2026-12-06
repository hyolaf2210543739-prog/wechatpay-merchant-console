import { get, patch, post } from './http'
import { cleanParams } from './params'
import type {
  CreateStorePayload,
  StoreView,
  UpdateStorePayload,
} from './types'

export interface StoreListQuery {
  /** 后端必填；缺失即 400/10001，所以前端也要求先选商户 */
  merchantId: number
  /** 默认 false，只返回启用的门店 */
  includeDisabled?: boolean
  limit?: number
}

/**
 * 门店列表（纯数组，不是游标分页）。
 * 越权访问他商户的门店会返回 403/70002。
 */
export async function listStores(query: StoreListQuery): Promise<StoreView[]> {
  return get<StoreView[]>('/stores', {
    params: cleanParams({
      merchantId: query.merchantId,
      includeDisabled: query.includeDisabled ?? false,
      limit: query.limit ?? 100,
    }),
  })
}

/** 新建门店：storeCode 必须 6~32 位 [A-Za-z0-9_-]，同商户内唯一 */
export async function createStore(payload: CreateStorePayload): Promise<StoreView> {
  return post<StoreView>('/stores', payload)
}

/**
 * 修改门店（改名 / 启停用）。
 * 注意：`storeCode` 故意不在可改字段里——它是业务侧对外的门店标识，改了历史报表就对不上。
 */
export async function updateStore(id: number, payload: UpdateStorePayload): Promise<StoreView> {
  return patch<StoreView>(`/stores/${id}`, payload)
}

/** 便捷封装：改名 */
export async function renameStore(id: number, storeName: string): Promise<StoreView> {
  return updateStore(id, { storeName })
}

/** 便捷封装：启用/停用 */
export async function setStoreStatus(id: number, status: StoreView['status']): Promise<StoreView> {
  return updateStore(id, { status })
}
