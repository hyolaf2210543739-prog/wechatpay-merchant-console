<template>
  <div class="ds-badge">
    <span class="ds-badge__label">本页数据来自</span>
    <el-tag
      v-for="source in sources"
      :key="source"
      :type="dictOf('stateSource', source).effect"
      size="small"
      effect="plain"
    >
      {{ dictOf('stateSource', source).label }}
    </el-tag>
    <span v-if="sources.length === 0" class="text-secondary">暂无来源记录</span>
    <el-divider direction="vertical" />
    <span class="ds-badge__label">对账状态</span>
    <StatusTag kind="reconcileStatus" :status="reconcileStatus" />
    <el-tooltip
      v-if="batchId"
      :content="`对账批次号：${batchId}`"
      placement="top"
    >
      <span class="ds-badge__hint">
        <AppIcon name="link" :size="13" />
        批次可追溯
      </span>
    </el-tooltip>
  </div>
</template>

<script setup lang="ts">
import AppIcon from './AppIcon.vue'
import StatusTag from './StatusTag.vue'
import { dictOf } from '@/utils/dict'
import type { StateSource } from '@/api/types'

/**
 * 可核对性徽标（企划书 13.6）：明确告诉运营「这条数据是哪来的」，
 * 避免拿回调数据和账单数据混着看却不知道差异来源。
 */
withDefaults(
  defineProps<{
    sources: StateSource[]
    reconcileStatus: string
    batchId?: string | null
  }>(),
  { batchId: null },
)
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
  color: var(--el-color-primary);
}
</style>
