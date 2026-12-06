<template>
  <div class="empty-state">
    <el-empty :description="description" :image-size="imageSize">
      <slot />
    </el-empty>
  </div>
</template>

<script setup lang="ts">
withDefaults(
  defineProps<{
    description?: string
    imageSize?: number
  }>(),
  { description: '暂无数据', imageSize: 90 },
)
</script>

<style scoped>
.empty-state {
  padding: 24px 0;
}
</style>
