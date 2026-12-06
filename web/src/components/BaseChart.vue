<template>
  <div ref="containerRef" class="base-chart" :style="{ height: heightStyle }">
    <el-empty v-if="failed" description="图表加载失败（当前环境不支持 Canvas）" :image-size="60" />
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { echarts, type EChartsOption } from '@/utils/echarts'

/**
 * ECharts 容器：按需引入的 echarts/core + 自动 resize + 卸载销毁。
 * 在无 Canvas 环境（jsdom / 老浏览器）下静默降级为占位，不影响页面其它部分。
 */
const props = withDefaults(
  defineProps<{
    option: EChartsOption
    height?: number | string
    loading?: boolean
  }>(),
  { height: 320, loading: false },
)

const containerRef = ref<HTMLDivElement | null>(null)
const failed = ref(false)

let chart: ReturnType<typeof echarts.init> | null = null
let observer: ResizeObserver | null = null

const heightStyle = computed(() =>
  typeof props.height === 'number' ? `${props.height}px` : props.height,
)

function render(): void {
  if (!chart) return
  chart.setOption(props.option, true)
  if (props.loading) chart.showLoading('default', { text: '加载中' })
  else chart.hideLoading()
}

/** 探测 Canvas 2D 可用性（jsdom / 老浏览器没有实现，直接降级而不是留一个空的动画循环） */
function canvasAvailable(): boolean {
  try {
    const canvas = document.createElement('canvas')
    if (typeof canvas.getContext !== 'function') return false
    return canvas.getContext('2d') !== null
  } catch {
    return false
  }
}

onMounted(() => {
  const el = containerRef.value
  if (!el) return
  if (!canvasAvailable()) {
    failed.value = true
    return
  }
  try {
    chart = echarts.init(el, undefined, { renderer: 'canvas' })
    render()
  } catch {
    failed.value = true
    chart = null
    return
  }
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(() => chart?.resize())
    observer.observe(el)
  }
})

watch(() => props.option, render, { deep: false })
watch(() => props.loading, render)

onBeforeUnmount(() => {
  observer?.disconnect()
  observer = null
  chart?.dispose()
  chart = null
})
</script>

<style scoped>
.base-chart {
  width: 100%;
}
</style>
