import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vitest/config'
import { elementPlusOnDemand } from './vite.element-plus'

export default defineConfig({
  // 必须与 vite.config.ts 用同一套按需导入插件：否则测试里 el-* 无法解析，
  // 会出现「构建产物正常、测试全红」或反过来的环境漂移。
  plugins: [vue(), ...elementPlusOnDemand(false)],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    include: ['tests/**/*.spec.ts'],
    setupFiles: ['tests/setup.ts'],
    css: false,
    restoreMocks: true,
    server: {
      deps: {
        /**
         * 按需导入后 SFC 会自动带上 element-plus 各组件的 style/css 入口，
         * 这些入口再 import theme-chalk 里的 .css 文件。
         * 如果 element-plus 被当成外部依赖交给 Node 直接加载，Node 会报
         * `Unknown file extension ".css"`（jsdom 测试直接红）。
         * inline 之后这些模块交给 Vite 处理，配合 `css: false` 变成空模块。
         */
        inline: [/element-plus/],
      },
    },
  },
})
