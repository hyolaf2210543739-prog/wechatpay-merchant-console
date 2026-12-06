/**
 * 游标分页（cursor + limit）。
 *
 * 列表会**累积**多页数据（订单/审计这类大表配合虚拟滚动使用），
 * 同时保留 nextCursor，滚动到底部时继续拉下一页。
 */
import { computed, ref, type Ref } from 'vue'
import type { CursorPage } from '@/api/types'
import { ApiError } from '@/api/http'

export interface UseCursorPaginationOptions {
  pageSize?: number
}

export function useCursorPagination<T>(
  fetcher: (cursor: string | null, limit: number) => Promise<CursorPage<T>>,
  options: UseCursorPaginationOptions = {},
) {
  const pageSize = options.pageSize ?? 50

  const items = ref([]) as Ref<T[]>
  const loading = ref(false)
  const loadingMore = ref(false)
  const nextCursor = ref<string | null>(null)
  const errorMessage = ref('')
  const loadedPages = ref(0)

  const hasMore = computed(() => nextCursor.value !== null)
  const isEmpty = computed(() => !loading.value && items.value.length === 0)
  const count = computed(() => items.value.length)

  async function loadFirstPage(): Promise<void> {
    loading.value = true
    errorMessage.value = ''
    try {
      const page = await fetcher(null, pageSize)
      items.value = page.items
      nextCursor.value = page.nextCursor
      loadedPages.value = 1
    } catch (error) {
      errorMessage.value = error instanceof ApiError ? error.message : '加载失败，请稍后重试'
      items.value = []
      nextCursor.value = null
    } finally {
      loading.value = false
    }
  }

  async function loadMore(): Promise<void> {
    if (loading.value || loadingMore.value) return
    const cursor = nextCursor.value
    if (cursor === null) return
    loadingMore.value = true
    try {
      const page = await fetcher(cursor, pageSize)
      items.value = [...items.value, ...page.items]
      nextCursor.value = page.nextCursor
      loadedPages.value += 1
    } catch (error) {
      errorMessage.value = error instanceof ApiError ? error.message : '加载更多失败'
    } finally {
      loadingMore.value = false
    }
  }

  function reset(): void {
    items.value = []
    nextCursor.value = null
    loadedPages.value = 0
    errorMessage.value = ''
  }

  return {
    items,
    loading,
    loadingMore,
    nextCursor,
    hasMore,
    isEmpty,
    count,
    errorMessage,
    loadedPages,
    pageSize,
    loadFirstPage,
    loadMore,
    reset,
  }
}
