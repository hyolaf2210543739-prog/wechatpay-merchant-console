import { createRouter, createWebHistory } from 'vue-router'
import { routes } from './routes'
import { createAuthGuard, formatDocumentTitle } from './guard'
import { setAuthLostHandler } from '@/api/http'
import { useAuthStore } from '@/stores/auth'

export const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

/**
 * 守卫依赖 Pinia store。router 在 main.ts 里 use(pinia) 之后才被安装，
 * 这里用惰性取值，避免模块初始化顺序问题。
 */
const guard = createAuthGuard({
  isAuthenticated: () => useAuthStore().isAuthenticated,
  hasPermission: (code) => useAuthStore().hasPermission(code),
})

router.beforeEach(guard)

router.afterEach((to) => {
  document.title = formatDocumentTitle(to.meta.title)
})

/** 刷新令牌彻底失效时（http 层回调）跳登录 */
export function installAuthLostHandler(): void {
  setAuthLostHandler(() => {
    const auth = useAuthStore()
    auth.reset()
    const current = router.currentRoute.value
    if (current.name !== 'login') {
      void router.replace({
        name: 'login',
        query: current.fullPath && current.fullPath !== '/' ? { redirect: current.fullPath } : undefined,
      })
    }
  })
}

export default router
