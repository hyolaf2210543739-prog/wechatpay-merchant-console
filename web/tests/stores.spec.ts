/**
 * 门店（store）测试。
 *
 * 三层：
 * 1) 纯校验函数：storeCode 6~32 位 [A-Za-z0-9_-]，与后端 Store.CODE_PATTERN 一致；
 * 2) Mock 契约：merchantId 必填 / 越权 70002 / 编码重复 10001 / 不存在 10006 / version 递增；
 * 3) 商户详情页 UI：门店列表渲染、非法编码拦截提交、停用二次确认后真的发 PATCH。
 */
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { InternalAxiosRequestConfig } from 'axios'
import { ElMessageBox, type MessageBoxData } from 'element-plus'
import MerchantDetailView from '@/views/merchants/MerchantDetailView.vue'
import { permissionDirective } from '@/directives/permission'
import { useAuthStore } from '@/stores/auth'
import {
  ApiError,
  authRefreshClient,
  http,
  resetHttpStateForTest,
  tokenStore,
} from '@/api/http'
import { createMockAdapter } from '@/api/mock'
import { createStore, listStores, updateStore } from '@/api/stores'
import { validateStoreCode, validateStoreName } from '@/utils/store'
import type { ApiEnvelope, StoreView } from '@/api/types'

/* ------------------------------------------------------------------ */
/* 基础设施：mock adapter + 请求记录                                   */
/* ------------------------------------------------------------------ */

interface RecordedCall {
  method: string
  url: string
  body: unknown
}

let calls: RecordedCall[] = []
const baseAdapter = createMockAdapter(0)

/** 记录每次请求，便于断言「有没有真的发出去」以及请求体 */
function installRecordingAdapter(): void {
  calls = []
  http.defaults.adapter = async (config: InternalAxiosRequestConfig) => {
    calls.push({
      method: (config.method ?? 'get').toUpperCase(),
      url: config.url ?? '',
      body: config.data,
    })
    return baseAdapter(config)
  }
}

function callsTo(method: string, urlPrefix: string): RecordedCall[] {
  return calls.filter((call) => call.method === method && call.url.startsWith(urlPrefix))
}

function bodyOf(call: RecordedCall | undefined): Record<string, unknown> {
  if (!call || typeof call.body !== 'string') return {}
  try {
    return JSON.parse(call.body) as Record<string, unknown>
  } catch {
    return {}
  }
}

/** 用 mock 的登录链路拿真令牌（mock 的会话表在 handlers 里） */
async function loginAs(username: string): Promise<void> {
  const loginResponse = await http.post('/auth/login', { username, password: 'demo123456' })
  const login = loginResponse.data as ApiEnvelope<{
    requiresMfa: boolean
    challengeToken: string | null
    accessToken: string | null
    refreshToken: string | null
  }>
  if (login.data.requiresMfa) {
    const mfaResponse = await http.post('/auth/mfa/verify', {
      challengeToken: login.data.challengeToken,
      code: '123456',
    })
    const mfa = mfaResponse.data as ApiEnvelope<{ accessToken: string; refreshToken: string }>
    tokenStore.setTokens({ accessToken: mfa.data.accessToken, refreshToken: mfa.data.refreshToken })
    return
  }
  tokenStore.setTokens({
    accessToken: login.data.accessToken as string,
    refreshToken: login.data.refreshToken as string,
  })
}

const ALL_PERMISSIONS = [
  'order:read',
  'order:fix',
  'refund:create',
  'refund:approve',
  'merchant:read',
  'merchant:manage',
  'cert:manage',
  'reconcile:read',
  'reconcile:handle',
  'report:read',
  'data:export',
  'user:manage',
  'role:manage',
  'audit:read',
  'config:manage',
]

/** 让页面的 v-permission / 路由守卫看到一份完整权限 */
function seedAuthProfile(permissions: string[] = ALL_PERMISSIONS): void {
  const auth = useAuthStore()
  auth.applyProfile({
    userId: 1,
    username: 'admin',
    displayName: '超级管理员',
    mfaBound: true,
    mustChangePassword: false,
    roles: ['SUPER_ADMIN'],
    permissions,
    dataScope: { type: 'ALL', merchantIds: [], storeIds: [] },
  })
}

async function loginAdmin(): Promise<void> {
  await loginAs('admin')
  seedAuthProfile()
}

beforeAll(() => {
  authRefreshClient.defaults.adapter = createMockAdapter(0)
})

beforeEach(() => {
  resetHttpStateForTest()
  setActivePinia(createPinia())
  installRecordingAdapter()
})

async function expectApiError(promise: Promise<unknown>, code: string): Promise<ApiError> {
  const error = (await promise.catch((reason: unknown) => reason)) as ApiError
  expect(error).toBeInstanceOf(ApiError)
  expect(error.code).toBe(code)
  return error
}

/* ------------------------------------------------------------------ */
/* 1) 纯函数校验                                                       */
/* ------------------------------------------------------------------ */

describe('门店字段校验（与后端 Store.CODE_PATTERN 一致）', () => {
  it('storeCode 必须 6~32 位且仅含字母数字下划线中划线', () => {
    expect(validateStoreCode('STORE0101')).toBeNull()
    expect(validateStoreCode('wj_01-a')).toBeNull()
    expect(validateStoreCode('A1_b-9')).toBeNull()

    expect(validateStoreCode('')).toBe('请输入门店编码')
    expect(validateStoreCode('   ')).toBe('请输入门店编码')
    // 太短
    expect(validateStoreCode('AB12')).toContain('6~32')
    // 非法字符
    expect(validateStoreCode('STORE 01')).toContain('6~32')
    expect(validateStoreCode('门店编号1234')).toContain('6~32')
    expect(validateStoreCode('STORE@01')).toContain('6~32')
    // 太长（33 位）
    expect(validateStoreCode('A'.repeat(33))).toContain('6~32')
    // 边界：正好 6 / 32 位
    expect(validateStoreCode('ABC123')).toBeNull()
    expect(validateStoreCode('A'.repeat(32))).toBeNull()
  })

  it('storeName 不能为空且不超过 64 字符', () => {
    expect(validateStoreName('望京SOHO店')).toBeNull()
    expect(validateStoreName('')).toBe('请输入门店名称')
    expect(validateStoreName('   ')).toBe('请输入门店名称')
    expect(validateStoreName('门'.repeat(65))).toContain('64')
    expect(validateStoreName('门'.repeat(64))).toBeNull()
  })
})

/* ------------------------------------------------------------------ */
/* 2) Mock 契约                                                        */
/* ------------------------------------------------------------------ */

describe('门店接口契约（mock）', () => {
  it('GET /stores 缺少 merchantId 返回 10001（后端必填）', async () => {
    await loginAdmin()
    const error = await expectApiError(http.get('/stores'), '10001')
    expect(error.httpStatus).toBe(400)
  })

  it('GET /stores 越权访问他商户返回 70002（403）', async () => {
    await loginAs('operator02') // 数据范围只有商户 1、2
    seedAuthProfile(['order:read', 'merchant:read'])
    const error = await expectApiError(listStores({ merchantId: 5 }), '70002')
    expect(error.httpStatus).toBe(403)
  })

  it('GET /stores 默认只返回启用门店，includeDisabled 才带出停用门店', async () => {
    await loginAdmin()
    // 商户 6 是 DISABLED，其第一家门店也是 DISABLED
    const activeOnly = await listStores({ merchantId: 6 })
    const withDisabled = await listStores({ merchantId: 6, includeDisabled: true })
    expect(activeOnly.every((store) => store.status === 'ACTIVE')).toBe(true)
    expect(withDisabled.length).toBeGreaterThanOrEqual(activeOnly.length)
    expect(withDisabled.some((store) => store.status === 'DISABLED')).toBe(true)
    // 字段形状对齐后端 StoreView
    const first = withDisabled[0]
    expect(Number.isSafeInteger(first.id)).toBe(true)
    expect(first.merchantId).toBe(6)
    expect(first.storeCode).toMatch(/^[A-Za-z0-9_-]{6,32}$/)
    expect(first.version).toBeGreaterThanOrEqual(1)
    expect(first.createdAt).toMatch(/T/)
  })

  it('POST /stores 创建成功返回 id≠0、version=1、status=ACTIVE；编码重复与非法编码均 10001', async () => {
    await loginAdmin()
    const storeCode = `T${Date.now().toString().slice(-8)}`
    const created = await createStore({ merchantId: 1, storeCode, storeName: '单元测试门店' })

    expect(created.id).not.toBe(0)
    expect(created.version).toBe(1)
    expect(created.status).toBe('ACTIVE')
    expect(created.storeCode).toBe(storeCode)

    // 同商户内编码唯一
    await expectApiError(
      createStore({ merchantId: 1, storeCode, storeName: '重复编码' }),
      '10001',
    )
    // 编码格式不合法（后端也会拦）
    await expectApiError(
      createStore({ merchantId: 1, storeCode: 'bad', storeName: '非法编码' }),
      '10001',
    )
    // 商户不存在
    await expectApiError(
      createStore({ merchantId: 9999, storeCode: `N${Date.now().toString().slice(-8)}`, storeName: '不存在' }),
      '20001',
    )
  })

  it('PATCH /stores/{id} 改名与停用都会让 version+1；门店不存在返回 10006', async () => {
    await loginAdmin()
    const storeCode = `P${Date.now().toString().slice(-8)}`
    const created = await createStore({ merchantId: 1, storeCode, storeName: '待改名门店' })

    const renamed = await updateStore(created.id, { storeName: '改名后的门店' })
    expect(renamed.storeName).toBe('改名后的门店')
    expect(renamed.version).toBe(created.version + 1)

    const disabled = await updateStore(created.id, { status: 'DISABLED' })
    expect(disabled.status).toBe('DISABLED')
    expect(disabled.version).toBe(renamed.version + 1)

    // 停用的门店不再出现在默认列表里
    const activeOnly = await listStores({ merchantId: 1 })
    expect(activeOnly.some((store) => store.id === created.id)).toBe(false)

    const enabled = await updateStore(created.id, { status: 'ACTIVE' })
    expect(enabled.status).toBe('ACTIVE')

    await expectApiError(updateStore(999999, { storeName: '不存在' }), '10006')
    // 空 patch 与非法 status 都是 400/10001
    const emptyPatch = (await http
      .patch(`/stores/${created.id}`, {})
      .catch((reason: unknown) => reason)) as ApiError
    expect(emptyPatch.code).toBe('10001')
    const badStatus = (await http
      .patch(`/stores/${created.id}`, { status: 'FROZEN' })
      .catch((reason: unknown) => reason)) as ApiError
    expect(badStatus.code).toBe('10001')
  })
})

/* ------------------------------------------------------------------ */
/* 3) 商户详情页 UI                                                    */
/* ------------------------------------------------------------------ */

async function mountMerchantDetail(merchantId = 1): Promise<VueWrapper> {
  const Empty = { template: '<div />' }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'dashboard', component: Empty, meta: { title: '仪表盘' } },
      {
        path: '/merchants/:id',
        name: 'merchant-detail',
        component: MerchantDetailView,
        meta: { title: '商户详情' },
      },
      { path: '/change-password', name: 'change-password', component: Empty },
    ],
  })
  await router.push(`/merchants/${merchantId}`)
  await router.isReady()

  const wrapper = mount(MerchantDetailView, {
    // 必须挂到真实 document 上：el-dialog 会 teleport 到 body，
    // 不 attach 的话 document 查询永远拿到空集合（页面自身的 DOM 也查不到）。
    attachTo: document.body,
    global: { plugins: [router], directives: { permission: permissionDirective } },
  })
  // 页面在 onMounted 里并发发 5 个请求（商户/证书/平台证书/密钥/门店），
  // 单次 flush 不一定全落地，这里多等几轮宏任务，避免时序抖动。
  for (let i = 0; i < 5; i += 1) {
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 0))
  }
  await flushPromises()
  return wrapper
}

function findButtonByText(
  root: ParentNode,
  label: string,
): HTMLButtonElement | null {
  const buttons = Array.from(root.querySelectorAll('button'))
  return (
    (buttons.find((button) => (button.textContent ?? '').trim() === label) as HTMLButtonElement | undefined) ??
    null
  )
}

describe('商户详情页 · 门店区块', () => {
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('渲染门店列表（编码 / 名称 / 状态）', async () => {
    await loginAdmin()
    const wrapper = await mountMerchantDetail(1)
    const text = wrapper.text()

    expect(text).toContain('门店')
    expect(text).toContain('门店不能删除，只能停用')
    // mock 里商户 1 的门店编码与名称
    expect(text).toContain('STORE0101')
    expect(text).toContain('望京SOHO店')
    expect(text).toContain('启用中')
    wrapper.unmount()
  })

  it('新建门店弹窗：非法 storeCode 被前端拦截，不会发 POST', async () => {
    await loginAdmin()
    const wrapper = await mountMerchantDetail(1)
    const doc = wrapper.element.ownerDocument

    const openButton = findButtonByText(wrapper.element, '新建门店')
    expect(openButton).not.toBeNull()
    openButton?.click()
    await flushPromises()

    const dialog = doc.querySelector('.el-dialog') as HTMLElement | null
    expect(dialog).not.toBeNull()
    expect(dialog!.textContent).toContain('门店编码')

    const inputs = Array.from(dialog!.querySelectorAll('input.el-input__inner')) as HTMLInputElement[]
    expect(inputs.length).toBeGreaterThanOrEqual(2)
    // 非法编码：太短 + 含非法字符
    inputs[0].value = 'ab'
    inputs[0].dispatchEvent(new Event('input'))
    inputs[1].value = '非法编码门店'
    inputs[1].dispatchEvent(new Event('input'))
    await flushPromises()

    const submit = Array.from(dialog!.querySelectorAll('button')).find((button) =>
      (button.textContent ?? '').includes('创建'),
    ) as HTMLButtonElement | undefined
    expect(submit).toBeDefined()
    submit?.click()
    await flushPromises()

    // 校验没过 → 一个 /stores 的 POST 都不该发出去
    expect(callsTo('POST', '/stores')).toHaveLength(0)
    // 表单进入错误态（el-form-item 带上 is-error），且弹窗没有关闭
    expect(dialog!.querySelector('.el-form-item.is-error')).not.toBeNull()
    expect(doc.querySelector('.el-dialog')).not.toBeNull()

    wrapper.unmount()
  })

  it('停用门店：二次确认后发 PATCH，并把状态改成已停用', async () => {
    await loginAdmin()
    // MessageBoxData = MessageBoxInputData & Action，构造不出来，测试里用断言换掉返回值
    const confirmSpy = vi
      .spyOn(ElMessageBox, 'confirm')
      .mockResolvedValue({ value: '', action: 'confirm' } as unknown as MessageBoxData)

    // 用商户 2（只有一家门店），避免把商户 1 的种子门店停掉、影响其它用例
    const wrapper = await mountMerchantDetail(2)
    expect(callsTo('GET', '/stores').length).toBeGreaterThan(0)

    // 找到第一行「启用中」门店的停用按钮（行级按钮文字为「停用」）
    const disableButton = findButtonByText(wrapper.element, '停用')
    expect(disableButton).not.toBeNull()
    disableButton?.click()
    await flushPromises()

    // 二次确认必须弹出，且文案要说明「历史订单仍可查」
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    const confirmMessage = String(confirmSpy.mock.calls[0][0])
    expect(confirmMessage).toContain('历史订单')
    expect(confirmMessage).toContain('停用')

    const patches = callsTo('PATCH', '/stores/')
    expect(patches).toHaveLength(1)
    expect(bodyOf(patches[0])).toEqual({ status: 'DISABLED' })

    await flushPromises()
    // 之后重新拉了门店列表
    expect(callsTo('GET', '/stores').length).toBeGreaterThan(1)

    wrapper.unmount()
  })

  it('没有 merchant:read 权限时不渲染门店区块', async () => {
    await loginAs('admin')
    seedAuthProfile(['order:read']) // 故意不给 merchant:read
    const wrapper = await mountMerchantDetail(1)
    expect(wrapper.text()).not.toContain('门店不能删除，只能停用')
    wrapper.unmount()
  })

  it('只有 merchant:read（如运营角色）时页面正常渲染，但门店管理按钮不可见', async () => {
    await loginAs('admin')
    // OPERATOR 角色的真实权限集：有 merchant:read，没有 merchant:manage
    seedAuthProfile(['order:read', 'order:fix', 'refund:create', 'merchant:read', 'report:read'])
    const wrapper = await mountMerchantDetail(3)

    const text = wrapper.text()
    // 门店只读信息能看到（用商户 3 的种子门店，且不依赖具体编码格式之外的顺序）
    expect(text).toMatch(/STORE\d{4}/)
    expect(text).toContain('启用中')
    // 但所有写操作按钮都被 v-permission 隐藏（display:none，不是从 DOM 摘掉）
    const manageButtons = (Array.from(wrapper.element.querySelectorAll('button')) as HTMLButtonElement[]).filter(
      (button) => ['新建门店', '改名', '停用', '启用'].includes((button.textContent ?? '').trim()),
    )
    expect(manageButtons.length).toBeGreaterThan(0)
    expect(manageButtons.every((button) => button.style.display === 'none')).toBe(true)
    // 只读的刷新按钮不受影响，说明整页正常渲染
    expect(findButtonByText(wrapper.element, '刷新')?.style.display).not.toBe('none')
    wrapper.unmount()
  })
})

/* ------------------------------------------------------------------ */
/* 附属：门店下拉的数据形状                                            */
/* ------------------------------------------------------------------ */

describe('门店下拉数据源', () => {
  it('useStoreOptions 只在有商户时才请求，且能按 id 反查名称', async () => {
    await loginAdmin()
    const { useStoreOptions } = await import('@/composables/useStoreOptions')
    const { ref } = await import('vue')

    const merchantId = ref<number | null>(null)
    const options = useStoreOptions(merchantId, true)
    await flushPromises()
    expect(options.stores.value).toHaveLength(0)

    merchantId.value = 3
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 0))
    await flushPromises()

    expect(options.stores.value.length).toBeGreaterThan(0)
    const first: StoreView = options.stores.value[0]
    expect(options.nameOf(first.id)).toBe(first.storeName)
    expect(options.nameOf(null)).toBe('—')
  })
})
