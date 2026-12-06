import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig, type Plugin } from 'vite'
import { elementPlusOnDemand } from './vite.element-plus'

/**
 * 生产构建时注入 CSP（企划书 11.9：script-src 'self'，禁 unsafe-eval）。
 * 开发模式不注入，否则 Vite HMR 客户端会被拦截。
 */
function cspPlugin(): Plugin {
  const policy = [
    "default-src 'self'",
    "script-src 'self'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data: blob:",
    "font-src 'self' data:",
    "connect-src 'self'",
    "frame-ancestors 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "object-src 'none'",
  ].join('; ')

  return {
    name: 'wxmc-csp',
    apply: 'build',
    transformIndexHtml(html) {
      return html.replace(
        '<head>',
        `<head>\n    <meta http-equiv="Content-Security-Policy" content="${policy}" />`,
      )
    },
  }
}

export default defineConfig({
  plugins: [vue(), ...elementPlusOnDemand(), cspPlugin()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    host: '127.0.0.1',
    proxy: {
      // 后端联调：把 /api 代理到 Spring Boot 服务
      '/api': {
        target: 'http://127.0.0.1:8080',
        changeOrigin: true,
      },
    },
  },
  build: {
    target: 'es2022',
    sourcemap: false,
    chunkSizeWarningLimit: 1200,
    rollupOptions: {
      output: {
        /**
         * 只把「体量大且按路由懒加载」的 echarts 单独拆出去（仅仪表盘 / 报表路由需要）。
         *
         * 这里踩过一个坑，留档避免回退：原先把所有 `element-plus` 模块塞进
         * 一个 `vendor-element` manualChunk、其余 node_modules 塞进 `vendor`。
         * 一旦某个 chunk 覆盖到 element-plus，Rollup 就无法再对它做 tree-shaking
         * （实测 vendor-element 恒定 795KB，等于全量组件 —— 按需导入的收益被完全抵消）。
         * 改成让它自然分块后：总产物 gzip 692.91KB → 543.61KB，
         * 首屏（index.html 预加载集合）gzip 428.29KB → 100.58KB。
         * 如果将来要重新加 vendor 分包，务必先比对产物大小，确认没有把组件全捞回来。
         */
        manualChunks(id: string) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('echarts') || id.includes('zrender')) return 'vendor-echarts'
          return undefined
        },
      },
    },
  },
})
