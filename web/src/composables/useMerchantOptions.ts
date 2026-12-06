/** 商户下拉选项：只拉一次，供筛选器共用 */
import { ref } from 'vue'
import { listAllMerchants } from '@/api/merchants'
import type { Merchant } from '@/api/types'

const merchants = ref<Merchant[]>([])
const loaded = ref(false)
const loading = ref(false)

export function useMerchantOptions() {
  async function ensureLoaded(force = false): Promise<void> {
    if (loading.value) return
    if (loaded.value && !force) return
    loading.value = true
    try {
      merchants.value = await listAllMerchants()
      loaded.value = true
    } catch {
      merchants.value = []
    } finally {
      loading.value = false
    }
  }

  return { merchants, loading, ensureLoaded }
}
