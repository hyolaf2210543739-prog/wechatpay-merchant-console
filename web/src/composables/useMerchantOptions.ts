/** 商户下拉选项：只拉一次，供筛选器共用 */
import { ref } from 'vue'
import { listMerchants } from '@/api/merchants'
import type { MerchantView } from '@/api/types'

const merchants = ref<MerchantView[]>([])
const loaded = ref(false)
const loading = ref(false)

export function useMerchantOptions() {
  async function ensureLoaded(force = false): Promise<void> {
    if (loading.value) return
    if (loaded.value && !force) return
    loading.value = true
    try {
      merchants.value = await listMerchants({ limit: 100 })
      loaded.value = true
    } catch {
      merchants.value = []
    } finally {
      loading.value = false
    }
  }

  function nameOf(merchantId: number | string | null | undefined): string {
    if (merchantId === null || merchantId === undefined) return '—'
    return merchants.value.find((item) => String(item.id) === String(merchantId))?.merchantName ?? `商户 ${merchantId}`
  }

  return { merchants, loading, ensureLoaded, nameOf }
}
