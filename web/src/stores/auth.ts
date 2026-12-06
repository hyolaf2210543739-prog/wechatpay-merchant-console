/**
 * 认证状态。
 *
 * 安全约定（企划书 11.9）：
 * - 访问令牌只存在于内存（本 store + api/http 的模块作用域），永不写 localStorage；
 * - 刷新令牌默认只进 sessionStorage（关闭标签页即失效），可配置为纯内存；
 * - 前端只做展示与交互，权限判定的最终权威在后端。
 */
import { computed, ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import * as authApi from '@/api/auth'
import { tokenStore } from '@/api/http'
import type { CurrentUser, DataScope } from '@/api/types'

const EMPTY_SCOPE: DataScope = { type: 'ALL', merchantIds: [], storeIds: [] }

export const useAuthStore = defineStore('auth', () => {
  /** 访问令牌：只放内存，刷新页面即丢失，靠 refresh 换新 */
  const accessToken = ref<string | null>(null)
  const user = shallowRef<CurrentUser | null>(null)
  const permissions = ref<string[]>([])
  const roles = ref<string[]>([])
  const dataScope = ref<DataScope>(EMPTY_SCOPE)
  const pendingChallenge = ref<string | null>(null)
  const loading = ref(false)
  /** 后端要求强制改密：为 true 时守卫只放行改密页 */
  const mustChangePassword = ref(false)

  const isAuthenticated = computed(() => user.value !== null && accessToken.value !== null)
  const displayName = computed(() => user.value?.displayName ?? '未登录')
  const mfaBound = computed(() => user.value?.mfaBound ?? false)

  /**
   * 权限判断：后端权限点是 `模块:动作` 的扁平码（如 order:read、reconcile:handle），
   * 这里额外支持 `*` 全通配与 `order:*` 模块通配，便于菜单/按钮少写枚举。
   */
  function hasPermission(code: string | string[]): boolean {
    const list = permissions.value
    if (list.includes('*')) return true
    const required = Array.isArray(code) ? code : [code]
    if (required.length === 0) return true
    return required.some((item) => {
      if (item === '') return true
      return list.some((granted) => {
        if (granted === '*' || granted === item) return true
        if (granted.endsWith(':*') && item.startsWith(granted.slice(0, -1))) return true
        if (item.endsWith(':*') && granted.startsWith(item.slice(0, -1))) return true
        return false
      })
    })
  }

  function applyProfile(profile: CurrentUser): void {
    user.value = profile
    permissions.value = [...(profile.permissions ?? [])]
    roles.value = [...(profile.roles ?? [])]
    dataScope.value = profile.dataScope ?? EMPTY_SCOPE
    mustChangePassword.value = profile.mustChangePassword === true
    accessToken.value = tokenStore.getAccessToken()
  }

  function reset(): void {
    user.value = null
    permissions.value = []
    roles.value = []
    dataScope.value = EMPTY_SCOPE
    accessToken.value = null
    pendingChallenge.value = null
    mustChangePassword.value = false
    tokenStore.clear()
  }

  /** 第一步：账号密码。返回是否需要 MFA */
  async function login(username: string, password: string): Promise<{ requiresMfa: boolean }> {
    loading.value = true
    try {
      const result = await authApi.login({ username, password })
      if (result.requiresMfa) {
        pendingChallenge.value = result.challengeToken
        mustChangePassword.value = result.mustChangePassword === true
        return { requiresMfa: true }
      }
      accessToken.value = tokenStore.getAccessToken()
      await loadProfile()
      return { requiresMfa: false }
    } finally {
      loading.value = false
    }
  }

  /** 第二步：6 位动态码 */
  async function verifyMfa(code: string): Promise<void> {
    const challengeToken = pendingChallenge.value
    if (!challengeToken) throw new Error('登录挑战已失效，请重新输入账号密码')
    loading.value = true
    try {
      await authApi.verifyMfa({ challengeToken, code })
      pendingChallenge.value = null
      accessToken.value = tokenStore.getAccessToken()
      await loadProfile()
    } finally {
      loading.value = false
    }
  }

  async function loadProfile(): Promise<CurrentUser> {
    const profile = await authApi.fetchCurrentUser()
    applyProfile(profile)
    return profile
  }

  /**
   * 页面刷新后恢复会话：
   * 访问令牌在内存里已经没了，只能用 sessionStorage 里的刷新令牌换一份。
   */
  async function bootstrapSession(): Promise<boolean> {
    if (user.value) return true
    const refreshToken = tokenStore.restoreRefreshToken()
    if (!refreshToken) return false
    try {
      await authApi.refreshSession()
      accessToken.value = tokenStore.getAccessToken()
      await loadProfile()
      return true
    } catch {
      reset()
      return false
    }
  }

  async function logout(): Promise<void> {
    try {
      await authApi.logout()
    } finally {
      reset()
    }
  }

  /** 改密成功后解除强制改密 */
  function clearMustChangePassword(): void {
    mustChangePassword.value = false
    if (user.value) user.value = { ...user.value, mustChangePassword: false }
  }

  return {
    accessToken,
    user,
    permissions,
    roles,
    dataScope,
    pendingChallenge,
    loading,
    mustChangePassword,
    isAuthenticated,
    displayName,
    mfaBound,
    hasPermission,
    login,
    verifyMfa,
    loadProfile,
    bootstrapSession,
    logout,
    reset,
    applyProfile,
    clearMustChangePassword,
  }
})
