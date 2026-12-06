/**
 * 门店下拉数据源。
 *
 * 门店挂在商户下面（`/stores?merchantId=` 必填），所以订单筛选器里
 * 必须「先选商户，再选门店」；商户变更时自动重新拉取并清空已选门店。
 */
import { ref, watch, type Ref } from 'vue'
import { listStores } from '@/api/stores'
import type { StoreView } from '@/api/types'
import { ApiError } from '@/api/http'

export function useStoreOptions(merchantId: Ref<number | null>, includeDisabled = false) {
  const stores = ref<StoreView[]>([])
  const loading = ref(false)
  const errorMessage = ref('')

  async function load(): Promise<void> {
    const current = merchantId.value
    if (current === null || current === undefined) {
      stores.value = []
      return
    }
    loading.value = true
    errorMessage.value = ''
    try {
      stores.value = await listStores({ merchantId: current, includeDisabled })
    } catch (error) {
      stores.value = []
      errorMessage.value = error instanceof ApiError ? error.message : '加载门店失败'
    } finally {
      loading.value = false
    }
  }

  function nameOf(storeId: number | null | undefined): string {
    if (storeId === null || storeId === undefined) return '—'
    return stores.value.find((item) => item.id === storeId)?.storeName ?? `门店 ${storeId}`
  }

  watch(merchantId, () => {
    void load()
  })

  return { stores, loading, errorMessage, load, nameOf }
}
