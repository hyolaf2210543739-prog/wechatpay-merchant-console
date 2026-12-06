<template>
  <div class="metric-card">
    <div class="metric-card__head">
      <span class="metric-card__title">{{ title }}</span>
      <span class="metric-card__icon" :class="`metric-card__icon--${tone}`">
        <AppIcon :name="icon" :size="16" />
      </span>
    </div>
    <div class="metric-card__value" :class="{ 'text-danger': tone === 'danger' }">
      <slot>{{ value }}</slot>
    </div>
    <div v-if="hint" class="metric-card__hint">{{ hint }}</div>
  </div>
</template>

<script setup lang="ts">
import AppIcon from './AppIcon.vue'

withDefaults(
  defineProps<{
    title: string
    value?: string
    hint?: string
    icon?: string
    tone?: 'primary' | 'success' | 'warning' | 'danger' | 'info'
  }>(),
  { value: '—', hint: '', icon: 'dashboard', tone: 'primary' },
)
</script>

<style scoped>
.metric-card {
  background: #fff;
  border-radius: 10px;
  padding: 16px 18px;
  box-shadow: 0 1px 2px rgba(16, 24, 40, 0.04), 0 1px 3px rgba(16, 24, 40, 0.06);
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 104px;
}

.metric-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.metric-card__title {
  font-size: 13px;
  color: var(--wxmc-text-secondary);
}

.metric-card__icon {
  width: 26px;
  height: 26px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.metric-card__icon--primary {
  background: #e8f9f0;
  color: #07c160;
}

.metric-card__icon--success {
  background: #e8f9f0;
  color: #07c160;
}

.metric-card__icon--warning {
  background: #fdf3e6;
  color: #e37318;
}

.metric-card__icon--danger {
  background: #fdecec;
  color: #e34d59;
}

.metric-card__icon--info {
  background: #eef2f7;
  color: #64748b;
}

.metric-card__value {
  font-family: var(--wxmc-mono);
  font-variant-numeric: tabular-nums;
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
}

.metric-card__hint {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
}
</style>
