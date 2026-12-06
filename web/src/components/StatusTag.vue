<template>
  <el-tag :type="entry.effect" :effect="effect" size="small" :disable-transitions="true">
    {{ entry.label }}
  </el-tag>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { dictOf, type DictKind } from '@/utils/dict'

const props = withDefaults(
  defineProps<{
    /** 字典种类：orderStatus / refundStatus / … */
    kind: DictKind
    status: string | null | undefined
    /** light 为浅底，dark 用于强调 */
    effect?: 'light' | 'dark' | 'plain'
  }>(),
  { effect: 'light' },
)

const entry = computed(() => dictOf(props.kind, props.status))
</script>
