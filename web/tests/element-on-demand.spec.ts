/**
 * 「按需导入之后样式还在」回归测试（无浏览器，靠断言）。
 *
 * 背景：Element Plus 原本是 `app.use(ElementPlus)` + `element-plus/dist/index.css`
 * 整包引入，改成 unplugin-vue-components / unplugin-auto-import 按需注入后，
 * 最典型的线上事故不是「组件报错」，而是**组件能用但没样式**：
 *   - `<el-xxx>` 的样式由模板解析器注入，漏配 `directives: true` 就丢 `v-loading` 的样式；
 *   - ElMessage / ElMessageBox / ElNotification / ElLoading 是函数式调用，
 *     完全不经过模板解析，必须显式 import 各自的 style 入口。
 *
 * 这里用三层断言兜住（jsdom 里 `css: false`，拿不到真实 document.head 里的规则，
 * 所以用「源码 + 依赖 + 渲染 DOM」三个维度间接验证）：
 *   1) 源码层：main.ts 必须显式引入四个函数式组件的样式；全仓库不得再出现全量 CSS；
 *   2) 依赖层：模板里用到的每个 el-* 都能在 node_modules 里找到 style/css 入口，
 *      且 theme-chalk 的 CSS 文件里真的有规则（而不是空壳）；
 *   3) 渲染层：真实挂载页面后 DOM 里确实有 el-button / el-table 等类名。
 */
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { beforeAll, describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import App from '@/App.vue'
import { routes } from '@/router/routes'
import { authRefreshClient, http, resetHttpStateForTest } from '@/api/http'
import { createMockAdapter } from '@/api/mock'
import { useAuthStore } from '@/stores/auth'
import { permissionDirective } from '@/directives/permission'

const WEB_ROOT = process.cwd()
const NODE_MODULES = join(WEB_ROOT, 'node_modules')

/** 函数式调用、不走模板解析的组件（缺样式时「能用但没外观」）。 */
const FUNCTIONAL_STYLE_ENTRIES = [
  'message',
  'message-box',
  'notification',
  'loading',
] as const

function readSource(relativePath: string): string {
  return readFileSync(join(WEB_ROOT, relativePath), 'utf8')
}

/**
 * 去掉注释后再做源码断言。
 * 否则 main.ts 里那句「不再引入 `element-plus/dist/index.css`」的说明文字
 * 会被当成真的引入了全量 CSS —— 注释里提到路径是允许的，代码里 import 才不允许。
 */
function stripComments(text: string): string {
  return text.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '')
}

/**
 * 匹配「真的把全量样式 import 进来」的语句。
 * 不能直接对全文做字符串包含：注释里提到 `element-plus/dist/index.css` 属于说明文字，
 * 用正则锚定 import/from 语句才能区分「文档提到」和「代码引入」。
 */
const FULL_CSS_IMPORT = /(?:import\s+|from\s+)['"]element-plus\/(?:dist|theme-chalk)\/index\.css['"]/
/** 整包注册：app.use(ElementPlus) / app.use(ElementPlus, {...}) */
const FULL_PLUGIN_INSTALL = /app\.use\(\s*ElementPlus\b/

/** 递归收集 src 下的 .ts / .vue 源码文本（跳过 .d.ts）。 */
function collectSourceFiles(dir = join(WEB_ROOT, 'src')): string[] {
  const result: string[] = []
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry)
    if (statSync(full).isDirectory()) {
      result.push(...collectSourceFiles(full))
      continue
    }
    if (!/\.(ts|vue)$/.test(entry)) continue
    if (entry.endsWith('.d.ts')) continue
    result.push(full)
  }
  return result
}

/** 模板里实际用到的 el-* 组件（kebab-case，去掉 el- 前缀）。 */
function collectUsedElementComponents(): string[] {
  const tags = new Set<string>()
  for (const file of collectSourceFiles()) {
    for (const match of readFileSync(file, 'utf8').matchAll(/<el-([a-z0-9-]+)/g)) {
      tags.add(match[1])
    }
  }
  return [...tags].sort()
}

describe('Element Plus 按需导入 · 源码层', () => {
  it('main.ts 显式引入四个函数式组件的样式，并移除全量注册与全量 CSS', () => {
    const main = stripComments(readSource('src/main.ts'))

    for (const name of FUNCTIONAL_STYLE_ENTRIES) {
      expect(main, `缺少 ${name} 的样式显式引入`).toContain(
        `import 'element-plus/es/components/${name}/style/css'`,
      )
    }
    // 全量样式与整包注册都不再需要：按需解析器已经逐个注入组件样式
    expect(main).not.toMatch(FULL_CSS_IMPORT)
    expect(main).not.toMatch(/import\s+ElementPlus\s+from\s+['"]element-plus['"]/)
    expect(main).not.toMatch(FULL_PLUGIN_INSTALL)
  })

  it('全仓库不再引入 element-plus 全量 CSS，也没有整包 app.use', () => {
    const offenders = collectSourceFiles().filter((file) => {
      const text = stripComments(readFileSync(file, 'utf8'))
      return FULL_CSS_IMPORT.test(text) || FULL_PLUGIN_INSTALL.test(text)
    })
    expect(offenders).toEqual([])
  })

  it('主题变量覆盖与全局样式仍在，且排在 element 样式之后（否则会被默认蓝色盖掉）', () => {
    const main = stripComments(readSource('src/main.ts'))
    const styles = readSource('src/styles/index.css')

    expect(styles).toContain('--el-color-primary: #07c160')

    const lastElementStyle = main.lastIndexOf("element-plus/es/components/")
    const globalStyles = main.indexOf("import '@/styles/index.css'")
    expect(lastElementStyle).toBeGreaterThan(-1)
    expect(globalStyles).toBeGreaterThan(-1)
    expect(globalStyles).toBeGreaterThan(lastElementStyle)
  })
})

describe('Element Plus 按需导入 · 依赖层', () => {
  it('每个被使用的 el-* 组件都有对应可按需注入的 style/css 入口', () => {
    const used = collectUsedElementComponents()
    // 模板里确实用到了不少组件，避免扫描逻辑失效时「空集合也算通过」
    expect(used.length).toBeGreaterThan(20)

    const missing = used.filter(
      (name) => !existsSync(join(NODE_MODULES, 'element-plus/es/components', name, 'style/css.mjs')),
    )
    expect(missing).toEqual([])
  })

  it('v-loading 指令的样式入口存在（directives 解析器要能落到 loading/style）', () => {
    const reconcile = readSource('src/views/reconcile/ReconcileListView.vue')
    expect(reconcile).toContain('v-loading')
    expect(existsSync(join(NODE_MODULES, 'element-plus/es/components/loading/style/css.mjs'))).toBe(true)
    expect(existsSync(join(NODE_MODULES, 'element-plus/es/components/loading/index.mjs'))).toBe(true)
  })

  it('函数式组件的样式入口能被解析（jsdom 下 css 被置空，但模块必须可引入）', async () => {
    for (const name of FUNCTIONAL_STYLE_ENTRIES) {
      await expect(
        import(`element-plus/es/components/${name}/style/css`),
      ).resolves.toBeDefined()
    }
  })

  it('theme-chalk 的按需 CSS 文件里真的有规则，不是空壳', () => {
    const buttonCss = readFileSync(join(NODE_MODULES, 'element-plus/theme-chalk/el-button.css'), 'utf8')
    const messageCss = readFileSync(join(NODE_MODULES, 'element-plus/theme-chalk/el-message.css'), 'utf8')
    const baseCss = readFileSync(join(NODE_MODULES, 'element-plus/theme-chalk/base.css'), 'utf8')

    expect(buttonCss).toContain('.el-button')
    expect(messageCss).toContain('.el-message')
    // base.css 里是主题变量默认值；我们的 #07c160 必须能在其上覆盖
    expect(baseCss).toMatch(/--el-color-primary:\s*#[0-9a-f]{6}/i)
  })
})

describe('Element Plus 按需导入 · 渲染层（样式类名仍在）', () => {
  beforeAll(() => {
    http.defaults.adapter = createMockAdapter(0)
    authRefreshClient.defaults.adapter = createMockAdapter(0)
  })

  it('商户列表页挂载后仍渲染出 el-table / el-button 等样式类名', async () => {
    resetHttpStateForTest()
    setActivePinia(createPinia())

    const auth = useAuthStore()
    const first = await auth.login('admin', 'demo123456')
    expect(first.requiresMfa).toBe(true)
    await auth.verifyMfa('123456')

    const router = createRouter({ history: createMemoryHistory(), routes })
    await router.push('/merchants')
    await router.isReady()

    const wrapper = mount(App, {
      global: { plugins: [router], directives: { permission: permissionDirective } },
    })
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 0))
    await flushPromises()

    // 类名 = 组件真的被按需解析并注册了（而不是渲染成未知标签）
    expect(wrapper.find('.el-table').exists()).toBe(true)
    expect(wrapper.find('.el-table__header').exists()).toBe(true)
    expect(wrapper.find('.el-button').exists()).toBe(true)
    expect(wrapper.find('.el-input').exists()).toBe(true)
    // 表格列也解析成功：表头文字来自 el-table-column 的 label
    expect(wrapper.text()).toContain('商户名称')

    wrapper.unmount()
  })

  it('登录页挂载后仍渲染出 el-form / el-input__inner 等样式类名', async () => {
    resetHttpStateForTest()
    setActivePinia(createPinia())

    const router = createRouter({ history: createMemoryHistory(), routes })
    await router.push('/login')
    await router.isReady()

    const wrapper = mount(App, {
      global: { plugins: [router], directives: { permission: permissionDirective } },
    })
    await flushPromises()

    expect(wrapper.find('.el-form').exists()).toBe(true)
    expect(wrapper.find('.el-input__inner').exists()).toBe(true)
    expect(wrapper.find('.el-button').exists()).toBe(true)

    wrapper.unmount()
  })
})
