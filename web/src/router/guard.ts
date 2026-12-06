/**
 * 路由守卫（纯函数，便于单测）。
 *
 * 规则：
 * 1. 公开页（登录）已登录时访问 → 回首页；
 * 2. 未登录访问受保护页 → 跳登录并带 redirect；
 * 3. 已登录但缺少 meta.permission → 跳 /403。
 */
import type { NavigationGuard, RouteLocationNormalized } from 'vue-router'

export interface GuardDeps {
  isAuthenticated: () => boolean
  hasPermission: (code: string) => boolean
}

const LOGIN_ROUTE = 'login'
const FORBIDDEN_ROUTE = 'forbidden'
const HOME_ROUTE = 'dashboard'

function isPublic(to: RouteLocationNormalized): boolean {
  return to.meta.public === true
}

export function createAuthGuard(deps: GuardDeps): NavigationGuard {
  return (to, _from, next) => {
    if (isPublic(to)) {
      if (to.name === LOGIN_ROUTE && deps.isAuthenticated()) {
        next({ name: HOME_ROUTE, replace: true })
        return
      }
      next()
      return
    }

    if (!deps.isAuthenticated()) {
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
