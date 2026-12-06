<template>
  <div class="ds-badge">
    <span class="ds-badge__label">本页数据来自</span>
    <el-tag
      v-for="source in sources"
      :key="source"
      :type="dictOf('orderSource', source).effect"
      size="small"
      effect="plain"
    >
      {{ dictOf('orderSource', source).label }}
    </el-tag>
    <span v-if="sources.length === 0" class="text-secondary">暂无来源记录</span>
    <el-divider direction="vertical" />
    <span class="ds-badge__label">对账核对</span>
    <el-link type="primary" :underline="false" class="ds-badge__hint" @click="goReconcile">
      <AppIcon name="link" :size="13" />
      到对账中心比对渠道账单
    </el-link>
    <el-tooltip
      content="后端 OrderView 目前不下发对账状态，需按「账单日期 + 商户」到对账中心查看差异（D01~D07）。"
      placement="top"
    >
      <AppIcon name="warning" :size="13" class="ds-badge__warn" />
    </el-tooltip>
  </div>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'
import AppIcon from './AppIcon.vue'
import { dictOf } from '@/utils/dict'
import type { OrderSource } from '@/api/types'

/**
 * 可核对性徽标（企划书 13.6）：明确告诉运营「这条数据是哪来的」。
 * 来源取自订单状态时间线的 source 字段（CALLBACK/QUERY/MANUAL/RECONCILE）。
 */
withDefaults(
  defineProps<{
    sources: OrderSource[]
  }>(),
  {},
)

const router = useRouter()

function goReconcile(): void {
  void router.push('/reconcile')
}
</script>

<style scoped>
.ds-badge {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ds-badge__label {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
}

.ds-badge__hint {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 12px;
}

.ds-badge__warn {
  color: var(--wxmc-warning);
}
</style>
