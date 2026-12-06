<template>
  <span class="amount" :class="{ 'amount--muted': muted, 'amount--strong': strong }">
    {{ formatted }}
  </span>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { formatCents, type Cents } from '@/utils/money'

const props = withDefaults(
  defineProps<{
    /** 金额，单位「分」 */
    cents: Cents | null | undefined
    /** 正数是否显示 + */
    sign?: boolean
    /** 弱化显示（例如 0 值） */
    muted?: boolean
    /** 加粗（合计行） */
    strong?: boolean
  }>(),
  { sign: false, muted: false, strong: false },
)

const formatted = computed(() => formatCents(props.cents, { sign: props.sign }))
</script>

<style scoped>
.amount {
  font-family: var(--wxmc-mono);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.amount--muted {
  color: var(--wxmc-text-secondary);
}

.amount--strong {
  font-weight: 600;
}
</style>
