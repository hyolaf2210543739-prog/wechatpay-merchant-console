/**
 * Element Plus 按需导入（unplugin-auto-import + unplugin-vue-components）的统一配置。
 *
 * 为什么抽成独立模块：`vite.config.ts`（生产构建）和 `vitest.config.ts`（单元测试）
 * 是两份独立配置，各写一遍插件参数极易漂移 —— 测试环境注册了组件、构建环境没注册，
 * 就会出现「vitest 全绿、线上白屏」这种最难查的问题。这里只保留一份真相。
 *
 * `importStyle: 'css'` 让解析器为每个用到的组件注入
 * `element-plus/es/components/<name>/style/css`，从而不再需要 `dist/index.css` 整包样式。
 *
 * 注意：模板里的 `<el-xxx>` 和 `v-loading` 指令能自动注入样式，但
 * **函数式调用的 ElMessage / ElMessageBox / ElNotification / ElLoading 不经过模板解析**，
 * 它们缺样式时组件能用但完全没外观。这四个在 `src/main.ts` 里显式补了样式入口。
 */
import AutoImport from 'unplugin-auto-import/vite'
import Components from 'unplugin-vue-components/vite'
import { ElementPlusResolver } from 'unplugin-vue-components/resolvers'
import type { PluginOption } from 'vite'

/** 解析器参数：`directives: true` 才能解析模板里的 `v-loading`（会带上 loading 样式）。 */
function resolver(): ReturnType<typeof ElementPlusResolver> {
  return ElementPlusResolver({ importStyle: 'css', directives: true })
}

/**
 * 返回构建与测试共用的按需导入插件。
 *
 * @param dts 是否生成 `components.d.ts` / `auto-imports.d.ts` 类型声明。
 * 构建时 true（产物入库，`vue-tsc` 在 `vite build` 之前跑也能拿到类型）；
 * 测试时可关掉，避免测试进程反复改写仓库文件。
 */
export function elementPlusOnDemand(dts = true): PluginOption[] {
  return [
    AutoImport({
      // 只接 Element Plus 的 API（ElMessage 等）；vue / vue-router 仍保持显式 import，
      // 显式 import 对类型推导和阅读都更直观，也避免和现有代码风格打架。
      imports: [],
      resolvers: [resolver()],
      dts: dts ? 'src/types/auto-imports.d.ts' : false,
    }),
    Components({
      // 业务组件（src/components/*）继续显式 import，这里只负责 el-* 与 v-loading。
      dirs: [],
      resolvers: [resolver()],
      dts: dts ? 'src/types/components.d.ts' : false,
    }),
  ]
}
