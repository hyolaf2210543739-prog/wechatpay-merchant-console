/**
 * 路由守卫（纯函数，便于单测）。
 *
 * 规则：
 * 1. 公开页（登录/改密）已登录时访问 → 回首页（改密页除外）；
 * 2. 未登录访问受保护页 → 跳登录并带 redirect；
 * 3. `/auth/me` 返回 mustChangePassword=true 时，**只放行改密页**，其余一律强制跳转；
 * 4. 已登录但缺少 meta.permission → 跳 /403。
 */
import type { NavigationGuard, RouteLocationNormalized } from 'vue-router'

export interface GuardDeps {
  isAuthenticated: () => boolean
  hasPermission: (code: string) => boolean
  /** 后端要求强制改密 */
  mustChangePassword?: () => boolean
}

const LOGIN_ROUTE = 'login'
const FORBIDDEN_ROUTE = 'forbidden'
const HOME_ROUTE = 'dashboard'
const CHANGE_PASSWORD_ROUTE = 'change-password'

function isPublic(to: RouteLocationNormalized): boolean {
  return to.meta.public === true
}

export function createAuthGuard(deps: GuardDeps): NavigationGuard {
  return (to, _from, next) => {
    const authenticated = deps.isAuthenticated()
    const needChangePassword = authenticated && (deps.mustChangePassword?.() ?? false)

    // 强制改密：除改密页外一律拦截
    if (needChangePassword && to.name !== CHANGE_PASSWORD_ROUTE) {
      next({ name: CHANGE_PASSWORD_ROUTE, replace: true })
      return
    }

    if (isPublic(to)) {
      if (to.name === LOGIN_ROUTE && authenticated) {
        next({ name: HOME_ROUTE, replace: true })
        return
      }
      next()
      return
    }

    if (!authenticated) {
      next({
        name: LOGIN_ROUTE,
        query: to.fullPath && to.fullPath !== '/' ? { redirect: to.fullPath } : undefined,
        replace: true,
      })
      return
    }

    const required = to.meta.permission
    if (required && !deps.hasPermission(required)) {
      next({ name: FORBIDDEN_ROUTE, replace: true })
      return
    }

    next()
  }
}

/** document.title 拼装 */
export function formatDocumentTitle(pageTitle?: string): string {
  const base = '微信支付多商户管理后台'
  return pageTitle ? `${pageTitle} · ${base}` : base
}
