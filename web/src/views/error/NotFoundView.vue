<template>
  <div class="error-page">
    <div class="error-page__code">404</div>
    <h1 class="error-page__title">页面不存在</h1>
    <p class="error-page__desc">
      链接可能已失效，或者该订单/商户/批次已被归档。请从左侧菜单重新进入。
    </p>
    <div class="error-page__actions">
      <el-button type="primary" @click="router.replace('/')">回到仪表盘</el-button>
      <el-button @click="router.back()">返回上一页</el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'

const router = useRouter()
</script>

<style scoped>
.error-page {
  padding: 64px 24px;
  text-align: center;
}

.error-page__code {
  font-family: var(--wxmc-mono);
  font-size: 72px;
  font-weight: 700;
  color: #cbd5e1;
  line-height: 1;
  letter-spacing: 2px;
}

.error-page__title {
  margin: 16px 0 8px;
  font-size: 20px;
}

.error-page__desc {
  color: var(--wxmc-text-secondary);
  font-size: 13px;
  max-width: 520px;
  margin: 0 auto 24px;
  line-height: 1.7;
}

.error-page__actions {
  display: flex;
  gap: 10px;
  justify-content: center;
}
</style>
