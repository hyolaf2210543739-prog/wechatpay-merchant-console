/**
 * 路由守卫：未登录跳登录、缺权限跳 403、已登录访问登录页回首页。
 */
import { describe, expect, it, vi } from 'vitest'
import type { NavigationGuardNext, RouteLocationNormalized } from 'vue-router'
import { createAuthGuard, formatDocumentTitle } from '@/router/guard'

interface GuardInput {
  authenticated: boolean
  permissions?: string[]
  mustChangePassword?: boolean
}

function makeTo(options: {
  name: string
  fullPath: string
  public?: boolean
  permission?: string
}): RouteLocationNormalized {
  return {
    name: options.name,
    fullPath: options.fullPath,
    path: options.fullPath,
    meta: { title: options.name, public: options.public, permission: options.permission },
  } as unknown as RouteLocationNormalized
}

async function runGuard(
  input: GuardInput,
  to: RouteLocationNormalized,
): Promise<unknown> {
  const guard = createAuthGuard({
    isAuthenticated: () => input.authenticated,
    hasPermission: (code) => (input.permissions ?? []).includes(code) || (input.permissions ?? []).includes('*'),
    mustChangePassword: () => input.mustChangePassword === true,
  })
  return new Promise((resolve) => {
    const next = vi.fn((value?: unknown) => resolve(value)) as unknown as NavigationGuardNext
    void guard(to, {} as RouteLocationNormalized, next)
  })
}

describe('路由守卫', () => {
  it('未登录访问受保护页面 → 跳登录并带 redirect', async () => {
    const result = await runGuard({ authenticated: false }, makeTo({ name: 'orders', fullPath: '/orders' }))
    expect(result).toEqual({ name: 'login', query: { redirect: '/orders' }, replace: true })
  })

  it('未登录访问首页不附加 redirect 参数', async () => {
    const result = await runGuard({ authenticated: false }, makeTo({ name: 'dashboard', fullPath: '/' }))
    expect(result).toEqual({ name: 'login', query: undefined, replace: true })
  })

  it('已登录但缺少权限点 → 跳 403', async () => {
    const result = await runGuard(
      { authenticated: true, permissions: ['order:read'] },
      makeTo({ name: 'audit', fullPath: '/audit', permission: 'audit:view' }),
    )
    expect(result).toEqual({ name: 'forbidden', replace: true })
  })

  it('已登录且有权限 → 放行', async () => {
    const result = await runGuard(
      { authenticated: true, permissions: ['audit:view'] },
      makeTo({ name: 'audit', fullPath: '/audit', permission: 'audit:view' }),
    )
    expect(result).toBeUndefined()
  })

  it('必须改密时，任何业务页面都被强制跳到改密页', async () => {
    const result = await runGuard(
      { authenticated: true, permissions: ['*'], mustChangePassword: true },
      makeTo({ name: 'orders', fullPath: '/orders', permission: 'order:read' }),
    )
    expect(result).toEqual({ name: 'change-password', replace: true })
  })

  it('必须改密时仍可访问改密页本身', async () => {
    const result = await runGuard(
      { authenticated: true, permissions: ['*'], mustChangePassword: true },
      makeTo({ name: 'change-password', fullPath: '/change-password', public: true }),
    )
    expect(result).toBeUndefined()
  })

  it('已登录访问登录页 → 回首页', async () => {
    const result = await runGuard(
      { authenticated: true, permissions: ['report:read'] },
      makeTo({ name: 'login', fullPath: '/login', public: true }),
    )
    expect(result).toEqual({ name: 'dashboard', replace: true })
  })

  it('未登录访问公开页 → 放行', async () => {
    const result = await runGuard({ authenticated: false }, makeTo({ name: 'login', fullPath: '/login', public: true }))
    expect(result).toBeUndefined()
  })

  it('document.title 带页面名与系统名', () => {
    expect(formatDocumentTitle('订单中心')).toBe('订单中心 · 微信支付多商户管理后台')
    expect(formatDocumentTitle()).toBe('微信支付多商户管理后台')
  })
})
