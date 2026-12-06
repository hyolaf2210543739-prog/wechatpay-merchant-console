<template>
  <div class="error-page">
    <div class="error-page__code">403</div>
    <h1 class="error-page__title">没有访问权限</h1>
    <p class="error-page__desc">
      当前账号（{{ auth.displayName }}）缺少该页面的权限点。如需访问，请联系管理员调整角色。
    </p>
    <div class="error-page__actions">
      <el-button type="primary" @click="router.replace('/')">回到仪表盘</el-button>
      <el-button @click="router.back()">返回上一页</el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const auth = useAuthStore()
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
  color: var(--el-color-primary);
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
