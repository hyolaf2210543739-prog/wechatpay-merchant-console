<template>
  <div class="vt" :style="{ height: heightPx }">
    <div class="vt__header">
      <div
        v-for="col in columns"
        :key="col.key"
        class="vt__cell vt__cell--head"
        :class="cellClass(col)"
        :style="colStyle(col)"
      >
        {{ col.title }}
      </div>
    </div>

    <div ref="bodyRef" class="vt__body" @scroll="onScroll">
      <div v-if="rows.length === 0 && !loading" class="vt__empty">
        <slot name="empty">
          <el-empty :description="emptyText" :image-size="72" />
        </slot>
      </div>

      <div class="vt__spacer" :style="{ height: `${totalHeight}px` }">
        <div class="vt__window" :style="{ transform: `translateY(${offsetY}px)` }">
          <div
            v-for="(row, index) in visibleRows"
            :key="rowKeyOf(row, startIndex + index)"
            class="vt__row"
            :style="{ height: `${rowHeight}px` }"
            @click="emit('row-click', row)"
          >
            <div
              v-for="col in columns"
              :key="col.key"
              class="vt__cell"
              :class="cellClass(col)"
              :style="colStyle(col)"
            >
              <slot :name="`cell-${col.key}`" :row="row" :value="readCell(row, col.key)">
                {{ readCell(row, col.key) }}
              </slot>
            </div>
          </div>
        </div>
      </div>

      <div v-if="loading" class="vt__loading">
        <el-skeleton :rows="3" animated />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts" generic="T extends object">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { VirtualColumn } from '@/types/table'

/**
 * 轻量虚拟滚动表格。
 *
 * - 行数 ≤ threshold（默认 200）时全量渲染，行为与普通表格一致；
 * - 超过阈值只渲染可视窗口（含 overscan），DOM 节点数恒定，几千行也不卡；
 * - 列渲染通过具名插槽 `#cell-<key>` 定制，内部不用任何 innerHTML。
 */
const props = withDefaults(
  defineProps<{
    rows: T[]
    columns: VirtualColumn[]
    /** 行高（px），必须与 CSS 里的实际行高一致 */
    rowHeight?: number
    /** 组件总高度（px），含表头 */
    height?: number
    /** 触发虚拟滚动的阈值 */
    threshold?: number
    /** 上下额外渲染的行数，防止快速滚动露白 */
    overscan?: number
    loading?: boolean
    emptyText?: string
    /** 行主键，默认取 row.key / row.id */
    rowKey?: (row: T) => string
  }>(),
  {
    rowHeight: 46,
    height: 540,
    threshold: 200,
    overscan: 6,
    loading: false,
    emptyText: '暂无数据',
  },
)

const emit = defineEmits<{
  'row-click': [row: T]
  'reach-bottom': []
}>()

defineSlots<{
  [key: `cell-${string}`]: (props: { row: T; value: unknown }) => unknown
  empty?: () => unknown
}>()

const HEADER_HEIGHT = 40

const bodyRef = ref<HTMLElement | null>(null)
const scrollTop = ref(0)

const heightPx = computed(() => `${props.height}px`)
const viewportHeight = computed(() => Math.max(props.height - HEADER_HEIGHT, props.rowHeight))
const virtualEnabled = computed(() => props.rows.length > props.threshold)
const totalHeight = computed(() => props.rows.length * props.rowHeight)

const startIndex = computed(() => {
  if (!virtualEnabled.value) return 0
  return Math.max(0, Math.floor(scrollTop.value / props.rowHeight) - props.overscan)
})

const visibleCount = computed(() => {
  if (!virtualEnabled.value) return props.rows.length
  return Math.ceil(viewportHeight.value / props.rowHeight) + props.overscan * 2
})

const endIndex = computed(() => Math.min(props.rows.length, startIndex.value + visibleCount.value))
const offsetY = computed(() => startIndex.value * props.rowHeight)
const visibleRows = computed(() => props.rows.slice(startIndex.value, endIndex.value))

function colStyle(col: VirtualColumn): Record<string, string> {
  const style: Record<string, string> = {}
  if (col.width) {
    style.width = `${col.width}px`
    style.flex = '0 0 auto'
  } else {
    style.flex = '1 1 0'
    style.minWidth = `${col.minWidth ?? 90}px`
  }
  if (col.align === 'right') style.justifyContent = 'flex-end'
  if (col.align === 'center') style.justifyContent = 'center'
  return style
}

function cellClass(col: VirtualColumn): Record<string, boolean> {
  return {
    'vt__cell--num': col.align === 'right',
    'vt__cell--mono': col.mono === true,
    'vt__cell--ellipsis': col.ellipsis !== false,
  }
}

function readCell(row: T, key: string): unknown {
  return (row as Record<string, unknown>)[key]
}

function rowKeyOf(row: T, fallbackIndex: number): string {
  if (props.rowKey) return props.rowKey(row)
  const record = row as Record<string, unknown>
  const candidate = record.key ?? record.id ?? record.outTradeNo ?? record.outRefundNo
  return typeof candidate === 'string' || typeof candidate === 'number'
    ? String(candidate)
    : String(fallbackIndex)
}

function onScroll(event: Event): void {
  const target = event.target as HTMLElement
  scrollTop.value = target.scrollTop
  if (target.scrollTop + target.clientHeight >= target.scrollHeight - props.rowHeight * 2) {
    emit('reach-bottom')
  }
}

/** 重置到顶部（切换筛选条件时调用） */
function scrollToTop(): void {
  scrollTop.value = 0
  if (bodyRef.value) bodyRef.value.scrollTop = 0
}

// 数据整体被替换（例如换页/清空筛选）时回到顶部，避免停在空白区
watch(
  () => props.rows.length,
  (next, previous) => {
    if (next < previous) scrollToTop()
  },
)

onMounted(() => {
  if (bodyRef.value) bodyRef.value.scrollTop = 0
})

onBeforeUnmount(() => {
  bodyRef.value = null
})

defineExpose({ scrollToTop })
</script>

<style scoped>
.vt {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  overflow: hidden;
  background: #fff;
}

.vt__header {
  display: flex;
  height: 40px;
  flex: 0 0 40px;
  align-items: center;
  background: #f7f9fc;
  border-bottom: 1px solid var(--el-border-color-lighter);
  font-weight: 600;
  color: #4b5563;
  font-size: 13px;
}

.vt__body {
  position: relative;
  flex: 1 1 auto;
  overflow-y: auto;
  overflow-x: hidden;
}

.vt__spacer {
  position: relative;
  width: 100%;
}

.vt__window {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  will-change: transform;
}

.vt__row {
  display: flex;
  align-items: center;
  border-bottom: 1px solid #f1f4f8;
  cursor: pointer;
  transition: background-color 0.12s ease;
}

.vt__row:hover {
  background: #f5fbf7;
}

.vt__cell {
  display: flex;
  align-items: center;
  padding: 0 12px;
  font-size: 13px;
  min-width: 0;
  overflow: hidden;
}

.vt__cell--head {
  font-size: 13px;
}

.vt__cell--num {
  text-align: right;
}

.vt__cell--mono {
  font-family: var(--wxmc-mono);
  font-variant-numeric: tabular-nums;
}

.vt__cell--ellipsis > :deep(*) {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vt__empty {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  pointer-events: none;
}

.vt__loading {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  padding: 8px 16px;
  background: rgba(255, 255, 255, 0.92);
}
</style>
