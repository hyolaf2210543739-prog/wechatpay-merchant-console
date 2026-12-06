/**
 * 关键页面的渲染 smoke test。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import LoginView from '@/views/login/LoginView.vue'
import ForbiddenView from '@/views/error/ForbiddenView.vue'
import NotFoundView from '@/views/error/NotFoundView.vue'
import BasicLayout from '@/layouts/BasicLayout.vue'
import { useAuthStore } from '@/stores/auth'
import { permissionDirective } from '@/directives/permission'
import type { CurrentUser } from '@/api/types'

const Empty = { template: '<div />' }

async function makeRouter(path = '/login'): Promise<Router> {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'dashboard', component: Empty, meta: { title: '仪表盘' } },
      { path: '/login', name: 'login', component: LoginView, meta: { title: '登录', public: true } },
      { path: '/403', name: 'forbidden', component: ForbiddenView, meta: { title: '无权限' } },
      { path: '/orders', name: 'orders', component: Empty, meta: { title: '订单中心' } },
      { path: '/:pathMatch(.*)*', name: 'not-found', component: NotFoundView },
    ],
  })
  await router.push(path)
  await router.isReady()
  return router
}

function loginAs(permissions: string[]): void {
  const store = useAuthStore()
  const profile: CurrentUser = {
    userId: 1,
    username: 'admin',
    displayName: '超级管理员',
    mfaBound: true,
    mustChangePassword: false,
    roles: ['SUPER_ADMIN'],
    permissions,
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
  }
  store.applyProfile(profile)
}

beforeEach(() => {
  setActivePinia(createPinia())
})

describe('登录页', () => {
  it('渲染账号密码表单与演示账号提示', async () => {
    const router = await makeRouter()
    const wrapper = mount(LoginView, { global: { plugins: [router, ElementPlus], directives: { permission: permissionDirective } } })

    expect(wrapper.find('.login-card__title').text()).toBe('账号登录')
    expect(wrapper.text()).toContain('请使用后台账号登录')
    expect(wrapper.findAll('input')).toHaveLength(2)
    expect(wrapper.text()).toContain('访问令牌仅保存在内存中')
  })
})

describe('错误页', () => {
  it('403 页展示无权限说明与返回入口', async () => {
    const router = await makeRouter('/403')
    setActivePinia(createPinia())
    const store = useAuthStore()
    store.applyProfile({
      userId: 5,
      username: 'demo',
      displayName: '演示账号',
      mfaBound: false,
      mustChangePassword: false,
      roles: ['OPERATOR'],
      permissions: ['order:read'],
      dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
    })

    const wrapper = mount(ForbiddenView, { global: { plugins: [router, ElementPlus], directives: { permission: permissionDirective } } })
    expect(wrapper.find('.error-page__code').text()).toBe('403')
    expect(wrapper.text()).toContain('没有访问权限')
    expect(wrapper.text()).toContain('演示账号')
  })

  it('404 页渲染', async () => {
    const router = await makeRouter('/404')
    const wrapper = mount(NotFoundView, { global: { plugins: [router, ElementPlus], directives: { permission: permissionDirective } } })
    expect(wrapper.find('.error-page__code').text()).toBe('404')
    expect(wrapper.text()).toContain('页面不存在')
  })
})

describe('主框架', () => {
  it('菜单按权限点过滤，并展示当前用户', async () => {
    const router = await makeRouter('/orders')
    setActivePinia(createPinia())
    loginAs(['report:read', 'order:read'])

    const wrapper = mount(BasicLayout, { global: { plugins: [router, ElementPlus], directives: { permission: permissionDirective } } })
    const menuText = wrapper.find('.layout__menu').text()

    expect(menuText).toContain('仪表盘')
    expect(menuText).toContain('订单中心')
    // 没有权限的模块不渲染
    expect(menuText).not.toContain('审计日志')
    expect(menuText).not.toContain('用户管理')
    expect(wrapper.find('.user-chip__name').text()).toBe('超级管理员')
  })
})
