/**
 * 全路由渲染集成测试：用真实路由表 + 真实 Mock 接口，把每个页面都挂载一遍。
 * 目的是抓「模板里访问了不存在字段」「组件导入错路径」这类只在运行时暴露的问题。
 */
import { beforeAll, describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import App from '@/App.vue'
import { routes } from '@/router/routes'
import { authRefreshClient, http, resetHttpStateForTest } from '@/api/http'
import { createMockAdapter } from '@/api/mock'
import { useAuthStore } from '@/stores/auth'
import { permissionDirective } from '@/directives/permission'

beforeAll(() => {
  http.defaults.adapter = createMockAdapter(0)
  authRefreshClient.defaults.adapter = createMockAdapter(0)
})

async function loginAndRouter(path: string): Promise<{ router: Router; wrapper: ReturnType<typeof mount> }> {
  resetHttpStateForTest()
  setActivePinia(createPinia())

  const auth = useAuthStore()
  const first = await auth.login('admin', 'demo123456')
  expect(first.requiresMfa).toBe(true)
  await auth.verifyMfa('123456')
  expect(auth.isAuthenticated).toBe(true)

  const router = createRouter({ history: createMemoryHistory(), routes })
  await router.push(path)
  await router.isReady()

  const wrapper = mount(App, { global: { plugins: [router, ElementPlus], directives: { permission: permissionDirective } } })
  await flushPromises()
  await new Promise((resolve) => setTimeout(resolve, 0))
  await flushPromises()
  return { router, wrapper }
}

interface Case {
  path: string
  expectText: string[]
}

const CASES: Case[] = [
  { path: '/', expectText: ['仪表盘', '今日交易金额', '交易趋势'] },
  { path: '/merchants', expectText: ['商户管理', '商户名称'] },
  { path: '/merchants/M0001', expectText: ['商户详情', '基本信息', '商户 API 证书'] },
  { path: '/orders', expectText: ['订单中心', '已加载'] },
  { path: '/orders/T', expectText: ['订单详情'] },
  { path: '/refunds', expectText: ['退款管理', '复核规则'] },
  { path: '/reconcile', expectText: ['对账中心', '账单日期'] },
  { path: '/reports', expectText: ['报表中心', '报表口径说明'] },
  { path: '/users', expectText: ['用户管理', '账号'] },
  { path: '/roles', expectText: ['角色与权限', '权限点'] },
  { path: '/audit', expectText: ['审计日志', '哈希链状态'] },
  { path: '/system', expectText: ['系统状态', '系统配置'] },
  { path: '/profile', expectText: ['个人设置', '修改密码'] },
  { path: '/403', expectText: ['403', '没有访问权限'] },
  { path: '/404', expectText: ['404', '页面不存在'] },
]

describe('全部路由可正常渲染（真实 Mock 数据）', () => {
  CASES.forEach((testCase) => {
    it(`${testCase.path} 渲染出关键内容`, async () => {
      const { wrapper } = await loginAndRouter(testCase.path)
      const text = wrapper.text()
      testCase.expectText.forEach((fragment) => {
        expect(text).toContain(fragment)
      })
      wrapper.unmount()
    })
  })

  it('订单列表通过 Mock 加载到数据并展示金额格式', async () => {
    const { wrapper } = await loginAndRouter('/orders')
    const text = wrapper.text()
    // 至少渲染出一条订单号（T + 日期 + 序号）
    expect(text).toMatch(/T\d{8}\d{6}/)
    // 金额统一 ¥ 前缀 + 千分位/两位小数
    expect(text).toMatch(/¥[\d,]+\.\d{2}/)
    wrapper.unmount()
  })

  it('未登录访问受保护路由会被守卫弹回登录页', async () => {
    resetHttpStateForTest()
    setActivePinia(createPinia())

    const { createAuthGuard } = await import('@/router/guard')
    const guard = createAuthGuard({
      isAuthenticated: () => false,
      hasPermission: () => false,
    })
    const result = await new Promise((resolve) => {
      void guard(
        { name: 'orders', fullPath: '/orders', path: '/orders', meta: { title: '订单' } } as never,
        {} as never,
        ((value?: unknown) => resolve(value)) as never,
      )
    })
    expect(result).toEqual({ name: 'login', query: { redirect: '/orders' }, replace: true })
  })
})
