/**
 * v-permission 指令：无权限时按钮从 DOM 移除 / 或置灰。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h, withDirectives, type VNode } from 'vue'
import { permissionDirective } from '@/directives/permission'
import { useAuthStore } from '@/stores/auth'
import type { CurrentUser } from '@/api/types'

function grantUser(permissions: string[]): void {
  const store = useAuthStore()
  const profile: CurrentUser = {
    userId: 1,
    username: 'tester',
    displayName: '测试员',
    mfaBound: true,
    mustChangePassword: false,
    roles: ['OPERATOR'],
    permissions,
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
  }
  store.applyProfile(profile)
}

function buildComponent(): ReturnType<typeof defineComponent> {
  return defineComponent({
    setup() {
      const withPermission = (value: string | string[], modifiers: Record<string, boolean> = {}) => {
        const node: VNode = withDirectives(h('button', { id: value.toString() }, 'btn'), [
          [permissionDirective, value, undefined, modifiers],
        ])
        return node
      }
      return () =>
        h('div', [
          withPermission('order:fix'),
          withPermission('order:read'),
          withPermission(['refund:approve', 'order:read']),
          withPermission('merchant:manage', { disable: true }),
        ])
    },
  })
}

describe('v-permission 指令', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('有权限时保留按钮', () => {
    grantUser(['order:read', 'order:fix', 'refund:approve'])
    const wrapper = mount(buildComponent())
    const ids = wrapper.findAll('button').map((item) => item.attributes('id'))
    expect(ids).toContain('order:fix')
    expect(ids).toContain('order:read')
    expect(ids).toContain('refund:approve,order:read')
  })

  it('缺少权限时按钮不可见（display:none，而不是从 DOM 摘掉）', () => {
    grantUser(['order:read'])
    const wrapper = mount(buildComponent())
    const hidden = wrapper.find('#order\\:fix')
    expect(hidden.exists()).toBe(true)
    // 用隐藏而不是删除：el-table 的固定列/展开行依赖稳定的锚点
    expect((hidden.element as HTMLElement).style.display).toBe('none')
    expect(hidden.attributes('aria-hidden')).toBe('true')
    expect(wrapper.find('#order\\:read').isVisible()).toBe(true)
  })

  it('.disable 修饰符改为置灰而不是移除', () => {
    grantUser(['order:read'])
    const wrapper = mount(buildComponent())
    const buttons = wrapper.findAll('button')
    const disabled = buttons[buttons.length - 1]
    expect(disabled.attributes('id')).toBe('merchant:manage')
    expect(disabled.attributes('disabled')).toBeDefined()
    expect(disabled.attributes('aria-disabled')).toBe('true')
    expect(disabled.classes()).toContain('permission-disabled')
  })

  it('超管通配 * 全放行；模块通配 order:* 匹配前缀', () => {
    grantUser(['*'])
    let wrapper = mount(buildComponent())
    expect(wrapper.findAll('button').every((button) => button.isVisible())).toBe(true)

    setActivePinia(createPinia())
    grantUser(['order:*'])
    wrapper = mount(buildComponent())
    expect(wrapper.find('#order\\:fix').isVisible()).toBe(true)
    expect(wrapper.find('#order\\:read').isVisible()).toBe(true)
  })
})
