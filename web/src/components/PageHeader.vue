<template>
  <div class="page-header">
    <div class="page-header__main">
      <div class="page-header__title-row">
        <el-button v-if="back" link class="page-header__back" @click="goBack">
          <AppIcon name="arrow-left" :size="16" />
          <span>返回</span>
        </el-button>
        <h1 class="page-header__title">{{ title }}</h1>
        <slot name="badge" />
      </div>
      <p v-if="description" class="page-header__desc">{{ description }}</p>
    </div>
    <div v-if="$slots.actions" class="page-header__actions">
      <slot name="actions" />
    </div>
  </div>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'
import AppIcon from './AppIcon.vue'

const props = withDefaults(
  defineProps<{
    title: string
    description?: string
    /** 是否显示返回按钮 */
    back?: boolean
  }>(),
  { description: '', back: false },
)

const router = useRouter()

function goBack(): void {
  if (window.history.length > 1) router.back()
  else void router.push('/')
}
</script>

<style scoped>
.page-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.page-header__title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.page-header__back {
  font-size: 13px;
  color: var(--wxmc-text-secondary);
}

.page-header__title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  letter-spacing: 0.2px;
}

.page-header__desc {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--wxmc-text-secondary);
}

.page-header__actions {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}
</style>
