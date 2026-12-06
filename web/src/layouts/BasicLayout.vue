<template>
  <div class="layout" :class="{ 'layout--collapsed': collapsed }">
    <aside class="layout__sidebar">
      <div class="brand">
        <span class="brand__logo">¥</span>
        <span v-show="!collapsed" class="brand__text">
          <strong>微信支付</strong>
          <small>多商户管理后台</small>
        </span>
      </div>

      <el-scrollbar class="layout__menu-scroll">
        <el-menu
          class="layout__menu"
          :default-active="activeMenu"
          :collapse="collapsed"
          :collapse-transition="false"
          unique-opened
          router
        >
          <el-menu-item v-for="item in menuItems" :key="item.path" :index="item.path">
            <AppIcon :name="item.icon" :size="17" />
            <template #title>{{ item.title }}</template>
          </el-menu-item>
        </el-menu>
      </el-scrollbar>

      <div v-show="!collapsed" class="layout__sidebar-foot">
        <span class="layout__env">{{ envLabel }}</span>
        <span class="layout__version">v{{ appVersion }}</span>
      </div>
    </aside>

    <div class="layout__main">
      <header class="layout__header">
        <div class="layout__header-left">
          <el-button text class="collapse-btn" :aria-label="collapsed ? '展开菜单' : '收起菜单'" @click="toggleSidebar">
            <AppIcon :name="collapsed ? 'chevron-right' : 'chevron-left'" :size="16" />
          </el-button>
          <el-breadcrumb separator="/">
            <el-breadcrumb-item :to="{ path: '/' }">首页</el-breadcrumb-item>
            <el-breadcrumb-item v-for="(crumb, index) in breadcrumbs" :key="`${crumb}-${index}`">
              {{ crumb }}
            </el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="layout__header-right">
          <el-tooltip content="刷新当前页数据" placement="bottom">
            <el-button text circle @click="reloadPage">
              <AppIcon name="refresh" :size="16" />
            </el-button>
          </el-tooltip>

          <el-dropdown trigger="click" @command="onUserCommand">
            <span class="user-chip">
              <span class="user-chip__avatar">{{ avatarText }}</span>
              <span class="user-chip__meta">
                <span class="user-chip__name">{{ auth.displayName }}</span>
                <span class="user-chip__role">{{ roleText }}</span>
              </span>
              <AppIcon name="chevron-right" :size="13" />
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="profile">个人设置</el-dropdown-item>
                <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>

      <main class="layout__content">
        <router-view v-slot="{ Component }">
          <transition name="fade" mode="out-in">
            <component :is="Component" />
          </transition>
        </router-view>
      </main>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import AppIcon from '@/components/AppIcon.vue'
import { MENU_ITEMS } from '@/router/routes'
import { useAppStore } from '@/stores/app'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const appStore = useAppStore()
const auth = useAuthStore()

const appVersion = '0.1.0'
const envLabel = computed(() => (import.meta.env.VITE_USE_MOCK === 'true' ? 'Mock 数据' : '生产接口'))

const collapsed = computed(() => appStore.sidebarCollapsed)

/** 菜单按权限点过滤：没有权限的模块直接不渲染 */
const menuItems = computed(() => MENU_ITEMS.filter((item) => auth.hasPermission(item.permission)))

const activeMenu = computed(() => {
  const configured = route.meta.activeMenu
  if (configured) return configured
  return route.path === '/' ? '/' : route.path
})

const breadcrumbs = computed(() => {
  const crumbs: string[] = []
  route.matched.forEach((record) => {
    const title = record.meta?.title
    if (title && record.path !== '/' && record.path !== '') crumbs.push(title)
  })
  if (crumbs.length === 0 && route.meta.title) crumbs.push(route.meta.title)
  return crumbs
})

const avatarText = computed(() => (auth.user?.displayName ?? 'U').slice(0, 1))
const roleText = computed(() => auth.roles.join(' / ') || '无角色')

const reloadToken = ref(0)
function reloadPage(): void {
  reloadToken.value += 1
  router.replace({ path: route.path, query: { ...route.query, _r: String(reloadToken.value) } })
}

function toggleSidebar(): void {
  appStore.toggleSidebar()
}

async function onUserCommand(command: string): Promise<void> {
  if (command === 'profile') {
    void router.push('/profile')
    return
  }
  if (command === 'logout') {
    try {
      await ElMessageBox.confirm('确认退出登录？退出后需要重新验证身份。', '退出登录', {
        confirmButtonText: '退出',
        cancelButtonText: '取消',
        type: 'warning',
      })
    } catch {
      return
    }
    await auth.logout()
    void router.replace({ name: 'login' })
  }
}
</script>

<style scoped>
.layout {
  display: flex;
  height: 100%;
  min-height: 100vh;
}

/* ---------- 侧边栏 ---------- */
.layout__sidebar {
  width: var(--wxmc-sidebar-width);
  flex: 0 0 var(--wxmc-sidebar-width);
  background: var(--wxmc-sidebar-bg);
  display: flex;
  flex-direction: column;
  transition: width 0.18s ease, flex-basis 0.18s ease;
  overflow: hidden;
}

.layout--collapsed .layout__sidebar {
  width: var(--wxmc-sidebar-collapsed-width);
  flex-basis: var(--wxmc-sidebar-collapsed-width);
}

.brand {
  height: var(--wxmc-header-height);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  background: var(--wxmc-sidebar-bg-deep);
  color: #fff;
  flex: none;
}

.brand__logo {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--el-color-primary);
  color: #fff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  flex: none;
}

.brand__text {
  display: flex;
  flex-direction: column;
  line-height: 1.15;
  white-space: nowrap;
}

.brand__text strong {
  font-size: 14px;
  letter-spacing: 0.3px;
}

.brand__text small {
  font-size: 11px;
  color: #8f9bad;
}

.layout__menu-scroll {
  flex: 1 1 auto;
}

.layout__menu {
  border-right: none;
  background: transparent;
  --el-menu-bg-color: transparent;
  --el-menu-text-color: var(--wxmc-sidebar-text);
  --el-menu-active-color: var(--wxmc-sidebar-text-active);
  --el-menu-hover-bg-color: rgba(255, 255, 255, 0.06);
}

.layout__menu :deep(.el-menu-item) {
  height: 44px;
  line-height: 44px;
  margin: 2px 8px;
  border-radius: 6px;
  font-size: 13.5px;
}

.layout__menu :deep(.el-menu-item.is-active) {
  background: var(--el-color-primary) !important;
  color: #fff !important;
  font-weight: 500;
}

.layout__menu :deep(.el-menu-item .app-icon) {
  margin-right: 10px;
}

.layout__menu :deep(.el-menu--collapse .el-menu-item) {
  justify-content: center;
}

.layout__sidebar-foot {
  flex: none;
  padding: 10px 16px;
  border-top: 1px solid rgba(255, 255, 255, 0.06);
  display: flex;
  justify-content: space-between;
  font-size: 11px;
  color: #7b8698;
}

/* ---------- 主区域 ---------- */
.layout__main {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.layout__header {
  height: var(--wxmc-header-height);
  flex: none;
  background: #fff;
  border-bottom: 1px solid var(--wxmc-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 18px 0 8px;
  gap: 12px;
}

.layout__header-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.collapse-btn {
  color: var(--wxmc-text-secondary);
}

.layout__header-right {
  display: flex;
  align-items: center;
  gap: 6px;
}

.user-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 8px;
  transition: background-color 0.15s ease;
  outline: none;
}

.user-chip:hover {
  background: #f4f6fa;
}

.user-chip__avatar {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  background: var(--el-color-primary);
  color: #fff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 600;
  flex: none;
}

.user-chip__meta {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
  max-width: 140px;
}

.user-chip__name {
  font-size: 13px;
  font-weight: 500;
}

.user-chip__role {
  font-size: 11px;
  color: var(--wxmc-text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.layout__content {
  flex: 1 1 auto;
  overflow: auto;
  padding: 18px 20px 28px;
}

@media (max-width: 900px) {
  .layout__sidebar {
    width: var(--wxmc-sidebar-collapsed-width);
    flex-basis: var(--wxmc-sidebar-collapsed-width);
  }

  .layout__content {
    padding: 14px 12px 24px;
  }
}
</style>
